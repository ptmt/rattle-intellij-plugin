package com.anthropic.rattle.ide.rattle.types

enum class IntKind(val text: String, val isSigned: Boolean) {
    U8("u8", false), U16("u16", false), U32("u32", false), U64("u64", false), U128("u128", false),
    USIZE("usize", false),
    I8("i8", true), I16("i16", true), I32("i32", true), I64("i64", true), I128("i128", true),
    ISIZE("isize", true);

    companion object {
        private val BY_TEXT = entries.associateBy { it.text }
        fun named(text: String): IntKind? = BY_TEXT[text]
    }
}

enum class FloatKind(val text: String) {
    F32("f32"), F64("f64");

    companion object {
        fun named(text: String): FloatKind? = entries.firstOrNull { it.text == text }
    }
}

/**
 * How a reference reaches its target (`Access` in `compiler/types/src/head.rt`).
 *
 * A written type has only the first three. The last two are how a `self` and a `pin self` are passed, by
 * address but owning the value, so they appear only as a method's [Receiver].
 */
enum class Access {
    /** `&T` */
    SHARED,

    /** `&mut T` */
    UNIQUE,

    /** `&pin mut T`. `&pin const T` is the library's `PinRef<&T>`, not a reference of its own. */
    PINNED,
    OWNING,
    OWNING_PINNED,
}

/** What an inference variable may still become (`UnknownKind` in `compiler/types/src/inference/unknowns.rt`). */
enum class InferKind { GENERAL, INTEGER, FLOAT }

/**
 * A type, as unification sees it. Lifetimes and universe levels are erased, as they are in the compiler's unifier.
 *
 * Rattle differs from Rust here: `[T]`, `str` and `dyn Trait` are not types. `&[T]`, `&mut [T]`, `&str`,
 * `&dyn Trait` and `Box<dyn Trait>` are library structs ([LangItem.REF_SLICE], [LangItem.MUT_SLICE],
 * [LangItem.REF_STR], [LangItem.REF_DYN], [LangItem.BOX_DYN]), so they are an [Adt] here, and [Dyn] is only ever
 * an argument of such a struct. The lowering makes that translation ([TypeDatabase.formOf] is its table for
 * other pointers, such as `Rc<[T]>`), and [TyPrinter] undoes it.
 *
 * A const generic argument is a pseudo-type, as in the compiler: [ConstValue] for a number, [Param] for a const
 * parameter, [Infer] for one to be inferred, and [Unknown] for an expression that is not evaluated.
 *
 * Every type is immutable, and equal types are `equals`.
 */
sealed class Ty {
    /** [HAS_INFER] and the like, for the whole type. It lets a walk skip the parts that it cannot change. */
    abstract val flags: kotlin.Int

    val hasInfer: Boolean get() = flags and HAS_INFER != 0
    val hasParam: Boolean get() = flags and HAS_PARAM != 0
    val hasProjection: Boolean get() = flags and HAS_PROJECTION != 0
    val hasUnknown: Boolean get() = flags and HAS_UNKNOWN != 0

    /** Stands in for what an error or incomplete code hid. It unifies with anything, and is never reported. */
    data object Unknown : Ty() {
        override val flags: kotlin.Int get() = HAS_UNKNOWN
    }

    data object Never : Ty() {
        override val flags: kotlin.Int get() = 0
    }

    data object Bool : Ty() {
        override val flags: kotlin.Int get() = 0
    }

    data object Char : Ty() {
        override val flags: kotlin.Int get() = 0
    }

    data class Int(val kind: IntKind) : Ty() {
        override val flags: kotlin.Int get() = 0
    }

    data class Float(val kind: FloatKind) : Ty() {
        override val flags: kotlin.Int get() = 0
    }

    /** `()` is the empty tuple. */
    data class Tuple(val elements: List<Ty>) : Ty() {
        override val flags: kotlin.Int = flagsOf(elements)
    }

    /** A struct or an enum. [args] are in the order of its [Generics.params]. */
    data class Adt(val def: AdtDef, val args: List<Ty>) : Ty() {
        override val flags: kotlin.Int = flagsOf(args)
    }

    /** `&T`, `&mut T` or `&pin mut T`. */
    data class Ref(val access: Access, val pointee: Ty) : Ty() {
        override val flags: kotlin.Int get() = pointee.flags
    }

    data class RawPtr(val isMutable: Boolean, val pointee: Ty) : Ty() {
        override val flags: kotlin.Int get() = pointee.flags
    }

    /**
     * `[T; N]`. [len] is a const pseudo-type. A length that is not known is a number that was not worked
     * out, and no type that an error hid: it does not make the array one that every bound holds for.
     */
    data class Array(val element: Ty, val len: Ty) : Ty() {
        override val flags: kotlin.Int get() = element.flags or (len.flags and HAS_UNKNOWN.inv())
    }

    /** `fn(A, B) -> R` */
    data class FnPtr(val params: List<Ty>, val ret: Ty, val isUnsafe: Boolean = false) : Ty() {
        override val flags: kotlin.Int = flagsOf(params) or ret.flags
    }

    /**
     * The type of a function's or a constructor's name, before it is called or coerced to a pointer.
     *
     * [args] are for the callable's [Generics.params], its impl's or trait's first, so a call instantiates the
     * signature by substituting them.
     */
    data class FnDef(val def: CallableDef, val args: List<Ty>) : Ty() {
        override val flags: kotlin.Int = flagsOf(args)
    }

    /**
     * A closure. The compiler leaves its captures to elaboration, so for typing it implements `Fn`, `FnMut` and
     * `FnOnce` alike (`calls` in `compiler/traits/src/built_in.rt`).
     */
    data class Closure(val def: ClosureDef, val params: List<Ty>, val ret: Ty) : Ty() {
        override val flags: kotlin.Int = flagsOf(params) or ret.flags
    }

    /** An `async` block, which is a `Future` with this output. */
    data class AsyncBlock(val def: ClosureDef, val output: Ty) : Ty() {
        override val flags: kotlin.Int get() = output.flags
    }

    /** A type parameter, a trait's `Self`, or a const parameter. */
    data class Param(val def: GenericParamDef) : Ty() {
        override val flags: kotlin.Int get() = HAS_PARAM
    }

    /**
     * `<Self as Trait<Args>>::Name<Own>`. [args] are `Self`, the trait's other arguments, and then the
     * associated type's own. The solver replaces it by its value where an impl or a bound gives one, and it
     * stays as a rigid type where only `T: Trait` is known.
     */
    data class Projection(val assoc: AssocTypeDef, val args: List<Ty>) : Ty() {
        override val flags: kotlin.Int = flagsOf(args) or HAS_PROJECTION

        val selfTy: Ty get() = args[0]
    }

    /** `dyn A<X, Item = Y> + Send`. It is only ever the argument of a pointer's `dyn` form. */
    data class Dyn(val bounds: List<TraitBound>) : Ty() {
        override val flags: kotlin.Int = bounds.fold(0) { acc, bound -> acc or bound.flags }
    }

    /** A returned `impl Trait` or an `async fn`'s future, at these arguments of its function. */
    data class Opaque(val def: OpaqueDef, val args: List<Ty>) : Ty() {
        override val flags: kotlin.Int = flagsOf(args)
    }

    /** The value of a const generic argument, as its bits. */
    data class ConstValue(val value: Long) : Ty() {
        override val flags: kotlin.Int get() = 0
    }

    /** An inference variable of one [com.anthropic.rattle.ide.rattle.types.infer.InferenceTable]. */
    data class Infer(val id: kotlin.Int, val kind: InferKind) : Ty() {
        override val flags: kotlin.Int get() = HAS_INFER
    }

    companion object {
        const val HAS_INFER = 1
        const val HAS_PARAM = 2
        const val HAS_PROJECTION = 4
        const val HAS_UNKNOWN = 8

        val Unit: Ty = Tuple(emptyList())
        val I32: Ty = Int(IntKind.I32)
        val U8: Ty = Int(IntKind.U8)
        val USIZE: Ty = Int(IntKind.USIZE)
        val F64: Ty = Float(FloatKind.F64)

        fun flagsOf(types: List<Ty>): kotlin.Int {
            var flags = 0
            for (i in types.indices) flags = flags or types[i].flags
            return flags
        }

        fun ref(pointee: Ty): Ty = Ref(Access.SHARED, pointee)
        fun refMut(pointee: Ty): Ty = Ref(Access.UNIQUE, pointee)
    }
}

val Ty.isUnit: Boolean get() = this is Ty.Tuple && elements.isEmpty()

/**
 * One bound of a `dyn` or of a returned `impl Trait`: a trait at its arguments, without the `Self` that the
 * bound is about, and the associated types that it fixes.
 */
data class TraitBound(val trait: TraitDef, val args: List<Ty>, val bindings: List<AssocBinding> = emptyList()) {
    val flags: Int = Ty.flagsOf(args) or bindings.fold(0) { acc, it -> acc or it.ty.flags or Ty.flagsOf(it.args) }

    fun traitRef(selfTy: Ty): TraitRef = TraitRef(trait, listOf(selfTy) + args)
}

/** `Name<Own> = Ty` inside a bound. [args] are the associated type's own arguments, which are seldom there. */
data class AssocBinding(val assoc: AssocTypeDef, val args: List<Ty>, val ty: Ty)

/** `Self: Trait<Args>`, with `Self` as the first of [args]. */
data class TraitRef(val trait: TraitDef, val args: List<Ty>) {
    val selfTy: Ty get() = args[0]
    val flags: Int = Ty.flagsOf(args)

    fun withSelf(selfTy: Ty): TraitRef = TraitRef(trait, listOf(selfTy) + args.subList(1, args.size))
}

/** What a bound or a `where` clause says, and what the solver is asked. */
sealed class Predicate {
    /** `Self: Trait<Args>` */
    data class Trait(val traitRef: TraitRef) : Predicate()

    /** `<Self as Trait<Args>>::Name<Own> == ty`, as `I: Iterator<Item = u8>` says besides `I: Iterator`. */
    data class Projection(val projection: Ty.Projection, val ty: Ty) : Predicate()
}

/** How a method takes `self` (`Receiver` in `compiler/types/src/item/signature.rt`). */
sealed class Receiver {
    /** `self`, and also `self: Box<Self>`, whose pointer the first parameter's type shows. */
    data object Value : Receiver()

    /** `&self`, `&mut self`, `&pin mut self`, and `pin self` as [Access.OWNING_PINNED]. */
    data class Reference(val access: Access) : Receiver()

    companion object {
        val SHARED = Reference(Access.SHARED)
        val UNIQUE = Reference(Access.UNIQUE)
        val PINNED = Reference(Access.PINNED)
    }
}

/**
 * The types for some generic parameters, keyed by their definitions.
 *
 * It is two parallel lists, since nearly all have a handful of entries and are read once.
 */
class Substitution(val params: List<GenericParamDef>, val args: List<Ty>) {
    init {
        require(params.size == args.size) { "${params.size} parameters, ${args.size} arguments" }
    }

    val isEmpty: Boolean get() = params.isEmpty()

    operator fun get(param: GenericParamDef): Ty? {
        for (i in params.indices) if (params[i] == param) return args[i]
        return null
    }

    /** The type with each parameter that this has replaced by its argument. Other parameters stay. */
    fun apply(ty: Ty): Ty = if (isEmpty || !ty.hasParam) ty else folder.fold(ty)

    fun apply(types: List<Ty>): List<Ty> = if (isEmpty) types else foldList(types, folder)

    fun apply(traitRef: TraitRef): TraitRef {
        val args = apply(traitRef.args)
        return if (args === traitRef.args) traitRef else TraitRef(traitRef.trait, args)
    }

    fun apply(predicate: Predicate): Predicate = when (predicate) {
        is Predicate.Trait -> {
            val traitRef = apply(predicate.traitRef)
            if (traitRef === predicate.traitRef) predicate else Predicate.Trait(traitRef)
        }
        is Predicate.Projection -> {
            val projection = apply(predicate.projection) as Ty.Projection
            val ty = apply(predicate.ty)
            if (projection === predicate.projection && ty === predicate.ty) predicate
            else Predicate.Projection(projection, ty)
        }
    }

    fun apply(bound: TraitBound): TraitBound = bound.fold(folder)

    /** This, and then [other] for the parameters that this lacks. */
    operator fun plus(other: Substitution): Substitution = when {
        other.isEmpty -> this
        isEmpty -> other
        else -> Substitution(params + other.params, args + other.args)
    }

    private val folder = object : TyFolder() {
        override fun fold(ty: Ty): Ty = when {
            !ty.hasParam -> ty
            ty is Ty.Param -> get(ty.def) ?: ty
            else -> ty.superFold(this)
        }
    }

    override fun toString(): String = params.indices.joinToString(prefix = "[", postfix = "]") { "${params[it]} := ${args[it]}" }

    companion object {
        val EMPTY = Substitution(emptyList(), emptyList())

        /** [args] for the first parameters of [generics]. A list that is too short leaves the rest alone. */
        fun of(generics: Generics, args: List<Ty>): Substitution = when {
            generics.params.isEmpty() || args.isEmpty() -> EMPTY
            args.size == generics.params.size -> Substitution(generics.params, args)
            args.size < generics.params.size -> Substitution(generics.params.subList(0, args.size), args)
            else -> Substitution(generics.params, args.subList(0, generics.params.size))
        }
    }
}
