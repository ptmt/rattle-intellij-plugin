package com.anthropic.rattle.ide.rattle.crates

internal enum class StarlarkTokenType { NAME, INT, FLOAT, STRING, OPERATOR, NEWLINE, INDENT, DEDENT, END }

/** [value] is the text of a string without its quotes and escapes, or the number of a number. */
internal class StarlarkToken(val type: StarlarkTokenType, val text: String, val value: Any?, val offset: Int) {
    fun isOperator(operator: String): Boolean = type == StarlarkTokenType.OPERATOR && text == operator
    fun isWord(word: String): Boolean = type == StarlarkTokenType.NAME && text == word
    override fun toString(): String = "$type($text)"
}

/**
 * Splits the text of a BUILD, MODULE.bazel or .bzl file into tokens. As in Python, the end of a line ends a statement
 * unless a bracket is open, and the indentation of a line opens and closes blocks.
 *
 * A bracket that is still open where a line starts, with no indentation, with `name(` is taken as closed: that line
 * is the next rule, and the one before it is still being typed. So a BUILD file keeps its other crates meanwhile.
 */
internal class StarlarkLexer(private val text: CharSequence) {
    private val tokens = ArrayList<StarlarkToken>()
    private var position = 0

    fun tokens(): List<StarlarkToken> {
        val indents = ArrayList<Int>().apply { add(0) }
        var depth = 0
        var atLineStart = true
        val length = text.length
        while (position < length) {
            if (atLineStart && depth == 0) {
                val column = indentation()
                if (position >= length) break
                val first = text[position]
                if (first == '\n' || first == '\r' || first == '#') {
                    skipLine()
                    continue
                }
                if (column > indents.last()) {
                    indents += column
                    add(StarlarkTokenType.INDENT, "")
                } else {
                    while (column < indents.last()) {
                        indents.removeAt(indents.lastIndex)
                        add(StarlarkTokenType.DEDENT, "")
                    }
                }
                atLineStart = false
            }
            val c = text[position]
            when {
                c == '\n' -> {
                    position++
                    if (depth > 0 && startsRule(position)) depth = 0
                    if (depth == 0) {
                        endLine()
                        atLineStart = true
                    }
                }
                c == ' ' || c == '\t' || c == '\r' || c == '\u000C' -> position++
                c == '\\' && position + 1 < length && (text[position + 1] == '\n' || text[position + 1] == '\r') -> {
                    position += if (text[position + 1] == '\r' && position + 2 < length && text[position + 2] == '\n') 3 else 2
                }
                c == '#' -> while (position < length && text[position] != '\n') position++
                isStringStart() -> string()
                c.isDigit() || (c == '.' && position + 1 < length && text[position + 1].isDigit()) -> number()
                c.isLetter() || c == '_' -> {
                    val start = position
                    while (position < length && (text[position].isLetterOrDigit() || text[position] == '_')) position++
                    tokens += StarlarkToken(StarlarkTokenType.NAME, text.subSequence(start, position).toString(), null, start)
                }
                else -> {
                    val operator = OPERATORS.firstOrNull { startsWith(it, position) }
                    if (operator == null) {
                        position++ // a character that Starlark has no use for
                    } else {
                        when (operator) {
                            "(", "[", "{" -> depth++
                            ")", "]", "}" -> if (depth > 0) depth--
                        }
                        add(StarlarkTokenType.OPERATOR, operator)
                        position += operator.length
                    }
                }
            }
        }
        endLine()
        while (indents.size > 1) {
            indents.removeAt(indents.lastIndex)
            add(StarlarkTokenType.DEDENT, "")
        }
        add(StarlarkTokenType.END, "")
        return tokens
    }

    private fun add(type: StarlarkTokenType, text: String) {
        tokens += StarlarkToken(type, text, null, position)
    }

    private fun endLine() {
        val last = tokens.lastOrNull()?.type ?: return
        if (last != StarlarkTokenType.NEWLINE && last != StarlarkTokenType.INDENT && last != StarlarkTokenType.DEDENT) {
            add(StarlarkTokenType.NEWLINE, "")
        }
    }

    /** Skips the blanks at the start of a line and returns the column after them. A tab goes to the next multiple of 8. */
    private fun indentation(): Int {
        var column = 0
        while (position < text.length) {
            when (text[position]) {
                ' ' -> column++
                '\t' -> column += 8 - column % 8
                '\u000C' -> column = 0
                else -> return column
            }
            position++
        }
        return column
    }

    private fun skipLine() {
        while (position < text.length && text[position] != '\n') position++
        if (position < text.length) position++
    }

    /**
     * True when the line at [start] begins, with no indentation, with `name(`. Formatted BUILD files indent what
     * is inside brackets, so such a line is the next rule, and the brackets before it were never closed.
     */
    private fun startsRule(start: Int): Boolean {
        var end = start
        while (end < text.length && (text[end].isLetterOrDigit() || text[end] == '_')) end++
        return end > start && !text[start].isDigit() && end < text.length && text[end] == '('
    }

    private fun startsWith(prefix: String, at: Int): Boolean {
        if (at + prefix.length > text.length) return false
        for (i in prefix.indices) if (text[at + i] != prefix[i]) return false
        return true
    }

    private fun isStringStart(): Boolean {
        var at = position
        // `r"..."`, `b"..."` and `rb"..."`
        while (at < text.length && at - position < 2 && text[at] in "rRbB") at++
        return at < text.length && (text[at] == '"' || text[at] == '\'')
    }

    private fun string() {
        val start = position
        var raw = false
        while (text[position] != '"' && text[position] != '\'') {
            if (text[position] == 'r' || text[position] == 'R') raw = true
            position++
        }
        val quote = text[position]
        val triple = startsWith("$quote$quote$quote", position)
        position += if (triple) 3 else 1
        val value = StringBuilder()
        while (position < text.length) {
            val c = text[position]
            if (triple && c == quote && startsWith("$quote$quote$quote", position)) {
                position += 3
                break
            }
            if (!triple && c == quote) {
                position++
                break
            }
            if (!triple && c == '\n') break // not closed; the line ends it
            if (c == '\\' && position + 1 < text.length) {
                if (raw) {
                    value.append(c).append(text[position + 1])
                    position += 2
                } else {
                    escape(value)
                }
                continue
            }
            value.append(c)
            position++
        }
        tokens += StarlarkToken(StarlarkTokenType.STRING, text.subSequence(start, position).toString(), value.toString(), start)
    }

    private fun escape(value: StringBuilder) {
        val c = text[position + 1]
        position += 2
        when (c) {
            'n' -> value.append('\n')
            't' -> value.append('\t')
            'r' -> value.append('\r')
            'a' -> value.append('\u0007')
            'b' -> value.append('\b')
            'f' -> value.append('\u000C')
            'v' -> value.append('\u000B')
            '\\', '\'', '"' -> value.append(c)
            '\n' -> {}
            '\r' -> if (position < text.length && text[position] == '\n') position++
            'x' -> codePoint(value, 2, 16) ?: value.append("\\x")
            'u' -> codePoint(value, 4, 16) ?: value.append("\\u")
            'U' -> codePoint(value, 8, 16) ?: value.append("\\U")
            in '0'..'7' -> {
                position--
                var digits = 0
                while (digits < 3 && position + digits < text.length && text[position + digits] in '0'..'7') digits++
                codePoint(value, digits, 8)
            }
            else -> value.append('\\').append(c)
        }
    }

    private fun codePoint(value: StringBuilder, digits: Int, radix: Int): Unit? {
        if (position + digits > text.length) return null
        val code = text.subSequence(position, position + digits).toString().toIntOrNull(radix) ?: return null
        if (!Character.isValidCodePoint(code)) return null
        value.appendCodePoint(code)
        position += digits
        return Unit
    }

    private fun number() {
        val start = position
        val length = text.length
        if (text[position] == '0' && position + 1 < length && text[position + 1] in "xXoObB") {
            val radix = when (text[position + 1]) {
                'x', 'X' -> 16
                'o', 'O' -> 8
                else -> 2
            }
            position += 2
            val digits = position
            while (position < length && text[position].isLetterOrDigit()) position++
            val value = text.subSequence(digits, position).toString().toLongOrNull(radix)
            tokens += StarlarkToken(StarlarkTokenType.INT, text.subSequence(start, position).toString(), value, start)
            return
        }
        var isFloat = false
        while (position < length && text[position].isDigit()) position++
        if (position < length && text[position] == '.' && !(position + 1 < length && text[position + 1].isLetter())) {
            isFloat = true
            position++
            while (position < length && text[position].isDigit()) position++
        }
        if (position < length && (text[position] == 'e' || text[position] == 'E')) {
            var end = position + 1
            if (end < length && (text[end] == '+' || text[end] == '-')) end++
            if (end < length && text[end].isDigit()) {
                isFloat = true
                while (end < length && text[end].isDigit()) end++
                position = end
            }
        }
        val literal = text.subSequence(start, position).toString()
        tokens += if (isFloat) {
            StarlarkToken(StarlarkTokenType.FLOAT, literal, literal.toDoubleOrNull(), start)
        } else {
            StarlarkToken(StarlarkTokenType.INT, literal, literal.toLongOrNull(), start)
        }
    }

    private companion object {
        /** Longer operators first, so that `//=` is not read as `//` and `=`. */
        val OPERATORS = listOf(
            "//=", ">>=", "<<=", "**",
            "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=", "==", "!=", "<=", ">=", "//", "<<", ">>", "->",
            "+", "-", "*", "/", "%", "&", "|", "^", "~", "<", ">", "=", ".", ",", ";", ":", "(", ")", "[", "]", "{", "}",
        )
    }
}

// ---- the tree ----------------------------------------------------------------------------------------------------

internal sealed class StarlarkExpression

/** A string, an integer as a Long, a float as a Double, a Boolean, or [StarlarkNone]. */
internal class StarlarkLiteral(val value: Any) : StarlarkExpression()
internal class StarlarkName(val name: String) : StarlarkExpression()
internal class StarlarkListExpression(val items: List<StarlarkExpression>) : StarlarkExpression()
internal class StarlarkTupleExpression(val items: List<StarlarkExpression>) : StarlarkExpression()
internal class StarlarkDictExpression(val entries: List<Pair<StarlarkExpression, StarlarkExpression>>) : StarlarkExpression()

/** `for variables in expression` when [variables] is given, `if expression` otherwise. */
internal class StarlarkClause(val variables: StarlarkExpression?, val expression: StarlarkExpression)

/** `[value for ...]`, or `{key: value for ...}` when [key] is given. */
internal class StarlarkComprehension(
    val key: StarlarkExpression?,
    val value: StarlarkExpression,
    val clauses: List<StarlarkClause>,
) : StarlarkExpression()

/** [stars] is 1 for `*value` and 2 for `**value`. */
internal class StarlarkArgument(val name: String?, val value: StarlarkExpression, val stars: Int)
internal class StarlarkCall(val function: StarlarkExpression, val arguments: List<StarlarkArgument>) : StarlarkExpression()
internal class StarlarkAttribute(val target: StarlarkExpression, val name: String) : StarlarkExpression()
internal class StarlarkIndex(val target: StarlarkExpression, val index: StarlarkExpression) : StarlarkExpression()
internal class StarlarkSlice(
    val target: StarlarkExpression,
    val lower: StarlarkExpression?,
    val upper: StarlarkExpression?,
    val step: StarlarkExpression?,
) : StarlarkExpression()

internal class StarlarkUnary(val operator: String, val operand: StarlarkExpression) : StarlarkExpression()
internal class StarlarkBinary(val operator: String, val left: StarlarkExpression, val right: StarlarkExpression) : StarlarkExpression()
internal class StarlarkConditional(
    val then: StarlarkExpression,
    val condition: StarlarkExpression,
    val otherwise: StarlarkExpression,
) : StarlarkExpression()

/** [stars] is 1 for `*args` and 2 for `**kwargs`. */
internal class StarlarkParameter(val name: String, val default: StarlarkExpression?, val stars: Int)
internal class StarlarkLambda(val parameters: List<StarlarkParameter>, val body: StarlarkExpression) : StarlarkExpression()

internal sealed class StarlarkStatement

/** `load("module", "name", local = "name")`: [symbols] are pairs of the local name and the name in the module. */
internal class StarlarkLoad(val module: String, val symbols: List<Pair<String, String>>) : StarlarkStatement()

/** [operator] is `=` or an augmented one like `+=`. */
internal class StarlarkAssignment(val target: StarlarkExpression, val operator: String, val value: StarlarkExpression) : StarlarkStatement()
internal class StarlarkExpressionStatement(val expression: StarlarkExpression) : StarlarkStatement()
internal class StarlarkDef(val name: String, val parameters: List<StarlarkParameter>, val body: List<StarlarkStatement>) : StarlarkStatement()
internal class StarlarkIf(
    val branches: List<Pair<StarlarkExpression, List<StarlarkStatement>>>,
    val otherwise: List<StarlarkStatement>?,
) : StarlarkStatement()

internal class StarlarkFor(val variables: StarlarkExpression, val iterable: StarlarkExpression, val body: List<StarlarkStatement>) : StarlarkStatement()
internal class StarlarkReturn(val value: StarlarkExpression?) : StarlarkStatement()

/** `break`, `continue` or `pass`. */
internal class StarlarkFlow(val keyword: String) : StarlarkStatement()

internal class StarlarkSyntaxError(val message: String, val offset: Int)

/** A file as far as it could be read. [errors] tells what was left out. */
internal class StarlarkFile(val statements: List<StarlarkStatement>, val errors: List<StarlarkSyntaxError>)

// ---- the parser --------------------------------------------------------------------------------------------------

/**
 * Reads the part of Starlark that BUILD, MODULE.bazel and .bzl files are written in: `load`, assignments, calls,
 * `def`, `if`, `for`, and expressions with comprehensions, conditions, slices and lambdas.
 *
 * It is for an editor, so it never fails. A statement that it cannot read is left out and told of in
 * [StarlarkFile.errors], and the statements around it are kept; in a call, one argument that it cannot read is left
 * out and the others are kept; a bracket that the end of a line leaves open is taken as closed there.
 */
internal class StarlarkParser private constructor(private val tokens: List<StarlarkToken>) {
    private var position = 0
    private var nesting = 0
    private val errors = ArrayList<StarlarkSyntaxError>()

    private class Failure(message: String, val offset: Int) : RuntimeException(message, null, false, false)

    private val peek: StarlarkToken get() = tokens[minOf(position, tokens.lastIndex)]
    private val next: StarlarkToken get() = tokens[minOf(position + 1, tokens.lastIndex)]

    private fun advance(): StarlarkToken = peek.also { if (position < tokens.lastIndex) position++ }

    private fun fail(message: String): Nothing = throw Failure(message, peek.offset)

    private fun atLineEnd(): Boolean = peek.type == StarlarkTokenType.NEWLINE || peek.type == StarlarkTokenType.END

    private fun expect(operator: String) {
        if (!peek.isOperator(operator)) fail("expected `$operator`")
        advance()
    }

    /** Like [expect] for a closing bracket, which the end of the line stands for when it is missing. */
    private fun close(bracket: String) {
        when {
            peek.isOperator(bracket) -> advance()
            atLineEnd() -> errors += StarlarkSyntaxError("expected `$bracket`", peek.offset)
            else -> fail("expected `$bracket`")
        }
    }

    private fun expectWord(word: String) {
        if (!peek.isWord(word)) fail("expected `$word`")
        advance()
    }

    private fun name(): String {
        if (peek.type != StarlarkTokenType.NAME || peek.text in KEYWORDS) fail("expected a name")
        return advance().text
    }

    // ---- statements ----

    private fun statements(into: MutableList<StarlarkStatement>, isTopLevel: Boolean) {
        while (true) {
            when (peek.type) {
                StarlarkTokenType.END -> return
                StarlarkTokenType.NEWLINE -> advance()
                StarlarkTokenType.DEDENT -> {
                    advance()
                    if (!isTopLevel) return
                }
                // indentation that no `:` asked for: its statements belong where they stand
                StarlarkTokenType.INDENT -> {
                    advance()
                    statements(into, isTopLevel = false)
                }
                else -> statementOrRecover(into)
            }
        }
    }

    private fun statementOrRecover(into: MutableList<StarlarkStatement>) {
        val start = position
        try {
            statement(into)
        } catch (failure: Failure) {
            errors += StarlarkSyntaxError(failure.message ?: "syntax error", failure.offset)
            if (position == start) advance()
            while (!atLineEnd()) advance()
            if (peek.type == StarlarkTokenType.NEWLINE) advance()
            if (peek.type == StarlarkTokenType.INDENT) skipBlock()
        }
    }

    /** Skips the indented lines of a statement whose first line could not be read. */
    private fun skipBlock() {
        var depth = 0
        do {
            when (peek.type) {
                StarlarkTokenType.INDENT -> depth++
                StarlarkTokenType.DEDENT -> depth--
                StarlarkTokenType.END -> return
                else -> {}
            }
            advance()
        } while (depth > 0)
    }

    private fun statement(into: MutableList<StarlarkStatement>) {
        when {
            peek.isWord("def") -> into += def()
            peek.isWord("if") -> into += ifStatement()
            peek.isWord("for") -> into += forStatement()
            else -> simpleStatements(into)
        }
    }

    private fun simpleStatements(into: MutableList<StarlarkStatement>) {
        while (true) {
            into += smallStatement()
            if (!peek.isOperator(";")) break
            advance()
            if (atLineEnd()) break
        }
        when (peek.type) {
            StarlarkTokenType.NEWLINE -> advance()
            StarlarkTokenType.END -> {}
            else -> fail("expected the end of the line")
        }
    }

    private fun smallStatement(): StarlarkStatement = when {
        peek.isWord("return") -> {
            advance()
            StarlarkReturn(if (atLineEnd() || peek.isOperator(";")) null else expressionList())
        }
        peek.isWord("break") || peek.isWord("continue") || peek.isWord("pass") -> StarlarkFlow(advance().text)
        peek.isWord("load") && next.isOperator("(") -> load()
        else -> {
            val target = expressionList()
            if (peek.type == StarlarkTokenType.OPERATOR && peek.text in ASSIGNMENTS) {
                val operator = advance().text
                StarlarkAssignment(target, operator, expressionList())
            } else {
                StarlarkExpressionStatement(target)
            }
        }
    }

    private fun load(): StarlarkLoad {
        advance()
        advance()
        if (peek.type != StarlarkTokenType.STRING) fail("expected the label of a .bzl file")
        val module = advance().value as String
        val symbols = ArrayList<Pair<String, String>>()
        while (peek.isOperator(",")) {
            advance()
            when {
                peek.isOperator(")") || atLineEnd() -> break
                peek.type == StarlarkTokenType.STRING -> (advance().value as String).let { symbols += it to it }
                peek.type == StarlarkTokenType.NAME && next.isOperator("=") -> {
                    val local = advance().text
                    advance()
                    if (peek.type != StarlarkTokenType.STRING) fail("expected a name in quotes")
                    symbols += local to (advance().value as String)
                }
                else -> fail("expected a name in quotes")
            }
        }
        close(")")
        return StarlarkLoad(module, symbols)
    }

    private fun def(): StarlarkDef {
        advance()
        val name = name()
        expect("(")
        val parameters = parameters(withTypes = true)
        close(")")
        if (peek.isOperator("->")) {
            advance()
            test()
        }
        expect(":")
        return StarlarkDef(name, parameters, suite())
    }

    private fun parameters(withTypes: Boolean): List<StarlarkParameter> {
        val parameters = ArrayList<StarlarkParameter>()
        while (peek.type == StarlarkTokenType.NAME || peek.isOperator("*") || peek.isOperator("**")) {
            val stars = when {
                peek.isOperator("**") -> 2
                peek.isOperator("*") -> 1
                else -> 0
            }
            if (stars > 0) advance()
            // a bare `*` only says that the parameters after it are given by name
            if (stars != 1 || peek.type == StarlarkTokenType.NAME) {
                val name = name()
                if (withTypes && peek.isOperator(":")) {
                    advance()
                    test()
                }
                val default = if (peek.isOperator("=")) {
                    advance()
                    test()
                } else {
                    null
                }
                parameters += StarlarkParameter(name, default, stars)
            }
            if (!peek.isOperator(",")) break
            advance()
        }
        return parameters
    }

    private fun suite(): List<StarlarkStatement> {
        val body = ArrayList<StarlarkStatement>()
        if (peek.type != StarlarkTokenType.NEWLINE) {
            simpleStatements(body)
            return body
        }
        advance()
        if (peek.type != StarlarkTokenType.INDENT) fail("expected an indented block")
        advance()
        statements(body, isTopLevel = false)
        return body
    }

    private fun ifStatement(): StarlarkIf {
        val branches = ArrayList<Pair<StarlarkExpression, List<StarlarkStatement>>>()
        do {
            advance()
            val condition = test()
            expect(":")
            branches += condition to suite()
        } while (peek.isWord("elif"))
        val otherwise = if (peek.isWord("else")) {
            advance()
            expect(":")
            suite()
        } else {
            null
        }
        return StarlarkIf(branches, otherwise)
    }

    private fun forStatement(): StarlarkFor {
        advance()
        val variables = loopVariables()
        expectWord("in")
        val iterable = expressionList()
        expect(":")
        return StarlarkFor(variables, iterable, suite())
    }

    // ---- expressions ----

    /** `a` or `a, b`: the variables of a loop, which end at `in`. */
    private fun loopVariables(): StarlarkExpression {
        val first = primary()
        if (!peek.isOperator(",")) return first
        val items = arrayListOf(first)
        while (peek.isOperator(",")) {
            advance()
            if (peek.isWord("in")) break
            items += primary()
        }
        return StarlarkTupleExpression(items)
    }

    /** `a`, or the tuple `a, b` that needs no parentheses. */
    private fun expressionList(): StarlarkExpression {
        val first = test()
        if (!peek.isOperator(",")) return first
        val items = arrayListOf(first)
        while (peek.isOperator(",")) {
            advance()
            if (!startsExpression()) break
            items += test()
        }
        return StarlarkTupleExpression(items)
    }

    private fun startsExpression(): Boolean = when (peek.type) {
        StarlarkTokenType.NAME -> peek.text !in KEYWORDS || peek.text == "not" || peek.text == "lambda"
        StarlarkTokenType.INT, StarlarkTokenType.FLOAT, StarlarkTokenType.STRING -> true
        StarlarkTokenType.OPERATOR -> peek.text in EXPRESSION_STARTS
        else -> false
    }

    private fun test(): StarlarkExpression {
        if (++nesting > MAX_NESTING) fail("too deeply nested")
        try {
            if (peek.isWord("lambda")) {
                advance()
                val parameters = parameters(withTypes = false)
                expect(":")
                return StarlarkLambda(parameters, test())
            }
            val value = orTest()
            if (!peek.isWord("if")) return value
            advance()
            val condition = orTest()
            expectWord("else")
            return StarlarkConditional(value, condition, test())
        } finally {
            nesting--
        }
    }

    private fun orTest(): StarlarkExpression {
        var left = andTest()
        while (peek.isWord("or")) {
            advance()
            left = StarlarkBinary("or", left, andTest())
        }
        return left
    }

    private fun andTest(): StarlarkExpression {
        var left = notTest()
        while (peek.isWord("and")) {
            advance()
            left = StarlarkBinary("and", left, notTest())
        }
        return left
    }

    private fun notTest(): StarlarkExpression {
        if (!peek.isWord("not")) return comparison()
        advance()
        return StarlarkUnary("not", notTest())
    }

    private fun comparison(): StarlarkExpression {
        var left = binary(0)
        while (true) {
            val operator = when {
                peek.type == StarlarkTokenType.OPERATOR && peek.text in COMPARISONS -> advance().text
                peek.isWord("in") -> advance().text
                peek.isWord("not") && next.isWord("in") -> {
                    advance()
                    advance()
                    "not in"
                }
                else -> return left
            }
            left = StarlarkBinary(operator, left, binary(0))
        }
    }

    private fun binary(level: Int): StarlarkExpression {
        if (level == BINARY_LEVELS.size) return unary()
        var left = binary(level + 1)
        while (peek.type == StarlarkTokenType.OPERATOR && peek.text in BINARY_LEVELS[level]) {
            val operator = advance().text
            left = StarlarkBinary(operator, left, binary(level + 1))
        }
        return left
    }

    private fun unary(): StarlarkExpression {
        if (peek.type == StarlarkTokenType.OPERATOR && (peek.text == "-" || peek.text == "+" || peek.text == "~")) {
            if (++nesting > MAX_NESTING) fail("too deeply nested")
            try {
                val operator = advance().text
                return StarlarkUnary(operator, unary())
            } finally {
                nesting--
            }
        }
        return primary()
    }

    private fun primary(): StarlarkExpression {
        var value = operand()
        while (true) {
            value = when {
                peek.isOperator(".") -> {
                    advance()
                    StarlarkAttribute(value, name())
                }
                peek.isOperator("(") -> {
                    advance()
                    val arguments = arguments()
                    close(")")
                    StarlarkCall(value, arguments)
                }
                peek.isOperator("[") -> {
                    advance()
                    subscript(value)
                }
                else -> return value
            }
        }
    }

    private fun subscript(target: StarlarkExpression): StarlarkExpression {
        val lower = if (peek.isOperator(":")) null else test()
        if (lower != null && !peek.isOperator(":")) {
            close("]")
            return StarlarkIndex(target, lower)
        }
        expect(":")
        val upper = if (peek.isOperator(":") || peek.isOperator("]") || atLineEnd()) null else test()
        var step: StarlarkExpression? = null
        if (peek.isOperator(":")) {
            advance()
            if (!peek.isOperator("]") && !atLineEnd()) step = test()
        }
        close("]")
        return StarlarkSlice(target, lower, upper, step)
    }

    private fun arguments(): List<StarlarkArgument> {
        val arguments = ArrayList<StarlarkArgument>()
        while (!peek.isOperator(")") && !atLineEnd()) {
            val start = position
            try {
                arguments += when {
                    peek.isOperator("**") -> {
                        advance()
                        StarlarkArgument(null, test(), 2)
                    }
                    peek.isOperator("*") -> {
                        advance()
                        StarlarkArgument(null, test(), 1)
                    }
                    peek.type == StarlarkTokenType.NAME && next.isOperator("=") -> {
                        val name = advance().text
                        advance()
                        StarlarkArgument(name, test(), 0)
                    }
                    else -> StarlarkArgument(null, test(), 0)
                }
                if (!peek.isOperator(",") && !peek.isOperator(")") && !atLineEnd()) fail("expected `,` or `)`")
            } catch (failure: Failure) {
                // one argument that cannot be read does not take the others with it
                errors += StarlarkSyntaxError(failure.message ?: "syntax error", failure.offset)
                if (position == start) advance()
                skipArgument()
            }
            if (peek.isOperator(",")) advance()
        }
        return arguments
    }

    /** Goes to the `,` or the bracket that ends the argument that the parser is in. */
    private fun skipArgument() {
        var depth = 0
        while (!atLineEnd()) {
            if (peek.type == StarlarkTokenType.OPERATOR) {
                when (peek.text) {
                    "(", "[", "{" -> depth++
                    ")", "]", "}" -> if (depth == 0) return else depth--
                    "," -> if (depth == 0) return
                }
            }
            advance()
        }
    }

    private fun operand(): StarlarkExpression {
        val token = peek
        return when (token.type) {
            StarlarkTokenType.NAME -> when (token.text) {
                "True" -> StarlarkLiteral(true).also { advance() }
                "False" -> StarlarkLiteral(false).also { advance() }
                "None" -> StarlarkLiteral(StarlarkNone).also { advance() }
                else -> StarlarkName(name())
            }
            StarlarkTokenType.INT, StarlarkTokenType.FLOAT -> StarlarkLiteral(advance().value ?: StarlarkUnknown)
            StarlarkTokenType.STRING -> {
                var text = advance().value as String
                while (peek.type == StarlarkTokenType.STRING) text += advance().value as String
                StarlarkLiteral(text)
            }
            StarlarkTokenType.OPERATOR -> when (token.text) {
                "(" -> {
                    advance()
                    if (peek.isOperator(")")) {
                        advance()
                        StarlarkTupleExpression(emptyList())
                    } else {
                        expressionList().also { close(")") }
                    }
                }
                "[" -> list()
                "{" -> dict()
                else -> fail("expected an expression")
            }
            else -> fail("expected an expression")
        }
    }

    private fun list(): StarlarkExpression {
        advance()
        if (peek.isOperator("]")) {
            advance()
            return StarlarkListExpression(emptyList())
        }
        val first = test()
        if (peek.isWord("for")) {
            val clauses = clauses()
            close("]")
            return StarlarkComprehension(null, first, clauses)
        }
        val items = arrayListOf(first)
        while (peek.isOperator(",")) {
            advance()
            if (peek.isOperator("]") || atLineEnd()) break
            items += test()
        }
        close("]")
        return StarlarkListExpression(items)
    }

    private fun dict(): StarlarkExpression {
        advance()
        if (peek.isOperator("}")) {
            advance()
            return StarlarkDictExpression(emptyList())
        }
        val key = test()
        expect(":")
        val value = test()
        if (peek.isWord("for")) {
            val clauses = clauses()
            close("}")
            return StarlarkComprehension(key, value, clauses)
        }
        val entries = arrayListOf(key to value)
        while (peek.isOperator(",")) {
            advance()
            if (peek.isOperator("}") || atLineEnd()) break
            val nextKey = test()
            expect(":")
            entries += nextKey to test()
        }
        close("}")
        return StarlarkDictExpression(entries)
    }

    private fun clauses(): List<StarlarkClause> {
        val clauses = ArrayList<StarlarkClause>()
        while (true) {
            when {
                peek.isWord("for") -> {
                    advance()
                    val variables = loopVariables()
                    expectWord("in")
                    clauses += StarlarkClause(variables, orTest())
                }
                peek.isWord("if") -> {
                    advance()
                    clauses += StarlarkClause(null, orTest())
                }
                else -> return clauses
            }
        }
    }

    companion object {
        private const val MAX_NESTING = 150

        private val KEYWORDS = setOf(
            "and", "break", "continue", "def", "elif", "else", "for", "if", "in", "lambda", "load", "not", "or", "pass", "return",
        )
        private val ASSIGNMENTS = setOf("=", "+=", "-=", "*=", "/=", "//=", "%=", "&=", "|=", "^=", "<<=", ">>=")
        private val COMPARISONS = setOf("==", "!=", "<", ">", "<=", ">=")
        private val EXPRESSION_STARTS = setOf("(", "[", "{", "-", "+", "~")

        /** From the loosest to the tightest; comparisons, `not`, `and` and `or` are looser than all of them. */
        private val BINARY_LEVELS = listOf(setOf("|"), setOf("^"), setOf("&"), setOf("<<", ">>"), setOf("+", "-"), setOf("*", "/", "//", "%"))

        fun parse(text: CharSequence): StarlarkFile {
            val parser = StarlarkParser(StarlarkLexer(text).tokens())
            val statements = ArrayList<StarlarkStatement>()
            parser.statements(statements, isTopLevel = true)
            return StarlarkFile(statements, parser.errors)
        }
    }
}
