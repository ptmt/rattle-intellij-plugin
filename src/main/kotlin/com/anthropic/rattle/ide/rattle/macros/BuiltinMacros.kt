package com.anthropic.rattle.ide.rattle.macros

import java.math.BigInteger
import com.anthropic.rattle.ide.rattle.macros.MacroTokenKind as K

/**
 * What a rule writes if its body is `builtin # NAME MODULE` (`compiler/syntax/expand/src/built_in.rt`). The
 * rule's matcher takes the arguments apart as usual, and `MODULE` is a path that the code may name, such as
 * the library's `fmt`. A built-in body reads the rule's variables by their position, not by their names.
 *
 * | `NAME` | What it writes |
 * |---|---|
 * | `format_args`, `format_args_nl`, `format_value`, `print`, `print_nl`, `check_format` | See [FormatMacros]. |
 * | `stringify` | A string literal with the tokens, spaced as the compiler spaces them. |
 * | `concat` | A string literal. A part that is a macro's call is expanded first, through [ExpansionHooks.resolveMacro]. |
 * | `cfg` | `true` or `false`, by [MacroConfiguration]. |
 * | `env`, `option_env` | A string literal, or `MODULE::Some("..")` and `MODULE::<&'static str>::None`. |
 * | `line`, `column` | `1u32`, from [ExpansionHooks]. |
 * | `file`, `module_path`, `include_str` | A string literal, from [ExpansionHooks]. |
 * | `pin` | `&pin mut match (value) { __pinned => __pinned }`, or `&pin mut (value)` if the value is no place. |
 * | `if_debug_assertions` | The block, after `if false` if the build has no debug assertions. |
 * | `with_tests`, `with_io_tests` | `callback! { ID => ::krate::name, .. }` for [MacroConfiguration.testsBelow]. |
 * | `compile_error` | Nothing: the call fails with [ExpansionError.REQUESTED]. |
 * | `derive_debug` | See [DebugDerive]. |
 */
internal object BuiltinMacros {
    /** Those that ask where their call is, and take no rule of their macro (`is_question` in `splice/eager.rt`). */
    val QUESTIONS = setOf("column", "file", "include_str", "line", "module_path")

    /** Those whose first argument has to be a string, so a call there is expanded first. */
    val TAKE_TEMPLATE = setOf(
        "check_format", "env", "format_args", "format_args_nl", "format_value", "option_env", "print", "print_nl",
    )

    fun write(call: MacroCall, rule: MacroRule, matched: MatchNode) {
        val name = rule.builtinName
        if (name == "compile_error") fail(ExpansionError.REQUESTED)
        if (name == "stringify") {
            call.out.made(K.QUOTED, StringLiterals.quote(stringify(call.arguments.tokens, values(rule, matched, 0))), true)
            return
        }

        val first = values(rule, matched, 0).singleOrNull() ?: fail(ExpansionError.MALFORMED_RULES)
        val mode = FormatMacros.Mode.named(name)
        if (mode != null) {
            FormatMacros.write(call, rule, mode, first, values(rule, matched, 1))
            return
        }
        when (name) {
            "cfg" -> {
                val holds = CfgConditions.holds(call.context.configuration, first.tokens, first.first, first.after)
                call.out.made(if (holds) K.TRUE else K.FALSE, if (holds) "true" else "false", true)
            }
            "if_debug_assertions" -> {
                if (!call.context.configuration.hasDebugAssertions) quote(call, rule, "if false ")
                MacroTranscriber.writeValue(first, call.out, call.fuel)
            }
            "pin" -> pin(call, rule, first)
            "env" -> {
                val value = call.context.configuration.environment[nameIn(first)]
                if (value == null && !call.context.recovers) fail(ExpansionError.NO_VARIABLE, first.start)
                if (value == null) call.recovered = ExpansionError.NO_VARIABLE
                call.out.made(K.QUOTED, StringLiterals.quote(value ?: ""), true)
            }
            "option_env" -> {
                val value = call.context.configuration.environment[nameIn(first)]
                if (value != null) {
                    quote(call, rule, "$::Some(")
                    call.out.made(K.QUOTED, StringLiterals.quote(value), true)
                    quote(call, rule, ")")
                } else {
                    quote(call, rule, "$::<&'static str>::None")
                }
            }
            "with_tests" -> withTests(call, rule, first, false)
            "with_io_tests" -> withTests(call, rule, first, true)
            "derive_debug" -> DebugDerive.write(call, rule, first)
            else -> fail(ExpansionError.MALFORMED_RULES)
        }
    }

    /** All that the rule's `nth` variable matched, in any iteration, if it has that many. */
    fun values(rule: MacroRule, matched: MatchNode, nth: Int): List<FragmentValue> {
        val variable = rule.variables.getOrNull(nth) ?: return emptyList()
        val found = ArrayList<FragmentValue>()
        val pending = ArrayList<MatchNode>()
        pending.add(matched)
        while (pending.isNotEmpty()) {
            val node = pending.removeAt(pending.size - 1)
            if (node.type == MatchNode.BIND) {
                if (node.value!!.variable === variable) found.add(node.value)
                continue
            }
            val children = node.children ?: continue
            for (index in children.size - 1 downTo 0) pending.add(children[index])
        }
        return found
    }

    /**
     * Writes the tokens of some fixed code, in which a `$` stands for the rule's `MODULE`. They are spaced as
     * the code is.
     */
    fun quote(call: MacroCall, rule: MacroRule, code: String) {
        val tokens = MacroLexer.lexLoose(code)
        if (code.isNotEmpty() && code[0] == ' ') call.out.setJoint(false)
        for (index in 0 until tokens.size) {
            if (tokens.isA(index, K.DOLLAR)) {
                module(call, rule, tokens.isJoint(index))
            } else {
                call.out.made(tokens.kind(index), tokens.spelling(index).toString(), tokens.isJoint(index))
            }
        }
        call.fuel.spend(tokens.size)
    }

    /** The path that follows `builtin # NAME`. Its `$crate` is the caller's replacement. */
    private fun module(call: MacroCall, rule: MacroRule, joint: Boolean) {
        val tokens = call.definition.tokens
        var index = rule.bodyOpen + 4
        while (index < rule.bodyClose) {
            if (tokens.isA(index, K.DOLLAR) && tokens.isA(index + 1, K.CRATE)) {
                call.out.made(K.CRATE, call.context.crateReplacement, tokens.isJoint(index + 1))
                index += 2
            } else {
                call.out.token(
                    tokens.kind(index), ExpansionOutput.DEFINITION, tokens.start(index), tokens.end(index),
                    tokens.isJoint(index),
                )
                index++
            }
        }
        call.out.setJoint(joint)
    }

    // `stringify!`

    /**
     * The tokens with mostly one space where they were written apart (`built_in/stringify.rt`). Here a token
     * of a macro's rules is joint if the rules write nothing after it. To the compiler only a `{`, a `}` and
     * a `)` of the rules can be, so `a+b` in a macro's body gives `"a + b"` there and `"a+b"` here.
     */
    fun stringify(tokens: MacroTokens, values: List<FragmentValue>): String {
        val text = StringBuilder()
        var previous = ""
        var isJoint = true
        // A closing brace has a space before it if its opening one has one after it.
        val spacedBraces = ArrayList<Boolean>()
        for (value in values) {
            for (index in value.first until value.after) {
                val kind = tokens.kind(index)
                val isBracket = kind == K.FRAGMENT_OPEN || kind == K.FRAGMENT_CLOSE
                val next = if (isBracket) {
                    ""
                } else {
                    val start = if (index == value.first) value.start else tokens.start(index)
                    tokens.text.subSequence(start, minOf(tokens.end(index), value.end)).toString()
                }
                val hasSpace = when {
                    kind == K.FRAGMENT_CLOSE || kind == K.CLOSE_PAREN || kind == K.CLOSE_BRACKET -> false
                    kind == K.CLOSE_BRACE ->
                        spacedBraces.isNotEmpty() && spacedBraces.removeAt(spacedBraces.size - 1) && previous != "{"
                    else -> (!isJoint && !isTight(previous, next)) || wouldJoin(text, next)
                }
                if (hasSpace) text.append(' ')
                text.append(next)
                if (kind == K.OPEN_BRACE) spacedBraces.add(!tokens.isJoint(index))
                // The last `.` of a `...` isn't one that joins names.
                previous = if (tokens.endsPair(index)) ".." else next
                isJoint = tokens.isJoint(index) || kind == K.FRAGMENT_OPEN
            }
        }
        return text.toString()
    }

    /** Whether no space goes between two tokens, however they were written. */
    private fun isTight(before: String, after: String): Boolean = when {
        before == "(" || before == "[" -> true
        before == "#" && after == "[" -> true
        after == "(" && (before == "Self" || before == "fn" || before == "pub") -> true
        before == "." -> !isPunctuation(after)
        after == "." || after == "," || after == ";" -> !isPunctuation(before)
        after == "(" -> isWord(before) && before != "_" && K.ofWord(before).let {
            it == K.IDENTIFIER || it == K.ENSURES || it == K.GHOST || it == K.REQUIRES || before == "gen"
        }
        before == "$" -> isWord(after)
        else -> false
    }

    /** A name or a keyword, perhaps after `r#`. */
    private fun isWord(token: String): Boolean {
        val name = token.removePrefix("r#")
        return name.isNotEmpty() && MacroLexer.isWordStart(name[0]) && name.all { MacroLexer.isWordPart(it) }
    }

    private fun isPunctuation(token: CharSequence): Boolean {
        if (token.isEmpty()) return false
        val first = token[0]
        return first in "!#$%&*+,-./:;<=>?@\\^`|~"
    }

    /** Whether they would read as one word. */
    private fun wouldJoin(text: CharSequence, after: CharSequence): Boolean =
        text.isNotEmpty() && after.isNotEmpty() && MacroLexer.isWordPart(text[text.length - 1]) && MacroLexer.isWordPart(after[0])

    // `concat!`

    fun concat(call: MacroCall) {
        val tokens = call.arguments.tokens
        val parts = ArrayList<Pair<Int, Int>>()
        var start = 0
        while (start < tokens.size) {
            var end = start
            while (end < tokens.size && !tokens.isA(end, K.COMMA)) end = tokens.after(end)
            if (end > start) parts.add(tokens.start(start) to tokens.end(end - 1)) else fail(ExpansionError.CANNOT_CONCATENATE, tokens.start(start))
            start = end + 1
        }
        call.out.made(K.QUOTED, StringLiterals.quote(join(call, parts, true)), true)
    }

    /**
     * The text that these parts of the arguments give together. Each is a literal, or a macro's call that
     * writes one, which is expanded at once (`Expander::join`). Only in a `concat!` can a literal be anything
     * but a string.
     */
    fun join(call: MacroCall, parts: List<Pair<Int, Int>>, inConcat: Boolean): String {
        var isInConcat = inConcat
        val text = StringBuilder()
        // The expressions that give the rest, from the last to the first.
        val pending = ArrayList<CharSequence>()
        for (index in parts.size - 1 downTo 0) pending.add(call.arguments.text.subSequence(parts[index].first, parts[index].second))
        while (pending.isNotEmpty()) {
            val part = pending.removeAt(pending.size - 1)
            call.fuel.spend(part.length / 4 + 1)
            val tokens = MacroLexer.lex(part)
            val site = MacroCalls.wholeCall(tokens, 0, tokens.size)
            if (site == null) {
                text.append(literal(tokens, isInConcat))
                continue
            }
            val called = call.find(site.path)
            val inside = part.subSequence(site.argumentsStart, site.argumentsEnd)
            if (called.builtinName == "concat") {
                isInConcat = true
                val inner = MacroLexer.lex(inside)
                val innerParts = ArrayList<CharSequence>()
                var start = 0
                while (start < inner.size) {
                    var end = start
                    while (end < inner.size && !inner.isA(end, K.COMMA)) end = inner.after(end)
                    if (end > start) innerParts.add(inside.subSequence(inner.start(start), inner.end(end - 1)))
                    start = end + 1
                }
                for (index in innerParts.size - 1 downTo 0) pending.add(innerParts[index])
            } else {
                pending.add(call.expandToText(called, inside, FragmentRanges.EMPTY))
            }
        }
        return text.toString()
    }

    /** A literal, perhaps a number after a `-`. A fragment's brackets around it don't count. */
    private fun literal(tokens: MacroTokens, isInConcat: Boolean): String {
        val error = if (isInConcat) ExpansionError.CANNOT_CONCATENATE else ExpansionError.FORMAT_IS_NO_LITERAL
        val plain = (0 until tokens.size).filter {
            tokens.kind(it) != K.FRAGMENT_OPEN && tokens.kind(it) != K.FRAGMENT_CLOSE
        }
        val last = plain.lastOrNull() ?: fail(error)
        val sign = when {
            plain.size == 1 -> ""
            plain.size == 2 && tokens.isA(plain[0], K.MINUS) && tokens.isA(last, K.NUMBER) -> "-"
            else -> fail(error)
        }
        val text = StringLiterals.textOf(tokens.spelling(last), tokens.kind(last), isInConcat) ?: fail(error)
        return sign + text
    }

    // `line!` and the like

    fun answer(call: MacroCall, builtin: String) {
        val tokens = call.arguments.tokens
        val count = tokens.size - (if (tokens.isA(1, K.COMMA)) 1 else 0)
        val hooks = call.context.hooks
        if (builtin == "include_str") {
            val path = if (count == 1) StringLiterals.textOf(tokens.spelling(0), tokens.kind(0), false) else null
            val text = path?.let { hooks.includeStr(it) }
            if (text == null && !call.context.recovers) fail(ExpansionError.NOT_INCLUDED, 0)
            if (text == null) call.recovered = ExpansionError.NOT_INCLUDED
            call.out.made(K.QUOTED, StringLiterals.quote(text ?: ""), true)
            return
        }
        if (count != 0) fail(ExpansionError.NO_RULE_MATCHES, 0)
        if (builtin == "line" || builtin == "column") {
            val number = if (builtin == "line") hooks.line() else hooks.column()
            if (number == null) needsSource(call)
            call.out.made(K.NUMBER, "${number ?: 0}u32", true)
        } else {
            val text = if (builtin == "file") hooks.file() else hooks.modulePath()
            if (text == null) needsSource(call)
            call.out.made(K.QUOTED, StringLiterals.quote(text ?: ""), true)
        }
    }

    private fun needsSource(call: MacroCall) {
        if (!call.context.recovers) fail(ExpansionError.NEEDS_SOURCE)
        call.recovered = ExpansionError.NEEDS_SOURCE
    }

    // The others

    private fun nameIn(literal: FragmentValue): String =
        StringLiterals.textOf(literal.tokens.spelling(literal.first), literal.tokens.kind(literal.first), false)
            ?: fail(ExpansionError.NO_RULE_MATCHES, literal.start)

    /** A `match` moves a place's value out. Unlike a block, it doesn't end the temporaries early. */
    private fun pin(call: MacroCall, rule: MacroRule, value: FragmentValue) {
        val isPlace = mayBePlace(value)
        quote(call, rule, if (isPlace) "&pin mut match (" else "&pin mut (")
        MacroTranscriber.writeValue(value, call.out, call.fuel)
        call.out.setJoint(true)
        quote(call, rule, if (isPlace) ") { __pinned => __pinned }" else ")")
    }

    /**
     * Whether the expression may name a place: a path, a field, an index, a dereference or a macro's call.
     * The compiler asks its parser. This goes by the last tree at the top of the expression.
     */
    private fun mayBePlace(value: FragmentValue): Boolean {
        val tokens = value.tokens
        if (tokens.isA(value.first, K.STAR)) return true
        var last = -1
        var beforeLast = -1
        var count = 0
        var index = value.first
        while (index < value.after) {
            when (tokens.kind(index)) {
                K.FRAGMENT_OPEN, K.FRAGMENT_CLOSE -> {
                    index++
                    continue
                }
                K.IDENTIFIER, K.SELF_VALUE, K.SELF_TYPE, K.CRATE, K.SUPER, K.COLON_COLON, K.DOT, K.NUMBER, K.BANG,
                K.OPEN_PAREN, K.OPEN_BRACKET, K.OPEN_BRACE, K.QUESTION, K.AWAIT -> {}
                else -> return false
            }
            beforeLast = last
            last = index
            count++
            index = tokens.after(index)
        }
        if (last < 0) return true
        val isCall = beforeLast >= 0 && tokens.isA(beforeLast, K.BANG)
        return when (tokens.kind(last)) {
            K.OPEN_PAREN, K.OPEN_BRACE -> isCall
            K.OPEN_BRACKET -> isCall || count > 1
            K.IDENTIFIER, K.SELF_VALUE -> true
            K.NUMBER -> count > 1
            else -> false
        }
    }

    /** `callback! { ID => ::krate::name, .. }`, for the tests with `io` clauses or for the others. */
    private fun withTests(call: MacroCall, rule: MacroRule, callback: FragmentValue, hasIo: Boolean) {
        MacroTranscriber.writeValue(callback, call.out, call.fuel)
        call.out.setJoint(true)
        quote(call, rule, "! { ")
        for (test in call.context.configuration.testsBelow) {
            if (test.hasIo == hasIo) quote(call, rule, "${test.id} => ::${test.crate}::${test.name}, ")
        }
        quote(call, rule, "}")
    }
}

/** The conditions of `cfg` (`compiler/syntax/expand/src/conditions.rt`). The target is the compiler's only one. */
internal object CfgConditions {
    /** Whether the condition in these tokens holds. */
    fun holds(configuration: MacroConfiguration, tokens: MacroTokens, first: Int, after: Int): Boolean {
        val words = ArrayList<String>()
        for (index in after - 1 downTo first) {
            val kind = tokens.kind(index)
            if (kind != K.FRAGMENT_OPEN && kind != K.FRAGMENT_CLOSE) words.add(tokens.spelling(index).toString())
        }
        val offset = tokens.start(first)
        if (!configuration.allowsAnyCondition && !(words.size == 1 && words[0] == "test")) {
            fail(ExpansionError.OTHER_CONDITION, offset)
        }

        fun peek(): String = words.lastOrNull() ?: ""
        fun take(): String = if (words.isEmpty()) "" else words.removeAt(words.size - 1)
        fun eat(word: String): Boolean = peek() == word && words.isNotEmpty() && take() == word
        fun malformed(): Nothing = fail(ExpansionError.MALFORMED_CONDITION, offset)

        val outer = ArrayList<Tally>()
        var current = Tally(ONLY)
        while (words.isNotEmpty()) {
            val word = take()
            if (word != ")" && eat("(")) {
                outer.add(current)
                current = Tally(
                    when (word) {
                        "all" -> ALL
                        "any" -> ANY
                        "not" -> NOT
                        else -> malformed()
                    },
                )
                continue
            }
            val value = if (word == ")") {
                val inner = current.value() ?: malformed()
                current = if (outer.isEmpty()) malformed() else outer.removeAt(outer.size - 1)
                inner
            } else {
                if (!isName(word)) malformed()
                if (eat("=")) {
                    val literal = take()
                    if (literal.length < 2 || !literal.startsWith("\"") || !literal.endsWith("\"") || literal.contains('\\')) {
                        malformed()
                    }
                    hasValue(configuration, word, literal.substring(1, literal.length - 1))
                } else {
                    when (word) {
                        "test" -> configuration.tests
                        "debug_assertions" -> configuration.hasDebugAssertions
                        "true", "unix" -> true
                        else -> false
                    }
                }
            }
            current.add(value)
            if (!eat(",") && peek() != ")" && peek() != "") malformed()
        }
        if (outer.isNotEmpty()) malformed()
        return current.value() ?: malformed()
    }

    private fun hasValue(configuration: MacroConfiguration, name: String, value: String): Boolean = when (name) {
        "feature" -> value in configuration.features
        "panic" -> value == "abort"
        "target_abi", "target_env" -> value.isEmpty()
        "target_arch" -> value == "x86_64"
        "target_endian" -> value == "little"
        "target_family" -> value == "unix"
        "target_has_atomic" -> value in setOf("8", "16", "32", "64", "ptr")
        "target_os" -> value == "linux"
        "target_pointer_width" -> value == "64"
        "target_vendor" -> value == "unknown"
        else -> false
    }

    private fun isName(word: String): Boolean =
        word.isNotEmpty() && MacroLexer.isWordStart(word[0]) && word.all { MacroLexer.isWordPart(it) }

    private const val ALL = 0
    private const val ANY = 1
    private const val NOT = 2

    /** It stands around the whole condition. */
    private const val ONLY = 3

    /** A combiner's operands so far. */
    private class Tally(val combiner: Int) {
        var count = 0
        var allHold = true
        var anyHolds = false

        fun add(holds: Boolean) {
            count++
            allHold = allHold && holds
            anyHolds = anyHolds || holds
        }

        /** `null` for a `not` or a whole condition that doesn't have one operand. */
        fun value(): Boolean? = when (combiner) {
            ALL -> allHold
            ANY -> anyHolds
            NOT -> if (count == 1) !anyHolds else null
            else -> if (count == 1) allHold else null
        }
    }
}

/** Reading and writing literals as the compiler's `{text:?}` and `escapes` do. */
internal object StringLiterals {
    /** A string literal that holds this text. */
    fun quote(text: String): String {
        val literal = StringBuilder(text.length + 2).append('"')
        var index = 0
        while (index < text.length) {
            val point = text.codePointAt(index)
            index += Character.charCount(point)
            when (point) {
                '"'.code -> literal.append("\\\"")
                '\\'.code -> literal.append("\\\\")
                '\n'.code -> literal.append("\\n")
                '\r'.code -> literal.append("\\r")
                '\t'.code -> literal.append("\\t")
                0 -> literal.append("\\0")
                else -> if (point < 0x20 || point == 0x7f || !Character.isDefined(point) || Character.isISOControl(point)) {
                    literal.append("\\u{").append(Integer.toHexString(point)).append('}')
                } else {
                    literal.appendCodePoint(point)
                }
            }
        }
        return literal.append('"').toString()
    }

    /** What a string literal holds, with where each of its characters is written in the token. */
    class Decoded(val text: String, private val offsets: IntArray) {
        /** The offset in the token of the character at `index`, or of the closing quote for the length. */
        fun offset(index: Int): Int = offsets[index]

        /** Whether these characters are written as they are, with no escape among them. */
        fun isVerbatim(from: Int, to: Int): Boolean = offsets[to] - offsets[from] == to - from
    }

    /** It is `null` for anything but `".."` and `r#".."#`, and for a wrong escape. */
    fun decode(token: CharSequence): Decoded? {
        if (token.isEmpty()) return null
        if (token[0] == 'r') {
            var hashes = 0
            while (1 + hashes < token.length && token[1 + hashes] == '#') hashes++
            val open = 1 + hashes
            val close = token.length - 1 - hashes
            if (open >= token.length || token[open] != '"' || close <= open || token[close] != '"') return null
            return Decoded(token.subSequence(open + 1, close).toString(), IntArray(close - open) { open + 1 + it })
        }
        if (token[0] != '"' || token.length < 2 || token[token.length - 1] != '"') return null
        return unescape(token, 1, token.length - 1)
    }

    private fun unescape(token: CharSequence, from: Int, to: Int): Decoded? {
        val text = StringBuilder()
        val offsets = IntList()
        var index = from
        while (index < to) {
            val char = token[index]
            if (char != '\\') {
                offsets.add(index)
                text.append(char)
                index++
                continue
            }
            if (index + 1 >= to) return null
            val start = index
            val escaped = token[index + 1]
            index += 2
            val point = when (escaped) {
                'n' -> '\n'.code
                'r' -> '\r'.code
                't' -> '\t'.code
                '\\' -> '\\'.code
                '0' -> 0
                '\'' -> '\''.code
                '"' -> '"'.code
                'x' -> {
                    if (index + 2 > to) return null
                    val value = token.subSequence(index, index + 2).toString().toIntOrNull(16) ?: return null
                    index += 2
                    value
                }
                'u' -> {
                    if (index >= to || token[index] != '{') return null
                    val close = token.indexOf('}', index)
                    if (close < 0 || close >= to) return null
                    val value = token.subSequence(index + 1, close).toString().replace("_", "").toIntOrNull(16) ?: return null
                    if (!Character.isValidCodePoint(value)) return null
                    index = close + 1
                    value
                }
                '\n', '\r' -> {
                    // A `\` at the end of a line skips the white space that follows.
                    while (index < to && token[index].isWhitespace()) index++
                    continue
                }
                else -> return null
            }
            val before = text.length
            text.appendCodePoint(point)
            for (added in before until text.length) offsets.add(start)
        }
        offsets.add(to)
        return Decoded(text.toString(), offsets.toArray())
    }

    /**
     * The text that a literal stands for in a `concat!`, or a string's outside of one (`text_of` and `shown`
     * in `splice/eager.rt`). It is `null` for a literal that can't be shown, such as `b"a"` or `1f32`.
     */
    fun textOf(token: CharSequence, kind: K, isInConcat: Boolean): String? {
        if (kind == K.QUOTED) {
            decode(token)?.let { return it.text }
            if (!isInConcat || token.length < 3 || token[0] != '\'' || token[token.length - 1] != '\'') return null
            val char = unescape(token, 1, token.length - 1)?.text ?: return null
            return if (char.codePointCount(0, char.length) == 1) char else null
        }
        if (!isInConcat) return null
        return when (kind) {
            K.TRUE -> "true"
            K.FALSE -> "false"
            K.NUMBER -> number(token.toString())
            else -> null
        }
    }

    private fun number(token: String): String? {
        val radix = when {
            token.startsWith("0x") -> 16
            token.startsWith("0o") -> 8
            token.startsWith("0b") -> 2
            else -> 10
        }
        val isFloat = radix == 10 && (token.contains('.') || Regex("^[0-9_]+[eE][+-]?[0-9_]+").containsMatchIn(token))
        if (isFloat) {
            val digits = Regex("^[0-9_]+(\\.[0-9_]*)?([eE][+-]?[0-9_]+)?").find(token)?.value ?: return null
            val suffix = token.substring(digits.length)
            return if (suffix.isEmpty() || suffix == "f32" || suffix == "f64") digits.replace("_", "") else null
        }
        val body = if (radix == 10) token else token.substring(2)
        var end = 0
        while (end < body.length && (Character.digit(body[end], radix) >= 0 || body[end] == '_')) end++
        val suffix = body.substring(end)
        // An integer with a float's suffix would keep its leading zeros.
        val width = suffix.removePrefix("i").removePrefix("u")
        val isSuffix = suffix.isEmpty() ||
            ((suffix.startsWith("i") || suffix.startsWith("u")) && width in setOf("8", "16", "32", "64", "128", "size"))
        val digits = body.substring(0, end).replace("_", "")
        if (!isSuffix || digits.isEmpty()) return null
        return BigInteger(digits, radix).toString()
    }
}
