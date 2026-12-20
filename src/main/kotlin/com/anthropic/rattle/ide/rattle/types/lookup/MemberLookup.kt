package com.anthropic.rattle.ide.rattle.types.lookup

import com.anthropic.rattle.ide.rattle.types.AssocTypeDef
import com.anthropic.rattle.ide.rattle.types.CallableDef
import com.anthropic.rattle.ide.rattle.types.ConstDef
import com.anthropic.rattle.ide.rattle.types.DefId
import com.anthropic.rattle.ide.rattle.types.FieldDef
import com.anthropic.rattle.ide.rattle.types.FnDef
import com.anthropic.rattle.ide.rattle.types.ImplDef
import com.anthropic.rattle.ide.rattle.types.InferKind
import com.anthropic.rattle.ide.rattle.types.ItemOwner
import com.anthropic.rattle.ide.rattle.types.Predicate
import com.anthropic.rattle.ide.rattle.types.Substitution
import com.anthropic.rattle.ide.rattle.types.TraitDef
import com.anthropic.rattle.ide.rattle.types.TraitRef
import com.anthropic.rattle.ide.rattle.types.Ty
import com.anthropic.rattle.ide.rattle.types.TyFingerprint
import com.anthropic.rattle.ide.rattle.types.VariantDef
import com.anthropic.rattle.ide.rattle.types.infer.InferenceContext
import com.anthropic.rattle.ide.rattle.types.ImplData
import com.anthropic.rattle.ide.rattle.types.solve.Certainty
import com.anthropic.rattle.ide.rattle.types.solve.elaborate

/** A field that `value.name` reaches. [field] is null for a tuple's element. */
class FieldPick(
    val field: FieldDef?,
    val ty: Ty,
    /** The struct or tuple that has the field, after the dereferences. */
    val owner: Ty,
    /** The type of the place before each automatic dereference. */
    val derefs: List<Ty>,
)

/** What `Type::name` or `<Type as Trait>::name` names. */
class AssocItemPick(
    /** A [FnDef], a [ConstDef] or an [AssocTypeDef]. */
    val def: DefId,
    /** The impl or the trait that declares it. */
    val owner: ItemOwner,
    val selfTy: Ty,
)

sealed class AssocItemResult {
    class Found(val pick: AssocItemPick) : AssocItemResult()
    class Ambiguous(val candidates: List<AssocItemPick>) : AssocItemResult()
    data object NotFound : AssocItemResult()
}

/**
 * Fields, and the members that a path names.
 *
 * A field is looked for on the place and then on each automatic dereference of it. For `Type::name` the
 * type's own impls come first, then the traits that bound a type parameter, and then the traits in scope
 * that the type may implement. An enum's variant is the name resolver's to find, since it is no member.
 */
class MemberLookup(private val cx: InferenceContext) {
    private val db get() = cx.db

    /** `receiver.name`, where the name is a field's or a tuple index. */
    fun field(receiver: Ty, name: String): FieldPick? {
        val autoderef = cx.autoderef(receiver)
        val derefs = ArrayList<Ty>()
        while (true) {
            val ty = autoderef.current
            when (ty) {
                is Ty.Adt -> {
                    val data = db.adtData(ty.def)
                    val field = if (data.isStruct) data.structFields.firstOrNull { it.name == name } else null
                    if (field != null && cx.scope.isVisible(field.def)) {
                        val declared = Substitution.of(db.generics(ty.def), ty.args).apply(field.ty)
                        return FieldPick(field.def, cx.normalize(declared), ty, derefs)
                    }
                }
                is Ty.Tuple -> {
                    val element = name.toIntOrNull()?.let { ty.elements.getOrNull(it) }
                    if (element != null) return FieldPick(null, element, ty, derefs)
                }
                else -> {}
            }
            derefs.add(ty)
            autoderef.next() ?: return null
        }
    }

    /** Every field that `receiver.` could be followed by, the nearest first, for completion. */
    fun fields(receiver: Ty): List<FieldPick> = cx.table.probe {
        val result = ArrayList<FieldPick>()
        val names = HashSet<String>()
        val autoderef = cx.autoderef(receiver)
        val derefs = ArrayList<Ty>()
        do {
            val ty = autoderef.current
            if (ty is Ty.Adt) {
                val subst = Substitution.of(db.generics(ty.def), ty.args)
                for (field in db.adtData(ty.def).structFields) {
                    if (names.add(field.name) && cx.scope.isVisible(field.def)) {
                        result.add(FieldPick(field.def, cx.resolve(subst.apply(field.ty)), ty, derefs.toList()))
                    }
                }
            } else if (ty is Ty.Tuple) {
                for ((index, element) in ty.elements.withIndex()) {
                    if (names.add(index.toString())) result.add(FieldPick(null, cx.resolve(element), ty, derefs.toList()))
                }
            }
            derefs.add(ty)
        } while (autoderef.next() != null)
        result
    }

    /** The type that a struct literal or a pattern gives a variant's field, at the type's arguments. */
    fun variantFieldType(adt: Ty.Adt, variant: VariantDef, name: String): Ty? {
        val field = db.adtData(adt.def).variant(variant)?.field(name) ?: return null
        return cx.normalize(Substitution.of(db.generics(adt.def), adt.args).apply(field.ty))
    }

    /**
     * `Type::name`, `Self::name` or `T::name`: a function, a constant or an associated type.
     *
     * With several traits that fit, the path is ambiguous and needs `<Type as Trait>::name`.
     */
    fun assocItem(written: Ty, name: String): AssocItemResult {
        val selfTy = cx.shallowResolve(written)
        val found = ArrayList<AssocItemPick>(1)

        val key = TyFingerprint.of(selfTy)
        if (key != null) {
            val impls = db.inherentImpls(key)
            for (impl in impls) {
                val data = db.implData(impl)
                if (data.unsizedTrait != null) continue
                val def: DefId = data.methods[name] ?: data.consts[name] ?: continue
                if (!isInUse(impl, data, impls, name)) continue
                if (cx.scope.isVisible(def) && implMatches(impl, selfTy)) found.add(AssocItemPick(def, ItemOwner.Impl(impl), selfTy))
            }
        }
        if (found.isNotEmpty()) return result(found)

        // A parameter's bounds, a `dyn`'s traits and what an `impl Trait` promises need no import.
        for (trait in boundingTraits(selfTy)) {
            val def = memberOf(trait, name) ?: continue
            if (found.none { it.def == def }) found.add(AssocItemPick(def, ItemOwner.Trait(trait), selfTy))
        }
        if (found.isNotEmpty()) return result(found)

        val isOpen = selfTy is Ty.Infer && selfTy.kind == InferKind.GENERAL
        for (trait in cx.scope.traitsWithMember(name)) {
            val def = memberOf(trait, name) ?: continue
            if (isOpen || cx.solver.implements(selfTy, trait) != Certainty.NO) {
                found.add(AssocItemPick(def, ItemOwner.Trait(trait), selfTy))
            }
        }
        return result(found)
    }

    /**
     * The library has a second version of some members, which panics where the first has a precondition, and
     * a module sees one of them, by whether its operations are checked: `u64::max` names one function, as
     * `x.max(y)` calls one (`is_in_use` in `compiler/resolve/src/definitions/members.rt`).
     */
    private fun isInUse(impl: ImplDef, data: ImplData, rivals: Collection<ImplDef>, name: String): Boolean {
        val isChecked = cx.scope.checkedOperations
        if (data.isCheckedVersion) return isChecked
        if (!isChecked) return true
        return rivals.none { other ->
            other != impl && db.implData(other).let { it.isCheckedVersion && (it.methods.containsKey(name) || it.consts.containsKey(name)) }
        }
    }

    private fun result(found: List<AssocItemPick>): AssocItemResult = when (found.size) {
        0 -> AssocItemResult.NotFound
        1 -> AssocItemResult.Found(found[0])
        else -> AssocItemResult.Ambiguous(found)
    }

    /** `Trait::name` or `<Type as Trait>::name`: the trait's own member. */
    fun traitItem(trait: TraitDef, name: String, selfTy: Ty = cx.newVar()): AssocItemPick? {
        val def = memberOf(trait, name) ?: return null
        return AssocItemPick(def, ItemOwner.Trait(trait), selfTy)
    }

    /**
     * `ByX::name`, where `ByX` is the name of impls (`impl Ord for Point as ByX`): the member of the impl
     * with that name which has it, or else of its trait. Impls in one module may share a name, so the name
     * resolver passes all of them. In a type, the name itself stands for the impls' self type.
     */
    fun namedImplItem(impls: Collection<ImplDef>, name: String): AssocItemPick? {
        for (impl in impls) {
            val data = db.implData(impl)
            val def: DefId = data.methods[name] ?: data.consts[name] ?: continue
            return AssocItemPick(def, ItemOwner.Impl(impl), data.selfTy)
        }
        for (impl in impls) {
            val data = db.implData(impl)
            val trait = data.traitRef?.trait ?: continue
            val def = memberOf(trait, name) ?: continue
            return AssocItemPick(def, ItemOwner.Trait(trait), data.selfTy)
        }
        return null
    }

    /** `ByX::Name` in a type: the value that an impl with that name gives the associated type. */
    fun namedImplAssocType(impls: Collection<ImplDef>, name: String): Ty? {
        for (impl in impls) {
            val data = db.implData(impl)
            val assoc = data.traitRef?.let { db.traitData(it.trait).assocTypes[name] } ?: continue
            val value = data.assocTypes[assoc] ?: continue
            // The name stands for a type with no parameters of its own, so the value is as it is written.
            return cx.normalize(value.ty)
        }
        return null
    }

    private fun memberOf(trait: TraitDef, name: String): DefId? {
        val data = db.traitData(trait)
        return data.methods[name] ?: data.consts[name] ?: data.assocTypes[name]
    }

    /**
     * `Type::Name` in a type: the associated type of the trait that bounds the type or that it implements,
     * replaced by its value where that is known. The lowering asks this for `T::Item` and `Self::Output`.
     */
    fun assocType(selfTy: Ty, name: String, ownArgs: List<Ty> = emptyList()): Ty? {
        val pick = (assocItem(selfTy, name) as? AssocItemResult.Found)?.pick ?: return null
        val assoc = pick.def as? AssocTypeDef ?: return null
        val trait = (pick.owner as? ItemOwner.Trait)?.def ?: return null
        // The bound that lends the name also says which arguments its trait has.
        val bound = cx.env.traitsOf(trait).firstOrNull { cx.shallowResolve(it.selfTy) == cx.shallowResolve(selfTy) }
        val traitRef = bound ?: cx.solver.traitRefWithFreshArgs(trait, selfTy)
        return cx.normalize(Ty.Projection(assoc, traitRef.args + ownArgs))
    }

    /**
     * The type of a function's name as a value: its definition at fresh arguments, with [explicit] for its
     * own parameters and a goal for each bound. For `T::function` on a type parameter the bound decides the
     * trait's other arguments (`follow_bound`).
     */
    fun instantiateFn(
        def: CallableDef,
        owner: ItemOwner = (def as? FnDef)?.let { db.fnSignature(it).owner } ?: ItemOwner.Free,
        selfTy: Ty? = null,
        explicit: List<Ty> = emptyList(),
        cause: Any? = null,
    ): Ty.FnDef {
        val generics = db.generics(def)
        val args = ArrayList<Ty>(generics.params.size)
        var traitRef: TraitRef? = null
        when (owner) {
            is ItemOwner.Impl -> {
                val implGenerics = db.generics(owner.def)
                val parent = cx.table.freshArgs(implGenerics)
                if (selfTy != null) {
                    cx.unify(Substitution(implGenerics.params, parent).apply(db.implData(owner.def).selfTy), selfTy)
                }
                args.addAll(parent)
            }
            is ItemOwner.Trait -> {
                val arity = db.generics(owner.def).params.size
                for (i in 0 until arity) args.add(if (i == 0 && selfTy != null) selfTy else cx.newVar())
                if (args.isNotEmpty()) traitRef = TraitRef(owner.def, args.toList())
            }
            ItemOwner.Free -> {}
        }
        while (args.size > generics.parentCount) args.removeAt(args.size - 1)
        while (args.size < generics.parentCount) args.add(cx.newVar())
        for (i in generics.parentCount until generics.params.size) {
            args.add(explicit.getOrNull(i - generics.parentCount) ?: cx.newVar())
        }
        if (traitRef != null && cx.shallowResolve(traitRef.selfTy) is Ty.Param) cx.solver.followAssumption(traitRef)
        cx.requireBounds(def, args, cause)
        return Ty.FnDef(def, args)
    }

    /** The type of a constant that a path names, at the `Self` of the path. */
    fun constType(def: ConstDef, selfTy: Ty? = null, cause: Any? = null): Ty {
        val data = db.constData(def)
        val generics = db.generics(def)
        if (generics.params.isEmpty()) return cx.normalize(data.ty, cause)
        val args = ArrayList<Ty>(generics.params.size)
        when (val owner = data.owner) {
            is ItemOwner.Impl -> {
                val implGenerics = db.generics(owner.def)
                val parent = cx.table.freshArgs(implGenerics)
                if (selfTy != null) {
                    cx.unify(Substitution(implGenerics.params, parent).apply(db.implData(owner.def).selfTy), selfTy)
                }
                args.addAll(parent)
            }
            is ItemOwner.Trait -> args.add(selfTy ?: cx.newVar())
            ItemOwner.Free -> {}
        }
        while (args.size > generics.params.size) args.removeAt(args.size - 1)
        while (args.size < generics.params.size) args.add(cx.newVar())
        cx.requireBounds(def, args, cause)
        return cx.normalize(Substitution.of(generics, args).apply(data.ty), cause)
    }

    /**
     * Whether an inherent impl is for this type. A path passes over a member whose impl's bound fails at the
     * type, whatever is inferred later, so a trait's member of that name is found instead.
     */
    private fun implMatches(impl: ImplDef, ty: Ty): Boolean = cx.table.probe {
        val generics = db.generics(impl)
        val args = cx.table.freshArgs(generics)
        val subst = Substitution(generics.params, args)
        cx.table.unify(subst.apply(db.implData(impl).selfTy), ty) &&
            generics.predicates.none { cx.solver.evaluate(subst.apply(it)) == Certainty.NO }
    }

    private fun boundingTraits(ty: Ty): List<TraitDef> = when (ty) {
        is Ty.Param, is Ty.Projection -> cx.env.traits.filter { cx.shallowResolve(it.selfTy) == ty }.map { it.trait }
        is Ty.Dyn -> elaborate(db, ty.bounds.map { Predicate.Trait(it.traitRef(ty)) }).traits.map { it.trait }
        is Ty.Opaque -> {
            val subst = Substitution.of(db.generics(ty.def), ty.args)
            elaborate(db, db.opaqueData(ty.def).bounds.map { Predicate.Trait(subst.apply(it).traitRef(ty)) }).traits.map { it.trait }
        }
        else -> emptyList()
    }
}
