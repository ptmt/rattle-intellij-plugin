package com.anthropic.rattle.ide.rattle.types.lookup

import com.anthropic.rattle.ide.rattle.types.Access
import com.anthropic.rattle.ide.rattle.types.FormKind
import com.anthropic.rattle.ide.rattle.types.LangItem
import com.anthropic.rattle.ide.rattle.types.Predicate
import com.anthropic.rattle.ide.rattle.types.TraitRef
import com.anthropic.rattle.ide.rattle.types.Ty
import com.anthropic.rattle.ide.rattle.types.infer.InferenceContext
import com.anthropic.rattle.ide.rattle.types.solve.elaborate

/** What a coercion did to a value. */
enum class CoercionKind {
    /** The types were made equal, and the value is as it was. */
    NONE,

    /** `!` to any type */
    NEVER_TO_ANY,

    /** A function's name or a closure to a function pointer */
    FN_TO_POINTER,

    /** `&mut T` to `&T`, or a `&mut` passed on without moving it */
    REBORROW,

    /** `&Box<T>` to `&T`: one or more automatic dereferences, and a borrow of what they reach */
    DEREF,

    /** `&pin mut T` to `&pin const T`, and `&pin const T` to `&T` */
    PIN,

    /** A reference to a raw pointer, or `*mut T` to `*const T` */
    RAW_POINTER,

    /** `&[T; N]` to `&[T]`, and the like for a boxed array */
    TO_SLICE,

    /** `&T` to `&dyn Trait`, `Box<T>` to `Box<dyn Trait>`, and a `dyn` to one with fewer traits */
    TO_DYN,

    /** A slice or text lent by what holds it: `&Vec<T>` to `&[T]`, `&String` to `&str`, `&mut [T]` to `&[T]` */
    LEND,
}

/**
 * Coercions, as `convert` in `compiler/typeck/src/checker/coercions.rt` tries them:
 * `!` to anything, a function or a closure to a function pointer, the pinned references, references and raw
 * pointers with automatic dereferences, the coercions to a slice or a `dyn` pointer (which are library
 * structs, so there is no unsizing of a type as such), and at last plain unification.
 *
 * The walker calls [coerce] wherever a value flows into a place whose type is known: an argument, an
 * assignment, a `let` with a type, a returned value, a branch that joins others.
 */
class Coercion(private val cx: InferenceContext) {
    private val db get() = cx.db

    /**
     * Makes a value of type [from] fit a place of type [to]. Returns what it took, or null if the types are
     * mismatched, in which case nothing was bound. On success the value's type is [to].
     */
    fun coerce(from: Ty, to: Ty, cause: Any? = null): CoercionKind? {
        val snapshot = cx.table.snapshot()
        val kind = convert(cx.shallowResolve(from), cx.shallowResolve(to), cause)
        if (kind == null) cx.table.rollbackTo(snapshot)
        return kind
    }

    /**
     * The one type of a form that has several ways out, such as the branches of an `if` or a `match`, or
     * the elements of an array (`compiler/typeck/src/checker/control/joins.rt`).
     *
     * [joined] is the type so far, or null before the first branch, and [value] is the next branch's type.
     * A branch is coerced to the type so far. If it can't be, but the earlier branches coerce to its type,
     * the form's type is weakened to that: a branch that gives a `&` turns the `&mut` of those before it
     * into one too, and so does a slice after a `&Vec<T>`. With an expected type, pass it as the first
     * [joined]. Returns the new type, or null if the branch fits neither way, in which case the caller
     * keeps [joined].
     */
    fun join(joined: Ty?, value: Ty, cause: Any? = null): Ty? {
        if (joined == null) return value
        val so = cx.shallowResolve(joined)
        val next = cx.shallowResolve(value)
        // A form that no way out reaches has the type `!`, and a jump gives way to any other branch.
        if (next is Ty.Never) return joined
        if (so is Ty.Never) return value
        if (coerce(next, so, cause) != null) return joined
        if (coerce(so, next, cause) != null) return value
        return null
    }

    /** Whether [coerce] would succeed. Nothing stays bound, though goals that it registered stay pending. */
    fun canCoerce(from: Ty, to: Ty): Boolean = cx.table.probe { coerce(from, to) != null }

    private fun convert(from: Ty, to: Ty, cause: Any?): CoercionKind? {
        if (from === to || from is Ty.Unknown || to is Ty.Unknown) return CoercionKind.NONE
        if (from is Ty.Never && to !is Ty.Never) return CoercionKind.NEVER_TO_ANY

        toFunction(from, to)?.let { return it.orNull() }
        toPinRef(from, to)?.let { return it.orNull() }
        val plain = withoutPin(from, to)
        val kind = (convertPointer(plain, to) ?: widen(plain, to, cause))?.orNull()
            ?: if (cx.unify(plain, to)) CoercionKind.NONE else null
        return if (kind == CoercionKind.NONE && plain !== from) CoercionKind.PIN else kind
    }

    /** The outcome of one kind of coercion: null if it does not apply, and [MISMATCH] if it applies and fails. */
    private class Outcome(val kind: CoercionKind?) {
        fun orNull(): CoercionKind? = kind
    }

    private fun done(kind: CoercionKind) = Outcome(kind)

    private fun expect(found: Ty, wanted: Ty, kind: CoercionKind): Outcome = if (cx.unify(found, wanted)) Outcome(kind) else MISMATCH

    /** A function's name or a closure is made into a pointer of the very type that is wanted. */
    private fun toFunction(from: Ty, to: Ty): Outcome? {
        if (to !is Ty.FnPtr || (from !is Ty.FnDef && from !is Ty.Closure)) return null
        val signature = when (from) {
            is Ty.Closure -> Ty.FnPtr(from.params, from.ret)
            else -> cx.calls.signatureOf(from) ?: return null
        }
        if (signature.params.size != to.params.size) return MISMATCH
        for (i in signature.params.indices) if (!cx.unify(signature.params[i], to.params[i])) return MISMATCH
        return expect(signature.ret, to.ret, CoercionKind.FN_TO_POINTER)
    }

    /** `&pin mut T` to `&pin const T`. */
    private fun toPinRef(from: Ty, to: Ty): Outcome? {
        val target = cx.asSharedPin(to) ?: return null
        if (from !is Ty.Ref || from.access != Access.PINNED) return null
        return expect(from.pointee, target, CoercionKind.PIN)
    }

    /** A `&pin const T` is passed as the `&T` inside it, unless a pinned reference is wanted. */
    private fun withoutPin(from: Ty, to: Ty): Ty {
        val pointee = cx.asSharedPin(from) ?: return from
        if (cx.asSharedPin(to) != null || cx.shallowResolve(to) is Ty.Infer) return from
        return Ty.ref(pointee)
    }

    /** The coercions among references and raw pointers (`convert_pointer`). */
    private fun convertPointer(from: Ty, to: Ty): Outcome? {
        if (from is Ty.RawPtr && to is Ty.RawPtr && from.isMutable && !to.isMutable) {
            return expect(from.pointee, to.pointee, CoercionKind.RAW_POINTER)
        }
        if (from !is Ty.Ref) return null
        if (to is Ty.Ref) {
            if (!canReborrow(from.access, to.access)) return null
            return reborrow(from, to)
        }
        if (to is Ty.RawPtr) {
            if (to.isMutable && from.access != Access.UNIQUE) return null
            return expect(from.pointee, to.pointee, CoercionKind.RAW_POINTER)
        }
        return null
    }

    /** From a reference into `to`, dereferencing its place until that has the wanted type (`reborrow`). */
    private fun reborrow(from: Ty.Ref, to: Ty.Ref): Outcome {
        val autoderef = cx.autoderef(from.pointee)
        var isFirst = true
        while (true) {
            val place = cx.normalize(autoderef.current)
            if (cx.table.canUnify(place, to.pointee)) {
                cx.table.unify(place, to.pointee)
                return done(
                    when {
                        !isFirst -> CoercionKind.DEREF
                        from.access != to.access -> CoercionKind.REBORROW
                        else -> CoercionKind.NONE
                    }
                )
            }
            autoderef.next() ?: return MISMATCH
            isFirst = false
        }
    }

    /** The coercions to a slice or a `dyn` pointer, which are all library structs (`widen`). */
    private fun widen(from: Ty, to: Ty, cause: Any?): Outcome? {
        if (to !is Ty.Adt) return null
        val wanted = cx.langOf(to) ?: return widenByTrait(from, to, cause)
        val found = cx.asWide(from)
        val target = cx.asWide(to)
        if (found != null && target != null) {
            if (found.first == target.first) return upcast(found.second, target.second)
            if (lends(found.first, target.first)) {
                return upcast(found.second, target.second)?.let { if (it === MISMATCH) it else done(CoercionKind.LEND) }
                    ?: expect(found.second, target.second, CoercionKind.LEND)
            }
        }
        return when (wanted) {
            LangItem.REF_SLICE, LangItem.REF_STR, LangItem.REF_DYN -> widenReference(from, Access.SHARED, wanted, to, cause)
            LangItem.MUT_SLICE, LangItem.MUT_DYN -> widenReference(from, Access.UNIQUE, wanted, to, cause)
            LangItem.PIN_DYN -> widenReference(from, Access.PINNED, wanted, to, cause)
            LangItem.BOX_DYN, LangItem.PIN_BOX_DYN -> if (from is Ty.Adt && from.def != to.def) fromSized(from, to, cause) else null
            else -> null
        }
    }

    /** A `dyn` coerces to one with fewer traits, or with a supertrait of one of its own. */
    private fun upcast(found: Ty, wanted: Ty): Outcome? {
        val from = cx.shallowResolve(found) as? Ty.Dyn ?: return null
        val to = cx.shallowResolve(wanted) as? Ty.Dyn ?: return null
        if (cx.table.canUnify(from, to)) return null
        val has = elaborate(db, from.bounds.map { Predicate.Trait(it.traitRef(from)) }).traits
        for (bound in to.bounds) {
            val needed = bound.traitRef(from)
            if (has.none { it.trait == needed.trait && cx.table.unify(it.args, needed.args) }) return MISMATCH
        }
        return done(CoercionKind.TO_DYN)
    }

    /** The coercions of [widen], to a struct that is no lang item (`widen_by_trait`). */
    private fun widenByTrait(from: Ty, to: Ty.Adt, cause: Any?): Outcome? {
        if (from is Ty.Adt && from.def == to.def) {
            val a = from.args.firstOrNull() ?: return null
            val b = to.args.firstOrNull() ?: return null
            return upcast(a, b)
        }
        if (from is Ty.Ref) return lendContents(from.pointee, Access.SHARED, to)
        if (from !is Ty.Adt) return null
        val origin = db.formOf(to.def) ?: return null
        if (origin.base != from.def) return null
        return when (origin.kind) {
            FormKind.DYN -> fromSized(from, to, cause)
            // `FromArray`, as from a `Box<[T; N]>` to a `Box<[T]>`.
            FormKind.SLICE -> {
                val array = from.args.firstOrNull()?.let { cx.shallowResolve(it) } as? Ty.Array ?: return null
                val element = to.args.firstOrNull() ?: return null
                expect(array.element, element, CoercionKind.TO_SLICE)
            }
            else -> null
        }
    }

    private fun widenReference(from: Ty, access: Access, wanted: LangItem, to: Ty.Adt, cause: Any?): Outcome? {
        if (from !is Ty.Ref || !canReborrow(from.access, access)) return null
        if (wanted == LangItem.REF_DYN || wanted == LangItem.MUT_DYN || wanted == LangItem.PIN_DYN) {
            return fromSized(from, to, cause)
        }
        val pointee = cx.shallowResolve(from.pointee)
        val slice = cx.asSlice(to)
        if (pointee is Ty.Array && slice != null) return expect(pointee.element, slice.second, CoercionKind.TO_SLICE)
        return lendContents(pointee, access, to)
    }

    /** Dereferences a place until it is unsized, and borrows that (`lend_contents`). */
    private fun lendContents(start: Ty, access: Access, to: Ty): Outcome? {
        val autoderef = cx.autoderef(start)
        while (true) {
            val contents = cx.unsizedTarget(autoderef.current)
            if (contents != null) {
                val lent = lend(contents, access) ?: return null
                return if (cx.unify(lent, to)) done(CoercionKind.LEND) else null
            }
            autoderef.next() ?: return null
        }
    }

    /** `&place` or `&mut place`, for an unsized one (`lend_tentatively` in `slices.rt`). */
    internal fun lend(contents: Ty, access: Access): Ty? {
        val lang = cx.langOf(contents)
        if (lang != null && lang != LangItem.REF_STR) {
            val (owner, target) = cx.asWide(contents) ?: return null
            return cx.wide(lentAs(owner, access) ?: return null, target)
        }
        return if (access == Access.SHARED) contents else null
    }

    /**
     * `FromSized::from_sized`, which makes every kind of `dyn` pointer: the value's type has to implement
     * each trait that the `dyn` lists, at the associated types that it fixes.
     */
    private fun fromSized(from: Ty, to: Ty.Adt, cause: Any?): Outcome? {
        val objectTy = to.args.firstOrNull()?.let { cx.shallowResolve(it) } as? Ty.Dyn ?: return null
        val value = when (from) {
            is Ty.Ref -> cx.shallowResolve(from.pointee)
            is Ty.Adt -> from.args.firstOrNull()?.let { cx.shallowResolve(it) } ?: return null
            else -> return null
        }
        // A pointer to a `dyn` is not made into a `dyn` of that pointer.
        if (value is Ty.Dyn) return null
        for (bound in objectTy.bounds) {
            val traitRef: TraitRef = bound.traitRef(value)
            cx.require(Predicate.Trait(traitRef), cause)
            for (binding in bound.bindings) {
                cx.require(Predicate.Projection(Ty.Projection(binding.assoc, traitRef.args + binding.args), binding.ty), cause)
            }
        }
        return done(CoercionKind.TO_DYN)
    }

    companion object {
        private val MISMATCH = Outcome(null)

        fun canReborrow(has: Access, needs: Access): Boolean =
            needs == Access.SHARED || (has == needs && (needs == Access.UNIQUE || needs == Access.PINNED))

        /** The kind of reference that a slice or a `dyn` pointer lends (`lent_as`). */
        fun lentAs(owner: LangItem, access: Access): LangItem? = when (access) {
            Access.SHARED -> when (owner) {
                LangItem.REF_SLICE, LangItem.MUT_SLICE -> LangItem.REF_SLICE
                LangItem.REF_DYN, LangItem.MUT_DYN, LangItem.PIN_DYN, LangItem.BOX_DYN -> LangItem.REF_DYN
                else -> null
            }
            Access.UNIQUE -> when (owner) {
                LangItem.MUT_SLICE -> LangItem.MUT_SLICE
                LangItem.MUT_DYN, LangItem.BOX_DYN -> LangItem.MUT_DYN
                else -> null
            }
            Access.PINNED -> if (owner == LangItem.PIN_DYN) LangItem.PIN_DYN else null
            else -> null
        }

        /** Whether one coerces to the other. A box has to be borrowed first. */
        fun lends(found: LangItem, wanted: LangItem): Boolean = found != LangItem.BOX_DYN &&
            (lentAs(found, Access.SHARED) == wanted || lentAs(found, Access.UNIQUE) == wanted || lentAs(found, Access.PINNED) == wanted)
    }
}
