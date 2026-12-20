package com.anthropic.rattle.ide.rattle.macros

import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.Library
import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.m
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The macros that format, by the library's own rules: `pieces!` is what `format_args!` calls. */
class FormatMacrosTest {
    private val std = ExpansionContext(crateReplacement = "::std")

    private fun expand(name: String, arguments: String, context: ExpansionContext = std): ExpansionResult =
        MacroTestSupport.expander.expand(Library.find(name)!!.definition, arguments.m, context)

    private fun expanded(name: String, arguments: String, context: ExpansionContext = std): ExpansionResult.Expanded =
        when (val result = expand(name, arguments, context)) {
            is ExpansionResult.Expanded -> result
            is ExpansionResult.Failed -> throw AssertionError("$name!($arguments): $result")
        }

    private fun text(name: String, arguments: String, context: ExpansionContext = std): String = expanded(name, arguments, context).text

    private fun error(arguments: String, name: String = "pieces"): ExpansionError =
        when (val result = expand(name, arguments, ExpansionContext(recovers = false))) {
            is ExpansionResult.Expanded -> throw AssertionError("$name!($arguments) expands to ${result.text}")
            is ExpansionResult.Failed -> result.error
        }

    private val fmt = "::std::fmt::pieces"

    @Test
    fun `text without holes is one call`() {
        assertEquals("$fmt::Arguments::new(\"plain\")", text("pieces", "\"plain\""))
        assertEquals("$fmt::Arguments::new(\"a {b}\")", text("pieces", "\"a {{b}}\","))
        assertEquals("$fmt::Arguments::new(\"line\\n\")", text("pieces_nl", "\"line\""))
        assertEquals("::std::fmt::eager::Arguments::new(\"\")", text("eager_args", "\"\""))
    }

    @Test
    fun `each argument is evaluated once before any is shown`() {
        assertEquals(
            "(match (&(x), &(y + 1),) { (__argument_0, __argument_1,) => $fmt::Arguments::new(\"a\")" +
                ".display(__argument_0, \"b\").debug(__argument_1, \"\") })",
            text("pieces", "\"a{}b{:?}\", x, y + 1"),
        )
        // An argument may be shown twice, and in any order.
        assertEquals(
            "(match (&(x), &(y),) { (__argument_0, __argument_1,) => $fmt::Arguments::new(\"\")" +
                ".display(__argument_1, \" \").display(__argument_0, \" \").display(__argument_1, \"\") })",
            text("pieces", "\"{1} {0} {1}\", x, y"),
        )
    }

    @Test
    fun `an argument maps to the call`() {
        val arguments = "\"{} and {}\", first.value(), second"
        val result = expanded("pieces", arguments)
        val first = result.text.indexOf("first.value()")
        assertEquals(MappedOffset(ExpansionRangeMap.CALL, arguments.indexOf("first")), result.rangeMap.mapExpansionOffsetToSource(first))
        assertArrayEquals(intArrayOf(result.text.indexOf("second")), result.rangeMap.mapCallOffsetToExpansion(arguments.indexOf("second")))
        // The module is the rule's, and the rest is the engine's.
        val module = result.rangeMap.mapExpansionOffsetToSource(result.text.indexOf("fmt"))
        assertEquals(ExpansionRangeMap.DEFINITION, module!!.source)
        assertNull(result.rangeMap.mapExpansionOffsetToSource(result.text.indexOf("__argument_0")))
        assertEquals("format_args", result.rule!!.builtinName)
    }

    @Test
    fun `a named argument is one by its name`() {
        assertEquals(
            "(match (&(1), &(a + b),) { (__argument_0, __argument_1,) => $fmt::Arguments::new(\"\")" +
                ".display(__argument_1, \" \").display(__argument_0, \" \").display(__argument_1, \"\") })",
            text("pieces", "\"{sum} {} {sum}\", 1, sum = a + b"),
        )
        assertEquals(ExpansionError.MISPLACED_FORMAT_ARGUMENT, error("\"{a} {}\", a = 1, 2"))
        assertEquals(ExpansionError.MISPLACED_FORMAT_ARGUMENT, error("\"{a}\", a = 1, a = 2"))
    }

    @Test
    fun `a name in the string is the caller's variable`() {
        val arguments = "\"{count} of {total:?}\""
        val result = expanded("pieces", arguments)
        assertEquals("$fmt::Arguments::new(\"\").display(&count, \" of \").debug(&total, \"\")", result.text)
        // It maps into the string literal, so it resolves and renames like any other name.
        val count = result.text.indexOf("count")
        assertEquals(MappedOffset(ExpansionRangeMap.CALL, arguments.indexOf("count")), result.rangeMap.mapExpansionRangeToSource(count, count + 5))
        assertArrayEquals(intArrayOf(result.text.indexOf("total")), result.rangeMap.mapCallOffsetToExpansion(arguments.indexOf("total")))
    }

    @Test
    fun `a name that is used twice, or beside arguments, is evaluated once`() {
        assertEquals(
            "(match (&x,) { (__argument_0,) => $fmt::Arguments::new(\"\").display(__argument_0, \" \").display(__argument_0, \"\") })",
            text("pieces", "\"{x} {x}\""),
        )
        val arguments = "\"{} {name}\", 1"
        val result = expanded("pieces", arguments)
        assertEquals(
            "(match (&(1), &name,) { (__argument_0, __argument_1,) => $fmt::Arguments::new(\"\")" +
                ".display(__argument_0, \" \").display(__argument_1, \"\") })",
            result.text,
        )
        assertEquals(
            MappedOffset(ExpansionRangeMap.CALL, arguments.indexOf("name")),
            result.rangeMap.mapExpansionOffsetToSource(result.text.indexOf("name")),
        )
    }

    @Test
    fun `a name after escapes still maps to its place`() {
        val arguments = "\"\\t\\u{e9}{value}\\n\""
        val result = expanded("pieces", arguments)
        assertEquals("$fmt::Arguments::new(\"\\té\").display(&value, \"\\n\")", result.text)
        assertEquals(
            MappedOffset(ExpansionRangeMap.CALL, arguments.indexOf("value")),
            result.rangeMap.mapExpansionOffsetToSource(result.text.indexOf("value")),
        )
        val raw = "r#\"{value} \"quoted\"\"#"
        val rawResult = expanded("pieces", raw)
        assertEquals("$fmt::Arguments::new(\"\").display(&value, \" \\\"quoted\\\"\")", rawResult.text)
        assertEquals(MappedOffset(ExpansionRangeMap.CALL, 4), rawResult.rangeMap.mapExpansionOffsetToSource(rawResult.text.indexOf("value")))
    }

    @Test
    fun `self and a keyword can be captured`() {
        assertEquals("$fmt::Arguments::new(\"\").display(&self, \"\")", text("pieces", "\"{self}\""))
        // `{type}` stands for `r#type`.
        assertEquals("$fmt::Arguments::new(\"\").display(&r#type, \"\")", text("pieces", "\"{type}\""))
        assertEquals(ExpansionError.MALFORMED_FORMAT, error("\"{_}\""))
        assertEquals(ExpansionError.MALFORMED_FORMAT, error("\"{Self}\""))
    }

    @Test
    fun `a hole says how its argument is shown`() {
        fun hole(spec: String): String =
            text("pieces", "\"{$spec}\", x").substringAfter("Arguments::new(\"\")").substringBeforeLast(" })")
        assertEquals(".display(__argument_0, \"\")", hole(""))
        assertEquals(".debug(__argument_0, \"\")", hole(":?"))
        assertEquals(".flags(false, true, false).debug(__argument_0, \"\")", hole(":#?"))
        assertEquals(".lower_hex(__argument_0, \"\")", hole(":x"))
        assertEquals(".upper_hex(__argument_0, \"\")", hole(":X"))
        assertEquals(".in_lower_hex().debug(__argument_0, \"\")", hole(":x?"))
        assertEquals(".in_upper_hex().debug(__argument_0, \"\")", hole(":X?"))
        assertEquals(".binary(__argument_0, \"\")", hole(":b"))
        assertEquals(".octal(__argument_0, \"\")", hole(":o"))
        assertEquals(".lower_exp(__argument_0, \"\")", hole(":e"))
        assertEquals(".upper_exp(__argument_0, \"\")", hole(":E"))
        assertEquals(".pointer(__argument_0, \"\")", hole(":p"))
        assertEquals(".align(' ', $fmt::Alignment::Right).width(8).display(__argument_0, \"\")", hole(":>8"))
        assertEquals(".align('*', $fmt::Alignment::Center).width(8).display(__argument_0, \"\")", hole(":*^8"))
        assertEquals(".align('<', $fmt::Alignment::Left).display(__argument_0, \"\")", hole(":<<"))
        assertEquals(".flags(true, false, true).width(5).precision(2).display(__argument_0, \"\")", hole(":+05.2"))
        assertEquals(".flags(false, true, true).width(10).lower_hex(__argument_0, \"\")", hole(":#010x"))
        assertEquals(".precision(3).display(__argument_0, \"\")", hole(":.3"))
        assertEquals(".display(__argument_0, \"\")", hole("0"))
        assertEquals(".width(4).debug(__argument_0, \"\")", hole("0 :4? "))
    }

    @Test
    fun `a width or a precision may be an argument`() {
        assertEquals(
            "(match (&(x), &(w),) { (__argument_0, __argument_1,) => $fmt::Arguments::new(\"\")" +
                ".width_from(__argument_1).display(__argument_0, \"\") })",
            text("pieces", "\"{:1$}\", x, w"),
        )
        assertEquals(
            "(match (&(x), &width, &precision,) { (__argument_0, __argument_1, __argument_2,) => $fmt::Arguments::new(\"\")" +
                ".align(' ', $fmt::Alignment::Right).width_from(__argument_1).precision_from(__argument_2).display(__argument_0, \"\") })",
            text("pieces", "\"{:>width$.precision$}\", x"),
        )
        // `.*` takes the precision from the next argument, and then the value from the one after.
        assertEquals(
            "(match (&(p), &(x),) { (__argument_0, __argument_1,) => $fmt::Arguments::new(\"\")" +
                ".precision_from(__argument_0).display(__argument_1, \"\") })",
            text("pieces", "\"{:.*}\", p, x"),
        )
        val arguments = "\"{value:width$}\""
        val result = expanded("pieces", arguments)
        assertEquals(
            MappedOffset(ExpansionRangeMap.CALL, arguments.indexOf("width")),
            result.rangeMap.mapExpansionOffsetToSource(result.text.indexOf("&width") + 1),
        )
        assertEquals("$fmt::Arguments::new(\"\").width_from(&width).display(&value, \"\")", result.text)
        // A space may follow the argument, but none may come before it.
        assertEquals(ExpansionError.MALFORMED_FORMAT, error("\"{ 0}\", x"))
    }

    @Test
    fun `the macros that print end with a call`() {
        assertEquals(
            "::std::fmt::printing::output::Arguments::begin(&mut ::std::fmt::printing::output::Option::None, \"hello\\n\").print()",
            text("to_output_nl", "\"hello\""),
        )
        assertEquals(
            "(match (&(x),) { (__argument_0,) => ::std::fmt::printing::error::Arguments::begin(" +
                "&mut ::std::fmt::printing::error::Option::None, \"\").display(__argument_0, \"\").print() })",
            text("to_error", "\"{}\", x"),
        )
    }

    @Test
    fun `a value with no hole is a constant`() {
        assertEquals("$fmt::Arguments { pieces: $fmt::Start { text: \"plain\" }, options: () }", text("pieces_value", "\"plain\""))
        assertTrue(text("pieces_value", "\"{}\", x").contains("$fmt::Arguments::new(\"\").display(__argument_0, \"\")"))
    }

    @Test
    fun `a checked format only evaluates its arguments`() {
        val check = ExpansionContext(crateReplacement = "::core")
        fun checked(arguments: String): String = MacroTestSupport.expander.expand(Library.core("check_format"), arguments, check).toString()
        assertEquals("()", checked("\"plain\""))
        assertEquals("()", checked(""))
        assertEquals("(match (&(x), &(y()),) { (__argument_0, __argument_1,) => () })", checked("\"{} {}\", x, y()"))
        // The compiler drops a captured name here. The IDE keeps it, so that it resolves.
        assertEquals("(match (&name,) { (__argument_0,) => () })", checked("\"{name}\""))
    }

    @Test
    fun `a wrong format is the compiler's error`() {
        assertEquals(ExpansionError.FORMAT_IS_NO_LITERAL, error("text, 1"))
        assertEquals(ExpansionError.FORMAT_IS_NO_LITERAL, error("b\"bytes\""))
        assertEquals(ExpansionError.MALFORMED_FORMAT, error("\"{\""))
        assertEquals(ExpansionError.MALFORMED_FORMAT, error("\"}\""))
        assertEquals(ExpansionError.MALFORMED_FORMAT, error("\"{:y}\", 1"))
        assertEquals(ExpansionError.MALFORMED_FORMAT, error("\"{:99999}\", 1"))
        assertEquals(ExpansionError.MALFORMED_FORMAT, error("\"{a b}\""))
        assertEquals(ExpansionError.MISSING_FORMAT_ARGUMENT, error("\"{} {}\", 1"))
        assertEquals(ExpansionError.MISSING_FORMAT_ARGUMENT, error("\"{2}\", 1"))
        assertEquals(ExpansionError.UNUSED_FORMAT_ARGUMENT, error("\"{}\", 1, 2"))
        assertEquals(ExpansionError.UNUSED_FORMAT_ARGUMENT, error("\"\", name = 1"))
        assertEquals(ExpansionError.NO_RULE_MATCHES, error(""))
    }

    @Test
    fun `the IDE still gets the arguments of a wrong format`() {
        val unused = expanded("pieces", "\"{}\", first, second.call()")
        assertEquals(ExpansionError.UNUSED_FORMAT_ARGUMENT, unused.recovered)
        assertEquals(
            "(match (&(first), &(second.call()),) { (__argument_0, __argument_1,) => $fmt::Arguments::new(\"\") })",
            unused.text,
        )
        val malformed = expanded("pieces", "\"{:\", value")
        assertEquals(ExpansionError.MALFORMED_FORMAT, malformed.recovered)
        assertEquals("(match (&(value),) { (__argument_0,) => $fmt::Arguments::new(\"\") })", malformed.text)
        // A format that is no literal is evaluated like the arguments.
        val variable = expanded("pieces", "template, value")
        assertEquals(ExpansionError.FORMAT_IS_NO_LITERAL, variable.recovered)
        assertEquals(
            "(match (&(template), &(value),) { (__argument_0, __argument_1,) => $fmt::Arguments::new(\"\") })",
            variable.text,
        )
        assertNull(expanded("pieces", "\"{}\", value").recovered)
    }

    @Test
    fun `a format that is a call is expanded first`() {
        val hooks = object : ExpansionHooks {
            override fun resolveMacro(path: String): MacroDefinition? = when (path.substringAfterLast("::")) {
                "template" -> MacroTestSupport.define("{ () => { \"<{}>\" } }")
                else -> Library.find(path.substringAfterLast("::"))?.definition
            }
        }
        val context = ExpansionContext(crateReplacement = "::std", hooks = hooks)
        assertEquals(
            "(match (&(value),) { (__argument_0,) => $fmt::Arguments::new(\"<\").display(__argument_0, \">\") })",
            text("pieces", "template!(), value", context),
        )
        val arguments = "concat!(\"{} \", template!()), a.b, c"
        val result = expanded("pieces", arguments, context)
        assertEquals(
            "(match (&(a.b), &(c),) { (__argument_0, __argument_1,) => $fmt::Arguments::new(\"\")" +
                ".display(__argument_0, \" <\").display(__argument_1, \">\") })",
            result.text,
        )
        // The arguments keep their places in the call as it was written.
        assertEquals(
            MappedOffset(ExpansionRangeMap.CALL, arguments.indexOf("a.b")),
            result.rangeMap.mapExpansionOffsetToSource(result.text.indexOf("a.b")),
        )
    }

    @Test
    fun `println and format reach the built-in macros`() {
        val println = MacroTestSupport.textOfAll(emptyMap(), "println", "\"{} items\", list.len()")
        MacroTestSupport.assertSameTokens(
            "{ (match (&(list.len()),) { (__argument_0,) => ::std::fmt::printing::output::Arguments::begin(" +
                "&mut ::std::fmt::printing::output::Option::None, \"\").display(__argument_0, \" items\\n\").print() }); }",
            println,
        )
        val format = MacroTestSupport.textOfAll(emptyMap(), "format", "\"{name}!\"")
        MacroTestSupport.assertSameTokens(
            "{ let text = ::std::fmt::eager::format(::std::fmt::eager::Arguments::new(\"\").display(&name, \"!\")); text }",
            format,
        )
        val assert = MacroTestSupport.textOfAll(emptyMap(), "assert_eq", "a + 1, b, \"for {}\", c")
        MacroTestSupport.assertSameTokens(
            "{ match (&(a + 1), &b) { (left, right) => if *left == *right {} else { ::std::rt::comparison_failed(\"==\", &left, &right, " +
                "(match (&(c),) { (__argument_0,) => ::std::fmt::eager::Arguments::new(\"for \").display(__argument_0, \"\") })) }, }; }",
            assert,
        )
    }
}
