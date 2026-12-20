package com.anthropic.rattle.ide.rattle.types.psi

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.rattle.resolve.RattlePathResolution
import com.anthropic.rattle.ide.rattle.types.Access
import com.anthropic.rattle.ide.rattle.types.AdtDef
import com.anthropic.rattle.ide.rattle.types.AssocBinding
import com.anthropic.rattle.ide.rattle.types.AssocTypeDef
import com.anthropic.rattle.ide.rattle.types.FloatKind
import com.anthropic.rattle.ide.rattle.types.FormKind
import com.anthropic.rattle.ide.rattle.types.GenericDef
import com.anthropic.rattle.ide.rattle.types.IntKind
import com.anthropic.rattle.ide.rattle.types.LangItem
import com.anthropic.rattle.ide.rattle.types.Predicate
import com.anthropic.rattle.ide.rattle.types.Substitution
import com.anthropic.rattle.ide.rattle.types.TraitBound
import com.anthropic.rattle.ide.rattle.types.TraitDef
import com.anthropic.rattle.ide.rattle.types.TraitRef
import com.anthropic.rattle.ide.rattle.types.Ty
import com.anthropic.rattle.ide.rattle.types.solve.elaborate
import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil

/**
 * Turns the syntax of types into [Ty], as the contracts of the database ask:
 *
 * - `&[T]`, `&mut [T]`, `&str`, `&dyn A`, `&mut dyn A`, `&pin mut dyn A` are the library's structs for them, and
 *   `Base<[T]>`, `Base<str>`, `Base<dyn A>` the item that `Base` names as its form. With no library in sight
 *   they are unknown.
 * - `&pin const T` is the library's `PinRef<&T>`. `Pin<..>` is an alias in the library, and is expanded as one.
 * - An alias is expanded, `Self` is the self type of its impl or the first parameter of its trait, and a named
 *   impl's name is the type that it is for.
 * - `T::Name` is the associated type of the bound of `T` that has one of that name.
 * - An argument that is left out is its parameter's default. Without one it is unknown in a header, and in a
 *   body [vars] makes a variable for it, as for `_`.
 * - `impl Trait` is an anonymous parameter among a function's parameters and an opaque type in its result.
 *
 * A type that names itself (`type A = A;`) or nests without end comes out unknown.
 */
internal class RattleTypeLowering(
    private val db: RattlePsiDatabase,
    private val view: RattlePsiDatabase.CrateView,
    /** Makes an inference variable, in a body. Null in a header. */
    private val vars: (() -> Ty)? = null,
    /** Finds `Type::Name` through the types of a body, where bounds alone do not tell. */
    private val assocType: ((base: Ty, name: String, ownArgs: List<Ty>) -> Ty?)? = null,
) {
    private val names get() = db.names

    fun lower(typeRef: RattleTypeRef?): Ty {
        typeRef ?: return unknownOrVar()
        return db.nested(Ty.Unknown) { lowerUnguarded(typeRef) }
    }

    private fun unknownOrVar(): Ty = vars?.invoke() ?: Ty.Unknown

    private fun lowerUnguarded(typeRef: RattleTypeRef): Ty = when (typeRef) {
        is RattleParenType -> lower(typeRef.typeRef)
        is RattleNeverType -> Ty.Never
        is RattleInferType -> unknownOrVar()
        is RattleTupleType -> Ty.Tuple(typeRef.typeRefs.map(::lower))
        is RattlePtrType -> Ty.RawPtr(typeRef.isMut, lower(typeRef.typeRef))
        is RattleArrayType -> Ty.Array(lower(typeRef.typeRef), lowerConst(typeRef.length))
        is RattleFnPtrType -> Ty.FnPtr(
            typeRef.params.map { lower(it.typeRef) },
            typeRef.retType?.let { lower(it.typeRef) } ?: Ty.Unit,
            typeRef.isUnsafe,
        )
        is RattleRefType -> lowerRef(typeRef)
        is RattlePathType -> typeRef.path?.let(::lowerPath) ?: Ty.Unknown
        is RattleImplType -> lowerImplTrait(typeRef)
        is RattleMacroType -> typeRef.macroCall?.let { names.expansionOf(it)?.typeRef }?.let(::lower) ?: Ty.Unknown
        // `[T]` and `dyn Trait` are no types by themselves.
        is RattleSliceType, is RattleDynType -> Ty.Unknown
        else -> Ty.Unknown
    }

    private fun unparenthesized(typeRef: RattleTypeRef?): RattleTypeRef? {
        var current = typeRef
        while (current is RattleParenType) current = current.typeRef
        return current
    }

    private fun isStr(typeRef: RattleTypeRef?): Boolean {
        val path = (typeRef as? RattlePathType)?.path ?: return false
        if (path.qualifier != null || path.referenceName != "str") return false
        return (names.resolvePath(path) as? RattlePathResolution.Primitive)?.name == "str"
    }

    private fun lowerRef(typeRef: RattleRefType): Ty {
        val inner = unparenthesized(typeRef.typeRef)
        val isSharedPin = typeRef.isPinned && !typeRef.isMut
        return when {
            inner is RattleSliceType ->
                view.langAdt(if (typeRef.isMut) LangItem.MUT_SLICE else LangItem.REF_SLICE, listOf(lower(inner.typeRef)))
            isStr(inner) -> view.langAdt(LangItem.REF_STR, emptyList())
            inner is RattleDynType -> {
                val kind = when {
                    typeRef.isPinned && typeRef.isMut -> LangItem.PIN_DYN
                    typeRef.isMut -> LangItem.MUT_DYN
                    else -> LangItem.REF_DYN
                }
                view.langAdt(kind, listOf(lowerDyn(inner)))
            }
            isSharedPin -> view.langAdt(LangItem.PIN_REF, listOf(Ty.ref(lower(inner))))
            else -> Ty.Ref(
                when {
                    typeRef.isPinned -> Access.PINNED
                    typeRef.isMut -> Access.UNIQUE
                    else -> Access.SHARED
                },
                lower(inner),
            )
        }
    }

    fun lowerDyn(typeRef: RattleDynType): Ty.Dyn =
        Ty.Dyn(typeRef.bounds?.bounds.orEmpty().mapNotNull { lowerBound(it, Ty.Unknown)?.bound })

    /** `N` of `[T; N]`, or a constant among type arguments: a number, a const parameter, or unknown. */
    fun lowerConst(expr: RattleExpr?): Ty {
        var value = expr
        while (true) {
            value = when (value) {
                is RattleParenExpr -> value.expr
                is RattleBlockExpr -> value.block?.takeIf { it.statements.size == 1 }?.tailExpr ?: return Ty.Unknown
                else -> break
            }
        }
        if (value is RattleLitExpr) {
            value.integerValue?.let { return Ty.ConstValue(it.toLong()) }
            value.booleanValue?.let { return Ty.ConstValue(if (it) 1 else 0) }
        }
        val path = (value as? RattlePathExpr)?.path
        if (path != null) {
            val target = (names.resolvePath(path) as? RattlePathResolution.Resolved)?.targets?.firstOrNull()
            if (target is RattleConstParam) return Ty.Param(ConstParamPsiDef(target))
            // A constant that is a number: its value, unless it is defined through itself.
            if (target is RattleConstItem) return db.guarded(ConstValueKey(target), Ty.Unknown) { db.nested(Ty.Unknown) { lowerConst(target.expr) } }
        }
        if (value is RattleBinaryExpr) {
            val left = (lowerConst(value.left) as? Ty.ConstValue)?.value ?: return Ty.Unknown
            val right = (lowerConst(value.right) as? Ty.ConstValue)?.value ?: return Ty.Unknown
            val result = when (value.operatorType) {
                RattleTokenTypes.PLUS -> left + right
                RattleTokenTypes.MINUS -> left - right
                RattleTokenTypes.STAR -> left * right
                RattleTokenTypes.SLASH -> if (right == 0L) return Ty.Unknown else left / right
                RattleTokenTypes.PERCENT -> if (right == 0L) return Ty.Unknown else left % right
                else -> return Ty.Unknown
            }
            return Ty.ConstValue(result)
        }
        // The value of any other expression is not computed.
        return Ty.Unknown
    }

    private data class ConstValueKey(val constant: RattleConstItem)

    // ---- paths --------------------------------------------------------------------------------------------

    fun lowerPath(path: RattlePath, useDefaults: Boolean = true): Ty {
        ProgressManager.checkCanceled()
        return when (val resolved = names.resolvePath(path)) {
            is RattlePathResolution.Primitive -> primitive(resolved.name) ?: Ty.Unknown
            is RattlePathResolution.SelfType -> selfType(resolved.owner)
            is RattlePathResolution.Resolved -> lowerTarget(path, resolved.targets, useDefaults)
            RattlePathResolution.TypeRelative -> typeRelative(path)
            RattlePathResolution.Unresolved -> Ty.Unknown
        }
    }

    private fun primitive(name: String): Ty? = when (name) {
        "bool" -> Ty.Bool
        "char" -> Ty.Char
        else -> IntKind.named(name)?.let { Ty.Int(it) } ?: FloatKind.named(name)?.let { Ty.Float(it) }
    }

    fun selfType(owner: PsiElement): Ty = when (owner) {
        is RattleImplItem -> db.implHeader(ImplPsiDef(owner)).selfTy
        is RattleTraitItem -> Ty.Param(SelfParamDef(owner))
        else -> Ty.Unknown
    }

    private fun lowerTarget(path: RattlePath, targets: List<PsiElement>, useDefaults: Boolean = true): Ty {
        val target = targets.firstOrNull { it is RattleTypeParam || it is RattleStructItem || it is RattleEnumItem || it is RattleTypeAliasItem }
            ?: targets.firstOrNull() ?: return Ty.Unknown
        return when (target) {
            is RattleTypeParam -> Ty.Param(TypeParamPsiDef(target))
            is RattleConstParam -> Ty.Param(ConstParamPsiDef(target))
            is RattleStructItem, is RattleEnumItem -> adtType(AdtPsiDef(target), path.typeArgumentList, useDefaults)
            is RattleTypeAliasItem -> aliasType(target, path, useDefaults)
            // The name of a named impl stands for the type that the impl is for.
            is RattleImplItem -> db.implHeader(ImplPsiDef(target)).selfTy
            else -> Ty.Unknown
        }
    }

    /**
     * The written arguments in order: types and constants. Lifetimes and `Name = T` are not among them, and
     * neither is a universe level: `F: Fn<m, Arguments>` after `level m` has one type argument.
     */
    fun writtenArgs(list: RattleTypeArgumentList?): List<Ty> {
        list ?: return emptyList()
        val result = ArrayList<Ty>()
        for (argument in list.arguments) {
            when (argument) {
                is RattleTypeRef -> if (!isLevel(argument)) result.add(lower(argument))
                is RattleConstArg -> result.add(lowerConst(argument.expr))
            }
        }
        return result
    }

    /** Whether a lone name among type arguments is a `level` parameter of a declaration around it. */
    private fun isLevel(argument: RattleTypeRef): Boolean {
        val path = (argument as? RattlePathType)?.path ?: return false
        if (path.qualifier != null || path.typeQualifier != null || path.typeArgumentList != null) return false
        val name = path.referenceName ?: return false
        var owner: PsiElement? = db.genericOwner(argument)
        while (owner != null) {
            if ((owner as? RattleGenericDeclaration)?.typeParamList?.levelParams?.any { it.name == name } == true) return true
            owner = owner.parent?.let(db::genericOwner)
        }
        return false
    }

    /** Which unsized argument the first of the list is, if any: `[T]`, `str` or `dyn Trait`. */
    private fun formOf(list: RattleTypeArgumentList?): FormKind? = when (val first = unparenthesized(list?.typeArguments?.firstOrNull())) {
        is RattleSliceType -> FormKind.SLICE
        is RattleDynType -> FormKind.DYN
        null -> null
        else -> if (isStr(first)) FormKind.STR else null
    }

    private fun adtType(def: AdtDef, list: RattleTypeArgumentList?, useDefaults: Boolean = true): Ty {
        val form = formOf(list)
        if (form != null) {
            // `Box<dyn Trait>`, `Rc<[T]>` and `Box<str>` are the items that the pointer names as its forms.
            val target = view.form(def, form) as? AdtDef ?: return Ty.Unknown
            val first = unparenthesized(list!!.typeArguments.first())
            val head = when (first) {
                is RattleSliceType -> listOf(lower(first.typeRef))
                is RattleDynType -> listOf(lowerDyn(first))
                else -> emptyList()
            }
            return Ty.Adt(target, withDefaults(target, head + writtenArgs(list).drop(1), null, useDefaults))
        }
        return Ty.Adt(def, withDefaults(def, writtenArgs(list), null, useDefaults))
    }

    /**
     * The arguments for every parameter of [def]: those that are written, then each default, then unknown
     * or a variable. With [selfTy], the first parameter is the `Self` of a trait and is left out of the result.
     */
    fun withDefaults(def: GenericDef, written: List<Ty>, selfTy: Ty?, useDefaults: Boolean = true): List<Ty> {
        val generics = db.generics(def)
        val skip = if (selfTy != null) 1 else 0
        if (generics.params.size == written.size + skip && skip == 0) return written
        val all = ArrayList<Ty>(generics.params.size)
        if (selfTy != null) all.add(selfTy)
        for (i in skip until generics.params.size) {
            val given = written.getOrNull(i - skip)
            val default = if (useDefaults) generics.defaults[generics.params[i]] else null
            all.add(given ?: default?.let { Substitution(generics.params.subList(0, i), all.toList()).apply(it) } ?: unknownOrVar())
        }
        return if (selfTy != null) all.subList(1, all.size) else all
    }

    private fun aliasType(alias: RattleTypeAliasItem, path: RattlePath, useDefaults: Boolean = true): Ty {
        val owner = db.memberOwner(alias)
        if (owner is RattleTraitItem) {
            // `Trait::Name` and `<T as Trait>::Name`
            val self = path.basePath.typeQualifier?.typeRef?.let(::lower) ?: unknownOrVar()
            val trait = TraitPsiDef(owner)
            val traitArgs = path.basePath.typeQualifier?.traitRef?.let { lowerTraitPath(it, self)?.bound?.args }
                ?: withDefaults(trait, emptyList(), self)
            return Ty.Projection(AssocTypePsiDef(alias), listOf(self) + traitArgs + writtenArgs(path.typeArgumentList))
        }
        val value = alias.typeRef ?: return if (alias.parent?.parent is RattleExternBlock) adtType(AdtPsiDef(alias), path.typeArgumentList, useDefaults) else Ty.Unknown
        if (owner is RattleImplItem) return db.guarded(alias, Ty.Unknown) { db.lowering(alias).lower(value) }
        // A free alias is expanded where it is named.
        return db.guarded(alias, Ty.Unknown) {
            val body = db.lowering(alias).lower(value)
            val params = db.generics(AliasGenerics(alias)).params
            val args = writtenArgs(path.typeArgumentList)
            Substitution(params, List(params.size) { args.getOrNull(it) ?: unknownOrVar() }).apply(body)
        }
    }

    /** `Base::Name`, where only the type before the name tells what it is. */
    private fun typeRelative(path: RattlePath): Ty {
        val name = path.referenceName ?: return Ty.Unknown
        val own = writtenArgs(path.typeArgumentList)
        val qualifier = path.qualifier
        val base = when {
            qualifier != null -> lowerPath(qualifier)
            else -> path.typeQualifier?.typeRef?.let(::lower) ?: return Ty.Unknown
        }

        if (qualifier != null && names.resolvePath(qualifier) is RattlePathResolution.SelfType) {
            val owner = (names.resolvePath(qualifier) as RattlePathResolution.SelfType).owner
            if (owner is RattleImplItem) {
                // In an impl, `Self::Item` is the impl's own value where it gives one.
                val value = names.membersOf(owner).firstOrNull { it is RattleTypeAliasItem && it.name == name } as? RattleTypeAliasItem
                value?.typeRef?.let { written -> return db.guarded(value, Ty.Unknown) { db.lowering(value).lower(written) } }
                val traitRef = db.implHeader(ImplPsiDef(owner)).traitRef
                if (traitRef != null) projection(traitRef, name, own)?.let { return it }
            } else if (owner is RattleTraitItem) {
                val trait = TraitPsiDef(owner)
                projection(TraitRef(trait, db.generics(trait).identity), name, own)?.let { return it }
            }
        }
        // `ByX::Name`: the value that an impl with that name gives the associated type.
        val named = (qualifier?.let(names::resolvePath) as? RattlePathResolution.Resolved)?.targets.orEmpty().filterIsInstance<RattleImplItem>()
        for (impl in named) {
            val value = names.membersOf(impl).firstOrNull { it is RattleTypeAliasItem && it.name == name } as? RattleTypeAliasItem
            value?.typeRef?.let { written -> return db.guarded(value, Ty.Unknown) { db.lowering(value).lower(written) } }
        }
        // The bounds that are written for a parameter, and those that a trait declares of an associated type.
        if (base is Ty.Param) {
            for (bound in db.writtenBounds(base.def, path)) {
                val traitRef = lowerTraitPath(bound, base)?.bound?.traitRef(base) ?: continue
                projection(traitRef, name, own)?.let { return it }
            }
        }
        if (base is Ty.Projection) {
            val subst = Substitution.of(db.generics(base.assoc), base.args)
            for (declared in db.assocTypeData(base.assoc).bounds) {
                val traitRef = (declared as? Predicate.Trait)?.traitRef ?: continue
                projection(subst.apply(traitRef), name, own)?.let { return it }
            }
        }
        assocType?.invoke(base, name, own)?.let { return it }
        // Any trait with an associated type of this name, if there is just one.
        val candidates = names.traitsInScope(path, name).filter { trait ->
            names.membersOf(trait).any { it is RattleTypeAliasItem && it.name == name }
        }
        val only = candidates.singleOrNull() ?: return Ty.Unknown
        val trait = TraitPsiDef(only)
        return projection(TraitRef(trait, listOf(base) + withDefaults(trait, emptyList(), base)), name, own) ?: Ty.Unknown
    }

    /** The associated type `name` of the bound's trait or of a supertrait of it, at the bound's arguments. */
    private fun projection(traitRef: TraitRef, name: String, own: List<Ty>): Ty? {
        val (assoc, at) = db.findAssoc(traitRef, name) ?: return null
        return Ty.Projection(assoc, at.args + own)
    }

    private fun lowerImplTrait(typeRef: RattleImplType): Ty {
        // What holds the type decides what it is: a parameter of a function, or its result.
        var holder: PsiElement? = typeRef.parent
        while (holder != null && holder !is RattleFnItem) {
            if (holder is RattleValueParam && holder.isFnParam) return Ty.Param(ImplTraitParamDef(typeRef))
            if (holder is RattleRetType && holder.parent is RattleFnItem) {
                val fn = FnPsiDef(holder.parent as RattleFnItem)
                return Ty.Opaque(OpaquePsiDef(typeRef), db.genericsWithoutBounds(fn).identity)
            }
            if (holder is RattleFnPtrType || holder is RattleClosureExpr || holder is RattleBlock) break
            holder = holder.parent
        }
        return Ty.Unknown
    }

    // ---- bounds -------------------------------------------------------------------------------------------

    /** A bound as the solver has it, with the predicates of `Name: Bound` inside it, which are about `Self::Name`. */
    class LoweredBound(val bound: TraitBound, val nested: List<Pair<AssocBinding, RattleTypeBoundList>>)

    fun lowerBound(bound: RattleTypeBound, selfTy: Ty): LoweredBound? {
        if (bound.isMaybe || bound.isUseBound) return null
        return bound.traitRef?.let { lowerTraitPath(it, selfTy) }
    }

    /** `Trait<Args, Name = Ty>` or `Fn(A) -> R`, for a `Self` that the caller knows. */
    fun lowerTraitPath(path: RattlePath, selfTy: Ty): LoweredBound? {
        var trait: TraitDef = db.traitNamedBy(path) ?: return null
        val sugar = path.fnSugarArgs
        if (sugar != null) {
            val arguments = Ty.Tuple(sugar.typeRefs.map(::lower))
            val output = db.traitData(trait).assocTypes["Output"] ?: return LoweredBound(TraitBound(trait, listOf(arguments)), emptyList())
            val ret = path.retType?.let { lower(it.typeRef) } ?: Ty.Unit
            return LoweredBound(TraitBound(trait, listOf(arguments), listOf(AssocBinding(output, emptyList(), ret))), emptyList())
        }
        val list = path.typeArgumentList
        var written = writtenArgs(list)
        val form = formOf(list)
        if (form == FormKind.SLICE || form == FormKind.STR) {
            // `AsRef<str>` and `AsRef<[T]>` are the traits that `AsRef` names as its forms.
            trait = view.form(trait, form) as? TraitDef ?: return null
            val first = unparenthesized(list!!.typeArguments.first())
            written = (if (first is RattleSliceType) listOf(lower(first.typeRef)) else emptyList()) + written.drop(1)
        }
        val args = withDefaults(trait, written, selfTy)
        val traitRef = TraitRef(trait, listOf(selfTy) + args)
        val bindings = ArrayList<AssocBinding>()
        val nested = ArrayList<Pair<AssocBinding, RattleTypeBoundList>>()
        for (binding in list?.assocTypeBindings.orEmpty()) {
            val name = binding.name ?: continue
            val assoc = db.findAssoc(traitRef, name)?.first ?: continue
            val own = writtenArgs(binding.typeArgumentList)
            val value = binding.typeRef
            if (value != null) bindings.add(AssocBinding(assoc, own, lower(value)))
            binding.bounds?.let { nested.add(AssocBinding(assoc, own, Ty.Unknown) to it) }
        }
        return LoweredBound(TraitBound(trait, args, bindings), nested)
    }

    /** What a list of bounds says of [subject]: each trait, each associated type that a bound fixes, and what `Name: Bound` adds. */
    fun predicatesOf(subject: Ty, bounds: RattleTypeBoundList?, depth: Int = 0): List<Predicate> {
        bounds ?: return emptyList()
        val result = ArrayList<Predicate>()
        for (written in bounds.bounds) {
            val lowered = lowerBound(written, subject) ?: continue
            val traitRef = lowered.bound.traitRef(subject)
            result.add(Predicate.Trait(traitRef))
            for (binding in lowered.bound.bindings) {
                val at = db.findAssoc(traitRef, binding.assoc) ?: traitRef
                result.add(Predicate.Projection(Ty.Projection(binding.assoc, at.args + binding.args), binding.ty))
            }
            if (depth < 4) {
                for ((binding, inner) in lowered.nested) {
                    val at = db.findAssoc(traitRef, binding.assoc) ?: traitRef
                    result.addAll(predicatesOf(Ty.Projection(binding.assoc, at.args + binding.args), inner, depth + 1))
                }
            }
        }
        return result
    }

    /** The types that an `impl Trait` in a result or an `async fn` promises. */
    fun opaqueBounds(typeRef: RattleImplType): List<TraitBound> =
        typeRef.bounds?.bounds.orEmpty().mapNotNull { lowerBound(it, Ty.Unknown)?.bound }

    companion object {
        /** The `impl Trait` types among a function's parameters, each of which is a parameter of the function. */
        fun implTraitParams(fn: RattleFnItem): List<RattleImplType> {
            val params = fn.valueParamList ?: return emptyList()
            return PsiTreeUtil.findChildrenOfType(params, RattleImplType::class.java).filter { type ->
                var holder: PsiElement? = type.parent
                while (holder != null && holder !is RattleValueParam) {
                    if (holder is RattleFnPtrType || holder is RattleImplType) return@filter false
                    holder = holder.parent
                }
                true
            }
        }
    }
}

/** Stands for a free alias where its own parameters are asked for: an alias is no definition of the type system. */
internal class AliasGenerics(val alias: RattleTypeAliasItem) : GenericDef {
    override fun equals(other: Any?): Boolean = other is AliasGenerics && other.alias === alias
    override fun hashCode(): Int = System.identityHashCode(alias)
}
