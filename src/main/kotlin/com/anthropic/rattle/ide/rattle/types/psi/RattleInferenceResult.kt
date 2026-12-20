package com.anthropic.rattle.ide.rattle.types.psi

import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.rattle.types.DefId
import com.anthropic.rattle.ide.rattle.types.TraitDef
import com.anthropic.rattle.ide.rattle.types.Ty
import com.anthropic.rattle.ide.rattle.types.infer.InferenceContext
import com.anthropic.rattle.ide.rattle.types.infer.LookupScope
import com.anthropic.rattle.ide.rattle.types.solve.ParamEnv
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.RecursionManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile

/** The method that a call names: its declaration, and the impl's method that runs when the solver knows the impl. */
class RattleMethodTarget(val declaration: PsiElement?, val implementation: PsiElement?)

/**
 * What the inference of one body found. Every type is final: no variable is left in it, and what could not
 * be told is [Ty.Unknown]. The elements are those of the body, and of the expansions of the macro calls in it.
 */
class RattleInferenceResult internal constructor(
    /** The function, constant, static or constant expression whose body this is. */
    val owner: PsiElement,
    val database: RattlePsiDatabase.CrateView,
    private val exprTypes: Map<PsiElement, Ty>,
    private val patTypes: Map<PsiElement, Ty>,
    private val locals: Map<PsiElement, Ty>,
    private val methodCalls: Map<RattleMethodCallExpr, RattleMethodTarget>,
    private val pinMethods: Set<RattleMethodCallExpr>,
    private val fields: Map<PsiElement, PsiElement>,
    private val paths: Map<RattlePath, List<PsiElement>>,
) {
    /** The type of an expression as it stands, before any coercion to what its place expects. */
    fun typeOf(expr: RattleExpr): Ty? = exprTypes[expr]

    /** The type that a pattern is matched against. For a name that binds, see [typeOfBinding]. */
    fun typeOf(pat: RattlePat): Ty? = patTypes[pat]

    /** The type of the variable that a binding or a `self` parameter declares. */
    fun typeOfBinding(binding: PsiElement): Ty? = locals[binding]

    fun methodTarget(call: RattleMethodCallExpr): RattleMethodTarget? = methodCalls[call]

    /** Whether the call is of a method that the language gives a pinned pointer, which has no declaration. */
    fun isPinMethod(call: RattleMethodCallExpr): Boolean = call in pinMethods

    /** The field of a field access, of a field of a struct literal, or of a field of a struct pattern. */
    fun fieldTarget(element: PsiElement): PsiElement? = fields[element]

    /** What a path whose last name is a member of a type names; the impl's member first where it is known. */
    fun pathTargets(path: RattlePath): List<PsiElement> = paths[path] ?: emptyList()

    /** How many expressions have a type, and how many of those are known, for the corpus harness. */
    fun expressionCounts(): Pair<Int, Int> = exprTypes.size to exprTypes.values.count { it !is Ty.Unknown }

    fun expressions(): Map<PsiElement, Ty> = exprTypes

    /** A context with the bounds and the scope of the owner, for questions that are asked after the inference. */
    internal fun newContext(place: PsiElement = owner): InferenceContext {
        val db = database.db
        val def = db.genericOwner(owner)?.let(db::defOf)
        val env = ParamEnv.of(database, def?.let { database.generics(it).predicates } ?: emptyList(), db.names.importedNamedImpls(owner).map(::ImplPsiDef))
        return InferenceContext(database, env, RattleLookupScope(database, place)).also {
            it.solver.checkCanceled = { ProgressManager.checkCanceled() }
        }
    }
}

/** What name resolution says of the place of a body: the traits whose methods it may call, and the dialect. */
internal class RattleLookupScope(
    private val view: RattlePsiDatabase.CrateView,
    /** Where the lookup is made. The walker moves it to each call, since a block may declare or import a trait. */
    var place: PsiElement,
) : LookupScope {
    private val names get() = view.db.names
    override fun traitsWithMember(name: String): Collection<TraitDef> = names.traitsInScope(place, name).map(::TraitPsiDef)
    override fun traitsInScope(): Collection<TraitDef> = names.traitsInScope(place, null).map(::TraitPsiDef)
    override fun isVisible(member: DefId): Boolean = member.psi?.let { names.isVisible(it, place) } ?: true
    override val checkedOperations: Boolean get() = view.checkedOperations
}

/**
 * Infers bodies and keeps the results.
 *
 * A result is kept on its owner until the body is edited ([RattleChangeTracker]) or a declaration may have
 * changed, so typing in one function does not infer the others again. The inference of a body asks other
 * declarations only for their signatures, never for their bodies; a body that is asked for while it is being
 * inferred has no result.
 */
internal object RattleInferenceCache {
    private class Cached(val structure: Long, val body: Long, val result: RattleInferenceResult)

    private val KEY = Key.create<Cached>("rattle.types.inference")

    /**
     * The body that [element] is a part of: the nearest function around its block or parameters, the value of
     * a constant or a static, or an expression where a constant is wanted. An element of a macro expansion
     * belongs to the body of the call.
     */
    fun ownerOf(element: PsiElement): PsiElement? {
        var current: PsiElement? = element
        var child: PsiElement? = null
        while (current != null) {
            when (current) {
                // What a call in the place of an expression, a statement, a pattern or a type expands to is
                // parsed inside a function that stands for nothing: the code belongs to the body of the call.
                is RattleFnItem -> if ((child is RattleBlock || child is RattleValueParamList) && !wrapsExpansion(current)) return current
                is RattleConstItem, is RattleStaticItem -> if (child is RattleExpr) return current
                is RattleArrayType, is RattleConstArg, is RattleEnumVariant, is RattleConstParam -> if (child is RattleExpr) return child
                is RattleAttribute, is RattleContractClause -> return null
            }
            child = current
            current = if (current is PsiFile) current.context else current.parent
        }
        return null
    }

    private fun wrapsExpansion(function: RattleFnItem): Boolean {
        val file = function.parent as? PsiFile ?: return false
        val call = file.context as? RattleMacroCall ?: return false
        return call.parent !is RattleMacroItem
    }

    /** Drops the result that is kept for [owner]. A batch that infers every body of a project keeps none of them. */
    fun forget(owner: PsiElement) = owner.putUserData(KEY, null)

    fun inferenceOf(element: PsiElement): RattleInferenceResult? {
        val owner = ownerOf(element) ?: return null
        val project = owner.project
        // The tracker has to listen before the first result is kept.
        RattleChangeTracker.getInstance(project)
        val db = RattlePsiDatabase.getInstance(project)
        val structure = RattleChangeTracker.declarationsStamp(project)
        val body = RattleChangeTracker.bodyStamp(owner)
        owner.getUserData(KEY)?.takeIf { it.structure == structure && it.body == body }?.let { return it.result }
        val result = RecursionManager.doPreventingRecursion(owner, false) { RattleBodyWalker(db, owner).run() } ?: return null
        owner.putUserData(KEY, Cached(structure, body, result))
        return result
    }
}
