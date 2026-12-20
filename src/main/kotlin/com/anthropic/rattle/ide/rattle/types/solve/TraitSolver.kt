package com.anthropic.rattle.ide.rattle.types.solve

import com.anthropic.rattle.ide.rattle.types.Access
import com.anthropic.rattle.ide.rattle.types.AssocTypeDef
import com.anthropic.rattle.ide.rattle.types.FnDef
import com.anthropic.rattle.ide.rattle.types.FormKind
import com.anthropic.rattle.ide.rattle.types.ImplData
import com.anthropic.rattle.ide.rattle.types.ImplDef
import com.anthropic.rattle.ide.rattle.types.InferKind
import com.anthropic.rattle.ide.rattle.types.LangItem
import com.anthropic.rattle.ide.rattle.types.Predicate
import com.anthropic.rattle.ide.rattle.types.Substitution
import com.anthropic.rattle.ide.rattle.types.TraitBound
import com.anthropic.rattle.ide.rattle.types.TraitDef
import com.anthropic.rattle.ide.rattle.types.TraitRef
import com.anthropic.rattle.ide.rattle.types.Ty
import com.anthropic.rattle.ide.rattle.types.TyFingerprint
import com.anthropic.rattle.ide.rattle.types.TyFolder
import com.anthropic.rattle.ide.rattle.types.TypeDatabase
import com.anthropic.rattle.ide.rattle.types.any
import com.anthropic.rattle.ide.rattle.types.callableSignature
import com.anthropic.rattle.ide.rattle.types.depth
import com.anthropic.rattle.ide.rattle.types.infer.InferenceTable
import com.anthropic.rattle.ide.rattle.types.infer.InferenceTable.Bound
import com.anthropic.rattle.ide.rattle.types.superFold

/** What shows that a bound holds. The IDE goes from a trait's method to the chosen impl's through it. */
sealed class ImplSource {
    /** An impl, with the types that its parameters have here. */
    data class Impl(val impl: ImplDef, val args: List<Ty>) : ImplSource()

    /** A bound that may be assumed, or a supertrait of one. */
    data class Assumed(val traitRef: TraitRef, val origin: AssumedOrigin) : ImplSource()

    /** A rule of the language, such as a closure's `Fn` or a tuple's `Copy`. */
    data class Builtin(val trait: TraitDef) : ImplSource()

    /** The bound mentions a type that an error hid, so it is taken to hold and is never reported. */
    data object Error : ImplSource()
}

enum class AssumedOrigin {
    /** A bound or a `where` clause of the item. */
    ENV,

    /** One of the traits that a `dyn` lists. */
    DYN,

    /** What a returned `impl Trait` promises. */
    OPAQUE,

    /** A bound that a trait declares of its associated type, as in `type Item: Display`. */
    ASSOC_BOUND,
}

sealed class SelectResult {
    /** The goal holds if each of [nested] does. Any unification that choosing [source] took has been done. */
    class Selected(val source: ImplSource, val nested: List<Predicate>) : SelectResult()

    /** It depends on an inference variable, or the search reached a limit. Nothing was bound. */
    data object Ambiguous : SelectResult()

    data object Failed : SelectResult()
}

enum class Certainty { YES, MAYBE, NO }

/**
 * Finds the impl or the assumption behind a bound, and the value of an associated type.
 *
 * It follows the compiler's solver (`compiler/traits/src/solver.rt` and `solver/by_impl.rt`) in what it
 * chooses, though not in how it is built. For `Self: Trait<Args>`, in order:
 *
 * 1. **An assumption**: a bound in scope or a supertrait of one, a trait that a `dyn` lists, what a returned
 *    `impl Trait` promises, a bound that a trait declares of an associated type. One that fits as it stands is
 *    taken. One that would have to decide a variable is taken only if it is the sole one and no impl could fit.
 * 2. **A named impl that the module imports.** Named impls are never searched for otherwise.
 * 3. **A default impl.** An impl whose header fits without deciding any variable of the goal is chosen. If
 *    several headers could fit, each is *screened*: one whose own bounds fail is ruled out, and exactly one has
 *    to be left (`solver/rivals.rt`). An impl that would have to decide a general variable is never chosen
 *    here, so the goal stays ambiguous until [deduce] or more inference.
 * 4. **A rule of the language** (`compiler/traits/src/built_in.rt`).
 * 5. **A fallback**: one of core's blanket impls that serve only a type with no other impl, such as
 *    `impl<T: Copy> Clone for T` (`fallbacks` in `compiler/traits/src/impls.rt`).
 *
 * A bound can't justify itself: a goal that comes back to itself fails (`Stepped::InCircle`).
 *
 * Termination: every search is bounded by [MAX_DEPTH] nested goals, by the size of the types it meets and by
 * [FUEL] selections for each call from outside. Past a bound the answer is "ambiguous", never a guess.
 *
 * What is cached: the outcome of [evaluate] for a goal with no inference variable, for the life of the solver.
 * That is sound because [env] is fixed and the database's answers are stable while one body is inferred.
 * Make a new solver when the program changes.
 *
 * Rattle rules that are not modelled: a type does not *hold* an impl here, so `Set<ByX>` and `Set<Point>` are
 * one type and the checks against mixing a named impl with a default are not made; `Send`, `Sync` and `Unpin`
 * of a struct are taken from its arguments instead of the conditions that its crate infers.
 */
class TraitSolver(val db: TypeDatabase, val table: InferenceTable, val env: ParamEnv) {
    /**
     * Called now and then while a search runs. The IDE passes `ProgressManager::checkCanceled`, whose
     * exception leaves the table as it is, so the inference that was cancelled has to be thrown away.
     */
    var checkCanceled: () -> Unit = {}

    private var fuel = 0
    private var entries = 0
    private val stack = ArrayList<Predicate>()
    private var circles = 0
    private val evaluated = HashMap<Predicate, Certainty>()
    private val localAssumptions = HashMap<Ty, Elaborated>()

    // ---- entry points -----------------------------------------------------------------------------------

    /**
     * One step for one goal: chooses what shows it, unifies as far as that choice is certain, and gives the
     * goals that it leads to. [Fulfillment] calls this until nothing moves.
     */
    fun select(goal: Predicate): SelectResult = entry { selectAt(goal, 0) }

    /** Whether the goal holds with all that it leads to. Nothing stays bound. */
    fun evaluate(goal: Predicate): Certainty = entry { table.probe { evaluateAt(goal, 0) } }

    /**
     * Whether the type implements the trait for some arguments, which is what method lookup asks
     * (`Solver::probe` in `compiler/traits/src/probing.rt`). Nothing stays bound.
     */
    fun implements(ty: Ty, trait: TraitDef): Certainty = entry {
        table.probe { evaluateAt(Predicate.Trait(traitRefWithFreshArgs(trait, ty)), 0) }
    }

    /** `ty: Trait<_, _>`, with a fresh variable for each of the trait's parameters after `Self`. */
    fun traitRefWithFreshArgs(trait: TraitDef, ty: Ty): TraitRef {
        val arity = db.generics(trait).params.size
        return TraitRef(trait, List(maxOf(arity, 1)) { if (it == 0) ty else table.newVar() })
    }

    /**
     * The impl or assumption behind the bound, if that is certain now, or if just one impl could meet it
     * ([deduce]). Nothing stays bound.
     */
    fun sourceOf(traitRef: TraitRef): ImplSource? = entry {
        table.probe {
            var selected = selectAt(Predicate.Trait(traitRef), 0)
            if (selected == SelectResult.Ambiguous && deduceAt(traitRef)) selected = selectAt(Predicate.Trait(traitRef), 0)
            (selected as? SelectResult.Selected)?.let { resolveSource(it.source) }
        }
    }

    /**
     * The method that a call of a trait's method runs for this `Self`: the impl's own, or the trait's if the
     * impl inherits it or only a bound is known.
     */
    fun implMethod(traitRef: TraitRef, name: String): FnDef? {
        val source = sourceOf(traitRef)
        val own = (source as? ImplSource.Impl)?.let { db.implData(it.impl).methods[name] }
        return own ?: db.traitData(traitRef.trait).methods[name]
    }

    /**
     * Replaces each associated type in [ty] by its value, at any depth.
     *
     * One that only a bound gives stays as it is, a rigid type. One that waits for an inference variable
     * becomes a fresh variable, and the goal that will decide it is added to [obligations], with the goals
     * that the chosen impls lead to. One whose trait the type does not implement becomes [Ty.Unknown].
     */
    fun normalize(ty: Ty, obligations: MutableList<Predicate>): Ty = entry { normalizeAt(ty, obligations, 0) }

    /** The associated type `name` of a trait that the compiler knows, as a projection from these arguments. */
    fun langProjection(trait: LangItem, name: String, args: List<Ty>): Ty.Projection? {
        val def = db.langItem(trait) as? TraitDef ?: return null
        val assoc = db.traitData(def).assocTypes[name] ?: return null
        return Ty.Projection(assoc, args)
    }

    /**
     * Fits a stuck bound to the only impl or the only assumption that could meet it, as an annotation would
     * (`Solver::deduce` in `compiler/traits/src/solver/deducing.rt`). Returns whether that bound a variable.
     *
     * It declines where there is more than one way: an assumption and an impl that could both fit, a trait
     * with a rule of the language, a `&_` or a `Box<_>` whose target could yet be a slice or a `dyn`.
     */
    fun deduce(goal: TraitRef): Boolean = entry { deduceAt(goal) }

    /**
     * Fits a bound to the only assumption that could meet it, whatever impls there are
     * (`Solver::follow_assumption`). This is the exception that the language makes for `value.method()` and
     * `T::function` on a type parameter, so call it only for those.
     */
    fun followAssumption(goal: TraitRef): Boolean = entry {
        val self = table.shallowResolve(goal.selfTy)
        if (self is Ty.Infer) return@entry false
        val fitting = fittingAssumptions(goal, self)
        val only = fitting.singleOrNull() ?: return@entry false
        only.args.any { it.hasParam } && table.unify(only.args, goal.args)
    }

    // ---- limits -------------------------------------------------------------------------------------------

    private inline fun <T> entry(action: () -> T): T {
        if (entries == 0) fuel = FUEL
        entries++
        try {
            return action()
        } finally {
            entries--
        }
    }

    private fun spend(): Boolean {
        if (fuel <= 0) return false
        if (fuel-- and 63 == 0) checkCanceled()
        return true
    }

    // ---- selection ----------------------------------------------------------------------------------------

    private fun selectAt(goal: Predicate, depth: Int): SelectResult = when (goal) {
        is Predicate.Trait -> selectTrait(goal.traitRef, depth)
        is Predicate.Projection -> selectProjection(goal, depth)
    }

    private fun selectProjection(goal: Predicate.Projection, depth: Int): SelectResult {
        val nested = ArrayList<Predicate>()
        val expected = normalizeAt(goal.ty, nested, depth)
        return when (val found = normalizeProjection(goal.projection, depth)) {
            is Normalized.Value -> {
                nested.addAll(found.nested)
                val value = normalizeAt(found.ty, nested, depth + 1)
                if (table.unify(value, expected)) SelectResult.Selected(found.source, nested) else SelectResult.Failed
            }
            is Normalized.Rigid -> {
                if (table.unify(found.projection, expected)) SelectResult.Selected(found.source, nested)
                else SelectResult.Failed
            }
            Normalized.Ambiguous -> SelectResult.Ambiguous
            // The type lacks the trait, which the goal for the trait itself reports. Saying it again
            // here would give two errors for one mistake.
            Normalized.Error -> SelectResult.Selected(ImplSource.Error, nested)
        }
    }

    private fun errorOrFailed(hasUnknown: Boolean): SelectResult =
        if (hasUnknown) SelectResult.Selected(ImplSource.Error, emptyList()) else SelectResult.Failed

    private fun selectTrait(written: TraitRef, depth: Int): SelectResult {
        if (!spend() || depth > MAX_DEPTH) return SelectResult.Ambiguous
        val nested = ArrayList<Predicate>(0)
        var goal = if (written.flags and Ty.HAS_INFER != 0) table.resolve(written) else written
        if (goal.flags and Ty.HAS_PROJECTION != 0) {
            goal = TraitRef(goal.trait, goal.args.map { normalizeAt(it, nested, depth) })
        }
        val self = table.shallowResolve(goal.selfTy)
        if (self is Ty.Unknown) return SelectResult.Selected(ImplSource.Error, emptyList())
        if (self is Ty.Infer && self.kind == InferKind.GENERAL) return SelectResult.Ambiguous
        if (isTooLarge(goal)) return SelectResult.Ambiguous

        selectAssumed(goal, self)?.let { return withNested(it, nested) }
        if (mayHaveImpl(goal.trait, self)) {
            selectImported(goal, depth)?.let { return withNested(it, nested) }
            selectDefault(goal, self, depth)?.let { return withNested(it, nested) }
        }
        selectBuiltin(goal, self)?.let { return withNested(it, nested) }
        selectFallback(goal, depth)?.let { return withNested(it, nested) }
        return errorOrFailed(table.resolve(goal).flags and Ty.HAS_UNKNOWN != 0)
    }

    private fun withNested(result: SelectResult, nested: List<Predicate>): SelectResult =
        if (nested.isEmpty() || result !is SelectResult.Selected) result
        else SelectResult.Selected(result.source, nested + result.nested)

    private fun isTooLarge(goal: TraitRef): Boolean = goal.args.any { it.depth(MAX_TYPE_DEPTH + 1) > MAX_TYPE_DEPTH }

    private fun isTooLarge(goal: Predicate): Boolean = when (goal) {
        is Predicate.Trait -> isTooLarge(goal.traitRef)
        is Predicate.Projection -> goal.projection.depth(MAX_TYPE_DEPTH + 1) > MAX_TYPE_DEPTH ||
            goal.ty.depth(MAX_TYPE_DEPTH + 1) > MAX_TYPE_DEPTH
    }

    /**
     * Whether a crate may write an impl of the trait for a type with this head (`may_have_impl` in
     * `compiler/traits/src/built_in.rt`). A trait with a rule of the language has impls only for structs and
     * enums, and the call traits for references too, so a blanket impl such as `impl<T: Copy> Drop for T`
     * is not asked about a tuple or a reference.
     */
    private fun mayHaveImpl(trait: TraitDef, self: Ty): Boolean = when (db.langItemOf(trait)) {
        LangItem.DYN_DROP, LangItem.FN_PTR, LangItem.UNCONDITIONAL -> false
        LangItem.FN, LangItem.FN_MUT, LangItem.FN_ONCE, LangItem.FUTURE -> self is Ty.Adt || self is Ty.Ref || self is Ty.Opaque
        LangItem.COPY, LangItem.DROP, LangItem.SEND, LangItem.SYNC, LangItem.UNPIN -> self is Ty.Adt || self is Ty.Opaque
        else -> true
    }

    // ---- assumptions --------------------------------------------------------------------------------------

    /** What may be assumed of a type by what it is: a `dyn`'s traits, an `impl Trait`'s, an associated type's bounds. */
    private fun assumptionsOf(self: Ty): Elaborated? {
        if (self !is Ty.Dyn && self !is Ty.Opaque && self !is Ty.Projection) return null
        val key = if (self.hasInfer) table.resolve(self) else self
        if (!key.hasInfer) localAssumptions[key]?.let { return it }
        val roots: List<Predicate> = when (key) {
            is Ty.Dyn -> key.bounds.flatMap { predicatesOf(it, key) + twinPredicates(it, key) }
            is Ty.Opaque -> {
                val subst = Substitution.of(db.generics(key.def), key.args)
                db.opaqueData(key.def).bounds.flatMap { predicatesOf(subst.apply(it), key) }
            }
            is Ty.Projection -> {
                val subst = Substitution.of(db.generics(key.assoc), key.args)
                db.assocTypeData(key.assoc).bounds.map { subst.apply(it) }
            }
            else -> return null
        }
        val elaborated = elaborate(db, roots)
        if (!key.hasInfer) localAssumptions[key] = elaborated
        return elaborated
    }

    private fun predicatesOf(bound: TraitBound, self: Ty): List<Predicate> {
        val traitRef = bound.traitRef(self)
        if (bound.bindings.isEmpty()) return listOf(Predicate.Trait(traitRef))
        val result = ArrayList<Predicate>(bound.bindings.size + 1)
        result.add(Predicate.Trait(traitRef))
        for (binding in bound.bindings) {
            result.add(Predicate.Projection(Ty.Projection(binding.assoc, traitRef.args + binding.args), binding.ty))
        }
        return result
    }

    /**
     * A `dyn` implements the twin of each library trait that it lists, with the same associated types
     * ([TypeDatabase.twinOf]). The impl is derived by the compiler, so here it is an assumption.
     */
    private fun twinPredicates(bound: TraitBound, self: Ty): List<Predicate> {
        val twin = db.twinOf(bound.trait) ?: return emptyList()
        val traitRef = TraitRef(twin, listOf(self) + bound.args)
        val result = ArrayList<Predicate>(bound.bindings.size + 1)
        result.add(Predicate.Trait(traitRef))
        val types = db.traitData(twin).assocTypes
        for (binding in bound.bindings) {
            val assoc = types[db.assocTypeData(binding.assoc).name] ?: continue
            result.add(Predicate.Projection(Ty.Projection(assoc, traitRef.args + binding.args), binding.ty))
        }
        return result
    }

    private fun originOf(self: Ty): AssumedOrigin = when (self) {
        is Ty.Dyn -> AssumedOrigin.DYN
        is Ty.Opaque -> AssumedOrigin.OPAQUE
        else -> AssumedOrigin.ASSOC_BOUND
    }

    private fun selectAssumed(goal: TraitRef, self: Ty): SelectResult? {
        val own = assumptionsOf(self)
        var fitting: TraitRef? = null
        var fittingOrigin = AssumedOrigin.ENV
        var count = 0
        for (round in 0..1) {
            val candidates = if (round == 0) env.traitsOf(goal.trait) else own?.traits ?: break
            val origin = if (round == 0) AssumedOrigin.ENV else originOf(self)
            for (assumed in candidates) {
                if (assumed.trait != goal.trait) continue
                val snapshot = table.snapshot()
                if (!table.unify(assumed.args, goal.args)) continue
                if (table.boundSince(snapshot) == Bound.NOTHING) {
                    return SelectResult.Selected(ImplSource.Assumed(assumed, origin), emptyList())
                }
                table.rollbackTo(snapshot)
                // Two that say the same of the goal, as a bound and a repeat of it by a supertrait, are one.
                if (fitting == assumed) continue
                count++
                if (fitting == null) {
                    fitting = assumed
                    fittingOrigin = origin
                }
            }
        }
        if (fitting == null) return null
        // A sole assumption decides the trait's other arguments, unless an impl could fit
        // (`Declared` in `compiler/traits/src/assumed/declared.rt`).
        if (count > 1 || anyImplMayFit(goal, self)) return SelectResult.Ambiguous
        table.unify(fitting.args, goal.args)
        return SelectResult.Selected(ImplSource.Assumed(fitting, fittingOrigin), emptyList())
    }

    /** The assumptions that the goal could be made to fit. One that repeats another is left out. */
    private fun fittingAssumptions(goal: TraitRef, self: Ty): List<TraitRef> {
        val result = ArrayList<TraitRef>(1)
        val own = assumptionsOf(self)?.traits ?: emptyList()
        for (assumed in env.traitsOf(goal.trait) + own) {
            if (assumed.trait == goal.trait && assumed !in result && table.probe { table.unify(assumed.args, goal.args) }) {
                result.add(assumed)
            }
        }
        return result
    }

    // ---- impls --------------------------------------------------------------------------------------------

    private class Candidate(val impl: ImplDef, val data: ImplData, val fit: Bound)

    /** An impl's header at fresh variables, with a variable for each projection in it and the goal that decides that. */
    private class Header(val args: List<Ty>, val traitRef: TraitRef, val projections: List<Predicate>)

    private fun instantiate(impl: ImplDef, data: ImplData): Header {
        val generics = db.generics(impl)
        val args = table.freshArgs(generics)
        var traitRef = Substitution(generics.params, args).apply(data.traitRef!!)
        if (traitRef.flags and Ty.HAS_PROJECTION == 0) return Header(args, traitRef, emptyList())
        // A projection in a header keeps no impls apart: the header fits if the projection turns out to
        // have the right value (`Fit::IfProjections`).
        val projections = ArrayList<Predicate>()
        val opener = object : TyFolder() {
            override fun fold(ty: Ty): Ty = when {
                !ty.hasProjection -> ty
                ty is Ty.Projection -> table.newVar().also { projections.add(Predicate.Projection(ty, it)) }
                else -> ty.superFold(this)
            }
        }
        traitRef = TraitRef(traitRef.trait, traitRef.args.map(opener::fold))
        return Header(args, traitRef, projections)
    }

    /** The index key for the impls of a type. A rigid type has only blanket impls, so it skips the rest. */
    private fun lookupKey(self: Ty): TyFingerprint? = when (self) {
        is Ty.Param, is Ty.Projection -> TyFingerprint.Unnameable
        else -> TyFingerprint.of(self)
    }

    /** The default impls whose headers the goal fits or could be made to fit. */
    private fun candidates(goal: TraitRef, self: Ty): List<Candidate> {
        val impls = db.implsOfTrait(goal.trait, lookupKey(self))
        if (impls.isEmpty()) return emptyList()
        val result = ArrayList<Candidate>(2)
        for (impl in impls) {
            val data = db.implData(impl)
            if (data.traitRef == null || data.name != null || data.lang in FALLBACK_IMPLS) continue
            // An impl for a type that an error hid would fit every type.
            if (data.selfTy is Ty.Unknown) continue
            val fit = fitOf(impl, data, goal) ?: continue
            result.add(Candidate(impl, data, fit))
        }
        return result
    }

    private fun fitOf(impl: ImplDef, data: ImplData, goal: TraitRef): Bound? {
        if (data.traitRef?.trait != goal.trait) return null
        val snapshot = table.snapshot()
        val header = instantiate(impl, data)
        val fit = if (table.unify(header.traitRef.args, goal.args)) table.boundSince(snapshot) else null
        table.rollbackTo(snapshot)
        return fit
    }

    private fun anyImplMayFit(goal: TraitRef, self: Ty): Boolean {
        for (impl in db.implsOfTrait(goal.trait, lookupKey(self))) {
            val data = db.implData(impl)
            if (data.traitRef == null || data.name != null || data.isNegative) continue
            if (fitOf(impl, data, goal) != null) return true
        }
        return false
    }

    private fun confirm(impl: ImplDef, data: ImplData, goal: TraitRef): SelectResult {
        if (data.isNegative) return SelectResult.Failed
        val header = instantiate(impl, data)
        if (!table.unify(header.traitRef.args, goal.args)) return SelectResult.Failed
        return SelectResult.Selected(ImplSource.Impl(impl, header.args), header.projections + boundsOf(impl, header.args))
    }

    private fun boundsOf(impl: ImplDef, args: List<Ty>): List<Predicate> {
        val generics = db.generics(impl)
        if (generics.predicates.isEmpty()) return emptyList()
        val subst = Substitution(generics.params, args)
        return generics.predicates.map { subst.apply(it) }
    }

    /** Whether the impl's own bounds could hold once its header is made to fit the goal. Nothing stays bound. */
    private fun mayHold(impl: ImplDef, data: ImplData, goal: TraitRef, depth: Int): Boolean = table.probe {
        val header = instantiate(impl, data)
        table.unify(header.traitRef.args, goal.args) &&
            evaluateAll(header.projections + boundsOf(impl, header.args), depth + 1) != Certainty.NO
    }

    private fun selectImported(goal: TraitRef, depth: Int): SelectResult? {
        if (env.importedImpls.isEmpty()) return null
        var found: ImplDef? = null
        for (impl in env.importedImpls) {
            val data = db.implData(impl)
            // An import of an impl for a bare parameter, like `Reversed`, overrides nothing.
            if (data.traitRef?.trait != goal.trait || data.selfTy is Ty.Param) continue
            if (fitOf(impl, data, goal) == null || !mayHold(impl, data, goal, depth)) continue
            // With two imports that fit, the goal is stuck for good (`compiler/traits/src/named.rt`).
            if (found != null) return SelectResult.Ambiguous
            found = impl
        }
        return found?.let { confirm(it, db.implData(it), goal) }
    }

    private fun selectDefault(goal: TraitRef, self: Ty, depth: Int): SelectResult? {
        val all = candidates(goal, self)
        if (all.isEmpty()) return null
        // What a negative impl says is certain only where its header fits as it stands.
        if (all.any { it.data.isNegative && it.fit == Bound.NOTHING }) return SelectResult.Failed
        val positive = if (all.any { it.data.isNegative }) all.filter { !it.data.isNegative } else all
        if (positive.isEmpty()) return null

        val hasExact = positive.any { it.fit == Bound.NOTHING }
        if (hasExact && positive.size == 1) return confirm(positive[0].impl, positive[0].data, goal)

        // Headers that overlap are kept apart by their own bounds, so at most one holds.
        val live = positive.filter { mayHold(it.impl, it.data, goal, depth) }
        if (live.isEmpty()) return null
        val only = live.singleOrNull()
        if (only != null) {
            return when (only.fit) {
                Bound.NOTHING -> confirm(only.impl, only.data, goal)
                // A sole impl may give a number its type, unless core could gain another impl that fits too.
                Bound.NUMBERS -> if (mayHaveOtherImpls(goal, self)) SelectResult.Ambiguous else confirm(only.impl, only.data, goal)
                Bound.GENERAL -> SelectResult.Ambiguous
            }
        }
        // One that fits and has no bounds wins in any order.
        val plain = live.firstOrNull { it.fit == Bound.NOTHING && db.generics(it.impl).predicates.isEmpty() }
        if (plain != null) return confirm(plain.impl, plain.data, goal)
        return SelectResult.Ambiguous
    }

    /**
     * Whether an impl that core may gain could fit too, so that a sole impl mustn't decide a number
     * (`may_have_other_impls` in `compiler/traits/src/solver/by_impl.rt`).
     */
    private fun mayHaveOtherImpls(goal: TraitRef, self: Ty): Boolean = when (val lang = db.langItemOf(goal.trait)) {
        null -> false
        LangItem.INTO, LangItem.TRY_FROM -> true
        // Its fallback boxes any error.
        LangItem.FROM -> self is Ty.Adt && db.langItemOf(self.def) == LangItem.BOX_DYN
        LangItem.INTO_ITERATOR -> (db.langItem(LangItem.ITERATOR) as? TraitDef)?.let {
            table.probe { evaluateAt(Predicate.Trait(TraitRef(it, listOf(self))), 0) } != Certainty.NO
        } ?: false
        else -> mayBeLeftOut(lang, goal)
    }

    /** Whether an impl that core may gain could meet a stuck bound too (`may_lack_impl` in `solver/deducing.rt`). */
    private fun mayLackImpl(goal: TraitRef): Boolean = when (val lang = db.langItemOf(goal.trait)) {
        null -> false
        // A type that is `From` the argument would be `TryFrom` it as well.
        LangItem.TRY_FROM -> {
            val from = db.langItem(LangItem.FROM) as? TraitDef
            val argument = goal.args.getOrNull(1)
            if (from == null || argument == null) true
            else table.probe { evaluateAt(Predicate.Trait(TraitRef(from, listOf(goal.selfTy, argument))), 0) } != Certainty.NO
        }
        else -> mayBeLeftOut(lang, goal)
    }

    /**
     * The operators' impls for numbers that core leaves out, since there would be thousands: those with an
     * operand behind a `&`, and shifts by most types of amount (`compiler/traits/src/operators.rt`).
     */
    private fun mayBeLeftOut(lang: LangItem, goal: TraitRef): Boolean {
        val isLeftBorrowed = isBorrowedNumber(goal.selfTy) ?: return false
        if (lang == LangItem.NEG || lang == LangItem.NOT) return isLeftBorrowed
        val isRightBorrowed = isBorrowedNumber(goal.args.getOrNull(1) ?: return false) ?: return false
        return when (lang) {
            LangItem.SHL, LangItem.SHL_ASSIGN, LangItem.SHR, LangItem.SHR_ASSIGN -> true
            LangItem.ADD, LangItem.ADD_ASSIGN, LangItem.SUB, LangItem.SUB_ASSIGN, LangItem.MUL, LangItem.MUL_ASSIGN,
            LangItem.DIV, LangItem.DIV_ASSIGN, LangItem.REM, LangItem.REM_ASSIGN, LangItem.BIT_AND,
            LangItem.BIT_AND_ASSIGN, LangItem.BIT_OR, LangItem.BIT_OR_ASSIGN, LangItem.BIT_XOR,
            LangItem.BIT_XOR_ASSIGN -> isLeftBorrowed || isRightBorrowed
            else -> false
        }
    }

    /** Null if the type can be neither a number nor a `&` to one. */
    private fun isBorrowedNumber(written: Ty): Boolean? {
        val ty = table.shallowResolve(written)
        val isBorrowed = ty is Ty.Ref && ty.access == Access.SHARED
        val number = if (ty is Ty.Ref && isBorrowed) table.shallowResolve(ty.pointee) else ty
        val isNumber = when (number) {
            is Ty.Bool, is Ty.Char, is Ty.Int, is Ty.Float, is Ty.Infer -> true
            is Ty.Tuple -> number.elements.isEmpty()
            else -> false
        }
        return if (isNumber) isBorrowed else null
    }

    private fun fallbackOf(trait: TraitDef): ImplDef? {
        val lang = FALLBACKS[db.langItemOf(trait) ?: return null] ?: return null
        return db.langItem(lang) as? ImplDef
    }

    /**
     * A fallback is screened: it serves the type only if what it needs could hold, so that a type with
     * neither `Clone` nor `Copy` fails at `Clone`, the bound that was asked for.
     */
    private fun selectFallback(goal: TraitRef, depth: Int): SelectResult? {
        val impl = fallbackOf(goal.trait) ?: return null
        val data = db.implData(impl)
        if (data.traitRef?.trait != goal.trait || fitOf(impl, data, goal) == null) return null
        if (!mayHold(impl, data, goal, depth)) return null
        return confirm(impl, data, goal)
    }

    // ---- rules of the language ----------------------------------------------------------------------------

    private fun builtin(goal: TraitRef, nested: List<Predicate> = emptyList()): SelectResult =
        SelectResult.Selected(ImplSource.Builtin(goal.trait), nested)

    private fun contents(goal: TraitRef, trait: TraitDef, parts: List<Ty>): SelectResult =
        builtin(goal, parts.map { Predicate.Trait(TraitRef(trait, listOf(it))) })

    private fun selectBuiltin(goal: TraitRef, self: Ty): SelectResult? {
        val lang = db.langItemOf(goal.trait) ?: return null
        return when (lang) {
            LangItem.COPY -> when (self) {
                is Ty.Ref -> if (self.access == Access.SHARED) builtin(goal) else null
                is Ty.Tuple -> contents(goal, goal.trait, self.elements)
                is Ty.Array -> contents(goal, goal.trait, listOf(self.element))
                else -> if (isPlain(self) || self is Ty.RawPtr) builtin(goal) else null
            }
            LangItem.DROP -> when (self) {
                is Ty.Ref, is Ty.RawPtr, is Ty.AsyncBlock -> builtin(goal)
                is Ty.Tuple -> contents(goal, goal.trait, self.elements)
                is Ty.Array -> contents(goal, goal.trait, listOf(self.element))
                else -> when {
                    isPlain(self) -> builtin(goal)
                    // Any other type drops if it is `Copy`.
                    else -> (db.langItem(LangItem.COPY) as? TraitDef)?.let { contents(goal, it, listOf(self)) }
                }
            }
            LangItem.FN, LangItem.FN_MUT, LangItem.FN_ONCE -> {
                val signature = signatureOf(self) ?: return null
                val arguments = goal.args.getOrNull(1) ?: return builtin(goal)
                if (table.unify(arguments, Ty.Tuple(signature.params))) builtin(goal) else SelectResult.Failed
            }
            LangItem.FUTURE -> if (self is Ty.AsyncBlock) builtin(goal) else null
            LangItem.FN_PTR -> if (self is Ty.FnPtr) builtin(goal) else null
            LangItem.UNCONDITIONAL -> builtin(goal)
            LangItem.DYN_DROP -> if (self is Ty.Dyn && self.bounds.any { db.langItemOf(it.trait) == LangItem.DROP }) builtin(goal) else null
            LangItem.SEND, LangItem.SYNC -> when (self) {
                // A shared reference is sent or shared if its target can be shared.
                is Ty.Ref -> {
                    val needed = if (self.access == Access.SHARED) db.langItem(LangItem.SYNC) as? TraitDef else goal.trait
                    needed?.let { contents(goal, it, listOf(self.pointee)) }
                }
                is Ty.Tuple -> contents(goal, goal.trait, self.elements)
                is Ty.Array -> contents(goal, goal.trait, listOf(self.element))
                is Ty.Adt -> contents(goal, goal.trait, self.args.filter { it !is Ty.ConstValue })
                else -> if (isPlain(self)) builtin(goal) else null
            }
            LangItem.UNPIN -> when (self) {
                is Ty.Ref, is Ty.RawPtr, is Ty.Adt -> builtin(goal)
                is Ty.Tuple -> contents(goal, goal.trait, self.elements)
                is Ty.Array -> contents(goal, goal.trait, listOf(self.element))
                else -> if (isPlain(self)) builtin(goal) else null
            }
            else -> null
        }
    }

    /** The types that every marker's rule passes: scalars, `!`, functions, closures and unknown numbers. */
    private fun isPlain(self: Ty): Boolean = when (self) {
        is Ty.Bool, is Ty.Char, is Ty.Int, is Ty.Float, is Ty.Never, is Ty.FnPtr, is Ty.FnDef, is Ty.Closure,
        is Ty.Infer -> true
        is Ty.Tuple -> self.elements.isEmpty()
        else -> false
    }

    /** The parameters and the result of what the language itself can call. An unsafe function has no `Fn`. */
    fun signatureOf(callee: Ty): Ty.FnPtr? = when (callee) {
        is Ty.FnPtr -> if (callee.isUnsafe) null else callee
        is Ty.Closure -> Ty.FnPtr(callee.params, callee.ret)
        is Ty.FnDef -> {
            val sig = db.callableSignature(callee.def)
            if (sig.isUnsafe) null else {
                val subst = Substitution.of(db.generics(callee.def), callee.args)
                Ty.FnPtr(subst.apply(sig.params), subst.apply(sig.ret))
            }
        }
        else -> null
    }

    private fun builtinValue(trait: TraitDef, assoc: AssocTypeDef, self: Ty): Ty? {
        val name = db.assocTypeData(assoc).name
        return when (db.langItemOf(trait)) {
            LangItem.FN, LangItem.FN_MUT, LangItem.FN_ONCE -> if (name == "Output") signatureOf(self)?.ret else null
            LangItem.FUTURE -> if (name == "Output") (self as? Ty.AsyncBlock)?.output else null
            else -> null
        }
    }

    // ---- associated types ---------------------------------------------------------------------------------

    private sealed class Normalized {
        class Value(val ty: Ty, val nested: List<Predicate>, val source: ImplSource) : Normalized()

        /** Only a bound is known, so the projection is a type of its own. */
        class Rigid(val projection: Ty.Projection, val source: ImplSource) : Normalized()
        data object Ambiguous : Normalized()

        /** The type does not implement the trait. */
        data object Error : Normalized()
    }

    private fun normalizeProjection(written: Ty.Projection, depth: Int): Normalized {
        if (depth > MAX_DEPTH) return Normalized.Ambiguous
        val projection = (if (written.hasInfer) table.resolve(written) else written) as Ty.Projection
        val data = db.assocTypeData(projection.assoc)
        val arity = db.generics(data.trait).params.size
        if (arity == 0 || projection.args.size < arity) return Normalized.Error
        val traitRef = TraitRef(data.trait, projection.args.subList(0, arity))
        val own = projection.args.subList(arity, projection.args.size)
        val self = table.shallowResolve(traitRef.selfTy)
        if (self is Ty.Unknown) return Normalized.Value(Ty.Unknown, emptyList(), ImplSource.Error)
        if (self is Ty.Infer && self.kind == InferKind.GENERAL) return Normalized.Ambiguous

        // A binding that may be assumed, as in `I: Iterator<Item = u8>` or `dyn Iterator<Item = u8>`.
        var fitting: Predicate.Projection? = null
        var count = 0
        for (assumed in env.projections + (assumptionsOf(self)?.projections ?: emptyList())) {
            if (assumed.projection.assoc != projection.assoc) continue
            val snapshot = table.snapshot()
            if (!table.unify(assumed.projection.args, projection.args)) continue
            if (table.boundSince(snapshot) == Bound.NOTHING) return assumedValue(assumed)
            table.rollbackTo(snapshot)
            if (fitting?.ty == assumed.ty) continue
            count++
            if (fitting == null) fitting = assumed
        }
        if (fitting != null) {
            if (count > 1 || anyImplMayFit(traitRef, self)) return Normalized.Ambiguous
            table.unify(fitting.projection.args, projection.args)
            return assumedValue(fitting)
        }

        return when (val selected = selectTrait(traitRef, depth + 1)) {
            SelectResult.Ambiguous -> Normalized.Ambiguous
            SelectResult.Failed -> Normalized.Error
            is SelectResult.Selected -> when (val source = selected.source) {
                is ImplSource.Impl -> {
                    val value = db.implData(source.impl).assocTypes[projection.assoc]
                    val ty = if (value != null) {
                        val subst = Substitution.of(db.generics(source.impl), source.args)
                        val ownSubst = if (value.params.size == own.size) Substitution(value.params, own) else Substitution.EMPTY
                        (subst + ownSubst).apply(value.ty)
                    } else {
                        // The trait's default, in the trait's own terms.
                        val default = data.default
                        if (default == null) Ty.Unknown
                        else Substitution.of(db.generics(projection.assoc), projection.args).apply(default)
                    }
                    Normalized.Value(ty, selected.nested, source)
                }
                is ImplSource.Builtin -> {
                    val ty = builtinValue(data.trait, projection.assoc, self)
                    if (ty != null) Normalized.Value(ty, selected.nested, source) else Normalized.Error
                }
                is ImplSource.Assumed -> Normalized.Rigid(table.resolve(projection) as Ty.Projection, source)
                ImplSource.Error -> Normalized.Value(Ty.Unknown, emptyList(), source)
            }
        }
    }

    private fun assumedValue(assumed: Predicate.Projection): Normalized {
        val traitRef = TraitRef(db.assocTypeData(assumed.projection.assoc).trait, assumed.projection.args)
        return Normalized.Value(assumed.ty, emptyList(), ImplSource.Assumed(traitRef, AssumedOrigin.ENV))
    }

    private fun normalizeAt(ty: Ty, obligations: MutableList<Predicate>, depth: Int): Ty {
        val resolved = if (ty.hasInfer) table.resolve(ty) else ty
        if (!resolved.hasProjection) return resolved
        if (depth > MAX_DEPTH) return Ty.Unknown
        val folder = object : TyFolder() {
            override fun fold(ty: Ty): Ty {
                if (!ty.hasProjection) return ty
                if (ty !is Ty.Projection) return ty.superFold(this)
                val inner = ty.superFold(this) as Ty.Projection
                return when (val found = normalizeProjection(inner, depth)) {
                    is Normalized.Value -> {
                        obligations.addAll(found.nested)
                        normalizeAt(found.ty, obligations, depth + 1)
                    }
                    is Normalized.Rigid -> found.projection
                    Normalized.Ambiguous -> table.newVar().also { obligations.add(Predicate.Projection(inner, it)) }
                    Normalized.Error -> Ty.Unknown
                }
            }
        }
        return folder.fold(resolved)
    }

    // ---- evaluation ---------------------------------------------------------------------------------------

    /** Selections that it makes stay bound, so a caller that only asks wraps it in a probe. */
    private fun evaluateAt(goal: Predicate, depth: Int): Certainty {
        // A runaway type is not hashed or compared, which would recurse as deeply as it nests.
        if (depth > MAX_DEPTH || isTooLarge(goal)) return Certainty.MAYBE
        val resolved = table.resolve(goal)
        val isClosed = !hasInfer(resolved)
        if (isClosed) evaluated[resolved]?.let { return it }
        // A witness is a finite term, so a bound can't rest on itself.
        if (stack.contains(resolved)) {
            circles++
            return Certainty.NO
        }
        stack.add(resolved)
        val circlesBefore = circles
        val result = try {
            when (val selected = selectAt(resolved, depth)) {
                SelectResult.Failed -> Certainty.NO
                SelectResult.Ambiguous -> Certainty.MAYBE
                is SelectResult.Selected -> evaluateAll(selected.nested, depth + 1)
            }
        } finally {
            stack.removeAt(stack.size - 1)
        }
        // An answer that a circle shaped holds only below the goal that the circle came back to.
        if (isClosed && result != Certainty.MAYBE && circles == circlesBefore) evaluated[resolved] = result
        return result
    }

    /** A goal that is stuck is tried again after the others, which may have decided what it waits for. */
    private fun evaluateAll(goals: List<Predicate>, depth: Int): Certainty {
        if (goals.isEmpty()) return Certainty.YES
        var pending = goals
        for (round in 0 until MAX_ROUNDS) {
            val stuck = ArrayList<Predicate>(0)
            for (goal in pending) {
                when (evaluateAt(goal, depth)) {
                    Certainty.NO -> return Certainty.NO
                    Certainty.MAYBE -> stuck.add(goal)
                    Certainty.YES -> {}
                }
            }
            if (stuck.isEmpty()) return Certainty.YES
            if (stuck.size == pending.size) return Certainty.MAYBE
            pending = stuck
        }
        return Certainty.MAYBE
    }

    private fun hasInfer(goal: Predicate): Boolean = when (goal) {
        is Predicate.Trait -> goal.traitRef.flags and Ty.HAS_INFER != 0
        is Predicate.Projection -> goal.projection.hasInfer || goal.ty.hasInfer
    }

    private fun resolveSource(source: ImplSource): ImplSource = when (source) {
        is ImplSource.Impl -> ImplSource.Impl(source.impl, source.args.map { table.resolve(it) })
        is ImplSource.Assumed -> ImplSource.Assumed(table.resolve(source.traitRef), source.origin)
        else -> source
    }

    // ---- deduction ----------------------------------------------------------------------------------------

    private fun deduceAt(written: TraitRef): Boolean {
        val goal = table.resolve(written)
        if (goal.flags and Ty.HAS_INFER == 0) return false
        val self = table.shallowResolve(goal.selfTy)
        if (self is Ty.Infer && self.kind == InferKind.GENERAL) return false
        val lang = db.langItemOf(goal.trait)
        if (lang in RULES || env.importedImpls.any { db.implData(it).traitRef?.trait == goal.trait }) return false
        if (!hasOneWay(goal, self) && goal.args.any { part -> part.any { isOpenPointer(it) } }) return false

        // It stops at the second impl.
        var only: Pair<ImplDef, ImplData>? = null
        for (candidate in candidates(goal, self)) {
            if (candidate.data.isNegative || !mayHold(candidate.impl, candidate.data, goal, 0)) continue
            if (only != null) return false
            only = candidate.impl to candidate.data
        }
        val fallback = fallbackOf(goal.trait)
        if (fallback != null) {
            val data = db.implData(fallback)
            if (fitOf(fallback, data, goal) != null && mayHold(fallback, data, goal, 0)) {
                if (only != null) return false
                only = fallback to data
            }
        }
        if (mayLackImpl(goal)) return false

        val assumed = fittingAssumptions(goal, self)
        return when {
            only != null && assumed.isEmpty() -> {
                val before = table.snapshot()
                val header = instantiate(only.first, only.second)
                table.unify(header.traitRef.args, goal.args) && table.boundSince(before) != Bound.NOTHING
            }
            only == null && assumed.size == 1 -> {
                val before = table.snapshot()
                table.unify(assumed[0].args, goal.args) && table.boundSince(before) != Bound.NOTHING
            }
            else -> false
        }
    }

    /** Whether a struct or an enum has just one impl of the trait, whatever its arguments are (`has_one_way`). */
    private fun hasOneWay(goal: TraitRef, self: Ty): Boolean {
        if (self !is Ty.Adt || fallbackOf(goal.trait) != null || isOpenPointer(self)) return false
        if (env.traitsOf(goal.trait).any { (table.shallowResolve(it.selfTy) as? Ty.Adt)?.def == self.def }) return false
        var count = 0
        for (impl in db.implsOfTrait(goal.trait, TyFingerprint.Adt(self.def))) {
            val data = db.implData(impl)
            if (data.traitRef == null || data.name != null) continue
            if (TyFingerprint.of(data.selfTy) == null) return false
            count++
        }
        return count == 1
    }

    /**
     * `&_`, or a pointer with a `dyn` form whose target is not known, such as `Box<_>`. No impl decides what
     * it points to, since that could be a slice or a `dyn`, which make it another type.
     */
    private fun isOpenPointer(ty: Ty): Boolean = when (ty) {
        is Ty.Ref -> isGeneralVar(ty.pointee)
        is Ty.Adt -> ty.args.isNotEmpty() && isGeneralVar(ty.args[0]) &&
            db.form(ty.def, FormKind.DYN) != null
        else -> false
    }

    private fun isGeneralVar(ty: Ty): Boolean {
        val resolved = table.shallowResolve(ty)
        return resolved is Ty.Infer && resolved.kind == InferKind.GENERAL
    }

    companion object {
        /** How many goals may wait for each other. The compiler's `--max-type-depth` is 128, for whole programs. */
        const val MAX_DEPTH = 48

        /** A goal about a type that nests deeper than this is left undecided. It is the compiler's default `--max-type-depth`. */
        const val MAX_TYPE_DEPTH = 128

        /** How many selections one call from outside may make. */
        const val FUEL = 20_000

        private const val MAX_ROUNDS = 4

        /** The trait and its fallback impl (`fallbacks` in `compiler/traits/src/impls.rt`). */
        val FALLBACKS: Map<LangItem, LangItem> = mapOf(
            LangItem.CLONE to LangItem.CLONE_FOR_COPY,
            LangItem.LOOSE_PARTIAL_EQ to LangItem.LOOSE_BY_PARTIAL_EQ,
            LangItem.LOOSE_EQ to LangItem.LOOSE_BY_EQ,
            LangItem.LOOSE_PARTIAL_ORD to LangItem.LOOSE_BY_PARTIAL_ORD,
            LangItem.LOOSE_ORD to LangItem.LOOSE_BY_ORD,
            LangItem.LOOSE_HASH to LangItem.LOOSE_BY_HASH,
            LangItem.FROM to LangItem.BOX_FROM_ERROR,
            LangItem.INTO to LangItem.INTO_BY_FROM,
            LangItem.FN_MUT to LangItem.FN_MUT_FOR_FN,
            LangItem.FN_ONCE to LangItem.FN_ONCE_FOR_FN_MUT,
            LangItem.PATTERN to LangItem.PATTERN_FOR_CLOSURE,
            LangItem.INTO_ITERATOR to LangItem.INTO_ITERATOR_FOR_ITERATOR,
        )

        private val FALLBACK_IMPLS: Set<LangItem?> = FALLBACKS.values.toSet()

        /** The traits that have a rule of the language (`rules` in `compiler/traits/src/built_in.rt`). */
        private val RULES: Set<LangItem?> = setOf(
            LangItem.DROP, LangItem.COPY, LangItem.FN, LangItem.FN_MUT, LangItem.FN_ONCE, LangItem.FUTURE,
            LangItem.DYN_DROP, LangItem.FN_PTR, LangItem.UNCONDITIONAL, LangItem.SPELLED, LangItem.NOT_GENERIC,
            LangItem.IS_ENUM, LangItem.SEND, LangItem.SYNC, LangItem.UNPIN,
        )
    }
}
