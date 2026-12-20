package com.anthropic.rattle.ide.rattle.types.psi

import com.anthropic.rattle.ide.rattle.psi.RattleImplItem
import com.anthropic.rattle.ide.rattle.psi.RattleNamedElement
import com.anthropic.rattle.ide.rattle.psi.RattlePath
import com.anthropic.rattle.ide.rattle.resolve.RattlePathResolution
import com.anthropic.rattle.ide.rattle.types.ItemOwner
import com.anthropic.rattle.ide.rattle.types.TraitRef
import com.anthropic.rattle.ide.rattle.types.TyFingerprint
import com.anthropic.rattle.ide.rattle.types.solve.Certainty
import com.anthropic.rattle.ide.rattle.types.Ty
import com.anthropic.rattle.ide.rattle.types.infer.InferenceContext
import com.anthropic.rattle.ide.rattle.types.lookup.AssocItemResult
import com.anthropic.rattle.ide.rattle.types.solve.ImplSource
import com.anthropic.rattle.ide.rattle.types.solve.ParamEnv
import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiElement

/**
 * What a path through a type names where no body has said it: `I::Item` in a signature, `Self::Output` in an
 * impl, `Square::SIDES`, a type in a `where` clause, a field or an alias, and a type that is written inside
 * a body. The bounds are those of the declaration around the path, and nothing is inferred.
 */
internal object RattleTypePaths {
    /** The member that the last name of [path] is: the impl's own first where the impl is known, then the trait's. */
    fun targetsOf(path: RattlePath): List<PsiElement> {
        val name = path.referenceName ?: return emptyList()
        val db = RattlePsiDatabase.getInstance(path.project)
        val names = db.names
        if (names.resolvePath(path) != RattlePathResolution.TypeRelative) return emptyList()
        val view = db.viewFor(path)
        val def = db.genericOwner(path)?.let(db::defOf)
        val env = ParamEnv.of(view, def?.let { view.generics(it).predicates } ?: emptyList(), names.importedNamedImpls(path).map(::ImplPsiDef))
        val cx = InferenceContext(view, env, RattleLookupScope(view, path)).also { it.solver.checkCanceled = { ProgressManager.checkCanceled() } }
        val lowering = RattleTypeLowering(db, view, { cx.newVar() }) { base, member, own -> cx.members.assocType(base, member, own) }

        // `ByX::Name` and `Self::Name` in an impl: the impl's own member, and the one of its trait that it stands for.
        val qualifier = path.qualifier
        val impls = when (val resolved = qualifier?.let(names::resolvePath)) {
            is RattlePathResolution.Resolved -> resolved.targets.filterIsInstance<RattleImplItem>()
            is RattlePathResolution.SelfType -> listOfNotNull(resolved.owner as? RattleImplItem)
            else -> emptyList()
        }
        for (impl in impls) {
            val own = memberOf(db, impl, name)
            val trait = db.implData(ImplPsiDef(impl)).traitRef?.let { inTrait(db, it, name) }
            if (own != null || trait != null) return listOfNotNull(own, trait)
        }

        val base = qualifier?.let(lowering::lowerPath) ?: path.typeQualifier?.typeRef?.let(lowering::lower) ?: return emptyList()
        val known = cx.shallowResolve(base)
        if (known is Ty.Unknown) return emptyList()
        // A variant through `Self` or an alias.
        if (known is Ty.Adt) {
            val data = view.adtData(known.def)
            if (!data.isStruct) data.variants.firstOrNull { it.name == name }?.def?.psi?.let { return listOf(it) }
        }
        return when (val found = cx.members.assocItem(known, name)) {
            is AssocItemResult.Found -> {
                val pick = found.pick
                val trait = (pick.owner as? ItemOwner.Trait)?.def
                val own = if (trait == null) null else implMember(cx, cx.solver.traitRefWithFreshArgs(trait, known), name)
                listOfNotNull(own, pick.def.psi).distinct()
            }
            is AssocItemResult.Ambiguous -> found.candidates.mapNotNull { it.def.psi }
            AssocItemResult.NotFound -> emptyList()
        }
    }

    /**
     * What may follow `Type::`, `<Type>::`, or `<Type as Trait>::`: the variants of an enum, the members of
     * the type's own impls, of the traits that bound it, and of the traits in scope that it implements. A name
     * that several of them have is listed once, for the first. Empty for what is no type that is known, as a
     * module.
     */
    fun membersOf(path: RattlePath): List<PsiElement> {
        val db = RattlePsiDatabase.getInstance(path.project)
        val names = db.names
        val view = db.viewFor(path)
        val def = db.genericOwner(path)?.let(db::defOf)
        val env = ParamEnv.of(view, def?.let { view.generics(it).predicates } ?: emptyList(), names.importedNamedImpls(path).map(::ImplPsiDef))
        val cx = InferenceContext(view, env, RattleLookupScope(view, path)).also { it.solver.checkCanceled = { ProgressManager.checkCanceled() } }
        val lowering = RattleTypeLowering(db, view, { cx.newVar() }) { base, member, own -> cx.members.assocType(base, member, own) }

        val members = LinkedHashMap<String, PsiElement>()
        fun add(element: PsiElement?) {
            val name = (element as? RattleNamedElement)?.name ?: return
            members.putIfAbsent(name, element)
        }
        fun addAll(owner: PsiElement?) = owner?.let { names.membersOf(it).forEach(::add) }

        val typeQualifier = path.typeQualifier
        if (typeQualifier?.traitRef != null) {
            val trait = db.traitNamedBy(typeQualifier.traitRef!!)
            if (trait != null) {
                addAll(trait.psi)
                val self = typeQualifier.typeRef?.let(lowering::lower) ?: cx.newVar()
                val bound = lowering.lowerTraitPath(typeQualifier.traitRef!!, self)?.bound?.traitRef(self)
                if (bound != null) {
                    for (reached in com.anthropic.rattle.ide.rattle.types.solve.elaborate(view, listOf(com.anthropic.rattle.ide.rattle.types.Predicate.Trait(bound))).traits) {
                        addAll(reached.trait.psi)
                    }
                }
            }
            return members.values.toList()
        }

        val qualifier = if (typeQualifier != null) null else path.qualifier ?: path
        // `ByX::`, and `Self::` in an impl: the members of the impl first.
        if (qualifier != null) {
            when (val resolved = names.resolvePath(qualifier)) {
                is RattlePathResolution.Resolved -> resolved.targets.filterIsInstance<RattleImplItem>().forEach { addAll(it) }
                is RattlePathResolution.SelfType -> addAll(resolved.owner as? RattleImplItem)
                else -> {}
            }
        }
        val lowered = qualifier?.let { lowering.lowerPath(it, useDefaults = false) }
            ?: typeQualifier?.typeRef?.let(lowering::lower)
            ?: return members.values.toList()
        val known = cx.shallowResolve(lowered)
        if (known is Ty.Unknown || known is Ty.Infer) return members.values.toList()
        if (known is Ty.Adt) {
            val data = view.adtData(known.def)
            if (!data.isStruct) data.variants.forEach { add(it.def.psi) }
        }
        TyFingerprint.of(known)?.let { key ->
            for (impl in view.inherentImpls(key)) if (view.implData(impl).unsizedTrait == null) addAll(impl.psi)
        }
        for (bound in env.traits) if (cx.shallowResolve(bound.selfTy) == known) addAll(bound.trait.psi)
        for (trait in names.traitsInScope(path, null)) {
            ProgressManager.checkCanceled()
            if (cx.solver.implements(known, TraitPsiDef(trait)) != Certainty.NO) addAll(trait)
        }
        return members.values.toList()
    }

    /** The member called [name] of the impl that the solver takes for the bound, if it takes an impl and the impl has it. */
    fun implMember(cx: InferenceContext, traitRef: TraitRef, name: String): PsiElement? {
        val impl = (cx.solver.sourceOf(traitRef) as? ImplSource.Impl)?.impl?.psi as? RattleImplItem ?: return null
        return memberOf(cx.db as? RattlePsiDatabase.CrateView ?: return null, impl, name)
    }

    private fun memberOf(view: RattlePsiDatabase.CrateView, impl: RattleImplItem, name: String): PsiElement? = memberOf(view.db, impl, name)

    private fun memberOf(db: RattlePsiDatabase, impl: RattleImplItem, name: String): PsiElement? =
        db.names.membersOf(impl).firstOrNull { (it as? RattleNamedElement)?.name == name }

    /** The member called [name] of the trait of a bound, or of a supertrait for an associated type. */
    private fun inTrait(db: RattlePsiDatabase, traitRef: TraitRef, name: String): PsiElement? {
        val data = db.traitData(traitRef.trait)
        (data.methods[name] ?: data.consts[name])?.psi?.let { return it }
        return db.findAssoc(traitRef, name)?.first?.psi
    }
}
