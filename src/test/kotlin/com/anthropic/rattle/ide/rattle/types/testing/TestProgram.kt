package com.anthropic.rattle.ide.rattle.types.testing

import com.anthropic.rattle.ide.rattle.types.*
import com.anthropic.rattle.ide.rattle.types.solve.elaborate

internal open class TestDef(val name: String) : DefId {
    override fun toString(): String = name
}

internal class TAdt(name: String) : TestDef(name), AdtDef
internal class TTrait(name: String) : TestDef(name), TraitDef
internal class TFn(name: String) : TestDef(name), FnDef
internal class TVariant(name: String) : TestDef(name), VariantDef
internal class TField(name: String) : TestDef(name), FieldDef
internal class TImpl(name: String) : TestDef(name), ImplDef
internal class TAssoc(name: String) : TestDef(name), AssocTypeDef
internal class TAlias(name: String) : TestDef(name), TypeAliasDef
internal class TConst(name: String) : TestDef(name), ConstDef
internal class TStatic(name: String) : TestDef(name), StaticDef
internal class TOpaque(name: String) : TestDef(name), OpaqueDef
internal class TClosure(name: String) : TestDef(name), ClosureDef
internal class TTypeParam(name: String) : TestDef(name), TypeParamDef
internal class TConstParam(name: String) : TestDef(name), ConstParamDef

/** Where inference variables come from when a test writes `_` or `?name` in a type. */
internal interface VarSource {
    fun fresh(name: String?): Ty
}

/** The names that a type may use at one place: generic parameters, `Self`, and the impl or trait around it. */
internal class Scope(val parent: Scope?, val genericsAst: GenericsAst?) {
    val params = LinkedHashMap<String, GenericParamDef>()
    var selfTy: Ty? = null
    var trait: TTrait? = null
    var impl: TImpl? = null
    var vars: VarSource? = null

    /** The function whose `impl Trait` arguments become parameters, while its signature is lowered. */
    var implicitOwner: TFn? = null
    val implicit = ArrayList<Pair<TTypeParam, List<TypeAst.Path>>>()

    /** The function whose returned `impl Trait` becomes an opaque type. */
    var opaqueOwner: TFn? = null

    fun param(name: String): GenericParamDef? = params[name] ?: parent?.param(name)
    fun selfType(): Ty? = selfTy ?: parent?.selfType()
    fun enclosingTrait(): TTrait? = trait ?: parent?.enclosingTrait()
    fun enclosingImpl(): TImpl? = impl ?: parent?.enclosingImpl()
    fun varSource(): VarSource? = vars ?: parent?.varSource()

    /** The bounds that are written for a parameter here or around, in its list or in a `where` clause. */
    fun boundsOn(name: String): List<TypeAst.Path> {
        val result = ArrayList<TypeAst.Path>()
        genericsAst?.params?.firstOrNull { it.name == name }?.let { result.addAll(it.bounds) }
        genericsAst?.wheres?.forEach { where ->
            val subject = where.subject as? TypeAst.Path
            if (subject != null && subject.qself == null && subject.segments.size == 1 && subject.segments[0].name == name) {
                result.addAll(where.bounds)
            }
        }
        parent?.let { result.addAll(it.boundsOn(name)) }
        return result
    }
}

/**
 * A program in memory, for tests: the declarations of some sources, and the database over them.
 *
 * Everything is in one namespace and every trait is in scope, since name resolution is not what these tests
 * are about. Each answer is lowered on first use and kept, as the IDE's database will do.
 */
internal class TestProgram(library: String?, source: String) : TypeDatabase {
    private val adts = LinkedHashMap<String, TAdt>()
    private val traits = LinkedHashMap<String, TTrait>()
    private val aliases = HashMap<String, TAlias>()
    private val namedImpls = HashMap<String, TImpl>()
    private val fns = HashMap<String, TFn>()
    private val consts = HashMap<String, TestDef>()
    private val impls = ArrayList<TImpl>()

    private val asts = HashMap<TestDef, Any>()
    private val scopes = HashMap<TestDef, Scope>()
    private val owners = HashMap<TestDef, TestDef>()
    private val langs = HashMap<LangItem, TestDef>()
    private val langOf = HashMap<TestDef, LangItem>()
    private val forms = HashMap<Pair<TestDef, FormKind>, String>()
    private val libraryDefs = HashSet<TestDef>()
    private val variantOwners = HashMap<TVariant, TAdt>()
    private val traitAssocs = HashMap<TTrait, LinkedHashMap<String, TAssoc>>()
    private val traitFns = HashMap<TTrait, LinkedHashMap<String, TFn>>()
    private val traitConsts = HashMap<TTrait, LinkedHashMap<String, TConst>>()
    private val implFns = HashMap<TImpl, LinkedHashMap<String, TFn>>()
    private val implConsts = HashMap<TImpl, LinkedHashMap<String, TConst>>()
    private var closures = 0

    val printer = TyPrinter(this)

    init {
        if (library != null) declare(DeclParser(library).items(), true)
        declare(DeclParser(source).items(), false)
    }

    // ---- declaring ----------------------------------------------------------------------------------------

    private fun declare(items: List<ItemAst>, isLibrary: Boolean) {
        for (item in items) {
            val def: TestDef = when (item) {
                is StructAst -> TAdt(item.name).also { adts[item.name] = it }
                is EnumAst -> TAdt(item.name).also { adts[item.name] = it }
                is TraitAst -> TTrait(item.name).also { trait ->
                    traits[item.name] = trait
                    traitAssocs[trait] = item.types.associateTo(LinkedHashMap()) { it.name to member(TAssoc(it.name), it, trait) }
                    traitFns[trait] = item.fns.associateTo(LinkedHashMap()) { it.name to member(TFn(it.name), it, trait) }
                    traitConsts[trait] = item.consts.associateTo(LinkedHashMap()) { it.name to member(TConst(it.name), it, trait) }
                }
                is ImplAst -> TImpl(item.implName ?: "impl").also { impl ->
                    impls.add(impl)
                    item.implName?.let { namedImpls.putIfAbsent(it, impl) }
                    implFns[impl] = item.fns.associateTo(LinkedHashMap()) { it.name to member(TFn(it.name), it, impl) }
                    implConsts[impl] = item.consts.associateTo(LinkedHashMap()) { it.name to member(TConst(it.name), it, impl) }
                }
                is FnAst -> TFn(item.name).also { fns[item.name] = it }
                is ConstAst -> (if (item.isStatic) TStatic(item.name) else TConst(item.name)).also { consts[item.name] = it }
                is AliasAst -> TAlias(item.name).also { aliases[item.name] = it }
            }
            asts[def] = item
            if (isLibrary) {
                libraryDefs.add(def)
                (traitFns[def] ?: implFns[def])?.values?.let(libraryDefs::addAll)
            }
            val lang = item.attrs.lang?.let { LangItem.named(it) }
            if (lang != null) {
                langs.putIfAbsent(lang, def)
                langOf[def] = lang
            }
            for ((kind, target) in item.attrs.forms) {
                val form = FormKind.entries.firstOrNull { it.name.equals(kind, ignoreCase = true) } ?: continue
                forms[def to form] = target
            }
            if (item is FnAst) fnLang(def as TFn, item)
            if (item is TraitAst) item.fns.forEach { fnLang(traitFns[def]!![it.name]!!, it) }
            if (item is ImplAst) item.fns.forEach { fnLang(implFns[def]!![it.name]!!, it) }
        }
    }

    private fun fnLang(def: TFn, ast: FnAst) {
        val lang = ast.attrs.lang?.let { LangItem.named(it) } ?: return
        langs.putIfAbsent(lang, def)
        langOf[def] = lang
    }

    private fun <D : TestDef> member(def: D, ast: Any, owner: TestDef): D {
        asts[def] = ast
        owners[def] = owner
        return def
    }

    // ---- names --------------------------------------------------------------------------------------------

    fun trait(name: String): TTrait = traits[name] ?: error("no trait `$name`")
    fun adt(name: String): TAdt = adts[name] ?: error("no struct or enum `$name`")
    fun fn(name: String): TFn = fns[name] ?: error("no function `$name`")
    fun namedImpl(name: String): TImpl = namedImpls[name] ?: error("no impl named `$name`")
    fun allTraits(): Collection<TTrait> = traits.values
    fun traitMembers(trait: TTrait): Set<String> = traitFns[trait]!!.keys + traitConsts[trait]!!.keys + traitAssocs[trait]!!.keys
    fun newClosure(): TClosure = TClosure("closure#${closures++}")

    /** A generic item by name, as the place that a test's types are written in: a function, a struct, a trait. */
    fun item(name: String): TestDef {
        if ("::" !in name) return fns[name] ?: adts[name] ?: traits[name] ?: error("no item `$name`")
        val (owner, member) = name.split("::", limit = 2)
        traits[owner]?.let { trait -> return traitFns[trait]!![member] ?: error("no method `$name`") }
        val adt = adt(owner)
        return impls.firstNotNullOfOrNull { impl ->
            implFns[impl]!![member]?.takeIf { (implData(impl).selfTy as? Ty.Adt)?.def == adt }
        } ?: error("no method `$name`")
    }

    /** `Trait::name`, `Type::name` of the first impl that has it, or a free function. */
    fun describe(fn: FnDef): String {
        val owner = owners[fn as TestDef] ?: return fn.name
        if (owner is TTrait) return "${owner.name}::${fn.name}"
        val data = implData(owner as TImpl)
        val self = printer.render(data.selfTy)
        val trait = data.traitRef ?: data.unsizedTrait?.let { TraitRef(it, listOf(data.selfTy)) }
        if (trait == null) return "$self::${fn.name}"
        val rendered = printer.render(trait).substringAfter(": ")
        return "<$self as $rendered>::${fn.name}"
    }

    // ---- scopes -------------------------------------------------------------------------------------------

    fun scopeOf(def: TestDef): Scope = scopes.getOrPut(def) {
        val parent = owners[def]?.let { scopeOf(it) }
        val ast = asts[def]
        val genericsAst = when (ast) {
            is StructAst -> ast.generics
            is EnumAst -> ast.generics
            is TraitAst -> ast.generics
            is ImplAst -> ast.generics
            is FnAst -> ast.generics
            is AliasAst -> ast.generics
            is AssocTypeAst -> ast.generics
            else -> null
        }
        val scope = Scope(parent, genericsAst)
        if (def is TTrait) {
            scope.params["Self"] = TTypeParam("Self")
            scope.selfTy = Ty.Param(scope.params["Self"]!!)
            scope.trait = def
        }
        genericsAst?.params?.forEach { scope.params[it.name] = if (it.isConst) TConstParam(it.name) else TTypeParam(it.name) }
        if (def is TImpl) scope.impl = def
        scope
    }

    private fun implScopeWithSelf(impl: TImpl): Scope {
        val scope = scopeOf(impl)
        if (scope.selfTy == null) scope.selfTy = implData(impl).selfTy
        return scope
    }

    // ---- lowering types -----------------------------------------------------------------------------------

    fun lower(ast: TypeAst, scope: Scope): Ty = when (ast) {
        is TypeAst.Never -> Ty.Never
        is TypeAst.Number -> Ty.ConstValue(ast.value)
        is TypeAst.Infer -> scope.varSource()?.fresh(ast.name) ?: Ty.Unknown
        is TypeAst.Tuple -> Ty.Tuple(ast.elements.map { lower(it, scope) })
        is TypeAst.Array -> Ty.Array(lower(ast.element, scope), lower(ast.len, scope))
        is TypeAst.Slice -> error("`[T]` is not a type: write `&[T]`, `&mut [T]` or an item that has a slice form")
        is TypeAst.Ptr -> Ty.RawPtr(ast.isMutable, lower(ast.inner, scope))
        is TypeAst.Fn -> Ty.FnPtr(ast.params.map { lower(it, scope) }, ast.ret?.let { lower(it, scope) } ?: Ty.Unit, ast.isUnsafe)
        is TypeAst.Closure -> Ty.Closure(
            newClosure(),
            ast.params.map { lower(it, scope) },
            ast.ret?.let { lower(it, scope) } ?: scope.varSource()?.fresh(null) ?: Ty.Unknown,
        )
        is TypeAst.Dyn -> lowerDyn(ast, scope)
        is TypeAst.Impl -> lowerImplTrait(ast, scope)
        is TypeAst.Ref -> lowerRef(ast, scope)
        is TypeAst.Path -> lowerPath(ast, scope)
    }

    private fun lowerDyn(ast: TypeAst.Dyn, scope: Scope): Ty.Dyn {
        // The bounds of a `dyn` leave out `Self`, which a placeholder stands for while they are lowered.
        val placeholder = Ty.Unknown
        return Ty.Dyn(ast.bounds.map { lowerBound(it, placeholder, scope) })
    }

    private fun lowerImplTrait(ast: TypeAst.Impl, scope: Scope): Ty {
        var owner: Scope? = scope
        while (owner != null && owner.implicitOwner == null && owner.opaqueOwner == null) owner = owner.parent
        owner ?: error("`impl Trait` outside a function's signature")
        if (owner.implicitOwner != null) {
            val param = TTypeParam("impl " + ast.bounds.joinToString(" + ") { it.segments.last().name })
            owner.implicit.add(param to ast.bounds)
            return Ty.Param(param)
        }
        val fn = owner.opaqueOwner!!
        val opaque = TOpaque("${fn.name}::{opaque}")
        owners[opaque] = fn
        opaqueBounds[opaque] = ast.bounds.map { lowerBound(it, Ty.Unknown, scope) }
        return Ty.Opaque(opaque, ownGenericsIdentity(fn, scope))
    }

    private val opaqueBounds = HashMap<TOpaque, List<TraitBound>>()

    /** The parameters of a function as its own types, before its generics are complete. */
    private fun ownGenericsIdentity(fn: TFn, scope: Scope): List<Ty> {
        val result = ArrayList<Ty>()
        var current: Scope? = scope
        val chain = ArrayList<Scope>()
        while (current != null) {
            chain.add(current)
            current = current.parent
        }
        for (level in chain.asReversed()) level.params.values.forEach { result.add(Ty.Param(it)) }
        return result
    }

    private fun langAdt(item: LangItem, vararg args: Ty): Ty {
        val def = langs[item] as? TAdt ?: error("the program declares no `#[lang = \"${item.attribute}\"]` struct")
        return Ty.Adt(def, args.asList())
    }

    private fun isStr(ast: TypeAst): Boolean =
        ast is TypeAst.Path && ast.qself == null && ast.segments.size == 1 && ast.segments[0].name == "str"

    private fun lowerRef(ast: TypeAst.Ref, scope: Scope): Ty {
        val inner = ast.inner
        return when {
            inner is TypeAst.Slice -> when (ast.access) {
                Access.SHARED -> langAdt(LangItem.REF_SLICE, lower(inner.element, scope))
                else -> langAdt(LangItem.MUT_SLICE, lower(inner.element, scope))
            }
            isStr(inner) -> langAdt(LangItem.REF_STR)
            inner is TypeAst.Dyn -> when (ast.access) {
                Access.SHARED -> langAdt(LangItem.REF_DYN, lowerDyn(inner, scope))
                Access.PINNED -> langAdt(LangItem.PIN_DYN, lowerDyn(inner, scope))
                else -> langAdt(LangItem.MUT_DYN, lowerDyn(inner, scope))
            }
            ast.isSharedPin -> langAdt(LangItem.PIN_REF, Ty.ref(lower(inner, scope)))
            else -> Ty.Ref(ast.access, lower(inner, scope))
        }
    }

    private val primitives: Map<String, Ty> = buildMap {
        put("bool", Ty.Bool)
        put("char", Ty.Char)
        IntKind.entries.forEach { put(it.text, Ty.Int(it)) }
        FloatKind.entries.forEach { put(it.text, Ty.Float(it)) }
    }

    private fun lowerPath(ast: TypeAst.Path, scope: Scope): Ty {
        if (ast.qself != null) {
            val self = lower(ast.qself, scope)
            val segment = ast.segments.single()
            if (ast.qtrait == null) return assocOf(self, null, segment, scope)
            val bound = lowerBound(ast.qtrait, self, scope)
            val traitRef = bound.traitRef(self)
            val (assoc, owner) = findAssoc(bound.trait as TTrait, segment.name) ?: error("no associated type `${segment.name}`")
            return Ty.Projection(assoc, argsFor(owner, traitRef) + segment.args.map { lower(it, scope) })
        }
        if (ast.segments.size > 1) {
            val base = TypeAst.Path(null, null, ast.segments.dropLast(1))
            val baseTy = lowerPath(base, scope)
            return assocOf(baseTy, base, ast.segments.last(), scope)
        }
        val segment = ast.segments[0]
        val name = segment.name
        if (name == "Self") return scope.selfType() ?: error("`Self` outside an impl or a trait")
        primitives[name]?.let { return it }
        scope.param(name)?.let { return Ty.Param(it) }
        aliases[name]?.let { alias ->
            val aliasAst = asts[alias] as AliasAst
            val aliasScope = scopeOf(alias)
            val body = lower(aliasAst.ty!!, aliasScope)
            return Substitution(aliasScope.params.values.toList().take(segment.args.size), segment.args.map { lower(it, scope) }).apply(body)
        }
        namedImpls[name]?.let { return implData(it).selfTy }
        val adt = adts[name] ?: error("no type `$name`")

        // `Box<dyn Trait>`, `Rc<[T]>` and `Box<str>` are the items that the pointer names as its forms.
        val first = segment.args.firstOrNull()
        val form = when {
            first is TypeAst.Dyn -> FormKind.DYN
            first is TypeAst.Slice -> FormKind.SLICE
            first != null && isStr(first) -> FormKind.STR
            else -> null
        }
        if (form != null) {
            val target = forms[adt to form]?.let { adts[it] } ?: error("`$name` has no ${form.name.lowercase()} form")
            val args = when (first) {
                is TypeAst.Dyn -> listOf(lowerDyn(first, scope))
                is TypeAst.Slice -> listOf(lower(first.element, scope))
                else -> emptyList()
            }
            return Ty.Adt(target, withDefaults(target, args + segment.args.drop(1).map { lower(it, scope) }, null))
        }
        return Ty.Adt(adt, withDefaults(adt, segment.args.map { lower(it, scope) }, scope.varSource()))
    }

    /** The arguments, with the defaults of the parameters that have none. */
    private fun withDefaults(def: GenericDef, given: List<Ty>, vars: VarSource?, selfTy: Ty? = null): List<Ty> {
        val generics = generics(def)
        val skip = if (selfTy != null) 1 else 0
        val all = ArrayList<Ty>(generics.params.size)
        if (selfTy != null) all.add(selfTy)
        for (i in skip until generics.params.size) {
            val written = given.getOrNull(i - skip)
            val default = generics.defaults[generics.params[i]]
            all.add(
                written ?: default?.let { Substitution(generics.params.subList(0, i), all.toList()).apply(it) }
                    ?: vars?.fresh(null) ?: Ty.Unknown
            )
        }
        return if (selfTy != null) all.drop(1) else all
    }

    /** `Base::Name`: the associated type that a bound on the base, the trait around it or its impl gives. */
    private fun assocOf(baseTy: Ty, baseAst: TypeAst.Path?, segment: Segment, scope: Scope): Ty {
        val own = segment.args.map { lower(it, scope) }
        val name = segment.name
        val baseName = baseAst?.takeIf { it.segments.size == 1 }?.segments?.get(0)?.name

        // In an impl, `Self::Item` is the impl's own value where it gives one.
        val impl = scope.enclosingImpl()
        if (baseName == "Self" && impl != null) {
            val ast = asts[impl] as ImplAst
            val value = ast.types.firstOrNull { it.name == name }
            if (value?.value != null && value.generics.params.isEmpty()) return lower(value.value, scopeOf(impl))
            val traitRef = implData(impl).traitRef
            if (traitRef != null) {
                findAssoc(traitRef.trait as TTrait, name)?.let { (assoc, owner) ->
                    return Ty.Projection(assoc, argsFor(owner, traitRef) + own)
                }
            }
        }
        // In a trait, `Self::Item` is the trait's own or a supertrait's.
        val trait = scope.enclosingTrait()
        if (baseName == "Self" && trait != null) {
            findAssoc(trait, name)?.let { (assoc, owner) ->
                val traitRef = TraitRef(trait, generics(trait).identity)
                return Ty.Projection(assoc, argsFor(owner, traitRef) + own)
            }
        }
        // A parameter's bounds.
        if (baseName != null) {
            for (bound in scope.boundsOn(baseName)) {
                val traitDef = traits[bound.segments.last().name] ?: continue
                val (assoc, owner) = findAssoc(traitDef, name) ?: continue
                val traitRef = lowerBound(bound, baseTy, scope).traitRef(baseTy)
                return Ty.Projection(assoc, argsFor(owner, traitRef) + own)
            }
        }
        // An associated type, by the bounds that its own trait declares of it.
        if (baseTy is Ty.Projection) {
            for (bound in assocTypeData(baseTy.assoc).bounds) {
                val traitRef = (bound as? Predicate.Trait)?.traitRef ?: continue
                val (assoc, owner) = findAssoc(traitRef.trait as TTrait, name) ?: continue
                val subst = Substitution.of(generics(baseTy.assoc), baseTy.args)
                return Ty.Projection(assoc, argsFor(owner, subst.apply(traitRef)) + own)
            }
        }
        // Any trait with such a type, if there is just one.
        val candidates = traits.values.filter { traitAssocs[it]!!.containsKey(name) }
        val only = candidates.singleOrNull() ?: error("can't tell which trait `${segment.name}` is of: write `<T as Trait>::$name`")
        val args = withDefaults(only, emptyList(), scope.varSource(), baseTy)
        return Ty.Projection(traitAssocs[only]!![name]!!, listOf(baseTy) + args + own)
    }

    /** The associated type of this name in the trait or in one of its supertraits, with the trait that declares it. */
    private fun findAssoc(trait: TTrait, name: String, depth: Int = 0): Pair<TAssoc, TTrait>? {
        traitAssocs[trait]!![name]?.let { return it to trait }
        if (depth > 8) return null
        val ast = asts[trait] as TraitAst
        for (superBound in ast.supers) {
            val superTrait = traits[superBound.segments.last().name] ?: continue
            findAssoc(superTrait, name, depth + 1)?.let { return it }
        }
        return null
    }

    /** The arguments of `owner`, a supertrait of the bound's trait or that trait itself, for this bound. */
    private fun argsFor(owner: TTrait, traitRef: TraitRef): List<Ty> {
        if (traitRef.trait == owner) return traitRef.args
        val reached = elaborate(this, listOf(Predicate.Trait(traitRef))).traits.firstOrNull { it.trait == owner }
        return reached?.args ?: listOf(traitRef.selfTy)
    }

    /** `Trait<Args, Name = Ty>` or `Fn(A) -> R`, for a `Self` that the caller knows. */
    fun lowerBound(path: TypeAst.Path, selfTy: Ty, scope: Scope): TraitBound {
        val segment = path.segments.last()
        var trait = traits[segment.name] ?: error("no trait `${segment.name}`")
        if (segment.fnParams != null) {
            val arguments = Ty.Tuple(segment.fnParams.map { lower(it, scope) })
            val output = traitAssocs[trait]!!["Output"] ?: error("`${trait.name}` has no `Output`")
            val ret = segment.fnRet?.let { lower(it, scope) } ?: Ty.Unit
            return TraitBound(trait, listOf(arguments), listOf(AssocBinding(output, emptyList(), ret)))
        }
        // `AsRef<str>` and `AsRef<[T]>` are the traits that `AsRef` names as its forms.
        val first = segment.args.firstOrNull()
        var given = segment.args
        if (first is TypeAst.Slice || (first != null && isStr(first))) {
            val kind = if (first is TypeAst.Slice) FormKind.SLICE else FormKind.STR
            trait = forms[trait to kind]?.let { traits[it] } ?: error("`${trait.name}` has no ${kind.name.lowercase()} form")
            given = if (first is TypeAst.Slice) listOf(first.element) + segment.args.drop(1) else segment.args.drop(1)
        }
        val args = withDefaults(trait, given.map { lower(it, scope) }, scope.varSource(), selfTy)
        val bindings = segment.bindings.map { binding ->
            val (assoc, _) = findAssoc(trait, binding.name) ?: error("`${trait.name}` has no `${binding.name}`")
            AssocBinding(assoc, binding.args.map { lower(it, scope) }, lower(binding.ty, scope))
        }
        return TraitBound(trait, args, bindings)
    }

    /** What a bound says of its subject: the trait, and each associated type that it fixes. */
    fun predicatesOf(subject: Ty, bound: TraitBound): List<Predicate> {
        val traitRef = bound.traitRef(subject)
        val result = ArrayList<Predicate>()
        result.add(Predicate.Trait(traitRef))
        for (binding in bound.bindings) {
            val owner = assocTypeData(binding.assoc).trait as TTrait
            result.add(Predicate.Projection(Ty.Projection(binding.assoc, argsFor(owner, traitRef) + binding.args), binding.ty))
        }
        return result
    }

    private fun predicatesOf(subject: Ty, bounds: List<TypeAst.Path>, scope: Scope): List<Predicate> =
        bounds.flatMap { predicatesOf(subject, lowerBound(it, subject, scope)) }

    // ---- the database -------------------------------------------------------------------------------------

    override fun name(def: DefId): String = (def as TestDef).name

    private val genericsCache = HashMap<TestDef, Generics>()
    private val inProgress = HashSet<TestDef>()

    override fun generics(def: GenericDef): Generics {
        def as TestDef
        genericsCache[def]?.let { return it }
        if (def is TVariant) return generics(variantOwners[def]!!)
        if (def is TOpaque) return generics(owners[def] as TFn)
        // A declaration that names itself in its own bounds sees itself without them.
        if (!inProgress.add(def)) return Generics(scopeChain(def).flatMap { it.params.values })
        try {
            if (def is TFn) fnSignature(def)
            val scope = scopeOf(def)
            val parent = owners[def]?.let { generics(it as GenericDef) }
            val ast = scope.genericsAst
            val params = (parent?.params ?: emptyList()) + scope.params.values + scope.implicit.map { it.first }
            val defaults = HashMap<GenericParamDef, Ty>()
            ast?.params?.forEach { param -> param.default?.let { defaults[scope.params[param.name]!!] = lower(it, scope) } }
            parent?.defaults?.let(defaults::putAll)
            val predicates = ArrayList<Predicate>()
            parent?.predicates?.let(predicates::addAll)
            val owner = owners[def]
            if (owner is TTrait) predicates.add(Predicate.Trait(TraitRef(owner, generics(owner).identity)))
            ast?.params?.forEach { param ->
                if (!param.isConst) predicates.addAll(predicatesOf(Ty.Param(scope.params[param.name]!!), param.bounds, scope))
            }
            ast?.wheres?.forEach { where ->
                // A trait's `where Self: ..` is one of its supertraits.
                if (def is TTrait && isSelf(where.subject)) return@forEach
                predicates.addAll(predicatesOf(lower(where.subject, scope), where.bounds, scope))
            }
            for ((param, bounds) in scope.implicit) predicates.addAll(predicatesOf(Ty.Param(param), bounds, scope))
            return Generics(params, parent?.params?.size ?: 0, defaults, predicates).also { genericsCache[def] = it }
        } finally {
            inProgress.remove(def)
        }
    }

    private fun scopeChain(def: TestDef): List<Scope> {
        val chain = ArrayList<Scope>()
        var scope: Scope? = scopeOf(def)
        while (scope != null) {
            chain.add(0, scope)
            scope = scope.parent
        }
        return chain
    }

    private fun isSelf(ast: TypeAst): Boolean =
        ast is TypeAst.Path && ast.qself == null && ast.segments.size == 1 && ast.segments[0].name == "Self"

    private val adtCache = HashMap<TAdt, AdtData>()

    override fun adtData(adt: AdtDef): AdtData = adtCache.getOrPut(adt as TAdt) {
        val scope = scopeOf(adt)
        scope.selfTy = Ty.Adt(adt, scope.params.values.map { Ty.Param(it) })
        fun variant(ast: VariantAst): VariantData {
            val def = TVariant(ast.name)
            variantOwners[def] = adt
            val shape = when (ast.shape) {
                "tuple" -> VariantShape.TUPLE
                "named" -> VariantShape.NAMED
                else -> VariantShape.UNIT
            }
            return VariantData(def, ast.name, shape, ast.fields.map { FieldData(TField(it.name), it.name, lower(it.ty, scope)) })
        }
        when (val ast = asts[adt]) {
            is StructAst -> AdtData(AdtKind.STRUCT, listOf(variant(ast.variant)))
            is EnumAst -> AdtData(AdtKind.ENUM, ast.variants.map(::variant))
            else -> error("not a struct or an enum")
        }
    }

    override fun variantOwner(variant: VariantDef): AdtDef = variantOwners[variant]!!

    /** A struct's constructor or an enum's variant, by name, as a test names it. */
    fun variant(adt: String, name: String = adt): VariantDef = adtData(adt(adt)).variants.first { it.name == name }.def

    private val traitCache = HashMap<TTrait, TraitData>()

    override fun traitData(trait: TraitDef): TraitData {
        trait as TTrait
        traitCache[trait]?.let { return it }
        // A supertrait list that comes back to its trait is cut where it does.
        if (!inProgress.add(trait)) return TraitData()
        try {
            val ast = asts[trait] as TraitAst
            val scope = scopeOf(trait)
            val self = scope.selfTy!!
            val supers = ArrayList<Predicate>()
            supers.addAll(predicatesOf(self, ast.supers, scope))
            ast.generics.wheres.filter { isSelf(it.subject) }.forEach { supers.addAll(predicatesOf(self, it.bounds, scope)) }
            return TraitData(supers, traitAssocs[trait]!!, traitFns[trait]!!, traitConsts[trait]!!, ast.isUnsafe)
                .also { traitCache[trait] = it }
        } finally {
            inProgress.remove(trait)
        }
    }

    private val assocCache = HashMap<TAssoc, AssocTypeData>()

    override fun assocTypeData(assoc: AssocTypeDef): AssocTypeData = assocCache.getOrPut(assoc as TAssoc) {
        val trait = owners[assoc] as TTrait
        val ast = asts[assoc] as AssocTypeAst
        val scope = scopeOf(assoc)
        val self = Ty.Projection(assoc, generics(trait).identity + scope.params.values.map { Ty.Param(it) })
        AssocTypeData(trait, assoc.name, predicatesOf(self, ast.bounds, scope), ast.value?.let { lower(it, scope) })
    }

    private val implCache = HashMap<TImpl, ImplData>()

    override fun implData(impl: ImplDef): ImplData {
        impl as TImpl
        implCache[impl]?.let { return it }
        val ast = asts[impl] as ImplAst
        val scope = scopeOf(impl)
        // `impl Trait for str` and `for [T]` are kept as impls of the shared reference.
        val selfAst = ast.selfTy
        val isUnsized = selfAst is TypeAst.Slice || isStr(selfAst)
        val selfTy = when {
            selfAst is TypeAst.Slice -> langAdt(LangItem.REF_SLICE, lower(selfAst.element, scope))
            isStr(selfAst) -> langAdt(LangItem.REF_STR)
            else -> lower(selfAst, scope)
        }
        scope.selfTy = selfTy
        val bound = ast.trait?.let { lowerBound(it, selfTy, scope) }
        val traitRef = if (isUnsized) null else bound?.traitRef(selfTy)
        val lang = langOf[impl]
        val header = ImplData(
            selfTy, traitRef, emptyMap(), implFns[impl]!!, implConsts[impl]!!, ast.implName, ast.isNegative, lang,
            if (isUnsized) bound?.trait else null,
            lang?.attribute?.startsWith("rust_") == true || "checked" in ast.attrs.flags,
        )
        implCache[impl] = header
        if (bound == null || ast.types.isEmpty()) return header

        val values = HashMap<AssocTypeDef, AssocTypeValue>()
        for (type in ast.types) {
            val (assoc, _) = findAssoc(bound.trait as TTrait, type.name) ?: continue
            val own = Scope(scope, type.generics)
            type.generics.params.forEach { own.params[it.name] = TTypeParam(it.name) }
            values[assoc] = AssocTypeValue(lower(type.value ?: continue, own), own.params.values.toList())
        }
        return ImplData(
            selfTy, traitRef, values, header.methods, header.consts, header.name, header.isNegative, header.lang,
            header.unsizedTrait, header.isCheckedVersion,
        ).also { implCache[impl] = it }
    }

    private val sigCache = HashMap<TFn, FnSig>()

    override fun fnSignature(fn: FnDef): FnSig = sigCache.getOrPut(fn as TFn) {
        val ast = asts[fn] as FnAst
        val owner = owners[fn]
        if (owner is TImpl) implScopeWithSelf(owner)
        val scope = scopeOf(fn)
        val selfTy = scope.selfType()
        val params = ArrayList<Ty>()
        var receiver: Receiver? = null
        ast.self?.let { self ->
            selfTy ?: error("`self` outside an impl or a trait")
            val written = self.ty?.let { lower(it, scope) }
            val isUnsized = owner is TImpl && implData(owner).unsizedTrait != null
            when {
                written != null -> {
                    receiver = if (written is Ty.Ref && written.pointee == selfTy) Receiver.Reference(written.access) else Receiver.Value
                    params.add(written)
                }
                self.access == null -> {
                    receiver = Receiver.Value
                    params.add(selfTy)
                }
                self.access == Access.OWNING_PINNED -> {
                    receiver = Receiver.Reference(Access.OWNING_PINNED)
                    params.add(selfTy)
                }
                // `&self` of an impl for `str` or `[T]` is the wide reference itself.
                isUnsized -> {
                    receiver = Receiver.Reference(self.access)
                    val element = (selfTy as Ty.Adt).args.firstOrNull()
                    params.add(if (self.access == Access.UNIQUE && element != null) langAdt(LangItem.MUT_SLICE, element) else selfTy)
                }
                else -> {
                    receiver = Receiver.Reference(self.access)
                    params.add(Ty.Ref(self.access, selfTy))
                }
            }
        }
        scope.implicitOwner = fn
        ast.params.forEach { params.add(lower(it, scope)) }
        scope.implicitOwner = null
        scope.opaqueOwner = fn
        var ret = ast.ret?.let { lower(it, scope) } ?: Ty.Unit
        scope.opaqueOwner = null
        if (ast.isAsync) {
            // An `async fn`'s result is its future, which promises `Future<Output = T>`.
            val future = langs[LangItem.FUTURE] as? TTrait ?: error("the program declares no `#[lang = \"future\"]` trait")
            val output = traitAssocs[future]!!["Output"]!!
            val opaque = TOpaque("${fn.name}::future")
            owners[opaque] = fn
            opaqueBounds[opaque] = listOf(TraitBound(future, emptyList(), listOf(AssocBinding(output, emptyList(), ret))))
            ret = Ty.Opaque(opaque, ownGenericsIdentity(fn, scope))
        }
        val itemOwner = when (owner) {
            is TTrait -> ItemOwner.Trait(owner)
            is TImpl -> ItemOwner.Impl(owner)
            else -> ItemOwner.Free
        }
        FnSig(params, ret, receiver, itemOwner, ast.isAsync, ast.isUnsafe, ast.isConst)
    }

    override fun constData(const: ConstDef): ConstData {
        const as TestDef
        val ast = asts[const] as ConstAst
        val owner = owners[const]
        if (owner is TImpl) implScopeWithSelf(owner)
        val itemOwner = when (owner) {
            is TTrait -> ItemOwner.Trait(owner)
            is TImpl -> ItemOwner.Impl(owner)
            else -> ItemOwner.Free
        }
        return ConstData(lower(ast.ty, scopeOf(const)), itemOwner)
    }

    override fun staticType(static: StaticDef): Ty = lower((asts[static as TestDef] as ConstAst).ty, scopeOf(static))

    override fun opaqueData(opaque: OpaqueDef): OpaqueData {
        fnSignature(owners[opaque as TOpaque] as TFn)
        return OpaqueData(opaqueBounds[opaque] ?: emptyList())
    }

    private val implsByTrait: Map<TraitDef, List<TImpl>> by lazy {
        impls.filter { implData(it).traitRef != null }.groupBy { implData(it).traitRef!!.trait }
    }
    private val inherent: Map<TyFingerprint?, List<TImpl>> by lazy {
        impls.filter { implData(it).traitRef == null }.groupBy { TyFingerprint.of(implData(it).selfTy) }
    }

    override fun implsOfTrait(trait: TraitDef, self: TyFingerprint?): Collection<ImplDef> {
        val all = implsByTrait[trait] ?: return emptyList()
        if (self == null) return all
        return all.filter { impl -> TyFingerprint.of(implData(impl).selfTy).let { it == null || it == self } }
    }

    override fun inherentImpls(self: TyFingerprint): Collection<ImplDef> = inherent[self] ?: emptyList()

    override fun langItem(item: LangItem): DefId? = langs[item]

    override fun langItemOf(def: DefId): LangItem? = langOf[def]

    override fun form(base: GenericDef, kind: FormKind): GenericDef? = forms[base as TestDef to kind]?.let { adts[it] ?: traits[it] }

    private val formOrigins: Map<TestDef, FormOrigin> by lazy {
        val result = HashMap<TestDef, FormOrigin>()
        for ((key, target) in forms) {
            val def = adts[target] ?: traits[target] ?: continue
            result[def] = FormOrigin(key.first as GenericDef, key.second)
        }
        result
    }

    override fun formOf(def: GenericDef): FormOrigin? = formOrigins[def as TestDef]

    override fun twinOf(trait: TraitDef): TraitDef? = if (isLibrary(trait)) traits["Dyn" + (trait as TTrait).name] else null

    override fun isLibrary(def: DefId): Boolean = (def as? TestDef) in libraryDefs
}
