package com.anthropic.rattle.ide.rattle.types.solve

import com.anthropic.rattle.ide.rattle.types.GenericDef
import com.anthropic.rattle.ide.rattle.types.ImplDef
import com.anthropic.rattle.ide.rattle.types.Predicate
import com.anthropic.rattle.ide.rattle.types.Substitution
import com.anthropic.rattle.ide.rattle.types.TraitDef
import com.anthropic.rattle.ide.rattle.types.TraitRef
import com.anthropic.rattle.ide.rattle.types.TypeDatabase
import com.anthropic.rattle.ide.rattle.types.depth

/**
 * What the code of one item may assume: its bounds and `where` clauses, and what follows from them.
 *
 * [traits] has the written bounds first and then their supertraits, level by level, since the solver takes
 * the first assumption that fits and the compiler chooses a written bound before a supertrait
 * (`Assumed::in_item` in `compiler/traits/src/assumed.rt`). [projections] are the associated types that the
 * bounds fix, as in `I: Iterator<Item = u8>` and in a supertrait list `trait A: B<Item = u8>`.
 *
 * [importedImpls] are the named impls that the item's module imports with a private `use`, which override
 * the default impl there (`tests/programs/orders/README.md`).
 *
 * It is immutable and belongs to one item, so the IDE can keep it as long as the item's header stays.
 */
class ParamEnv private constructor(
    val traits: List<TraitRef>,
    val projections: List<Predicate.Projection>,
    val importedImpls: List<ImplDef>,
) {
    private val byTrait: Map<TraitDef, List<TraitRef>> = traits.groupBy { it.trait }

    fun traitsOf(trait: TraitDef): List<TraitRef> = byTrait[trait] ?: emptyList()

    fun withImports(impls: List<ImplDef>): ParamEnv = ParamEnv(traits, projections, impls)

    companion object {
        val EMPTY = ParamEnv(emptyList(), emptyList(), emptyList())

        /** The environment inside [def]: a function, an impl, a trait, a struct. */
        fun of(db: TypeDatabase, def: GenericDef, importedImpls: List<ImplDef> = emptyList()): ParamEnv =
            of(db, db.generics(def).predicates, importedImpls)

        fun of(db: TypeDatabase, predicates: List<Predicate>, importedImpls: List<ImplDef> = emptyList()): ParamEnv {
            if (predicates.isEmpty() && importedImpls.isEmpty()) return EMPTY
            val elaborated = elaborate(db, predicates)
            return ParamEnv(elaborated.traits, elaborated.projections, importedImpls)
        }
    }
}

internal class Elaborated(val traits: List<TraitRef>, val projections: List<Predicate.Projection>)

/**
 * The predicates and all that their traits' supertraits imply, without repeats.
 *
 * A trait may be reached by exponentially many routes (`tests/language/supertrait_routes` has 2^30), so each
 * `Self: Trait<Args>` is followed once. A trait whose supertraits never end, as `trait A<T>: A<Vec<T>>` would,
 * stops where its types nest too deeply, or at [MAX_ELABORATED] bounds: what is left out can only fail a
 * goal that the compiler would refuse to decide.
 */
internal fun elaborate(db: TypeDatabase, roots: List<Predicate>): Elaborated {
    val traits = ArrayList<TraitRef>()
    val projections = ArrayList<Predicate.Projection>()
    val seen = HashSet<Predicate>()
    for (root in roots) {
        if (!seen.add(root)) continue
        when (root) {
            is Predicate.Trait -> traits.add(root.traitRef)
            is Predicate.Projection -> projections.add(root)
        }
    }
    var next = 0
    while (next < traits.size && traits.size < MAX_ELABORATED) {
        val traitRef = traits[next++]
        val supers = db.traitData(traitRef.trait).superPredicates
        if (supers.isEmpty()) continue
        val subst = Substitution.of(db.generics(traitRef.trait), traitRef.args)
        for (declared in supers) {
            val implied = subst.apply(declared)
            if (isRunaway(implied) || !seen.add(implied)) continue
            when (implied) {
                is Predicate.Trait -> traits.add(implied.traitRef)
                is Predicate.Projection -> projections.add(implied)
            }
        }
    }
    return Elaborated(traits, projections)
}

/** Whether a supertrait is at a type that only an endless chain of supertraits would reach. */
private fun isRunaway(predicate: Predicate): Boolean = when (predicate) {
    is Predicate.Trait -> predicate.traitRef.args.any { it.depth(MAX_ELABORATED_DEPTH + 1) > MAX_ELABORATED_DEPTH }
    is Predicate.Projection -> predicate.projection.depth(MAX_ELABORATED_DEPTH + 1) > MAX_ELABORATED_DEPTH
}

private const val MAX_ELABORATED = 512
private const val MAX_ELABORATED_DEPTH = 24
