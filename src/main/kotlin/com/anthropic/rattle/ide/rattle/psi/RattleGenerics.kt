package com.anthropic.rattle.ide.rattle.psi

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.intellij.icons.AllIcons
import com.intellij.lang.ASTNode
import com.intellij.psi.PsiElement
import javax.swing.Icon

/** `<'a, T: Bound = Default, const N: usize = 4, level l>` after the name of an item. */
class RattleTypeParamList(node: ASTNode) : RattleElementImpl(node) {
    val lifetimeParams: List<RattleLifetimeParam> get() = childrenOfType()
    val typeParams: List<RattleTypeParam> get() = childrenOfType()
    val constParams: List<RattleConstParam> get() = childrenOfType()
    val levelParams: List<RattleLevelParam> get() = childrenOfType()

    /** The parameters of every kind, in source order. */
    val allParams: List<RattleNamedElement> get() = childrenOfType()
}

/** `T`, `T: Bound + 'a`, `T = Default` among the parameters of an item. */
class RattleTypeParam(node: ASTNode) : RattleLocalElementImpl(node), RattleAttributeOwner {
    override fun presentationIcon(): Icon = AllIcons.Nodes.Type
    override fun kindLabel(): String = "type parameter"

    /** `Bound + 'a` of `T: Bound + 'a`. */
    val bounds: RattleTypeBoundList? get() = childOfType()

    /** `Default` of `T = Default`. */
    val defaultType: RattleTypeRef? get() = childOfType()
}

/** `'a` and `'a: 'b + 'c` among the parameters of an item, and `'a` of `for<'a>`. */
class RattleLifetimeParam(node: ASTNode) : RattleLocalElementImpl(node), RattleAttributeOwner {
    override fun presentationIcon(): Icon = AllIcons.Nodes.Parameter
    override fun kindLabel(): String = "lifetime"

    override fun getNameIdentifier(): PsiElement? = token(RattleTokenTypes.LIFETIME)

    /** The name with its quote: `'a`. */
    override fun getName(): String? = nameIdentifier?.text

    override fun setName(name: String): PsiElement {
        val id = nameIdentifier ?: return this
        RattlePsiFactory(project).createLifetime(name)?.let { id.replace(it) }
        return this
    }

    /** `'b + 'c` of `'a: 'b + 'c`. */
    val bounds: RattleTypeBoundList? get() = childOfType()
}

/** `const N: usize` and `const N: usize = 4` among the parameters of an item. */
class RattleConstParam(node: ASTNode) : RattleLocalElementImpl(node), RattleAttributeOwner {
    override fun presentationIcon(): Icon = AllIcons.Nodes.Constant
    override fun kindLabel(): String = "const parameter"

    val typeRef: RattleTypeRef? get() = childOfType()

    /** `4` of `const N: usize = 4`: a literal, a block, or a name. */
    val defaultValue: RattleExpr? get() = exprAfter(RattleTokenTypes.EQ)
}

/** `level l` among the parameters of an item: the universe level of its ghost code. */
class RattleLevelParam(node: ASTNode) : RattleLocalElementImpl(node), RattleAttributeOwner {
    override fun presentationIcon(): Icon = AllIcons.Nodes.Parameter
    override fun kindLabel(): String = "level parameter"

    /** `l` of `level l`; `level` is a word, not the name. */
    override fun getNameIdentifier(): PsiElement? = node.getChildren(IDENTIFIERS).getOrNull(1)?.psi
}

private val IDENTIFIERS = com.intellij.psi.tree.TokenSet.create(RattleTokenTypes.IDENTIFIER)

/** `Bound + ?Sized + 'a + for<'b> Fn(&'b T) + use<'a, T>`: the bounds of a parameter, a predicate, `dyn`, `impl`. */
class RattleTypeBoundList(node: ASTNode) : RattleElementImpl(node) {
    val bounds: List<RattleTypeBound> get() = childrenOfType()
}

/** One bound: `Trait<T>`, `?Sized`, `for<'a> Trait<'a>`, `(Trait)`, a lifetime `'a`, or `use<'a, T>`. */
class RattleTypeBound(node: ASTNode) : RattleElementImpl(node) {
    /** True for `?Sized`. */
    val isMaybe: Boolean get() = hasToken(RattleTokenTypes.QUESTION)
    val forLifetimes: RattleForLifetimes? get() = childOfType()

    /** The trait; null for a lifetime and for `use<..>`. */
    val traitRef: RattlePath? get() = if (isUseBound) null else childOfType()

    /** `'a` when the bound is a lifetime. */
    val lifetime: RattleLifetime? get() = if (isUseBound) null else childOfType()

    /** True for `use<'a, T>`, which lists what an `impl Trait` captures. */
    val isUseBound: Boolean get() = hasToken(RattleTokenTypes.KW_USE)

    /** The lifetimes ([RattleLifetime]) and names ([RattlePath]) of `use<'a, T>`. */
    val useCaptures: List<PsiElement> get() = if (isUseBound) childrenOfType<RattleElement>() else emptyList()
}

/** `for<'a, 'b>` before a bound, a predicate or a function pointer; it declares the lifetimes. */
class RattleForLifetimes(node: ASTNode) : RattleElementImpl(node) {
    val lifetimeParams: List<RattleLifetimeParam> get() = childrenOfType()
}

/** `where T: Bound, 'a: 'b logic l`; a header with only `logic l` has the clause without the `where`. */
class RattleWhereClause(node: ASTNode) : RattleElementImpl(node) {
    val predicates: List<RattleWherePred> get() = childrenOfType()

    /** `logic l`: the level of the ghost fields of a type, or of the ghost code of a function. */
    val logicPred: RattleLogicPred? get() = childOfType()

    /** `l >= 1`: the bounds of level parameters. */
    val levelBounds: List<RattleLevelBoundPred> get() = childrenOfType()
}

/** `for<'a> Type: Bound + 'b` and `'a: 'b` in a `where` clause. */
class RattleWherePred(node: ASTNode) : RattleElementImpl(node) {
    val forLifetimes: RattleForLifetimes? get() = childOfType()

    /** The type that the bounds are of; null when the subject is a lifetime. */
    val typeRef: RattleTypeRef? get() = childOfType()

    /** The lifetime that the bounds are of. */
    val lifetime: RattleLifetime? get() = childOfType()
    val bounds: RattleTypeBoundList? get() = childOfType()
}

/** `logic l` in the header of an item. */
class RattleLogicPred(node: ASTNode) : RattleElementImpl(node) {
    /** `l` of `logic l`. */
    val levelNameElement: PsiElement? get() = node.getChildren(IDENTIFIERS).getOrNull(1)?.psi
    val levelName: String? get() = levelNameElement?.text
}

/** `l >= 1` in a `where` clause: a bound of a level parameter. */
class RattleLevelBoundPred(node: ASTNode) : RattleElementImpl(node) {
    val levelNameElement: PsiElement? get() = token(RattleTokenTypes.IDENTIFIER)
    val levelName: String? get() = levelNameElement?.text
    val bound: RattleExpr? get() = childOfType()
}
