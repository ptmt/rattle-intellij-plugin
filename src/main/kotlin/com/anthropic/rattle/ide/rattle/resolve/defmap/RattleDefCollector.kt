package com.anthropic.rattle.ide.rattle.resolve.defmap

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.vfs.VirtualFile

/**
 * Builds the def map of one crate: `Collector` of `compiler/resolve/src/collect.rt`, `resolve_imports` of
 * `names/imports.rt` and `expand_sites` of `macros.rt` in one loop.
 *
 * 1. The files of the modules are read from the root down, and every item gets its name in its module.
 * 2. The imports are resolved until none makes progress: an import may go through another, and a glob brings
 *    what the module that it opens has by then.
 * 3. Every macro call among items and every derive whose macro is found is expanded, and what it writes is
 *    read as in 1. Then 2 again, until nothing expands.
 *
 * What differs from the compiler:
 * - Privacy does not stop a path: `use a::private` and `a::private` name the item. Only a glob leaves out the
 *   names that its module cannot see, as that is what decides which names it brings.
 * - Two items of one name in one module are both bound (the compiler reports the second). So are two globs
 *   that bring different things under one name.
 * - `cfg`: in a `.rt` file the only condition is `cfg(test)`, and it holds here: an IDE shows the tests. So
 *   every item of a `.rt` file is kept.
 * - The loose names of the Rust dialect (`core::lang::rust`, `names/loose.rt`) are not replaced.
 */
internal class RattleDefCollector(
    private val defMap: RattleDefMap,
    private val settings: Settings,
    private val treeOf: (VirtualFile) -> RattleItemTree,
    private val macroBackend: RattleMacroBackend?,
) {
    /** What the crate graph says of the crate. */
    class Settings(val isRustRoot: Boolean, val features: Collection<String>, val debugAssertions: Boolean)

    private class ImportRecord(val module: ModuleData, val visibility: Visibility, val import: TreeImport, val position: IntArray) {
        /** The targets that it brought the last time, in each namespace. */
        val brought = arrayOfNulls<List<Binding>>(Namespace.entries.size)
        var glob: DefTarget? = null
        val isResolved: Boolean get() = glob != null || brought.any { !it.isNullOrEmpty() }
    }

    private class PendingCall(
        val module: ModuleData,
        val handle: ItemHandle,
        val call: TreeMacroCall,
        val position: IntArray,
        val depth: Int,
        val outer: ExpansionData?,
        val argumentsOffset: Int,
    )

    private class PendingDerive(
        val module: ModuleData,
        val handle: ItemHandle,
        val text: String,
        val path: TreePath,
        val index: Int,
        val position: IntArray,
        val depth: Int,
    )

    private val imports = ArrayList<ImportRecord>()
    private var pendingCalls = ArrayList<PendingCall>()
    private var pendingDerives = ArrayList<PendingDerive>()
    private val modulesWithGlobs = LinkedHashSet<ModuleData>()
    private val globStamps = HashMap<ModuleData, Long>()
    private var expandedLength = 0L

    /** The folder that the files of the modules are looked for in, by the names of the modules from the root. */
    private var baseFolder: VirtualFile? = null

    // ---- entry points ---------------------------------------------------------------------------------------------

    /** The def map of a crate with this root file. */
    fun collectCrate(rootFile: VirtualFile) {
        val root = ModuleData(defMap, null, defMap.crateName, null, TreeSource.File(canonical(rootFile)), EMPTY, EMPTY)
        defMap.root = root
        defMap.modules += root
        baseFolder = rootFile.parent
        defMap.baseFolder = baseFolder
        val tree = collectFile(root, canonical(rootFile))
        setPreludes(tree)
        resolveAll()
    }

    /**
     * The def map of a file that no `mod` of its crate reaches: a module of its own, with the crate's
     * dependencies and preludes. Its `mod name;` are looked for as if it were declared where it lies.
     */
    fun collectDetached(file: VirtualFile) {
        val root = ModuleData(defMap, null, file.nameWithoutExtension, null, TreeSource.File(canonical(file)), EMPTY, EMPTY)
        defMap.root = root
        defMap.modules += root
        val stem = file.nameWithoutExtension
        baseFolder = if (stem == "lib" || stem == "main" || stem == "mod") file.parent else file.parent?.findChild(stem)
        defMap.baseFolder = baseFolder
        collectFile(root, canonical(file))
        setPreludes(null)
        resolveAll()
    }

    /** The def map of a crate whose root is missing or is not read: one module, of which nothing is known. */
    fun collectOpaque() {
        val root = ModuleData(defMap, null, defMap.crateName, null, null, EMPTY, EMPTY)
        root.isOpaque = true
        defMap.root = root
        defMap.modules += root
        defMap.isOpaque = true
        setPreludes(null)
    }

    private fun canonical(file: VirtualFile): VirtualFile = file.canonicalFile ?: file

    // ---- items ----------------------------------------------------------------------------------------------------

    private fun collectFile(module: ModuleData, file: VirtualFile): RattleItemTree {
        val tree = treeOf(file)
        defMap.fileTrees[file] = tree
        defMap.fileModules.putIfAbsent(file, module)
        module.file = file
        if (tree.innerAttrs.macroUse != null) module.hasMacroUse = true
        collectItems(module, tree, tree.items, TreeSource.File(file), EMPTY, module.position, 0, null)
        return tree
    }

    private fun collectItems(
        module: ModuleData,
        tree: RattleItemTree,
        items: List<TreeItem>,
        source: TreeSource,
        pathPrefix: IntArray,
        positionPrefix: IntArray,
        depth: Int,
        expansion: ExpansionData?,
    ) {
        for ((index, item) in items.withIndex()) {
            ProgressManager.checkCanceled()
            if (!holds(item.attrs.cfgs)) continue
            val handle = ItemHandle(source, pathPrefix + index)
            val position = positionPrefix + index
            when (item) {
                is TreeFunction -> {
                    val visibility = if (item.attrs.isTest) Visibility.Public else visibilityOf(module, item.visibility)
                    declare(module, item, handle, ItemKind.FUNCTION, visibility, Namespace.VALUES)
                }
                is TreeConst -> declare(module, item, handle, ItemKind.CONST, visibilityOf(module, item.visibility), Namespace.VALUES)
                is TreeStatic -> declare(module, item, handle, ItemKind.STATIC, visibilityOf(module, item.visibility), Namespace.VALUES)
                is TreeStruct -> {
                    val visibility = visibilityOf(module, item.visibility)
                    val target = declare(module, item, handle, ItemKind.STRUCT, visibility, Namespace.TYPES)
                    if (target != null) {
                        target.shape = item.shape
                        // "A constructor is as visible as its struct and each field. A struct with braces has none."
                        if (item.shape != FieldsShape.BLOCK) {
                            var least = visibility
                            for (written in item.fieldVisibilities) {
                                val ofField = visibilityOf(module, written)
                                if (ofField is Visibility.Within && ofField.module.canSee(least)) least = ofField
                            }
                            bind(module, Namespace.VALUES, target.name, target, least)
                        }
                    }
                    addDerives(module, handle, item.attrs, item.text, position, depth)
                }
                is TreeEnum -> {
                    declare(module, item, handle, ItemKind.ENUM, visibilityOf(module, item.visibility), Namespace.TYPES)
                    addDerives(module, handle, item.attrs, item.text, position, depth)
                }
                is TreeTrait -> declare(module, item, handle, ItemKind.TRAIT, visibilityOf(module, item.visibility), Namespace.TYPES)
                is TreeTypeAlias -> declare(module, item, handle, ItemKind.TYPE_ALIAS, visibilityOf(module, item.visibility), Namespace.TYPES)
                is TreeImpl -> {
                    defMap.impls += ImplEntry(handle, module)
                    // a named impl is a name of its module; several impls may share one name
                    val named = declare(module, item, handle, ItemKind.IMPL, visibilityOf(module, item.visibility), Namespace.TYPES)
                    // an impl with no name can be a lang item all the same: `#[lang = "clone_for_copy"] impl<T: Copy> Clone for T`
                    if (named == null) item.attrs.lang?.let { defMap.langItems.putIfAbsent(it, ItemTarget(handle, ItemKind.IMPL, module, "")) }
                }
                is TreeMod -> declareModule(module, tree, item, handle, position, depth, expansion)
                is TreeUse -> {
                    val visibility = visibilityOf(module, item.visibility)
                    for (import in item.imports) imports += ImportRecord(module, visibility, import, position)
                }
                is TreeExternCrate -> declareExternCrate(module, item)
                is TreeExternBlock -> for ((inner, member) in item.items.withIndex()) {
                    if (!holds(member.attrs.cfgs)) continue
                    val memberHandle = ItemHandle(source, pathPrefix + index + inner)
                    val visibility = visibilityOf(module, member.visibility)
                    when (member) {
                        is TreeFunction -> declare(module, member, memberHandle, ItemKind.FUNCTION, visibility, Namespace.VALUES)
                        is TreeStatic -> declare(module, member, memberHandle, ItemKind.STATIC, visibility, Namespace.VALUES)
                        is TreeTypeAlias -> declare(module, member, memberHandle, ItemKind.TYPE_ALIAS, visibility, Namespace.TYPES)
                        else -> {}
                    }
                }
                is TreeMacroDef -> defineMacro(module, item, handle, position)
                is TreeMacroCall -> {
                    val offset = if (expansion == null) -1 else tree.argumentsOffset(item)
                    pendingCalls += PendingCall(module, handle, item, position, depth, expansion, offset)
                }
                is TreeOther -> {}
            }
        }
    }

    /** Gives an item its name in [namespace] of its module, and notes its lang item. Returns null for an item with no name. */
    private fun declare(module: ModuleData, item: TreeItem, handle: ItemHandle, kind: ItemKind, visibility: Visibility, namespace: Namespace): ItemTarget? {
        val name = item.name ?: return null
        val target = ItemTarget(handle, kind, module, name)
        target.visibility = visibility
        defMap.items[handle] = target
        bind(module, namespace, name, target, visibility)
        item.attrs.lang?.let { defMap.langItems.putIfAbsent(it, target) }
        return target
    }

    private fun bind(module: ModuleData, namespace: Namespace, name: String, target: DefTarget, visibility: Visibility) {
        val scope = module.scope(namespace).explicit
        val binding = Binding(target, visibility, Binding.Origin.OWN)
        val existing = scope[name]
        scope[name] = if (existing == null) listOf(binding) else existing + binding
        module.version++
    }

    private fun declareModule(
        module: ModuleData,
        tree: RattleItemTree,
        item: TreeMod,
        handle: ItemHandle,
        position: IntArray,
        depth: Int,
        expansion: ExpansionData?,
    ) {
        val name = item.name ?: return
        if (module.depth >= MAX_MODULE_DEPTH) return
        val inline = item.items
        val child: ModuleData
        var file: VirtualFile? = null
        if (inline != null) {
            child = ModuleData(defMap, module, name, handle, handle.source, handle.path, position)
        } else {
            // the same module declared twice, as under two conditions: the first declaration stands for both
            if (module.children[name]?.isInline == false) return
            file = moduleFile(module, name)
            val isRead = file != null && file.extension == "rt" && canonical(file) !in defMap.fileTrees
            child = ModuleData(defMap, module, name, handle, if (isRead) TreeSource.File(canonical(file)) else null, EMPTY, position)
            // a `.rs` file is in the Rust dialect, which is not read: the module is there, its items are not known
            child.isOpaque = !isRead
        }
        child.hasMacroUse = item.attrs.macroUse != null || item.innerAttrs.macroUse != null
        defMap.modules += child
        module.children.putIfAbsent(name, child)
        bind(module, Namespace.TYPES, name, ModuleTarget(child), visibilityOf(module, item.visibility))
        item.attrs.lang?.let { lang ->
            defMap.langItems.putIfAbsent(lang, ModuleTarget(child))
            if (lang == "prelude") defMap.prelude = child
        }
        when {
            inline != null -> {
                defMap.inlineModules[handle] = child
                collectItems(child, tree, inline, handle.source, handle.path, position, depth, expansion)
            }
            child.isOpaque -> if (file == null) defMap.missingFiles += child.pathText else defMap.foreignFiles += file
            else -> collectFile(child, canonical(file!!))
        }
    }

    /** The file of `mod name;` in [parent], see [RattleDefMap.moduleFile]; what was found is noted in the def map. */
    private fun moduleFile(parent: ModuleData, name: String): VirtualFile? {
        val base = baseFolder ?: return null
        val names = ArrayList<String>()
        names += name
        var current: ModuleData? = parent
        while (current != null && current.parent != null) {
            names += current.name
            current = current.parent
        }
        names.reverse()
        val path = names.joinToString("/")
        val file = RattleDefMap.moduleFile(base, path)
        defMap.moduleFiles += path to file
        return file
    }

    private fun declareExternCrate(module: ModuleData, item: TreeExternCrate) {
        val crateName = item.crateName ?: return
        val alias = item.alias ?: crateName
        val root = if (crateName == "self") {
            if (alias == "self") return
            RattleNameLookup.crateRoot(module)
        } else {
            defMap.dependency(crateName)?.root ?: return
        }
        if (alias != "_") bind(module, Namespace.TYPES, alias, ModuleTarget(root), visibilityOf(module, item.visibility))
        if (!module.isRoot) return
        val macroUse = item.attrs.macroUse
        val entry = when {
            macroUse == null -> ExternCrateEntry(alias, root, false, emptyList())
            // "That name may stand for `std`, which has more."
            crateName == "alloc" && macroUse.isEmpty() -> ExternCrateEntry(alias, root, false, listOf("format", "vec"))
            else -> ExternCrateEntry(alias, root, macroUse.isEmpty(), macroUse)
        }
        defMap.externCrates += entry
    }

    /** `Names::define_rules`, and for `#[macro_export]` the name in the root that a path can reach. */
    private fun defineMacro(module: ModuleData, item: TreeMacroDef, handle: ItemHandle, position: IntArray) {
        val name = item.name ?: return
        val target = ItemTarget(handle, ItemKind.MACRO, module, name)
        defMap.items[handle] = target
        var scope = module
        while (scope.hasMacroUse) scope = scope.parent ?: break
        defMap.macroRules.byName.getOrPut(name) { ArrayList(1) } += MacroRulesDef(target, module, scope, position)
        if (item.attrs.isMacroExport) bind(defMap.root, Namespace.MACROS, name, target, Visibility.Public)
    }

    private fun addDerives(module: ModuleData, handle: ItemHandle, attrs: TreeAttrs, text: String?, position: IntArray, depth: Int) {
        if (text == null) return
        for ((index, path) in attrs.derives.withIndex()) {
            pendingDerives += PendingDerive(module, handle, text, path, index, position, depth)
        }
    }

    // ---- visibility and conditions --------------------------------------------------------------------------------

    /** `visibility` of `collect.rt`: a private item is seen in its module, a restricted one in a module around it. */
    private fun visibilityOf(module: ModuleData, written: TreeVisibility): Visibility = when (written.kind) {
        TreeVisibility.Kind.PUBLIC -> Visibility.Public
        TreeVisibility.Kind.PRIVATE, TreeVisibility.Kind.SELF -> Visibility.Within(module)
        TreeVisibility.Kind.CRATE -> Visibility.Within(defMap.root)
        TreeVisibility.Kind.SUPER -> Visibility.Within(module.parent ?: module)
        TreeVisibility.Kind.IN -> Visibility.Within(enclosingModule(module, written.path) ?: defMap.root)
    }

    /** `enclosing_module`: the module that `pub(in path)` names, which is [module] or one around it. */
    private fun enclosingModule(module: ModuleData, path: List<String>): ModuleData? {
        var found = module
        var mayClimb = true
        for ((index, name) in path.withIndex()) {
            found = when {
                name == "crate" && index == 0 -> defMap.root
                name == "self" && index == 0 -> module
                name == "super" && mayClimb -> found.parent ?: return null
                index == 0 -> return null
                else -> {
                    // the child of `found` that holds the module
                    var current = module
                    while (true) {
                        val parent = current.parent ?: break
                        if (parent === found) break
                        current = parent
                    }
                    if (current.parent !== found || current.name != name) return null
                    current
                }
            }
            mayClimb = name == "self" || name == "super"
        }
        return found
    }

    /**
     * Whether the conditions of an item hold. In a `.rt` file the only condition is `test` (`conditions.rt`:
     * "Otherwise the only condition is `test`, on an item"), and it holds here; so everything is kept.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun holds(cfgs: List<String>): Boolean = true

    // ---- preludes -------------------------------------------------------------------------------------------------

    /**
     * `core`'s prelude is the module with `#[lang = "prelude"]` of this crate or of a crate that it depends on.
     * `std::prelude` applies only where the crate depends on `std`, and `std::prelude::unconfined` comes before
     * it where the crate is unconfined by default: its root is in the Rust dialect and its `main` has no clause
     * (`Definitions::is_unconfined`, `Names::set_std_preludes`).
     */
    private fun setPreludes(rootTree: RattleItemTree?) {
        if (defMap.prelude == null) {
            defMap.prelude = defMap.dependency("core")?.prelude ?: defMap.dependency("std")?.prelude
        }
        val std = defMap.dependency("std") ?: return
        val prelude = std.root.children["prelude"] ?: return
        val isRust = settings.isRustRoot || rootTree?.innerAttrs?.dialect == "Rust"
        val mainHasClause = rootTree?.items?.any { it is TreeFunction && it.name == "main" && it.hasClauses } == true
        val unconfined = if (isRust && !mainHasClause) prelude.children["unconfined"] else null
        defMap.stdPreludes = listOfNotNull(unconfined, prelude)
    }

    // ---- imports and expansion ------------------------------------------------------------------------------------

    private fun resolveAll() {
        var rounds = 0
        do {
            rounds += resolveImports()
        } while (expandPending() && rounds < MAX_ROUNDS)
        defMap.rounds = rounds
        defMap.importCount = imports.size
        defMap.unresolvedImports = imports.filter { !it.isResolved }.map { it.import.path.toString() + (if (it.import.isGlob) "::*" else "") }
        for (call in pendingCalls) {
            val reason = if (macroBackend == null) "no macro engine" else "no macro with this name is in scope"
            defMap.failedExpansions += FailedExpansion(call.handle, -1, call.call.path.toString(), reason)
        }
        deriveTraits()
    }

    /**
     * The derives that name no macro name a trait. The compiler derives it if it is one of the library's traits
     * that can be derived, which are lang items; the impl has no names that a later import could need, so this
     * comes last.
     */
    private fun deriveTraits() {
        val backend = macroBackend ?: return
        for (derive in pendingDerives) {
            ProgressManager.checkCanceled()
            val found = RattleNameLookup.resolve(derive.module, derive.path, Namespace.TYPES) as? LookupResult.Found ?: continue
            val trait = found.bindings.firstNotNullOfOrNull { binding -> (binding.target as? ItemTarget)?.takeIf { it.kind == ItemKind.TRAIT } } ?: continue
            if (trait.owner.defMap.treeItem(trait.handle)?.attrs?.lang == null) continue
            val written = backend.traitDerive(derive.path.toString(), derive.text) ?: continue
            write(TreeSource.Expansion(derive.handle, derive.index), null, derive.module, derive.position, derive.depth, derive.path, written)
        }
        pendingDerives = ArrayList()
    }

    /** "An import may go through another, so this goes round until none makes progress." Returns the number of rounds. */
    private fun resolveImports(): Int {
        var rounds = 0
        while (rounds < MAX_ROUNDS) {
            rounds++
            var changed = false
            for (import in imports) {
                ProgressManager.checkCanceled()
                if (resolveImport(import)) changed = true
            }
            if (propagateGlobs()) changed = true
            if (!changed) break
        }
        return rounds
    }

    private fun resolveImport(record: ImportRecord): Boolean {
        val module = record.module
        val import = record.import
        if (import.isGlob) {
            val found = RattleNameLookup.resolve(module, import.path, Namespace.TYPES) as? LookupResult.Found ?: return false
            val target = found.bindings.firstOrNull { it.target is ModuleTarget || (it.target as? ItemTarget)?.kind == ItemKind.ENUM }?.target
                ?: return false
            if (target == record.glob || (target is ModuleTarget && target.module === module)) return false
            if (record.glob != null) module.globs.removeIf { it.from == record.glob && it.visibility == record.visibility }
            record.glob = target
            module.globs += GlobImport(target, record.visibility)
            modulesWithGlobs += module
            globStamps.remove(module)
            return true
        }
        var changed = false
        val name = import.boundName
        for (namespace in Namespace.entries) {
            // `a::{self}` brings the module or the type, and no value or macro of that name
            if (import.isSelf && namespace != Namespace.TYPES) continue
            val found = if (namespace == Namespace.MACROS && import.path.segments.size == 1 && !import.path.isAbsolute) {
                lentByName(record)
            } else {
                (RattleNameLookup.resolve(module, import.path, namespace) as? LookupResult.Found)?.bindings ?: emptyList()
            }
            // "An import doesn't see the name that it binds itself."
            val others = found.filter { it.import !== record }
            if (others.isEmpty() && found.isNotEmpty()) continue
            val earlier = record.brought[namespace.ordinal] ?: emptyList()
            if (sameTargets(earlier, others)) continue
            val bindings = RattleNameLookup.distinct(others).map {
                Binding(it.target, narrower(it.visibility, record.visibility), Binding.Origin.IMPORT, record)
            }
            record.brought[namespace.ordinal] = bindings
            when {
                name != null -> setImported(module, namespace, name, record, bindings)
                namespace == Namespace.TYPES -> module.unnamed = module.unnamed.filter { it.import !== record } + bindings
            }
            module.version++
            changed = true
        }
        return changed
    }

    /**
     * `use name;` of a macro: `follow_macro` of `names/imports/follow.rt`. A `macro_rules!` that the module sees
     * by its place in the text becomes a name of the module, which a path can then reach. "Only an exported
     * `macro_rules!` can be passed on to another crate": any other is seen within its crate.
     */
    private fun lentByName(record: ImportRecord): List<Binding> {
        // what the name means as a path, without what this very import made of it
        val name = record.import.path.segments[0]
        val module = record.module
        val own = module.macros.explicit[name]?.filter { it.import !== record }
        val byPath = when {
            RattleNameLookup.isKeyword(name) -> return emptyList()
            !own.isNullOrEmpty() -> own
            else -> module.macros.globbed[name] ?: RattleNameLookup.fallback(module, name, Namespace.MACROS)
        }
        val macro = RattleNameLookup.macroWithRules(module, name, record.position, RattleNameLookup.firstMacro(byPath)) ?: return emptyList()
        val definition = macro.owner.defMap.treeItem(macro.handle) as? TreeMacroDef
        val visibility = if (definition?.attrs?.isMacroExport == true) Visibility.Public else Visibility.Within(macro.owner.defMap.root)
        return listOf(Binding(macro, visibility, Binding.Origin.OWN))
    }

    private fun setImported(module: ModuleData, namespace: Namespace, name: String, record: ImportRecord, bindings: List<Binding>) {
        val scope = module.scope(namespace).explicit
        val kept = scope[name]?.filter { it.import !== record } ?: emptyList()
        val merged = if (kept.isEmpty()) bindings else kept + bindings.filter { added -> kept.none { it.target == added.target } }
        if (merged.isEmpty()) scope.remove(name) else scope[name] = merged
    }

    private fun sameTargets(first: List<Binding>, second: List<Binding>): Boolean {
        if (first.size != second.size) return false
        for (index in first.indices) if (first[index].target != second[index].target) return false
        return true
    }

    /** `Names::is_at_least` */
    private fun isAtLeast(wider: Visibility, narrower: Visibility): Boolean = when (narrower) {
        Visibility.Public -> wider == Visibility.Public
        is Visibility.Within -> narrower.module.canSee(wider)
    }

    /** A name that an import or a glob brings is no more visible than the import, and no more than what it names. */
    private fun narrower(ofName: Visibility, ofImport: Visibility): Visibility = if (isAtLeast(ofName, ofImport)) ofImport else ofName

    /**
     * Writes into every module what its globs bring: "A glob brings each name that its module can see, and makes
     * it no more visible than itself" (`names/globs.rt`). Globs may form a cycle, so the caller goes round until
     * nothing changes. Returns true if a module got other names than it had.
     */
    private fun propagateGlobs(): Boolean {
        var changed = false
        for (module in modulesWithGlobs) {
            ProgressManager.checkCanceled()
            var stamp = module.globs.size.toLong()
            for (glob in module.globs) (glob.from as? ModuleTarget)?.let { stamp += it.module.version.toLong() shl 8 }
            if (globStamps[module] == stamp) continue
            globStamps[module] = stamp
            var moduleChanged = false
            for (namespace in Namespace.entries) {
                val brought = HashMap<String, List<Binding>>()
                for (glob in module.globs) {
                    when (val from = glob.from) {
                        is ModuleTarget -> if (from.module !== module) {
                            from.module.scope(namespace).forEach { name, bindings -> addBrought(brought, module, name, bindings, glob.visibility) }
                        }
                        is ItemTarget -> for (variant in RattleNameLookup.variants(from, null, namespace)) {
                            addBrought(brought, module, (variant.target as VariantTarget).name, listOf(variant), glob.visibility)
                        }
                        is VariantTarget -> {}
                    }
                }
                val scope = module.scope(namespace)
                if (!sameNames(scope.globbed, brought)) {
                    scope.globbed = brought
                    moduleChanged = true
                }
            }
            val unnamed = ArrayList<Binding>()
            for (glob in module.globs) {
                val from = (glob.from as? ModuleTarget)?.module ?: continue
                if (from === module) continue
                for (binding in from.unnamed + from.globbedUnnamed) {
                    if (module.canSee(binding.visibility) && unnamed.none { it.target == binding.target }) {
                        unnamed += Binding(binding.target, narrower(binding.visibility, glob.visibility), binding.origin)
                    }
                }
            }
            if (!sameTargets(module.globbedUnnamed, unnamed)) {
                module.globbedUnnamed = unnamed
                moduleChanged = true
            }
            if (moduleChanged) {
                module.version++
                changed = true
            }
        }
        return changed
    }

    private fun addBrought(brought: HashMap<String, List<Binding>>, module: ModuleData, name: String, bindings: List<Binding>, ofGlob: Visibility) {
        var passed: List<Binding> = bindings
        // most names pass as they are, and then the list of the module that has them is shared
        if (bindings.any { !module.canSee(it.visibility) || narrower(it.visibility, ofGlob) != it.visibility }) {
            passed = bindings.filter { module.canSee(it.visibility) }.map {
                val visibility = narrower(it.visibility, ofGlob)
                if (visibility == it.visibility) it else Binding(it.target, visibility, it.origin)
            }
            if (passed.isEmpty()) return
        }
        val existing = brought[name]
        if (existing == null) {
            brought[name] = passed
            return
        }
        // two globs bring the name: one meaning if they agree, and both if they do not
        val merged = ArrayList(existing)
        for (binding in passed) {
            val index = merged.indexOfFirst { it.target == binding.target }
            if (index < 0) {
                merged += binding
            } else if (isAtLeast(binding.visibility, merged[index].visibility) && binding.visibility != merged[index].visibility) {
                merged[index] = binding
            }
        }
        brought[name] = merged
    }

    private fun sameNames(first: Map<String, List<Binding>>, second: Map<String, List<Binding>>): Boolean {
        if (first.size != second.size) return false
        for ((name, bindings) in first) {
            val other = second[name] ?: return false
            if (bindings === other) continue
            if (bindings.size != other.size) return false
            for (index in bindings.indices) {
                if (bindings[index].target != other[index].target || bindings[index].visibility != other[index].visibility) return false
            }
        }
        return true
    }

    /**
     * Expands the calls and the derives whose macro is found now. "A site whose macro isn't defined yet waits":
     * another expansion may define it. Returns true if something was expanded.
     */
    private fun expandPending(): Boolean {
        val backend = macroBackend ?: return false
        var expanded = false
        val calls = pendingCalls
        pendingCalls = ArrayList()
        for (call in calls) {
            ProgressManager.checkCanceled()
            val macro = RattleNameLookup.resolveMacro(call.module, call.call.path, call.position)
            if (macro == null) {
                pendingCalls += call
                continue
            }
            defMap.resolvedCalls[call.handle] = macro
            expanded = true
            val definition = macro.owner.defMap.treeItem(macro.handle) as? TreeMacroDef
            if (definition == null) {
                fail(call.handle, -1, call.call.path, "the rules of the macro are not found")
                continue
            }
            val request = MacroRequest(
                macro, definition.rulesText, definition.attrs.macroDeriveAttributes ?: emptyList(), false, call.call.argumentsText,
                call.module, call.outer, call.argumentsOffset, call.position,
            )
            write(TreeSource.Expansion(call.handle), macro, call.module, call.position, call.depth, call.call.path, backend.expand(request))
        }
        val derives = pendingDerives
        pendingDerives = ArrayList()
        for (derive in derives) {
            ProgressManager.checkCanceled()
            val source = TreeSource.Expansion(derive.handle, derive.index)
            val name = derive.path.segments.last()
            if (name == "prove") continue
            if (backend.isBuiltinDerive(name)) {
                val written = backend.builtinDerive(name, derive.text, derive.module)
                if (written != null) {
                    write(source, null, derive.module, derive.position, derive.depth, derive.path, written)
                    expanded = true
                }
                continue
            }
            val macro = RattleNameLookup.resolveMacro(derive.module, derive.path, derive.position)
            val definition = macro?.let { it.owner.defMap.treeItem(it.handle) as? TreeMacroDef }
            if (macro == null || definition == null || !backend.hasDeriveRules(macro, definition)) {
                // "A derive is left to be resolved as a trait" when no macro has its name; one may yet be written
                pendingDerives += derive
                continue
            }
            val helpers = definition.attrs.macroDeriveAttributes ?: emptyList()
            val request = MacroRequest(macro, definition.rulesText, helpers, true, derive.text, derive.module, null, -1, derive.position)
            write(source, macro, derive.module, derive.position, derive.depth, derive.path, backend.expand(request))
            expanded = true
        }
        return expanded
    }

    /** Reads what a call or a derive wrote, as one more source of its module. */
    private fun write(
        source: TreeSource.Expansion,
        macro: ItemTarget?,
        module: ModuleData,
        position: IntArray,
        depth: Int,
        path: TreePath,
        outcome: MacroOutcome,
    ) {
        when (outcome) {
            is MacroOutcome.Failed -> fail(source.site, source.derive, path, outcome.reason)
            is MacroOutcome.Expanded -> {
                expandedLength += outcome.text.length
                when {
                    depth >= MAX_EXPANSION_DEPTH -> fail(source.site, source.derive, path, "macros nest too deeply here")
                    expandedLength > MAX_EXPANDED_LENGTH -> fail(source.site, source.derive, path, "the expansions of the crate are too large")
                    else -> {
                        val tree = RattleItemTreeBuilder.build(outcome.text)
                        val data = ExpansionData(source, macro, outcome.text, tree, outcome.result, module, position, depth + 1)
                        defMap.expansions[source] = data
                        collectItems(module, tree, tree.items, source, EMPTY, position, depth + 1, data)
                    }
                }
            }
        }
    }

    private fun fail(site: ItemHandle, derive: Int, path: TreePath, reason: String) {
        defMap.failedExpansions += FailedExpansion(site, derive, path.toString(), reason)
    }

    private companion object {
        val EMPTY = IntArray(0)
        const val MAX_ROUNDS = 200
        const val MAX_MODULE_DEPTH = 64

        /** The compiler's `max_macro_depth` counts rounds; this counts how deeply calls nest. */
        const val MAX_EXPANSION_DEPTH = 128

        /** How many characters the expansions of one crate may have; the compiler has `max_expanded_bytes`. */
        const val MAX_EXPANDED_LENGTH = 64L * 1024 * 1024
    }
}
