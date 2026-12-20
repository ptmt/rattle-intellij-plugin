package com.anthropic.rattle.ide.rattle.parser

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes as T
import com.anthropic.rattle.ide.rattle.parser.RattleParsing.Companion.CLOSERS
import com.anthropic.rattle.ide.rattle.parser.RattleParsing.Companion.LITERALS
import com.intellij.lang.ASTNode
import com.intellij.lang.PsiBuilder
import com.intellij.lang.PsiParser
import com.intellij.psi.tree.IElementType

/**
 * What a macro's variable can stand for, as in `$x:expr`; see `rattle/compiler/syntax/expand/src/fragment.rt`.
 */
enum class RattleFragmentKind {
    /** One item with its attributes: `$i:item`. */
    ITEM,

    /** Any number of items, up to the end of the text: what a macro call expands to where an item stands. */
    ITEMS,

    /** One statement without the `;` that ends a `let` or an expression: `$s:stmt`. */
    STMT,

    /** Any number of statements, up to a `}` or the end of the text: what a call expands to in a block. */
    STMTS,

    /** `$e:expr` */
    EXPR,

    /** `$t:ty` */
    TYPE,

    /** A pattern with its `|` alternatives: `$p:pat`. */
    PAT,

    /** A pattern with no `|` at its top: `$p:pat_param`. */
    PAT_NO_TOP_ALT,

    /** A path as it is written in a type, with `<T>` after a name: `$p:path`. */
    PATH,

    /** `{ statements }`: `$b:block`. */
    BLOCK,

    /** An expression that ends in a block: `{ }`, `if`, `match`, a loop, `unsafe { }`. */
    BLOCK_LIKE,

    /** What stands in the brackets of an attribute: `$m:meta`. */
    META,

    /** A visibility, which may be empty: `$v:vis`. */
    VIS,

    /** A literal with an optional `-` before it: `$l:literal`. */
    LITERAL,

    /** `$l:lifetime` */
    LIFETIME,

    /** A name or a keyword, but not `_`: `$i:ident`. */
    IDENT,

    /** One token, or a group in brackets: `$t:tt`. */
    TT,
}

class RattleParser : PsiParser {
    override fun parse(root: IElementType, builder: PsiBuilder): ASTNode {
        val rootMarker = builder.mark()
        RattleParsing(builder).items(null)
        rootMarker.done(root)
        return builder.treeBuilt
    }

    companion object {
        /**
         * Parses one fragment of [kind] at the current token of [builder], with the same nodes that the fragment
         * has in a file, and leaves the builder after it. Returns false when no such fragment starts here or the
         * fragment has a syntax error; an error is then reported in the builder, and the caller that only probes
         * rolls back to a marker of its own.
         *
         * [RattleFragmentKind.VIS] can match nothing and still succeed. [RattleFragmentKind.ITEMS] and
         * [RattleFragmentKind.STMTS] read up to the end of the text (or the `}` that closes the statements).
         */
        @JvmStatic
        fun parseFragment(builder: PsiBuilder, kind: RattleFragmentKind): Boolean {
            val parsing = RattleParsing(builder)
            val found = parsing.fragment(kind)
            if (!found && parsing.errorCount == 0) parsing.error("${kind.name.lowercase()} expected")
            return found && parsing.errorCount == 0
        }
    }
}

private fun RattleParsing.fragment(kind: RattleFragmentKind): Boolean = when (kind) {
    RattleFragmentKind.ITEM -> singleItem()
    RattleFragmentKind.ITEMS -> {
        items(null)
        true
    }
    RattleFragmentKind.STMT -> {
        val before = b.rawTokenIndex()
        if (!at(T.SEMICOLON) && !at(T.RBRACE)) statement(false)
        b.rawTokenIndex() != before
    }
    RattleFragmentKind.STMTS -> {
        statements()
        true
    }
    RattleFragmentKind.EXPR -> expr() != null
    RattleFragmentKind.TYPE -> type()
    RattleFragmentKind.PAT -> pattern()
    RattleFragmentKind.PAT_NO_TOP_ALT -> patternNoTopAlt()
    RattleFragmentKind.PATH -> atPath() && path(PathMode.TYPE) != null
    RattleFragmentKind.BLOCK -> at(T.LBRACE).also { if (it) block() }
    RattleFragmentKind.BLOCK_LIKE -> atBlockLike().also { if (it) blockLike() }
    RattleFragmentKind.META -> meta()
    RattleFragmentKind.VIS -> {
        visibility()
        true
    }
    RattleFragmentKind.LITERAL -> {
        if (at(LITERALS)) {
            literal()
            true
        } else if (at(T.MINUS) && nth(1) === T.NUMBER) {
            val negation = b.mark()
            advance()
            literal()
            negation.done(com.anthropic.rattle.ide.rattle.psi.RattleElementTypes.UNARY_EXPR)
            true
        } else {
            false
        }
    }
    RattleFragmentKind.LIFETIME -> at(T.LIFETIME).also { if (it) lifetime() }
    RattleFragmentKind.IDENT -> {
        val type = b.tokenType
        val isWord = type === T.IDENTIFIER || (type != null && type !== T.KW_UNDERSCORE && T.KEYWORDS.contains(type)) ||
            (type != null && T.CONTRACT_KEYWORDS.contains(type))
        if (isWord) advance()
        isWord
    }
    RattleFragmentKind.TT -> {
        val type = b.tokenType
        when {
            type == null || CLOSERS.contains(type) -> false
            RattleParsing.closerOf(type) != null -> {
                tokenTree()
                true
            }
            else -> {
                advance()
                true
            }
        }
    }
}
