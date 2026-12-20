package com.anthropic.rattle.ide.rattle.types

/**
 * Every fact about the program that the type system uses.
 *
 * The IDE implements it over PSI and def maps, and tests over an in-memory program. The contract:
 *
 * - **Each query is a pure function of the program.** Nothing here sees an inference variable, a body or a
 *   cursor, so an implementation may compute each answer lazily and keep it until the program changes. The core
 *   asks the same query again and again (every `select` reads [implData] and [generics]) and caches none of
 *   these answers itself, so the implementation has to.
 * - **Types in the answers are lowered already.** Aliases are expanded, `Self` in an impl is its self type,
 *   `&[T]`, `&str`, `&dyn Trait`, `Box<dyn Trait>`, `Rc<[T]>` and the like are the library structs that stand
 *   for them (see [Ty]), `Pin<&mut T>` is `&pin mut T`, an `impl Trait` argument is an anonymous type parameter
 *   with that bound, and an elided or erroneous type is [Ty.Unknown]. Universe levels (`level l`) are dropped.
 * - **A query about a broken declaration answers with what it has**, and never throws: missing parts are
 *   [Ty.Unknown], empty lists or null.
 */
interface TypeDatabase {
    /** How a declaration is written in a type or a message: `Vec`, `Iterator`, `T`, `Item`, `len`. */
    fun name(def: DefId): String

    /**
     * The parameters, defaults and predicates of a declaration, with those of its impl or trait first.
     *
     * A trait's first parameter is its `Self`. The predicates of a trait's method, constant or associated type
     * include `Self: Trait<Params>`, so that using the member requires the impl and its body may assume it.
     * A trait's own predicates are only its `where` clauses, and its supertraits are in [TraitData].
     * A [VariantDef] and an [OpaqueDef] have the generics of their struct, enum or function.
     */
    fun generics(def: GenericDef): Generics

    fun adtData(adt: AdtDef): AdtData

    /** The struct or enum that a variant belongs to. */
    fun variantOwner(variant: VariantDef): AdtDef

    fun traitData(trait: TraitDef): TraitData

    fun assocTypeData(assoc: AssocTypeDef): AssocTypeData

    fun implData(impl: ImplDef): ImplData

    fun fnSignature(fn: FnDef): FnSig

    fun constData(const: ConstDef): ConstData

    fun staticType(static: StaticDef): Ty

    /** The type of a const parameter, `usize` unless it is written. */
    fun constParamType(param: ConstParamDef): Ty = Ty.USIZE

    fun opaqueData(opaque: OpaqueDef): OpaqueData

    /**
     * The impls of a trait that could be for a type with this fingerprint: those whose self type has it, and
     * the blanket impls, whose self type is a parameter or an associated type. With null, all of them. Named
     * impls and negative impls are included. The order is that of the program, which only matters for which
     * of two equally good impls an error names.
     */
    fun implsOfTrait(trait: TraitDef, self: TyFingerprint?): Collection<ImplDef>

    /** The inherent impls (`impl Type { .. }`) whose self type has this fingerprint. */
    fun inherentImpls(self: TyFingerprint): Collection<ImplDef>

    /** The declaration that the library marks `#[lang = ".."]`, as far as the program has one. */
    fun langItem(item: LangItem): DefId?

    /** The reverse of [langItem]. */
    fun langItemOf(def: DefId): LangItem?

    /**
     * `#[slice_form(X)]`, `#[str_form(X)]`, `#[dyn_form(X)]` and the like on a struct or a trait: the item that
     * `Base<[T]>`, `Base<str>` or `Base<dyn Trait>` stands for, since those arguments are not types.
     */
    fun form(base: GenericDef, kind: FormKind): GenericDef? = null

    /** The reverse of [form], which the printer uses to write `Rc<[u8]>` for the library's `RcSlice<u8>`. */
    fun formOf(def: GenericDef): FormOrigin? = null

    /**
     * The trait through which a pointer to a `dyn` implements one of the library's traits: `DynFuture` for
     * `Future`, `DynIterator` for `Iterator` (`compiler/types/src/lang/twin.rt`). It is the trait named `Dyn`
     * and the trait's name, beside it in `core`, `alloc` or `std`. A `dyn Future` has no values, so it can't
     * be a `Future`, but it implements the twin, and the library has
     * `impl<D: DynFuture> Future for PinDyn<'_, D>`.
     */
    fun twinOf(trait: TraitDef): TraitDef? = null

    /** Whether it is declared in `core`, `alloc` or `std`. A few rules of lookup hold only for the library's own types. */
    fun isLibrary(def: DefId): Boolean = false
}

/** Looks a lang item up as the kind of declaration that it has to be. */
fun TypeDatabase.langTrait(item: LangItem): TraitDef? = langItem(item) as? TraitDef
fun TypeDatabase.langAdt(item: LangItem): AdtDef? = langItem(item) as? AdtDef

/** Which unsized argument an item has a form for. */
enum class FormKind { SLICE, STR, DYN, TAIL, SIZED }

class FormOrigin(val base: GenericDef, val kind: FormKind)

/**
 * The generic parameters of a declaration and what is known of them.
 *
 * [params] has the first [parentCount] from the impl or trait around the declaration, in the same order as
 * there. [defaults] is by parameter, and a default may name earlier parameters. [predicates] are the bounds
 * and `where` clauses, the parent's included: `T: Trait<A>` is a [Predicate.Trait], and each `Name = Ty` in a
 * bound is a [Predicate.Projection] besides.
 */
class Generics(
    val params: List<GenericParamDef>,
    val parentCount: Int = 0,
    val defaults: Map<GenericParamDef, Ty> = emptyMap(),
    val predicates: List<Predicate> = emptyList(),
) {
    val ownParams: List<GenericParamDef> get() = params.subList(parentCount, params.size)

    /** Each parameter as a type, which is how a declaration names its own generics. */
    val identity: List<Ty> by lazy(LazyThreadSafetyMode.PUBLICATION) { params.map { Ty.Param(it) } }

    companion object {
        val EMPTY = Generics(emptyList())
    }
}

enum class AdtKind { STRUCT, ENUM }

/** A struct has one variant, which has its name. */
class AdtData(val kind: AdtKind, val variants: List<VariantData>) {
    val isStruct: Boolean get() = kind == AdtKind.STRUCT

    /** A struct's fields, or none for an enum. */
    val structFields: List<FieldData> get() = if (isStruct) variants.firstOrNull()?.fields.orEmpty() else emptyList()

    fun variant(def: VariantDef): VariantData? = variants.firstOrNull { it.def == def }
}

enum class VariantShape { UNIT, TUPLE, NAMED }

class VariantData(val def: VariantDef, val name: String, val shape: VariantShape, val fields: List<FieldData>) {
    fun field(name: String): FieldData? = fields.firstOrNull { it.name == name }
}

/** A field's type is in terms of its struct's or enum's parameters. A tuple field is named `0`, `1`, ... */
class FieldData(val def: FieldDef, val name: String, val ty: Ty)

/**
 * [superPredicates] are what `Self: Trait` implies: each supertrait as a [Predicate.Trait] on the trait's
 * `Self`, and each associated type that the supertrait list fixes (`trait A: B<Item = u8>`) as a
 * [Predicate.Projection]. Members are in the order of the declaration, since an operator calls its trait's
 * first method.
 */
class TraitData(
    val superPredicates: List<Predicate> = emptyList(),
    val assocTypes: Map<String, AssocTypeDef> = emptyMap(),
    val methods: Map<String, FnDef> = emptyMap(),
    val consts: Map<String, ConstDef> = emptyMap(),
    val isUnsafe: Boolean = false,
)

/**
 * `type Name<Own>: Bounds = Default;` in a trait.
 *
 * [bounds] are predicates on the projection `<Self as Trait<Params>>::Name<Own>`, written with the trait's and
 * the type's own parameters. [default] is in the same terms.
 */
class AssocTypeData(
    val trait: TraitDef,
    val name: String,
    val bounds: List<Predicate> = emptyList(),
    val default: Ty? = null,
)

/**
 * One `impl` block.
 *
 * [selfTy] and [traitRef] are in terms of the impl's own parameters, and [traitRef] is null for an inherent
 * impl. A named impl (`impl Ord for Point as ByX`) has a [name]: the solver never searches for it, and uses it
 * only where the module imports it or a path writes it. [lang] tells core's fallback impls
 * (`clone_for_copy`, `into_by_from`, ...), which serve only a type that has no other impl.
 */
class ImplData(
    val selfTy: Ty,
    val traitRef: TraitRef? = null,
    val assocTypes: Map<AssocTypeDef, AssocTypeValue> = emptyMap(),
    val methods: Map<String, FnDef> = emptyMap(),
    val consts: Map<String, ConstDef> = emptyMap(),
    val name: String? = null,
    /** `impl !Send for T {}` */
    val isNegative: Boolean = false,
    val lang: LangItem? = null,
    /**
     * `impl Trait for str` or `for [T]`. Neither is a type, so the compiler keeps it as an inherent impl of
     * the shared reference, whose members are found only through this trait (`unsized_trait` in
     * `compiler/types/src/item/members.rt`). [selfTy] is then `&str` or `&[T]`, and [traitRef] is null.
     */
    val unsizedTrait: TraitDef? = null,
    /**
     * Whether it is the version of an impl block for the Rust dialect, whose members panic where plain
     * Rattle's have a precondition. A module sees one version of each member. The compiler takes it to be so
     * for an impl marked `#[lang = "rust_ref_slice"]`, `"rust_mut_slice"` or `"rust_f64"`, and for an inherent
     * impl in a `lang::rust` module of the library for a type from outside such a module
     * (`is_checked_version` in `compiler/resolve/src/definitions.rt`).
     */
    val isCheckedVersion: Boolean = false,
) {
    val isInherent: Boolean get() = traitRef == null
}

/** `type Name<Own> = Ty;` in an impl. [params] are the impl's names for the associated type's own parameters. */
class AssocTypeValue(val ty: Ty, val params: List<GenericParamDef> = emptyList())

/** Where a function or a constant is declared. */
sealed class ItemOwner {
    data object Free : ItemOwner()
    data class Trait(val def: TraitDef) : ItemOwner()
    data class Impl(val def: ImplDef) : ItemOwner()
}

/**
 * A function's signature, in terms of its [Generics].
 *
 * [params] include `self`, with its full type (`&Self`, `Box<Self>`), and [receiver] says how it is taken, or
 * is null for a function with no `self`. For an `async fn`, [ret] is its future, an [Ty.Opaque] that promises
 * `Future<Output = T>`, as it is in the compiler.
 */
class FnSig(
    val params: List<Ty>,
    val ret: Ty,
    val receiver: Receiver? = null,
    val owner: ItemOwner = ItemOwner.Free,
    val isAsync: Boolean = false,
    val isUnsafe: Boolean = false,
    val isConst: Boolean = false,
) {
    val hasSelf: Boolean get() = receiver != null
}

class ConstData(val ty: Ty, val owner: ItemOwner = ItemOwner.Free)

/** What a returned `impl A + B` promises, in terms of its function's parameters. */
class OpaqueData(val bounds: List<TraitBound>)
