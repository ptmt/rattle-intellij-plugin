package com.anthropic.rattle.ide.rattle.parser

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes as T
import com.anthropic.rattle.ide.rattle.parser.RattleParsing.Companion.EXPRESSION_END
import com.anthropic.rattle.ide.rattle.parser.RattleParsing.Companion.LITERALS
import com.anthropic.rattle.ide.rattle.parser.RattleParsing.Companion.NAMES
import com.anthropic.rattle.ide.rattle.psi.RattleElementTypes as E
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.TokenSet

private val EXPRESSION_STARTS: TokenSet = TokenSet.orSet(
    NAMES,
    LITERALS,
    TokenSet.create(
        T.COLON_COLON, T.LT, T.KW_UNDERSCORE, T.LPAREN, T.LBRACKET, T.LBRACE, T.KW_IF, T.KW_MATCH, T.KW_WHILE,
        T.KW_LOOP, T.KW_FOR, T.KW_UNSAFE, T.KW_DO, T.KW_CONST, T.LIFETIME, T.OR, T.KW_MOVE, T.KW_RETURN,
        T.KW_BREAK, T.KW_CONTINUE, T.KW_LET, T.KW_ASYNC, T.POUND, T.MINUS, T.BANG, T.STAR, T.AND, T.DOT_DOT,
        T.DOT_DOT_EQ,
    ),
)

internal fun RattleParsing.atExpressionStart(): Boolean = at(EXPRESSION_STARTS)

/** An expression. Returns its node, or null, having read nothing, when none starts here. */
internal fun RattleParsing.expr(): Marker? = binary(Precedence.ASSIGNMENT, true)

/**
 * An expression where a `{` after it starts a block: the condition of an `if` or a `while`, what a `match` looks
 * at, what a `for` goes over. A path before a `{` is then not the start of a struct literal.
 */
internal fun RattleParsing.condition(): Marker? = binary(Precedence.ASSIGNMENT, false)

/** An expression whose operators have at least the precedence [lowest]. */
internal fun RattleParsing.binary(lowest: Int, structs: Boolean): Marker? {
    val operand = operand(structs) ?: return null
    return operators(operand, lowest, structs)
}

/**
 * Extends the expression at [start] with the operators that follow it and their right sides. Operators of one
 * level are read in a loop, so a long chain of them does not deepen the stack.
 */
internal fun RattleParsing.operators(start: Marker, lowest: Int, structs: Boolean): Marker {
    var left = start
    while (true) {
        val operator = binaryOperator() ?: break
        if (operator.precedence < lowest) break
        val whole = left.precede()
        when {
            operator.type === T.KW_AS -> {
                advance()
                if (!type()) error("Type expected")
                whole.done(E.CAST_EXPR)
            }
            operator.precedence == Precedence.RANGE -> {
                advance()
                optionalOperand(Precedence.RANGE + 1, structs)
                whole.done(E.RANGE_EXPR)
            }
            else -> {
                advanceOperator(operator)
                // only assignments group to the right
                val next = if (operator.precedence == Precedence.ASSIGNMENT) operator.precedence else operator.precedence + 1
                if (binary(next, structs) == null) error("Expression expected")
                whole.done(E.BINARY_EXPR)
            }
        }
        left = whole
    }
    return left
}

/** The expression after `return`, `break` or `..`, which can be left out. */
private fun RattleParsing.optionalOperand(lowest: Int, structs: Boolean): Marker? {
    if (b.eof() || at(EXPRESSION_END) || (!structs && at(T.LBRACE))) return null
    return binary(lowest, structs)
}

/** What an operator applies to: a prefix operator with its operand, or a primary expression with its suffixes. */
private fun RattleParsing.operand(structs: Boolean): Marker? = when (b.tokenType) {
    T.MINUS, T.BANG, T.STAR -> nested(null) {
        val mark = b.mark()
        advance()
        if (operand(structs) == null) error("Expression expected")
        mark.done(E.UNARY_EXPR)
        mark
    }
    // `&&place` is two `&` to the lexer, so it is a borrow of a borrow with no more ado
    T.AND -> nested(null) {
        val mark = b.mark()
        advance()
        if (atWord("raw") && nth(1).let { it === T.KW_CONST || it === T.KW_MUT }) {
            advance()
            advance()
        } else {
            borrowAccess()
        }
        if (operand(structs) == null) error("Expression expected")
        mark.done(E.BORROW_EXPR)
        mark
    }
    T.DOT_DOT, T.DOT_DOT_EQ -> {
        val mark = b.mark()
        advance()
        optionalOperand(Precedence.RANGE + 1, structs)
        mark.done(E.RANGE_EXPR)
        mark
    }
    else -> primary(structs)?.let { suffixes(it) }
}

/** Extends the expression at [start] with calls, indexing, `?`, and what follows a `.`. */
internal fun RattleParsing.suffixes(start: Marker): Marker {
    var left = start
    while (true) {
        when (b.tokenType) {
            T.LPAREN -> {
                val call = left.precede()
                argList()
                call.done(E.CALL_EXPR)
                left = call
            }
            T.LBRACKET -> {
                val index = left.precede()
                advance()
                if (expr() == null) error("Expression expected")
                expect(T.RBRACKET)
                index.done(E.INDEX_EXPR)
                left = index
            }
            T.QUESTION -> {
                val attempt = left.precede()
                advance()
                attempt.done(E.TRY_EXPR)
                left = attempt
            }
            T.DOT -> {
                val member = left.precede()
                advance()
                when (b.tokenType) {
                    T.KW_AWAIT -> {
                        advance()
                        member.done(E.AWAIT_EXPR)
                    }
                    // the lexer has already split the `0.1` of `pair.0.1`
                    T.NUMBER -> {
                        advance()
                        member.done(E.FIELD_EXPR)
                    }
                    T.IDENTIFIER -> {
                        advance()
                        if (at(T.COLON_COLON) && nth(1) === T.LT) {
                            advance()
                            typeArgumentList()
                            if (at(T.LPAREN)) argList() else error("'(' expected")
                            member.done(E.METHOD_CALL_EXPR)
                        } else if (at(T.LPAREN)) {
                            argList()
                            member.done(E.METHOD_CALL_EXPR)
                        } else {
                            member.done(E.FIELD_EXPR)
                        }
                    }
                    else -> {
                        // `value.` while the name is being typed: the receiver keeps its place in the tree
                        error("Field or method name expected")
                        member.done(E.FIELD_EXPR)
                    }
                }
                left = member
            }
            else -> return left
        }
    }
}

/** `(a, b)` of a call; the parser is at the `(`. */
private fun RattleParsing.argList() {
    val list = b.mark()
    advance()
    exprList(T.RPAREN)
    expect(T.RPAREN)
    list.done(E.ARG_LIST)
}

/** Expressions with commas between them, up to [closer], which is not read. */
private fun RattleParsing.exprList(closer: IElementType) {
    while (!b.eof() && !at(closer)) {
        if (expr() == null) {
            error("Expression expected")
            break
        }
        if (!eat(T.COMMA)) {
            if (!at(closer)) error("',' or '${RattleParsing.tokenName(closer)}' expected")
            // a missing comma between two values: go on with the next one
            if (!atExpressionStart()) break
        }
    }
}

// ---- primaries ----------------------------------------------------------------------------------------------------

private fun RattleParsing.primary(structs: Boolean): Marker? {
    val type = b.tokenType ?: return null
    return when (type) {
        T.NUMBER, T.STRING, T.CHAR, T.KW_TRUE, T.KW_FALSE -> literal()
        T.IDENTIFIER, T.KW_SELF, T.KW_SELF_TYPE, T.KW_CRATE, T.KW_SUPER, T.COLON_COLON, T.LT -> pathExpression(structs)
        T.KW_UNDERSCORE -> {
            val mark = b.mark()
            advance()
            mark.done(E.UNDERSCORE_EXPR)
            mark
        }
        T.LPAREN -> nested(null) { tupleOrParen() }
        T.LBRACKET -> nested(null) { array() }
        T.OR, T.KW_MOVE -> nested(null) { closure(b.mark(), structs) }
        T.KW_RETURN -> {
            val mark = b.mark()
            advance()
            optionalOperand(Precedence.ASSIGNMENT, true)
            mark.done(E.RETURN_EXPR)
            mark
        }
        T.KW_BREAK -> {
            val mark = b.mark()
            advance()
            if (at(T.LIFETIME)) label()
            if (structs || !at(T.LBRACE)) optionalOperand(Precedence.ASSIGNMENT, true)
            mark.done(E.BREAK_EXPR)
            mark
        }
        T.KW_CONTINUE -> {
            val mark = b.mark()
            advance()
            if (at(T.LIFETIME)) label()
            mark.done(E.CONTINUE_EXPR)
            mark
        }
        T.KW_LET -> {
            // the value ends before `&&` and `||`, which chain conditions
            val mark = b.mark()
            advance()
            if (!pattern()) error("Pattern expected")
            if (expect(T.EQ) && binary(Precedence.COMPARISON, structs) == null) error("Expression expected")
            mark.done(E.LET_EXPR)
            mark
        }
        T.KW_ASYNC -> nested(null) {
            val mark = b.mark()
            val next = nth(1)
            if (next === T.OR || (next === T.KW_MOVE && nth(2) === T.OR)) {
                advance()
                closure(mark, structs)
            } else {
                advance()
                eat(T.KW_MOVE)
                contractClauses()
                if (at(T.LBRACE)) block() else error("'{' expected")
                mark.done(E.BLOCK_EXPR)
                mark
            }
        }
        // attributes before a closure: `#[inline] |x| x`
        T.POUND -> {
            if (nth(1) !== T.LBRACKET) return null
            nested(null) {
                val mark = b.mark()
                attributes()
                if (at(T.OR) || at(T.KW_MOVE)) {
                    closure(mark, structs)
                } else if (at(T.KW_ASYNC) && nth(1).let { it === T.OR || it === T.KW_MOVE }) {
                    advance()
                    closure(mark, structs)
                } else {
                    mark.drop()
                    error("Closure expected")
                    operand(structs)
                }
            }
        }
        else -> if (atBlockLike()) blockLike() else null
    }
}

/** `'label` of `break 'label`. */
private fun RattleParsing.label() {
    val mark = b.mark()
    advance()
    mark.done(E.LABEL)
}

/** An expression that starts with a path: the path itself, a macro call, or a struct literal. */
private fun RattleParsing.pathExpression(structs: Boolean): Marker? {
    if (atWord("prove") && nth(1) === T.BANG && nth(2) === T.LBRACE) return proveMacro()
    val path = path(PathMode.VALUE) ?: return null
    if (at(T.BANG) && nth(1).let { it === T.LPAREN || it === T.LBRACKET || it === T.LBRACE }) {
        val call = path.precede()
        val expression = call.precede()
        advance()
        tokenTree()
        call.done(E.MACRO_CALL)
        expression.done(E.MACRO_EXPR)
        return expression
    }
    val expression = path.precede()
    if (structs && at(T.LBRACE)) {
        advance()
        structLiteralFields()
        expect(T.RBRACE)
        expression.done(E.STRUCT_LITERAL)
    } else {
        expression.done(E.PATH_EXPR)
    }
    return expression
}

/** `prove! { term }`: ghost code, whose braces hold AnTT text and not tokens to expand. */
internal fun RattleParsing.proveMacro(): Marker {
    val expression = b.mark()
    val call = b.mark()
    val path = b.mark()
    advance()
    path.done(E.PATH)
    advance()
    contractBody()
    call.done(E.MACRO_CALL)
    expression.done(E.MACRO_EXPR)
    return expression
}

/** `x, y: 0, ..base` between the braces of a struct literal. */
private fun RattleParsing.structLiteralFields() {
    while (!b.eof() && !at(T.RBRACE) && !at(T.DOT_DOT)) {
        val field = b.mark()
        attributes()
        if ((at(T.IDENTIFIER) || at(T.NUMBER)) && nth(1) === T.COLON) {
            advance()
            advance()
            if (expr() == null) error("Expression expected")
        } else if (at(T.IDENTIFIER)) {
            // `name` stands for `name: name`: the value is the path of the local
            val path = b.mark()
            advance()
            path.done(E.PATH)
            path.precede().done(E.PATH_EXPR)
        } else {
            field.drop()
            error("Field expected")
            break
        }
        field.done(E.STRUCT_LITERAL_FIELD)
        if (!eat(T.COMMA)) {
            if (!at(T.RBRACE)) error("',' or '}' expected")
            if (!at(T.IDENTIFIER) && !at(T.DOT_DOT)) break
        }
    }
    // `..base`, and a lone `..` in `S { a, .. } = value`
    if (eat(T.DOT_DOT) && !at(T.RBRACE)) {
        if (expr() == null) error("Expression expected")
    }
}

/** `()`, `(a)`, `(a,)`, `(a, b)` */
private fun RattleParsing.tupleOrParen(): Marker {
    val mark = b.mark()
    advance()
    if (eat(T.RPAREN)) {
        mark.done(E.TUPLE_EXPR)
        return mark
    }
    if (expr() == null) error("Expression expected")
    if (eat(T.RPAREN)) {
        mark.done(E.PAREN_EXPR)
        return mark
    }
    if (!eat(T.COMMA)) error("',' or ')' expected")
    exprList(T.RPAREN)
    expect(T.RPAREN)
    mark.done(E.TUPLE_EXPR)
    return mark
}

/** `[]`, `[a, b]`, `[value; count]` */
private fun RattleParsing.array(): Marker {
    val mark = b.mark()
    advance()
    if (!eat(T.RBRACKET)) {
        if (expr() == null) error("Expression expected")
        if (eat(T.SEMICOLON)) {
            if (expr() == null) error("Expression expected")
        } else if (!at(T.RBRACKET)) {
            if (!eat(T.COMMA)) error("',' or ']' expected")
            exprList(T.RBRACKET)
        }
        expect(T.RBRACKET)
    }
    mark.done(E.ARRAY_EXPR)
    return mark
}

/**
 * `|a, b: B| value`, `move || value`, `|a| -> R requires { } { ... }`. The node starts at [start], before the
 * attributes and the `async` if there are any.
 */
private fun RattleParsing.closure(start: Marker, structs: Boolean): Marker {
    eat(T.KW_MOVE)
    val params = b.mark()
    if (eat(T.OR)) {
        // `||` is two `|` to the lexer: a list with no parameters
        while (!b.eof() && !at(T.OR)) {
            val param = b.mark()
            attributes()
            if (!patternNoTopAlt()) {
                param.drop()
                error("Parameter expected")
                break
            }
            if (eat(T.COLON) && !type()) error("Type expected")
            param.done(E.VALUE_PARAM)
            if (!eat(T.COMMA)) {
                if (!at(T.OR)) error("',' or '|' expected")
                if (!atPatternStart()) break
            }
        }
        expect(T.OR)
    } else {
        error("'|' expected")
    }
    params.done(E.VALUE_PARAM_LIST)
    if (at(T.ARROW) || atClause()) {
        retType()
        contractClauses()
        if (at(T.LBRACE)) blockExpr() else error("'{' expected")
    } else if (binary(Precedence.ASSIGNMENT, structs) == null) {
        error("Expression expected")
    }
    start.done(E.CLOSURE_EXPR)
    return start
}
