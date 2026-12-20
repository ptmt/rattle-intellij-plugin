package com.anthropic.rattle.ide.rattle.parser

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes as T
import com.anthropic.rattle.ide.rattle.parser.RattleParsing.Companion.LITERALS
import com.anthropic.rattle.ide.rattle.parser.RattleParsing.Companion.NAMES
import com.anthropic.rattle.ide.rattle.parser.RattleParsing.Companion.TRIVIA
import com.anthropic.rattle.ide.rattle.psi.RattleElementTypes as E

/** Where a path stands, which decides how its generic arguments are written. */
internal enum class PathMode {
    /** `Vec<T>`, `Fn(A) -> B`: the arguments follow the name. */
    TYPE,

    /** `Vec::<T>::new`: the arguments follow a `::`, since `<` after a name is a comparison. */
    VALUE,

    /** `a::b` of a `use`, a visibility or an attribute: no arguments. */
    PLAIN,
}

/** True where a path with no `<T as Trait>` before it can start. */
internal fun RattleParsing.atPlainPath(): Boolean = at(NAMES) || at(T.COLON_COLON)

internal fun RattleParsing.atPath(): Boolean = atPlainPath() || at(T.LT)

/**
 * A path, one node for each segment: `a::b::c` is `PATH(PATH(PATH(a) :: b) :: c)`. Returns the node of the last
 * segment, or null when no path starts here.
 */
internal fun RattleParsing.path(mode: PathMode): Marker? {
    var path = b.mark()
    when {
        at(T.LT) -> {
            // `<T as Trait>::name`; the `<` of a nested qualifier is a token of its own
            val qualifier = b.mark()
            advance()
            if (!type()) error("Type expected")
            if (eat(T.KW_AS)) {
                if (!atPlainPath() || path(PathMode.TYPE) == null) error("Trait expected")
            }
            expect(T.GT)
            qualifier.done(E.TYPE_QUALIFIER)
            expect(T.COLON_COLON)
            if (!segmentName()) {
                path.done(E.PATH)
                return path
            }
            segmentArguments(mode)
        }
        at(T.COLON_COLON) -> {
            advance()
            if (!segmentName()) {
                path.done(E.PATH)
                return path
            }
            segmentArguments(mode)
        }
        at(NAMES) -> {
            advance()
            segmentArguments(mode)
        }
        else -> {
            path.drop()
            return null
        }
    }
    path.done(E.PATH)
    // `::{` and `::*` belong to a `use`, and `::<` was read with its segment
    while (at(T.COLON_COLON) && nth(1).let { it != null && NAMES.contains(it) }) {
        val longer = path.precede()
        advance()
        advance()
        segmentArguments(mode)
        longer.done(E.PATH)
        path = longer
    }
    return path
}

private fun RattleParsing.segmentName(): Boolean {
    if (at(NAMES)) {
        advance()
        return true
    }
    error("Name expected")
    return false
}

/** The generic arguments of a segment: `::<T>` anywhere, `<T>` and `(A) -> B` where a type stands. */
private fun RattleParsing.segmentArguments(mode: PathMode) {
    if (mode == PathMode.PLAIN) return
    if (at(T.COLON_COLON) && nth(1) === T.LT) {
        advance()
        typeArgumentList()
    } else if (mode == PathMode.TYPE) {
        if (at(T.LT)) {
            typeArgumentList()
            // the arguments were levels if inputs follow, as in `Fn<l>(A)`
            if (at(T.LPAREN)) fnSugarArguments()
        } else if (at(T.LPAREN)) {
            fnSugarArguments()
        }
    }
}

/** `(A, B) -> C` of `Fn(A, B) -> C`. */
private fun RattleParsing.fnSugarArguments() {
    val mark = b.mark()
    advance()
    typeList(T.RPAREN)
    expect(T.RPAREN)
    mark.done(E.FN_SUGAR_ARGS)
    retType()
}

/** `<'a, T, 4, { N }, Item = U, Item: Bound>`; the parser is at the `<`. */
internal fun RattleParsing.typeArgumentList() {
    val list = b.mark()
    advance()
    while (!b.eof() && !at(T.GT)) {
        val before = b.rawTokenIndex()
        if (!typeArgument()) {
            error("Type expected")
            break
        }
        if (!eat(T.COMMA)) {
            if (!at(T.GT)) error("',' or '>' expected")
            // a missing comma between two arguments: go on with the next one
            if (at(T.GT) || !atTypeArgumentStart()) break
        }
        if (b.rawTokenIndex() == before) break
    }
    expect(T.GT)
    list.done(E.TYPE_ARGUMENT_LIST)
}

private fun RattleParsing.atTypeArgumentStart(): Boolean =
    at(T.LIFETIME) || at(LITERALS) || at(T.MINUS) || at(T.LBRACE) || atTypeStart()

private fun RattleParsing.typeArgument(): Boolean {
    when {
        at(T.LIFETIME) -> lifetime()
        at(LITERALS) -> {
            val argument = b.mark()
            literal()
            argument.done(E.CONST_ARG)
        }
        at(T.MINUS) -> {
            val argument = b.mark()
            val negation = b.mark()
            advance()
            if (at(T.NUMBER)) literal() else error("Number expected")
            negation.done(E.UNARY_EXPR)
            argument.done(E.CONST_ARG)
        }
        at(T.LBRACE) -> {
            val argument = b.mark()
            blockExpr()
            argument.done(E.CONST_ARG)
        }
        at(T.IDENTIFIER) && isAssocTypeBindingAhead() -> {
            val binding = b.mark()
            advance()
            if (at(T.LT)) typeArgumentList()
            if (eat(T.EQ)) {
                if (!type()) error("Type expected")
            } else {
                advance() // ':'
                typeBoundList()
            }
            binding.done(E.ASSOC_TYPE_BINDING)
        }
        else -> return type()
    }
    return true
}

/**
 * True at `Item =`, `Item:`, `Item<'a> =` and `Item<'a>:`, which name an associated type of the trait and are not
 * types themselves. The arguments in angle brackets are passed over token by token, without parsing them.
 */
private fun RattleParsing.isAssocTypeBindingAhead(): Boolean {
    var index = 1
    fun next(): com.intellij.psi.tree.IElementType? {
        while (true) {
            val type = b.rawLookup(index) ?: return null
            if (!TRIVIA.contains(type)) return type
            index++
        }
    }
    var type = next()
    if (type === T.LT) {
        var open = 0
        var steps = 0
        while (true) {
            when (type) {
                null, T.SEMICOLON, T.LBRACE, T.RBRACE -> return false
                T.LT -> open++
                T.GT -> open--
                else -> {}
            }
            index++
            if (open == 0) break
            if (++steps > 256) return false
            type = next()
        }
        type = next()
    }
    return type === T.EQ || type === T.COLON
}

/** A lifetime where it is used: `'a`, `'static`, `'_`. */
internal fun RattleParsing.lifetime() {
    val mark = b.mark()
    advance()
    mark.done(E.LIFETIME)
}

/** A literal token as an expression. */
internal fun RattleParsing.literal(): Marker {
    val mark = b.mark()
    advance()
    mark.done(E.LIT_EXPR)
    return mark
}
