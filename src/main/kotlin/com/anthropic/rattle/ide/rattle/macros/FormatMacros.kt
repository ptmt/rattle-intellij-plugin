package com.anthropic.rattle.ide.rattle.macros

import com.anthropic.rattle.ide.rattle.macros.MacroTokenKind as K

/**
 * The macros that format (`compiler/syntax/expand/src/built_in/format.rt`). The rule's first variable is the
 * format string and its second one the arguments, and `MODULE` is the library's `fmt` or a part of it. For
 * `"a{}b{y:>4?}", x` this writes what the compiler writes in a `.rt` file:
 *
 * ```text
 * (match (&(x), &y,) {
 *     (__argument_0, __argument_1,) => MODULE::Arguments::new("a")
 *         .display(__argument_0, "b")
 *         .align(' ', MODULE::Alignment::Right).width(4).debug(__argument_1, "")
 * })
 * ```
 *
 * Every argument is evaluated once, before any is shown, and each stands in the expansion once, as an
 * expression that maps to the call. A name in the format string, such as the `y` above, is a name of the
 * expansion that maps to its place inside the string literal, so it resolves and renames like any other.
 * Without arguments, and if no name is used twice, a name stands at its hole: `MODULE::Arguments::new("")
 * .display(&y, "")`.
 *
 * | `NAME` | The value |
 * |---|---|
 * | `format_args` | `MODULE::Arguments::new(..)` and a method for each hole. |
 * | `format_args_nl` | The same, with a line break after the text. |
 * | `format_value` | The same, but with no hole it is `MODULE::Arguments { pieces: MODULE::Start { text: ".." }, options: () }`. |
 * | `print`, `print_nl` | `MODULE::Arguments::begin(&mut MODULE::Option::None, "..")`, the methods, and `.print()`. |
 * | `check_format` | `()` after the arguments are evaluated. |
 *
 * Two things differ from the compiler. In a `.rs` file it writes some arguments at their holes, which this
 * never does. And for `check_format`, which `panic!` and `assert!` use, it drops a name that the string
 * captures, since nothing shows it. Here such a name is evaluated like an argument, so that the IDE sees it.
 */
internal object FormatMacros {
    enum class Mode {
        PLAIN,
        /** With a line break at the end. */
        LINE,
        /** With no hole it calls nothing, so that a borrow of it can last for the whole program. */
        VALUE,
        PRINT,
        PRINT_LINE,
        /** It only evaluates the arguments. */
        SILENT;

        val isPrint: Boolean get() = this == PRINT || this == PRINT_LINE

        companion object {
            fun named(builtin: String?): Mode? = when (builtin) {
                "format_args" -> PLAIN
                "format_value" -> VALUE
                "format_args_nl" -> LINE
                "print" -> PRINT
                "print_nl" -> PRINT_LINE
                "check_format" -> SILENT
                else -> null
            }
        }
    }

    fun write(call: MacroCall, rule: MacroRule, mode: Mode, literal: FragmentValue, values: List<FragmentValue>) {
        val output = call.newOutput()
        try {
            call.withOutput(output) { Writer(call, rule, mode, literal, values, null).write() }
        } catch (failure: ExpansionFailure) {
            if (!call.context.recovers || failure.error !in FORMAT_ERRORS) throw failure
            // The arguments are still evaluated, so that the names in them resolve.
            val recovery = call.newOutput()
            call.withOutput(recovery) { Writer(call, rule, mode, literal, values, failure.error).write() }
            call.recovered = failure.error
            call.out.append(recovery)
            return
        }
        call.out.append(output)
    }

    private val FORMAT_ERRORS = setOf(
        ExpansionError.FORMAT_IS_NO_LITERAL, ExpansionError.MALFORMED_FORMAT,
        ExpansionError.MISPLACED_FORMAT_ARGUMENT, ExpansionError.MISSING_FORMAT_ARGUMENT,
        ExpansionError.UNUSED_FORMAT_ARGUMENT,
    )

    /** An argument that follows the format string, or a name that the string captures. */
    private class Given(
        /** It is empty for a positional one. A keyword that the string captures is here as `r#name`. */
        val name: String,
        /** An argument's expression, as tokens of the arguments. A captured name has none. */
        val value: FragmentValue?,
        /** A captured name's place in the arguments, inside the string literal, or -1 if it isn't written as it is. */
        val captureStart: Int = -1,
        val captureKind: K = K.IDENTIFIER,
    ) {
        var isUsed = false
    }

    private class Writer(
        private val call: MacroCall,
        private val rule: MacroRule,
        private val mode: Mode,
        private val literal: FragmentValue,
        values: List<FragmentValue>,
        /** The error that this stands in for, if it does. */
        private val recovering: ExpansionError?,
    ) {
        private val given = ArrayList<Given>()

        /** How many of those the call wrote. The others are captured, and have no position. */
        private val written: Int
        private var decoded: StringLiterals.Decoded? = null
        private var repeatsName = false

        init {
            for (value in values) {
                val tokens = value.tokens
                val isNamed = !value.isPassedOn && tokens.isA(value.first, K.IDENTIFIER) && tokens.isA(value.first + 1, K.EQ) &&
                    value.first + 2 < value.after
                val next = if (isNamed) {
                    val expression = FragmentValue(
                        value.variable, tokens, value.first + 2, tokens.start(value.first + 2), value.after, value.end, false,
                    )
                    Given(tokens.spelling(value.first).toString(), expression)
                } else {
                    Given("", value)
                }
                val isMisplaced = given.any { it.name.isNotEmpty() && (next.name.isEmpty() || it.name == next.name) }
                if (isMisplaced && recovering == null) fail(ExpansionError.MISPLACED_FORMAT_ARGUMENT, value.start)
                given.add(next)
            }
            written = given.size
        }

        fun write() {
            val template = if (recovering != null) {
                // A format that is no literal is an expression like the others.
                if (recovering == ExpansionError.FORMAT_IS_NO_LITERAL) given.add(0, Given("", literal))
                for (argument in given) argument.isUsed = true
                Template("", emptyList())
            } else {
                read()
            }
            repeatsName = template.repeatsName()

            val arguments = call.newOutput()
            call.withOutput(arguments) {
                when {
                    mode.isPrint -> start("$::Arguments::begin(&mut $::Option::None, ", template.start)
                    mode == Mode.VALUE && template.holes.isEmpty() -> {
                        quote("$::Arguments { pieces: $::Start { text: ")
                        string(template.start)
                        quote(" }, options: () }")
                    }
                    else -> start("$::Arguments::new(", template.start)
                }
                for ((hole, after) in template.holes) hole(hole, after)
                if (mode.isPrint) quote(".print()")
            }
            val shown = if (mode == Mode.SILENT) call.newOutput() else arguments
            if (mode == Mode.SILENT) call.withOutput(shown) { quote("()") }

            if (given.isEmpty()) {
                call.out.append(shown)
                return
            }
            quote("(match (")
            for (argument in given) {
                if (!argument.isUsed) fail(ExpansionError.UNUSED_FORMAT_ARGUMENT, argument.value?.start ?: -1)
                expression(argument)
                quote(", ")
            }
            call.out.setJoint(true)
            quote(") { (")
            for (position in given.indices) {
                variable(position)
                quote(", ")
            }
            call.out.setJoint(true)
            quote(") => ")
            call.out.append(shown)
            quote(" })")
        }

        private fun read(): Template {
            val tokens = literal.tokens
            val text = if (literal.isOneToken && tokens.isA(literal.first, K.QUOTED)) {
                StringLiterals.decode(tokens.spelling(literal.first))
            } else {
                null
            }
            if (text == null) fail(ExpansionError.FORMAT_IS_NO_LITERAL, literal.start)
            decoded = text
            val isLine = mode == Mode.LINE || mode == Mode.PRINT_LINE
            return TemplateReader(if (isLine) text.text + "\n" else text.text, literal.start).read()
        }

        private fun quote(code: String) = BuiltinMacros.quote(call, rule, code)

        private fun string(text: String) {
            call.out.made(K.QUOTED, StringLiterals.quote(text), true)
        }

        private fun start(code: String, text: String) {
            quote(code)
            string(text)
            quote(")")
        }

        private fun hole(hole: Hole, after: String) {
            hole.alignment?.let { (fill, side) -> quote(".align(${charLiteral(fill)}, $::Alignment::$side)") }
            if (hole.hasPlus || hole.isAlternate || hole.hasZero) {
                quote(".flags(${hole.hasPlus}, ${hole.isAlternate}, ${hole.hasZero})")
            }
            count("width", hole.width)
            count("precision", hole.precision)
            quote(".${hole.method}(")
            reference(hole.argument)
            quote(", ")
            string(after)
            quote(")")
        }

        private fun count(method: String, count: Count?) {
            when {
                count == null -> {}
                count.argument == null -> quote(".$method(${count.written})")
                else -> {
                    quote(".${method}_from(")
                    reference(count.argument)
                    quote(")")
                }
            }
        }

        /** Writes an expression for a reference to the argument. */
        private fun reference(argument: Argument) {
            val position = if (argument.name == null) {
                if (argument.position >= written) fail(ExpansionError.MISSING_FORMAT_ARGUMENT, literal.start)
                argument.position
            } else {
                val known = given.indexOfFirst { it.name == argument.name || it.name == "r#" + argument.name }
                if (known < 0) return capture(argument)
                known
            }
            given[position].isUsed = true
            variable(position)
        }

        /** A name in the format string means what it would where that string was written. */
        private fun capture(argument: Argument) {
            val name = argument.name!!
            val word = K.ofWord(name)
            // `{type}` stands for `r#type`. A word that can't be raw has to be a name or `self`.
            val isRaw = word.isKeyword && word != K.SELF_VALUE && word != K.UNDERSCORE && word != K.CRATE &&
                word != K.SELF_TYPE && word != K.SUPER && word != K.ENSURES && word != K.GHOST && word != K.REQUIRES
            if (!isRaw && word != K.IDENTIFIER && word != K.SELF_VALUE) fail(ExpansionError.MALFORMED_FORMAT, literal.start)

            val text = decoded
            val isCopied = !isRaw && text != null && text.isVerbatim(argument.start, argument.end)
            val start = if (isCopied && text != null) literal.start + text.offset(argument.start) else -1
            val captured = Given(
                if (isRaw) "r#$name" else name, null, start, if (word == K.SELF_VALUE) K.SELF_VALUE else K.IDENTIFIER,
            )
            captured.isUsed = true
            // Nothing shows the names of a `check_format`, so there they are evaluated like arguments.
            if (given.isEmpty() && !repeatsName && mode != Mode.SILENT) {
                expression(captured)
                return
            }
            // A constant needs a temporary, which in the arm would end too early. Its uses share one.
            given.add(captured)
            variable(given.size - 1)
        }

        /** `&(expression)` for an argument, or `&name` for a captured name. */
        private fun expression(argument: Given) {
            val value = argument.value
            if (value != null) {
                quote("&(")
                MacroTranscriber.writeValue(value, call.out, call.fuel)
                call.out.setJoint(true)
                quote(")")
                return
            }
            quote("&")
            if (argument.captureStart >= 0) {
                val end = argument.captureStart + argument.name.length
                call.out.token(argument.captureKind, ExpansionOutput.CALL, argument.captureStart, end, true)
            } else {
                call.out.made(argument.captureKind, argument.name, true)
            }
        }

        private fun variable(position: Int) {
            call.out.made(K.IDENTIFIER, "__argument_$position", true)
        }

        private fun charLiteral(char: Int): String {
            val quoted = StringLiterals.quote(String(Character.toChars(char)))
            val inside = quoted.substring(1, quoted.length - 1)
            return when (inside) {
                "'" -> "'\\''"
                "\\\"" -> "'\"'"
                else -> "'$inside'"
            }
        }
    }

    /** An argument by its position, or by its name with where that is in the format string. */
    private class Argument(val position: Int, val name: String?, val start: Int, val end: Int)

    /** A width or a precision: a number, or an argument that gives one. */
    private class Count(val written: Int, val argument: Argument?)

    private class Hole(
        val argument: Argument,
        /** The fill, and a variant of `fmt::Alignment`. */
        val alignment: Pair<Int, String>?,
        val hasPlus: Boolean,
        val isAlternate: Boolean,
        val hasZero: Boolean,
        val width: Count?,
        val precision: Count?,
        /** The methods of `fmt::Arguments` that show the argument. */
        val method: String,
    )

    /** Text, and then each hole with the text that follows it. */
    private class Template(val start: String, val holes: List<Pair<Hole, String>>) {
        /** Whether it names an argument more than once. */
        fun repeatsName(): Boolean {
            val names = HashSet<String>()
            for ((hole, _) in holes) {
                for (argument in listOf(hole.argument, hole.width?.argument, hole.precision?.argument)) {
                    val name = argument?.name ?: continue
                    if (!names.add(name)) return true
                }
            }
            return false
        }
    }

    /** Reads a format string, such as `"{name}: {:>8.2}"` (`built_in/template.rt`). */
    private class TemplateReader(private val text: String, private val errorOffset: Int) {
        private var position = 0

        /** The argument of the next `{}`. */
        private var nextPosition = 0

        fun read(): Template {
            val start = text()
            val holes = ArrayList<Pair<Hole, String>>()
            while (eat("{")) holes.add(hole() to text())
            return Template(start, holes)
        }

        private fun malformed(): Nothing = fail(ExpansionError.MALFORMED_FORMAT, errorOffset)

        /** Reads up to the next hole. */
        private fun text(): String {
            val read = StringBuilder()
            while (true) {
                when {
                    eat("{{") -> read.append('{')
                    eat("}}") -> read.append('}')
                    startsWith("{") || position >= text.length -> return read.toString()
                    text[position] == '}' -> malformed()
                    else -> read.append(text[position++])
                }
            }
        }

        /** Reads what follows a `{`. */
        private fun hole(): Hole {
            val written = argument()
            skipSpace()
            val hasOptions = eat(":")
            if (!hasOptions && !startsWith("}")) malformed()

            val alignment = if (hasOptions) alignment() else null
            val hasPlus = !eat("-") && eat("+")
            val isAlternate = eat("#")
            val hasZero = !startsWith("0$") && eat("0")
            val width = count()
            val precision = when {
                eat(".*") -> Count(0, nextArgument())
                eat(".") -> count()
                else -> null
            }
            val method = method()
            skipSpace()
            if (!eat("}")) malformed()
            return Hole(written ?: nextArgument(), alignment, hasPlus, isAlternate, hasZero, width, precision, method)
        }

        private fun argument(): Argument? {
            number()?.let { return Argument(it, null, 0, 0) }
            val start = position
            val name = word()
            return when (name) {
                "" -> null
                "_" -> malformed()
                else -> Argument(0, name, start, position)
            }
        }

        private fun nextArgument(): Argument = Argument(nextPosition++, null, 0, 0)

        private fun alignment(): Pair<Int, String>? {
            if (position < text.length) {
                val saved = position
                val fill = text.codePointAt(position)
                position += Character.charCount(fill)
                side()?.let { return fill to it }
                position = saved
            }
            return side()?.let { ' '.code to it }
        }

        private fun side(): String? = when {
            eat("<") -> "Left"
            eat("^") -> "Center"
            eat(">") -> "Right"
            else -> null
        }

        /** `8`, `1$` or `name$`. */
        private fun count(): Count? {
            val saved = position
            val argument = argument()
            if (argument != null && eat("$")) return Count(0, argument)
            position = saved
            return number()?.let { Count(it, null) }
        }

        private fun method(): String {
            val word = word()
            val isDebug = eat("?")
            return when {
                word == "" && !isDebug -> "display"
                word == "" -> "debug"
                word == "x" && isDebug -> "in_lower_hex().debug"
                word == "X" && isDebug -> "in_upper_hex().debug"
                isDebug -> malformed()
                word == "b" -> "binary"
                word == "o" -> "octal"
                word == "x" -> "lower_hex"
                word == "X" -> "upper_hex"
                word == "e" -> "lower_exp"
                word == "E" -> "upper_exp"
                word == "p" -> "pointer"
                else -> malformed()
            }
        }

        private fun number(): Int? {
            val start = position
            while (position < text.length && text[position] in '0'..'9') position++
            if (position == start) return null
            // The compiler keeps it in 16 bits.
            val value = text.substring(start, position).toIntOrNull()
            if (value == null || value > 0xffff) malformed()
            return value
        }

        private fun word(): String {
            val start = position
            while (position < text.length && MacroLexer.isWordPart(text[position])) position++
            return text.substring(start, position)
        }

        private fun skipSpace() {
            while (position < text.length && text[position].isWhitespace()) position++
        }

        private fun startsWith(prefix: String): Boolean = text.startsWith(prefix, position)

        private fun eat(prefix: String): Boolean {
            if (!startsWith(prefix)) return false
            position += prefix.length
            return true
        }
    }
}
