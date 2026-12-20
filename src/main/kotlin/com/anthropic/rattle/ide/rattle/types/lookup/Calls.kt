package com.anthropic.rattle.ide.rattle.types.lookup

import com.anthropic.rattle.ide.rattle.types.LangItem
import com.anthropic.rattle.ide.rattle.types.Predicate
import com.anthropic.rattle.ide.rattle.types.Substitution
import com.anthropic.rattle.ide.rattle.types.TraitDef
import com.anthropic.rattle.ide.rattle.types.TraitRef
import com.anthropic.rattle.ide.rattle.types.Ty
import com.anthropic.rattle.ide.rattle.types.callableSignature
import com.anthropic.rattle.ide.rattle.types.infer.InferenceContext
import com.anthropic.rattle.ide.rattle.types.solve.Certainty

enum class CalleeKind {
    /** A function's or a constructor's name */
    FUNCTION,

    /** A function pointer */
    POINTER,
    CLOSURE,

    /** A value whose type has `Fn`, `FnMut` or `FnOnce`, by a bound, an impl or a `dyn` */
    TRAIT,
}

/** What a call expression calls, at the types of that call. */
class CallSignature(
    val params: List<Ty>,
    val ret: Ty,
    val kind: CalleeKind,
    /** The type of the callee before each automatic dereference. */
    val derefs: List<Ty>,
    /** `Fn`, `FnMut` or `FnOnce`, for [CalleeKind.TRAIT]. */
    val trait: TraitDef? = null,
)

/**
 * Call expressions (`compiler/typeck/src/checker/calls.rt`): a function's name, a tuple struct's or a
 * variant's constructor, a function pointer, a closure, a reference to one of those, and a value whose type
 * has one of the `Fn` traits.
 */
class Calls(private val cx: InferenceContext) {
    private val db get() = cx.db

    /** The signature of a function's name, a function pointer or a closure, at its own arguments. */
    fun signatureOf(callee: Ty): Ty.FnPtr? = when (val ty = cx.shallowResolve(callee)) {
        is Ty.FnPtr -> ty
        is Ty.Closure -> Ty.FnPtr(ty.params, ty.ret)
        is Ty.FnDef -> {
            val sig = db.callableSignature(ty.def)
            val subst = Substitution.of(db.generics(ty.def), ty.args)
            Ty.FnPtr(sig.params.map { cx.normalize(subst.apply(it)) }, cx.normalize(subst.apply(sig.ret)), sig.isUnsafe)
        }
        else -> null
    }

    /**
     * What `callee(arguments)` calls and with which types, or null if the type can't be called.
     *
     * The callee is dereferenced as a method's receiver is, so a `&F` and a `Box<F>` are called through.
     */
    fun callee(callee: Ty, argCount: Int, cause: Any? = null): CallSignature? {
        val autoderef = cx.autoderef(callee)
        val derefs = ArrayList<Ty>()
        while (true) {
            val ty = autoderef.current
            if (ty is Ty.Unknown || ty is Ty.Infer) return null
            val signature = signatureOf(ty)
            if (signature != null) {
                val kind = when (ty) {
                    is Ty.FnDef -> CalleeKind.FUNCTION
                    is Ty.Closure -> CalleeKind.CLOSURE
                    else -> CalleeKind.POINTER
                }
                return CallSignature(signature.params, signature.ret, kind, derefs)
            }
            byDyn(ty, derefs)?.let { return it }
            byTrait(ty, argCount, derefs, cause)?.let { return it }
            derefs.add(ty)
            autoderef.next() ?: return null
        }
    }

    /** A pointer to a `dyn Fn(A) -> R`, which says its own signature. */
    private fun byDyn(ty: Ty, derefs: List<Ty>): CallSignature? {
        val objectTy = cx.asWide(ty)?.second?.let { cx.shallowResolve(it) } as? Ty.Dyn ?: return null
        for (bound in objectTy.bounds) {
            if (db.langItemOf(bound.trait) !in FN_TRAITS) continue
            val arguments = bound.args.firstOrNull()?.let { cx.shallowResolve(it) } as? Ty.Tuple ?: continue
            val ret = bound.bindings.firstOrNull()?.ty ?: Ty.Unit
            return CallSignature(arguments.elements, ret, CalleeKind.TRAIT, derefs, bound.trait)
        }
        return null
    }

    /** The signature of a type that implements an `Fn` trait: the most permissive one that it has. */
    private fun byTrait(ty: Ty, argCount: Int, derefs: List<Ty>, cause: Any?): CallSignature? {
        if (ty !is Ty.Param && ty !is Ty.Opaque && ty !is Ty.Adt && ty !is Ty.Projection) return null
        for (lang in FN_TRAITS) {
            val trait = cx.langTrait(lang ?: continue) ?: continue
            if (cx.solver.implements(ty, trait) == Certainty.NO) continue
            if (db.generics(trait).params.size < 2) continue
            val arguments = cx.newVar()
            val traitRef = TraitRef(trait, listOf(ty, arguments))
            // A parameter's bound says what it takes, and so does the only impl of another type.
            if (ty is Ty.Param || ty is Ty.Projection) cx.solver.followAssumption(traitRef) else cx.solver.deduce(traitRef)
            if (cx.shallowResolve(arguments) is Ty.Infer) {
                cx.table.unify(arguments, Ty.Tuple(List(argCount) { cx.newVar() }))
            }
            cx.require(Predicate.Trait(traitRef), cause)
            val params = (cx.shallowResolve(arguments) as? Ty.Tuple)?.elements ?: continue
            val output = cx.solver.langProjection(lang, "Output", traitRef.args) ?: continue
            return CallSignature(params, cx.normalize(output, cause), CalleeKind.TRAIT, derefs, trait)
        }
        return null
    }

    /**
     * What a closure's context says of its signature (`compiler/typeck/src/checker/closures/expectations.rt`):
     * a function pointer that is expected, a pending `Fn` bound on the type that it will be given, a bound
     * of the type parameter or `impl Fn` that is expected, or a `dyn Fn` behind an expected pointer. The first
     * `Fn` bound gives the signature. The result's type is a fresh variable where nothing says it.
     */
    fun closureSignature(expected: Ty?): Ty.FnPtr? {
        val ty = cx.shallowResolve(expected ?: return null)
        if (ty is Ty.FnPtr) return ty
        if (ty is Ty.Infer) {
            for (obligation in cx.fulfillment.pendingObligations) {
                val bound = (obligation.predicate as? Predicate.Trait)?.traitRef ?: continue
                if (db.langItemOf(bound.trait) !in FN_TRAITS || cx.shallowResolve(bound.selfTy) != ty) continue
                val arguments = bound.args.getOrNull(1)?.let { cx.shallowResolve(it) } as? Ty.Tuple ?: continue
                return Ty.FnPtr(arguments.elements, pendingOutput(bound) ?: cx.newVar())
            }
            return null
        }
        for (bound in cx.env.traits) {
            if (db.langItemOf(bound.trait) !in FN_TRAITS || cx.shallowResolve(bound.selfTy) != ty) continue
            val arguments = bound.args.getOrNull(1)?.let { cx.shallowResolve(it) } as? Ty.Tuple ?: continue
            val output = cx.env.projections.firstOrNull { it.projection.args == bound.args }?.ty
            return Ty.FnPtr(arguments.elements, output ?: cx.newVar())
        }
        val objectTy = cx.asWide(ty)?.second?.let { cx.shallowResolve(it) } as? Ty.Dyn ?: return null
        for (bound in objectTy.bounds) {
            if (db.langItemOf(bound.trait) !in FN_TRAITS) continue
            val arguments = bound.args.firstOrNull()?.let { cx.shallowResolve(it) } as? Ty.Tuple ?: continue
            return Ty.FnPtr(arguments.elements, bound.bindings.firstOrNull()?.ty ?: Ty.Unit)
        }
        return null
    }

    /** The result that a pending `Output = R` goal gives the bound. */
    private fun pendingOutput(bound: TraitRef): Ty? {
        for (obligation in cx.fulfillment.pendingObligations) {
            val projection = obligation.predicate as? Predicate.Projection ?: continue
            val args = projection.projection.args
            if (args.size != bound.args.size) continue
            if (db.assocTypeData(projection.projection.assoc).trait != bound.trait) continue
            if (args.indices.all { cx.resolve(args[it]) == cx.resolve(bound.args[it]) }) return projection.ty
        }
        return null
    }

    companion object {
        /** From the most permissive to the least: a call uses the first that the callee has. */
        val FN_TRAITS: List<LangItem?> = listOf(LangItem.FN, LangItem.FN_MUT, LangItem.FN_ONCE)
    }
}
