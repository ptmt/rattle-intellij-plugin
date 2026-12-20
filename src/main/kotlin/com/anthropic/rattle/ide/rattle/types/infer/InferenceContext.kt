package com.anthropic.rattle.ide.rattle.types.infer

import com.anthropic.rattle.ide.rattle.types.Access
import com.anthropic.rattle.ide.rattle.types.AdtDef
import com.anthropic.rattle.ide.rattle.types.DefId
import com.anthropic.rattle.ide.rattle.types.FloatKind
import com.anthropic.rattle.ide.rattle.types.GenericDef
import com.anthropic.rattle.ide.rattle.types.InferKind
import com.anthropic.rattle.ide.rattle.types.IntKind
import com.anthropic.rattle.ide.rattle.types.LangItem
import com.anthropic.rattle.ide.rattle.types.Predicate
import com.anthropic.rattle.ide.rattle.types.Substitution
import com.anthropic.rattle.ide.rattle.types.TraitDef
import com.anthropic.rattle.ide.rattle.types.TraitRef
import com.anthropic.rattle.ide.rattle.types.Ty
import com.anthropic.rattle.ide.rattle.types.TyPrinter
import com.anthropic.rattle.ide.rattle.types.TypeDatabase
import com.anthropic.rattle.ide.rattle.types.lookup.Autoderef
import com.anthropic.rattle.ide.rattle.types.lookup.Calls
import com.anthropic.rattle.ide.rattle.types.lookup.Coercion
import com.anthropic.rattle.ide.rattle.types.lookup.MemberLookup
import com.anthropic.rattle.ide.rattle.types.lookup.MethodLookup
import com.anthropic.rattle.ide.rattle.types.lookup.Operators
import com.anthropic.rattle.ide.rattle.types.solve.Certainty
import com.anthropic.rattle.ide.rattle.types.solve.Fulfillment
import com.anthropic.rattle.ide.rattle.types.solve.Obligation
import com.anthropic.rattle.ide.rattle.types.solve.ParamEnv
import com.anthropic.rattle.ide.rattle.types.solve.TraitSolver

/**
 * What name resolution knows about the place whose types are inferred.
 *
 * The type system asks it which traits lend their methods by a name. The compiler takes a trait's method
 * only if the module names the trait, or the code is inside the trait or a subtrait
 * (`add_trait_methods` in `compiler/resolve/src/definitions/members.rt`). The methods of a type parameter's
 * bounds and of a `dyn`'s traits need no import, and the type system finds those itself.
 */
interface LookupScope {
    /** The traits in scope that declare a method, a function or a constant with this name. */
    fun traitsWithMember(name: String): Collection<TraitDef>

    /** Every trait in scope, for completion. */
    fun traitsInScope(): Collection<TraitDef> = emptyList()

    /** Whether the code at this place may name the member, by its visibility. */
    fun isVisible(member: DefId): Boolean = true

    /**
     * Whether the module's operations are checked, which `#![dialect(Rust)]` turns on. Such a module sees the
     * version of a library member that panics, and its comparisons call the traits without laws.
     */
    val checkedOperations: Boolean get() = false

    object Empty : LookupScope {
        override fun traitsWithMember(name: String): Collection<TraitDef> = emptyList()
    }
}

/**
 * The state of inferring one body, and the one object that the expression walker drives.
 *
 * It owns the [table] of variables, the [solver] for the body's item and the pending goals ([fulfillment]),
 * and has the parts that answer the walker's questions: [methods], [members], [operators], [calls] and
 * [coercion]. Each of those unifies and registers goals here as a side effect, so a question that should
 * leave no trace goes inside [InferenceTable.probe].
 *
 * It lives for one inference of one body: make it, walk the body, call [finish], read the types with
 * [resolveCompletely], and drop it. In outline, for `fn f<T: Bound>(x: A) -> R { body }`:
 *
 * ```
 * val cx = InferenceContext(db, ParamEnv.of(db, f, importedNamedImpls), scope)
 * // parameters and locals get their declared types, or cx.newVar()
 * // each expression is checked against an expected type, if its context has one:
 * //   literal        cx.intLiteral(suffix), cx.floatLiteral(suffix, expected)
 * //   path to a fn   cx.members.instantiateFn(def, owner, selfTy, turbofish)      -> Ty.FnDef
 * //   call           cx.calls.callee(calleeTy, n); each argument: cx.coercion.coerce(argTy, param)
 * //   method call    cx.methods.lookup(receiverTy, name); cx.methods.instantiate(pick, turbofish)
 * //   field          cx.members.field(receiverTy, name)
 * //   operator       cx.operators.binary / assign / unary / deref / index / range / question / awaitOutput
 * //   closure        cx.calls.closureSignature(expected) gives its parameters; its type is a Ty.Closure
 * //   let, return    cx.coercion.coerce(valueTy, declaredTy); branches: cx.coercion.join(soFar, branchTy)
 * //   for            cx.operators.forItem(iterableTy) is what the pattern is matched against
 * // wherever a type has to be known to go on (a receiver, a callee, an operand): cx.solve()
 * cx.finish()
 * // every recorded type: cx.resolveCompletely(ty); every Obligation has the impl that was chosen
 * ```
 */
class InferenceContext(
    val db: TypeDatabase,
    val env: ParamEnv = ParamEnv.EMPTY,
    val scope: LookupScope = LookupScope.Empty,
) {
    val table = InferenceTable()
    val solver = TraitSolver(db, table, env)
    val fulfillment = Fulfillment(solver)
    val printer = TyPrinter(db)

    val methods = MethodLookup(this)
    val members = MemberLookup(this)
    val operators = Operators(this)
    val calls = Calls(this)
    val coercion = Coercion(this)

    // ---- variables and unification ------------------------------------------------------------------------

    fun newVar(): Ty = table.newVar()

    /** The type of an integer literal with no suffix. */
    fun newIntVar(): Ty = table.newVar(InferKind.INTEGER)

    /** The type of a float literal with no suffix, where no `MaybeNan` is expected ([floatLiteral]). */
    fun newFloatVar(): Ty = table.newVar(InferKind.FLOAT)

    fun shallowResolve(ty: Ty): Ty = table.shallowResolve(ty)

    fun resolve(ty: Ty): Ty = table.resolve(ty)

    /** The type as it is at the end: no variable is left in it. Call it after [finish]. */
    fun resolveCompletely(ty: Ty): Ty = table.resolveCompletely(ty)

    /**
     * Makes two types equal, after replacing the associated types in them. It changes nothing and returns
     * false if they can't be. Use [Coercion.coerce] where a value flows into a place.
     */
    fun unify(a: Ty, b: Ty): Boolean {
        if (a === b) return true
        return table.unify(normalize(a), normalize(b))
    }

    /** Replaces associated types by their values, and registers the goals that this leaves ([TraitSolver.normalize]). */
    fun normalize(ty: Ty, cause: Any? = null): Ty {
        if (!ty.hasProjection && !ty.hasInfer) return ty
        val obligations = ArrayList<Predicate>(0)
        val result = solver.normalize(ty, obligations)
        if (obligations.isNotEmpty()) fulfillment.registerAll(obligations, cause)
        return result
    }

    // ---- goals --------------------------------------------------------------------------------------------

    fun require(predicate: Predicate, cause: Any? = null): Obligation = fulfillment.register(predicate, cause)

    fun requireTrait(trait: TraitDef, args: List<Ty>, cause: Any? = null): Obligation =
        fulfillment.register(Predicate.Trait(TraitRef(trait, args)), cause)

    /** Solves the goals that can be solved now. The walker calls it wherever it needs a type to be known. */
    fun solve() {
        fulfillment.solveWithDeduction()
    }

    /** The end of the body ([Fulfillment.finish]). */
    fun finish() {
        fulfillment.finish()
    }

    /** Whether the type implements the trait for some arguments. Nothing stays bound. */
    fun implements(ty: Ty, trait: LangItem): Certainty {
        val def = langTrait(trait) ?: return Certainty.NO
        return solver.implements(ty, def)
    }

    /**
     * Fresh variables for the parameters of a declaration, with [given] for the first of them, and a goal
     * for each of its bounds. This is what naming a generic item in a body does.
     */
    fun instantiate(def: GenericDef, given: List<Ty> = emptyList(), cause: Any? = null): List<Ty> {
        val generics = db.generics(def)
        if (generics.params.isEmpty()) return emptyList()
        val args = List(generics.params.size) { given.getOrNull(it) ?: table.newVar() }
        requireBounds(def, args, cause)
        return args
    }

    /** A goal for each bound of [def] at these arguments. */
    fun requireBounds(def: GenericDef, args: List<Ty>, cause: Any? = null) {
        val generics = db.generics(def)
        if (generics.predicates.isEmpty()) return
        val subst = Substitution.of(generics, args)
        for (predicate in generics.predicates) fulfillment.register(subst.apply(predicate), cause)
    }

    // ---- the library's types ------------------------------------------------------------------------------

    fun langTrait(item: LangItem): TraitDef? = db.langItem(item) as? TraitDef

    fun langOf(ty: Ty): LangItem? = (ty as? Ty.Adt)?.let { db.langItemOf(it.def) }

    /** The library struct or enum that the compiler knows by this name, at these arguments. Missing ones are filled in. */
    fun langAdt(item: LangItem, vararg args: Ty): Ty? {
        val def = db.langItem(item) as? AdtDef ?: return null
        val generics = db.generics(def)
        if (generics.params.size == args.size) return Ty.Adt(def, args.asList())
        val subst = ArrayList<Ty>(generics.params.size)
        for (i in generics.params.indices) {
            val given = args.getOrNull(i)
            val default = generics.defaults[generics.params[i]]
            subst.add(given ?: default?.let { Substitution(generics.params.subList(0, i), subst.toList()).apply(it) } ?: table.newVar())
        }
        return Ty.Adt(def, subst)
    }

    /** `&[T]`, `&mut [T]`, `&dyn Trait` and the like: a library struct with the target as its one argument. */
    fun wide(kind: LangItem, target: Ty): Ty? = langAdt(kind, target)

    /** A slice's kind and element (`as_slice` in `compiler/typeck/src/context/items.rt`). */
    fun asSlice(ty: Ty): Pair<Access, Ty>? {
        val adt = shallowResolve(ty) as? Ty.Adt ?: return null
        val element = adt.args.firstOrNull() ?: return null
        return when (db.langItemOf(adt.def)) {
            LangItem.REF_SLICE -> Access.SHARED to element
            LangItem.MUT_SLICE -> Access.UNIQUE to element
            else -> null
        }
    }

    /** A slice or a pointer to a `dyn`, as its lang item and its argument (`as_wide`). */
    fun asWide(ty: Ty): Pair<LangItem, Ty>? {
        val adt = shallowResolve(ty) as? Ty.Adt ?: return null
        val target = adt.args.firstOrNull() ?: return null
        return when (val lang = db.langItemOf(adt.def)) {
            LangItem.REF_SLICE, LangItem.MUT_SLICE, LangItem.REF_DYN, LangItem.MUT_DYN, LangItem.PIN_DYN,
            LangItem.BOX_DYN -> lang to target
            else -> null
        }
    }

    /** What `&pin const T` points to. It is the library's `PinRef<&T>`. */
    fun asSharedPin(ty: Ty): Ty? {
        val adt = shallowResolve(ty) as? Ty.Adt ?: return null
        if (db.langItemOf(adt.def) != LangItem.PIN_REF) return null
        val reference = adt.args.firstOrNull()?.let { shallowResolve(it) } as? Ty.Ref ?: return null
        return if (reference.access == Access.SHARED) reference.pointee else null
    }

    fun autoderef(start: Ty): Autoderef = Autoderef(this, start)

    // ---- literals -----------------------------------------------------------------------------------------

    /** The type of an integer literal: its suffix, or a variable that defaults to `i32`. */
    fun intLiteral(suffix: IntKind?): Ty = if (suffix != null) Ty.Int(suffix) else newIntVar()

    /**
     * The type of a float literal. With no suffix it is a `MaybeNan` where one is expected, as in `m * 2.0`,
     * and otherwise a variable that defaults to `f64` (`docs/REFERENCE.md`, "Operators need a proof").
     */
    fun floatLiteral(suffix: FloatKind?, expected: Ty?): Ty {
        if (suffix != null) return Ty.Float(suffix)
        val wanted = expected?.let { shallowResolve(it) }
        if (wanted is Ty.Adt && db.langItemOf(wanted.def) == LangItem.MAYBE_NAN) return wanted
        return newFloatVar()
    }
}
