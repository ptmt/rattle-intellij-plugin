package com.anthropic.rattle.ide.rattle.resolve.defmap

import com.anthropic.rattle.ide.rattle.crates.RattleCrate
import com.anthropic.rattle.ide.rattle.crates.RattleCrateGraph
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/**
 * The def maps of the project, one for each crate, built when first asked for and kept while they are right.
 *
 * A def map is built from the item trees of the files of its crate and from the def maps of the crates that it
 * depends on, which are built first. It is right as long as each of its files has the tree that it was built
 * from ([RattleItemTrees] keeps the tree of a file whose bodies alone changed), its `mod name;` items find the
 * files that they found, its crate has the root, the settings and the dependencies that it had, and the def maps
 * that it used are right. So an edit of an item rebuilds the def map of its crate and of the crates that depend
 * on it, and nothing else; an edit of a body rebuilds nothing; and a new file or an edit of a BUILD file
 * rebuilds the def maps of the crates that it changes.
 *
 * Maps are keyed by `RattleCrate.id`: a root file may be the root of several crates with other names and
 * dependencies. Call it in a read action. Builds are cancellable, and one at a time.
 */
@Service(Service.Level.PROJECT)
class RattleDefMaps(private val project: Project) {
    private class Slot(val map: RattleDefMap, @Volatile var crateStamp: Long, @Volatile var validatedAt: Long, val shape: CrateShape)

    /** What a def map takes from its crate, apart from the crates that it depends on. */
    private class CrateShape(crate: RattleCrate?) {
        private val name = crate?.name
        private val rootFile = crate?.rootFile
        private val isRustRoot = crate?.isRustRoot == true
        private val features = crate?.features.orEmpty()
        private val debugAssertions = crate?.debugAssertions != false
        private val environment = crate?.environment.orEmpty()

        fun isOf(crate: RattleCrate?): Boolean = name == crate?.name && rootFile == crate?.rootFile && isRustRoot == (crate?.isRustRoot == true) &&
            features == crate?.features.orEmpty() && debugAssertions == (crate?.debugAssertions != false) && environment == crate?.environment.orEmpty()
    }

    /** Where a file belongs: the module that holds its items, and the crate of that module. */
    class FilePlace(val module: ModuleData, val crate: RattleCrate?, internal val stamp: Long)

    private val slots = ConcurrentHashMap<String, Slot>()
    private val detachedSlots = ConcurrentHashMap<String, Slot>()
    private val places = ConcurrentHashMap<VirtualFile, FilePlace>()
    private val numbers = ConcurrentHashMap<String, Int>()
    private val nextNumber = AtomicInteger()
    private val lock = ReentrantLock()

    /** The ids of the crates whose def map this thread is building: a crate that depends on itself gets no dependency. */
    private val building = ThreadLocal.withInitial { HashSet<String>() }

    /** The macro engine. With null nothing expands: a test of names alone can ask for that. */
    @Volatile
    var macroBackend: RattleMacroBackend? = RattleEngineBackend()
        set(value) {
            field = value
            slots.clear()
            detachedSlots.clear()
            places.clear()
        }

    /** How many def maps were built: what a test of invalidation counts. */
    val buildCount = AtomicInteger()

    /**
     * The crates to use in place of those of the project: a test of a checkout that is no content root of its
     * project reads the crates itself and gives them here.
     */
    @Volatile
    @org.jetbrains.annotations.TestOnly
    var crateModelOverride: com.anthropic.rattle.ide.rattle.crates.RattleCrateModel? = null
        set(value) {
            field = value
            clear()
        }

    private val trees: RattleItemTrees get() = RattleItemTrees.getInstance(project)
    private val graph: RattleCrateGraph get() = RattleCrateGraph.getInstance(project)

    /**
     * The def map of [crate]. A crate whose root is missing or is a `.rs` file has a def map of one module, of
     * which nothing is known. Null only for a crate that is being built further up the stack, as in a cycle of
     * dependencies.
     */
    fun defMapOf(crate: RattleCrate): RattleDefMap? {
        val structure = trees.structureTracker.modificationCount
        val crateStamp = graph.modificationTracker.modificationCount
        val id = crate.id
        slots[id]?.let { if (isCurrent(it, crate, structure, crateStamp)) return it.map }
        if (!building.get().add(id)) return null
        try {
            return locked {
                slots[id]?.takeIf { isCurrent(it, crate, structure, crateStamp) }?.map ?: build(crate, null).also {
                    slots[id] = Slot(it, crateStamp, structure, CrateShape(crate))
                }
            }
        } finally {
            building.get().remove(id)
        }
    }

    /**
     * The def map of a file that no `mod` of its crate reaches: a module of its own, which sees the crate's
     * dependencies and preludes, and the crate's root as `crate`.
     */
    fun detachedDefMap(crate: RattleCrate?, file: VirtualFile): RattleDefMap {
        val structure = trees.structureTracker.modificationCount
        val crateStamp = graph.modificationTracker.modificationCount
        val id = (crate?.id ?: "none") + "!" + file.path
        detachedSlots[id]?.let { if (isCurrent(it, crate, structure, crateStamp)) return it.map }
        return locked {
            detachedSlots[id]?.takeIf { isCurrent(it, crate, structure, crateStamp) }?.map ?: build(crate, file).also {
                detachedSlots[id] = Slot(it, crateStamp, structure, CrateShape(crate))
            }
        }
    }

    /**
     * The module that holds the items of [file], and its crate. Of the crates that may have the file
     * (`RattleCrateModel.cratesOf`), it is the first whose root reaches the file with `mod`; if none does, the
     * file is a module of its own in the first of them.
     */
    fun placeOf(file: VirtualFile): FilePlace? {
        val canonical = file.canonicalFile ?: file
        val structure = trees.structureTracker.modificationCount
        places[canonical]?.let { if (it.stamp == structure) return it }
        @Suppress("TestOnlyProblems")
        val model = crateModelOverride ?: graph.model
        var candidates = model.cratesOf(file)
        if (candidates.isEmpty() && canonical != file) candidates = model.cratesOf(canonical)
        var place: FilePlace? = null
        for (crate in candidates) {
            val module = defMapOf(crate)?.fileModules?.get(canonical) ?: continue
            place = FilePlace(module, crate, structure)
            break
        }
        if (place == null) {
            if (canonical.extension != "rt") return null
            val crate = candidates.firstOrNull()
            place = FilePlace(detachedDefMap(crate, canonical).root, crate, structure)
        }
        places[canonical] = place
        return place
    }

    /** The def maps that were found right since the project last changed, for a search of the whole project. */
    fun builtDefMaps(): List<RattleDefMap> {
        val structure = trees.structureTracker.modificationCount
        return slots.values.filter { it.validatedAt == structure }.map { it.map }
    }

    /** Forgets every def map: the next question builds anew. */
    fun clear() {
        slots.clear()
        detachedSlots.clear()
        places.clear()
    }

    /**
     * Whether the def map of [slot] is still that of [crate], which is its crate as the crates are read now.
     * After the crates were read again, a map that passes is given the new crate to ask for dependencies.
     */
    private fun isCurrent(slot: Slot, crate: RattleCrate?, structure: Long, crateStamp: Long): Boolean {
        if (slot.validatedAt == structure) return true
        val map = slot.map
        val isReadAgain = slot.crateStamp != crateStamp
        if (isReadAgain) {
            if (!slot.shape.isOf(crate)) return false
            // a `mod name;` finds another file than it did, or finds one now
            val base = map.baseFolder
            for ((path, file) in map.moduleFiles) {
                if (base == null || !base.isValid || RattleDefMap.moduleFile(base, path) != file) return false
            }
        }
        for ((file, tree) in map.fileTrees) {
            if (!file.isValid || trees.treeOf(file) != tree) return false
        }
        map.attachedTo?.let { attached ->
            val current = slots[attached.crateId]
            if (current == null || current.map !== attached || !isCurrent(current, crate, structure, crateStamp)) return false
        }
        for ((name, dependency) in map.usedDependencyNames) {
            val named = crate?.dependency(name)
            if (dependency == null) {
                // a name that meant no crate, or a crate that depends on this one
                if (isReadAgain && named != null) return false
                continue
            }
            if (named == null || named.id != dependency.crateId) return false
            val current = slots[dependency.crateId]
            if (current == null || current.map !== dependency || !isCurrent(current, named, structure, crateStamp)) return false
        }
        if (isReadAgain) {
            map.rebind { name -> crate?.dependency(name)?.let(::defMapOf) }
            slot.crateStamp = crateStamp
        }
        slot.validatedAt = structure
        return true
    }

    private fun build(crate: RattleCrate?, detachedFile: VirtualFile?): RattleDefMap {
        ProgressManager.checkCanceled()
        val started = System.nanoTime()
        val id = if (detachedFile == null) crate!!.id else (crate?.id ?: "none") + "!" + detachedFile.path
        val number = numbers.computeIfAbsent(id) { nextNumber.incrementAndGet() }
        val name = if (detachedFile == null) crate!!.name else detachedFile.nameWithoutExtension
        val defMap = RattleDefMap(id, name, number) { dependency -> crate?.dependency(dependency)?.let(::defMapOf) }
        val settings = RattleDefCollector.Settings(crate?.isRustRoot == true, crate?.features.orEmpty(), crate?.debugAssertions != false)
        defMap.features = crate?.features.orEmpty().toSet()
        defMap.debugAssertions = crate?.debugAssertions != false
        defMap.environment = crate?.environment.orEmpty()
        val collector = RattleDefCollector(defMap, settings, trees::treeOf, macroBackend)
        if (detachedFile != null) {
            defMap.attachedTo = crate?.let(::defMapOf)?.takeIf { !it.isOpaque }
            collector.collectDetached(detachedFile)
        } else {
            val root = crate!!.rootFile
            // a `.rs` root is in the Rust dialect, which is not read
            if (root == null || !root.isValid || root.extension != "rt") collector.collectOpaque() else collector.collectCrate(root)
        }
        defMap.buildNanos = System.nanoTime() - started
        buildCount.incrementAndGet()
        return defMap
    }

    /** One build at a time; a thread that waits for another's build can still be cancelled. */
    private inline fun <T> locked(action: () -> T): T {
        while (!lock.tryLock(10, TimeUnit.MILLISECONDS)) ProgressManager.checkCanceled()
        try {
            return action()
        } finally {
            lock.unlock()
        }
    }

    companion object {
        fun getInstance(project: Project): RattleDefMaps = project.service()
    }
}
