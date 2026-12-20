package com.anthropic.rattle.ide.rattle.resolve.defmap

import com.intellij.openapi.vfs.VirtualFile

/**
 * Where a list of items is written: a file, or the text that a macro call or a derive expands to. An expansion
 * is named by the item that it stands for, so it can be made again whenever its PSI is wanted.
 */
sealed class TreeSource {
    class File(val file: VirtualFile) : TreeSource() {
        override fun equals(other: Any?): Boolean = other is File && other.file == file
        override fun hashCode(): Int = file.hashCode()
        override fun toString(): String = file.path
    }

    /**
     * What [site] expands to. [site] is a macro call among items when [derive] is -1; otherwise it is a struct or
     * an enum, and the expansion is what the derive number [derive] of its `#[derive(..)]` paths adds next to it.
     */
    class Expansion(val site: ItemHandle, val derive: Int = -1) : TreeSource() {
        private val hash = site.hashCode() * 31 + derive

        override fun equals(other: Any?): Boolean = other is Expansion && other.derive == derive && other.site == site
        override fun hashCode(): Int = hash
        override fun toString(): String = if (derive < 0) "$site!" else "$site#derive$derive"
    }
}

/**
 * An item by its place: the position among the items of its [source], and for an item in the braces of a module
 * or of an `extern` block, the positions down to it. It holds no PSI and no text offset, so it stays right while
 * the bodies of functions change, and the PSI can be found again at any time.
 */
class ItemHandle(val source: TreeSource, val path: IntArray) {
    private val hash = source.hashCode() * 31 + path.contentHashCode()

    override fun equals(other: Any?): Boolean =
        other is ItemHandle && other.hash == hash && other.path.contentEquals(path) && other.source == source

    override fun hashCode(): Int = hash
    override fun toString(): String = "$source${path.joinToString("") { "[$it]" }}"
}

/** What an item of a def map is: `Sort` and `ItemKind` of the compiler, as far as names tell them apart. */
enum class ItemKind { FUNCTION, CONST, STATIC, STRUCT, ENUM, TRAIT, TYPE_ALIAS, IMPL, MACRO }

/** What a name refers to: `Target` of `compiler/resolve/src/names/binding.rt`. */
sealed class DefTarget

/** A module, or the root of a crate. */
class ModuleTarget(val module: ModuleData) : DefTarget() {
    override fun equals(other: Any?): Boolean = other is ModuleTarget && other.module === module
    override fun hashCode(): Int = System.identityHashCode(module)
    override fun toString(): String = "mod ${module.pathText}"
}

/** An item. [owner] is the module that declares it; two targets are the same item when their handles are. */
class ItemTarget(val handle: ItemHandle, val kind: ItemKind, val owner: ModuleData, val name: String) : DefTarget() {
    /** For a struct: how its fields are written. A unit or a tuple struct is a value too. */
    var shape: FieldsShape = FieldsShape.BLOCK

    /** How far the item is seen. A variant is as visible as its enum. */
    var visibility: Visibility = Visibility.Public

    override fun equals(other: Any?): Boolean = other is ItemTarget && other.handle == handle
    override fun hashCode(): Int = handle.hashCode()
    override fun toString(): String = "$kind $name"
}

/** A variant of an enum, by its position among the variants. */
class VariantTarget(val enum: ItemTarget, val index: Int, val name: String, val shape: FieldsShape) : DefTarget() {
    override fun equals(other: Any?): Boolean = other is VariantTarget && other.index == index && other.enum == enum
    override fun hashCode(): Int = enum.hashCode() * 31 + index
    override fun toString(): String = "variant ${enum.name}::$name"
}

/** How far a name is seen: `Visibility` of `compiler/types`. */
sealed class Visibility {
    data object Public : Visibility()

    /** In [module] and the modules inside it. */
    class Within(val module: ModuleData) : Visibility() {
        override fun equals(other: Any?): Boolean = other is Within && other.module === module
        override fun hashCode(): Int = System.identityHashCode(module)
    }
}

/** A name of a module in one namespace: `Binding` of the compiler. */
class Binding(
    val target: DefTarget,
    val visibility: Visibility,
    val origin: Origin,
    /** The `use` that made it, for a name that an import brings. */
    internal val import: Any? = null,
) {
    /** How a module got the name: it declares the item, or a `use` names it. What a glob brings is in [ModuleScope.globbed]. */
    enum class Origin { OWN, IMPORT }

    override fun toString(): String = "$target ($origin)"
}

/** A `use from::*` of a module: what it opens, and how far the names that it brings are seen. */
class GlobImport(val from: DefTarget, val visibility: Visibility)

/**
 * The names of a module in one namespace. Those that the module declares or imports by name hide those that
 * its globs bring (`Names::member` of the compiler: "one of a module's own names, or else one that its globs
 * bring"), so the two are kept apart, and a lookup tries one table and then the other.
 */
class ModuleScope {
    val explicit = HashMap<String, List<Binding>>()
    var globbed: Map<String, List<Binding>> = emptyMap()

    operator fun get(name: String): List<Binding> = explicit[name] ?: globbed[name] ?: emptyList()

    /** Every name with what it means; a name of [explicit] hides the same name of [globbed]. */
    fun forEach(action: (String, List<Binding>) -> Unit) {
        for ((name, bindings) in explicit) action(name, bindings)
        for ((name, bindings) in globbed) if (name !in explicit) action(name, bindings)
    }

    val names: Set<String> get() = if (globbed.isEmpty()) explicit.keys else explicit.keys + globbed.keys
}

/**
 * One module of a crate, or a root: its names in the three namespaces. The names that globs bring are written
 * into tables too (the compiler looks them up through the globs each time, `names/globs.rt`; the result is the
 * same), so what a name means in a module is a lookup or two.
 */
class ModuleData(
    val defMap: RattleDefMap,
    val parent: ModuleData?,
    val name: String,
    /** The `mod` item that declares it; null for the root of a crate and for a detached file. */
    val declaration: ItemHandle?,
    /** Where its items are written, and for `mod name { .. }` the index path of the `mod` item there. */
    val source: TreeSource?,
    val itemsPath: IntArray,
    /** The place of its declaration in the text of the crate, see [MacroRulesScope]. */
    val position: IntArray,
) {
    /** The file with its items. Null for `mod name { .. }`, for a module whose file is missing or is a `.rs` file. */
    var file: VirtualFile? = null

    /** True when its items are not known: its file is missing, or is in the Rust dialect and is not read. */
    var isOpaque: Boolean = false

    /** True for `mod name { .. }`. */
    val isInline: Boolean get() = itemsPath.isNotEmpty()

    /** True with `#[macro_use]`: the module above sees its `macro_rules!` too. */
    var hasMacroUse: Boolean = false

    val types = ModuleScope()
    val values = ModuleScope()
    val macros = ModuleScope()

    /** What `use path as _` brings: traits whose methods can be called, with no name. */
    var unnamed: List<Binding> = emptyList()

    /** The same from the globs of the module. */
    var globbedUnnamed: List<Binding> = emptyList()

    /** The globs of the module that are resolved. */
    val globs = ArrayList<GlobImport>()

    /** The modules that it declares, by name. */
    val children = LinkedHashMap<String, ModuleData>()

    /** Counts the changes of the tables, so that a glob copies again only what changed. */
    internal var version = 0

    /** The traits that the module names and those of the preludes, found when first asked for; the map does not change after it is built. */
    @Volatile
    internal var traitsInScope: List<ItemTarget>? = null

    val depth: Int = if (parent == null) 0 else parent.depth + 1

    val isRoot: Boolean get() = parent == null

    /** `core::option` */
    val pathText: String get() = if (parent == null) name else parent.pathText + "::" + name

    fun scope(namespace: Namespace): ModuleScope = when (namespace) {
        Namespace.TYPES -> types
        Namespace.VALUES -> values
        Namespace.MACROS -> macros
    }

    fun get(namespace: Namespace, name: String): List<Binding> = scope(namespace)[name]

    /** Whether this module is [other] or inside it. */
    fun isInside(other: ModuleData): Boolean {
        var module: ModuleData? = this
        while (module != null) {
            if (module === other) return true
            if (module.depth <= other.depth) return false
            module = module.parent
        }
        return false
    }

    /** `Names::can_see`: whether code in this module sees a name with [visibility]. */
    fun canSee(visibility: Visibility): Boolean = when (visibility) {
        Visibility.Public -> true
        is Visibility.Within -> isInside(visibility.module)
    }

    override fun toString(): String = "${defMap.crateName}: $pathText"
}

/** One `macro_rules!` in the text of a crate: `Definition` of `compiler/resolve/src/names/rules.rt`. */
class MacroRulesDef(
    val target: ItemTarget,
    /** The module that it is written in. */
    val module: ModuleData,
    /** The outermost module that sees it: [module], or a module above it as far as `#[macro_use]` reaches. */
    val scope: ModuleData,
    /** Its place in the text of the crate. */
    val position: IntArray,
)

/**
 * The textual scope of `macro_rules!` (`Rules` of the compiler): a macro is seen in its module and in the modules
 * inside it; `#[macro_use]` on a module widens that to its parent. Order matters only when several macros of one
 * name are seen, and then a call means the last one that is defined before it.
 *
 * A place in the text of a crate is a list of positions: that of an item among the items of the root, then that
 * of an item inside it, and so on, through `mod name;` into the file of the module, and through a macro call into
 * its expansion. Two places are compared item by item; a place inside another is neither before nor after it.
 */
class MacroRulesScope {
    val byName = HashMap<String, MutableList<MacroRulesDef>>()

    fun named(name: String): List<MacroRulesDef> = byName[name] ?: emptyList()

    /** `Names::rules_in`: the definitions called [name] that [module] sees. */
    fun visibleIn(module: ModuleData, name: String): List<MacroRulesDef> {
        val all = byName[name] ?: return emptyList()
        return all.filter { module.isInside(it.scope) }
    }

    companion object {
        /** `Rules::is_before` */
        fun isBefore(first: IntArray, second: IntArray): Boolean {
            val shared = minOf(first.size, second.size)
            for (index in 0 until shared) {
                if (first[index] != second[index]) return first[index] < second[index]
            }
            return false
        }

        /** `Names::last_before`: the last of [definitions] that is defined before [place]. */
        fun lastBefore(definitions: List<MacroRulesDef>, place: IntArray): MacroRulesDef? {
            var last: MacroRulesDef? = null
            for (definition in definitions) {
                if (isBefore(definition.position, place) && (last == null || !isBefore(definition.position, last.position))) {
                    last = definition
                }
            }
            return last
        }
    }
}

/** What a macro call among items, or a derive, expands to, as the collector made it. */
class ExpansionData(
    val source: TreeSource.Expansion,
    /** The macro; null for a derive that the compiler has built in. */
    val macro: ItemTarget?,
    val text: String,
    val tree: RattleItemTree,
    /** The engine's result, with the map between the call and the text. Null for a built-in derive. */
    val result: Any?,
    /** The module that the items of the expansion belong to. */
    val module: ModuleData,
    /** The place of the call in the text of the crate. */
    val position: IntArray,
    /** How many calls deep it is. */
    val depth: Int,
)

/** A call among items that was not expanded, and why. */
class FailedExpansion(val site: ItemHandle, val derive: Int, val path: String, val reason: String)

/** An `impl` block of a crate. */
class ImplEntry(val handle: ItemHandle, val module: ModuleData)

/** A name of an `extern crate` of the root, which every module of the crate can use: `ExternCrate` of the compiler. */
class ExternCrateEntry(val name: String, val root: ModuleData, val lendsAllMacros: Boolean, val lentMacros: List<String>)

/**
 * The names of one crate: its modules with what each declares and imports, its impl blocks, its lang items and
 * its macros. It is what `Names` and `Definitions` of `compiler/resolve` hold after `resolve_imports` and
 * `expand_sites`, without the items themselves, which stay in the PSI.
 *
 * A def map holds no PSI. It refers to the def maps of the crates that its crate depends on, and is thrown away
 * with them.
 */
class RattleDefMap(
    /** `RattleCrate.id`, or for a detached file the id of its crate with the path of the file. */
    val crateId: String,
    val crateName: String,
    /** A number that only this crate has, for the name that stands for its `$crate` in expansions. */
    val number: Int,
    /** What `name::`, `::name` and `extern crate name` mean in this crate: `RattleCrate.dependency`. */
    @Volatile private var dependencyResolver: (String) -> RattleDefMap?,
) {
    private val resolvedDependencies = java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<RattleDefMap>>()
    private val byNumber = java.util.concurrent.ConcurrentHashMap<Int, RattleDefMap>()

    /**
     * The def map of the crate that this one calls [name], or null. Only direct dependencies are found, as in
     * `Names::given_crate` of the compiler. The map is built when it is first asked for.
     */
    fun dependency(name: String): RattleDefMap? {
        resolvedDependencies[name]?.let { return it.orElse(null) }
        val found = dependencyResolver(name)
        return (resolvedDependencies.putIfAbsent(name, java.util.Optional.ofNullable(found)) ?: java.util.Optional.ofNullable(found)).orElse(null)
    }

    /** The def maps that were asked for so far; this map is stale when one of them is. */
    val usedDependencies: Collection<RattleDefMap> get() = resolvedDependencies.values.mapNotNull { it.orElse(null) }

    /** The names of crates that were asked for so far, each with what it meant; null for a name of no crate. */
    val usedDependencyNames: Map<String, RattleDefMap?> get() = resolvedDependencies.mapValues { it.value.orElse(null) }

    /**
     * Gives the map the crate of a later reading of the crates, which is the same crate: the names that were
     * not asked for yet are asked of it from now on.
     */
    fun rebind(resolver: (String) -> RattleDefMap?) {
        dependencyResolver = resolver
    }

    /** The folder that the files of the modules are looked for in, and for each `mod name;` the file that was found. */
    var baseFolder: VirtualFile? = null
    val moduleFiles = ArrayList<Pair<String, VirtualFile?>>()

    /** The def map of the crate with this [number]: this one, or one that it depends on, directly or not. */
    fun withNumber(number: Int): RattleDefMap? {
        if (number == this.number) return attachedTo ?: this
        byNumber[number]?.let { return it }
        val seen = HashSet<RattleDefMap>()
        val pending = ArrayDeque<RattleDefMap>()
        pending += this
        while (pending.isNotEmpty()) {
            val map = pending.removeFirst()
            if (!seen.add(map)) continue
            if (map.number == number) {
                byNumber[number] = map
                return map
            }
            pending += map.usedDependencies
        }
        return null
    }

    /** True for a crate whose root is missing or is a `.rs` file: its names are not known. */
    var isOpaque: Boolean = false

    /** What the build chooses for the crate, as far as `cfg!` and `env!` of a macro can see it. */
    var features: Set<String> = emptySet()
    var debugAssertions: Boolean = true
    var environment: Map<String, String> = emptyMap()

    /** The rules of the macros of this crate as the engine has read them, by the `macro_rules!` item. */
    val parsedMacros = java.util.concurrent.ConcurrentHashMap<ItemHandle, Any>()

    lateinit var root: ModuleData

    val modules = ArrayList<ModuleData>()

    /** The modules by the file that holds their items. */
    val fileModules = HashMap<VirtualFile, ModuleData>()

    /** The modules that `mod name { .. }` declares, by that item. */
    val inlineModules = HashMap<ItemHandle, ModuleData>()

    /** The trees that the map was built from; it is stale when one of them is not the tree of its file any more. */
    val fileTrees = LinkedHashMap<VirtualFile, RattleItemTree>()

    /** The modules whose `mod name;` found no file. */
    val missingFiles = ArrayList<String>()

    /** The `.rs` files of modules: they are in the Rust dialect and are not read. */
    val foreignFiles = ArrayList<VirtualFile>()

    val externCrates = ArrayList<ExternCrateEntry>()

    /** The module with `#[lang = "prelude"]`: this crate's, or the one of a crate that it depends on. */
    var prelude: ModuleData? = null

    /** `std::prelude::unconfined` where it applies, and `std::prelude`, in the order in which they are searched. */
    var stdPreludes: List<ModuleData> = emptyList()

    val impls = ArrayList<ImplEntry>()

    /** The items and modules with `#[lang = ".."]` of this crate. */
    val langItems = HashMap<String, DefTarget>()

    val macroRules = MacroRulesScope()

    /** What each macro call among items and each derive expands to. */
    val expansions = HashMap<TreeSource.Expansion, ExpansionData>()

    val failedExpansions = ArrayList<FailedExpansion>()

    /** The macro that each call among items means, also when its expansion failed. */
    val resolvedCalls = HashMap<ItemHandle, ItemTarget>()

    /** Every item with a name, for a lookup by handle. */
    val items = HashMap<ItemHandle, ItemTarget>()

    /** The def map of the crate that this file was detached from, see `RattleDefMaps.detached`. */
    var attachedTo: RattleDefMap? = null

    /** Numbers of the build, for the report of the corpus test. */
    var buildNanos: Long = 0
    var importCount = 0
    var unresolvedImports: List<String> = emptyList()
    var rounds = 0

    /** The tree of a file or of an expansion of this crate. */
    fun treeOf(source: TreeSource): RattleItemTree? = when (source) {
        is TreeSource.File -> fileTrees[source.file]
        is TreeSource.Expansion -> expansions[source]?.tree
    }

    fun treeItem(handle: ItemHandle): TreeItem? = treeOf(handle.source)?.itemAt(handle.path)

    /** The module whose items stand where [handle] does: at the top of a file or an expansion, or in the braces of a `mod`. */
    fun moduleAt(source: TreeSource, itemsPath: IntArray): ModuleData? {
        // the innermost `mod name { .. }` around the place
        var length = itemsPath.size
        while (length > 0) {
            inlineModules[ItemHandle(source, itemsPath.copyOf(length))]?.let { return it }
            length--
        }
        return when (source) {
            is TreeSource.File -> fileModules[source.file]
            is TreeSource.Expansion -> expansions[source]?.module
        }
    }

    /** The place of an item in the text of the crate, see [MacroRulesScope]; null for an item that the map does not have. */
    fun positionOf(handle: ItemHandle): IntArray? {
        val prefix = when (val source = handle.source) {
            is TreeSource.File -> fileModules[source.file]?.position
            is TreeSource.Expansion -> expansions[source]?.position
        } ?: return null
        return prefix + handle.path
    }

    override fun toString(): String = "def map of $crateName"

    companion object {
        /** The name that stands for `$crate` of the crate with this number in the text of an expansion. */
        const val DOLLAR_CRATE_PREFIX = "__rattle_crate_"

        /**
         * The file of the module with this path of names from the root, below [base]:
         * `compiler/driver/src/modules.rt`. "The module `a::b` is in `a/b.rt`, `a/b.rs` or `a/b/mod.rs`, beside
         * the root": the names of the modules from the root give the path, also through `mod name { .. }`, and
         * not the place of the file that declares the module. `a/b/mod.rt` is taken too when nothing else is
         * there, though the compiler does not look for it.
         */
        fun moduleFile(base: VirtualFile, path: String): VirtualFile? {
            for (candidate in arrayOf("$path.rt", "$path.rs", "$path/mod.rs", "$path/mod.rt")) {
                val file = base.findFileByRelativePath(candidate)
                if (file != null && !file.isDirectory) return file
            }
            return null
        }
    }
}
