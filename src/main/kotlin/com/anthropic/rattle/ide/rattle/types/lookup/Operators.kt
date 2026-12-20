package com.anthropic.rattle.ide.rattle.types.lookup

import com.anthropic.rattle.ide.rattle.types.Access
import com.anthropic.rattle.ide.rattle.types.FnDef
import com.anthropic.rattle.ide.rattle.types.InferKind
import com.anthropic.rattle.ide.rattle.types.LangItem
import com.anthropic.rattle.ide.rattle.types.Predicate
import com.anthropic.rattle.ide.rattle.types.TraitRef
import com.anthropic.rattle.ide.rattle.types.Ty
import com.anthropic.rattle.ide.rattle.types.infer.InferenceContext
import com.anthropic.rattle.ide.rattle.types.solve.Certainty

/** A binary operator, with the trait behind it and behind its compound assignment. */
enum class BinaryOp(val text: String, val trait: LangItem? = null, val assignTrait: LangItem? = null) {
    ADD("+", LangItem.ADD, LangItem.ADD_ASSIGN),
    SUB("-", LangItem.SUB, LangItem.SUB_ASSIGN),
    MUL("*", LangItem.MUL, LangItem.MUL_ASSIGN),
    DIV("/", LangItem.DIV, LangItem.DIV_ASSIGN),
    REM("%", LangItem.REM, LangItem.REM_ASSIGN),
    BIT_AND("&", LangItem.BIT_AND, LangItem.BIT_AND_ASSIGN),
    BIT_OR("|", LangItem.BIT_OR, LangItem.BIT_OR_ASSIGN),
    BIT_XOR("^", LangItem.BIT_XOR, LangItem.BIT_XOR_ASSIGN),
    SHL("<<", LangItem.SHL, LangItem.SHL_ASSIGN),
    SHR(">>", LangItem.SHR, LangItem.SHR_ASSIGN),
    EQ("==", LangItem.PARTIAL_EQ),
    NE("!=", LangItem.PARTIAL_EQ),
    LT("<", LangItem.PARTIAL_ORD),
    LE("<=", LangItem.PARTIAL_ORD),
    GT(">", LangItem.PARTIAL_ORD),
    GE(">=", LangItem.PARTIAL_ORD),
    AND("&&"),
    OR("||");

    val isShift: Boolean get() = this == SHL || this == SHR
    val isComparison: Boolean get() = this in EQ..GE
    val isLazy: Boolean get() = this == AND || this == OR
}

enum class UnaryOp(val trait: LangItem) { NEG(LangItem.NEG), NOT(LangItem.NOT) }

/**
 * An operator's result. For a built-in operator [method] and [traitRef] are null. For an overloaded one they
 * are the trait's method that it calls and the bound that picks the impl.
 */
class OperatorCall(val ty: Ty, val method: FnDef? = null, val traitRef: TraitRef? = null) {
    val isBuiltIn: Boolean get() = traitRef == null
}

/** `*place` or `base[index]`. An unsized place can only be borrowed, indexed, compared or be a receiver. */
class PlaceResult(val ty: Ty, val isUnsized: Boolean, val method: FnDef? = null, val traitRef: TraitRef? = null)

/**
 * Operators, `?`, `for`, `await` and ranges, as the compiler types them
 * (`compiler/typeck/src/checker/operators.rt`, `operators/comparisons.rt`, `slices.rt`,
 * `control/question.rt`, `iteration.rt`, `closures/futures.rt`).
 *
 * An operator is built in on scalars, and reads a number through a `&`. On a struct, an enum, a type
 * parameter, an associated type or a reference to something else it calls the first method of its trait.
 */
class Operators(private val cx: InferenceContext) {
    private val db get() = cx.db

    // ---- arithmetic ---------------------------------------------------------------------------------------

    /**
     * The type that the right operand is coerced to, as far as the left one says it before the right one is
     * checked: the left's own type for a built-in operator other than a shift, and for an overloaded one the
     * argument of the only impl or bound that gives the left type this trait (`sole_operand`).
     */
    fun rightOperandExpectation(op: BinaryOp, left: Ty, isAssignment: Boolean = false): Ty? {
        if (op.isLazy) return Ty.Bool
        val number = numberBehind(left)
        if (!isOverloaded(number)) return if (op.isShift || op.isComparison) null else number
        if (op.isComparison) return null
        val trait = cx.langTrait((if (isAssignment) op.assignTrait else op.trait) ?: return null) ?: return null
        if (db.generics(trait).params.size < 2) return null
        val other = cx.newVar()
        cx.solver.deduce(TraitRef(trait, listOf(cx.shallowResolve(left), other)))
        return if (cx.shallowResolve(other) is Ty.Infer) null else other
    }

    /**
     * Whether the operators of this left operand are its traits' and not the language's. Then the right
     * operand is coerced to what [rightOperandExpectation] gives, where the language's take it as it is.
     */
    fun isOverloadedOperand(left: Ty): Boolean = isOverloaded(numberBehind(left))

    /** `left op right`, for every operator but the compound assignments. */
    fun binary(op: BinaryOp, left: Ty, right: Ty, cause: Any? = null): OperatorCall {
        if (op.isLazy) {
            cx.unify(left, Ty.Bool)
            cx.unify(right, Ty.Bool)
            return OperatorCall(Ty.Bool)
        }
        if (op.isComparison) return compare(op, left, right, cause)
        return arithmetic(op, left, right, false, cause)
    }

    /** `place op= value`. Its type is `()`. */
    fun assign(op: BinaryOp, place: Ty, value: Ty, cause: Any? = null): OperatorCall = arithmetic(op, place, value, true, cause)

    private fun arithmetic(op: BinaryOp, writtenLeft: Ty, writtenRight: Ty, isAssignment: Boolean, cause: Any?): OperatorCall {
        if (isOpen(writtenLeft)) cx.solve()
        val left = numberBehind(writtenLeft)
        val lang = if (isAssignment) op.assignTrait else op.trait
        if (isOverloaded(left)) return byTrait(lang, cx.shallowResolve(writtenLeft), writtenRight, isAssignment, cause)

        if (isOpen(writtenRight)) cx.solve()
        val right = numberBehind(writtenRight)
        if (isOverloaded(right)) return byTrait(lang, cx.shallowResolve(writtenLeft), right, isAssignment, cause)

        // Unless the operator is overloaded, only a shift's amount has a type of its own. An operand that
        // nothing else has decided gets the other's type.
        if (!op.isShift) cx.unify(right, left)
        return OperatorCall(if (isAssignment) Ty.Unit else left)
    }

    private fun byTrait(lang: LangItem?, self: Ty, other: Ty, isAssignment: Boolean, cause: Any?): OperatorCall {
        val trait = lang?.let { cx.langTrait(it) } ?: return OperatorCall(if (isAssignment) Ty.Unit else Ty.Unknown)
        val arity = db.generics(trait).params.size
        val traitRef = TraitRef(trait, if (arity >= 2) listOf(self, other) else listOf(self))
        cx.solver.deduce(traitRef)
        cx.require(Predicate.Trait(traitRef), cause)
        val method = db.traitData(trait).methods.values.firstOrNull()
        val result = if (isAssignment) Ty.Unit else {
            cx.solver.langProjection(lang, "Output", traitRef.args)?.let { cx.normalize(it, cause) } ?: Ty.Unknown
        }
        return OperatorCall(result, method, traitRef)
    }

    /** `-operand` or `!operand` */
    fun unary(op: UnaryOp, written: Ty, cause: Any? = null): OperatorCall {
        if (isOpen(written)) cx.solve()
        val operand = numberBehind(written)
        if (!isOverloaded(operand)) return OperatorCall(operand)
        return byTrait(op.trait, operand, Ty.Unknown, false, cause)
    }

    /** Arithmetic reads a number through a `&` (`number_behind`). */
    private fun numberBehind(written: Ty): Ty {
        val ty = cx.shallowResolve(written)
        if (ty is Ty.Ref && ty.access == Access.SHARED) {
            val pointee = cx.shallowResolve(ty.pointee)
            if (isScalar(pointee) && !(pointee is Ty.Infer && pointee.kind == InferKind.GENERAL)) return pointee
        }
        return ty
    }

    /** Whether the operand's type takes the operator from a trait (`needs_trait`). */
    private fun isOverloaded(ty: Ty): Boolean = when (cx.shallowResolve(ty)) {
        is Ty.Adt, is Ty.Param, is Ty.Projection, is Ty.Ref, is Ty.Opaque -> true
        else -> false
    }

    private fun isOpen(ty: Ty): Boolean {
        val resolved = cx.shallowResolve(ty)
        return resolved is Ty.Infer && resolved.kind == InferKind.GENERAL
    }

    private fun isScalar(ty: Ty): Boolean = when (cx.shallowResolve(ty)) {
        is Ty.Bool, is Ty.Char, is Ty.Int, is Ty.Float -> true
        is Ty.Infer -> (cx.shallowResolve(ty) as Ty.Infer).kind != InferKind.GENERAL
        is Ty.Tuple -> (cx.shallowResolve(ty) as Ty.Tuple).elements.isEmpty()
        else -> false
    }

    // ---- comparisons --------------------------------------------------------------------------------------

    /**
     * `==`, `<` and the like, which are built in on scalars and call a trait on any other type.
     *
     * Plain Rattle's `PartialEq` and `PartialOrd` take no argument, so both sides have one type. A module
     * with checked operations calls the traits without laws, which compare two types
     * (`LangItem::loose`). References on both sides are compared by what they point to.
     */
    private fun compare(op: BinaryOp, writtenLeft: Ty, writtenRight: Ty, cause: Any?): OperatorCall {
        if (isOpen(writtenLeft) || isOpen(writtenRight)) cx.solve()
        var left = cx.shallowResolve(writtenLeft)
        var right = cx.shallowResolve(writtenRight)
        val isBuiltIn = if (isScalar(left)) isScalar(right) || isOpen(right) else isOpen(left) && isScalar(right)
        if (isBuiltIn || (isOpen(left) && isOpen(right))) {
            cx.unify(right, left)
            return OperatorCall(Ty.Bool)
        }
        while (left is Ty.Ref && right is Ty.Ref) {
            left = cx.shallowResolve(left.pointee)
            right = cx.shallowResolve(right.pointee)
        }
        if (isScalar(left) && (isScalar(right) || isOpen(right))) {
            cx.unify(right, left)
            return OperatorCall(Ty.Bool)
        }

        val lawful = op.trait ?: return OperatorCall(Ty.Bool)
        val lang = if (cx.scope.checkedOperations) lawful.loose() else lawful
        val trait = cx.langTrait(lang) ?: cx.langTrait(lawful) ?: return OperatorCall(Ty.Bool)
        val takesOther = db.generics(trait).params.size >= 2
        val traitRef = if (takesOther) {
            // The trait's argument stays open unless just one impl or bound could give it.
            val other = cx.newVar()
            val bound = TraitRef(trait, listOf(left, other))
            if (!cx.unify(other, right)) cx.solver.deduce(bound)
            bound
        } else {
            cx.unify(right, left)
            TraitRef(trait, listOf(left))
        }
        cx.require(Predicate.Trait(traitRef), cause)
        val methods = db.traitData(trait).methods
        val method = if (op == BinaryOp.EQ || op == BinaryOp.NE) methods["eq"] else methods["partial_cmp"]
        return OperatorCall(Ty.Bool, method ?: methods.values.firstOrNull(), traitRef)
    }

    // ---- places -------------------------------------------------------------------------------------------

    /**
     * `*operand` (`dereference` in `operators.rt`): through a raw pointer, a reference or `Deref`, or to the
     * slice, the text or the `dyn` that the operand holds, which is an unsized place.
     */
    fun deref(operand: Ty): PlaceResult? {
        val ty = cx.shallowResolve(operand)
        if (ty is Ty.RawPtr) return PlaceResult(ty.pointee, false)
        Autoderef.step(cx, ty)?.let { step ->
            val method = if (step.kind == Autoderef.Kind.OVERLOADED) derefMethod() else null
            return PlaceResult(step.ty, false, method)
        }
        when (cx.langOf(ty)) {
            LangItem.REF_DYN, LangItem.MUT_DYN, LangItem.PIN_DYN, LangItem.BOX_DYN -> return PlaceResult(ty, true)
            else -> {}
        }
        return cx.unsizedTarget(ty)?.let { PlaceResult(it, true) }
    }

    private fun derefMethod(): FnDef? = cx.langTrait(LangItem.DEREF)?.let { db.traitData(it).methods["deref"] }

    /** `&place`, `&mut place` or `&pin mut place`. An unsized place lends its slice, text or `dyn` again. */
    fun borrow(place: Ty, isUnsized: Boolean, access: Access): Ty? =
        if (isUnsized) cx.coercion.lend(cx.shallowResolve(place), access) else Ty.Ref(access, place)

    /**
     * `base[index]` (`element` and `index_at` in `slices.rt`).
     *
     * A type's own `Index` comes first, but the library's lists and arrays take numbers and ranges as their
     * slices do. A number gives the element, and a range gives an unsized place of the slice's type, so
     * `&v[1..3]` is a `&[T]`. The base is dereferenced until one of these fits.
     */
    fun index(base: Ty, index: Ty, cause: Any? = null): PlaceResult? {
        val autoderef = cx.autoderef(base)
        while (true) {
            indexAt(autoderef.current, index, cause)?.let { return it }
            autoderef.next() ?: return null
        }
    }

    private fun indexAt(ty: Ty, written: Ty, cause: Any?): PlaceResult? {
        if (ty is Ty.Unknown || isOpen(ty)) return null
        val indexTy = cx.shallowResolve(written)
        val indexTrait = cx.langTrait(LangItem.INDEX)
        val hasIndex = indexTrait != null && cx.solver.implements(ty, indexTrait) != Certainty.NO
        val elements = when {
            ty is Ty.Array -> ty
            !indexesAsItsSlice(ty) && hasIndex -> null
            else -> cx.contents(ty)
        }

        val subslice = cx.langTrait(LangItem.SUBSLICE)
        val cutsSlices = subslice != null && cx.solver.implements(indexTy, subslice) != Certainty.NO
        if (indexTrait != null && hasIndex && (elements == null || !cutsSlices)) {
            val traitRef = TraitRef(indexTrait, listOf(ty, cx.newVar()))
            cx.solver.deduce(traitRef)
            cx.coercion.coerce(indexTy, traitRef.args[1], cause)
            cx.require(Predicate.Trait(traitRef), cause)
            val output = cx.solver.langProjection(LangItem.INDEX, "Output", traitRef.args)?.let { cx.normalize(it, cause) }
            return PlaceResult(output ?: Ty.Unknown, false, db.traitData(indexTrait).methods["index"], traitRef)
        }

        val whole = elements ?: return null
        val element = (whole as? Ty.Array)?.element ?: cx.asSlice(whole)?.second
        if (indexTy !is Ty.Adt && indexTy !is Ty.Tuple && element != null) {
            cx.coercion.coerce(indexTy, Ty.USIZE, cause)
            return PlaceResult(element, false)
        }

        // A range cuts the slice, and the place has the type of the most that it can lend.
        val slice = if (whole is Ty.Array) cx.wide(LangItem.MUT_SLICE, whole.element) ?: return null else whole
        if (subslice != null && db.generics(subslice).params.size >= 2) {
            val traitRef = TraitRef(subslice, listOf(indexTy, slice))
            cx.require(Predicate.Trait(traitRef), cause)
            cx.solver.langProjection(LangItem.SUBSLICE, "Output", traitRef.args)?.let {
                cx.require(Predicate.Projection(it, slice), cause)
            }
        }
        return PlaceResult(slice, true)
    }

    /** Whether a type's `Index` for numbers and ranges is known to be that of its slice. */
    private fun indexesAsItsSlice(ty: Ty): Boolean = when (ty) {
        is Ty.Adt -> db.isLibrary(ty.def)
        is Ty.Array -> true
        else -> false
    }

    /**
     * What the operand of `operand as to` is expected to be, if it is a literal: the type that it is cast
     * to, or `usize` for a raw pointer and `u8` for a `char` (`cast` in `operators.rt`). The cast's own type
     * is [to], whatever the operand turns out to be.
     */
    fun castOperandHint(to: Ty): Ty = when (cx.shallowResolve(to)) {
        is Ty.RawPtr -> Ty.USIZE
        is Ty.Char -> Ty.U8
        else -> to
    }

    // ---- ranges, `?`, `for`, `await` ----------------------------------------------------------------------

    /**
     * `start..end` and its kin. Both bounds are coerced to one type, which an expected range gives if there
     * is one, so the walker checks them against [rangeBound] and then asks for the range's type.
     */
    fun range(hasStart: Boolean, hasEnd: Boolean, isInclusive: Boolean, bound: Ty): Ty? {
        val lang = rangeItem(hasStart, hasEnd, isInclusive) ?: return null
        return if (lang == LangItem.RANGE_FULL) cx.langAdt(lang) else cx.langAdt(lang, bound)
    }

    /** The type that a range's bounds are coerced to: the argument of the expected range, or a fresh variable. */
    fun rangeBound(hasStart: Boolean, hasEnd: Boolean, isInclusive: Boolean, expected: Ty?): Ty {
        val lang = rangeItem(hasStart, hasEnd, isInclusive)
        val wanted = expected?.let { cx.shallowResolve(it) } as? Ty.Adt
        if (wanted != null && lang != null && db.langItemOf(wanted.def) == lang) wanted.args.firstOrNull()?.let { return it }
        return cx.newVar()
    }

    private fun rangeItem(hasStart: Boolean, hasEnd: Boolean, isInclusive: Boolean): LangItem? = when {
        hasStart && hasEnd -> if (isInclusive) LangItem.RANGE_INCLUSIVE else LangItem.RANGE
        hasStart -> if (isInclusive) null else LangItem.RANGE_FROM
        hasEnd -> if (isInclusive) LangItem.RANGE_TO_INCLUSIVE else LangItem.RANGE_TO
        else -> if (isInclusive) null else LangItem.RANGE_FULL
    }

    /**
     * `operand?` (`question.rt`). There is no `Try` trait: the operand is an `Option`, a `Result` or a
     * `ControlFlow`, or a `Poll` of a `Result` that may be in an `Option`. The function's result has to be
     * of the same kind, and a `Result`'s error is converted by `From`.
     *
     * [returned] is the result type of the enclosing function, closure or `async` block, or null if it is
     * not known. Returns the type of the expression, or null if the operand can't be tried.
     */
    fun question(operand: Ty, returned: Ty?, cause: Any? = null): Ty? {
        val ty = cx.shallowResolve(operand)
        val ready = argumentOf(LangItem.POLL, ty) ?: return plainQuestion(ty, returned, cause)
        val item = argumentOf(LangItem.OPTION, ready)
        val result = cx.shallowResolve(item ?: ready)
        if (cx.langOf(result) != LangItem.RESULT) return null
        var value = plainQuestion(result, returned, cause) ?: return null
        if (item != null) value = cx.langAdt(LangItem.OPTION, value) ?: return null
        return cx.langAdt(LangItem.POLL, value)
    }

    private fun argumentOf(lang: LangItem, written: Ty): Ty? {
        val ty = cx.shallowResolve(written) as? Ty.Adt ?: return null
        return if (db.langItemOf(ty.def) == lang) ty.args.firstOrNull()?.let { cx.shallowResolve(it) } else null
    }

    /** The part of the function's result that an `Err` becomes: a `Poll`'s `Result`, which may be in an `Option`. */
    private fun falliblePart(returned: Ty): Ty {
        val ready = argumentOf(LangItem.POLL, returned) ?: return returned
        return argumentOf(LangItem.OPTION, ready) ?: ready
    }

    private fun plainQuestion(written: Ty, returned: Ty?, cause: Any?): Ty? {
        val ty = cx.shallowResolve(written) as? Ty.Adt ?: return null
        when (db.langItemOf(ty.def)) {
            LangItem.OPTION -> {
                if (returned != null) cx.unify(Ty.Adt(ty.def, listOf(cx.newVar())), returned)
                return ty.args.getOrNull(0)
            }
            LangItem.RESULT -> {
                val value = ty.args.getOrNull(0) ?: return null
                val error = ty.args.getOrNull(1) ?: return value
                if (returned != null) {
                    val wanted = cx.newVar()
                    cx.unify(Ty.Adt(ty.def, listOf(cx.newVar(), wanted)), falliblePart(returned))
                    // `From::from(error)`, unless that is plainly the identity.
                    val from = cx.langTrait(LangItem.FROM)
                    if (from == null || cx.resolve(wanted) == cx.resolve(error)) cx.unify(wanted, error)
                    else cx.requireTrait(from, listOf(wanted, error), cause)
                }
                return value
            }
            LangItem.CONTROL_FLOW -> {
                val broken = ty.args.getOrNull(0) ?: return null
                // What a `Break` holds keeps its type.
                if (returned != null) cx.unify(Ty.Adt(ty.def, listOf(broken, cx.newVar())), returned)
                return ty.args.getOrNull(1)
            }
            else -> return null
        }
    }

    /**
     * The type of the items of `for pattern in iterable` (`iterator_over` in `iteration.rt`). An iterator's
     * own `into_iter` does nothing, so an iterator is used as it is, and anything else goes through
     * `IntoIterator`.
     */
    fun forItem(iterable: Ty, cause: Any? = null): Ty {
        if (isOpen(iterable)) cx.solve()
        val ty = cx.shallowResolve(iterable)
        if (ty is Ty.Unknown || isOpen(ty)) return Ty.Unknown
        val iterator = cx.langTrait(LangItem.ITERATOR)
        if (iterator != null && ty !is Ty.Ref && cx.solver.implements(ty, iterator) != Certainty.NO) {
            output(LangItem.ITERATOR, "Item", ty, cause)?.let { return it }
        }
        return output(LangItem.INTO_ITERATOR, "Item", ty, cause) ?: Ty.Unknown
    }

    /**
     * The type of `future.await` (`await_future` in `closures/futures.rt`). A future's own `into_future`
     * does nothing, so it isn't called.
     */
    fun awaitOutput(future: Ty, cause: Any? = null): Ty {
        if (isOpen(future)) cx.solve()
        val ty = cx.shallowResolve(future)
        if (ty is Ty.Unknown || isOpen(ty)) return Ty.Unknown
        val isFuture = cx.implements(ty, LangItem.FUTURE) != Certainty.NO
        if (!isFuture && cx.implements(ty, LangItem.INTO_FUTURE) != Certainty.NO) {
            output(LangItem.INTO_FUTURE, "Output", ty, cause)?.let { return it }
        }
        return output(LangItem.FUTURE, "Output", ty, cause) ?: Ty.Unknown
    }

    /** Requires a trait with no arguments of a type, and gives its associated type (`require_output`). */
    private fun output(lang: LangItem, name: String, ty: Ty, cause: Any?): Ty? {
        val trait = cx.langTrait(lang) ?: return null
        val projection = cx.solver.langProjection(lang, name, listOf(ty)) ?: return null
        cx.requireTrait(trait, listOf(ty), cause)
        return cx.normalize(projection, cause)
    }
}
