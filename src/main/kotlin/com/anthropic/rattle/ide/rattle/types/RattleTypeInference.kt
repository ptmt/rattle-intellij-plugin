package com.anthropic.rattle.ide.rattle.types

import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.rattle.types.psi.ImplPsiDef
import com.anthropic.rattle.ide.rattle.types.psi.RattleInferenceCache
import com.anthropic.rattle.ide.rattle.types.psi.RattleInferenceResult
import com.anthropic.rattle.ide.rattle.types.psi.RattlePsiDatabase
import com.anthropic.rattle.ide.rattle.types.psi.RattleTypePaths
import com.anthropic.rattle.ide.rattle.types.psi.TraitPsiDef
import com.anthropic.rattle.ide.rattle.types.psi.psi
import com.intellij.psi.PsiElement

/**
 * What the types of a member say it names. [isReceiverKnown] is true when the type of what stands before the
 * member is known and still gives no target: then only a trait could give one, and no other type's member of
 * that name is a candidate.
 */
class RattleMemberTargets(val targets: List<PsiElement>, val isReceiverKnown: Boolean)

/**
 * A name that completion offers after `.` or `::`: the declaration (null for an element of a tuple), what
 * stands right after the name in the list (the parameters of a function), and the type that it gives.
 */
class RattleMemberVariant(val name: String, val element: PsiElement?, val tail: String?, val type: String?)

/**
 * The types of Rattle code, for the IDE: what an expression or a pattern is, and what a method call, a field,
 * and a path through a type name.
 *
 * Every answer comes from the inference of the body around the element, which is computed on first use and
 * kept until that body or a declaration changes. Call it in a read action, off the EDT for anything but a
 * lookup that is likely cached; it checks for cancellation. An answer is null or empty when types do not
 * tell, and never an error.
 */
object RattleTypeInference {
    /** The inference of the body that holds [element], or null for an element that is in no body. */
    fun inferenceOf(element: PsiElement): RattleInferenceResult? = RattleInferenceCache.inferenceOf(element)

    /** The type of an expression, or null where it is not known. */
    fun typeOf(expr: RattleExpr): Ty? = inferenceOf(expr)?.typeOf(expr)?.takeIf { it !is Ty.Unknown }

    /** The type that a pattern is matched against; for a name that binds, the type of its variable. */
    fun typeOf(pat: RattlePat): Ty? {
        val result = inferenceOf(pat) ?: return null
        val ty = (pat as? RattlePatBinding)?.let(result::typeOfBinding) ?: result.typeOf(pat)
        return ty?.takeIf { it !is Ty.Unknown }
    }

    /** The type of the variable that a binding or a `self` parameter declares. */
    fun typeOfBinding(binding: PsiElement): Ty? = inferenceOf(binding)?.typeOfBinding(binding)?.takeIf { it !is Ty.Unknown }

    /** A type as a programmer would write it, where [place] says which crate's library names the sugar. */
    fun render(ty: Ty, place: PsiElement): String =
        TyPrinter(RattlePsiDatabase.getInstance(place.project).viewFor(place)).render(ty)

    /** The type of an expression as text, or null where it is not known. */
    fun renderedTypeOf(expr: RattleExpr): String? = typeOf(expr)?.let { render(it, expr) }

    /**
     * The method that `receiver.name(..)` calls or the field that `receiver.name` reads. For a method of a
     * trait, the impl's method comes first when the solver knows the impl, and the trait's declaration after
     * it, so that a search from either reaches the call. Null for an element that is in no body.
     */
    fun resolveMember(member: PsiElement): RattleMemberTargets? {
        val result = inferenceOf(member) ?: return null
        return when (member) {
            is RattleMethodCallExpr -> {
                val target = result.methodTarget(member)
                val targets = listOfNotNull(target?.implementation, target?.declaration)
                RattleMemberTargets(targets, result.isPinMethod(member) || isKnown(member.receiver, result))
            }
            is RattleFieldExpr -> RattleMemberTargets(listOfNotNull(result.fieldTarget(member)), isKnown(member.receiver, result))
            else -> null
        }
    }

    private fun isKnown(receiver: RattleExpr?, result: RattleInferenceResult): Boolean {
        var ty = receiver?.let(result::typeOf) ?: return false
        while (ty is Ty.Ref) ty = ty.pointee
        return ty !is Ty.Unknown && ty !is Ty.Param && ty !is Ty.Projection && ty !is Ty.Opaque && ty !is Ty.Dyn
    }

    /** The field that a field of a struct literal or of a struct pattern names. */
    fun resolveField(field: PsiElement): PsiElement? = inferenceOf(field)?.fieldTarget(field)

    /**
     * What the last name of a path through a type names: `Vec::new`, `Self::LIMIT`, `T::default`, a variant
     * through `Self` or an alias, and in a type `I::Item` or `Self::Output`. In a body it is what the
     * inference found; in a signature, an impl header, a `where` clause, a field, an alias, and for a type
     * that is written in a body, it is what the bounds of the declaration around the path say. The impl's
     * member comes first where the impl is known, then the trait's.
     */
    fun resolveTypeRelativePath(path: RattlePath): List<PsiElement> {
        inferenceOf(path)?.pathTargets(path)?.takeIf { it.isNotEmpty() }?.let { return it }
        return RattleTypePaths.targetsOf(path)
    }

    /** The methods that a call on [receiver] could name, for completion; a name that several types have gives the one that lookup picks. */
    fun methodsOf(receiver: RattleExpr): List<RattleFnItem> {
        val result = inferenceOf(receiver) ?: return emptyList()
        val ty = result.typeOf(receiver)?.takeIf { it !is Ty.Unknown } ?: return emptyList()
        return result.newContext(receiver).methods.candidates(ty).mapNotNull { it.method.psi as? RattleFnItem }
    }

    /** The fields that `receiver.` could be followed by, the nearest first. A tuple's elements are not among them. */
    fun fieldsOf(receiver: RattleExpr): List<PsiElement> {
        val result = inferenceOf(receiver) ?: return emptyList()
        val ty = result.typeOf(receiver)?.takeIf { it !is Ty.Unknown } ?: return emptyList()
        return result.newContext(receiver).members.fields(ty).mapNotNull { it.field?.psi }
    }

    /**
     * What may follow `receiver.`: the fields of its type and of what it dereferences to, the nearest
     * first, the elements of a tuple, and then the methods that a call could name. Each field has its type
     * at the arguments of the receiver. Empty where the type is not known.
     */
    fun variantsAfterDot(receiver: RattleExpr): List<RattleMemberVariant> {
        val result = inferenceOf(receiver) ?: return emptyList()
        val ty = result.typeOf(receiver)?.takeIf { it !is Ty.Unknown } ?: return emptyList()
        val cx = result.newContext(receiver)
        val printer = TyPrinter(result.database)
        val variants = ArrayList<RattleMemberVariant>()
        val indexes = java.util.IdentityHashMap<Ty, Int>()
        for (pick in cx.members.fields(ty)) {
            val field = pick.field
            val name = if (field != null) result.database.name(field) else indexes.merge(pick.owner, 1, Int::plus)!!.minus(1).toString()
            variants += RattleMemberVariant(name, field?.psi, null, printer.render(pick.ty))
        }
        for (pick in cx.methods.candidates(ty)) (pick.method.psi as? RattleFnItem)?.let { variants += function(it) }
        return variants
    }

    /**
     * What may follow `Type::`, `<Type>::`, or `<Type as Trait>::`: variants, associated functions, methods,
     * constants and associated types, of the type's own impls, of its bounds and of the traits in scope that
     * it implements. Empty where the path names no type that is known.
     */
    fun variantsAfterColons(path: RattlePath): List<RattleMemberVariant> = RattleTypePaths.membersOf(path).mapNotNull { member ->
        val name = (member as? RattleNamedElement)?.name ?: return@mapNotNull null
        when (member) {
            is RattleFnItem -> function(member)
            is RattleConstItem -> RattleMemberVariant(name, member, null, member.typeRef?.text)
            is RattleEnumVariant -> RattleMemberVariant(name, member, member.tupleFields?.text?.replace(WHITE_SPACE, " "), member.enumItem?.name)
            else -> RattleMemberVariant(name, member, null, null)
        }
    }

    /** A function as completion shows it: its parameters without the receiver, and its result. */
    private fun function(function: RattleFnItem): RattleMemberVariant {
        val name = function.name ?: ""
        val params = function.valueParams.joinToString(", ", "(", ")") { it.text.replace(WHITE_SPACE, " ") }
        return RattleMemberVariant(name, function, params, function.retType?.typeRef?.text?.replace(WHITE_SPACE, " "))
    }

    private val WHITE_SPACE = Regex("\\s+")

    /**
     * The members that stand for one another: a member of a trait and the members of the impls of that trait
     * that implement it. Given any of them, it gives all of them, the given one included. A member of an
     * inherent impl or a free item stands alone.
     */
    fun relatedMembers(member: RattleNamedElement): List<RattleNamedElement> {
        val name = member.name ?: return listOf(member)
        val db = RattlePsiDatabase.getInstance(member.project)
        val trait = when (val owner = db.memberOwner(member)) {
            is RattleTraitItem -> owner
            is RattleImplItem -> db.implData(ImplPsiDef(owner)).traitRef?.trait?.psi as? RattleTraitItem
            else -> null
        } ?: return listOf(member)
        val result = LinkedHashSet<RattleNamedElement>()
        fun add(holder: PsiElement) {
            for (candidate in db.names.membersOf(holder)) {
                if (candidate is RattleNamedElement && candidate.name == name && candidate.javaClass == member.javaClass) result.add(candidate)
            }
        }
        add(trait)
        // Every crate may implement the trait, so every crate's impls are looked at, and those of the files
        // of the member and of the trait, which may be in no crate.
        for (view in listOf(db.viewOfAllCrates(), db.viewFor(trait), db.viewFor(member))) {
            for (impl in view.implsOfTrait(TraitPsiDef(trait), null)) impl.psi?.let(::add)
        }
        result.add(member)
        return result.toList()
    }
}
