package com.anthropic.rattle.ide.rattle.psi

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.anthropic.rattle.ide.rattle.navigation.RattleLifetimeReference
import com.anthropic.rattle.ide.rattle.navigation.RattleReference
import com.intellij.icons.AllIcons
import com.intellij.lang.ASTNode
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiReference
import javax.swing.Icon

/**
 * One segment of a path, with what stands before it: `a::b::<T>::c` is `Path(Path(Path(a), b::<T>), c)`.
 * A path starts with a name, with `::`, or with a type in angle brackets: `<T as Trait>::name`.
 */
class RattlePath(node: ASTNode) : RattleElementImpl(node) {
    /** `a::b` of `a::b::c`; null for the first segment. */
    val qualifier: RattlePath? get() = childOfType()

    /** `<T as Trait>` of `<T as Trait>::name`; only the first segment can have one. */
    val typeQualifier: RattleTypeQualifier? get() = childOfType()

    /** True for `::name`, which starts at the crates and not at the module around the path. */
    val hasColonColon: Boolean get() = firstChild?.node?.elementType == RattleTokenTypes.COLON_COLON

    /** The name of the segment: an identifier, or the keyword `self`, `super`, `crate` or `Self`. */
    val referenceNameElement: PsiElement? get() {
        var child = lastChild
        while (child != null) {
            if (child.node.elementType in NAME_TOKENS) return child
            child = child.prevSibling
        }
        return null
    }

    val referenceName: String? get() = referenceNameElement?.text?.let(::unescapedName)

    /** `<T, 'a, N = 1, Item = U>` after the name, with or without `::` before it. */
    val typeArgumentList: RattleTypeArgumentList? get() = childOfType()

    /** `(A, B)` of `Fn(A, B) -> C`. */
    val fnSugarArgs: RattleFnSugarArgs? get() = childOfType()

    /** `-> C` of `Fn(A, B) -> C`. */
    val retType: RattleRetType? get() = childOfType()

    /** The first segment of the path that this one belongs to: `a` for any segment of `a::b::c`. */
    val basePath: RattlePath get() {
        var path = this
        while (true) path = path.qualifier ?: return path
    }

    /** The whole path when this is a qualifier of it: `a::b::c` for `a::b`. */
    val parentPath: RattlePath? get() = parent as? RattlePath

    /** True when the name is one of `self`, `super`, `crate` and `Self`. */
    val isKeyword: Boolean get() = referenceNameElement?.node?.elementType.let { it != null && it != RattleTokenTypes.IDENTIFIER }

    /** True for a lone name with nothing before it and no arguments: `x`, and not `a::x` or `x::<T>`. */
    val isPlainName: Boolean get() =
        qualifier == null && typeQualifier == null && !hasColonColon && typeArgumentList == null && fnSugarArgs == null &&
            referenceNameElement?.node?.elementType == RattleTokenTypes.IDENTIFIER

    /** What the segment of this path names; the qualifier has a reference of its own. */
    override fun getReference(): PsiReference? = if (referenceNameElement == null) null else RattleReference(this)
}

/** `<T>` and `<T as Trait>` at the start of a path. */
class RattleTypeQualifier(node: ASTNode) : RattleElementImpl(node) {
    val typeRef: RattleTypeRef? get() = childOfType()

    /** `Trait` of `<T as Trait>`. */
    val traitRef: RattlePath? get() = childOfType()
}

/** `<'a, T, 4, { N + 1 }, Item = U, Item: Bound>` and the same after `::` */
class RattleTypeArgumentList(node: ASTNode) : RattleElementImpl(node) {
    /** The arguments that are types. A constant that is written as a name is among them: `Array<N>`. */
    val typeArguments: List<RattleTypeRef> get() = childrenOfType()
    val lifetimeArguments: List<RattleLifetime> get() = childrenOfType()

    /** The constants that are written as a literal or in braces. */
    val constArguments: List<RattleConstArg> get() = childrenOfType()
    val assocTypeBindings: List<RattleAssocTypeBinding> get() = childrenOfType()

    /** All the arguments in order: [RattleTypeRef], [RattleLifetime], [RattleConstArg], [RattleAssocTypeBinding]. */
    val arguments: List<PsiElement> get() = childrenOfType<RattleElement>()
}

/** `Item = T`, `Item<'a> = T` and `Item: Bound` among the arguments of a trait. */
class RattleAssocTypeBinding(node: ASTNode) : RattleElementImpl(node) {
    val nameIdentifier: PsiElement? get() = token(RattleTokenTypes.IDENTIFIER)
    override fun getName(): String? = nameIdentifier?.text

    /** `<'a>` of `Item<'a> = T`. */
    val typeArgumentList: RattleTypeArgumentList? get() = childOfType()

    /** `T` of `Item = T`. */
    val typeRef: RattleTypeRef? get() = childOfType()

    /** `Bound` of `Item: Bound`. */
    val bounds: RattleTypeBoundList? get() = childOfType()
}

/** A constant among type arguments: `4`, `-1`, `{ N + 1 }`. */
class RattleConstArg(node: ASTNode) : RattleElementImpl(node) {
    val expr: RattleExpr? get() = childOfType()
}

/** `(A, B)` of the path `Fn(A, B) -> C`. */
class RattleFnSugarArgs(node: ASTNode) : RattleElementImpl(node) {
    val typeRefs: List<RattleTypeRef> get() = childrenOfType()
}

/** A lifetime where it is used: `'a` of `&'a T`, `'static`, `'_`. */
class RattleLifetime(node: ASTNode) : RattleElementImpl(node) {
    val referenceNameElement: PsiElement? get() = token(RattleTokenTypes.LIFETIME)

    /** The name with its quote: `'a`. */
    val referenceName: String? get() = referenceNameElement?.text

    val isStatic: Boolean get() = referenceName == "'static"
    val isAnonymous: Boolean get() = referenceName == "'_"

    override fun getReference(): PsiReference? = if (isStatic || isAnonymous) null else RattleLifetimeReference(this)
}

// ---- use trees --------------------------------------------------------------------------------------------------

/**
 * One node of an import: `a::b` (a name), `a::b as c`, `a::*`, `a::{b, c::d}`, `{a, b}`, `*`. The path of a nested
 * tree is relative to the path of the tree around it.
 */
class RattleUseTree(node: ASTNode) : RattleElementImpl(node) {
    /** The path before `::*`, `::{...}` or `as`; null for a bare `*` or `{...}`. */
    val path: RattlePath? get() = childOfType()

    /** True for `a::*` and `*`. */
    val isStar: Boolean get() = hasToken(RattleTokenTypes.STAR)

    /** `{b, c}` of `a::{b, c}`. */
    val useGroup: RattleUseGroup? get() = childOfType()

    /** `as c`. */
    val alias: RattleUseAlias? get() = childOfType()

    /** The tree whose braces hold this one; null at the top of a `use`. */
    val parentUseTree: RattleUseTree? get() = (parent as? RattleUseGroup)?.parent as? RattleUseTree

    /** True for a tree that brings one name: not a `*` and not a group. */
    val isLeaf: Boolean get() = !isStar && useGroup == null && path != null

    /** True for `self` in `a::{self, b}`, which brings `a` itself. */
    val isSelf: Boolean get() {
        val path = path ?: return false
        return path.qualifier == null && path.referenceNameElement?.node?.elementType == RattleTokenTypes.KW_SELF &&
            parentUseTree != null
    }

    /**
     * The name that a leaf brings into scope: the alias, or else the last name of the path (for `self`, that of
     * the path around the braces). Null for `as _`, for a `*` and for a group.
     */
    val importedName: String? get() {
        if (!isLeaf) return null
        val alias = alias
        if (alias != null) return alias.name
        return if (isSelf) parentUseTree?.path?.referenceName else path?.referenceName
    }
}

/** `{b, c::d}` of an import. */
class RattleUseGroup(node: ASTNode) : RattleElementImpl(node) {
    val useTrees: List<RattleUseTree> get() = childrenOfType()
}

/** `as name` and `as _` of an import. */
class RattleUseAlias(node: ASTNode) : RattleNamedElementImpl(node) {
    override fun presentationIcon(): Icon = AllIcons.Nodes.Include
    override fun kindLabel(): String = "import"

    /** True for `as _`, which brings the item without a name. */
    val isUnderscore: Boolean get() = hasToken(RattleTokenTypes.KW_UNDERSCORE)
}
