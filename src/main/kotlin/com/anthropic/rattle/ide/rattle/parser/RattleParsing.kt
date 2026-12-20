package com.anthropic.rattle.ide.rattle.parser

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes as T
import com.intellij.lang.PsiBuilder
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.TokenSet

/**
 * The state of one parse and the helpers that every rule uses. The rules are extension functions of this class,
 * one file for each part of the grammar; they follow the files of `rattle/compiler/syntax/src/parser`.
 *
 * A rule that returns a marker has made a node; one that returns null or false has read nothing. A rule reports
 * an error only where the compiler would, and always reads on, so that one broken line leaves the rest of the
 * file as it is.
 */
internal class RattleParsing(val b: PsiBuilder) {
    /** How many errors the rules have reported: a fragment that parses with errors is no fragment. */
    var errorCount = 0

    /** How many brackets, blocks and operands are open. A text that nests deeper is not parsed further. */
    var depth = 0

    fun error(message: String) {
        errorCount++
        b.error(message)
    }

    fun at(type: IElementType): Boolean = b.tokenType === type

    fun at(types: TokenSet): Boolean = b.tokenType.let { it != null && types.contains(it) }

    /** The type of the token `steps` after the current one, spaces and comments aside. */
    fun nth(steps: Int): IElementType? = b.lookAhead(steps)

    /** True at a word that is a keyword only in some places, like `pin`. No string is made for the test. */
    fun atWord(word: String): Boolean {
        if (b.tokenType !== T.IDENTIFIER) return false
        val start = b.currentOffset
        val end = b.rawTokenTypeStart(1)
        if (end - start != word.length) return false
        val text = b.originalText
        for (i in word.indices) if (text[start + i] != word[i]) return false
        return true
    }

    fun eat(type: IElementType): Boolean {
        if (b.tokenType !== type) return false
        b.advanceLexer()
        return true
    }

    /** Reads the token, or reports that it is missing and reads nothing. */
    fun expect(type: IElementType): Boolean {
        if (eat(type)) return true
        error("'${tokenName(type)}' expected")
        return false
    }

    fun advance() = b.advanceLexer()

    /** True when the next token starts right after the current one: `>>` and not `> >`. */
    fun isJoint(type: IElementType): Boolean = b.rawLookup(1) === type

    /**
     * Runs a rule that can contain itself. When the text nests deeper than any real code does, the rule is not
     * run: one bracketed group is skipped instead, so that the stack of the parser stays shallow.
     */
    inline fun <R> nested(otherwise: R, rule: () -> R): R {
        if (depth >= MAX_DEPTH) {
            val mark = b.mark()
            skipTokenOrGroup()
            errorCount++
            mark.error("The code nests too deeply")
            return otherwise
        }
        depth++
        try {
            return rule()
        } finally {
            depth--
        }
    }

    /** Skips one token, or a whole `(...)`, `[...]` or `{...}` when one starts here. */
    fun skipTokenOrGroup() {
        val open = b.tokenType ?: return
        val close = closerOf(open)
        b.advanceLexer()
        if (close == null) return
        var open2 = 1
        while (!b.eof() && open2 > 0) {
            val type = b.tokenType
            if (type === open) open2++ else if (type === close) open2--
            b.advanceLexer()
        }
    }

    /**
     * Reports [message] and skips tokens up to one of [until], whole bracketed groups at a time. The skipped
     * tokens become one error element. Nothing is skipped, and only the message is left, when the parser is
     * already at such a token.
     */
    fun recover(message: String, until: TokenSet) {
        if (b.eof() || at(until)) {
            error(message)
            return
        }
        val mark = b.mark()
        while (!b.eof() && !at(until)) skipTokenOrGroup()
        errorCount++
        mark.error(message)
    }

    companion object {
        const val MAX_DEPTH = 256

        fun closerOf(open: IElementType): IElementType? = when (open) {
            T.LPAREN -> T.RPAREN
            T.LBRACKET -> T.RBRACKET
            T.LBRACE -> T.RBRACE
            else -> null
        }

        fun tokenName(type: IElementType): String = when (type) {
            T.IDENTIFIER -> "name"
            T.STRING -> "string"
            T.LIFETIME -> "lifetime"
            else -> type.toString().removePrefix("RattleTokenType.")
        }

        val TRIVIA: TokenSet = TokenSet.orSet(T.COMMENTS, TokenSet.create(TokenType.WHITE_SPACE))

        /** The words that can be a segment of a path. */
        val NAMES: TokenSet = TokenSet.create(T.IDENTIFIER, T.KW_SELF, T.KW_SELF_TYPE, T.KW_CRATE, T.KW_SUPER)

        val LITERALS: TokenSet = TokenSet.create(T.NUMBER, T.STRING, T.CHAR, T.KW_TRUE, T.KW_FALSE)

        val CLOSERS: TokenSet = TokenSet.create(T.RPAREN, T.RBRACKET, T.RBRACE)

        /** Where an expression that is left out can end: `return;`, `break,`, `a..]`. */
        val EXPRESSION_END: TokenSet = TokenSet.create(T.SEMICOLON, T.COMMA, T.RPAREN, T.RBRACKET, T.RBRACE, T.FAT_ARROW)

        /** The tokens that start an item, where a broken item or statement stops being skipped. */
        val ITEM_STARTS: TokenSet = TokenSet.create(
            T.KW_PUB, T.KW_FN, T.KW_STRUCT, T.KW_ENUM, T.KW_TRAIT, T.KW_IMPL, T.KW_TYPE, T.KW_STATIC, T.KW_MOD,
            T.KW_USE, T.KW_EXTERN, T.KW_GHOST, T.KW_CONST, T.KW_UNSAFE, T.KW_ASYNC, T.KW_FINAL, T.POUND,
        )

        val ITEM_RECOVERY: TokenSet = TokenSet.orSet(ITEM_STARTS, TokenSet.create(T.RBRACE))

        val STATEMENT_RECOVERY: TokenSet = TokenSet.orSet(
            ITEM_STARTS,
            TokenSet.create(
                T.RBRACE, T.SEMICOLON, T.KW_LET, T.KW_IF, T.KW_MATCH, T.KW_WHILE, T.KW_LOOP, T.KW_FOR, T.KW_RETURN,
                T.KW_BREAK, T.KW_CONTINUE,
            ),
        )
    }
}

// ---- tokens that the lexer gives in pieces ----------------------------------------------------------------------

/** A binary operator at the current token: its type, how many tokens of the lexer it is made of, its precedence. */
internal class Operator(val type: IElementType, val tokens: Int, val precedence: Int)

internal object Precedence {
    const val ASSIGNMENT = 1
    const val RANGE = 2
    const val OR = 3
    const val AND = 4
    const val COMPARISON = 5
    const val CAST = 12
    const val PREFIX = 13
}

private fun operator(type: IElementType, tokens: Int = 1): Operator = Operator(type, tokens, precedenceOf(type))

/** The levels of `rattle/compiler/syntax/src/operator.rt`; a higher one binds more tightly. */
private fun precedenceOf(type: IElementType): Int = when (type) {
    T.EQ, T.PLUS_EQ, T.MINUS_EQ, T.STAR_EQ, T.SLASH_EQ, T.PERCENT_EQ, T.AND_EQ, T.OR_EQ, T.CARET_EQ, T.SHL_EQ, T.SHR_EQ ->
        Precedence.ASSIGNMENT
    T.DOT_DOT, T.DOT_DOT_EQ -> Precedence.RANGE
    T.OR_OR -> Precedence.OR
    T.AND_AND -> Precedence.AND
    T.EQ_EQ, T.NE, T.LT, T.LE, T.GT, T.GE -> Precedence.COMPARISON
    T.OR -> 6
    T.CARET -> 7
    T.AND -> 8
    T.SHL, T.SHR -> 9
    T.PLUS, T.MINUS -> 10
    T.STAR, T.SLASH, T.PERCENT -> 11
    T.KW_AS -> Precedence.CAST
    else -> 0
}

private val SINGLE_OPERATORS: Map<IElementType, Operator> = listOf(
    T.EQ, T.PLUS_EQ, T.MINUS_EQ, T.STAR_EQ, T.SLASH_EQ, T.PERCENT_EQ, T.AND_EQ, T.OR_EQ, T.CARET_EQ, T.DOT_DOT,
    T.DOT_DOT_EQ, T.EQ_EQ, T.NE, T.LE, T.CARET, T.PLUS, T.MINUS, T.STAR, T.SLASH, T.PERCENT, T.KW_AS,
).associateWith { operator(it) }

private val LT_OP = operator(T.LT)
private val SHL_OP = operator(T.SHL, 2)
private val SHL_EQ_OP = operator(T.SHL_EQ, 2)
private val GT_OP = operator(T.GT)
private val GE_OP = operator(T.GE, 2)
private val SHR_OP = operator(T.SHR, 2)
private val SHR_EQ_OP = operator(T.SHR_EQ, 3)
private val AND_OP = operator(T.AND)
private val AND_AND_OP = operator(T.AND_AND, 2)
private val OR_OP = operator(T.OR)
private val OR_OR_OP = operator(T.OR_OR, 2)

/**
 * The binary operator that starts at the current token, or null. The lexer gives `>>`, `>=`, `<<`, `&&`, `||` and
 * their like in pieces; here, where an operator is expected, pieces with no space between them are one operator.
 */
internal fun RattleParsing.binaryOperator(): Operator? {
    val type = b.tokenType ?: return null
    return when (type) {
        T.LT -> when (b.rawLookup(1)) {
            T.LT -> SHL_OP
            T.LE -> SHL_EQ_OP
            else -> LT_OP
        }
        T.GT -> when (b.rawLookup(1)) {
            T.GT -> if (b.rawLookup(2) === T.EQ) SHR_EQ_OP else SHR_OP
            T.EQ -> GE_OP
            else -> GT_OP
        }
        T.AND -> if (b.rawLookup(1) === T.AND) AND_AND_OP else AND_OP
        T.OR -> if (b.rawLookup(1) === T.OR) OR_OR_OP else OR_OP
        else -> SINGLE_OPERATORS[type]
    }
}

/** Reads the operator as one token of its type. */
internal fun RattleParsing.advanceOperator(operator: Operator) {
    if (operator.tokens == 1) {
        b.advanceLexer()
        return
    }
    val mark = b.mark()
    repeat(operator.tokens) { b.advanceLexer() }
    mark.collapse(operator.type)
}

internal typealias Marker = PsiBuilder.Marker
