package com.anthropic.rattle.ide.rattle.resolve

import com.anthropic.rattle.ide.rattle.crates.RattleCrate
import com.anthropic.rattle.ide.rattle.crates.RattleCrateGraph
import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.rattle.resolve.defmap.Binding
import com.anthropic.rattle.ide.rattle.resolve.defmap.DefTarget
import com.anthropic.rattle.ide.rattle.resolve.defmap.FieldsShape
import com.anthropic.rattle.ide.rattle.resolve.defmap.ItemHandle
import com.anthropic.rattle.ide.rattle.resolve.defmap.ItemKind
import com.anthropic.rattle.ide.rattle.resolve.defmap.ItemTarget
import com.anthropic.rattle.ide.rattle.resolve.defmap.LookupResult
import com.anthropic.rattle.ide.rattle.resolve.defmap.ModuleData
import com.anthropic.rattle.ide.rattle.resolve.defmap.ModuleTarget
import com.anthropic.rattle.ide.rattle.resolve.defmap.Namespace
import com.anthropic.rattle.ide.rattle.resolve.defmap.RattleDefMap
import com.anthropic.rattle.ide.rattle.resolve.defmap.RattleDefMaps
import com.anthropic.rattle.ide.rattle.resolve.defmap.RattleItemTrees
import com.anthropic.rattle.ide.rattle.resolve.defmap.RattleNameLookup
import com.anthropic.rattle.ide.rattle.resolve.defmap.TreePath
import com.anthropic.rattle.ide.rattle.resolve.defmap.TreeSource
import com.anthropic.rattle.ide.rattle.resolve.defmap.TreeTrait
import com.anthropic.rattle.ide.rattle.resolve.defmap.VariantTarget
import com.anthropic.rattle.ide.rattle.resolve.defmap.Visibility
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.ModificationTracker
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.util.CachedValue
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import java.util.Optional

/**
 * Name resolution over the def maps of the crates ([RattleDefMaps]) and the lexical scopes of the PSI
 * ([RattleScopes]).
 *
 * A path is resolved segment by segment, each on its own PSI node, as `Names::first` and `Names::next` of
 * `compiler/resolve/src/names/lookup.rt` do: the first name in the scopes around the place (the blocks, which
 * the compiler treats as modules with no name), then in the module, then among the crates, then in the
 * preludes; each further name among the members of what stands before it. The answers are kept on the PSI of
 * the path until the PSI or the structure of the project changes.
 */
@Service(Service.Level.PROJECT)
class RattleNameResolutionImpl(private val project: Project) : RattleNameResolution {
    private val defMaps: RattleDefMaps get() = RattleDefMaps.getInstance(project)
    internal val defMapsService: RattleDefMaps get() = defMaps
    private val expansions = RattleMacroExpansions(project, this)

    override val structureTracker: ModificationTracker get() = RattleItemTrees.getInstance(project).structureTracker

    /** What a segment of a path means, before it is turned into PSI. */
    internal sealed class Scoped {
        /** Names of def maps. */
        class Def(val bindings: List<Binding>) : Scoped()

        /** Declarations of the scopes around the place, or members of a trait or an impl. */
        class Local(val elements: List<PsiElement>) : Scoped()

        class Primitive(val name: String) : Scoped()
        class SelfType(val owner: PsiElement) : Scoped()
        data object TypeRelative : Scoped()
        data object Unresolved : Scoped()
    }

    /** Where a path stands, which says what its last name can be. */
    internal enum class Place(val namespaces: List<Namespace>) {
        TYPE(listOf(Namespace.TYPES)),
        TRAIT(listOf(Namespace.TYPES)),
        VALUE(listOf(Namespace.VALUES)),
        /** A struct literal or a struct pattern: a struct, a variant with braces, an alias. */
        STRUCT(listOf(Namespace.TYPES)),
        MACRO(listOf(Namespace.MACROS)),
        /** The last name of an import, which brings what it means in every namespace. */
        USE(listOf(Namespace.TYPES, Namespace.VALUES, Namespace.MACROS)),
        /** What stands before `::` in a path, and before `::*` or `::{` in an import. */
        QUALIFIER(listOf(Namespace.TYPES)),
        VISIBILITY(listOf(Namespace.TYPES)),
        ATTRIBUTE(emptyList()),
        OTHER(listOf(Namespace.TYPES, Namespace.VALUES)),
    }

    // ---- the contract ---------------------------------------------------------------------------------------------

    override fun resolvePath(path: RattlePath): RattlePathResolution = resolution(scoped(path))

    override fun resolvePathText(path: String, place: PsiElement): RattlePathResolution {
        val text = path.trim()
        val isAbsolute = text.startsWith("::")
        val segments = text.removePrefix("::").split("::").map { unescapedName(it.trim()) }
        if (segments.any { segment -> segment.isEmpty() || !segment.all { it == '_' || it.isLetterOrDigit() } }) return RattlePathResolution.Unresolved
        val module = moduleOf(place)
        val last = segments.size - 1
        val name = segments[0]
        var current: Scoped = when {
            isAbsolute -> module?.let { RattleNameLookup.crateNamed(it.defMap, name) }?.let { Scoped.Def(listOf(RattleNameLookup.moduleBinding(it))) } ?: Scoped.Unresolved
            name == "Self" -> {
                val owner = if (place is RattleImplItem || place is RattleTraitItem) place else implOrTraitAround(place)
                if (owner == null) Scoped.Unresolved else Scoped.SelfType(owner)
            }
            RattleNameLookup.isKeyword(name) -> module?.let { RattleNameLookup.keyword(it, name) }?.let { Scoped.Def(listOf(RattleNameLookup.moduleBinding(it))) } ?: Scoped.Unresolved
            // the generic parameters of the item that carries the attribute are in scope too
            else -> first(place.firstChild ?: place, name, if (last == 0) Place.TYPE else Place.QUALIFIER, module, false)
        }
        for (index in 1..last) current = next(current, segments[index], if (index == last) Place.TYPE else Place.QUALIFIER)
        return resolution(current)
    }

    private fun resolution(scoped: Scoped): RattlePathResolution = when (scoped) {
        is Scoped.Def -> {
            val targets = psiOf(scoped.bindings)
            if (targets.isEmpty()) RattlePathResolution.Unresolved else RattlePathResolution.Resolved(targets)
        }
        is Scoped.Local -> RattlePathResolution.Resolved(scoped.elements)
        is Scoped.Primitive -> RattlePathResolution.Primitive(scoped.name)
        is Scoped.SelfType -> RattlePathResolution.SelfType(scoped.owner)
        Scoped.TypeRelative -> RattlePathResolution.TypeRelative
        Scoped.Unresolved -> RattlePathResolution.Unresolved
    }

    override fun constantNamedBy(binding: RattlePatBinding): PsiElement? =
        RattleCycles.cached(binding, CONSTANT, null, ::anyChange) { Optional.ofNullable(computeConstant(binding)) }?.orElse(null)

    /** What an answer about the code of a body depends on: any text, and the structure of the project. */
    private fun anyChange(): Array<Any> = arrayOf(PsiModificationTracker.MODIFICATION_COUNT, structureTracker)

    override fun traitsInScope(place: PsiElement, memberName: String?): Collection<RattleTraitItem> {
        val traits = LinkedHashSet<RattleTraitItem>()
        fun add(trait: RattleTraitItem) {
            if (memberName == null || trait.members.any { it is RattleMacroItem || (it as? RattleNamedElement)?.name == memberName }) traits += trait
        }
        // the trait or the impl of a trait that holds the place
        var holder = PsiTreeUtil.getParentOfType(place, RattleImplItem::class.java, RattleTraitItem::class.java)
        while (holder != null) {
            when (holder) {
                is RattleTraitItem -> add(holder)
                is RattleImplItem -> holder.traitRef?.let { reference ->
                    (resolvePath(reference) as? RattlePathResolution.Resolved)?.targets?.filterIsInstance<RattleTraitItem>()?.forEach(::add)
                }
            }
            holder = PsiTreeUtil.getParentOfType(holder, RattleImplItem::class.java, RattleTraitItem::class.java)
        }
        // the items and the imports of the blocks around the place
        var block = PsiTreeUtil.getParentOfType(place, RattleBlock::class.java)
        while (block != null) {
            for (item in block.items) {
                when (item) {
                    is RattleTraitItem -> add(item)
                    is RattleUseItem -> for (leaf in leavesOf(item.useTree)) {
                        val path = if (leaf.isStar) null else leaf.path
                        when {
                            path != null -> (resolvePath(path) as? RattlePathResolution.Resolved)?.targets?.filterIsInstance<RattleTraitItem>()?.forEach(::add)
                            leaf.isStar -> for (target in globMembers(leaf)) (psiOf(target) as? RattleTraitItem)?.let(::add)
                        }
                    }
                }
            }
            block = PsiTreeUtil.getParentOfType(block, RattleBlock::class.java)
        }
        val module = moduleOf(place) ?: return traits
        for (target in traitsOf(module)) {
            if (memberName != null && !mayDeclare(target, memberName)) continue
            (psiOf(target) as? RattleTraitItem)?.let { traits += it }
        }
        return traits
    }

    override fun isVisible(declaration: PsiElement, place: PsiElement): Boolean {
        val from = moduleOf(place) ?: return true
        // a variant is as visible as its enum, and an item of a trait as the trait
        val item: PsiElement = when (declaration) {
            is RattleEnumVariant -> declaration.enumItem ?: return true
            else -> if ((declaration.parent as? RattleItemList)?.parent is RattleTraitItem) declaration.parent.parent else declaration
        }
        val written = when (item) {
            is RattleItem -> item.visibility
            is RattleFieldDecl -> item.visibility
            is RattleTupleField -> item.visibility
            else -> return true
        }
        if (written != null && written.isPublic) return true
        if (item is RattleFnItem && item.isTest) return true
        // an item of a block is seen only in the block, where it is always seen
        if (item is RattleItem && item.parent is RattleBlock) return true
        val home = moduleOf(item) ?: return true
        val within: ModuleData = when {
            written == null || written.isSelf -> home
            written.isCrate -> RattleNameLookup.crateRoot(home)
            written.isSuper -> home.parent ?: home
            else -> {
                val restriction = written.path?.let(::scoped) as? Scoped.Def ?: return true
                (restriction.bindings.firstOrNull()?.target as? ModuleTarget)?.module ?: return true
            }
        }
        return from.isInside(within)
    }

    override fun crateOf(element: PsiElement): RattleCrate? {
        val file = virtualFileOf(element) ?: return null
        return defMaps.placeOf(file)?.crate ?: RattleCrateGraph.getInstance(project).crateOf(file)
    }

    override fun implsOf(crate: RattleCrate): Collection<RattleImplItem> {
        val defMap = defMaps.defMapOf(crate) ?: return emptyList()
        return defMap.impls.mapNotNull { psiOf(it.handle) as? RattleImplItem }
    }

    override fun langItem(name: String, crate: RattleCrate?): PsiElement? {
        if (crate == null) {
            val model = RattleCrateGraph.getInstance(project).model
            for (library in model.libraryCrates) defMaps.defMapOf(library)?.langItems?.get(name)?.let { target -> psiOf(target)?.let { return it } }
            for (defMap in defMaps.builtDefMaps()) defMap.langItems[name]?.let { target -> psiOf(target)?.let { return it } }
            return null
        }
        defMaps.defMapOf(crate)?.langItems?.get(name)?.let { target -> psiOf(target)?.let { return it } }
        // the library first: that is where the lang items are
        for (dependency in crate.transitiveDependencies.sortedBy { if (it.isStandardLibrary) 0 else 1 }) {
            defMaps.defMapOf(dependency)?.langItems?.get(name)?.let { target -> psiOf(target)?.let { return it } }
        }
        return null
    }

    override fun membersOf(owner: PsiElement): List<RattleItem> {
        val written = when (owner) {
            is RattleImplItem -> owner.members
            is RattleTraitItem -> owner.members
            is RattleExternBlock -> owner.members
            else -> return emptyList()
        }
        if (written.none { it is RattleMacroItem }) return written
        val members = ArrayList<RattleItem>(written.size)
        for (item in written) addExpanded(item, members, 0)
        return members
    }

    /** [item], or for a macro call the items that it expands to, with the calls among those expanded in turn. */
    private fun addExpanded(item: RattleItem, members: MutableList<RattleItem>, depth: Int) {
        val call = (item as? RattleMacroItem)?.macroCall
        val expansion = if (call == null || depth > MAX_EXPANSION_DEPTH) null else expansionOf(call)
        if (expansion == null) {
            members += item
            return
        }
        for (expanded in expansion.items) addExpanded(expanded, members, depth + 1)
    }

    override fun importedNamedImpls(place: PsiElement): Collection<RattleImplItem> {
        val module = moduleOf(place) ?: return emptyList()
        val impls = LinkedHashSet<RattleImplItem>()
        for (bindings in module.types.explicit.values) {
            for (binding in bindings) {
                val target = binding.target as? ItemTarget ?: continue
                // "A `pub use` only passes the name on."
                if (binding.origin != Binding.Origin.IMPORT || target.kind != ItemKind.IMPL) continue
                if ((binding.visibility as? Visibility.Within)?.module !== module) continue
                // several impls may share the name: all of them are imported
                for (namesake in target.owner.types.explicit[target.name] ?: emptyList()) {
                    val impl = namesake.target as? ItemTarget ?: continue
                    if (impl.kind == ItemKind.IMPL && namesake.origin == Binding.Origin.OWN) (psiOf(impl) as? RattleImplItem)?.let { impls += it }
                }
            }
        }
        return impls
    }

    override fun expansionOf(call: RattleMacroCall): RattleMacroExpansion? = expansions.expansionOf(call)

    /** Whether the expansion of a call among statements can declare a name for the statements around it. */
    internal fun mayDeclare(call: RattleMacroCall): Boolean = expansions.mayDeclare(call)

    /** Why [call] has no expansion, or null if it has one. */
    internal fun expansionFailure(call: RattleMacroCall): String? = expansions.outcomeOf(call).failure

    // ---- paths ----------------------------------------------------------------------------------------------------

    internal fun scoped(path: RattlePath): Scoped = RattleCycles.cached(path, SCOPED, Scoped.Unresolved, ::anyChange) { computeScoped(path) }

    internal fun placeOf(path: RattlePath): Place = when (val parent = path.parent) {
        is RattlePath -> Place.QUALIFIER
        is RattlePathType -> Place.TYPE
        is RattleTypeBound -> if (parent.isUseBound) Place.TYPE else Place.TRAIT
        is RattleImplItem, is RattleTypeQualifier -> Place.TRAIT
        is RattlePathExpr, is RattlePatPath, is RattlePatTupleStruct -> Place.VALUE
        is RattleStructLiteral, is RattlePatStruct -> Place.STRUCT
        is RattleMacroCall -> Place.MACRO
        is RattleUseTree -> if (parent.useGroup != null || parent.isStar) Place.QUALIFIER else Place.USE
        is RattleVisibility -> Place.VISIBILITY
        is RattleAttribute -> Place.ATTRIBUTE
        else -> Place.OTHER
    }

    private fun computeScoped(path: RattlePath): Scoped {
        val nameElement = path.referenceNameElement ?: return Scoped.Unresolved
        val name = path.referenceName ?: return Scoped.Unresolved
        val nameType = nameElement.node.elementType
        val place = placeOf(path)
        if (place == Place.ATTRIBUTE) return Scoped.Unresolved

        // `<T as Trait>::name` is a member of the trait; `<T>::name` is for the types to find
        val typeQualifier = path.typeQualifier
        if (typeQualifier != null) {
            val trait = typeQualifier.traitRef ?: return Scoped.TypeRelative
            return next(scoped(trait), name, place)
        }

        val qualifier = qualifierOf(path)
        if (qualifier != null) {
            val before = scoped(qualifier)
            // `a::b::{self}` is `a::b` itself
            if (nameType == RattleTokenTypes.KW_SELF) return before
            val found = next(before, name, place)
            // "A module may have a primitive type's name, and hides only the members that it has."
            if (found == Scoped.Unresolved && before is Scoped.Def && qualifier.qualifier == null && !qualifier.hasColonColon &&
                qualifier.referenceName in RattleTokenTypes.PRIMITIVE_TYPES && before.bindings.all { it.target is ModuleTarget }
            ) {
                return Scoped.TypeRelative
            }
            return found
        }

        val module = moduleOf(path)
        if (path.hasColonColon || isInAbsoluteGroup(path)) {
            // `::name` is a crate
            val root = module?.let { RattleNameLookup.crateNamed(it.defMap, name) } ?: return Scoped.Unresolved
            return Scoped.Def(listOf(RattleNameLookup.moduleBinding(root)))
        }
        when (nameType) {
            RattleTokenTypes.KW_SELF_TYPE -> {
                val owner = implOrTraitAround(path)
                if (owner != null) return Scoped.SelfType(owner)
                // in the fields of a struct or an enum, `Self` is that type
                val type = PsiTreeUtil.getParentOfType(path, RattleStructItem::class.java, RattleEnumItem::class.java) ?: return Scoped.Unresolved
                return Scoped.Local(listOf(type))
            }
            RattleTokenTypes.KW_SELF -> if (place == Place.VALUE) {
                // `self` is the receiver where a value stands, and the module in `self::name` and `pub(self)`
                val receiver = RattleScopes.resolve(path, "self") { it is RattleSelfParam } ?: return Scoped.Unresolved
                return Scoped.Local(listOf(receiver))
            }
        }
        if (nameType != RattleTokenTypes.IDENTIFIER || RattleNameLookup.isKeyword(name)) {
            val target = module?.let { RattleNameLookup.keyword(it, name) } ?: return Scoped.Unresolved
            return Scoped.Def(listOf(RattleNameLookup.moduleBinding(target)))
        }
        return first(path, name, place, module, path.parent?.parent is RattleTypeArgumentList)
    }

    /**
     * What stands before the `::` of [path]: its qualifier, or for the first name of a tree in the braces of a
     * `use`, the path before those braces.
     */
    internal fun qualifierOf(path: RattlePath): RattlePath? {
        path.qualifier?.let { return it }
        if (path.hasColonColon) return null
        var tree = (topOf(path).parent as? RattleUseTree)?.parentUseTree
        while (tree != null) {
            tree.path?.let { return it }
            tree = tree.parentUseTree
        }
        return null
    }

    /** The whole path that [path] is the first name of: `a::b::c` for `a`. */
    private fun topOf(path: RattlePath): RattlePath {
        var top = path
        while (true) top = top.parent as? RattlePath ?: return top
    }

    /** True for `a` of `use ::{a, b};`, which starts at the crates. */
    private fun isInAbsoluteGroup(path: RattlePath): Boolean {
        var tree = (topOf(path).parent as? RattleUseTree)?.parentUseTree
        while (tree != null) {
            if (tree.path == null && tree.firstChild?.node?.elementType == RattleTokenTypes.COLON_COLON) return true
            tree = tree.parentUseTree
        }
        return false
    }

    /** A name with nothing before it: one of the scopes around the place, of the module, a crate, or of the preludes. */
    private fun first(at: PsiElement, name: String, place: Place, module: ModuleData?, isTypeArgument: Boolean): Scoped {
        lexical(at, name, place.namespaces)?.let { return it }
        if (module != null) {
            if (place == Place.MACRO) {
                macroAt(at, module, name)?.let { return Scoped.Def(listOf(Binding(it, Visibility.Public, Binding.Origin.OWN))) }
            } else {
                var found: List<Binding> = emptyList()
                for (namespace in place.namespaces) {
                    val inNamespace = RattleNameLookup.first(module, name, namespace)
                    if (inNamespace.isNotEmpty()) found = if (found.isEmpty()) inNamespace else found + inNamespace
                }
                if (found.isNotEmpty()) {
                    val fitting = fitting(found, place)
                    if (fitting.isNotEmpty()) return Scoped.Def(RattleNameLookup.distinct(fitting))
                    // a module `u8` does not hide the type `u8`
                    if (place != Place.TYPE || name !in RattleTokenTypes.PRIMITIVE_TYPES) return Scoped.Def(RattleNameLookup.distinct(found))
                }
            }
        }
        // a constant or a level among type arguments is written as a type: `Array<N>`, `Drop<l>`
        if (place == Place.TYPE && isTypeArgument) {
            RattleScopes.resolve(at, name) { it is RattleLevelParam }?.let { return Scoped.Local(listOf(it)) }
            lexical(at, name, VALUES_ONLY)?.let { return it }
            val constants = module?.let { RattleNameLookup.first(it, name, Namespace.VALUES) } ?: emptyList()
            if (constants.isNotEmpty()) return Scoped.Def(constants)
        }
        if ((place == Place.TYPE || place == Place.QUALIFIER) && name in RattleTokenTypes.PRIMITIVE_TYPES) return Scoped.Primitive(name)
        // a level where a value stands: `l >= m + 1` of a `where`, `Handler<{ max(a, b) }>`
        if (place == Place.VALUE) RattleScopes.resolve(at, name) { it is RattleLevelParam }?.let { return Scoped.Local(listOf(it)) }
        return Scoped.Unresolved
    }

    /** The bindings that can stand at the place: a module is no type, and no struct to build. */
    private fun fitting(bindings: List<Binding>, place: Place): List<Binding> = when (place) {
        Place.TYPE, Place.TRAIT -> bindings.filter { (it.target as? ItemTarget)?.kind.let { kind -> kind != null && kind != ItemKind.IMPL } }
        Place.STRUCT -> bindings.filter { it.target is VariantTarget || (it.target as? ItemTarget)?.kind.let { kind -> kind == ItemKind.STRUCT || kind == ItemKind.TYPE_ALIAS } }
        else -> bindings
    }

    /** `parent::name` */
    private fun next(before: Scoped, name: String, place: Place): Scoped = when (before) {
        is Scoped.Def -> nextOfDef(before.bindings, name, place)
        is Scoped.Local -> nextOfLocal(before.elements, name, place)
        is Scoped.Primitive, is Scoped.SelfType, Scoped.TypeRelative -> Scoped.TypeRelative
        Scoped.Unresolved -> Scoped.Unresolved
    }

    private fun nextOfDef(parents: List<Binding>, name: String, place: Place): Scoped {
        var found: List<Binding> = emptyList()
        var owners: List<ItemTarget>? = null
        var isTypeRelative = false
        for (namespace in place.namespaces) {
            when (val step = RattleNameLookup.next(parents, name, namespace)) {
                is LookupResult.Found -> found = if (found.isEmpty()) step.bindings else found + step.bindings
                is LookupResult.Member -> owners = step.owners
                LookupResult.TypeRelative -> isTypeRelative = true
                LookupResult.Opaque, LookupResult.Unresolved -> {}
            }
        }
        if (found.isNotEmpty()) return Scoped.Def(RattleNameLookup.distinct(found))
        if (owners != null) {
            // a member of a trait, or of the impls that share a name; one that the trait does not declare may
            // come from a trait above it
            val members = owners.flatMap { owner -> psiOf(owner)?.let { membersNamed(it, name) } ?: emptyList() }
            return if (members.isEmpty()) Scoped.TypeRelative else Scoped.Local(members)
        }
        return if (isTypeRelative) Scoped.TypeRelative else Scoped.Unresolved
    }

    private fun nextOfLocal(parents: List<PsiElement>, name: String, place: Place): Scoped {
        val found = ArrayList<PsiElement>()
        var isTypeRelative = false
        for (parent in parents) {
            when (parent) {
                is RattleEnumItem -> {
                    val variants = parent.variants.filter { it.name == name && (Namespace.TYPES in place.namespaces || it.blockFields == null) }
                    if (variants.isEmpty()) isTypeRelative = true else found += variants
                }
                is RattleTraitItem, is RattleImplItem -> {
                    val members = membersNamed(parent, name)
                    if (members.isEmpty()) isTypeRelative = true else found += members
                }
                // a module in a block: its items are no part of a def map
                is RattleModItem -> parent.itemList?.let { list ->
                    for (item in list.items) {
                        val members = if (item is RattleExternBlock) item.members else listOf(item)
                        found += members.filter { member -> (member as? RattleNamedElement)?.name == name && place.namespaces.any { accepts(member, it) } }
                    }
                }
                is RattleStructItem, is RattleTypeAliasItem, is RattleTypeParam -> isTypeRelative = true
            }
        }
        return when {
            found.isNotEmpty() -> Scoped.Local(found)
            isTypeRelative -> Scoped.TypeRelative
            else -> Scoped.Unresolved
        }
    }

    private fun membersNamed(owner: PsiElement, name: String): List<PsiElement> =
        membersOf(owner).filter { (it as? RattleNamedElement)?.name == name }

    // ---- the scopes around a place --------------------------------------------------------------------------------

    /**
     * The nearest declaration called [name] in the scopes around [place] that is of one of [namespaces]: a
     * binding, a parameter, a generic parameter, an item or an import of a block. A block is a module with no
     * name to the compiler, "which also sees the names around it" (`collect/blocks.rt`).
     */
    private fun lexical(place: PsiElement, name: String, namespaces: List<Namespace>): Scoped? {
        var found: Scoped? = null
        // The macro of a call is found before any call around it is expanded, and among items alone: a walk
        // that asked each binding on its way whether it is a constant would ask for the expansions again.
        val forMacro = Namespace.MACROS in namespaces || isPathOfMacroCall(place)
        // the item of a block that the place is in: the variables and the parameters outside it are not its own
        val around = if (forMacro) null else RattleScopes.localItemAround(place)
        RattleScopes.processDeclarations(place, forMacro, !forMacro, around != null, name) { declared, declaration ->
            found = when (declared) {
                name -> if (around != null && isOuter(declaration, around, namespaces)) Scoped.Unresolved else lexicalTarget(declaration, place, namespaces)
                RattleScopes.GLOB -> globbed(declaration as RattleUseTree, place, name, namespaces)
                else -> null
            }
            found == null
        }
        return found
    }

    /** What `use path::*` of a block brings under [name], or null if it brings no such name. */
    private fun globbed(star: RattleUseTree, place: PsiElement, name: String, namespaces: List<Namespace>): Scoped? {
        if (PsiTreeUtil.isAncestor(star, place, false)) return null
        val opened = (star.path ?: star.parentUseTree?.path)?.let(::scoped) ?: return null
        for (namespace in namespaces) {
            when (opened) {
                is Scoped.Def -> (RattleNameLookup.next(opened.bindings, name, namespace) as? LookupResult.Found)?.let { return Scoped.Def(it.bindings) }
                is Scoped.Local -> {
                    val variants = opened.elements.filterIsInstance<RattleEnumItem>().flatMap { it.variants }
                        .filter { it.name == name && accepts(it, namespace) }
                    if (variants.isNotEmpty()) return Scoped.Local(variants)
                }
                else -> return null
            }
        }
        return null
    }

    /**
     * Whether [declaration] is a variable or a generic parameter of the code around the item [around] of a
     * block. "An item can't use the variables around it, or the functions that they hide" (`collect/blocks.rt`),
     * nor the generic parameters (`Names::unless_parameter`): the name then means nothing.
     */
    private fun isOuter(declaration: PsiElement, around: PsiElement, namespaces: List<Namespace>): Boolean {
        if (declaration !is RattlePatBinding && declaration !is RattleTypeParam && declaration !is RattleConstParam) return false
        if (namespaces.none { accepts(declaration, it) }) return false
        return !RattleScopes.isAround(around, declaration)
    }

    /** True for `a` and `a::b` of `a::b::name!(..)`: the names that lead to the macro of a call. */
    private fun isPathOfMacroCall(place: PsiElement): Boolean {
        var top = place as? RattlePath ?: return false
        while (true) top = top.parent as? RattlePath ?: break
        return top.parent is RattleMacroCall
    }

    private fun lexicalTarget(declaration: PsiElement, place: PsiElement, namespaces: List<Namespace>): Scoped? {
        when (declaration) {
            is RattleUseTree -> {
                // an import does not see the name that it binds itself
                if (PsiTreeUtil.isAncestor(declaration, place, false)) return null
                return imported(declaration, namespaces)
            }
            is RattleExternCrateItem -> {
                if (Namespace.TYPES !in namespaces) return null
                val crateName = declaration.crateName ?: return null
                val module = moduleOf(declaration) ?: return null
                val root = if (crateName == "self") RattleNameLookup.crateRoot(module) else module.defMap.dependency(crateName)?.root ?: return null
                return Scoped.Def(listOf(RattleNameLookup.moduleBinding(root)))
            }
            // a macro of a block is seen from its definition to the end of the block
            is RattleMacroDef -> if (Namespace.MACROS !in namespaces || !isBefore(declaration, place)) return null
            else -> if (namespaces.none { accepts(declaration, it) }) return null
        }
        return Scoped.Local(listOf(declaration))
    }

    private fun isBefore(declaration: PsiElement, place: PsiElement): Boolean =
        declaration.containingFile != place.containingFile || declaration.textRange.startOffset < place.textRange.startOffset

    /** What a leaf of a `use` in a block brings in [namespaces], or null if it brings nothing there. */
    private fun imported(leaf: RattleUseTree, namespaces: List<Namespace>): Scoped? {
        val path = leaf.path ?: return null
        when (val brought = scoped(path)) {
            is Scoped.Def -> {
                val bindings = brought.bindings.filter { binding -> namespaces.any { isOf(binding.target, it) } }
                return if (bindings.isEmpty()) null else Scoped.Def(bindings)
            }
            is Scoped.Local -> {
                val elements = brought.elements.filter { element -> namespaces.any { accepts(element, it) } }
                return if (elements.isEmpty()) null else Scoped.Local(elements)
            }
            else -> return null
        }
    }

    /** Whether a declaration of a block is a name of [namespace]. */
    private fun accepts(declaration: PsiElement, namespace: Namespace): Boolean = when (declaration) {
        is RattleTypeParam, is RattleEnumItem, is RattleTraitItem, is RattleTypeAliasItem, is RattleModItem, is RattleImplItem ->
            namespace == Namespace.TYPES
        is RattleStructItem -> namespace == Namespace.TYPES || (namespace == Namespace.VALUES && declaration.blockFields == null)
        is RattleEnumVariant -> namespace == Namespace.TYPES || (namespace == Namespace.VALUES && declaration.blockFields == null)
        is RattlePatBinding, is RattleConstParam, is RattleFnItem, is RattleConstItem, is RattleStaticItem -> namespace == Namespace.VALUES
        is RattleMacroDef -> namespace == Namespace.MACROS
        else -> false
    }

    /** Whether a target of a def map is a name of [namespace]. */
    private fun isOf(target: DefTarget, namespace: Namespace): Boolean = when (target) {
        is ModuleTarget -> namespace == Namespace.TYPES
        is VariantTarget -> namespace == Namespace.TYPES || (namespace == Namespace.VALUES && target.shape != FieldsShape.BLOCK)
        is ItemTarget -> when (target.kind) {
            ItemKind.FUNCTION, ItemKind.CONST, ItemKind.STATIC -> namespace == Namespace.VALUES
            ItemKind.STRUCT -> namespace == Namespace.TYPES || (namespace == Namespace.VALUES && target.shape != FieldsShape.BLOCK)
            ItemKind.ENUM, ItemKind.TRAIT, ItemKind.TYPE_ALIAS, ItemKind.IMPL -> namespace == Namespace.TYPES
            ItemKind.MACRO -> namespace == Namespace.MACROS
        }
    }

    // ---- macros ---------------------------------------------------------------------------------------------------

    /** The macro that the lone name of a call means: for a call among the items of a module, what the def map found. */
    private fun macroAt(path: PsiElement, module: ModuleData, name: String): ItemTarget? {
        val call = path.parent as? RattleMacroCall
        val item = call?.parent as? RattleMacroItem
        if (item != null) {
            handleOf(item)?.let { handle -> module.defMap.resolvedCalls[handle]?.let { return it } }
        }
        return RattleNameLookup.resolveMacro(module, TreePath(listOf(name)), positionOf(path, module))
    }

    /** The place of [element] in the text of its crate, as far as the items of modules tell it: that of the item around it. */
    internal fun positionOf(element: PsiElement, module: ModuleData): IntArray? {
        var item: PsiElement? = element
        while (item != null) {
            if (item is PsiFile) {
                // an expansion that no def map has stands where its call does
                item = (item as? RattleFile)?.expansionContext ?: return null
                continue
            }
            if (item is RattleItem && (item.parent is RattleFile || (item.parent as? RattleItemList)?.parent.let { it is RattleModItem || it is RattleExternBlock })) {
                val handle = handleOf(item)
                if (handle != null) return module.defMap.positionOf(handle)
            }
            item = item.parent
        }
        return null
    }

    // ---- constants in patterns ------------------------------------------------------------------------------------

    private fun computeConstant(binding: RattlePatBinding): PsiElement? {
        if (binding.isRef || binding.isMut || binding.subPat != null || binding.isParameter) return null
        if (binding.firstChild != binding.lastChild) return null // `pin x`
        val name = binding.name ?: return null
        // the items and the imports of the blocks around the pattern; the first value of that name decides
        var found: Scoped? = null
        RattleScopes.processDeclarations(binding, true, true, false, name) { declared, declaration ->
            found = when (declared) {
                name -> lexicalTarget(declaration, binding, VALUES_ONLY)
                RattleScopes.GLOB -> globbed(declaration as RattleUseTree, binding, name, VALUES_ONLY)
                else -> null
            }
            found == null
        }
        when (val local = found) {
            is Scoped.Local -> return local.elements.firstOrNull(::isConstantLike)
            is Scoped.Def -> return constantAmong(local.bindings)
            else -> {}
        }
        val module = moduleOf(binding) ?: return null
        return constantAmong(RattleNameLookup.first(module, name, Namespace.VALUES))
    }

    private fun constantAmong(bindings: List<Binding>): PsiElement? {
        for (binding in bindings) {
            val isConstant = when (val target = binding.target) {
                is VariantTarget -> target.shape == FieldsShape.UNIT
                is ItemTarget -> target.kind == ItemKind.CONST || target.kind == ItemKind.STATIC ||
                    (target.kind == ItemKind.STRUCT && target.shape == FieldsShape.UNIT)
                is ModuleTarget -> false
            }
            if (isConstant) psiOf(binding.target)?.let { return it }
        }
        return null
    }

    private fun isConstantLike(element: PsiElement): Boolean = when (element) {
        is RattleConstItem, is RattleStaticItem -> true
        is RattleStructItem -> element.isUnit
        is RattleEnumVariant -> element.isUnit
        else -> false
    }

    // ---- traits ---------------------------------------------------------------------------------------------------

    /** The traits that a module names: its items, its imports with and without a name, what its globs bring, and the preludes. */
    private fun traitsOf(module: ModuleData): Collection<ItemTarget> {
        module.traitsInScope?.let { return it }
        val traits = LinkedHashSet<ItemTarget>()
        fun addAll(bindings: List<Binding>) {
            for (binding in bindings) (binding.target as? ItemTarget)?.takeIf { it.kind == ItemKind.TRAIT }?.let { traits += it }
        }
        // A name that the module has hides the one of a prelude, and a prelude hides the ones after it: with
        // `std::prelude::unconfined` in force, its `Expect` is in scope and the one of `core`'s prelude is not.
        val named = HashSet<String>()
        module.types.forEach { name, bindings ->
            addAll(bindings)
            named += name
        }
        addAll(module.unnamed)
        addAll(module.globbedUnnamed)
        for (prelude in module.defMap.stdPreludes + listOfNotNull(module.defMap.prelude)) {
            val hidden = HashSet<String>()
            prelude.types.forEach { name, bindings ->
                val seen = bindings.filter { it.visibility == Visibility.Public }
                if (seen.isNotEmpty()) {
                    if (name !in named) addAll(seen)
                    hidden += name
                }
            }
            named += hidden
        }
        return traits.toList().also { module.traitsInScope = it }
    }

    private fun mayDeclare(trait: ItemTarget, memberName: String): Boolean {
        val item = trait.owner.defMap.treeItem(trait.handle) as? TreeTrait ?: return true
        return item.hasMacroMembers || memberName in item.memberNames
    }

    private fun leavesOf(tree: RattleUseTree?): List<RattleUseTree> {
        if (tree == null) return emptyList()
        val group = tree.useGroup ?: return listOf(tree)
        return group.useTrees.flatMap(::leavesOf)
    }

    /** What `path::*` in a block brings. */
    private fun globMembers(star: RattleUseTree): List<DefTarget> {
        val opened = (star.path ?: star.parentUseTree?.path)?.let(::scoped) as? Scoped.Def ?: return emptyList()
        val targets = ArrayList<DefTarget>()
        for (binding in opened.bindings) {
            val module = (binding.target as? ModuleTarget)?.module ?: continue
            module.types.forEach { _, bindings -> for (member in bindings) targets += member.target }
        }
        return targets
    }

    // ---- between the PSI and the def maps -------------------------------------------------------------------------

    /** The file of the project that holds [element], or for an element of an expansion the call that led to it. */
    private fun virtualFileOf(element: PsiElement): VirtualFile? {
        var file = element.containingFile ?: return null
        while (true) file = (file as? RattleFile)?.expansionContext?.containingFile ?: break
        return file.originalFile.virtualFile
    }

    /**
     * The module that [element] stands in, or null for a file that is no part of the project and for a module in
     * a block. An element of an expansion stands in the module of the call, or in a module that the expansion
     * itself declares.
     */
    internal fun moduleOf(element: PsiElement): ModuleData? {
        var parent = element.parent
        while (parent != null && parent !is PsiFile) {
            if (parent is RattleModItem && parent.isInline) return moduleDeclaredBy(parent)
            parent = parent.parent
        }
        val containing = element.containingFile ?: return null
        val expansion = ExpansionInfo.of(containing)
        if (expansion != null) return expansion.module ?: moduleOf(expansion.context)
        val file = containing.originalFile.virtualFile ?: return null
        return defMaps.placeOf(file)?.module
    }

    /** The `impl` or the trait around [element], also when a macro call stands between them. */
    internal fun implOrTraitAround(element: PsiElement): PsiElement? {
        var current: PsiElement? = element.parent
        while (current != null) {
            if (current is RattleImplItem || current is RattleTraitItem) return current
            current = if (current is PsiFile) (current as? RattleFile)?.expansionContext else current.parent
        }
        return null
    }

    /** The module that `mod name { .. }`, `mod name;` or the root file of a crate declares. */
    internal fun moduleDeclaredBy(declaration: PsiElement): ModuleData? = when (declaration) {
        is RattleFile -> declaration.originalFile.virtualFile?.let { defMaps.placeOf(it)?.module }
        is RattleModItem -> RattleCycles.cached(declaration, DECLARED, null, ::anyChange) {
            val around = moduleOf(declaration)
            val handle = handleOf(declaration)
            Optional.ofNullable(if (around == null || handle == null) null else around.defMap.inlineModules[handle] ?: around.children[declaration.name])
        }?.orElse(null)
        else -> null
    }

    /** The place of an item of a file, of a `mod` or of an `extern` block; null for an item of a block, an impl or a trait. */
    internal fun handleOf(item: PsiElement): ItemHandle? {
        val containing = item.containingFile ?: return null
        val expansion = ExpansionInfo.of(containing)
        val source: TreeSource = if (expansion != null) {
            // only the expansions that a def map has are places of its items
            expansion.source ?: return null
        } else {
            val file = containing.originalFile.virtualFile ?: return null
            TreeSource.File(file.canonicalFile ?: file)
        }
        val indices = ArrayList<Int>(2)
        var current = item
        while (true) {
            val holder = current.parent ?: return null
            var index = 0
            var sibling = current.prevSibling
            while (sibling != null) {
                if (sibling is RattleItem) index++
                sibling = sibling.prevSibling
            }
            indices += index
            if (holder is PsiFile) break
            val owner = (holder as? RattleItemList)?.parent ?: return null
            if (owner !is RattleModItem && owner !is RattleExternBlock) return null
            current = owner
        }
        indices.reverse()
        return ItemHandle(source, indices.toIntArray())
    }

    /** The item at a place, when the PSI still has one there. */
    internal fun psiOf(handle: ItemHandle): RattleItem? {
        val file = when (val source = handle.source) {
            is TreeSource.File -> if (source.file.isValid) PsiManager.getInstance(project).findFile(source.file) as? RattleFile else null
            is TreeSource.Expansion -> expansionFile(source)
        } ?: return null
        var items = file.items
        var item: RattleItem? = null
        for (index in handle.path) {
            item = items.getOrNull(index) ?: return null
            items = when (item) {
                is RattleModItem -> item.itemList?.items
                is RattleExternBlock -> item.itemList?.items
                else -> null
            } ?: emptyList()
        }
        return item
    }

    /** The file of what a macro call among items or a derive expands to, made from the text that the def map has. */
    private fun expansionFile(source: TreeSource.Expansion): RattleFile? {
        val site = psiOf(source.site) ?: return null
        if (source.derive >= 0) return expansions.deriveExpansion(site, source.derive)?.file
        val call = (site as? RattleMacroItem)?.macroCall ?: return null
        return expansions.expansionOf(call)?.file
    }

    internal fun psiOf(target: DefTarget): PsiElement? = when (target) {
        is ItemTarget -> psiOf(target.handle)
        is VariantTarget -> (psiOf(target.enum.handle) as? RattleEnumItem)?.variants?.getOrNull(target.index)
        is ModuleTarget -> {
            val module = target.module
            val declaration = module.declaration
            when {
                declaration != null -> psiOf(declaration)
                else -> module.file?.takeIf { it.isValid }?.let { PsiManager.getInstance(project).findFile(it) as? RattleFile }
            }
        }
    }

    internal fun psiOf(bindings: List<Binding>): List<PsiElement> {
        if (bindings.size == 1) return psiOf(bindings[0].target)?.let { listOf(it) } ?: emptyList()
        val elements = LinkedHashSet<PsiElement>()
        for (binding in bindings) psiOf(binding.target)?.let { elements += it }
        return elements.toList()
    }

    // ---- for completion and the guesses of references -------------------------------------------------------------

    /** Every name that the module of [place] has, with what it means: its items, its imports, what its globs bring. */
    internal fun namesInScope(place: PsiElement): Map<String, List<Binding>> {
        val module = moduleOf(place) ?: return emptyMap()
        val names = LinkedHashMap<String, List<Binding>>()
        fun add(name: String, bindings: List<Binding>) {
            if (name !in names) names[name] = bindings
        }
        for (namespace in Namespace.entries) module.scope(namespace).forEach(::add)
        for (entry in module.defMap.externCrates) add(entry.name, listOf(RattleNameLookup.moduleBinding(entry.root)))
        for (prelude in module.defMap.stdPreludes + listOfNotNull(module.defMap.prelude)) {
            for (namespace in Namespace.entries) prelude.scope(namespace).forEach { name, bindings ->
                val seen = bindings.filter { it.visibility == Visibility.Public }
                if (seen.isNotEmpty()) add(name, seen)
            }
        }
        return names
    }

    /** What a target of a def map is called where names are listed: `function`, `module`, `variant`. */
    private fun kindOf(target: DefTarget): String = when (target) {
        is ModuleTarget -> "module"
        is VariantTarget -> "variant"
        is ItemTarget -> when (target.kind) {
            ItemKind.FUNCTION -> "function"
            ItemKind.CONST -> "const"
            ItemKind.STATIC -> "static"
            ItemKind.STRUCT -> "struct"
            ItemKind.ENUM -> "enum"
            ItemKind.TRAIT -> "trait"
            ItemKind.TYPE_ALIAS -> "type"
            ItemKind.IMPL -> "impl"
            ItemKind.MACRO -> "macro"
        }
    }

    /** The names that code at [place] can write with nothing before them, each with the kind of what it means. */
    internal fun namesForCompletion(place: PsiElement): Map<String, String> {
        val names = LinkedHashMap<String, String>()
        for ((name, bindings) in namesInScope(place)) {
            if (!name.startsWith(RattleDefMap.DOLLAR_CRATE_PREFIX)) names[name] = kindOf(bindings[0].target)
        }
        // the crates that the code can name
        crateOf(place)?.nameableCrates?.keys?.forEach { names.putIfAbsent(it, "crate") }
        return names
    }

    /**
     * The names that can follow the `::` that [position] stands after, each with its kind; null when no `::`
     * stands before it. Only what the place can see is listed.
     */
    internal fun membersForCompletion(position: PsiElement): Map<String, String>? {
        val path = position.parent as? RattlePath ?: return null
        val typeQualifier = path.typeQualifier
        val qualifier = if (typeQualifier != null) typeQualifier.traitRef else qualifierOf(path)
        if (qualifier == null) return if (typeQualifier != null) emptyMap() else null
        val from = moduleOf(path)
        val members = LinkedHashMap<String, String>()
        when (val before = scoped(qualifier)) {
            is Scoped.Def -> for (binding in before.bindings) {
                when (val target = binding.target) {
                    is ModuleTarget -> for (namespace in Namespace.entries) target.module.scope(namespace).forEach { name, bindings ->
                        val seen = bindings.firstOrNull { from == null || from.canSee(it.visibility) }
                        if (seen != null) members.putIfAbsent(name, kindOf(seen.target))
                    }
                    is ItemTarget -> when (target.kind) {
                        ItemKind.ENUM -> for (variant in RattleNameLookup.variants(target, null, Namespace.TYPES)) {
                            members.putIfAbsent((variant.target as VariantTarget).name, "variant")
                        }
                        ItemKind.TRAIT, ItemKind.IMPL -> psiOf(target)?.let { addMembers(it, members) }
                        else -> {}
                    }
                    is VariantTarget -> {}
                }
            }
            is Scoped.Local -> for (element in before.elements) {
                if (element is RattleEnumItem) element.variants.forEach { variant -> variant.name?.let { members.putIfAbsent(it, "variant") } }
                addMembers(element, members)
            }
            else -> {}
        }
        return members
    }

    private fun addMembers(owner: PsiElement, members: MutableMap<String, String>) {
        for (member in membersOf(owner)) {
            val named = member as? RattleNamedElement ?: continue
            named.name?.let { members.putIfAbsent(it, named.kindLabel()) }
        }
    }

    /** The names that `module::` can be followed by, for a module that a path names. */
    internal fun membersOfModule(module: PsiElement, name: String): List<PsiElement> {
        val data = moduleDeclaredBy(module) ?: return emptyList()
        val found = Namespace.entries.flatMap { data.get(it, name) }
        return psiOf(RattleNameLookup.distinct(found))
    }

    /**
     * What a path that is written as tokens means at [place]: the names of [segments] one after another, the
     * last of them as a type, and when [orMacro] as a macro too. A `#[derive(..)]` names its traits so.
     */
    internal fun resolveNames(place: PsiElement, segments: List<String>, isAbsolute: Boolean, orMacro: Boolean): List<PsiElement> {
        val module = moduleOf(place) ?: return emptyList()
        val path = TreePath(segments, isAbsolute)
        val found = ArrayList<Binding>()
        (RattleNameLookup.resolve(module, path, Namespace.TYPES) as? LookupResult.Found)?.let { found += it.bindings }
        if (orMacro) {
            RattleNameLookup.resolveMacro(module, path, positionOf(place, module))?.let { found += Binding(it, Visibility.Public, Binding.Origin.OWN) }
        }
        return psiOf(RattleNameLookup.distinct(found))
    }

    /** The def map that holds [element], for the tests and the report of the corpus. */
    internal fun defMapOf(element: PsiElement): RattleDefMap? = moduleOf(element)?.defMap

    companion object {
        /**
         * Where an element of an expansion is in the text of a file: the token of the call that was copied to its
         * name, or the call itself when the macro wrote it. An element of a file is its own place.
         */
        fun sourceOf(element: PsiElement): PsiElement {
            var current: PsiElement = (element as? com.intellij.psi.PsiNameIdentifierOwner)?.nameIdentifier ?: element
            while (true) {
                val info = ExpansionInfo.of(current.containingFile) ?: return if (current === ((element as? com.intellij.psi.PsiNameIdentifierOwner)?.nameIdentifier ?: element)) element else current
                val copied = info.sourceRangeOf(current)
                current = copied?.let { info.context.containingFile?.findElementAt(it.startOffset) } ?: info.context
            }
        }

        private val SCOPED: Key<CachedValue<Scoped>> = Key.create("rattle.names.scoped")
        private val CONSTANT: Key<CachedValue<Optional<PsiElement>?>> = Key.create("rattle.names.constant")
        private val DECLARED: Key<CachedValue<Optional<ModuleData>?>> = Key.create("rattle.names.declared")
        private val VALUES_ONLY = listOf(Namespace.VALUES)
        private const val MAX_EXPANSION_DEPTH = 64

        fun getInstance(project: Project): RattleNameResolutionImpl = project.service()
    }
}
