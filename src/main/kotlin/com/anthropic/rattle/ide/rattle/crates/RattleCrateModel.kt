package com.anthropic.rattle.ide.rattle.crates

import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import java.util.concurrent.ConcurrentHashMap

/**
 * The crates of a project at one moment. It does not change: when a BUILD file does, [RattleCrateGraph] makes a
 * new model. Any thread may read it.
 */
class RattleCrateModel internal constructor() {
    internal val allCrates = ArrayList<RattleCrate>()

    /** The crates by their root file. Several rules may share a root, as every test harness does. */
    internal val byRoot = HashMap<VirtualFile, MutableList<RattleCrate>>()

    /** The crates by the files that their `srcs` list. */
    internal val bySource = HashMap<VirtualFile, MutableList<RattleCrate>>()

    /** The crates with no `srcs`, by the directory of their package, whose `src/` they take. */
    internal val byPackage = HashMap<VirtualFile, MutableList<RattleCrate>>()

    /** The directories with a BUILD file that was read. A `glob` stops at them, and so does a package's `src/`. */
    internal val packageDirectories = HashSet<VirtualFile>()

    /** The symbolic links to a source file, by the file that they lead to. */
    internal val links = HashMap<VirtualFile, MutableList<VirtualFile>>()
    internal val roots = ArrayList<VirtualFile>()
    internal val readBuildFiles = ArrayList<VirtualFile>()
    internal val abandonedBuildFiles = ArrayList<VirtualFile>()
    internal val readWorkspaceRoots = ArrayList<VirtualFile>()

    private val filesToCrates = ConcurrentHashMap<VirtualFile, List<RattleCrate>>()
    private val unlisted = ConcurrentHashMap<VirtualFile, RattleCrate>()

    /**
     * Every crate that a rule declares or that a `lib.rt` or a `main.rt` makes, in the order of their paths. A file
     * that is a crate of its own is not listed; [crateOf] gives its crate.
     */
    val crates: List<RattleCrate> get() = allCrates

    /** The BUILD files that were read. */
    val buildFiles: List<VirtualFile> get() = readBuildFiles

    /**
     * The BUILD files that the reader gave up on before their end, because running them took more steps than a
     * BUILD file should. The crates that they declared until then are there.
     */
    val incompleteBuildFiles: List<VirtualFile> get() = abandonedBuildFiles

    /** The roots of the Bazel repositories that the crates are in. A project with no `MODULE.bazel` has none. */
    val workspaceRoots: List<VirtualFile> get() = readWorkspaceRoots

    private val byName: Map<String, List<RattleCrate>> by lazy { allCrates.groupBy { it.name } }
    private val librariesByName: Map<String, List<RattleCrate>> by lazy {
        allCrates.filter { it.kind == RattleCrate.Kind.LIBRARY }.groupBy { it.name }
    }

    /** All the crates with that name, of any kind. What the name means in a crate is [RattleCrate.dependency]. */
    fun cratesNamed(name: String): List<RattleCrate> = byName[name].orEmpty()

    /** The crates of the standard library: `core`, `alloc`, `std` and those below them. */
    val libraryCrates: List<RattleCrate> by lazy { allCrates.filter { it.isStandardLibrary } }

    /**
     * The crate of the standard library with that name: `std`, `core`, `alloc`. A project may hold the library more
     * than once, as a copy in a folder; then it is the one nearest to [near].
     *
     * A crate finds its own with `dependency("std")`, which is null when its rule does not list `std`. This is for
     * code that has no crate to ask.
     */
    fun libraryCrate(name: String, near: VirtualFile? = null): RattleCrate? =
        nearest(libraryCrates.filter { it.name == name }, near?.path).firstOrNull()

    /**
     * The crates whose sources [file] is among; empty for a directory, and for a file that is neither a `.rt` or
     * `.rs` file nor among the sources of a rule.
     *
     * 1. The crates of rules: those whose root it is, those whose `srcs` list it, and when it is below the `src/`
     *    of its package, those of the package that have no `srcs` (rules.bzl `_defaults`: `glob` of `src/`). A
     *    package can hold a library and a binary that both take that `src/`, and then the file is in both lists.
     *    Which of them has it as a module is for the module tree to tell, from each root; this model does not read
     *    sources. The order is: the crates whose root it is, then libraries, then binaries.
     * 2. Otherwise, for a file that symbolic links lead to, the crates that have the links by 1. A source of a
     *    crate may be a link to a file kept elsewhere, as the files under Rattle's `third_party/` are; the module
     *    is the link, and the file that it leads to is the same text.
     * 3. Otherwise the crates of the nearest `lib.rt` or `main.rt` up the directories, the library first.
     * 4. Otherwise, for a `.rt` file, a crate of its own, which is not in [crates].
     */
    fun cratesOf(file: VirtualFile): List<RattleCrate> {
        if (!file.isValid || file.isDirectory) return emptyList()
        filesToCrates[file]?.let { return it }
        val found = find(file)
        return filesToCrates.putIfAbsent(file, found) ?: found
    }

    /**
     * The crate whose module tree a file is most likely in: the first of [cratesOf]. A file that no root reaches
     * with `mod` still gets the crate whose sources it is among, so that its names resolve as if it were a module.
     */
    fun crateOf(file: VirtualFile): RattleCrate? = cratesOf(file).firstOrNull()

    private fun find(file: VirtualFile): List<RattleCrate> {
        val declared = declaredOrLinked(file)
        if (declared.isNotEmpty()) return declared
        val extension = file.extension
        if (extension != RT && extension != RS) return emptyList()
        val above = cratesAbove(file).ifEmpty { links[file]?.flatMap(::cratesAbove)?.distinct().orEmpty() }
        if (above.isNotEmpty()) return above
        return if (extension == RT) listOf(unlisted(file, isStandalone = true)) else emptyList()
    }

    private fun declaredOrLinked(file: VirtualFile): List<RattleCrate> =
        declaredCratesOf(file).ifEmpty { links[file]?.flatMap(::declaredCratesOf)?.distinct().orEmpty() }

    /** The crates of the nearest `lib.rt` or `main.rt` in the directories above [file], up to the root of the project. */
    private fun cratesAbove(file: VirtualFile): List<RattleCrate> {
        val top = roots.firstOrNull { VfsUtilCore.isAncestor(it, file, false) }
        var directory = file.parent
        while (directory != null) {
            val rootFiles = ROOT_NAMES.mapNotNull { name -> directory.findChild(name)?.takeIf { !it.isDirectory } }
            if (rootFiles.isNotEmpty()) {
                return rootFiles.flatMap { root -> declaredOrLinked(root).ifEmpty { listOf(unlisted(root, isStandalone = false)) } }.distinct()
            }
            if (directory == top) break
            directory = directory.parent
        }
        return emptyList()
    }

    /** Whether [file] is what a link among the sources of a crate leads to, and so no crate of its own. */
    internal fun isLinkedFromCrate(file: VirtualFile): Boolean = links[file]?.any { declaredCratesOf(it).isNotEmpty() } == true

    /** The crates that have [file] by a rule, or as a detected root. */
    internal fun declaredCratesOf(file: VirtualFile): List<RattleCrate> {
        val found = LinkedHashSet<RattleCrate>()
        byRoot[file]?.let(found::addAll)
        bySource[file]?.let(found::addAll)
        var directory = file.parent
        while (directory != null && directory !in packageDirectories) directory = directory.parent
        val sources = directory?.findChild("src")
        if (sources != null && VfsUtilCore.isAncestor(sources, file, true)) {
            // libraries first: where a library and a binary share `src/`, the modules are most often the library's
            byPackage[directory]?.let { crates -> found += crates.sortedBy { it.kind } }
        }
        return found.toList()
    }

    /** A crate for a file that the walk over the project did not reach, or that stands alone. */
    private fun unlisted(root: VirtualFile, isStandalone: Boolean): RattleCrate = unlisted.computeIfAbsent(root) { detected(root, isStandalone) }

    internal fun detected(root: VirtualFile, isStandalone: Boolean): RattleCrate {
        val name = if (isStandalone) root.nameWithoutExtension else crateDirectory(root).name
        val kind = if (!isStandalone && root.nameWithoutExtension == "lib") RattleCrate.Kind.LIBRARY else RattleCrate.Kind.BINARY
        return RattleCrate(
            name, kind, RattleCrate.Origin.Detected, root, root.path, this, null,
            isStandardLibrary = kind == RattleCrate.Kind.LIBRARY && name in LIBRARY_NAMES,
            isStandaloneFile = isStandalone,
        )
    }

    /** The directory of a detected crate: the one that holds `src/lib.rt`, or `lib.rt` itself. */
    private fun crateDirectory(root: VirtualFile): VirtualFile {
        val directory = root.parent ?: return root
        return if (directory.name == "src") directory.parent ?: directory else directory
    }

    /**
     * The libraries called [name] that a crate with no list of dependencies means, the first by path first: the
     * only one of that name, or of several those with the most directories in common with [from].
     */
    internal fun nearestLibraries(name: String, from: RattleCrate): List<RattleCrate> =
        nearest(librariesByName[name].orEmpty().filter { it !== from }, from.location)

    internal fun guessedDependencies(crate: RattleCrate): List<RattleCrate.Dependency> = librariesByName.keys.mapNotNull { name ->
        val found = nearestLibraries(name, crate)
        found.firstOrNull()?.let { RattleCrate.Dependency(name, it, found.drop(1), null, isTestOnly = false, isImplicit = false, isGuessed = true) }
    }

    private val reverse: Map<RattleCrate, Set<RattleCrate>> by lazy {
        val dependents = HashMap<RattleCrate, MutableSet<RattleCrate>>()
        for (crate in allCrates) {
            if (crate.origin is RattleCrate.Origin.Bazel) {
                for (dependency in crate.dependencies) {
                    dependents.getOrPut(dependency.crate) { LinkedHashSet() } += crate
                    for (alternative in dependency.alternatives) dependents.getOrPut(alternative) { LinkedHashSet() } += crate
                }
            } else {
                // a crate with no list of dependencies may name any library
                for (name in librariesByName.keys) {
                    for (library in nearestLibraries(name, crate)) dependents.getOrPut(library) { LinkedHashSet() } += crate
                }
            }
        }
        dependents
    }

    /**
     * The crates of [crates] that depend on [crate] directly. A file that is a crate of its own is not among them,
     * though it may name any library: a search for usages has to take such files too.
     */
    internal fun dependentsOf(crate: RattleCrate): Set<RattleCrate> = reverse[crate].orEmpty()

    companion object {
        private const val RT = "rt"
        private const val RS = "rs"

        /** The files that make a crate where no rule does; `lib.rt` is looked for first. */
        internal val ROOT_NAMES = listOf("lib.rt", "main.rt")

        /** compiler/resolve/src/definitions.rt `is_library` and `claims_to_be_library`. */
        private val LIBRARY_NAMES = setOf("core", "alloc", "std", "os", "access", "global", "heap")

        /** A model with no crates, for a project that is being closed. */
        val EMPTY = RattleCrateModel()

        /** Those of [candidates] that have the most leading directories in common with [path], in the order of their paths. */
        internal fun nearest(candidates: List<RattleCrate>, path: String?): List<RattleCrate> {
            if (candidates.size <= 1) return candidates
            val sorted = candidates.sortedBy { it.location }
            if (path == null) return sorted
            val directories = path.split('/')
            fun shared(crate: RattleCrate): Int {
                val other = crate.location.split('/')
                var count = 0
                while (count < directories.size && count < other.size && directories[count] == other[count]) count++
                return count
            }
            val most = sorted.maxOf(::shared)
            return sorted.filter { shared(it) == most }
        }
    }
}
