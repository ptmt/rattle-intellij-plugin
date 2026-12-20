package com.anthropic.rattle.ide.rattle.parser

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes as T
import com.anthropic.rattle.ide.rattle.parser.RattleParsing.Companion.NAMES
import com.anthropic.rattle.ide.rattle.parser.RattleParsing.Companion.STATEMENT_RECOVERY
import com.anthropic.rattle.ide.rattle.psi.RattleElementTypes as E
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.TokenSet

/** `{ statements }`; the parser is at the `{`. */
internal fun RattleParsing.block() {
    nested(Unit) {
        val mark = b.mark()
        advance()
        statements()
        expect(T.RBRACE)
        mark.done(E.BLOCK)
    }
}

/** The statements of a block, up to its `}` or the end of the text. */
internal fun RattleParsing.statements() {
    while (!b.eof() && !at(T.RBRACE)) {
        val before = b.rawTokenIndex()
        statement(true)
        if (b.rawTokenIndex() == before) {
            // a token that starts nothing: step over it, so that the statements after it are read
            val stray = b.mark()
            advance()
            errorCount++
            stray.error("Statement expected")
        }
    }
}

/** A bare block where an expression stands. */
internal fun RattleParsing.blockExpr(): Marker {
    val mark = b.mark()
    block()
    mark.done(E.BLOCK_EXPR)
    return mark
}

/**
 * One statement. [withSemicolon] is false for a `$s:stmt` of a macro, which leaves the `;` of a `let` and of an
 * expression to the rule around it.
 */
internal fun RattleParsing.statement(withSemicolon: Boolean) {
    if (at(T.SEMICOLON)) {
        val mark = b.mark()
        advance()
        mark.done(E.EMPTY_STMT)
        return
    }
    if (at(T.POUND) && nth(1) === T.BANG) {
        attribute()
        return
    }
    val start = b.mark()
    attributes()
    when {
        at(T.KW_LET) -> {
            advance()
            if (!pattern()) error("Pattern expected")
            if (eat(T.COLON) && !type()) error("Type expected")
            // `let x =` with nothing after it yet: the `let` of the next line is the next statement, not the value
            if (eat(T.EQ) && (at(T.KW_LET) || expr() == null)) error("Expression expected")
            if (eat(T.KW_ELSE)) {
                if (at(T.LBRACE)) block() else error("'{' expected")
            }
            if (withSemicolon) expect(T.SEMICOLON)
            start.done(E.LET_STMT)
        }
        atItemInBlock() -> {
            if (!item(start)) recover("Item expected", STATEMENT_RECOVERY)
        }
        atBlockLike() -> {
            // a statement ends at the `}` of such an expression, unless a `.` or a `?` goes on with it
            val expression = blockLike()
            endAfterBlock(expression, start, withSemicolon)
        }
        atWord("prove") && nth(1) === T.BANG && nth(2) === T.LBRACE -> {
            // the term ends the statement: what follows it is the next one, even with no `;` between them
            proveMacro()
            if (withSemicolon) eat(T.SEMICOLON)
            start.done(E.EXPR_STMT)
        }
        atBracedMacroCall() -> {
            val path = path(PathMode.VALUE)!!
            val call = path.precede()
            val expression = call.precede()
            advance()
            tokenTree()
            call.done(E.MACRO_CALL)
            expression.done(E.MACRO_EXPR)
            endAfterBlock(expression, start, withSemicolon)
        }
        else -> {
            if (expr() == null) {
                start.drop()
                recover("Expression expected", STATEMENT_RECOVERY)
                return
            }
            endStatement(start, withSemicolon)
        }
    }
}

private fun RattleParsing.endAfterBlock(expression: Marker, start: Marker, withSemicolon: Boolean) {
    if (at(T.DOT) || at(T.QUESTION)) {
        operators(suffixes(expression), Precedence.ASSIGNMENT, true)
        endStatement(start, withSemicolon)
    } else {
        if (withSemicolon) eat(T.SEMICOLON)
        start.done(E.EXPR_STMT)
    }
}

/** The `;` of an expression statement; only the last expression of a block can do without it. */
private fun RattleParsing.endStatement(start: Marker, withSemicolon: Boolean) {
    if (withSemicolon && !eat(T.SEMICOLON) && !at(T.RBRACE) && !b.eof()) error("';' expected")
    start.done(E.EXPR_STMT)
}

/** True at `a::b! {`, a macro call that ends a statement as a block does. */
private fun RattleParsing.atBracedMacroCall(): Boolean {
    if (!at(NAMES) && !at(T.COLON_COLON)) return false
    var index = 0
    if (at(T.COLON_COLON)) index++
    while (true) {
        val name = nth(index)
        if (name == null || !NAMES.contains(name)) return false
        index++
        if (nth(index) !== T.COLON_COLON) break
        index++
    }
    return nth(index) === T.BANG && nth(index + 1) === T.LBRACE
}

// ---- expressions that end in a block ------------------------------------------------------------------------------

private val BLOCK_LIKE_STARTS: TokenSet = TokenSet.create(
    T.LBRACE, T.KW_IF, T.KW_MATCH, T.KW_WHILE, T.KW_LOOP, T.KW_FOR, T.KW_UNSAFE, T.KW_DO, T.LIFETIME,
)

/** True at an expression that ends in a block: after it a statement or a match arm needs no `;` or `,`. */
internal fun RattleParsing.atBlockLike(): Boolean = when (b.tokenType) {
    T.KW_CONST, T.KW_UNSAFE -> nth(1) === T.LBRACE
    T.LIFETIME -> nth(1) === T.COLON
    else -> at(BLOCK_LIKE_STARTS)
}

/** `{ }`, `if`, `match`, a loop, `unsafe { }`, `const { }`, `do { } finally { }`, and those with a label. */
internal fun RattleParsing.blockLike(): Marker = when (b.tokenType) {
    T.LBRACE -> blockExpr()
    T.KW_IF -> ifExpr()
    T.KW_MATCH -> matchExpr()
    T.KW_UNSAFE, T.KW_CONST -> {
        val mark = b.mark()
        advance()
        block()
        mark.done(E.BLOCK_EXPR)
        mark
    }
    T.KW_DO -> {
        val mark = b.mark()
        advance()
        if (at(T.LBRACE)) block() else error("'{' expected")
        if (atWord("finally")) advance() else error("'finally' expected")
        if (at(T.LBRACE)) block() else error("'{' expected")
        mark.done(E.DO_FINALLY_EXPR)
        mark
    }
    else -> {
        val mark = b.mark()
        if (at(T.LIFETIME)) {
            val label = b.mark()
            advance()
            advance() // ':'
            label.done(E.LABEL_DECL)
        }
        val form = when (b.tokenType) {
            T.KW_LOOP -> {
                advance()
                E.LOOP_EXPR
            }
            T.KW_WHILE -> {
                advance()
                if (condition() == null) error("Expression expected")
                E.WHILE_EXPR
            }
            T.KW_FOR -> {
                advance()
                if (!pattern()) error("Pattern expected")
                expect(T.KW_IN)
                if (condition() == null) error("Expression expected")
                E.FOR_EXPR
            }
            else -> E.BLOCK_EXPR
        }
        if (at(T.LBRACE)) block() else error("'{' expected")
        mark.done(form)
        mark
    }
}

/** `if a { } else if b { } else { }`. A chain of `else if` is read in a loop, so a long one stays shallow. */
private fun RattleParsing.ifExpr(): Marker {
    val first = b.mark()
    var open: ArrayList<Marker>? = null
    var forms: ArrayList<IElementType>? = null
    while (true) {
        advance() // 'if'
        if (condition() == null) error("Expression expected")
        if (at(T.LBRACE)) block() else error("'{' expected")
        if (!at(T.KW_ELSE)) break
        if (open == null) {
            open = ArrayList(4)
            forms = ArrayList(4)
        }
        open += b.mark()
        forms!! += E.ELSE_BRANCH
        advance() // 'else'
        if (at(T.KW_IF)) {
            open += b.mark()
            forms += E.IF_EXPR
            continue
        }
        if (at(T.LBRACE)) block() else error("'{' or 'if' expected")
        break
    }
    if (open != null) {
        for (index in open.indices.reversed()) open[index].done(forms!![index])
    }
    first.done(E.IF_EXPR)
    return first
}

private val ARM_RECOVERY: TokenSet = TokenSet.create(T.COMMA, T.RBRACE, T.FAT_ARROW)

/** `match value { pattern if guard => result, ... }` */
private fun RattleParsing.matchExpr(): Marker {
    val mark = b.mark()
    advance()
    if (condition() == null) error("Expression expected")
    if (at(T.LBRACE)) {
        val arms = b.mark()
        advance()
        while (!b.eof() && !at(T.RBRACE)) {
            val before = b.rawTokenIndex()
            matchArm()
            if (b.rawTokenIndex() == before) {
                val stray = b.mark()
                advance()
                errorCount++
                stray.error("Pattern expected")
            }
        }
        expect(T.RBRACE)
        arms.done(E.MATCH_ARM_LIST)
    } else {
        error("'{' expected")
    }
    mark.done(E.MATCH_EXPR)
    return mark
}

private fun RattleParsing.matchArm() {
    val arm = b.mark()
    attributes()
    if (!pattern()) {
        arm.drop()
        recover("Pattern expected", ARM_RECOVERY)
        eat(T.COMMA)
        return
    }
    if (at(T.KW_IF)) {
        val guard = b.mark()
        advance()
        if (expr() == null) error("Expression expected")
        guard.done(E.MATCH_ARM_GUARD)
    }
    expect(T.FAT_ARROW)
    if (atBlockLike()) {
        // the arm ends at the `}`, unless a `.` or a `?` goes on with the value
        val value = blockLike()
        if (at(T.DOT) || at(T.QUESTION)) {
            operators(suffixes(value), Precedence.ASSIGNMENT, true)
            if (!at(T.COMMA) && !at(T.RBRACE)) error("',' expected")
        }
    } else {
        if (expr() == null) error("Expression expected")
        if (!at(T.COMMA) && !at(T.RBRACE)) error("',' expected")
    }
    arm.done(E.MATCH_ARM)
    eat(T.COMMA)
}
