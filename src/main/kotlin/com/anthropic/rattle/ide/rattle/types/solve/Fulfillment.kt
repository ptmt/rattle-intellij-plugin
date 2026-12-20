package com.anthropic.rattle.ide.rattle.types.solve

import com.anthropic.rattle.ide.rattle.types.Predicate
import com.anthropic.rattle.ide.rattle.types.TraitRef
import com.anthropic.rattle.ide.rattle.types.Ty

/**
 * A goal that inference has raised, and how it ended.
 *
 * [cause] is whatever the caller wants back with the outcome, such as the call expression, so that the IDE
 * can go from it to the chosen impl ([source]) or put an error on it.
 */
class Obligation internal constructor(val predicate: Predicate, val cause: Any?, internal val depth: Int) {
    /** What shows the goal, once it is solved. */
    var source: ImplSource? = null
        internal set

    var state: State = State.PENDING
        internal set

    /** How many bindings the table had when the goal was last found stuck. It is not tried again before more. */
    internal var stuckAt: Int = -1

    enum class State { PENDING, SOLVED, FAILED }
}

/**
 * The goals of one body, solved to a fixpoint.
 *
 * Inference registers a goal for each bound that a call, an operator or a coercion needs, and calls [solve]
 * between steps. A goal that depends on an unknown type stays pending rather than picking an impl, and is
 * tried again once something has been bound. [solveWithDeduction] also fits each stuck bound to the only
 * impl that could meet it, which is what the compiler does when nothing else moves (`deduce_each` in
 * `compiler/typeck/src/checker/goals/solving.rt`). [finish] is the end of a body: numbers get their
 * defaults, and what is still pending then needs an annotation.
 */
class Fulfillment(private val solver: TraitSolver) {
    private val pending = ArrayList<Obligation>()
    private val failed = ArrayList<Obligation>()
    private var registered = 0

    /** The goals that are not decided yet. */
    val pendingObligations: List<Obligation> get() = pending

    /** The goals that cannot hold. One about an unknown type is never here. */
    val errors: List<Obligation> get() = failed

    fun register(predicate: Predicate, cause: Any? = null): Obligation = add(predicate, cause, 0)

    fun registerAll(predicates: List<Predicate>, cause: Any? = null) {
        for (predicate in predicates) add(predicate, cause, 0)
    }

    private fun add(written: Predicate, cause: Any?, depth: Int): Obligation {
        val predicate = if (depth < TraitSolver.MAX_DEPTH) normalize(written, cause, depth) else written
        val obligation = Obligation(predicate, cause, depth)
        // A body that raises this many goals is a runaway, and the rest decide nothing.
        if (registered++ < MAX_OBLIGATIONS) pending.add(obligation)
        return obligation
    }

    /**
     * A goal is kept with its associated types replaced, so that what waits is about types and variables
     * only: deduction and a closure's expectations read the pending goals as they are. An associated type
     * that can't be found yet becomes a variable, with a goal of its own.
     */
    private fun normalize(predicate: Predicate, cause: Any?, depth: Int): Predicate {
        val hasProjection = when (predicate) {
            is Predicate.Trait -> predicate.traitRef.flags and Ty.HAS_PROJECTION != 0
            is Predicate.Projection -> predicate.ty.hasProjection || predicate.projection.args.any { it.hasProjection }
        }
        if (!hasProjection) return predicate
        val raised = ArrayList<Predicate>(0)
        val result = when (predicate) {
            is Predicate.Trait -> Predicate.Trait(
                TraitRef(predicate.traitRef.trait, predicate.traitRef.args.map { solver.normalize(it, raised) })
            )
            is Predicate.Projection -> Predicate.Projection(
                Ty.Projection(predicate.projection.assoc, predicate.projection.args.map { solver.normalize(it, raised) }),
                solver.normalize(predicate.ty, raised),
            )
        }
        for (goal in raised) add(goal, cause, depth + 1)
        return result
    }

    /** Solves what can be solved now. Returns whether any goal was decided. */
    fun solve(): Boolean {
        var progress = false
        var rounds = 0
        while (rounds++ < MAX_ROUNDS) {
            var moved = false
            var index = 0
            // Goals that a selection leads to are added at the end, and are tried in the same round.
            while (index < pending.size) {
                val obligation = pending[index]
                val bindings = solver.table.snapshot()
                if (obligation.stuckAt == solver.table.bindingCount) {
                    index++
                    continue
                }
                when (val selected = solver.select(obligation.predicate)) {
                    is SelectResult.Selected -> {
                        obligation.state = Obligation.State.SOLVED
                        obligation.source = selected.source
                        pending.removeAt(index)
                        if (obligation.depth < TraitSolver.MAX_DEPTH) {
                            for (nested in selected.nested) add(nested, obligation.cause, obligation.depth + 1)
                        }
                        moved = true
                    }
                    SelectResult.Failed -> {
                        solver.table.rollbackTo(bindings)
                        obligation.state = Obligation.State.FAILED
                        pending.removeAt(index)
                        failed.add(obligation)
                        moved = true
                    }
                    SelectResult.Ambiguous -> {
                        solver.table.rollbackTo(bindings)
                        obligation.stuckAt = solver.table.bindingCount
                        index++
                    }
                }
            }
            if (!moved) break
            progress = true
        }
        return progress
    }

    /** [solve], and then deduction for the bounds that are stuck, until neither moves. */
    fun solveWithDeduction(): Boolean {
        var progress = solve()
        var rounds = 0
        while (rounds++ < MAX_ROUNDS) {
            var learned = false
            for (obligation in pending.toList()) {
                val predicate = obligation.predicate
                if (predicate is Predicate.Trait && solver.deduce(predicate.traitRef)) learned = true
            }
            if (!learned) break
            progress = true
            solve()
        }
        return progress
    }

    /**
     * The end of a body: solves with deduction, gives each number that nothing decided its default, and solves
     * again, since an impl may only have waited for the number.
     */
    fun finish() {
        solveWithDeduction()
        if (solver.table.defaultNumbers()) solveWithDeduction()
    }

    private companion object {
        const val MAX_ROUNDS = 64
        const val MAX_OBLIGATIONS = 20_000
    }
}
