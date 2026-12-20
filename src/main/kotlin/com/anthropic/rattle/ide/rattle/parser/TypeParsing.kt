package com.anthropic.rattle.ide.rattle.parser

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes as T
import com.anthropic.rattle.ide.rattle.parser.RattleParsing.Companion.NAMES
import com.anthropic.rattle.ide.rattle.psi.RattleElementTypes as E
import com.intellij.psi.tree.TokenSet

private val TYPE_STARTS: TokenSet = TokenSet.orSet(
    NAMES,
    TokenSet.create(
        T.COLON_COLON, T.LT, T.AND, T.STAR, T.LPAREN, T.LBRACKET, T.KW_DYN, T.KW_FN, T.KW_FOR, T.KW_UNSAFE,
        T.KW_EXTERN, T.BANG, T.KW_UNDERSCORE, T.KW_IMPL,
    ),
)

internal fun RattleParsing.atTypeStart(): Boolean = at(TYPE_STARTS)

/** A type. Returns false, having read nothing, when none starts here. */
internal fun RattleParsing.type(): Boolean {
    if (!atTypeStart()) return false
    return nested(true) {
        typeAtStart()
        true
    }
}

private fun RattleParsing.typeAtStart() {
    when (b.tokenType) {
        T.AND -> {
            // `&&T` is two `&` to the lexer, so it is a reference to a reference with no more ado
            val mark = b.mark()
            advance()
            if (at(T.LIFETIME)) lifetime()
            borrowAccess()
            if (!type()) error("Type expected")
            mark.done(E.REF_TYPE)
        }
        T.STAR -> {
            val mark = b.mark()
            advance()
            if (!eat(T.KW_CONST) && !eat(T.KW_MUT)) error("'const' or 'mut' expected")
            if (!type()) error("Type expected")
            mark.done(E.PTR_TYPE)
        }
        T.LPAREN -> tupleType()
        T.LBRACKET -> {
            val mark = b.mark()
            advance()
            if (!type()) error("Type expected")
            if (eat(T.SEMICOLON)) {
                if (expr() == null) error("Expression expected")
                expect(T.RBRACKET)
                mark.done(E.ARRAY_TYPE)
            } else {
                expect(T.RBRACKET)
                mark.done(E.SLICE_TYPE)
            }
        }
        T.KW_DYN -> {
            val mark = b.mark()
            advance()
            typeBoundList()
            mark.done(E.DYN_TYPE)
        }
        T.KW_IMPL -> {
            val mark = b.mark()
            advance()
            typeBoundList()
            mark.done(E.IMPL_TYPE)
        }
        T.KW_FN, T.KW_FOR, T.KW_UNSAFE, T.KW_EXTERN -> fnPtrType()
        T.BANG -> {
            val mark = b.mark()
            advance()
            mark.done(E.NEVER_TYPE)
        }
        T.KW_UNDERSCORE -> {
            val mark = b.mark()
            advance()
            mark.done(E.INFER_TYPE)
        }
        else -> {
            val path = path(PathMode.TYPE) ?: return
            if (at(T.BANG) && nth(1).let { it === T.LPAREN || it === T.LBRACKET || it === T.LBRACE }) {
                val call = path.precede()
                val type = call.precede()
                advance()
                tokenTree()
                call.done(E.MACRO_CALL)
                type.done(E.MACRO_TYPE)
            } else {
                path.precede().done(E.PATH_TYPE)
            }
        }
    }
}

/** Nothing, `mut`, `pin mut` or `pin const` after the `&` of a type, a borrow or a receiver. */
internal fun RattleParsing.borrowAccess() {
    if (atWord("pin") && nth(1).let { it === T.KW_MUT || it === T.KW_CONST }) {
        advance()
        advance()
    } else {
        eat(T.KW_MUT)
    }
}

/** `()`, `(A)`, `(A,)`, `(A, B)` */
private fun RattleParsing.tupleType() {
    val mark = b.mark()
    advance()
    if (eat(T.RPAREN)) {
        mark.done(E.TUPLE_TYPE)
        return
    }
    if (!type()) error("Type expected")
    if (eat(T.RPAREN)) {
        mark.done(E.PAREN_TYPE)
        return
    }
    if (!eat(T.COMMA)) error("',' or ')' expected")
    typeList(T.RPAREN)
    expect(T.RPAREN)
    mark.done(E.TUPLE_TYPE)
}

/** Types with commas between them, up to [closer], which is not read. */
internal fun RattleParsing.typeList(closer: com.intellij.psi.tree.IElementType) {
    while (!b.eof() && !at(closer)) {
        if (!type()) {
            error("Type expected")
            break
        }
        if (!eat(T.COMMA)) {
            if (!at(closer)) error("',' or '${RattleParsing.tokenName(closer)}' expected")
            if (!atTypeStart()) break
        }
    }
}

/** `for<'a> unsafe extern "C" fn<l>(A, name: B) -> C` */
private fun RattleParsing.fnPtrType() {
    val mark = b.mark()
    if (at(T.KW_FOR)) forLifetimes()
    eat(T.KW_UNSAFE)
    if (eat(T.KW_EXTERN)) {
        if (!eat(T.STRING)) error("ABI expected")
    }
    expect(T.KW_FN)
    if (at(T.LT)) typeArgumentList()
    if (expect(T.LPAREN)) {
        while (!b.eof() && !at(T.RPAREN)) {
            val param = b.mark()
            // only a function type names its inputs
            if ((at(T.IDENTIFIER) || at(T.KW_UNDERSCORE)) && nth(1) === T.COLON) {
                advance()
                advance()
            }
            if (!type()) {
                param.drop()
                error("Type expected")
                break
            }
            param.done(E.FN_PTR_PARAM)
            if (!eat(T.COMMA)) {
                if (!at(T.RPAREN)) error("',' or ')' expected")
                if (!atTypeStart()) break
            }
        }
        expect(T.RPAREN)
    }
    retType()
    mark.done(E.FN_PTR_TYPE)
}

/** `-> Type`, or nothing. */
internal fun RattleParsing.retType() {
    if (!at(T.ARROW)) return
    val mark = b.mark()
    advance()
    if (!type()) error("Type expected")
    mark.done(E.RET_TYPE)
}

/** `for<'a, 'b>`; the parser is at the `for`. */
internal fun RattleParsing.forLifetimes() {
    val mark = b.mark()
    advance()
    if (expect(T.LT)) {
        while (!b.eof() && !at(T.GT)) {
            if (!at(T.LIFETIME)) {
                error("Lifetime expected")
                break
            }
            val param = b.mark()
            advance()
            param.done(E.LIFETIME_PARAM)
            if (!eat(T.COMMA) && !at(T.GT)) {
                error("',' or '>' expected")
                break
            }
        }
        expect(T.GT)
    }
    mark.done(E.FOR_LIFETIMES)
}

// ---- bounds -------------------------------------------------------------------------------------------------------

/** True where a bound can start; a word that starts a clause or `logic l` does not. */
internal fun RattleParsing.atBound(): Boolean = when (b.tokenType) {
    T.LIFETIME, T.LPAREN, T.QUESTION, T.KW_FOR -> !(at(T.KW_FOR) && nth(1) === T.STRING)
    T.KW_USE -> nth(1) === T.LT
    else -> atPlainPath() && !atClause() && !atLogic()
}

/** `Bound + ?Sized + 'a`: any number of bounds, also none. */
internal fun RattleParsing.typeBoundList() {
    val list = b.mark()
    while (atBound()) {
        typeBound()
        if (!eat(T.PLUS)) {
            if (atBound()) error("'+' expected") else break
        }
    }
    list.done(E.TYPE_BOUND_LIST)
}

private fun RattleParsing.typeBound() {
    val bound = b.mark()
    when {
        at(T.LIFETIME) -> lifetime()
        at(T.KW_USE) -> {
            advance()
            advance() // '<'
            while (!b.eof() && !at(T.GT)) {
                if (at(T.LIFETIME)) {
                    lifetime()
                } else if (at(NAMES)) {
                    val name = b.mark()
                    advance()
                    name.done(E.PATH)
                } else {
                    error("Name or lifetime expected")
                    break
                }
                if (!eat(T.COMMA) && !at(T.GT)) {
                    error("',' or '>' expected")
                    break
                }
            }
            expect(T.GT)
        }
        else -> {
            val hasParen = eat(T.LPAREN)
            eat(T.QUESTION)
            if (at(T.KW_FOR)) forLifetimes()
            if (!atPlainPath() || path(PathMode.TYPE) == null) error("Trait expected")
            if (hasParen) expect(T.RPAREN)
        }
    }
    bound.done(E.TYPE_BOUND)
}
