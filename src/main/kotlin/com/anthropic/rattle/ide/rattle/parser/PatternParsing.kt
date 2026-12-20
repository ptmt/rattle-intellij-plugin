package com.anthropic.rattle.ide.rattle.parser

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes as T
import com.anthropic.rattle.ide.rattle.parser.RattleParsing.Companion.LITERALS
import com.anthropic.rattle.ide.rattle.parser.RattleParsing.Companion.NAMES
import com.anthropic.rattle.ide.rattle.psi.RattleElementTypes as E
import com.intellij.psi.tree.TokenSet

private val PATTERN_STARTS: TokenSet = TokenSet.orSet(
    NAMES,
    LITERALS,
    TokenSet.create(
        T.KW_REF, T.KW_MUT, T.COLON_COLON, T.LT, T.KW_UNDERSCORE, T.DOT_DOT, T.DOT_DOT_EQ, T.LPAREN, T.LBRACKET,
        T.AND, T.MINUS,
    ),
)

internal fun RattleParsing.atPatternStart(): Boolean = at(PATTERN_STARTS)

/** A pattern with its alternatives: `A | B(_)`, and a `|` before the first one. Returns false if none starts here. */
internal fun RattleParsing.pattern(): Boolean {
    val whole: Marker
    if (at(T.OR)) {
        whole = b.mark()
        advance()
        if (alternativeOrNull() == null) error("Pattern expected")
    } else {
        val first = alternativeOrNull() ?: return false
        if (!at(T.OR)) return true
        whole = first.precede()
    }
    while (eat(T.OR)) {
        if (alternativeOrNull() == null) {
            error("Pattern expected")
            break
        }
    }
    whole.done(E.PAT_OR)
    return true
}

/** A pattern with no `|` at its top: what a parameter is, and each alternative of a pattern. */
internal fun RattleParsing.patternNoTopAlt(): Boolean = alternativeOrNull() != null

private fun RattleParsing.alternativeOrNull(): Marker? {
    if (!atPatternStart()) return null
    return nested(null) { alternative() }
}

/** True at `pin` before `mut`, `const` or a name, where it is a keyword. */
private fun RattleParsing.atPin(): Boolean =
    atWord("pin") && nth(1).let { it === T.KW_MUT || it === T.KW_CONST || it === T.IDENTIFIER || it === T.KW_SELF }

private fun RattleParsing.alternative(): Marker {
    when (val type = b.tokenType) {
        T.KW_REF, T.KW_MUT -> return binding()
        T.KW_UNDERSCORE -> {
            val mark = b.mark()
            advance()
            mark.done(E.PAT_WILD)
            return mark
        }
        T.DOT_DOT, T.DOT_DOT_EQ -> {
            val mark = b.mark()
            advance()
            // `..` before the end of a list is the rest of it; any other `..` starts a range
            if (type === T.DOT_DOT && !atRangeEnd()) {
                mark.done(E.PAT_REST)
            } else {
                if (!rangeEnd()) error("Pattern expected")
                mark.done(E.PAT_RANGE)
            }
            return mark
        }
        T.LPAREN -> return tuplePattern()
        T.LBRACKET -> {
            val mark = b.mark()
            advance()
            patternList(T.RBRACKET)
            expect(T.RBRACKET)
            mark.done(E.PAT_SLICE)
            return mark
        }
        T.AND -> {
            // `&&x` is two `&` to the lexer
            val mark = b.mark()
            advance()
            eat(T.KW_MUT)
            if (!patternNoTopAlt()) error("Pattern expected")
            mark.done(E.PAT_REF)
            return mark
        }
        T.IDENTIFIER -> {
            val next = nth(1)
            val startsPath = next === T.COLON_COLON || next === T.LPAREN || next === T.LBRACE || next === T.BANG ||
                next === T.DOT_DOT || next === T.DOT_DOT_EQ
            // a lone name is a binding; the resolver says later whether it is a constant
            return if (startsPath) pathPattern() else binding()
        }
        T.KW_SELF, T.KW_SELF_TYPE, T.KW_CRATE, T.KW_SUPER, T.COLON_COLON, T.LT -> return pathPattern()
        else -> return rangeRest(literalPattern())
    }
}

/** `x`, `mut x`, `ref pin mut x`, `x @ pattern` */
private fun RattleParsing.binding(): Marker {
    val mark = b.mark()
    eat(T.KW_REF)
    if (atPin()) {
        advance()
        if (!eat(T.KW_CONST)) eat(T.KW_MUT)
    } else {
        eat(T.KW_MUT)
    }
    if (at(T.IDENTIFIER) || at(T.KW_SELF)) advance() else error("Name expected")
    if (eat(T.AT)) {
        if (!patternNoTopAlt()) error("Pattern expected")
    }
    mark.done(E.PAT_BINDING)
    return mark
}

/** A pattern that starts with a path: `Kind::Plain`, `Some(x)`, `Point { x, .. }`, `name!(..)`, `MIN..=MAX`. */
private fun RattleParsing.pathPattern(): Marker {
    val path = path(PathMode.VALUE)!!
    val mark = path.precede()
    when {
        at(T.LPAREN) -> {
            advance()
            patternList(T.RPAREN)
            expect(T.RPAREN)
            mark.done(E.PAT_TUPLE_STRUCT)
        }
        at(T.LBRACE) -> {
            advance()
            patternFields()
            expect(T.RBRACE)
            mark.done(E.PAT_STRUCT)
        }
        at(T.BANG) && nth(1).let { it === T.LPAREN || it === T.LBRACKET || it === T.LBRACE } -> {
            val call = path.precede()
            advance()
            tokenTree()
            call.done(E.MACRO_CALL)
            mark.done(E.PAT_MACRO)
        }
        else -> {
            mark.done(E.PAT_PATH)
            return rangeRest(mark)
        }
    }
    return mark
}

/** `-1`, `"text"`, `true` */
private fun RattleParsing.literalPattern(): Marker {
    val mark = b.mark()
    eat(T.MINUS)
    if (at(LITERALS)) literal() else error("Pattern expected")
    mark.done(E.PAT_LITERAL)
    return mark
}

/** `..=end` after the start of a range, which is the node at [start]. */
private fun RattleParsing.rangeRest(start: Marker): Marker {
    if (!at(T.DOT_DOT) && !at(T.DOT_DOT_EQ)) return start
    val range = start.precede()
    advance()
    rangeEnd()
    range.done(E.PAT_RANGE)
    return range
}

/** The end of a range, which is a literal or a path. Returns false when the range is open. */
private fun RattleParsing.rangeEnd(): Boolean {
    if (atPath()) {
        path(PathMode.VALUE)?.precede()?.done(E.PAT_PATH)
        return true
    }
    if (at(LITERALS) || at(T.MINUS)) {
        literalPattern()
        return true
    }
    return false
}

/** True after a `..` that no end of a range follows. */
private fun RattleParsing.atRangeEnd(): Boolean = atPath() || at(LITERALS) || at(T.MINUS)

/** `()`, `(a)`, `(a,)`, `(a, b)`, `(..)` */
private fun RattleParsing.tuplePattern(): Marker {
    val mark = b.mark()
    advance()
    if (eat(T.RPAREN)) {
        mark.done(E.PAT_TUPLE)
        return mark
    }
    val isRest = at(T.DOT_DOT) && !nth(1).let { it != null && (NAMES.contains(it) || LITERALS.contains(it) || it === T.MINUS) }
    if (!pattern()) error("Pattern expected")
    if (!isRest && eat(T.RPAREN)) {
        mark.done(E.PAT_PAREN)
        return mark
    }
    if (!eat(T.COMMA) && !at(T.RPAREN)) error("',' or ')' expected")
    patternList(T.RPAREN)
    expect(T.RPAREN)
    mark.done(E.PAT_TUPLE)
    return mark
}

/** Patterns with commas between them, up to [closer], which is not read. */
private fun RattleParsing.patternList(closer: com.intellij.psi.tree.IElementType) {
    while (!b.eof() && !at(closer)) {
        if (!pattern()) {
            error("Pattern expected")
            break
        }
        if (!eat(T.COMMA)) {
            if (!at(closer)) error("',' or '${RattleParsing.tokenName(closer)}' expected")
            if (!atPatternStart()) break
        }
    }
}

/** `x, y: 0, ref mut z, ..` between the braces of a struct pattern. */
private fun RattleParsing.patternFields() {
    while (!b.eof() && !at(T.RBRACE)) {
        if (eat(T.DOT_DOT)) break
        val field = b.mark()
        attributes()
        if (nth(1) === T.COLON && (at(T.IDENTIFIER) || at(T.NUMBER))) {
            advance()
            advance()
            if (!pattern()) error("Pattern expected")
        } else if (at(T.IDENTIFIER) || at(T.KW_REF) || at(T.KW_MUT)) {
            binding()
        } else {
            field.drop()
            error("Field expected")
            break
        }
        field.done(E.PAT_FIELD)
        if (!eat(T.COMMA)) {
            if (!at(T.RBRACE)) error("',' or '}' expected")
            if (!at(T.IDENTIFIER) && !at(T.KW_REF) && !at(T.KW_MUT) && !at(T.DOT_DOT)) break
        }
    }
}
