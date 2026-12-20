package com.anthropic.rattle.ide.rattle.parser

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes as T
import com.anthropic.rattle.ide.rattle.parser.RattleParsing.Companion.ITEM_RECOVERY
import com.anthropic.rattle.ide.rattle.parser.RattleParsing.Companion.NAMES
import com.anthropic.rattle.ide.rattle.psi.RattleElementTypes as E
import com.intellij.psi.tree.IElementType

/** The items of a file, or of the braces of a module, an `impl`, a `trait` or an `extern` block. */
internal fun RattleParsing.items(closer: IElementType?) {
    while (!b.eof() && (closer == null || !at(closer))) {
        val before = b.rawTokenIndex()
        itemOrError()
        if (b.rawTokenIndex() == before) {
            // a token that starts nothing, such as a stray `}`: step over it, so that the items after it are read
            val stray = b.mark()
            advance()
            errorCount++
            stray.error("Item expected")
        }
    }
}

private fun RattleParsing.itemOrError() {
    if (at(T.POUND) && nth(1) === T.BANG) {
        attribute()
        return
    }
    val start = b.mark()
    attributes()
    if (atMacroItem()) {
        macroItem(start)
    } else if (!item(start)) {
        recover("Item expected", ITEM_RECOVERY)
    }
}

/** One item with its attributes, for `$i:item`. Returns false, having read nothing, when none starts here. */
internal fun RattleParsing.singleItem(): Boolean {
    if (at(T.POUND) && nth(1) === T.BANG) {
        attribute()
        return true
    }
    val start = b.mark()
    attributes()
    if (atMacroItem()) {
        macroItem(start)
        return true
    }
    if (item(start)) return true
    return false
}

/** `{ items }`; the parser is at the `{`. */
private fun RattleParsing.itemList() {
    nested(Unit) {
        val list = b.mark()
        advance()
        items(T.RBRACE)
        expect(T.RBRACE)
        list.done(E.ITEM_LIST)
    }
}

/** True at `safe fn`, `safe static` and `asm fn`, where the first word is a keyword. */
private fun RattleParsing.atModifierWord(): Boolean {
    if (!at(T.IDENTIFIER)) return false
    val next = nth(1)
    return (next === T.KW_FN && (atWord("safe") || atWord("asm"))) || (next === T.KW_STATIC && atWord("safe"))
}

private fun RattleParsing.atMacroRules(): Boolean = atWord("macro_rules") && nth(1) === T.BANG

/** At the level of items, any path starts a macro call, unless its first word is a modifier or `macro_rules`. */
private fun RattleParsing.atMacroItem(): Boolean = atPlainPath() && !atModifierWord() && !atMacroRules()

/** True where an item starts among the statements of a block; a name there starts an expression. */
internal fun RattleParsing.atItemInBlock(): Boolean = when (b.tokenType) {
    T.KW_PUB, T.KW_FN, T.KW_STRUCT, T.KW_ENUM, T.KW_TRAIT, T.KW_IMPL, T.KW_TYPE, T.KW_STATIC, T.KW_MOD, T.KW_GHOST,
    T.KW_USE, T.KW_EXTERN, T.KW_FINAL -> true
    T.KW_ASYNC -> nth(1).let { it === T.KW_FN || it === T.KW_UNSAFE }
    // `const { }` and `unsafe { }` are expressions
    T.KW_CONST, T.KW_UNSAFE -> nth(1) !== T.LBRACE
    T.IDENTIFIER -> atMacroRules() || atModifierWord()
    else -> false
}

/** `name! { ... }` and `name!(...);` where an item stands. */
private fun RattleParsing.macroItem(start: Marker) {
    val call = b.mark()
    path(PathMode.VALUE)
    if (!at(T.BANG)) {
        call.drop()
        start.drop()
        recover("Item expected", ITEM_RECOVERY)
        return
    }
    advance()
    val isBraced = at(T.LBRACE)
    if (isBraced || at(T.LPAREN) || at(T.LBRACKET)) tokenTree() else error("'{', '(' or '[' expected")
    call.done(E.MACRO_CALL)
    if (!isBraced) expect(T.SEMICOLON)
    start.done(E.MACRO_ITEM)
}

/**
 * An item whose attributes are read; its node starts at [start]. Returns false, having dropped the marker, when
 * no item follows the visibility and the modifiers.
 */
internal fun RattleParsing.item(start: Marker): Boolean {
    visibility()
    eat(T.KW_FINAL)
    if (at(T.KW_CONST) && nth(1).let { it === T.KW_ASYNC || it === T.KW_UNSAFE || it === T.KW_EXTERN || it === T.KW_FN }) advance()
    eat(T.KW_ASYNC)
    eat(T.KW_UNSAFE)
    if (atModifierWord()) advance()
    when (b.tokenType) {
        T.KW_FN -> function(start)
        T.KW_STRUCT -> {
            advance()
            expect(T.IDENTIFIER)
            typeParamList()
            if (at(T.LPAREN)) {
                tupleFields()
                whereClause()
                expect(T.SEMICOLON)
            } else {
                whereClause()
                if (at(T.LBRACE)) blockFields() else expect(T.SEMICOLON)
            }
            start.done(E.STRUCT_ITEM)
        }
        T.KW_ENUM -> {
            advance()
            expect(T.IDENTIFIER)
            typeParamList()
            whereClause()
            if (at(T.LBRACE)) enumBody() else error("'{' expected")
            start.done(E.ENUM_ITEM)
        }
        T.KW_TRAIT -> {
            advance()
            expect(T.IDENTIFIER)
            typeParamList()
            if (eat(T.COLON)) typeBoundList()
            whereClause()
            if (at(T.LBRACE)) itemList() else error("'{' expected")
            start.done(E.TRAIT_ITEM)
        }
        T.KW_IMPL -> {
            advance()
            typeParamList()
            if (at(T.BANG) || at(T.QUESTION)) advance()
            implTypes()
            if (eat(T.KW_AS)) expect(T.IDENTIFIER)
            whereClause()
            if (at(T.LBRACE)) itemList() else error("'{' expected")
            start.done(E.IMPL_ITEM)
        }
        T.KW_TYPE -> {
            advance()
            expect(T.IDENTIFIER)
            typeParamList()
            if (eat(T.COLON)) typeBoundList()
            whereClause()
            if (eat(T.EQ) && !type()) error("Type expected")
            whereClause()
            expect(T.SEMICOLON)
            start.done(E.TYPE_ALIAS_ITEM)
        }
        T.KW_CONST -> {
            advance()
            if (!eat(T.IDENTIFIER) && !eat(T.KW_UNDERSCORE)) error("Name expected")
            typedValue()
            start.done(E.CONST_ITEM)
        }
        T.KW_STATIC -> {
            advance()
            eat(T.KW_MUT)
            expect(T.IDENTIFIER)
            typedValue()
            start.done(E.STATIC_ITEM)
        }
        T.KW_MOD -> {
            advance()
            expect(T.IDENTIFIER)
            if (at(T.LBRACE)) itemList() else expect(T.SEMICOLON)
            start.done(E.MOD_ITEM)
        }
        T.KW_GHOST -> {
            advance()
            if (at(T.LBRACE)) {
                contractBody()
                expect(T.SEMICOLON)
                start.done(E.GHOST_USE_ITEM)
            } else {
                expect(T.IDENTIFIER)
                if (eat(T.COLON)) {
                    if (at(T.LBRACE)) contractBody() else error("'{' expected")
                }
                if (eat(T.EQ)) {
                    if (at(T.LBRACE)) contractBody() else error("'{' expected")
                }
                expect(T.SEMICOLON)
                start.done(E.GHOST_ITEM)
            }
        }
        T.KW_USE -> {
            advance()
            if (!useTree()) error("Path expected")
            expect(T.SEMICOLON)
            start.done(E.USE_ITEM)
        }
        T.KW_EXTERN -> {
            if (nth(1) === T.KW_CRATE) {
                advance()
                advance()
                if (at(NAMES)) advance() else error("Name expected")
                if (eat(T.KW_AS) && !eat(T.KW_UNDERSCORE)) expect(T.IDENTIFIER)
                expect(T.SEMICOLON)
                start.done(E.EXTERN_CRATE_ITEM)
            } else {
                advance()
                if (!eat(T.STRING)) error("ABI expected")
                if (at(T.KW_FN)) {
                    function(start)
                } else {
                    if (at(T.LBRACE)) itemList() else error("'{' or 'fn' expected")
                    start.done(E.EXTERN_BLOCK)
                }
            }
        }
        T.IDENTIFIER -> {
            if (!atMacroRules()) {
                start.drop()
                return false
            }
            advance()
            advance()
            expect(T.IDENTIFIER)
            val isBraced = at(T.LBRACE)
            if (isBraced || at(T.LPAREN) || at(T.LBRACKET)) tokenTree() else error("'{' expected")
            if (!isBraced) expect(T.SEMICOLON)
            start.done(E.MACRO_DEF)
        }
        else -> {
            start.drop()
            return false
        }
    }
    return true
}

/** All of a function that follows its modifiers and its ABI; the parser is at the `fn`. */
private fun RattleParsing.function(start: Marker) {
    advance()
    expect(T.IDENTIFIER)
    typeParamList()
    if (at(T.LPAREN)) fnParamList() else error("'(' expected")
    retType()
    whereClause()
    contractClauses()
    if (at(T.LBRACE)) block() else expect(T.SEMICOLON)
    start.done(E.FN_ITEM)
}

/** `Trait for Type`, or only a type. The trait is a bare path; the type that the `impl` is for is a type node. */
private fun RattleParsing.implTypes() {
    if (!atPlainPath()) {
        if (!type()) error("Type expected")
        return
    }
    val path = path(PathMode.TYPE) ?: return
    if (at(T.BANG) && nth(1).let { it === T.LPAREN || it === T.LBRACKET || it === T.LBRACE }) {
        val call = path.precede()
        val type = call.precede()
        advance()
        tokenTree()
        call.done(E.MACRO_CALL)
        type.done(E.MACRO_TYPE)
    } else if (eat(T.KW_FOR)) {
        if (!type()) error("Type expected")
    } else {
        path.precede().done(E.PATH_TYPE)
    }
}

/** `: Type = value;` of a constant or a static. */
private fun RattleParsing.typedValue() {
    if (expect(T.COLON) && !type()) error("Type expected")
    if (eat(T.EQ) && expr() == null) error("Expression expected")
    expect(T.SEMICOLON)
}

/** `{ a: A, pin b: B, ghost c: { term } }` */
private fun RattleParsing.blockFields() {
    val fields = b.mark()
    advance()
    while (!b.eof() && !at(T.RBRACE)) {
        val field = b.mark()
        attributes()
        visibility()
        if (eat(T.KW_GHOST)) {
            expect(T.IDENTIFIER)
            expect(T.COLON)
            if (at(T.LBRACE)) contractBody() else error("'{' expected")
        } else {
            if (atWord("pin") && nth(1) === T.IDENTIFIER) advance()
            if (!at(T.IDENTIFIER)) {
                field.drop()
                error("Field expected")
                break
            }
            advance()
            if (expect(T.COLON) && !type()) error("Type expected")
        }
        field.done(E.FIELD_DECL)
        if (!eat(T.COMMA)) {
            if (!at(T.RBRACE)) error("',' or '}' expected")
            if (!at(T.IDENTIFIER) && !at(T.KW_PUB) && !at(T.KW_GHOST) && !at(T.POUND)) break
        }
    }
    expect(T.RBRACE)
    fields.done(E.BLOCK_FIELDS)
}

/** `(A, pub B)` */
private fun RattleParsing.tupleFields() {
    val fields = b.mark()
    advance()
    while (!b.eof() && !at(T.RPAREN)) {
        val field = b.mark()
        attributes()
        visibility()
        if (atWord("pin") && nth(1).let { it === T.IDENTIFIER || it === T.KW_SELF_TYPE }) advance()
        if (!type()) {
            field.drop()
            error("Type expected")
            break
        }
        field.done(E.TUPLE_FIELD)
        if (!eat(T.COMMA)) {
            if (!at(T.RPAREN)) error("',' or ')' expected")
            if (!atTypeStart() && !at(T.KW_PUB) && !at(T.POUND)) break
        }
    }
    expect(T.RPAREN)
    fields.done(E.TUPLE_FIELDS)
}

/** `{ A, B(T), C { a: A }, D = 1 }` */
private fun RattleParsing.enumBody() {
    val body = b.mark()
    advance()
    while (!b.eof() && !at(T.RBRACE)) {
        val variant = b.mark()
        attributes()
        if (!at(T.IDENTIFIER)) {
            variant.drop()
            error("Variant expected")
            break
        }
        advance()
        if (at(T.LBRACE)) blockFields() else if (at(T.LPAREN)) tupleFields()
        if (eat(T.EQ) && expr() == null) error("Expression expected")
        variant.done(E.ENUM_VARIANT)
        if (!eat(T.COMMA)) {
            if (!at(T.RBRACE)) error("',' or '}' expected")
            if (!at(T.IDENTIFIER) && !at(T.POUND)) break
        }
    }
    expect(T.RBRACE)
    body.done(E.ENUM_BODY)
}

/** `pub`, `pub(crate)`, `pub(in a::b)`, or nothing. The `(` after `pub` may also start the tuple type of a field. */
internal fun RattleParsing.visibility() {
    if (!at(T.KW_PUB)) return
    val mark = b.mark()
    advance()
    if (at(T.LPAREN)) {
        val next = nth(1)
        val isRestriction = next === T.KW_IN ||
            ((next === T.KW_CRATE || next === T.KW_SELF || next === T.KW_SUPER) && nth(2) === T.RPAREN)
        if (isRestriction) {
            advance()
            eat(T.KW_IN)
            if (path(PathMode.PLAIN) == null) error("Path expected")
            expect(T.RPAREN)
        }
    }
    mark.done(E.VISIBILITY)
}

// ---- imports ------------------------------------------------------------------------------------------------------

/** `a::b`, `a::b as c`, `a::*`, `a::{b, c}`, `{a, b}`, `*`. Returns false, having read nothing, if none starts here. */
private fun RattleParsing.useTree(): Boolean {
    val tree = b.mark()
    when {
        at(T.STAR) -> advance()
        at(T.LBRACE) -> useGroup()
        at(T.COLON_COLON) && nth(1).let { it === T.LBRACE || it === T.STAR } -> {
            advance()
            if (at(T.STAR)) advance() else useGroup()
        }
        atPlainPath() -> {
            path(PathMode.PLAIN)
            if (eat(T.COLON_COLON)) {
                when {
                    at(T.STAR) -> advance()
                    at(T.LBRACE) -> useGroup()
                    else -> error("Name, '*' or '{' expected")
                }
            } else if (at(T.KW_AS)) {
                val alias = b.mark()
                advance()
                if (!eat(T.KW_UNDERSCORE)) expect(T.IDENTIFIER)
                alias.done(E.USE_ALIAS)
            }
        }
        else -> {
            tree.drop()
            return false
        }
    }
    tree.done(E.USE_TREE)
    return true
}

private fun RattleParsing.useGroup() {
    nested(Unit) {
        val group = b.mark()
        advance()
        while (!b.eof() && !at(T.RBRACE)) {
            if (!useTree()) {
                error("Path expected")
                break
            }
            if (!eat(T.COMMA)) {
                if (!at(T.RBRACE)) error("',' or '}' expected")
                if (!atPlainPath() && !at(T.LBRACE) && !at(T.STAR)) break
            }
        }
        expect(T.RBRACE)
        group.done(E.USE_GROUP)
    }
}
