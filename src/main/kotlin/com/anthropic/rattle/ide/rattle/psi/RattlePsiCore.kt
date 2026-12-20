package com.anthropic.rattle.ide.rattle.psi

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.lang.ASTNode
import com.intellij.navigation.ItemPresentation
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.search.LocalSearchScope
import com.intellij.psi.search.SearchScope
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.TokenSet
import com.intellij.psi.util.PsiTreeUtil
import javax.swing.Icon

/** Any node of a Rattle tree. */
interface RattleElement : PsiElement

/** An expression. Each kind has a class of its own, so that a `when` can tell them apart. */
interface RattleExpr : RattleElement

/** A pattern. */
interface RattlePat : RattleElement

/** A type as it is written. */
interface RattleTypeRef : RattleElement

/** What a block holds: a `let`, an expression, a lone `;`, or an item. */
interface RattleStmt : RattleElement

/** What can carry `#[...]` attributes. */
interface RattleAttributeOwner : RattleElement {
    /** The outer attributes `#[...]` in source order. */
    val attributes: List<RattleAttribute> get() = childrenOfType()

    fun findAttribute(name: String): RattleAttribute? = attributes.firstOrNull { it.name == name }

    fun hasAttribute(name: String): Boolean = findAttribute(name) != null
}

/** What can stand in a file, a module, a block, an `impl` or a `trait`. */
interface RattleItem : RattleStmt, RattleAttributeOwner {
    /** `pub`, `pub(crate)`, ...; null for a private item. */
    val visibility: RattleVisibility? get() = childOfType()
}

/** A declaration with a name: an item, a field, a variant, a binding, a generic parameter, a label, `as name`. */
interface RattleNamedElement : PsiNameIdentifierOwner, RattleElement {
    fun presentationIcon(): Icon
    fun kindLabel(): String
}

/** An item with `<...>` parameters and a `where` clause: a function, a type, a trait, an `impl`, an alias. */
interface RattleGenericDeclaration : RattleElement {
    val typeParamList: RattleTypeParamList? get() = childOfType()

    /** The first `where` clause; an alias can have a second one after its type, see [RattleTypeAliasItem]. */
    val whereClause: RattleWhereClause? get() = childOfType()

    /** The type parameters in order; lifetimes, constants and levels are not among them. */
    val typeParams: List<RattleTypeParam> get() = typeParamList?.typeParams ?: emptyList()
}

/** What has `requires { }`, `ensures { }` and the like: a function, a closure, an `async` block. */
interface RattleContractOwner : RattleElement {
    val contractClauses: List<RattleContractClause> get() = childrenOfType()
}

/** What holds items: a file, the braces of a module, an `impl`, a `trait` or an `extern` block, and a block. */
interface RattleItemHolder : RattleElement {
    /** The items that stand directly in it, in source order. */
    val items: List<RattleItem> get() = childrenOfType()

    /** The ones among [items] that can have a name; an `impl` is one of them, with a name only after `as`. */
    val namedItems: List<RattleNamedElement> get() = childrenOfType()

    /** The inner attributes `#![...]`. */
    val innerAttributes: List<RattleAttribute> get() = childrenOfType()
}

/** A struct or a variant: what has fields. */
interface RattleFieldsOwner : RattleElement {
    /** `{ name: Type, ... }`, or null. */
    val blockFields: RattleBlockFields? get() = childOfType()

    /** `(Type, ...)`, or null. */
    val tupleFields: RattleTupleFields? get() = childOfType()

    /** The named fields, the ghost ones among them. */
    val fields: List<RattleFieldDecl> get() = blockFields?.fields ?: emptyList()

    /** True for `struct Name;` and for a variant with no payload. */
    val isUnit: Boolean get() = blockFields == null && tupleFields == null
}

/** A loop or a block that can carry a label: `'outer: loop { }`. */
interface RattleLabeledExpr : RattleExpr {
    val labelDecl: RattleLabelDecl? get() = childOfType()
}

// ---- children ---------------------------------------------------------------------------------------------------

inline fun <reified T : PsiElement> PsiElement.childOfType(): T? = PsiTreeUtil.getChildOfType(this, T::class.java)

inline fun <reified T : PsiElement> PsiElement.childrenOfType(): List<T> =
    PsiTreeUtil.getChildrenOfTypeAsList(this, T::class.java)

/** The direct child token of this type, or null. */
fun PsiElement.token(type: IElementType): PsiElement? = node.findChildByType(type)?.psi

fun PsiElement.hasToken(type: IElementType): Boolean = node.findChildByType(type) != null

/** The direct child identifier with this text: a word that is a keyword only in some places, such as `pin`. */
fun PsiElement.word(text: String): PsiElement? {
    var child = firstChild
    while (child != null) {
        if (child.node.elementType == RattleTokenTypes.IDENTIFIER && child.textMatches(text)) return child
        child = child.nextSibling
    }
    return null
}

/** The first child that is an expression and comes after the token [after], or the first one when it is null. */
internal fun PsiElement.exprAfter(after: IElementType?): RattleExpr? {
    var child = if (after == null) firstChild else node.findChildByType(after)?.psi?.nextSibling
    while (child != null) {
        if (child is RattleExpr) return child
        child = child.nextSibling
    }
    return null
}

/** The last child that is an expression and comes before the token [before]. */
internal fun PsiElement.exprBefore(before: IElementType): RattleExpr? {
    var child = node.findChildByType(before)?.psi?.prevSibling
    while (child != null) {
        if (child is RattleExpr) return child
        child = child.prevSibling
    }
    return null
}

/**
 * The nodes of the given types under [root], in source order. The tree is walked by its nodes and without
 * recursion, so no PSI is made for the expressions on the way and a deep tree is no harm; an index reads a whole
 * file this way.
 */
fun nodesOfTypes(root: PsiElement, types: TokenSet): List<PsiElement> {
    val result = ArrayList<PsiElement>()
    val top = root.node ?: return result
    var node: ASTNode? = top.firstChildNode
    while (node != null) {
        if (types.contains(node.elementType)) result += node.psi
        val child = node.firstChildNode
        if (child != null) {
            node = child
            continue
        }
        while (node != null && node !== top && node.treeNext == null) node = node.treeParent
        if (node == null || node === top) break
        node = node.treeNext
    }
    return result
}

internal val NAME_TOKENS: TokenSet = TokenSet.create(
    RattleTokenTypes.IDENTIFIER, RattleTokenTypes.KW_SELF, RattleTokenTypes.KW_SELF_TYPE, RattleTokenTypes.KW_SUPER,
    RattleTokenTypes.KW_CRATE,
)

/** The name without the `r#` of a raw identifier: `type` for `r#type`. */
fun unescapedName(text: String): String = text.removePrefix("r#")

// ---- base classes -----------------------------------------------------------------------------------------------

/** The base of every node; it is shown by the name of its element type, as `FN_ITEM`. */
abstract class RattleElementImpl(node: ASTNode) : ASTWrapperPsiElement(node), RattleElement {
    /**
     * An element of the text that a macro expands to has no place in a file. The place to go to is the token of
     * the call that became it, or the call when the macro wrote it itself.
     */
    override fun getNavigationElement(): PsiElement {
        if ((containingFile as? RattleFile)?.expansionContext == null) return this
        return com.anthropic.rattle.ide.rattle.resolve.RattleNameResolutionImpl.sourceOf(this)
    }

    override fun toString(): String = node.elementType.let { type ->
        // `RattleElementType.FN_ITEM` reads as `FN_ITEM` in the dumps of the parser tests
        (type as? RattleElementType)?.let { it.toString().removePrefix("RattleElementType.") } ?: type.toString()
    }
}

/** The base of the declarations: finds the identifier of the name, and renames it. */
abstract class RattleNamedElementImpl(node: ASTNode) : RattleElementImpl(node), RattleNamedElement {
    /**
     * The keyword that the name follows (`fn`, `struct`, ...), or null when the name is the first identifier.
     * Without it, `safe` would be the name of `safe fn length()`.
     */
    protected open val nameKeyword: IElementType? get() = null

    override fun getNameIdentifier(): PsiElement? {
        val keyword = nameKeyword ?: return token(RattleTokenTypes.IDENTIFIER)
        var child = token(keyword)?.nextSibling
        while (child != null) {
            val type = child.node.elementType
            if (type == RattleTokenTypes.IDENTIFIER) return child
            // `static mut COUNT` and `fn /* why */ name`; anything else means that the item has no name
            if (type != com.intellij.psi.TokenType.WHITE_SPACE && type !in RattleTokenTypes.COMMENTS &&
                type != RattleTokenTypes.KW_MUT
            ) {
                return null
            }
            child = child.nextSibling
        }
        return null
    }

    override fun getName(): String? = nameIdentifier?.text?.let(::unescapedName)

    override fun setName(name: String): PsiElement {
        val id = nameIdentifier ?: return this
        RattlePsiFactory(project).createIdentifier(name)?.let { id.replace(it) }
        return this
    }

    override fun getTextOffset(): Int = nameIdentifier?.textOffset ?: super.getTextOffset()

    override fun getPresentation(): ItemPresentation = object : ItemPresentation {
        override fun getPresentableText(): String = name ?: "<anonymous>"
        override fun getLocationString(): String? = containingFile?.name
        override fun getIcon(unused: Boolean): Icon = presentationIcon()
    }
}

/** A declaration that is seen only inside the item that holds it: a binding, a generic parameter, a label. */
abstract class RattleLocalElementImpl(node: ASTNode) : RattleNamedElementImpl(node) {
    /** The item that holds the declaration. Its usages are all inside, which is what allows a rename in place. */
    fun owner(): PsiElement {
        var element: PsiElement = this
        while (true) {
            val parent = element.parent ?: return element
            if (parent is PsiFile) {
                // a declaration that a macro wrote is used in the code around the call
                element = (parent as? RattleFile)?.expansionContext ?: return parent
                continue
            }
            if (parent is RattleItem && parent !is RattleMacroItem && (parent.parent as? RattleFile)?.expansionWrapper !== parent) return parent
            element = parent
        }
    }

    override fun getUseScope(): SearchScope = LocalSearchScope(owner())
}
