package com.anthropic.rattle.ide.rattle.types.lookup

import com.anthropic.rattle.ide.rattle.types.LangItem
import com.anthropic.rattle.ide.rattle.types.Ty
import com.anthropic.rattle.ide.rattle.types.any
import com.anthropic.rattle.ide.rattle.types.infer.InferenceContext
import com.anthropic.rattle.ide.rattle.types.solve.Certainty

/**
 * Dereferencing a place over and over, as a method call, a field access and a coercion do.
 *
 * One step is what the compiler's `autoderef` gives (`compiler/typeck/src/checker/coercions.rt`): what a
 * reference points to, what a `&pin const` points to, or `Deref::Target` for a struct, an enum, a type
 * parameter or an associated type. It never goes through a raw pointer.
 *
 * A chain that comes back to a type it has had, or that is longer than [MAX_STEPS], ends there, where the
 * compiler reports a circular or endless dereference.
 */
class Autoderef(private val cx: InferenceContext, start: Ty) {
    enum class Kind {
        /** `*reference` */
        REFERENCE,

        /** `*pinned`, for a `&pin const T` */
        SHARED_PIN,

        /** `*Deref::deref(&value)` */
        OVERLOADED,
    }

    class Step(val ty: Ty, val kind: Kind)

    /** The type of the place so far. */
    var current: Ty = cx.shallowResolve(start)
        private set

    private val seen = ArrayList<Ty>()

    /** How the place got from the start to [current]. */
    val steps: List<Step> get() = taken
    private val taken = ArrayList<Step>()

    /** Moves to the next type, or returns null and stays if there is none. */
    fun next(): Ty? {
        if (taken.size >= MAX_STEPS) return null
        val step = step(cx, current) ?: return null
        val from = cx.resolve(current)
        val to = cx.resolve(step.ty)
        if (to == from || to in seen) return null
        seen.add(from)
        taken.add(step)
        current = cx.shallowResolve(step.ty)
        return current
    }

    companion object {
        const val MAX_STEPS = 24

        /** One automatic dereference of a place of this type. */
        fun step(cx: InferenceContext, written: Ty): Step? {
            val ty = cx.shallowResolve(written)
            if (ty is Ty.Ref) return Step(ty.pointee, Kind.REFERENCE)
            cx.asSharedPin(ty)?.let { return Step(it, Kind.SHARED_PIN) }
            if (ty !is Ty.Adt && ty !is Ty.Param && ty !is Ty.Projection && ty !is Ty.Opaque) return null
            val target = cx.langOutput(LangItem.DEREF, "Target", ty) ?: return null
            return Step(target, Kind.OVERLOADED)
        }
    }
}

/**
 * The associated type of one of the traits behind `*`, if the type may have the trait and the type is known.
 * It registers the goals that taking the impl leads to.
 */
internal fun InferenceContext.langOutput(trait: LangItem, name: String, ty: Ty): Ty? {
    val def = langTrait(trait) ?: return null
    if (solver.implements(ty, def) == Certainty.NO) return null
    val projection = solver.langProjection(trait, name, listOf(ty)) ?: return null
    val target = shallowResolve(normalize(projection))
    if (target is Ty.Unknown) return null
    // A variable of the type itself is its target, as the number of a `Box<{integer}>`; any other variable
    // stands for a target that is not known yet.
    if (target is Ty.Infer && !resolve(ty).any { it == target }) return null
    return target
}

private fun InferenceContext.mayImplement(ty: Ty, trait: LangItem): Boolean {
    val def = langTrait(trait) ?: return false
    return solver.implements(ty, def) != Certainty.NO
}

/**
 * `*owner`, if that is a slice or text (`contents` in `compiler/typeck/src/checker/slices.rt`).
 *
 * No type is unsized in Rattle, so such a place has the type of the most that it can lend: `&mut [T]` for a
 * `Vec<T>`, which has `DerefSliceMut`, `&[T]` for a type with only `DerefSlice`, and `&str` for a `String`.
 */
internal fun InferenceContext.contents(owner: Ty): Ty? {
    val ty = shallowResolve(owner)
    if (ty !is Ty.Adt && ty !is Ty.Param && ty !is Ty.Projection && ty !is Ty.Opaque) return null
    when (langOf(ty)) {
        LangItem.REF_SLICE, LangItem.MUT_SLICE, LangItem.REF_STR -> return ty
        else -> {}
    }
    val element = langOutput(LangItem.DEREF_SLICE, "Elem", ty)
    if (element != null) {
        val kind = if (mayImplement(ty, LangItem.DEREF_SLICE_MUT)) LangItem.MUT_SLICE else LangItem.REF_SLICE
        return wide(kind, element)
    }
    if (mayImplement(ty, LangItem.DEREF_STR)) return langAdt(LangItem.REF_STR)
    return null
}

/** `*owner`, if that is a slice, text or what `DerefUnsized` lends, such as the `dyn` of an `Rc<dyn Trait>`. */
internal fun InferenceContext.unsizedTarget(owner: Ty): Ty? {
    contents(owner)?.let { return it }
    val ty = shallowResolve(owner)
    if (ty !is Ty.Adt && ty !is Ty.Param && ty !is Ty.Projection) return null
    val lent = langOutput(LangItem.DEREF_UNSIZED, "Ref", ty) as? Ty.Adt ?: return null
    val lang = langOf(lent)
    if (lang != null && lang != LangItem.REF_DYN) return null
    val wide = asWide(lent)
    if (wide != null && mayImplement(ty, LangItem.DEREF_UNSIZED_MUT)) return wide(LangItem.MUT_DYN, wide.second) ?: lent
    return lent
}
