package com.anthropic.rattle.ide.rattle.types.infer

import com.anthropic.rattle.ide.rattle.types.FloatKind
import com.anthropic.rattle.ide.rattle.types.Generics
import com.anthropic.rattle.ide.rattle.types.InferKind
import com.anthropic.rattle.ide.rattle.types.IntKind
import com.anthropic.rattle.ide.rattle.types.Predicate
import com.anthropic.rattle.ide.rattle.types.TraitRef
import com.anthropic.rattle.ide.rattle.types.Ty
import com.anthropic.rattle.ide.rattle.types.TyFolder
import com.anthropic.rattle.ide.rattle.types.any
import com.anthropic.rattle.ide.rattle.types.fold
import com.anthropic.rattle.ide.rattle.types.superFold

/**
 * The inference variables of one body, and what each has been found to be.
 *
 * A variable is unbound, or bound to a type, which may be another variable. [unify] makes two types equal by
 * binding variables, and never changes a type that has none. Every binding is on a trail, so [snapshot] and
 * [rollbackTo] undo them, which is how the solver tries a candidate ([probe]).
 *
 * Like the compiler's unifier (`compiler/types/src/inference/unknowns.rt`), it ignores lifetimes and levels,
 * treats [Ty.Unknown] as equal to anything, and has three kinds of variable: one for an integer literal admits
 * only integers and defaults to `i32`, one for a float literal admits only floats and defaults to `f64`
 * (`Inference::default_numbers`).
 *
 * It does not normalize: an associated type is equal only to the same one at arguments that unify. The caller
 * replaces projections first (`TraitSolver.normalize`).
 *
 * Not thread safe. One inference of one body owns it.
 */
class InferenceTable {
    private val vars = ArrayList<Ty.Infer>()
    private val values = ArrayList<Ty?>()

    /** The variables that were bound, in order. Undoing a suffix of it restores an earlier state. */
    private var trail = IntArray(64)
    private var trailSize = 0

    /** A state to go back to. Variables made since stay allocated, so a stale one can never alias a new one. */
    class Snapshot internal constructor(internal val trailSize: Int, internal val varCount: Int)

    val varCount: Int get() = vars.size

    /** How many bindings are in force. Outside a probe it only grows, so it tells whether anything was learned. */
    val bindingCount: Int get() = trailSize

    fun newVar(kind: InferKind = InferKind.GENERAL): Ty.Infer {
        val variable = Ty.Infer(vars.size, kind)
        vars.add(variable)
        values.add(null)
        return variable
    }

    /** A fresh variable for each parameter, in order. */
    fun freshArgs(generics: Generics): List<Ty> =
        if (generics.params.isEmpty()) emptyList() else List(generics.params.size) { newVar() }

    fun snapshot(): Snapshot = Snapshot(trailSize, vars.size)

    fun rollbackTo(snapshot: Snapshot) {
        undoTo(snapshot.trailSize)
    }

    /** Runs [action] and then undoes every binding that it made. What it returns must not mention a variable made inside. */
    inline fun <T> probe(action: () -> T): T {
        val snapshot = snapshot()
        try {
            return action()
        } finally {
            rollbackTo(snapshot)
        }
    }

    /** Runs [action], and undoes its bindings unless it returns true. */
    inline fun commitIf(action: () -> Boolean): Boolean {
        val snapshot = snapshot()
        var done = false
        try {
            done = action()
            return done
        } finally {
            if (!done) rollbackTo(snapshot)
        }
    }

    /**
     * What the bindings since [snapshot] did to the variables that existed before it: nothing, gave a number
     * its type, or decided a general variable. The solver ranks an impl's fit by this (`Fit` in
     * `compiler/traits/src/matching.rt`).
     */
    fun boundSince(snapshot: Snapshot): Bound {
        var result = Bound.NOTHING
        for (i in snapshot.trailSize until trailSize) {
            val id = trail[i]
            if (id >= snapshot.varCount) continue
            if (vars[id].kind == InferKind.GENERAL) return Bound.GENERAL
            // An integer variable that is bound to a newer integer variable has learned nothing.
            if (shallowResolve(vars[id]) !is Ty.Infer) result = Bound.NUMBERS
        }
        return result
    }

    enum class Bound { NOTHING, NUMBERS, GENERAL }

    /** Follows the variable to what it is bound to, without looking inside that. */
    fun shallowResolve(ty: Ty): Ty {
        var current = ty
        while (current is Ty.Infer) {
            current = values.getOrNull(current.id) ?: return current
        }
        return current
    }

    /**
     * The type with every bound variable replaced, at any depth. Unbound ones stay.
     *
     * Variables share what they are bound to, so a type can be small in the table and huge when written out:
     * `T1 = (T2, T2)`, `T2 = (T3, T3)` and so on doubles with each step. Writing out stops after
     * [MAX_EXPANSIONS] variables, and what is left is [Ty.Unknown].
     */
    fun resolve(ty: Ty): Ty = if (ty.hasInfer) budgeted { resolver.fold(ty) } else ty

    fun resolve(traitRef: TraitRef): TraitRef = budgeted { traitRef.fold(resolver) }

    fun resolve(predicate: Predicate): Predicate = budgeted { predicate.fold(resolver) }

    private var expansionsLeft = MAX_EXPANSIONS

    private inline fun <T> budgeted(action: () -> T): T {
        expansionsLeft = MAX_EXPANSIONS
        return action()
    }

    /**
     * The same, for the end of inference: a number that nothing decided is `i32` or `f64`, and any other
     * unbound variable is [Ty.Unknown].
     */
    fun resolveCompletely(ty: Ty): Ty = if (ty.hasInfer) budgeted { finalResolver.fold(ty) } else ty

    fun isUnbound(ty: Ty): Boolean = shallowResolve(ty) is Ty.Infer

    /** Whether the type still has an unbound variable in it. A type too large to look through is taken to have one. */
    fun hasUnbound(ty: Ty): Boolean = ty.hasInfer && budgeted { unboundIn(ty) }

    private fun unboundIn(ty: Ty): Boolean = ty.hasInfer && ty.any { it is Ty.Infer && containsUnbound(it) }

    private fun containsUnbound(variable: Ty.Infer): Boolean {
        val bound = shallowResolve(variable)
        return bound is Ty.Infer || --expansionsLeft < 0 || unboundIn(bound)
    }

    /** Binds each unbound integer variable to `i32` and each float variable to `f64`. Returns whether any was bound. */
    fun defaultNumbers(): Boolean {
        var changed = false
        for (id in vars.indices) {
            if (values[id] != null) continue
            when (vars[id].kind) {
                InferKind.INTEGER -> bind(id, Ty.Int(IntKind.I32))
                InferKind.FLOAT -> bind(id, Ty.Float(FloatKind.F64))
                InferKind.GENERAL -> continue
            }
            changed = true
        }
        return changed
    }

    /**
     * Makes two types equal, or changes nothing and returns false.
     *
     * [Ty.Unknown] is equal to anything and binds nothing, so that an error in one place neither fails nor
     * decides another.
     */
    fun unify(a: Ty, b: Ty): Boolean {
        if (a === b) return true
        val mark = trailSize
        if (unifyAt(a, b, 0)) return true
        undoTo(mark)
        return false
    }

    fun unify(a: List<Ty>, b: List<Ty>): Boolean {
        if (a.size != b.size) return false
        val mark = trailSize
        if (unifyAll(a, b, 0)) return true
        undoTo(mark)
        return false
    }

    /** Whether [unify] would succeed. Nothing is bound. */
    fun canUnify(a: Ty, b: Ty): Boolean {
        if (a === b) return true
        val mark = trailSize
        val result = unifyAt(a, b, 0)
        undoTo(mark)
        return result
    }

    private fun unifyAll(a: List<Ty>, b: List<Ty>, depth: Int): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) if (!unifyAt(a[i], b[i], depth)) return false
        return true
    }

    private fun unifyAt(left: Ty, right: Ty, depth: Int): Boolean {
        if (left === right) return true
        val a = shallowResolve(left)
        val b = shallowResolve(right)
        if (a === b) return true
        if (a is Ty.Unknown || b is Ty.Unknown) return true
        if (a is Ty.Infer) return unifyVar(a, b)
        if (b is Ty.Infer) return unifyVar(b, a)
        // A type that nests this deeply is a runaway, and failing is the answer that decides nothing.
        if (depth > MAX_DEPTH) return false
        val next = depth + 1
        return when (a) {
            is Ty.Int -> b is Ty.Int && a.kind == b.kind
            is Ty.Float -> b is Ty.Float && a.kind == b.kind
            is Ty.ConstValue -> b is Ty.ConstValue && a.value == b.value
            is Ty.Param -> b is Ty.Param && a.def == b.def
            is Ty.Tuple -> b is Ty.Tuple && unifyAll(a.elements, b.elements, next)
            is Ty.Adt -> b is Ty.Adt && a.def == b.def && unifyAll(a.args, b.args, next)
            is Ty.Ref -> b is Ty.Ref && a.access == b.access && unifyAt(a.pointee, b.pointee, next)
            is Ty.RawPtr -> b is Ty.RawPtr && a.isMutable == b.isMutable && unifyAt(a.pointee, b.pointee, next)
            is Ty.Array -> b is Ty.Array && unifyAt(a.element, b.element, next) && unifyAt(a.len, b.len, next)
            is Ty.FnPtr -> b is Ty.FnPtr && a.isUnsafe == b.isUnsafe && unifyAll(a.params, b.params, next) &&
                unifyAt(a.ret, b.ret, next)
            is Ty.FnDef -> b is Ty.FnDef && a.def == b.def && unifyAll(a.args, b.args, next)
            is Ty.Closure -> b is Ty.Closure && a.def == b.def && unifyAll(a.params, b.params, next) &&
                unifyAt(a.ret, b.ret, next)
            is Ty.AsyncBlock -> b is Ty.AsyncBlock && a.def == b.def && unifyAt(a.output, b.output, next)
            is Ty.Projection -> b is Ty.Projection && a.assoc == b.assoc && unifyAll(a.args, b.args, next)
            is Ty.Opaque -> b is Ty.Opaque && a.def == b.def && unifyAll(a.args, b.args, next)
            is Ty.Dyn -> b is Ty.Dyn && unifyDyn(a, b, next)
            // Each of these is one object, so two of them were equal above.
            is Ty.Never, is Ty.Bool, is Ty.Char, is Ty.Unknown, is Ty.Infer -> false
        }
    }

    /** Bounds are compared in order, which is how the lowering lists them: the traits, and then the markers. */
    private fun unifyDyn(a: Ty.Dyn, b: Ty.Dyn, depth: Int): Boolean {
        if (a.bounds.size != b.bounds.size) return false
        for (i in a.bounds.indices) {
            val x = a.bounds[i]
            val y = b.bounds[i]
            if (x.trait != y.trait || !unifyAll(x.args, y.args, depth)) return false
            if (x.bindings.size != y.bindings.size) return false
            for (binding in x.bindings) {
                val other = y.bindings.firstOrNull { it.assoc == binding.assoc } ?: return false
                if (!unifyAll(binding.args, other.args, depth) || !unifyAt(binding.ty, other.ty, depth)) return false
            }
        }
        return true
    }

    /** [variable] is unbound, and [ty] is resolved at its head and is not the same variable. */
    private fun unifyVar(variable: Ty.Infer, ty: Ty): Boolean {
        if (ty is Ty.Infer) {
            // The general one takes the other's kind. Of two alike, the newer points to the older, so that a
            // variable made for a candidate never decides one of the goal's.
            return when {
                variable.kind == ty.kind -> {
                    if (variable.id > ty.id) bind(variable.id, ty) else bind(ty.id, variable)
                    true
                }
                variable.kind == InferKind.GENERAL -> bind(variable.id, ty).let { true }
                ty.kind == InferKind.GENERAL -> bind(ty.id, variable).let { true }
                else -> false
            }
        }
        val admits = when (variable.kind) {
            InferKind.GENERAL -> true
            InferKind.INTEGER -> ty is Ty.Int
            InferKind.FLOAT -> ty is Ty.Float
        }
        if (!admits || occurs(variable.id, ty)) return false
        bind(variable.id, ty)
        return true
    }

    /**
     * Whether binding the variable to [ty] would make a type that contains itself. A type too large to look
     * through is taken to contain it, so the binding is refused and the types stop growing.
     */
    private fun occurs(id: Int, ty: Ty): Boolean = ty.hasInfer && budgeted { occursIn(id, ty) }

    private fun occursIn(id: Int, ty: Ty): Boolean {
        if (!ty.hasInfer) return false
        return ty.any { part ->
            part is Ty.Infer && (part.id == id || values[part.id]?.let { --expansionsLeft < 0 || occursIn(id, it) } == true)
        }
    }

    private fun bind(id: Int, ty: Ty) {
        values[id] = ty
        if (trailSize == trail.size) trail = trail.copyOf(trail.size * 2)
        trail[trailSize++] = id
    }

    private fun undoTo(mark: Int) {
        while (trailSize > mark) values[trail[--trailSize]] = null
    }

    private val resolver = object : TyFolder() {
        override fun fold(ty: Ty): Ty = when {
            !ty.hasInfer -> ty
            ty is Ty.Infer -> {
                val bound = shallowResolve(ty)
                if (bound is Ty.Infer) bound else if (--expansionsLeft < 0) Ty.Unknown else fold(bound)
            }
            else -> ty.superFold(this)
        }
    }

    private val finalResolver = object : TyFolder() {
        override fun fold(ty: Ty): Ty = when {
            !ty.hasInfer -> ty
            ty is Ty.Infer -> when (val bound = shallowResolve(ty)) {
                is Ty.Infer -> when (bound.kind) {
                    InferKind.INTEGER -> Ty.I32
                    InferKind.FLOAT -> Ty.F64
                    InferKind.GENERAL -> Ty.Unknown
                }
                else -> if (--expansionsLeft < 0) Ty.Unknown else fold(bound)
            }
            else -> ty.superFold(this)
        }
    }

    private companion object {
        const val MAX_DEPTH = 200

        /** How many bound variables one question about a type writes out before it gives up. */
        const val MAX_EXPANSIONS = 20_000
    }
}
