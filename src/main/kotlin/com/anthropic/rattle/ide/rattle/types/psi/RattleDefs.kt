package com.anthropic.rattle.ide.rattle.types.psi

import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.rattle.types.AdtDef
import com.anthropic.rattle.ide.rattle.types.AssocTypeDef
import com.anthropic.rattle.ide.rattle.types.ClosureDef
import com.anthropic.rattle.ide.rattle.types.ConstDef
import com.anthropic.rattle.ide.rattle.types.ConstParamDef
import com.anthropic.rattle.ide.rattle.types.DefId
import com.anthropic.rattle.ide.rattle.types.FieldDef
import com.anthropic.rattle.ide.rattle.types.FnDef
import com.anthropic.rattle.ide.rattle.types.ImplDef
import com.anthropic.rattle.ide.rattle.types.OpaqueDef
import com.anthropic.rattle.ide.rattle.types.StaticDef
import com.anthropic.rattle.ide.rattle.types.TraitDef
import com.anthropic.rattle.ide.rattle.types.TypeParamDef
import com.anthropic.rattle.ide.rattle.types.VariantDef
import com.intellij.psi.PsiElement

/**
 * A declaration that is a node of a tree. Two of them are the same declaration when they are of one kind and
 * have the very same element, so they work for the code of a macro expansion too, which has no path of its
 * own. An element is replaced when its text is parsed again, and with it the identity: nothing may keep one
 * of these across a change of declarations.
 */
abstract class RattlePsiDef(val element: PsiElement) : DefId {
    override fun equals(other: Any?): Boolean =
        this === other || (other is RattlePsiDef && other.javaClass == javaClass && other.element === element)

    override fun hashCode(): Int = System.identityHashCode(element) * 31 + javaClass.hashCode()

    override fun toString(): String = "${javaClass.simpleName}(${(element as? RattleNamedElement)?.name ?: element.text.take(24)})"
}

/** A struct or an enum. */
class AdtPsiDef(element: PsiElement) : RattlePsiDef(element), AdtDef

class TraitPsiDef(element: RattleTraitItem) : RattlePsiDef(element), TraitDef {
    val trait: RattleTraitItem get() = element as RattleTraitItem
}

class FnPsiDef(element: RattleFnItem) : RattlePsiDef(element), FnDef {
    val fn: RattleFnItem get() = element as RattleFnItem
}

/** A variant of an enum, or a struct as the one variant that it is. */
class VariantPsiDef(element: PsiElement) : RattlePsiDef(element), VariantDef

/** A named field or a field of a tuple struct. */
class FieldPsiDef(element: PsiElement) : RattlePsiDef(element), FieldDef

class ImplPsiDef(element: RattleImplItem) : RattlePsiDef(element), ImplDef {
    val impl: RattleImplItem get() = element as RattleImplItem
}

/** `type Name;` in a trait. */
class AssocTypePsiDef(element: RattleTypeAliasItem) : RattlePsiDef(element), AssocTypeDef

class ConstPsiDef(element: RattleConstItem) : RattlePsiDef(element), ConstDef

class StaticPsiDef(element: RattleStaticItem) : RattlePsiDef(element), StaticDef

class TypeParamPsiDef(element: RattleTypeParam) : RattlePsiDef(element), TypeParamDef

class ConstParamPsiDef(element: RattleConstParam) : RattlePsiDef(element), ConstParamDef

/** The `Self` of a trait, which is its first parameter. */
class SelfParamDef(element: RattleTraitItem) : RattlePsiDef(element), TypeParamDef

/** The anonymous parameter that an `impl Trait` among a function's parameters stands for. */
class ImplTraitParamDef(element: RattleImplType) : RattlePsiDef(element), TypeParamDef

/** The hidden type of an `impl Trait` in a function's result. */
class OpaquePsiDef(element: RattleImplType) : RattlePsiDef(element), OpaqueDef

/** The future that an `async fn` returns. */
class AsyncFnFutureDef(element: RattleFnItem) : RattlePsiDef(element), OpaqueDef

/** A closure expression or an `async` block. */
class ClosurePsiDef(element: PsiElement) : RattlePsiDef(element), ClosureDef

/**
 * A trait that an impl or a bound names but that nothing declares: the library is not there, or the name is
 * wrong. It is told by its name alone, so that `impl Deref for Handle<T>` still gives `Handle` a `Deref`,
 * and it has whatever associated types its impls give values to.
 */
class MissingTraitDef(val name: String) : TraitDef {
    override fun equals(other: Any?): Boolean = other is MissingTraitDef && other.name == name
    override fun hashCode(): Int = name.hashCode()
    override fun toString(): String = "MissingTraitDef($name)"
}

class MissingAssocTypeDef(val trait: MissingTraitDef, val name: String) : AssocTypeDef {
    override fun equals(other: Any?): Boolean = other is MissingAssocTypeDef && other.trait == trait && other.name == name
    override fun hashCode(): Int = trait.hashCode() * 31 + name.hashCode()
    override fun toString(): String = "MissingAssocTypeDef(${trait.name}::$name)"
}

/**
 * The impl that `#[derive(Trait)]` on a struct or an enum writes, where name resolution gives none for it:
 * `impl<T: Trait> Trait for Type<T>`, with the trait's own members.
 */
class DerivedImplDef(val adt: PsiElement, val trait: TraitDef) : ImplDef {
    override fun equals(other: Any?): Boolean = other is DerivedImplDef && other.adt === adt && other.trait == trait
    override fun hashCode(): Int = System.identityHashCode(adt) * 31 + trait.hashCode()
    override fun toString(): String = "DerivedImplDef(${(adt as? RattleNamedElement)?.name}: $trait)"
}

/** The declaration that a definition of this package stands for, or null for one that has none. */
val DefId.psi: PsiElement? get() = (this as? RattlePsiDef)?.element
