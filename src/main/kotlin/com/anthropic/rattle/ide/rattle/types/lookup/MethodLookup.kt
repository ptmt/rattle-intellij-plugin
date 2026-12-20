package com.anthropic.rattle.ide.rattle.types.lookup

import com.anthropic.rattle.ide.rattle.types.Access
import com.anthropic.rattle.ide.rattle.types.AdtDef
import com.anthropic.rattle.ide.rattle.types.FnDef
import com.anthropic.rattle.ide.rattle.types.FnSig
import com.anthropic.rattle.ide.rattle.types.FormKind
import com.anthropic.rattle.ide.rattle.types.ImplData
import com.anthropic.rattle.ide.rattle.types.ImplDef
import com.anthropic.rattle.ide.rattle.types.InferKind
import com.anthropic.rattle.ide.rattle.types.ItemOwner
import com.anthropic.rattle.ide.rattle.types.LangItem
import com.anthropic.rattle.ide.rattle.types.Predicate
import com.anthropic.rattle.ide.rattle.types.Receiver
import com.anthropic.rattle.ide.rattle.types.Substitution
import com.anthropic.rattle.ide.rattle.types.TraitDef
import com.anthropic.rattle.ide.rattle.types.TraitRef
import com.anthropic.rattle.ide.rattle.types.Ty
import com.anthropic.rattle.ide.rattle.types.TyFingerprint
import com.anthropic.rattle.ide.rattle.types.infer.InferenceContext
import com.anthropic.rattle.ide.rattle.types.solve.Certainty
import com.anthropic.rattle.ide.rattle.types.solve.elaborate

/** The method that a call names, and how its receiver gets to it. */
class MethodPick(
    val method: FnDef,
    /** The impl or the trait that declares [method]. */
    val owner: ItemOwner,
    /** The `Self` for which the method is taken. */
    val selfTy: Ty,
    /** The receiver's type as the method takes it, after the dereferences and the borrow. */
    val receiverTy: Ty,
    /** The type of the place before each automatic dereference, the written receiver's first. */
    val derefs: List<Ty>,
    /** How the place is borrowed for the method, if it is. */
    val autoref: Access?,
    /** Whether the receiver is the slice, the text or the `dyn` that the place lends, as in `vec.len()`. */
    val isUnsized: Boolean,
)

sealed class MethodLookupResult {
    class Found(val pick: MethodPick) : MethodLookupResult()

    /** Several methods take the receiver in the same way, and the compiler asks for a path. */
    class Ambiguous(val candidates: List<FnDef>) : MethodLookupResult()

    /**
     * One of the methods that the language itself gives a pinned pointer (`as_mut`, `as_ref`, `set`,
     * `into_ref`, `get_mut`, `get_ref`), since `Pin` is only an alias. It has no declaration to go to.
     */
    class Pinned(val method: PinMethod, val params: List<Ty>, val ret: Ty) : MethodLookupResult()

    data object NotFound : MethodLookupResult()

    /** The receiver's type is not known yet, so no method may be picked: an inherent one would come first. */
    data object Unknown : MethodLookupResult()
}

/** The methods of a pinned pointer itself (`compiler/typeck/src/checker/methods/pinned.rt`). */
enum class PinMethod { AS_MUT, AS_REF, SET, INTO_REF, GET_MUT, GET_REF }

/** A picked method at the types of one call. */
class MethodCallee(
    val pick: MethodPick,
    /** The types for the parameters of the method's generics, its impl's or trait's first. */
    val args: List<Ty>,
    /** The parameters' types, the receiver's first. */
    val params: List<Ty>,
    val ret: Ty,
    /** `Self: Trait<..>` for a trait's method. The solver's choice for it is the impl that runs. */
    val traitRef: TraitRef?,
)

/**
 * Method lookup, in the compiler's order (`compiler/typeck/src/checker/methods.rt` and `methods/search.rt`,
 * `probing.rt`, `pointers.rt`).
 *
 * The receiver is a place, which is dereferenced step by step ([Autoderef]). Each step tries, in order:
 *
 * 1. a method that takes `self` in the pointer that the place is, as `self: Box<Self>` and `self: &Rc<Self>` do;
 * 2. if the place is a reference, a slice or a `dyn` pointer: a method of what it points to that takes that
 *    kind of reference, or a trait's `self` method that is implemented for the reference itself;
 * 3. otherwise a method that takes the place by value;
 * 4. a method that takes a borrow of the place: `&`, then `&mut`, then `&pin mut`, then `pin self`;
 * 5. a method of the slice that an array lends, or of the shared form of a `&mut [T]` or a `&mut dyn`.
 *
 * In each of these an inherent method comes before any trait's. A type parameter's bounds and a `dyn`'s
 * traits lend their methods as inherent ones, with no import. Other trait methods are candidates only if
 * their trait is in scope ([com.anthropic.rattle.ide.rattle.types.infer.LookupScope]) and the type may
 * implement it. When no dereference is left, the place is taken as the slice or text that it holds
 * (`DerefSlice`, `DerefStr`), which is how `vec.len()` and `string.as_bytes()` are found: `[T]` and `str`
 * are not types, so their methods are those of the structs `&[T]` and `&str`, taken by value.
 *
 * Not modelled: the forms of one trait for `str` and `[T]` that an expected result picks among
 * (`probe_forms`), `impl dyn Trait` blocks, the shim for a boxed `dyn FnOnce`, and for a pinned pointer's own
 * methods ([PinMethod]) the exact rule for when a declared method comes before them.
 */
class MethodLookup(private val cx: InferenceContext) {
    private val db get() = cx.db

    /** A candidate: a method with a receiver. */
    private class Method(val def: FnDef, val sig: FnSig)

    private class Found(val method: Method, val selfTy: Ty, val receiverTy: Ty, val autoref: Access?)

    private class Probed(val method: Method, val selfTy: Ty)

    /** A pointer that holds a method's `self`, as `Box` does in `self: Box<Self>`. */
    private class Holder(val pointer: AdtDef, val isBorrowed: Boolean)

    /** Finds the method that `receiver.name(..)` calls. It binds nothing but what choosing `Deref` impls takes. */
    fun lookup(receiver: Ty, name: String): MethodLookupResult = Search(name).run(receiver)

    /** [lookup] and [instantiate], or null if there is no one method. */
    fun call(receiver: Ty, name: String, turbofish: List<Ty> = emptyList(), cause: Any? = null): MethodCallee? {
        val found = lookup(receiver, name) as? MethodLookupResult.Found ?: return null
        return instantiate(found.pick, turbofish, cause)
    }

    /**
     * The picked method at fresh types: variables for its parameters and its impl's or trait's, [turbofish]
     * for its own, the goals of its bounds, and its signature with the receiver made to fit.
     *
     * For a trait's method on a type parameter the bound decides the trait's other arguments, and elsewhere
     * the only impl that fits does (`follow_bound_of_receiver` in `methods.rt`).
     */
    fun instantiate(pick: MethodPick, turbofish: List<Ty> = emptyList(), cause: Any? = null): MethodCallee {
        val generics = db.generics(pick.method)
        val args = ArrayList<Ty>(generics.params.size)
        var traitRef: TraitRef? = null
        when (val owner = pick.owner) {
            is ItemOwner.Impl -> {
                val implGenerics = db.generics(owner.def)
                val parent = cx.table.freshArgs(implGenerics)
                val implSelf = Substitution(implGenerics.params, parent).apply(db.implData(owner.def).selfTy)
                cx.unify(implSelf, pick.selfTy)
                args.addAll(parent)
            }
            is ItemOwner.Trait -> {
                val arity = db.generics(owner.def).params.size
                for (i in 0 until arity) args.add(if (i == 0) pick.selfTy else cx.newVar())
                traitRef = TraitRef(owner.def, args.toList())
            }
            ItemOwner.Free -> {}
        }
        while (args.size > generics.parentCount) args.removeAt(args.size - 1)
        while (args.size < generics.parentCount) args.add(cx.newVar())
        for (i in generics.parentCount until generics.params.size) {
            args.add(turbofish.getOrNull(i - generics.parentCount) ?: cx.newVar())
        }

        if (traitRef != null) {
            if (cx.shallowResolve(pick.selfTy) is Ty.Param) cx.solver.followAssumption(traitRef)
            else if (traitRef.args.size > 1) cx.solver.deduce(traitRef)
        }
        cx.requireBounds(pick.method, args, cause)

        val subst = Substitution.of(generics, args)
        val sig = db.fnSignature(pick.method)
        val params = sig.params.map { cx.normalize(subst.apply(it), cause) }
        val ret = cx.normalize(subst.apply(sig.ret), cause)
        // A `pin self` is declared as `Self` but passed by address, so it is not made to fit.
        if (params.isNotEmpty() && pick.autoref != Access.OWNING && pick.autoref != Access.OWNING_PINNED) {
            cx.table.unify(params[0], pick.receiverTy)
        }
        return MethodCallee(pick, args, params, ret, traitRef)
    }

    /**
     * Every method that a call on this receiver could name, for completion. A name that several steps have
     * gives the one that lookup picks.
     */
    fun candidates(receiver: Ty): List<MethodPick> {
        val names = LinkedHashSet<String>()
        cx.table.probe {
            val places = ArrayList<Ty>()
            val autoderef = cx.autoderef(receiver)
            do {
                places.add(autoderef.current)
            } while (autoderef.next() != null)
            cx.unsizedTarget(autoderef.current)?.let { target ->
                places.add(target)
                cx.asWide(target)?.let { (kind, element) ->
                    Coercion.lentAs(kind, Access.SHARED)?.let { cx.wide(it, element) }?.let(places::add)
                }
            }
            for (place in places) {
                val ty = cx.shallowResolve(place)
                for (owner in listOf(ty, (ty as? Ty.Ref)?.pointee?.let(cx::shallowResolve), referent(ty)?.first)) {
                    if (owner == null) continue
                    TyFingerprint.of(owner)?.let { key ->
                        for (impl in db.inherentImpls(key)) names.addAll(db.implData(impl).methods.keys)
                    }
                    for (trait in boundingTraits(owner)) names.addAll(db.traitData(trait).methods.keys)
                }
            }
        }
        for (trait in cx.scope.traitsInScope()) names.addAll(db.traitData(trait).methods.keys)
        val result = ArrayList<MethodPick>()
        for (name in names) {
            val found = cx.table.probe { lookup(receiver, name) }
            if (found is MethodLookupResult.Found) result.add(found.pick)
        }
        return result
    }

    // ---- what a type is, for lookup ----------------------------------------------------------------------

    /** What a reference or a `dyn` reference points to (`referent` in `methods.rt`). */
    private fun referent(written: Ty): Pair<Ty, Access>? {
        val ty = cx.shallowResolve(written)
        if (ty is Ty.Ref) return cx.shallowResolve(ty.pointee) to ty.access
        val (kind, target) = cx.asWide(ty) ?: return null
        val objectTy = cx.shallowResolve(target) as? Ty.Dyn ?: return null
        return when (kind) {
            LangItem.REF_DYN -> objectTy to Access.SHARED
            LangItem.MUT_DYN -> objectTy to Access.UNIQUE
            LangItem.PIN_DYN -> objectTy to Access.PINNED
            else -> null
        }
    }

    /** The kind of a slice, of text or of a reference to a `dyn` (`wide_access` in `sizes.rt`). */
    private fun wideAccess(ty: Ty): Access? = when (cx.langOf(cx.shallowResolve(ty))) {
        LangItem.REF_DYN, LangItem.REF_SLICE, LangItem.REF_STR -> Access.SHARED
        LangItem.MUT_DYN, LangItem.MUT_SLICE -> Access.UNIQUE
        else -> null
    }

    /** The shared form of a `&mut [T]` or a `&mut dyn`. Anything else is itself. */
    private fun asShared(reference: Ty): Ty {
        val (kind, target) = cx.asWide(reference) ?: return reference
        return when (kind) {
            LangItem.MUT_SLICE -> cx.wide(LangItem.REF_SLICE, target)
            LangItem.MUT_DYN -> cx.wide(LangItem.REF_DYN, target)
            else -> null
        } ?: reference
    }

    private fun isGeneralVar(ty: Ty): Boolean {
        val resolved = cx.shallowResolve(ty)
        return resolved is Ty.Infer && resolved.kind == InferKind.GENERAL
    }

    /** The traits that bound a type parameter, a `dyn` or a returned `impl Trait`, with their supertraits. */
    private fun boundingTraits(ty: Ty): List<TraitDef> = when (ty) {
        is Ty.Param -> cx.env.traits.filter { cx.shallowResolve(it.selfTy) == ty }.map { it.trait }
        is Ty.Dyn -> elaborate(db, ty.bounds.map { Predicate.Trait(it.traitRef(ty)) }).traits.map { it.trait }
        is Ty.Opaque -> {
            val subst = Substitution.of(db.generics(ty.def), ty.args)
            val bounds = db.opaqueData(ty.def).bounds.map { Predicate.Trait(subst.apply(it).traitRef(ty)) }
            elaborate(db, bounds).traits.map { it.trait }
        }
        else -> emptyList()
    }

    private fun implMatches(impl: ImplDef, data: ImplData, ty: Ty): Boolean = cx.table.probe {
        val generics = db.generics(impl)
        val args = cx.table.freshArgs(generics)
        cx.table.unify(Substitution(generics.params, args).apply(data.selfTy), ty)
    }

    /** Whether an inherent impl's bounds can't hold at this type, whatever is inferred later (`fails_impl`). */
    private fun implFails(impl: ImplDef, ty: Ty): Boolean = cx.table.probe {
        val generics = db.generics(impl)
        val args = cx.table.freshArgs(generics)
        val subst = Substitution(generics.params, args)
        !cx.table.unify(subst.apply(db.implData(impl).selfTy), ty) ||
            generics.predicates.any { cx.solver.evaluate(subst.apply(it)) == Certainty.NO }
    }

    // ---- one lookup ---------------------------------------------------------------------------------------

    private inner class Search(val name: String) {
        /** The methods of this name that the traits in scope lend. */
        private val inScope: List<Method> = cx.scope.traitsWithMember(name).mapNotNull { trait ->
            val def = db.traitData(trait).methods[name] ?: return@mapNotNull null
            val sig = db.fnSignature(def)
            if (sig.receiver != null && cx.scope.isVisible(def)) Method(def, sig) else null
        }

        private var ambiguity: List<FnDef>? = null

        fun run(receiver: Ty): MethodLookupResult {
            var place = cx.shallowResolve(receiver)
            var isUnsized = false
            val derefs = ArrayList<Ty>()
            val seen = ArrayList<Ty>()
            while (derefs.size <= Autoderef.MAX_STEPS) {
                val ty = cx.shallowResolve(place)
                // An unknown type's inherent methods aren't known yet, and they come before any trait's.
                if (ty is Ty.Unknown || isGeneralVar(ty)) return MethodLookupResult.Unknown
                if (referent(ty)?.first?.let(::isGeneralVar) == true) return MethodLookupResult.Unknown

                val found = if (isUnsized) searchUnsized(ty) else search(ty)
                ambiguity?.let { return MethodLookupResult.Ambiguous(it) }
                // A pinned pointer's own method comes first, unless the library declares that very method, or
                // the one found takes the pointer by value where the pointer's would borrow it (`comes_before`
                // in `compiler/typeck/src/checker/methods/pinned.rt`).
                val comesBefore = found != null && (
                    (db.isLibrary(found.method.def) && pinnedBy(found.selfTy) != null) ||
                        (name in LENDING_PIN_METHODS && pinnedBy(found.receiverTy) != null)
                    )
                if (!comesBefore) pinMethod(ty)?.let { return it }
                if (found != null) {
                    val owner = found.method.sig.owner
                    return MethodLookupResult.Found(
                        MethodPick(found.method.def, owner, found.selfTy, found.receiverTy, derefs, found.autoref, isUnsized)
                    )
                }

                val resolved = cx.resolve(ty)
                if (resolved in seen) break
                seen.add(resolved)
                val next = Autoderef.step(cx, ty)
                if (next != null) {
                    place = next.ty
                } else if (!isUnsized) {
                    place = cx.unsizedTarget(ty) ?: break
                    isUnsized = true
                } else {
                    break
                }
                derefs.add(ty)
            }
            return MethodLookupResult.NotFound
        }

        /** What a pinned pointer of this type pins: `&pin mut T`, `&pin const T` or a pinned box. */
        private fun pinnedBy(written: Ty): Ty? {
            val ty = cx.shallowResolve(written)
            return (ty as? Ty.Ref)?.takeIf { it.access == Access.PINNED }?.pointee ?: cx.asSharedPin(ty) ?: pinnedBox(ty)
        }

        private fun pinnedBox(ty: Ty): Ty? = (ty as? Ty.Adt)?.takeIf { adt ->
            db.form(adt.def, FormKind.DYN)?.let { db.langItemOf(it) } == LangItem.PIN_BOX_DYN
        }?.args?.firstOrNull()

        private fun pinMethod(ty: Ty): MethodLookupResult.Pinned? {
            // What is pinned, and whether the pointer is unique, shared or a box.
            val unique = (ty as? Ty.Ref)?.takeIf { it.access == Access.PINNED }?.pointee
            val shared = cx.asSharedPin(ty)
            val boxed = pinnedBox(ty)
            val target = unique ?: shared ?: boxed ?: return null
            val pinnedRef = Ty.Ref(Access.PINNED, target)
            val sharedPin = cx.langAdt(LangItem.PIN_REF, Ty.ref(target)) ?: Ty.ref(target)
            fun pinned(method: PinMethod, ret: Ty, vararg more: Ty) = MethodLookupResult.Pinned(method, listOf(ty) + more, ret)
            return when {
                name == "as_ref" -> pinned(PinMethod.AS_REF, sharedPin)
                shared != null -> if (name == "get_ref") pinned(PinMethod.GET_REF, Ty.ref(target)) else null
                name == "as_mut" -> pinned(PinMethod.AS_MUT, pinnedRef)
                name == "set" -> pinned(PinMethod.SET, Ty.Unit, target)
                boxed != null -> null
                name == "into_ref" -> pinned(PinMethod.INTO_REF, sharedPin)
                name == "get_mut" -> pinned(PinMethod.GET_MUT, Ty.refMut(target))
                else -> null
            }
        }

        /** The visible methods of the type's own impls, and then those of the traits that bound it. */
        private fun inherentMethods(written: Ty): List<Method> {
            val ty = cx.shallowResolve(written)
            val result = ArrayList<Method>(1)
            val key = TyFingerprint.of(ty)
            if (key != null) {
                val impls = db.inherentImpls(key)
                for (impl in impls) {
                    val data = db.implData(impl)
                    // An impl for `str` or `[T]` is found only through its trait.
                    if (data.unsizedTrait != null) continue
                    val def = data.methods[name] ?: continue
                    val sig = db.fnSignature(def)
                    if (sig.receiver == null || !cx.scope.isVisible(def)) continue
                    if (!isInUse(impl, data, impls) || !implMatches(impl, data, ty)) continue
                    result.add(Method(def, sig))
                }
            }
            for (trait in boundingTraits(ty)) {
                val def = db.traitData(trait).methods[name] ?: continue
                if (result.any { it.def == def }) continue
                val sig = db.fnSignature(def)
                if (sig.receiver != null) result.add(Method(def, sig))
            }
            return result
        }

        /**
         * The library has a second version of some members, which panics where the first has a
         * precondition. A module sees one of them, by whether its operations are checked (`is_in_use` in
         * `compiler/resolve/src/definitions/members.rt`).
         */
        private fun isInUse(impl: ImplDef, data: ImplData, rivals: Collection<ImplDef>): Boolean {
            val isChecked = cx.scope.checkedOperations
            if (data.isCheckedVersion) return isChecked
            if (!isChecked) return true
            return rivals.none { other ->
                other != impl && db.implData(other).let { it.isCheckedVersion && it.methods.containsKey(name) }
            }
        }

        private fun holderOf(method: Method): Holder? {
            if (method.sig.receiver != Receiver.Value) return null
            val first = method.sig.params.firstOrNull() ?: return null
            val holder = when (first) {
                is Ty.Adt -> Holder(first.def, false)
                is Ty.Ref -> (first.pointee as? Ty.Adt)?.let { Holder(it.def, true) } ?: return null
                else -> return null
            }
            // A plain `self` whose `Self` is that struct is held by nothing.
            val owner = method.sig.owner
            if (owner is ItemOwner.Impl && sameHead(db.implData(owner.def).selfTy, first)) return null
            return holder
        }

        private fun sameHead(a: Ty, b: Ty): Boolean = when {
            a is Ty.Adt && b is Ty.Adt -> a.def == b.def
            a is Ty.Ref && b is Ty.Ref -> a.access == b.access
            else -> false
        }

        /** Whether a method takes `self` in this pointer or its form for a `dyn`, or with null in none. */
        private fun takesSelfIn(method: Method, given: Holder?): Boolean {
            val own = holderOf(method)
            if (own == null || given == null) return own == null && given == null
            return own.isBorrowed == given.isBorrowed &&
                (own.pointer == given.pointer || db.form(own.pointer, FormKind.DYN) == given.pointer)
        }

        /** A method whose impl's bounds fail gives way to a trait's, or to one behind `Deref` (`takes_inherent`). */
        private fun takesInherent(method: Method, ty: Ty, taken: Receiver, lenders: List<Method>): Boolean {
            if (method.sig.receiver != taken) return false
            val owner = method.sig.owner as? ItemOwner.Impl ?: return true
            if (db.generics(owner.def).predicates.isEmpty() || db.isLibrary(method.def)) return true
            if (lenders.isEmpty() && cx.implements(ty, LangItem.DEREF) == Certainty.NO) return true
            return !implFails(owner.def, ty)
        }

        /** The reference to `ty` that the methods that take a value would be given, if there are any. */
        private fun lentTo(methods: List<Method>, ty: Ty, taken: Receiver): Ty {
            if (taken is Receiver.Reference && (taken.access == Access.SHARED || taken.access == Access.UNIQUE) &&
                methods.any { it.sig.receiver == Receiver.Value }
            ) {
                return Ty.Ref(taken.access, ty)
            }
            return ty
        }

        /** The `Self` for which a trait's method takes a `ty` in this way: `ty`, or the reference to it. */
        private fun implementor(method: Method, ty: Ty, lent: Ty, taken: Receiver): Ty? {
            val owner = method.sig.owner as? ItemOwner.Trait ?: return null
            val declared = method.sig.receiver ?: return null
            val selfTy = when {
                declared == taken -> ty
                declared == Receiver.Value && taken is Receiver.Reference &&
                    (taken.access == Access.SHARED || taken.access == Access.UNIQUE) -> lent
                else -> return null
            }
            return if (cx.solver.implements(selfTy, owner.def) != Certainty.NO) selfTy else null
        }

        /** A method that takes a `ty` in this way. An inherent one comes before any trait's (`probe_in`). */
        private fun probe(
            ty: Ty,
            taken: Receiver,
            inherent: List<Method>,
            lenders: List<Method>,
            holder: Holder? = null,
        ): Probed? {
            var found: Probed? = null
            val rivals = ArrayList<FnDef>(0)
            for (method in inherent) {
                if (!takesSelfIn(method, holder) || !takesInherent(method, ty, taken, lenders)) continue
                if (found != null && found.method.def != method.def) rivals.add(method.def)
                if (found == null) found = Probed(method, ty)
            }
            if (found == null) {
                val lent = lentTo(lenders, ty, taken)
                for (method in lenders) {
                    if (!takesSelfIn(method, holder)) continue
                    val selfTy = implementor(method, ty, lent, taken) ?: continue
                    if (found != null && found.method.def != method.def) rivals.add(method.def)
                    if (found == null) found = Probed(method, selfTy)
                }
            }
            if (found != null && rivals.isNotEmpty()) {
                ambiguity = listOf(found.method.def) + rivals
                return null
            }
            return found
        }

        /** One step: the place itself, then a borrow of it, and then the slice or `dyn` that it lends (`search`). */
        private fun search(ty: Ty): Found? {
            searchPointee(ty, false)?.let { return it }
            if (ambiguity != null) return null

            val isPointer = referent(ty) != null || wideAccess(ty) != null
            if (isPointer) {
                probePointer(ty)?.let { return Found(it.method, it.selfTy, ty, null) }
                if (ambiguity != null) return null
            }
            val inherent = inherentMethods(ty)
            if (!isPointer && (inherent.isNotEmpty() || inScope.isNotEmpty())) {
                probe(ty, Receiver.Value, inherent, inScope)?.let { return Found(it.method, it.selfTy, ty, null) }
                if (ambiguity != null) return null
            }
            return searchByReference(ty, inherent)
        }

        private fun searchByReference(ty: Ty, inherent: List<Method>): Found? {
            searchPointee(ty, true)?.let { return it }
            if (ambiguity != null) return null
            if (inherent.isNotEmpty() || inScope.isNotEmpty()) {
                for (access in AUTOREFS) {
                    val probed = probe(ty, Receiver.Reference(access), inherent, inScope)
                    if (ambiguity != null) return null
                    if (probed != null) return Found(probed.method, probed.selfTy, Ty.Ref(access, ty), access)
                }
            }
            searchSharedPin(ty, inherent)?.let { return it }
            if (ambiguity != null) return null
            return searchLent(ty)
        }

        /** A method that takes this pointer or this reference to one, or that borrows this pointer (`search_pointee`). */
        private fun searchPointee(written: Ty, borrows: Boolean): Found? {
            val reference = written as? Ty.Ref
            val (pointer, isBorrowed) =
                if (reference != null && reference.access == Access.SHARED && !borrows) cx.shallowResolve(reference.pointee) to true
                else written to borrows
            if (pointer !is Ty.Adt) return null
            val pointee = heldBy(pointer) ?: return null
            if (isGeneralVar(pointee)) return null
            val holder = Holder(pointer.def, isBorrowed)
            val target = cx.shallowResolve(pointee)
            val probed = probe(target, Receiver.Value, inherentMethods(target), inScope, holder) ?: return null
            return if (borrows) Found(probed.method, probed.selfTy, Ty.ref(written), Access.SHARED)
            else Found(probed.method, probed.selfTy, written, null)
        }

        /** What a pointer holds: its first argument, if that is a `dyn` or the pointer has `Deref`. */
        private fun heldBy(pointer: Ty.Adt): Ty? {
            val first = pointer.args.firstOrNull() ?: return null
            if (cx.shallowResolve(first) is Ty.Dyn || cx.implements(pointer, LangItem.DEREF) != Certainty.NO) return first
            return cx.asSharedPin(pointer)
        }

        /** A method that takes `&pin const self`, for a place of its `Self` (`search_shared_pin`). */
        private fun searchSharedPin(ty: Ty, inherent: List<Method>): Found? {
            val pointer = db.langItem(LangItem.PIN_REF) as? AdtDef ?: return null
            val probed = probe(ty, Receiver.Value, inherent, inScope, Holder(pointer, false)) ?: return null
            return Found(probed.method, probed.selfTy, cx.langAdt(LangItem.PIN_REF, Ty.ref(ty)) ?: return null, Access.SHARED)
        }

        /** The methods of the slice that an array lends, and of what a slice or a `dyn` pointer lends again (`search_lent`). */
        private fun searchLent(ty: Ty): Found? {
            val (owner, target) = (ty as? Ty.Array)?.let { LangItem.MUT_SLICE to it.element } ?: cx.asWide(ty) ?: return null
            for (access in listOf(Access.SHARED, Access.UNIQUE)) {
                val kind = Coercion.lentAs(owner, access) ?: continue
                val lent = cx.wide(kind, target) ?: continue
                val probed = probePointer(lent)
                if (ambiguity != null) return null
                if (probed != null) return Found(probed.method, probed.selfTy, lent, access)
            }
            return null
        }

        /** A method whose receiver is this reference, slice or `dyn` reference (`probe_pointer`). */
        private fun probePointer(pointer: Ty): Probed? {
            val found = probeReferent(pointer)
            if (found != null || ambiguity != null || inScope.isEmpty()) return found
            return probeUnsized(pointer)
        }

        private fun probeReferent(pointer: Ty): Probed? {
            val pointee = referent(pointer)
            val selfTy = pointee?.first ?: pointer
            val taken = pointee?.let { Receiver.Reference(it.second) } ?: Receiver.Value
            val inherent = inherentMethods(selfTy)
            if (selfTy !is Ty.Dyn) {
                val found = probe(selfTy, taken, inherent, inScope)
                // No borrow pins a place for a method that takes a value, so only this step finds those.
                if (found == null && ambiguity == null && taken == Receiver.PINNED) {
                    return probe(pointer, Receiver.Value, emptyList(), inScope)
                }
                return found
            }
            // A `dyn` has only its own traits, but a pointer to one may have others.
            val own = probe(selfTy, taken, inherent, emptyList())
            if (own != null || ambiguity != null) return own
            return probe(pointer, Receiver.Value, inherentMethods(pointer), inScope)
        }

        /**
         * A trait's method whose `Self` is what a wide reference points to (`probe_unsized` in `sizes.rt`).
         * `impl Trait for str` is kept as an impl for `&str` that only the trait's name finds.
         */
        private fun probeUnsized(reference: Ty): Probed? {
            val access = wideAccess(reference) ?: return null
            val shared = cx.shallowResolve(asShared(reference))
            val key = TyFingerprint.of(shared) ?: return null
            var found: Probed? = null
            for (declared in inScope) {
                val trait = (declared.sig.owner as? ItemOwner.Trait)?.def ?: continue
                if (declared.sig.receiver != Receiver.Reference(access)) continue
                for (impl in db.inherentImpls(key)) {
                    val data = db.implData(impl)
                    if (data.unsizedTrait != trait || !implMatches(impl, data, shared)) continue
                    val def = data.methods[name] ?: declared.def
                    if (found != null && found.method.def != def) {
                        ambiguity = listOf(found.method.def, def)
                        return null
                    }
                    found = Probed(Method(def, db.fnSignature(def)), shared)
                }
            }
            return found
        }

        /**
         * The last step, for the slice or text that a place holds (`search_unsized`). `[T]` and `str` aren't
         * types, so their traits are implemented for the reference, and their methods take it by value.
         */
        private fun searchUnsized(ty: Ty): Found? {
            val lang = cx.langOf(ty)
            val wide = cx.asWide(ty)
            val shared = when {
                lang == null || lang == LangItem.REF_STR -> ty
                wide != null -> Coercion.lentAs(wide.first, Access.SHARED)?.let { cx.wide(it, wide.second) } ?: return null
                else -> return null
            }
            probePointer(shared)?.let { return Found(it.method, it.selfTy, shared, Access.SHARED) }
            if (ambiguity != null) return null

            if (wide != null) {
                val unique = Coercion.lentAs(wide.first, Access.UNIQUE)?.let { cx.wide(it, wide.second) }
                if (unique != null) {
                    probePointer(unique)?.let { return Found(it.method, it.selfTy, unique, Access.UNIQUE) }
                    if (ambiguity != null) return null
                }
            }

            // A trait that is implemented for the reference takes a `&` to it. `Clone` would copy the reference.
            val probed = probe(shared, Receiver.SHARED, emptyList(), inScope) ?: return null
            val trait = (probed.method.sig.owner as? ItemOwner.Trait)?.def
            if (trait != null && db.langItemOf(trait) == LangItem.CLONE) return null
            return Found(probed.method, probed.selfTy, Ty.ref(shared), Access.SHARED)
        }
    }

    private companion object {
        /** The borrows that a step tries, in order (`search_by_reference`). */
        val AUTOREFS = listOf(Access.SHARED, Access.UNIQUE, Access.PINNED, Access.OWNING, Access.OWNING_PINNED)
    }
}

/** The methods of a pinned pointer that borrow it. */
private val LENDING_PIN_METHODS = setOf("as_mut", "as_ref", "set")
