package com.anthropic.rattle.ide.rattle.resolve.defmap

/** What a path means, by the def maps alone. */
sealed class LookupResult {
    /** The bindings of the last name; never empty. */
    class Found(val bindings: List<Binding>) : LookupResult()

    /**
     * The name at [index] of the path is a member of one of [owners]: a trait, or the impls that share a name.
     * Members are not names of a module: the PSI of the owners has them.
     */
    class Member(val owners: List<ItemTarget>, val index: Int) : LookupResult()

    /** A name before the last is a struct, an alias, or an enum that has no such variant: only types can tell. */
    data object TypeRelative : LookupResult()

    /** The path goes through a module whose items are not known. */
    data object Opaque : LookupResult()

    data object Unresolved : LookupResult()
}

/**
 * What names mean in the modules of def maps: `compiler/resolve/src/names/lookup.rt`, with `names/crates.rt` and
 * `names/rules.rt`. Blocks are not modules here: the lexical scopes of the PSI come before all of this.
 */
object RattleNameLookup {
    /**
     * `Names::first`: what the first name of a path, or a lone name, means in [module]: one of its own names or
     * imports, one that its globs bring, a crate, a macro that an `extern crate` lends, a name of the preludes.
     */
    fun first(module: ModuleData, name: String, namespace: Namespace): List<Binding> {
        val own = module.get(namespace, name)
        return own.ifEmpty { fallback(module, name, namespace) }
    }

    /** `Names::fallback`: what a name means in a module that does not have it. */
    fun fallback(module: ModuleData, name: String, namespace: Namespace): List<Binding> {
        val defMap = module.defMap
        when (namespace) {
            Namespace.TYPES -> crateNamed(defMap, name)?.let { return listOf(moduleBinding(it)) }
            Namespace.MACROS -> lentMacro(defMap, name)?.let { return it }
            Namespace.VALUES -> {}
        }
        for (prelude in defMap.stdPreludes) {
            // "Importing the macro `vec` brings the module `vec` too."
            val found = prelude.get(namespace, name).filter { it.target !is ModuleTarget }
            if (found.isNotEmpty()) return found
        }
        val prelude = defMap.prelude ?: return emptyList()
        return prelude.get(namespace, name).filter { it.visibility == Visibility.Public }
    }

    /** `Names::crate_named`: what `::name` means: a name of an `extern crate` of the root, or a dependency. */
    fun crateNamed(defMap: RattleDefMap, name: String): ModuleData? {
        for (entry in defMap.externCrates) if (entry.name == name) return entry.root
        return defMap.dependency(name)?.root
    }

    /** `Names::lent_macro`: the last `#[macro_use] extern crate` that lends the name decides; `std` lends through the preludes. */
    private fun lentMacro(defMap: RattleDefMap, name: String): List<Binding>? {
        for (entry in defMap.externCrates.asReversed()) {
            if (!entry.lendsAllMacros && name !in entry.lentMacros) continue
            val found = entry.root.get(Namespace.MACROS, name)
            if (found.isEmpty()) continue
            return if (entry.root === defMap.dependency("std")?.root) null else found
        }
        return null
    }

    /** The root that `crate` means in [module]. A file that no `mod` reaches means the root of its crate. */
    fun crateRoot(module: ModuleData): ModuleData = (module.defMap.attachedTo ?: module.defMap).root

    /**
     * What the first name of a path means when it is a keyword: `crate`, `self`, `super`, or the name that stands
     * for `$crate` in an expansion. Null for any other name.
     */
    fun keyword(module: ModuleData, name: String): ModuleData? = when (name) {
        "crate" -> crateRoot(module)
        "self" -> module
        "super" -> module.parent
        else -> if (name.startsWith(RattleDefMap.DOLLAR_CRATE_PREFIX)) dollarCrate(module.defMap, name) else null
    }

    fun isKeyword(name: String): Boolean =
        name == "crate" || name == "self" || name == "super" || name.startsWith(RattleDefMap.DOLLAR_CRATE_PREFIX)

    private fun dollarCrate(defMap: RattleDefMap, name: String): ModuleData? {
        val number = name.substring(RattleDefMap.DOLLAR_CRATE_PREFIX.length).toIntOrNull() ?: return null
        return defMap.withNumber(number)?.root
    }

    /**
     * `Names::next`: what `parent::name` means for each of [parents]. Visibility is not checked: a path to a
     * private item still names it, and the compiler reports it apart.
     */
    fun next(parents: List<Binding>, name: String, namespace: Namespace): LookupResult {
        var found: ArrayList<Binding>? = null
        var isTypeRelative = false
        var isOpaque = false
        var owners: ArrayList<ItemTarget>? = null
        for (parent in parents) {
            when (val target = parent.target) {
                is ModuleTarget -> {
                    val module = target.module
                    val members = if (name == "super") {
                        module.parent?.let { listOf(moduleBinding(it)) } ?: emptyList()
                    } else {
                        module.get(namespace, name)
                    }
                    if (members.isNotEmpty()) {
                        (found ?: ArrayList<Binding>(members.size).also { found = it }) += members
                    } else if (module.isOpaque) {
                        isOpaque = true
                    }
                }
                is ItemTarget -> when (target.kind) {
                    ItemKind.ENUM -> {
                        val variants = variants(target, name, namespace)
                        if (variants.isNotEmpty()) {
                            (found ?: ArrayList<Binding>(variants.size).also { found = it }) += variants
                        } else {
                            isTypeRelative = true
                        }
                    }
                    ItemKind.TRAIT, ItemKind.IMPL -> (owners ?: ArrayList<ItemTarget>(2).also { owners = it }) += target
                    ItemKind.STRUCT, ItemKind.TYPE_ALIAS -> isTypeRelative = true
                    else -> {}
                }
                is VariantTarget -> {}
            }
        }
        found?.let { return LookupResult.Found(distinct(it)) }
        owners?.let { return LookupResult.Member(it, -1) }
        return when {
            isTypeRelative -> LookupResult.TypeRelative
            isOpaque -> LookupResult.Opaque
            else -> LookupResult.Unresolved
        }
    }

    /** The variants of [enum] called [name]: every one is a type, and one without braces is a value too. */
    fun variants(enum: ItemTarget, name: String?, namespace: Namespace): List<Binding> {
        if (namespace == Namespace.MACROS) return emptyList()
        val item = enum.owner.defMap.treeItem(enum.handle) as? TreeEnum ?: return emptyList()
        var found: ArrayList<Binding>? = null
        for ((index, variant) in item.variants.withIndex()) {
            if (name != null && variant.name != name) continue
            if (namespace == Namespace.VALUES && variant.shape == FieldsShape.BLOCK) continue
            // "a variant is as visible as its enum"
            val binding = Binding(VariantTarget(enum, index, variant.name, variant.shape), enum.visibility, Binding.Origin.OWN)
            (found ?: ArrayList<Binding>(1).also { found = it }) += binding
        }
        return found ?: emptyList()
    }

    /**
     * What a whole path means in [module]. The names before the last are modules, enums and other types; the
     * last one is looked for in [namespace].
     */
    fun resolve(module: ModuleData, path: TreePath, namespace: Namespace): LookupResult {
        val segments = path.segments
        if (segments.isEmpty()) return LookupResult.Unresolved
        val last = segments.size - 1
        var current: List<Binding>
        if (path.isAbsolute) {
            val root = crateNamed(module.defMap, segments[0]) ?: return LookupResult.Unresolved
            current = listOf(moduleBinding(root))
        } else {
            val name = segments[0]
            current = if (isKeyword(name)) {
                keyword(module, name)?.let { listOf(moduleBinding(it)) } ?: return LookupResult.Unresolved
            } else {
                first(module, name, if (last == 0) namespace else Namespace.TYPES)
            }
            if (current.isEmpty()) return LookupResult.Unresolved
        }
        for (index in 1..last) {
            when (val step = next(current, segments[index], if (index == last) namespace else Namespace.TYPES)) {
                is LookupResult.Found -> current = step.bindings
                is LookupResult.Member -> return LookupResult.Member(step.owners, index)
                else -> return step
            }
        }
        return LookupResult.Found(current)
    }

    /**
     * The `macro_rules!` that a call or a derive with this path means at [position] of the text of the crate
     * (null for a place after all of it): `Finder::follow` of `compiler/resolve/src/macros/finder.rt`, with
     * `Names::with_rules`. A name alone is looked for among the macros that the text of the crate has in scope
     * there, and then as a path; a longer path is only a path.
     *
     * Where the compiler reports an ambiguity (several macros of the name are in scope and none is the one that
     * the path means), the last one defined before the place is the answer.
     */
    fun resolveMacro(module: ModuleData, path: TreePath, position: IntArray?): ItemTarget? {
        if (path.segments.size != 1 || path.isAbsolute) {
            val found = resolve(module, path, Namespace.MACROS) as? LookupResult.Found ?: return null
            return firstMacro(found.bindings)
        }
        val name = path.segments[0]
        return macroWithRules(module, name, position, firstMacro(first(module, name, Namespace.MACROS)))
    }

    /**
     * `Names::with_rules`: the macro that the lone name [name] means in [module] at [position], given what it
     * means as a path there ([byPath]: an import, a glob, a macro that an `extern crate` lends, the preludes).
     */
    fun macroWithRules(module: ModuleData, name: String, position: IntArray?, byPath: ItemTarget?): ItemTarget? {
        val visible = module.defMap.macroRules.visibleIn(module, name)
        if (visible.isEmpty()) return byPath
        val isUnknown = byPath == null && !isKeptForPrelude(name)
        if (visible.size == 1 && (isUnknown || byPath == visible[0].target)) return visible[0].target
        val last = MacroRulesScope.lastBefore(visible, position ?: END_OF_CRATE)
        if (last != null) return last.target
        return byPath ?: if (isKeptForPrelude(name)) null else visible[0].target
    }

    /** Whether [target] is a macro that is seen at [position] of [module] by its place in the text: `Names::sees_rules`. */
    fun seesRules(module: ModuleData, position: IntArray?, name: String, target: ItemTarget): Boolean {
        val definition = module.defMap.macroRules.visibleIn(module, name).firstOrNull { it.target == target } ?: return false
        return position == null || !MacroRulesScope.isBefore(position, definition.position)
    }

    fun firstMacro(bindings: List<Binding>): ItemTarget? {
        for (binding in bindings) {
            val target = binding.target
            if (target is ItemTarget && target.kind == ItemKind.MACRO) return target
        }
        return null
    }

    /** "Programs expect these in the prelude, so a call before a definition doesn't mean that one." */
    private fun isKeptForPrelude(name: String): Boolean = name in KEPT_FOR_PRELUDE

    private val KEPT_FOR_PRELUDE = setOf(
        "column", "dbg", "env", "file", "include", "include_bytes", "include_str", "line", "module_path", "option_env", "thread_local",
    )

    private val END_OF_CRATE = intArrayOf(Int.MAX_VALUE)

    fun moduleBinding(module: ModuleData): Binding = Binding(ModuleTarget(module), Visibility.Public, Binding.Origin.OWN)

    /** The bindings without those that repeat a target. */
    fun distinct(bindings: List<Binding>): List<Binding> {
        if (bindings.size < 2) return bindings
        val seen = HashSet<DefTarget>()
        return bindings.filter { seen.add(it.target) }
    }
}
