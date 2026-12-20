package com.anthropic.rattle.ide.rattle.psi

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.intellij.icons.AllIcons
import com.intellij.lang.ASTNode
import com.intellij.openapi.util.TextRange
import com.anthropic.rattle.ide.rattle.navigation.RattleTokenReferences
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiReference
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import javax.swing.Icon

/** A path among the tokens of an attribute, such as `b::C` of `#[derive(A, b::C)]`. */
class RattleMetaPath(val segments: List<String>, val range: TextRange) {
    val name: String get() = segments.last()
    override fun toString(): String = segments.joinToString("::")
}

/**
 * `#[name]`, `#[name(arguments)]`, `#[name = value]`, and the inner `#![...]`. The arguments are a token tree;
 * the helpers below read the forms that the plugin knows.
 */
class RattleAttribute(node: ASTNode) : RattleElementImpl(node) {
    /** True for `#![...]`, which applies to the file, module or block around it. */
    val isInner: Boolean get() = hasToken(RattleTokenTypes.BANG)

    /** The name as a path: `derive`, `clippy::all`. Null for `#[unsafe(...)]`, whose name is a keyword. */
    val path: RattlePath? get() = childOfType()

    /** `derive` for `#[derive(Clone)]`, `all` for `#[clippy::all]`, `unsafe` for `#[unsafe(no_mangle)]`. */
    override fun getName(): String? = path?.referenceName ?: token(RattleTokenTypes.KW_UNSAFE)?.text

    /** `(arguments)` after the name. */
    val tokenTree: RattleTokenTree? get() = childOfType()

    /** `value` of `#[name = value]`. */
    val valueExpr: RattleExpr? get() = exprAfter(RattleTokenTypes.EQ)

    /** `x` of `#[path = "x"]`, `#[lang = "x"]`, `#[doc = "x"]`; null when the value is not a plain string. */
    val stringValue: String? get() =
        (valueExpr as? RattleLitExpr)?.takeIf { it.kind == RattleLiteralKind.STRING && !it.isRaw }?.quotedText

    /** The item, field, parameter or statement that the attribute is on; null for an inner attribute. */
    val owner: RattleAttributeOwner? get() = if (isInner) null else parent as? RattleAttributeOwner

    /** The traits of `#[derive(A, b::C)]`; empty for any other attribute. */
    val derivePaths: List<RattleMetaPath> get() = if (name == "derive") argumentPaths() else emptyList()

    /** True for `#[cfg(test)]`. */
    val isCfgTest: Boolean get() = name == "cfg" && argumentPaths().singleOrNull()?.toString() == "test" && argumentCount() == 1

    val isMacroUse: Boolean get() = name == "macro_use"
    val isMacroExport: Boolean get() = name == "macro_export"

    /** `error` and `from` of `#[macro_derive(attributes(error, from))]`: the helper attributes of a derive. */
    val macroDeriveAttributes: List<String> get() {
        if (name != "macro_derive") return emptyList()
        val arguments = tokenTree ?: return emptyList()
        var child = arguments.firstChild
        while (child != null) {
            if (child.node.elementType == RattleTokenTypes.IDENTIFIER && child.textMatches("attributes")) {
                val names = significantSibling(child) as? RattleTokenTree ?: return emptyList()
                return pathsIn(names).map { it.toString() }
            }
            child = child.nextSibling
        }
        return emptyList()
    }

    /** The arguments that are plain paths: `A` and `b::C` of `(A, b::C)`; an argument of any other form is left out. */
    fun argumentPaths(): List<RattleMetaPath> = tokenTree?.let(::pathsIn) ?: emptyList()

    private fun argumentCount(): Int {
        val tree = tokenTree ?: return 0
        var count = 0
        var hasTokens = false
        for (token in tree.contentTokens()) {
            if (token.node.elementType == RattleTokenTypes.COMMA) {
                if (hasTokens) count++
                hasTokens = false
            } else {
                hasTokens = true
            }
        }
        return if (hasTokens) count + 1 else count
    }

    private fun pathsIn(tree: RattleTokenTree): List<RattleMetaPath> {
        val result = ArrayList<RattleMetaPath>()
        val segments = ArrayList<String>()
        var start = -1
        var end = -1
        var isPath = true
        fun flush() {
            if (isPath && segments.isNotEmpty()) result += RattleMetaPath(segments.toList(), TextRange(start, end))
            segments.clear()
            isPath = true
        }
        for (token in tree.contentTokens()) {
            val type = token.node.elementType
            when {
                type == RattleTokenTypes.COMMA -> flush()
                type in NAME_TOKENS -> {
                    if (segments.isEmpty()) start = token.textRange.startOffset
                    end = token.textRange.endOffset
                    segments += unescapedName(token.text)
                }
                type == RattleTokenTypes.COLON_COLON -> {}
                else -> isPath = false
            }
        }
        flush()
        return result
    }

    private fun significantSibling(element: PsiElement): PsiElement? {
        var next = element.nextSibling
        while (next != null && (next.node.elementType == TokenType.WHITE_SPACE || next.node.elementType in RattleTokenTypes.COMMENTS)) {
            next = next.nextSibling
        }
        return next
    }
}

/** `pub`, `pub(crate)`, `pub(super)`, `pub(self)`, `pub(in a::b)` */
class RattleVisibility(node: ASTNode) : RattleElementImpl(node) {
    /** `crate`, `super`, `self` or the path after `in`; null for a plain `pub`. */
    val path: RattlePath? get() = childOfType()

    /** True for a plain `pub`, which has no restriction. */
    val isPublic: Boolean get() = path == null

    /** True for `pub(in a::b)`. */
    val hasIn: Boolean get() = hasToken(RattleTokenTypes.KW_IN)
    val isCrate: Boolean get() = !hasIn && path?.referenceNameElement?.node?.elementType == RattleTokenTypes.KW_CRATE
    val isSuper: Boolean get() = !hasIn && path?.referenceNameElement?.node?.elementType == RattleTokenTypes.KW_SUPER
    val isSelf: Boolean get() = !hasIn && path?.referenceNameElement?.node?.elementType == RattleTokenTypes.KW_SELF
}

/** Where a macro call stands, which is what its expansion has to parse as. */
enum class RattleMacroContext { ITEM, STMT, EXPR, TYPE, PAT }

/**
 * `path!(tokens)`, `path![tokens]`, `path! { tokens }`. The arguments are a token tree and are not parsed; only
 * `prove! { term }` has an AnTT body in their place.
 */
class RattleMacroCall(node: ASTNode) : RattleElementImpl(node) {
    val path: RattlePath? get() = childOfType()

    /** The last name of the path: `vec` for `vec![]`, `debug` for `log::debug!()`. */
    val macroName: String? get() = path?.referenceName

    /** The arguments with their brackets; null for `prove!` and while the call is being typed. */
    val tokenTree: RattleTokenTree? get() = childOfType()

    /** The AnTT term of `prove! { term }`. */
    val contractBody: RattleContractBody? get() = childOfType()

    /** True for `prove! { term }`, which is ghost code and not a macro to expand. */
    val isProve: Boolean get() = contractBody != null

    /** What the call has to expand to. A call that is a whole statement of a block can give statements and items. */
    val context: RattleMacroContext get() = when (val holder = parent) {
        is RattleMacroItem -> RattleMacroContext.ITEM
        is RattleMacroType -> RattleMacroContext.TYPE
        is RattlePatMacro -> RattleMacroContext.PAT
        is RattleMacroExpr -> if (holder.parent is RattleExprStmt) RattleMacroContext.STMT else RattleMacroContext.EXPR
        else -> RattleMacroContext.EXPR
    }
}

/**
 * A group of tokens in brackets: `(...)`, `[...]`, `{...}`. A group inside it is a token tree of its own; the
 * other tokens are leaves, as the lexer gives them (`>>` is two `>`, `&&` is two `&`).
 */
class RattleTokenTree(node: ASTNode) : RattleElementImpl(node) {
    /** [RattleTokenTypes.LPAREN], [RattleTokenTypes.LBRACKET] or [RattleTokenTypes.LBRACE]. */
    val openType: IElementType? get() = firstChild?.node?.elementType

    /** True when the closing bracket is there. */
    val isClosed: Boolean get() {
        val close = lastChild?.node?.elementType ?: return false
        return firstChild != lastChild && close == CLOSERS[openType]
    }

    /** The trees that stand directly in this one. */
    val subtrees: List<RattleTokenTree> get() = childrenOfType()

    /** The names among the arguments of a macro call and of `#[derive(..)]` are references, see [RattleTokenReferences]. */
    override fun getReferences(): Array<PsiReference> = RattleTokenReferences.of(this)

    /** The tokens of this tree and of the trees in it, in order, without the outer brackets, spaces and comments. */
    fun contentTokens(): Sequence<PsiElement> = sequence {
        val first = firstChild ?: return@sequence
        val last = if (isClosed) lastChild else null
        var child = first.nextSibling
        while (child != null && child != last) {
            yieldAll(leavesOf(child))
            child = child.nextSibling
        }
    }

    /** The text between the brackets. */
    val contentText: String get() {
        val text = text
        return if (isClosed) text.substring(1, text.length - 1) else text.substring(minOf(1, text.length))
    }

    private fun leavesOf(element: PsiElement): Sequence<PsiElement> = sequence {
        val type = element.node.elementType
        if (element.firstChild == null) {
            if (type != TokenType.WHITE_SPACE && type !in RattleTokenTypes.COMMENTS) yield(element)
        } else {
            var child = element.firstChild
            while (child != null) {
                yieldAll(leavesOf(child))
                child = child.nextSibling
            }
        }
    }

    private companion object {
        val CLOSERS: Map<IElementType?, IElementType> = mapOf(
            RattleTokenTypes.LPAREN to RattleTokenTypes.RPAREN,
            RattleTokenTypes.LBRACKET to RattleTokenTypes.RBRACKET,
            RattleTokenTypes.LBRACE to RattleTokenTypes.RBRACE,
        )
    }
}

/** `macro_rules! name { (matcher) => { body }; }`; the rules are a token tree. */
class RattleMacroDef(node: ASTNode) : RattleNamedElementImpl(node), RattleItem {
    override val nameKeyword: IElementType get() = RattleTokenTypes.BANG
    override fun presentationIcon(): Icon = AllIcons.Nodes.Template
    override fun kindLabel(): String = "macro"

    /** The rules with their brackets. */
    val tokenTree: RattleTokenTree? get() = childOfType()

    /** True with `#[macro_export]`, which puts the macro at the root of its crate. */
    val isExported: Boolean get() = hasAttribute("macro_export")
}

/** A macro call where an item stands: `name! { ... }` and `name!(...);` */
class RattleMacroItem(node: ASTNode) : RattleElementImpl(node), RattleItem {
    val macroCall: RattleMacroCall? get() = childOfType()
}
