package com.anthropic.rattle.ide.rattle.parser

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes as T
import com.anthropic.rattle.ide.rattle.parser.RattleParsing.Companion.CLOSERS
import com.anthropic.rattle.ide.rattle.psi.RattleElementTypes as E
import com.intellij.psi.tree.IElementType

/** The outer attributes `#[...]` that stand here. Returns true if there was one. */
internal fun RattleParsing.attributes(): Boolean {
    if (!at(T.POUND)) return false
    var any = false
    while (at(T.POUND) && nth(1) === T.LBRACKET) {
        attribute()
        any = true
    }
    return any
}

/** `#[name]`, `#[name(arguments)]`, `#[name = value]`, `#![...]`; the parser is at the `#`. */
internal fun RattleParsing.attribute() {
    val mark = b.mark()
    advance()
    eat(T.BANG)
    if (expect(T.LBRACKET)) {
        meta()
        expect(T.RBRACKET)
    }
    mark.done(E.ATTRIBUTE)
}

/** What stands in the brackets of an attribute: `name`, `name(arguments)`, `name = value`, `unsafe(name)`. */
internal fun RattleParsing.meta(): Boolean {
    if (at(T.KW_UNSAFE)) {
        advance()
    } else if (!atPlainPath() || path(PathMode.PLAIN) == null) {
        error("Name expected")
        return false
    }
    if (eat(T.EQ) && expr() == null) error("Expression expected")
    if (at(T.LPAREN) || at(T.LBRACKET) || at(T.LBRACE)) tokenTree()
    return true
}

/**
 * A group of tokens in brackets, with the groups inside it as nodes of their own; the parser is at the opening
 * bracket. Nothing recurses: the open groups are kept in a list.
 *
 * A closing bracket of another kind ends the group that it closes and those inside it, which are then reported
 * as not closed. One that closes no open group belongs to the code around the macro, so everything ends there.
 */
internal fun RattleParsing.tokenTree() {
    val open = ArrayList<Marker>(4)
    val closers = ArrayList<IElementType>(4)
    while (true) {
        val type = b.tokenType
        if (type == null) {
            error("'${RattleParsing.tokenName(closers.last())}' expected")
            break
        }
        val closer = RattleParsing.closerOf(type)
        if (closer != null) {
            open += b.mark()
            closers += closer
            advance()
        } else if (CLOSERS.contains(type)) {
            val index = closers.lastIndexOf(type)
            if (index < 0) {
                error("'${RattleParsing.tokenName(closers.last())}' expected")
                break
            }
            while (closers.size > index + 1) {
                error("'${RattleParsing.tokenName(closers.last())}' expected")
                closers.removeAt(closers.lastIndex)
                open.removeAt(open.lastIndex).done(E.TOKEN_TREE)
            }
            advance()
            closers.removeAt(closers.lastIndex)
            open.removeAt(open.lastIndex).done(E.TOKEN_TREE)
            if (open.isEmpty()) return
        } else {
            advance()
        }
    }
    for (index in open.indices.reversed()) open[index].done(E.TOKEN_TREE)
}
