package com.anthropic.rattle.ide.rattle.types.psi

import java.lang.ref.SoftReference
import com.anthropic.rattle.ide.rattle.crates.RattleCrate
import com.anthropic.rattle.ide.rattle.crates.RattleCrateGraph
import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.rattle.resolve.RattleNameResolution
import com.anthropic.rattle.ide.rattle.resolve.RattlePathResolution
import com.anthropic.rattle.ide.rattle.types.*
import com.anthropic.rattle.ide.rattle.types.solve.elaborate
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import java.util.concurrent.ConcurrentHashMap

/**
 * The facts of the program for the type system, read from PSI through name resolution.
 *
 * One instance serves a project until a declaration may have changed
 * ([RattleChangeTracker.declarationsStamp]), and is then replaced as a whole: every answer is computed on
 * first use and kept, so an edit inside a body costs nothing here. Answers are per declaration and the same
 * for every crate, except which impls and lang items are seen, which a [CrateView] decides.
 *
 * The answers hold declarations as PSI, so the project holds the instance softly: it never keeps a file's
 * tree in memory that nothing else needs.
 *
 * It is safe to ask from several threads in read actions. A declaration that leads back to itself (an alias
 * of itself, supertraits in a circle, an impl that mentions itself) gets an empty answer where the circle
 * closes. A cancelled computation keeps nothing.
 */
class RattlePsiDatabase private constructor(val project: Project, val names: RattleNameResolution) {
    private val views = ConcurrentHashMap<Any, CrateView>()
    private val genericsCache = ConcurrentHashMap<Any, Generics>()
    private val paramsCache = ConcurrentHashMap<Any, Generics>()
    private val adtCache = ConcurrentHashMap<Any, AdtData>()
    private val traitCache = ConcurrentHashMap<Any, TraitData>()
    private val assocCache = ConcurrentHashMap<Any, AssocTypeData>()
    private val headerCache = ConcurrentHashMap<Any, ImplHeader>()
    private val implCache = ConcurrentHashMap<Any, ImplData>()
    private val sigCache = ConcurrentHashMap<Any, FnSig>()
    private val constCache = ConcurrentHashMap<Any, ConstData>()
    private val opaqueCache = ConcurrentHashMap<Any, OpaqueData>()
    private val crateIndexes = ConcurrentHashMap<Any, CrateIndex>()

    private val inProgress = ThreadLocal.withInitial { HashSet<Any>() }
    private val depth = ThreadLocal.withInitial { intArrayOf(0) }

    private val libraryPresent: Boolean by lazy(LazyThreadSafetyMode.PUBLICATION) {
        RattleCrateGraph.getInstance(project).crates.any { it.isStandardLibrary }
    }

    /** The self type and the trait of an impl, which its members are lowered against. */
    class ImplHeader(val selfTy: Ty, val traitRef: TraitRef?, val unsizedTrait: TraitDef?)

    // ---- guards -------------------------------------------------------------------------------------------

    private inline fun <V : Any> memo(cache: ConcurrentHashMap<Any, V>, key: Any, onCycle: () -> V, compute: () -> V): V {
        cache[key]?.let { return it }
        val token = Token(cache, key)
        val active = inProgress.get()
        if (!active.add(token)) return onCycle()
        try {
            ProgressManager.checkCanceled()
            val value = compute()
            return cache.putIfAbsent(key, value) ?: value
        } finally {
            active.remove(token)
        }
    }

    /** A query that is under way. The cache is told by identity: its contents, and so its hash, change. */
    private class Token(val cache: Any, val key: Any) {
        override fun equals(other: Any?): Boolean = other is Token && other.cache === cache && other.key == key
        override fun hashCode(): Int = System.identityHashCode(cache) * 31 + key.hashCode()
    }

    /** Runs [compute] unless it is already running for [key] on this thread, as for an alias that names itself. */
    internal inline fun <V> guarded(key: Any, onCycle: V, compute: () -> V): V {
        val active = inProgress.get()
        if (!active.add(key)) return onCycle
        try {
            return compute()
        } finally {
            active.remove(key)
        }
    }

    /** Bounds how deeply the lowering of one type may nest. */
    internal inline fun <V> nested(tooDeep: V, compute: () -> V): V {
        val counter = depth.get()
        if (counter[0] > MAX_NESTING) return tooDeep
        counter[0]++
        try {
            return compute()
        } finally {
            counter[0]--
        }
    }

    // ---- places -------------------------------------------------------------------------------------------

    /** The `impl`, `trait` or `extern` block whose member [element] is, through a macro call among the members too. */
    fun memberOwner(element: PsiElement): PsiElement? {
        var current: PsiElement? = element.parent
        while (current != null) {
            when (current) {
                is RattleImplItem, is RattleTraitItem -> return current
                is RattleItemList, is RattleMacroItem, is RattleMacroCall -> current = current.parent
                is PsiFile -> current = current.context
                else -> return null
            }
        }
        return null
    }

    /** The generic declaration around [element]: the nearest function, impl, trait, struct, enum or alias. */
    fun genericOwner(element: PsiElement): PsiElement? {
        var current: PsiElement? = element
        while (current != null) {
            if (current is RattleGenericDeclaration) return current
            current = if (current is PsiFile) current.context else current.parent
        }
        return null
    }

    fun defOf(element: PsiElement): GenericDef? = when (element) {
        is RattleFnItem -> FnPsiDef(element)
        is RattleStructItem, is RattleEnumItem -> AdtPsiDef(element)
        is RattleTraitItem -> TraitPsiDef(element)
        is RattleImplItem -> ImplPsiDef(element)
        is RattleConstItem -> ConstPsiDef(element)
        is RattleTypeAliasItem -> if (memberOwner(element) is RattleTraitItem) AssocTypePsiDef(element) else AliasGenerics(element)
        else -> null
    }

    fun viewFor(place: PsiElement): CrateView {
        val crate = names.crateOf(place)
        // A file that no crate reaches sees its own impls and every crate's.
        val key: Any = crate ?: (topFile(place) ?: this)
        return views.computeIfAbsent(key) { CrateView(crate, if (crate == null) topFile(place) else null) }
    }

    /** What a place outside every crate sees: the impls of all the crates of the project. */
    fun viewOfAllCrates(): CrateView = views.computeIfAbsent(this) { CrateView(null, null) }

    private fun topFile(place: PsiElement): PsiFile? {
        var file = place.containingFile ?: return null
        while (true) file = file.context?.containingFile ?: break
        return file.originalFile
    }

    /** The lowering for the header of the declaration that holds [place]. */
    internal fun lowering(place: PsiElement): RattleTypeLowering = RattleTypeLowering(this, viewFor(place))

    /** The trait that a path in a bound or an impl names; one that nothing declares is told by its name. */
    fun traitNamedBy(path: RattlePath): TraitDef? = when (val resolved = names.resolvePath(path)) {
        is RattlePathResolution.Resolved -> resolved.targets.filterIsInstance<RattleTraitItem>().firstOrNull()?.let(::TraitPsiDef)
        RattlePathResolution.Unresolved -> path.referenceName?.takeIf { path.typeQualifier == null }?.let(::MissingTraitDef)
        else -> null
    }

    /** The associated type `name` of the bound's trait or of a supertrait, with the bound of the trait that declares it. */
    fun findAssoc(traitRef: TraitRef, name: String): Pair<AssocTypeDef, TraitRef>? {
        traitData(traitRef.trait).assocTypes[name]?.let { return it to traitRef }
        for (reached in elaborate(viewOf(traitRef.trait), listOf(Predicate.Trait(traitRef))).traits) {
            traitData(reached.trait).assocTypes[name]?.let { return it to reached }
        }
        return null
    }

    fun findAssoc(traitRef: TraitRef, assoc: AssocTypeDef): TraitRef? {
        val owner = assocTypeData(assoc).trait
        if (owner == traitRef.trait) return traitRef
        return elaborate(viewOf(traitRef.trait), listOf(Predicate.Trait(traitRef))).traits.firstOrNull { it.trait == owner }
    }

    private fun viewOf(def: DefId): CrateView = def.psi?.let(::viewFor) ?: views.computeIfAbsent(this) { CrateView(null, null) }

    /**
     * The traits that are written as bounds of a parameter where [place] stands: in its own list, and in the
     * `where` clauses of the declarations around the place. It reads the text only, so it can be asked while
     * those very bounds are lowered.
     */
    internal fun writtenBounds(param: GenericParamDef, place: PsiElement): List<RattlePath> {
        val result = ArrayList<RattlePath>()
        when (param) {
            is ImplTraitParamDef -> (param.element as RattleImplType).bounds?.bounds?.mapNotNullTo(result) { it.traitRef }
            is SelfParamDef -> {
                val trait = param.element as RattleTraitItem
                trait.superTraitBounds?.bounds?.mapNotNullTo(result) { it.traitRef }
                wherePaths(trait, result) { isSelfPath(it) }
            }
            is TypeParamPsiDef -> {
                val declared = param.element as RattleTypeParam
                declared.bounds?.bounds?.mapNotNullTo(result) { it.traitRef }
                var holder = genericOwner(place)
                while (holder != null) {
                    wherePaths(holder as RattleGenericDeclaration, result) { type ->
                        val path = (type as? RattlePathType)?.path
                        path != null && path.qualifier == null &&
                            (names.resolvePath(path) as? RattlePathResolution.Resolved)?.targets?.any { it === declared } == true
                    }
                    holder = holder.parent?.let(::genericOwner)
                }
            }
        }
        return result
    }

    private fun isSelfPath(type: RattleTypeRef?): Boolean {
        val path = (type as? RattlePathType)?.path ?: return false
        return path.qualifier == null && path.referenceName == "Self"
    }

    private inline fun wherePaths(holder: RattleGenericDeclaration, result: MutableList<RattlePath>, isSubject: (RattleTypeRef?) -> Boolean) {
        val clauses = (holder as? RattleTypeAliasItem)?.whereClauses ?: listOfNotNull(holder.whereClause)
        for (clause in clauses) {
            for (predicate in clause.predicates) {
                if (isSubject(predicate.typeRef)) predicate.bounds?.bounds?.mapNotNullTo(result) { it.traitRef }
            }
        }
    }

    // ---- generics -----------------------------------------------------------------------------------------

    /** The parameters of a declaration with those of its impl or trait first, and no bounds: it leads to no other query. */
    internal fun genericsWithoutBounds(def: GenericDef): Generics = memo(paramsCache, def, { Generics.EMPTY }) {
        when (def) {
            is MissingTraitDef -> Generics(listOf(MissingSelfParam(def)))
            is MissingAssocTypeDef -> genericsWithoutBounds(def.trait)
            is DerivedImplDef -> genericsWithoutBounds(AdtPsiDef(def.adt))
            is VariantPsiDef -> genericsWithoutBounds(variantOwner(def))
            is OpaquePsiDef -> genericOwner(def.element)?.let(::defOf)?.let(::genericsWithoutBounds) ?: Generics.EMPTY
            is AsyncFnFutureDef -> genericsWithoutBounds(FnPsiDef(def.element as RattleFnItem))
            is AliasGenerics -> Generics(ownParams(def.alias))
            is RattlePsiDef -> {
                val element = def.element
                val parent = parentDef(element)?.let(::genericsWithoutBounds)
                val own = ArrayList<GenericParamDef>()
                if (element is RattleTraitItem) own.add(SelfParamDef(element))
                (element as? RattleGenericDeclaration)?.let { own.addAll(ownParams(it)) }
                if (element is RattleFnItem) RattleTypeLowering.implTraitParams(element).mapTo(own) { ImplTraitParamDef(it) }
                Generics((parent?.params ?: emptyList()) + own, parent?.params?.size ?: 0)
            }
            else -> Generics.EMPTY
        }
    }

    private fun ownParams(declaration: RattleGenericDeclaration): List<GenericParamDef> =
        declaration.typeParamList?.allParams.orEmpty().mapNotNull {
            when (it) {
                is RattleTypeParam -> TypeParamPsiDef(it)
                is RattleConstParam -> ConstParamPsiDef(it)
                else -> null
            }
        }

    /** The impl or trait whose parameters a member has before its own. */
    private fun parentDef(element: PsiElement): GenericDef? {
        if (element is RattleImplItem || element is RattleTraitItem || element is RattleStructItem || element is RattleEnumItem) return null
        return memberOwner(element)?.let(::defOf)
    }

    fun generics(def: GenericDef): Generics = memo(genericsCache, def, { genericsWithoutBounds(def) }) {
        val bare = genericsWithoutBounds(def)
        when (def) {
            is MissingTraitDef, is MissingAssocTypeDef, is AliasGenerics -> bare
            is VariantPsiDef -> generics(variantOwner(def))
            is OpaquePsiDef -> genericOwner(def.element)?.let(::defOf)?.let(::generics) ?: bare
            is AsyncFnFutureDef -> generics(FnPsiDef(def.element as RattleFnItem))
            is DerivedImplDef -> {
                val adt = generics(AdtPsiDef(def.adt))
                // A derive asks its trait of each type parameter.
                val added = adt.params.filter { it is TypeParamDef }.map { Predicate.Trait(TraitRef(def.trait, listOf(Ty.Param(it)))) }
                Generics(adt.params, 0, adt.defaults, adt.predicates + added)
            }
            is RattlePsiDef -> genericsOf(def, bare)
            else -> bare
        }
    }

    private fun genericsOf(def: RattlePsiDef, bare: Generics): Generics {
        val element = def.element
        val lowering = lowering(element)
        val parent = parentDef(element)?.let(::generics)
        val defaults = HashMap<GenericParamDef, Ty>()
        val predicates = ArrayList<Predicate>()
        parent?.let {
            defaults.putAll(it.defaults)
            predicates.addAll(it.predicates)
        }
        val owner = memberOwner(element)
        if (owner is RattleTraitItem && element !is RattleTraitItem) {
            // Using a member of a trait requires the trait of `Self`, and its body may assume it.
            val trait = TraitPsiDef(owner)
            predicates.add(Predicate.Trait(TraitRef(trait, genericsWithoutBounds(trait).identity)))
        }
        val declaration = element as? RattleGenericDeclaration
        for (param in declaration?.typeParamList?.allParams.orEmpty()) {
            when (param) {
                is RattleTypeParam -> {
                    val def = TypeParamPsiDef(param)
                    param.defaultType?.let { defaults[def] = lowering.lower(it) }
                    predicates.addAll(lowering.predicatesOf(Ty.Param(def), param.bounds))
                }
                is RattleConstParam -> param.defaultValue?.let { defaults[ConstParamPsiDef(param)] = lowering.lowerConst(it) }
            }
        }
        val clauses = (element as? RattleTypeAliasItem)?.whereClauses ?: listOfNotNull(declaration?.whereClause)
        for (clause in clauses) {
            for (predicate in clause.predicates) {
                val subject = predicate.typeRef ?: continue
                // A trait's `where Self: ..` is one of its supertraits.
                if (element is RattleTraitItem && isSelfPath(subject)) continue
                predicates.addAll(lowering.predicatesOf(lowering.lower(subject), predicate.bounds))
            }
        }
        if (element is RattleFnItem) {
            for (type in RattleTypeLowering.implTraitParams(element)) {
                predicates.addAll(lowering.predicatesOf(Ty.Param(ImplTraitParamDef(type)), type.bounds))
            }
        }
        return Generics(bare.params, bare.parentCount, defaults, predicates)
    }

    // ---- declarations -------------------------------------------------------------------------------------

    fun name(def: DefId): String = when (def) {
        is SelfParamDef, is MissingSelfParam -> "Self"
        is ImplTraitParamDef, is OpaquePsiDef -> def.psi?.text ?: "impl _"
        is MissingTraitDef -> def.name
        is MissingAssocTypeDef -> def.name
        is FieldPsiDef -> (def.element as? RattleFieldDecl)?.name ?: (def.element as? RattleTupleField)?.index?.toString() ?: "?"
        is RattlePsiDef -> (def.element as? RattleNamedElement)?.name ?: "?"
        else -> "?"
    }

    fun adtData(adt: AdtDef): AdtData = memo(adtCache, adt, { AdtData(AdtKind.STRUCT, emptyList()) }) {
        val element = (adt as? AdtPsiDef)?.element
        val lowering = element?.let(::lowering)
        fun variant(owner: RattleFieldsOwner, name: String): VariantData {
            val block = owner.blockFields
            val tuple = owner.tupleFields
            val fields = when {
                block != null -> block.fields.filter { !it.isGhost }.map { FieldData(FieldPsiDef(it), it.name ?: "?", lowering!!.lower(it.typeRef)) }
                tuple != null -> tuple.fields.mapIndexed { index, field -> FieldData(FieldPsiDef(field), index.toString(), lowering!!.lower(field.typeRef)) }
                else -> emptyList()
            }
            val shape = if (block != null) VariantShape.NAMED else if (tuple != null) VariantShape.TUPLE else VariantShape.UNIT
            return VariantData(VariantPsiDef(owner), name, shape, fields)
        }
        when (element) {
            is RattleStructItem -> AdtData(AdtKind.STRUCT, listOf(variant(element, element.name ?: "?")))
            is RattleEnumItem -> AdtData(AdtKind.ENUM, element.variants.map { variant(it, it.name ?: "?") })
            else -> AdtData(AdtKind.STRUCT, emptyList())
        }
    }

    fun variantOwner(variant: VariantDef): AdtDef {
        val element = (variant as RattlePsiDef).element
        return AdtPsiDef((element as? RattleEnumVariant)?.enumItem ?: element)
    }

    fun traitData(trait: TraitDef): TraitData = memo(traitCache, trait, { TraitData() }) {
        if (trait is MissingTraitDef) return@memo TraitData(assocTypes = MissingAssocTypes(trait))
        val element = (trait as? TraitPsiDef)?.trait ?: return@memo TraitData()
        val lowering = lowering(element)
        val self = Ty.Param(SelfParamDef(element))
        val supers = ArrayList<Predicate>()
        supers.addAll(lowering.predicatesOf(self, element.superTraitBounds))
        for (predicate in element.whereClause?.predicates.orEmpty()) {
            if (isSelfPath(predicate.typeRef)) supers.addAll(lowering.predicatesOf(self, predicate.bounds))
        }
        val types = LinkedHashMap<String, AssocTypeDef>()
        val methods = LinkedHashMap<String, FnDef>()
        val consts = LinkedHashMap<String, ConstDef>()
        for (member in names.membersOf(element)) {
            when (member) {
                is RattleTypeAliasItem -> member.name?.let { types.putIfAbsent(it, AssocTypePsiDef(member)) }
                is RattleFnItem -> member.name?.let { methods.putIfAbsent(it, FnPsiDef(member)) }
                is RattleConstItem -> member.name?.let { consts.putIfAbsent(it, ConstPsiDef(member)) }
            }
        }
        TraitData(supers, types, methods, consts, element.isUnsafe)
    }

    fun assocTypeData(assoc: AssocTypeDef): AssocTypeData = memo(assocCache, assoc, { AssocTypeData(MissingTraitDef("?"), "?") }) {
        if (assoc is MissingAssocTypeDef) return@memo AssocTypeData(assoc.trait, assoc.name)
        val element = (assoc as AssocTypePsiDef).element as RattleTypeAliasItem
        val trait = TraitPsiDef(memberOwner(element) as RattleTraitItem)
        val lowering = lowering(element)
        val self = Ty.Projection(assoc, genericsWithoutBounds(assoc).identity)
        AssocTypeData(trait, element.name ?: "?", lowering.predicatesOf(self, element.bounds), element.typeRef?.let(lowering::lower))
    }

    internal fun implHeader(impl: ImplDef): ImplHeader = memo(headerCache, impl, { ImplHeader(Ty.Unknown, null, null) }) {
        if (impl is DerivedImplDef) {
            val adt = AdtPsiDef(impl.adt)
            val self = Ty.Adt(adt, genericsWithoutBounds(adt).identity)
            return@memo ImplHeader(self, TraitRef(impl.trait, listOf(self) + lowering(impl.adt).withDefaults(impl.trait, emptyList(), self)), null)
        }
        val element = (impl as ImplPsiDef).impl
        val lowering = lowering(element)
        val view = viewFor(element)
        var written = element.typeRef
        while (written is RattleParenType) written = written.typeRef
        // `impl Trait for str` and `for [T]` are kept as impls of the shared reference, found through the trait.
        val isStr = (written as? RattlePathType)?.path?.let { it.qualifier == null && names.resolvePath(it).let { r -> r is RattlePathResolution.Primitive && r.name == "str" } } == true
        val selfTy = when {
            written is RattleSliceType -> view.langAdt(LangItem.REF_SLICE, listOf(lowering.lower(written.typeRef)))
            isStr -> view.langAdt(LangItem.REF_STR, emptyList())
            else -> lowering.lower(written)
        }
        val isUnsized = written is RattleSliceType || isStr
        val bound = element.traitRef?.let { lowering.lowerTraitPath(it, selfTy) }?.bound
        ImplHeader(selfTy, if (isUnsized) null else bound?.traitRef(selfTy), if (isUnsized) bound?.trait else null)
    }

    fun implData(impl: ImplDef): ImplData = memo(implCache, impl, { ImplData(Ty.Unknown) }) {
        val header = implHeader(impl)
        if (impl is DerivedImplDef) return@memo ImplData(header.selfTy, header.traitRef)
        val element = (impl as ImplPsiDef).impl
        val lowering = lowering(element)
        val methods = LinkedHashMap<String, FnDef>()
        val consts = LinkedHashMap<String, ConstDef>()
        val types = HashMap<AssocTypeDef, AssocTypeValue>()
        val trait = header.traitRef
        for (member in names.membersOf(element)) {
            when (member) {
                is RattleFnItem -> member.name?.let { methods.putIfAbsent(it, FnPsiDef(member)) }
                is RattleConstItem -> member.name?.let { consts.putIfAbsent(it, ConstPsiDef(member)) }
                is RattleTypeAliasItem -> {
                    val name = member.name ?: continue
                    val assoc = trait?.let { findAssoc(it, name)?.first } ?: continue
                    val value = member.typeRef ?: continue
                    types[assoc] = AssocTypeValue(lowering.lower(value), ownParams(member))
                }
            }
        }
        val lang = element.findAttribute("lang")?.stringValue?.let { LangItem.named(it) }
        ImplData(
            header.selfTy, header.traitRef, types, methods, consts, element.name, element.isNegative, lang,
            header.unsizedTrait, isCheckedVersion(element, lang, header),
        )
    }

    /** `is_checked_version` in `compiler/resolve/src/definitions.rt`. */
    private fun isCheckedVersion(impl: RattleImplItem, lang: LangItem?, header: ImplHeader): Boolean {
        if (lang == LangItem.RUST_REF_SLICE || lang == LangItem.RUST_MUT_SLICE || lang == LangItem.RUST_F64) return true
        if (header.traitRef != null || !isInLangRust(impl) || names.crateOf(impl)?.isStandardLibrary != true) return false
        val target = (header.selfTy as? Ty.Adt)?.def?.psi
        return target == null || !isInLangRust(target)
    }

    private fun isInLangRust(element: PsiElement): Boolean {
        val path = element.containingFile?.originalFile?.virtualFile?.path ?: return false
        return "/lang/rust/" in path || path.endsWith("/lang/rust.rt")
    }

    fun fnSignature(fn: FnDef): FnSig = memo(sigCache, fn, { FnSig(emptyList(), Ty.Unknown) }) {
        val element = (fn as? FnPsiDef)?.fn ?: return@memo FnSig(emptyList(), Ty.Unknown)
        val lowering = lowering(element)
        val owner = memberOwner(element)
        val itemOwner = when (owner) {
            is RattleTraitItem -> ItemOwner.Trait(TraitPsiDef(owner))
            is RattleImplItem -> ItemOwner.Impl(ImplPsiDef(owner))
            else -> ItemOwner.Free
        }
        val params = ArrayList<Ty>()
        var receiver: Receiver? = null
        val self = element.selfParam
        if (self != null) {
            val header = (owner as? RattleImplItem)?.let { implHeader(ImplPsiDef(it)) }
            val selfTy = header?.selfTy ?: (owner as? RattleTraitItem)?.let { Ty.Param(SelfParamDef(it)) } ?: Ty.Unknown
            val written = self.typeRef?.let(lowering::lower)
            val view = viewFor(element)
            when {
                written != null -> {
                    receiver = if (written is Ty.Ref && written.pointee == selfTy) Receiver.Reference(written.access) else Receiver.Value
                    params.add(written)
                }
                !self.isRef -> {
                    receiver = if (self.isPinned) Receiver.Reference(Access.OWNING_PINNED) else Receiver.Value
                    params.add(selfTy)
                }
                // `&pin const self` takes the library's `PinRef<&Self>`, by value.
                self.isPinned && !self.isMut -> {
                    receiver = Receiver.Value
                    params.add(view.langAdt(LangItem.PIN_REF, listOf(Ty.ref(selfTy))))
                }
                else -> {
                    val access = if (self.isPinned) Access.PINNED else if (self.isMut) Access.UNIQUE else Access.SHARED
                    receiver = Receiver.Reference(access)
                    val element0 = (selfTy as? Ty.Adt)?.args?.firstOrNull()
                    params.add(
                        when {
                            // `&self` of an impl for `str` or `[T]` is the wide reference itself.
                            header?.unsizedTrait == null -> Ty.Ref(access, selfTy)
                            access == Access.UNIQUE && element0 != null -> view.langAdt(LangItem.MUT_SLICE, listOf(element0))
                            else -> selfTy
                        }
                    )
                }
            }
        }
        for (param in element.valueParams) params.add(lowering.lower(param.typeRef))
        var ret = element.retType?.let { lowering.lower(it.typeRef) } ?: Ty.Unit
        if (element.isAsync) ret = Ty.Opaque(AsyncFnFutureDef(element), genericsWithoutBounds(fn).identity)
        FnSig(params, ret, receiver, itemOwner, element.isAsync, element.isUnsafe, element.isConst)
    }

    fun constData(const: ConstDef): ConstData = memo(constCache, const, { ConstData(Ty.Unknown) }) {
        val element = (const as? ConstPsiDef)?.element as? RattleConstItem ?: return@memo ConstData(Ty.Unknown)
        val owner = when (val holder = memberOwner(element)) {
            is RattleTraitItem -> ItemOwner.Trait(TraitPsiDef(holder))
            is RattleImplItem -> ItemOwner.Impl(ImplPsiDef(holder))
            else -> ItemOwner.Free
        }
        ConstData(lowering(element).lower(element.typeRef), owner)
    }

    fun staticType(static: StaticDef): Ty {
        val element = (static as? StaticPsiDef)?.element as? RattleStaticItem ?: return Ty.Unknown
        return lowering(element).lower(element.typeRef)
    }

    fun constParamType(param: ConstParamDef): Ty {
        val element = (param as? ConstParamPsiDef)?.element as? RattleConstParam ?: return Ty.USIZE
        return element.typeRef?.let { lowering(element).lower(it) } ?: Ty.USIZE
    }

    fun opaqueData(opaque: OpaqueDef): OpaqueData = memo(opaqueCache, opaque, { OpaqueData(emptyList()) }) {
        when (opaque) {
            is OpaquePsiDef -> OpaqueData(lowering(opaque.element).opaqueBounds(opaque.element as RattleImplType))
            is AsyncFnFutureDef -> {
                // An `async fn`'s result is its future, which promises `Future<Output = T>`.
                val fn = opaque.element as RattleFnItem
                val future = viewFor(fn).langItem(LangItem.FUTURE) as? TraitDef
                val output = future?.let { traitData(it).assocTypes["Output"] }
                val ret = fn.retType?.let { lowering(fn).lower(it.typeRef) } ?: Ty.Unit
                if (future == null || output == null) OpaqueData(emptyList())
                else OpaqueData(listOf(TraitBound(future, emptyList(), listOf(AssocBinding(output, emptyList(), ret)))))
            }
            else -> OpaqueData(emptyList())
        }
    }

    fun langItemOf(def: DefId): LangItem? {
        // With no library in the project, a trait that nothing declares is the language's by its usual name.
        if (def is MissingTraitDef) return if (libraryPresent) null else CONVENTIONAL_TRAITS[def.name]
        val owner = def.psi as? RattleAttributeOwner ?: return null
        return owner.findAttribute("lang")?.stringValue?.let { LangItem.named(it) }
    }

    // ---- impls --------------------------------------------------------------------------------------------

    /**
     * The impls of one crate: those of a trait by the trait that the path of their header names, so an impl
     * through `use Trait as T` is found as any other, and the inherent ones by a key for the head of the
     * self type as it is written. The rest of a header is lowered only when a goal asks about its trait or
     * its type, so the first inference in a crate does not lower every impl of the library.
     */
    private class CrateIndex(val byTrait: Map<TraitDef, List<RattleImplItem>>, val inherent: Map<String, List<RattleImplItem>>)

    private fun crateIndex(key: Any, impls: () -> Collection<RattleImplItem>): CrateIndex =
        crateIndexes[key] ?: buildIndex(impls()).let { crateIndexes.putIfAbsent(key, it) ?: it }

    private fun buildIndex(impls: Collection<RattleImplItem>): CrateIndex {
        val byTrait = HashMap<TraitDef, MutableList<RattleImplItem>>()
        val inherent = HashMap<String, MutableList<RattleImplItem>>()
        for (impl in impls) {
            ProgressManager.checkCanceled()
            val trait = impl.traitRef
            if (trait != null) {
                traitNamedBy(trait)?.let { byTrait.getOrPut(it) { ArrayList() }.add(impl) }
                // An impl for `str` or `[T]` is also an inherent impl of the reference.
                val written = impl.typeRef
                if (written is RattleSliceType || (written as? RattlePathType)?.path?.referenceName == "str") {
                    inherent.getOrPut(headKey(written)) { ArrayList() }.add(impl)
                }
            } else {
                inherent.getOrPut(headKey(impl.typeRef)) { ArrayList() }.add(impl)
            }
        }
        return CrateIndex(byTrait, inherent)
    }

    private fun headKey(typeRef: RattleTypeRef?): String {
        var type = typeRef
        while (type is RattleParenType) type = type.typeRef
        return when (type) {
            is RattlePathType -> type.path?.referenceName ?: "?"
            is RattleRefType -> "&"
            is RattleSliceType -> "[]"
            is RattleArrayType -> "[;]"
            is RattleTupleType -> "()"
            is RattlePtrType -> "*"
            is RattleFnPtrType -> "fn"
            is RattleNeverType -> "!"
            is RattleDynType -> "dyn"
            else -> "?"
        }
    }

    /**
     * What one crate sees: its own impls and those of the crates that it depends on, directly or not, and
     * the lang items among them. This is the [TypeDatabase] that an inference is given.
     */
    inner class CrateView internal constructor(
        val crate: RattleCrate?,
        private val orphan: PsiFile?,
        /** The impls that the bodies around a place declare, which name resolution does not list. */
        private val local: List<RattleImplItem> = emptyList(),
    ) : TypeDatabase {
        val db: RattlePsiDatabase get() = this@RattlePsiDatabase

        /**
         * This view with the impls that a body and the bodies around it declare. It is for the inference of
         * that body alone, and is kept with its result.
         */
        fun withLocalImpls(impls: List<RattleImplItem>): CrateView = if (impls.isEmpty()) this else CrateView(crate, orphan, impls)

        /** Whether the crate sees the library, whose lang items are then the only ones. */
        val hasLibrary: Boolean by lazy(LazyThreadSafetyMode.PUBLICATION) {
            if (crate != null) crate.isStandardLibrary || crate.transitiveDependencies.any { it.isStandardLibrary }
            else RattleCrateGraph.getInstance(project).crates.any { it.isStandardLibrary }
        }

        private val langItems = ConcurrentHashMap<LangItem, Any>()
        private val traitImpls = ConcurrentHashMap<TraitDef, List<Pair<ImplDef, TyFingerprint?>>>()
        private val inherentImpls = ConcurrentHashMap<TyFingerprint, List<ImplDef>>()
        private val formOrigins = ConcurrentHashMap<GenericDef, Any>()

        /**
         * Whether the crate's operations are checked, which `#![dialect(Rust)]` at its root turns on: its
         * code sees the panicking version of a library member, and its comparisons call the loose traits.
         */
        val checkedOperations: Boolean by lazy(LazyThreadSafetyMode.PUBLICATION) {
            if (crate?.isRustRoot == true) return@lazy true
            val root = crate?.rootFile?.let { com.intellij.psi.PsiManager.getInstance(project).findFile(it) } ?: orphan
            (root as? RattleFile)?.innerAttributes.orEmpty().any { it.name == "dialect" && it.tokenTree?.contentText?.contains("Rust") == true }
        }

        private val indexes: List<CrateIndex> by lazy(LazyThreadSafetyMode.PUBLICATION) {
            val crates: Collection<RattleCrate> =
                if (crate != null) listOf(crate) + crate.transitiveDependencies else RattleCrateGraph.getInstance(project).crates
            val result = crates.map { crateIndex(it) { names.implsOf(it) } }.toMutableList()
            if (orphan != null) {
                result.add(0, crateIndex(orphan) { nodesOfTypes(orphan, IMPLS).filterIsInstance<RattleImplItem>() })
            }
            if (local.isNotEmpty()) result.add(0, buildIndex(local))
            result
        }

        override fun name(def: DefId): String = db.name(def)
        override fun generics(def: GenericDef): Generics = db.generics(def)
        override fun adtData(adt: AdtDef): AdtData = db.adtData(adt)
        override fun variantOwner(variant: VariantDef): AdtDef = db.variantOwner(variant)
        override fun traitData(trait: TraitDef): TraitData = db.traitData(trait)
        override fun assocTypeData(assoc: AssocTypeDef): AssocTypeData = db.assocTypeData(assoc)
        override fun implData(impl: ImplDef): ImplData = db.implData(impl)
        override fun fnSignature(fn: FnDef): FnSig = db.fnSignature(fn)
        override fun constData(const: ConstDef): ConstData = db.constData(const)
        override fun staticType(static: StaticDef): Ty = db.staticType(static)
        override fun constParamType(param: ConstParamDef): Ty = db.constParamType(param)
        override fun opaqueData(opaque: OpaqueDef): OpaqueData = db.opaqueData(opaque)
        override fun langItemOf(def: DefId): LangItem? = db.langItemOf(def)

        override fun langItem(item: LangItem): DefId? {
            val found = langItems.computeIfAbsent(item) {
                val element = names.langItem(item.attribute, crate)
                val def: DefId? = when (element) {
                    is RattleStructItem, is RattleEnumItem -> AdtPsiDef(element)
                    is RattleTraitItem -> TraitPsiDef(element)
                    is RattleFnItem -> FnPsiDef(element)
                    is RattleImplItem -> ImplPsiDef(element)
                    // With no library in sight, a trait that the language knows is told by its usual name.
                    else -> if (hasLibrary) null else CONVENTIONAL_NAMES[item]?.let(::MissingTraitDef)
                }
                def ?: NONE
            }
            return found as? DefId
        }

        /** The library struct that the compiler knows by this name, at these arguments, or unknown without the library. */
        fun langAdt(item: LangItem, args: List<Ty>): Ty {
            val def = langItem(item) as? AdtDef ?: return Ty.Unknown
            val generics = db.generics(def)
            return Ty.Adt(def, List(generics.params.size) { args.getOrNull(it) ?: generics.defaults[generics.params[it]] ?: Ty.Unknown })
        }

        override fun implsOfTrait(trait: TraitDef, self: TyFingerprint?): Collection<ImplDef> {
            val all = traitImpls[trait] ?: run {
                val found = ArrayList<Pair<ImplDef, TyFingerprint?>>()
                for (index in indexes) {
                    for (impl in index.byTrait[trait].orEmpty()) {
                        ProgressManager.checkCanceled()
                        val def = ImplPsiDef(impl)
                        val header = implHeader(def)
                        if (header.traitRef?.trait == trait) found.add(def to TyFingerprint.of(header.selfTy))
                    }
                }
                traitImpls.putIfAbsent(trait, found) ?: found
            }
            val matching = if (self == null) all.map { it.first } else all.filter { it.second == null || it.second == self }.map { it.first }
            // A derive writes the impl of its trait. Name resolution lists the impl where it can expand the
            // derive; where it can not (a derive of a trait that no library declares), the impl is made up
            // here, and only then, so a type never has both.
            val adt = (self as? TyFingerprint.Adt)?.def?.psi as? RattleAttributeOwner ?: return matching
            if (all.any { it.second == self } || !derives(adt, trait)) return matching
            return matching + DerivedImplDef(adt, trait)
        }

        /** Whether `#[derive(..)]` of the type names the trait: by resolution, or by its name for a trait that nothing declares. */
        private fun derives(adt: RattleAttributeOwner, trait: TraitDef): Boolean {
            val name = db.name(trait)
            for (attribute in adt.attributes) {
                for (path in attribute.derivePaths) {
                    val last = path.name.substringAfterLast("::")
                    if (last != name) continue
                    if (trait is MissingTraitDef) return true
                    val resolved = names.resolvePathText(path.name, adt) as? RattlePathResolution.Resolved ?: continue
                    if (resolved.targets.any { it === trait.psi }) return true
                }
            }
            return false
        }

        override fun inherentImpls(self: TyFingerprint): Collection<ImplDef> = inherentImpls[self] ?: run {
            val found = ArrayList<ImplDef>()
            val keys = keysOf(self)
            for (index in indexes) {
                for (key in keys) {
                    for (impl in index.inherent[key].orEmpty()) {
                        ProgressManager.checkCanceled()
                        val def = ImplPsiDef(impl)
                        val header = implHeader(def)
                        if (TyFingerprint.of(header.selfTy) == self && (header.traitRef == null) && def !in found) found.add(def)
                    }
                }
            }
            inherentImpls.putIfAbsent(self, found) ?: found
        }

        /** How the head of a type with this fingerprint may be written in the header of an impl. */
        private fun keysOf(self: TyFingerprint): List<String> = when (self) {
            is TyFingerprint.Adt -> {
                val keys = arrayListOf(db.name(self.def), "Self")
                when (db.langItemOf(self.def)) {
                    LangItem.REF_SLICE -> keys += listOf("&", "[]")
                    LangItem.REF_STR -> keys += listOf("&", "str")
                    LangItem.MUT_SLICE, LangItem.REF_DYN, LangItem.MUT_DYN, LangItem.PIN_DYN, LangItem.PIN_REF -> keys += "&"
                    else -> {}
                }
                formOf(self.def)?.let { keys += db.name(it.base) }
                keys
            }
            is TyFingerprint.Int -> listOf(self.kind.text)
            is TyFingerprint.Float -> listOf(self.kind.text)
            TyFingerprint.Bool -> listOf("bool")
            TyFingerprint.Char -> listOf("char")
            is TyFingerprint.Ref -> listOf("&")
            is TyFingerprint.RawPtr -> listOf("*")
            TyFingerprint.Tuple -> listOf("()")
            TyFingerprint.Array -> listOf("[;]")
            TyFingerprint.FnPtr -> listOf("fn")
            TyFingerprint.Never -> listOf("!")
            TyFingerprint.Dyn -> listOf("dyn")
            TyFingerprint.Unnameable -> emptyList()
        }

        override fun form(base: GenericDef, kind: FormKind): GenericDef? {
            val owner = base.psi as? RattleAttributeOwner ?: return null
            val attribute = owner.findAttribute(kind.name.lowercase() + "_form") ?: return null
            val name = attribute.argumentPaths().firstOrNull()?.name ?: return null
            return itemNamed(name, owner)?.let { db.defOf(it) }
        }

        /** The struct, enum or trait that a path in the arguments of an attribute names, seen from the item that carries it. */
        private fun itemNamed(path: String, place: PsiElement): PsiElement? {
            val resolved = names.resolvePathText(path, place) as? RattlePathResolution.Resolved ?: return null
            return resolved.targets.firstOrNull { it is RattleStructItem || it is RattleEnumItem || it is RattleTraitItem }
        }

        override fun formOf(def: GenericDef): FormOrigin? {
            val found = formOrigins.computeIfAbsent(def) {
                // The item that names this one as a form has a name that this one's starts with (`Box` and
                // `BoxDyn`), and is seen from where this one is declared; its attribute has to name this one.
                val element = def.psi as? RattleNamedElement
                val name = element?.name
                var origin: FormOrigin? = null
                if (element != null && name != null) {
                    for (kind in FormKind.entries) {
                        val suffix = kind.name.lowercase().replaceFirstChar { it.uppercase() }
                        if (!name.endsWith(suffix)) continue
                        val base = itemNamed(name.removeSuffix(suffix), element)?.let { db.defOf(it) } ?: continue
                        if (form(base, kind) == def) origin = FormOrigin(base, kind)
                    }
                }
                origin ?: NONE
            }
            return found as? FormOrigin
        }

        override fun twinOf(trait: TraitDef): TraitDef? {
            val element = (trait as? TraitPsiDef)?.trait ?: return null
            if (names.crateOf(element)?.isStandardLibrary != true) return null
            val name = "Dyn" + (element.name ?: return null)
            val siblings = (element.parent as? RattleItemHolder)?.items ?: return null
            return siblings.firstOrNull { it is RattleTraitItem && it.name == name }?.let { TraitPsiDef(it as RattleTraitItem) }
        }

        override fun isLibrary(def: DefId): Boolean = def.psi?.let { names.crateOf(it) }?.isStandardLibrary == true
    }

    /** The `Self` of a trait that nothing declares. */
    private class MissingSelfParam(val trait: MissingTraitDef) : TypeParamDef {
        override fun equals(other: Any?): Boolean = other is MissingSelfParam && other.trait == trait
        override fun hashCode(): Int = trait.hashCode() + 1
    }

    /** The associated types of a trait that nothing declares: any name that is asked for. */
    private class MissingAssocTypes(private val trait: MissingTraitDef) : AbstractMap<String, AssocTypeDef>() {
        override val entries: Set<Map.Entry<String, AssocTypeDef>> get() = emptySet()
        override fun get(key: String): AssocTypeDef = MissingAssocTypeDef(trait, key)
        override fun containsKey(key: String): Boolean = true
    }

    companion object {
        private const val MAX_NESTING = 64
        private val NONE = Any()
        private val IMPLS = com.intellij.psi.tree.TokenSet.create(RattleElementTypes.IMPL_ITEM)
        private val INSTANCE = Key.create<SoftReference<Pair<Long, RattlePsiDatabase>>>("rattle.types.database")

        /** The traits that the language knows, by the names that the library gives them. */
        private val CONVENTIONAL_NAMES: Map<LangItem, String> = listOf(
            LangItem.COPY, LangItem.CLONE, LangItem.DROP, LangItem.SEND, LangItem.SYNC, LangItem.UNPIN, LangItem.FN,
            LangItem.FN_MUT, LangItem.FN_ONCE, LangItem.DEREF, LangItem.DEREF_MUT, LangItem.INDEX, LangItem.INDEX_MUT,
            LangItem.PARTIAL_EQ, LangItem.EQ, LangItem.PARTIAL_ORD, LangItem.ORD, LangItem.DEFAULT, LangItem.ITERATOR,
            LangItem.INTO_ITERATOR, LangItem.FUTURE, LangItem.INTO_FUTURE, LangItem.ADD, LangItem.SUB, LangItem.MUL,
            LangItem.DIV, LangItem.REM, LangItem.BIT_AND, LangItem.BIT_OR, LangItem.BIT_XOR, LangItem.SHL, LangItem.SHR,
            LangItem.NEG, LangItem.NOT, LangItem.ADD_ASSIGN, LangItem.SUB_ASSIGN, LangItem.MUL_ASSIGN, LangItem.DIV_ASSIGN,
            LangItem.REM_ASSIGN, LangItem.DEREF_SLICE, LangItem.DEREF_SLICE_MUT, LangItem.DEREF_STR, LangItem.DEREF_UNSIZED,
            LangItem.DEREF_UNSIZED_MUT, LangItem.FROM, LangItem.INTO, LangItem.TRY_FROM,
        ).associateWith { item -> item.name.split('_').joinToString("") { it.lowercase().replaceFirstChar(Char::uppercase) } }

        private val CONVENTIONAL_TRAITS: Map<String, LangItem> = CONVENTIONAL_NAMES.entries.associate { it.value to it.key }

        /** The database of the project as its declarations stand now. */
        fun getInstance(project: Project): RattlePsiDatabase {
            val names = rattleNameResolution(project)
            val stamp = RattleChangeTracker.declarationsStamp(project)
            // The project holds the database softly: it keeps declarations as PSI, and must not keep them alive.
            val current = project.getUserData(INSTANCE)?.get()
            if (current != null && current.first == stamp) return current.second
            val created = RattlePsiDatabase(project, names)
            project.putUserData(INSTANCE, SoftReference(stamp to created))
            return created
        }
    }
}
