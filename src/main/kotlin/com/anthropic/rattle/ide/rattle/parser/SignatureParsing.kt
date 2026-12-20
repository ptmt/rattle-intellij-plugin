package com.anthropic.rattle.ide.rattle.parser

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes as T
import com.anthropic.rattle.ide.rattle.parser.RattleParsing.Companion.LITERALS
import com.anthropic.rattle.ide.rattle.psi.RattleElementTypes as E

// ---- generic parameters -------------------------------------------------------------------------------------------

/** `<'a, T: Bound = Default, const N: usize = 4, level l>`, or nothing. */
internal fun RattleParsing.typeParamList() {
    if (!at(T.LT)) return
    val list = b.mark()
    advance()
    while (!b.eof() && !at(T.GT)) {
        if (!typeParam()) {
            error("Generic parameter expected")
            break
        }
        if (!eat(T.COMMA) && !at(T.GT)) {
            error("',' or '>' expected")
            if (!at(T.LIFETIME) && !at(T.IDENTIFIER) && !at(T.KW_CONST)) break
        }
    }
    expect(T.GT)
    list.done(E.TYPE_PARAM_LIST)
}

private fun RattleParsing.typeParam(): Boolean {
    val param = b.mark()
    attributes()
    when {
        at(T.LIFETIME) -> {
            advance()
            if (eat(T.COLON)) typeBoundList()
            param.done(E.LIFETIME_PARAM)
        }
        at(T.KW_CONST) -> {
            advance()
            expect(T.IDENTIFIER)
            if (expect(T.COLON) && !type()) error("Type expected")
            if (eat(T.EQ)) constDefault()
            param.done(E.CONST_PARAM)
        }
        atWord("level") && nth(1) === T.IDENTIFIER -> {
            advance()
            advance()
            param.done(E.LEVEL_PARAM)
        }
        at(T.IDENTIFIER) -> {
            advance()
            if (eat(T.COLON)) typeBoundList()
            if (eat(T.EQ) && !type()) error("Type expected")
            param.done(E.TYPE_PARAM)
        }
        else -> {
            param.drop()
            return false
        }
    }
    return true
}

/** The default of a constant parameter: a literal, a block, or a name. */
private fun RattleParsing.constDefault() {
    when {
        at(LITERALS) -> literal()
        at(T.MINUS) -> {
            val negation = b.mark()
            advance()
            if (at(T.NUMBER)) literal() else error("Number expected")
            negation.done(E.UNARY_EXPR)
        }
        at(T.LBRACE) -> blockExpr()
        atPath() -> path(PathMode.VALUE)?.precede()?.done(E.PATH_EXPR)
        else -> error("Value expected")
    }
}

// ---- where --------------------------------------------------------------------------------------------------------

/** True at `logic l`, which gives the level of an item and can stand where a `where` clause can. */
internal fun RattleParsing.atLogic(): Boolean = atWord("logic") && nth(1) === T.IDENTIFIER

/** `where T: Bound, 'a: 'b logic l`, or only `logic l`, or nothing. */
internal fun RattleParsing.whereClause() {
    if (!at(T.KW_WHERE) && !atLogic()) return
    val clause = b.mark()
    eat(T.KW_WHERE)
    while (!atWhereEnd()) {
        if (!wherePredicate()) {
            error("Type or lifetime expected")
            break
        }
        // `logic l` needs no comma before it
        if (!atWhereEnd() && !atLogic()) {
            if (!expect(T.COMMA)) break
        }
    }
    clause.done(E.WHERE_CLAUSE)
}

private fun RattleParsing.atWhereEnd(): Boolean =
    b.eof() || at(T.LBRACE) || at(T.SEMICOLON) || at(T.EQ) || atClause()

private fun RattleParsing.wherePredicate(): Boolean {
    val predicate = b.mark()
    if (atLogic()) {
        advance()
        advance()
        predicate.done(E.LOGIC_PRED)
        return true
    }
    // `l >= 1`: the lexer gives `>=` in two pieces
    if (at(T.IDENTIFIER) && nth(1) === T.GT && nth(2) === T.EQ) {
        advance()
        val sign = b.mark()
        advance()
        advance()
        sign.collapse(T.GE)
        if (condition() == null) error("Expression expected")
        predicate.done(E.LEVEL_BOUND_PRED)
        return true
    }
    if (at(T.KW_FOR)) forLifetimes()
    if (at(T.LIFETIME)) {
        lifetime()
    } else if (!type()) {
        predicate.drop()
        return false
    }
    if (expect(T.COLON)) typeBoundList()
    predicate.done(E.WHERE_PRED)
    return true
}

// ---- parameters ---------------------------------------------------------------------------------------------------

/** `(self, a: A, mut b: B)` of a function; the parser is at the `(`. */
internal fun RattleParsing.fnParamList() {
    val list = b.mark()
    advance()
    while (!b.eof() && !at(T.RPAREN)) {
        if (!fnParam()) {
            error("Parameter expected")
            break
        }
        if (!eat(T.COMMA)) {
            if (!at(T.RPAREN)) error("',' or ')' expected")
            if (!atPatternStart()) break
        }
    }
    expect(T.RPAREN)
    list.done(E.VALUE_PARAM_LIST)
}

private fun RattleParsing.fnParam(): Boolean {
    val param = b.mark()
    attributes()
    if (atSelfParam()) {
        if (eat(T.AND)) {
            if (at(T.LIFETIME)) lifetime()
            borrowAccess()
        } else if (atWord("pin")) {
            advance()
            if (!eat(T.KW_CONST)) eat(T.KW_MUT)
        } else {
            eat(T.KW_MUT)
        }
        advance() // 'self'
        if (eat(T.COLON) && !type()) error("Type expected")
        param.done(E.SELF_PARAM)
        return true
    }
    if (!patternNoTopAlt()) {
        param.drop()
        return false
    }
    if (eat(T.COLON) && !type()) error("Type expected")
    param.done(E.VALUE_PARAM)
    return true
}

/** True at `self`, `mut self`, `pin self`, `&self`, `&'a self`, `&mut self`, `&'a pin mut self`. */
private fun RattleParsing.atSelfParam(): Boolean {
    var next = 0
    if (at(T.AND)) {
        next = 1
        if (nth(next) === T.LIFETIME) next++
        if (nth(next) === T.IDENTIFIER && nth(next + 1).let { it === T.KW_MUT || it === T.KW_CONST }) next += 2
        else if (nth(next) === T.KW_MUT) next++
    } else if (at(T.KW_MUT)) {
        next = 1
    } else if (atWord("pin")) {
        next = if (nth(1).let { it === T.KW_MUT || it === T.KW_CONST }) 2 else 1
    }
    if (nth(next) !== T.KW_SELF) return false
    // `self::CONSTANT` and `self.field` are not parameters
    val after = nth(next + 1)
    return after !== T.COLON_COLON && after !== T.DOT
}

// ---- clauses ------------------------------------------------------------------------------------------------------

private val CLAUSE_WORDS = arrayOf("always", "canceled", "panics_only_if", "spec", "total_if")

/**
 * True where a clause starts: `requires`, `ensures`, a ghost parameter, `for "target"`, or one of the words that
 * are plain names elsewhere (`always`, `spec`, ...) before a `{` or a label.
 */
internal fun RattleParsing.atClause(): Boolean = when (b.tokenType) {
    T.KW_REQUIRES, T.KW_ENSURES, T.KW_GHOST -> true
    T.KW_FOR -> nth(1) === T.STRING
    T.IDENTIFIER -> nth(1).let { it === T.LBRACE || it === T.IDENTIFIER } && CLAUSE_WORDS.any { atWord(it) }
    else -> false
}

/** The clauses between a signature and a body, in any number. */
internal fun RattleParsing.contractClauses() {
    while (atClause()) contractClause()
}

private fun RattleParsing.contractClause() {
    val clause = b.mark()
    when (b.tokenType) {
        T.KW_GHOST -> {
            advance()
            expect(T.IDENTIFIER)
            expect(T.COLON)
        }
        T.KW_FOR -> {
            advance()
            advance()
        }
        else -> {
            advance()
            eat(T.STAR)
            eat(T.IDENTIFIER)
        }
    }
    if (at(T.LBRACE)) contractBody() else error("'{' expected")
    clause.done(E.CONTRACT_CLAUSE)
}

/**
 * `{ term }`: AnTT text; the parser is at the `{`. The text ends where AnTT says it does, see [AnttText]: a brace
 * in an AnTT comment or string does not count. Its tokens are still those of the Rattle lexer, so the node ends
 * with the token that reaches that place.
 */
internal fun RattleParsing.contractBody() {
    val body = b.mark()
    val end = AnttText.end(b.originalText, b.currentOffset)
    advance()
    if (end >= 0) {
        while (!b.eof() && b.currentOffset < end) advance()
    } else {
        // not closed: take what the braces of the tokens give, which is the rest of the text at worst
        var open = 1
        while (!b.eof() && open > 0) {
            val type = b.tokenType
            if (type === T.LBRACE) open++ else if (type === T.RBRACE) open--
            advance()
        }
        error("'}' expected")
    }
    body.done(E.CONTRACT_BODY)
}
