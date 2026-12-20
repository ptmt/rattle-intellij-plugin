package com.anthropic.rattle.ide.rattle.psi

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.intellij.lang.ASTNode
import com.intellij.psi.PsiElement

/** A type that is a path: `u8`, `Vec<T>`, `a::B`, `<T as Trait>::Out`, `Fn(A) -> B`, `Self`. */
class RattlePathType(node: ASTNode) : RattleElementImpl(node), RattleTypeRef {
    val path: RattlePath? get() = childOfType()
}

/** `&T`, `&'a mut T`, `&pin mut T`, `&pin const T` */
class RattleRefType(node: ASTNode) : RattleElementImpl(node), RattleTypeRef {
    val lifetime: RattleLifetime? get() = childOfType()
    val isMut: Boolean get() = hasToken(RattleTokenTypes.KW_MUT)

    /** True for `&pin mut T` and `&pin const T`. */
    val isPinned: Boolean get() = word("pin") != null
    val typeRef: RattleTypeRef? get() = childOfType()
}

/** `*const T` and `*mut T` */
class RattlePtrType(node: ASTNode) : RattleElementImpl(node), RattleTypeRef {
    val isMut: Boolean get() = hasToken(RattleTokenTypes.KW_MUT)
    val isConst: Boolean get() = hasToken(RattleTokenTypes.KW_CONST)
    val typeRef: RattleTypeRef? get() = childOfType()
}

/** `[T]` */
class RattleSliceType(node: ASTNode) : RattleElementImpl(node), RattleTypeRef {
    val typeRef: RattleTypeRef? get() = childOfType()
}

/** `[T; N]` */
class RattleArrayType(node: ASTNode) : RattleElementImpl(node), RattleTypeRef {
    val typeRef: RattleTypeRef? get() = childOfType()

    /** `N` of `[T; N]`. */
    val length: RattleExpr? get() = exprAfter(RattleTokenTypes.SEMICOLON)
}

/** `()`, `(A,)`, `(A, B)`; the unit type is the empty tuple. */
class RattleTupleType(node: ASTNode) : RattleElementImpl(node), RattleTypeRef {
    val typeRefs: List<RattleTypeRef> get() = childrenOfType()
    val isUnit: Boolean get() = typeRefs.isEmpty()
}

/** `(T)` */
class RattleParenType(node: ASTNode) : RattleElementImpl(node), RattleTypeRef {
    val typeRef: RattleTypeRef? get() = childOfType()
}

/** `for<'a> unsafe extern "C" fn(A, name: B) -> C` */
class RattleFnPtrType(node: ASTNode) : RattleElementImpl(node), RattleTypeRef {
    val forLifetimes: RattleForLifetimes? get() = childOfType()
    val isUnsafe: Boolean get() = hasToken(RattleTokenTypes.KW_UNSAFE)
    val abiElement: PsiElement? get() = token(RattleTokenTypes.STRING)
    val abi: String? get() = abiElement?.text?.trim('"')

    /** `<l>` of `fn<l>(A)`: the levels of the function. */
    val typeArgumentList: RattleTypeArgumentList? get() = childOfType()
    val params: List<RattleFnPtrParam> get() = childrenOfType()
    val retType: RattleRetType? get() = childOfType()
}

/** `A` and `name: A` among the inputs of a function pointer. */
class RattleFnPtrParam(node: ASTNode) : RattleElementImpl(node) {
    /** `name` of `name: A`, or `_`. */
    val nameElement: PsiElement? get() = token(RattleTokenTypes.IDENTIFIER) ?: token(RattleTokenTypes.KW_UNDERSCORE)
    val typeRef: RattleTypeRef? get() = childOfType()
}

/** `dyn Trait + Send + 'a` */
class RattleDynType(node: ASTNode) : RattleElementImpl(node), RattleTypeRef {
    val bounds: RattleTypeBoundList? get() = childOfType()
}

/** `impl Trait + 'a + use<'a>` */
class RattleImplType(node: ASTNode) : RattleElementImpl(node), RattleTypeRef {
    val bounds: RattleTypeBoundList? get() = childOfType()
}

/** `!` */
class RattleNeverType(node: ASTNode) : RattleElementImpl(node), RattleTypeRef

/** `_` */
class RattleInferType(node: ASTNode) : RattleElementImpl(node), RattleTypeRef

/** A macro call where a type stands: `name!(...)`. */
class RattleMacroType(node: ASTNode) : RattleElementImpl(node), RattleTypeRef {
    val macroCall: RattleMacroCall? get() = childOfType()
}
