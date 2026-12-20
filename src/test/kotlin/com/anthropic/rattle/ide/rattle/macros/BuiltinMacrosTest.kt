package com.anthropic.rattle.ide.rattle.macros

import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.Library
import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.m
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The macros whose bodies are `builtin # NAME`, with the library's own rules for them. */
class BuiltinMacrosTest {
    private val expander = MacroTestSupport.expander

    private fun core(name: String, arguments: String, context: ExpansionContext = ExpansionContext.DEFAULT): ExpansionResult =
        expander.expand(Library.core(name), arguments.m, context)

    private fun text(name: String, arguments: String, context: ExpansionContext = ExpansionContext.DEFAULT): String =
        when (val result = core(name, arguments, context)) {
            is ExpansionResult.Expanded -> result.text
            is ExpansionResult.Failed -> throw AssertionError("$name!($arguments): $result")
        }

    private fun error(name: String, arguments: String, context: ExpansionContext = ExpansionContext.DEFAULT): ExpansionError =
        when (val result = core(name, arguments, context)) {
            is ExpansionResult.Expanded -> throw AssertionError("$name!($arguments) expands to ${result.text}")
            is ExpansionResult.Failed -> result.error
        }

    private val strict = ExpansionContext(recovers = false)

    @Test
    fun `the library's built-in macros are known by their names`() {
        assertEquals("stringify", Library.core("stringify").builtinName)
        assertEquals("format_args", Library.std("pieces").builtinName)
        assertEquals("print_nl", Library.std("to_output_nl").builtinName)
        assertEquals("derive_debug", Library.std("Debug").builtinName)
        assertNull(Library.std("println").builtinName)
        assertTrue(Library.std("Debug").hasDeriveRules)
    }

    @Test
    fun `stringify spaces tokens as they were written`() {
        assertEquals("\"{a} { b } [c]{d} (e)f\"", text("stringify", "{a} { b } [c]{d} (e)f"))
        assertEquals("\"x.0.1, , + ; . + {a} { a }\"", text("stringify", "x . 0 . 1 , , + ; . + {a } { a}"))
        assertEquals("\"a + b\"", text("stringify", "a  +\n  b"))
        assertEquals("\"a+b\"", text("stringify", "a+b"))
        assertEquals("\"call(x) #[a] pub(crate) fn(u8)\"", text("stringify", "call (x) # [a] pub (crate) fn (u8)"))
        assertEquals("\"\"", text("stringify", ""))
        assertEquals("\"\\\"a\\\\n\\\" 'b'\"", text("stringify", "\"a\\n\" 'b'"))
        assertEquals("\"a ... b\"", text("stringify", "a ... b"))
    }

    @Test
    fun `stringify keeps a fragment's brackets in mind`() {
        // `tests/language/macros/spelling`: a fragment has a space after it, and a name has none before a `}`.
        // The compiler prints `[c] {d}` for the first, since a token of a macro's rules has a space after it
        // unless it is a `{`, a `}` or a `)`. Here the rules' own spacing counts.
        val macros = mapOf(
            "written" to """
                { (§name:ident, §value:expr, §visibility:vis x) => {
                    [
                        stringify!({a} { b } [c]{d} (e)f),
                        stringify!(call(x) §other),
                        stringify!({§name} §value(x) §value! . §value),
                        stringify!(§visibility x),
                    ]
                }; }
            """.trimIndent(),
        )
        val expansion = MacroTestSupport.textOfAll(macros, "written", "a, -a, x")
        MacroTestSupport.assertSameTokens(
            """["{a} { b } [c]{d} (e)f", "call(x) §other", "{a} -a (x) -a ! .-a", "x",]""",
            expansion,
        )
    }

    @Test
    fun `concat joins literals`() {
        assertEquals("\"ab1-2true3.5c\"", text("concat", "\"a\", \"b\", 1, -2, true, 3.5, 'c',"))
        assertEquals("\"16255\"", text("concat", "0x10, 0b1111_1111u8"))
        assertEquals("\"\"", text("concat", ""))
        assertEquals("\"a\\\"b\\n\"", text("concat", "r#\"a\"b\"#, \"\\n\""))
        assertEquals(ExpansionError.CANNOT_CONCATENATE, error("concat", "a"))
        assertEquals(ExpansionError.CANNOT_CONCATENATE, error("concat", "b\"a\""))
        assertEquals(ExpansionError.CANNOT_CONCATENATE, error("concat", "1f32"))
        assertEquals(ExpansionError.CANNOT_CONCATENATE, error("concat", "1 + 2"))
    }

    @Test
    fun `concat expands a call that gives a literal`() {
        val hooks = object : ExpansionHooks {
            override fun resolveMacro(path: String): MacroDefinition? = when (path.substringAfterLast("::")) {
                "start" -> MacroTestSupport.define("{ () => { \"a\" }; (§x:literal) => { concat!(§x, §x) } }")
                else -> Library.find(path.substringAfterLast("::"))?.definition
            }

            override fun line(): Int = 7
        }
        val context = ExpansionContext(hooks = hooks)
        assertEquals("\"ab\"", text("concat", "start!(), \"b\"", context))
        assertEquals("\"1177x y\"", text("concat", "start!(1), concat!(line!(), line!()), stringify!(x y)", context))
        // Without the IDE's help, no macro is known.
        assertEquals(ExpansionError.UNKNOWN_MACRO, error("concat", "start!()"))
    }

    @Test
    fun `cfg says whether a condition holds`() {
        assertEquals("true", text("cfg", "test"))
        assertEquals("false", text("cfg", "test", ExpansionContext(configuration = MacroConfiguration(tests = false))))
        assertEquals("true", text("cfg", "all(unix, target_os = \"linux\", not(windows), any(feature = \"b\", debug_assertions))"))
        assertEquals("false", text("cfg", "feature = \"a\""))
        assertEquals("true", text("cfg", "feature = \"a\",", ExpansionContext(configuration = MacroConfiguration(features = setOf("a")))))
        assertEquals("true", text("cfg", "true"))
        assertEquals("false", text("cfg", "any()"))
        assertEquals("true", text("cfg", "all()"))
        assertEquals(ExpansionError.MALFORMED_CONDITION, error("cfg", "not(a, b)"))
        assertEquals(ExpansionError.MALFORMED_CONDITION, error("cfg", "some(a)"))
        assertEquals(ExpansionError.MALFORMED_CONDITION, error("cfg", "a = b"))
        // In a file that can have antt, the only condition is `test`.
        val confined = ExpansionContext(configuration = MacroConfiguration(allowsAnyCondition = false))
        assertEquals("true", text("cfg", "test", confined))
        assertEquals(ExpansionError.OTHER_CONDITION, error("cfg", "unix", confined))
    }

    @Test
    fun `env reads the build's variables`() {
        val context = ExpansionContext(configuration = MacroConfiguration(environment = mapOf("NAME" to "a \"b\"")))
        assertEquals("\"a \\\"b\\\"\"", text("env", "\"NAME\"", context))
        assertEquals("\"a \\\"b\\\"\"", text("env", "\"NAME\", \"a message\",", context))
        assertEquals("crate::option::Option::Some(\"a \\\"b\\\"\")", text("option_env", "\"NAME\"", context))
        assertEquals("crate::option::Option::<&'static str>::None", text("option_env", "\"OTHER\"", context))
        assertEquals(ExpansionError.NO_VARIABLE, error("env", "\"OTHER\"", strict))
        // The IDE gets a string anyway, and hears of the error.
        val recovered = core("env", "\"OTHER\"") as ExpansionResult.Expanded
        assertEquals("\"\"", recovered.text)
        assertEquals(ExpansionError.NO_VARIABLE, recovered.recovered)
        assertEquals(ExpansionError.NO_RULE_MATCHES, error("env", "NAME"))
    }

    @Test
    fun `line, column, file and module_path ask the IDE`() {
        val hooks = object : ExpansionHooks {
            override fun file(): String = "src/main.rt"
            override fun line(): Int = 12
            override fun column(): Int = 5
            override fun modulePath(): String = "krate::module"
            override fun includeStr(path: String): String? = if (path == "notes.txt") "some\ntext" else null
        }
        val context = ExpansionContext(hooks = hooks, recovers = false)
        assertEquals("12u32", text("line", "", context))
        assertEquals("5u32", text("column", "", context))
        assertEquals("\"src/main.rt\"", text("file", "", context))
        assertEquals("\"krate::module\"", text("module_path", "", context))
        assertEquals("\"some\\ntext\"", text("include_str", "\"notes.txt\"", context))
        assertEquals("\"some\\ntext\"", text("include_str", "\"notes.txt\",", context))
        assertEquals(ExpansionError.NOT_INCLUDED, error("include_str", "\"other.txt\"", context))
        assertEquals(ExpansionError.NOT_INCLUDED, error("include_str", "a, b", context))
        assertEquals(ExpansionError.NO_RULE_MATCHES, error("line", "1", context))
        assertEquals(ExpansionError.NEEDS_SOURCE, error("line", "", strict))
        assertEquals(ExpansionError.NEEDS_SOURCE, error("file", "", strict))
        // With no answer, the IDE gets a value of the right type.
        assertEquals("0u32", text("line", ""))
        assertEquals("\"\"", text("module_path", ""))
        assertEquals("\"\"", text("include_str", "\"notes.txt\""))
        assertEquals(ExpansionError.NOT_INCLUDED, (core("include_str", "\"a\"") as ExpansionResult.Expanded).recovered)
    }

    @Test
    fun `pin takes a place by a match`() {
        assertEquals("&pin mut match (value) { __pinned => __pinned }", text("pin_temporary", "value"))
        assertEquals("&pin mut match (self.field[0]) { __pinned => __pinned }", text("pin_temporary", "self.field[0]"))
        assertEquals("&pin mut match (*place) { __pinned => __pinned }", text("pin_temporary", "*place,"))
        assertEquals("&pin mut match (make!(1)) { __pinned => __pinned }", text("pin_temporary", "make!(1)"))
        assertEquals("&pin mut (make(1))", text("pin_temporary", "make(1)"))
        assertEquals("&pin mut (a.b())", text("pin_temporary", "a.b()"))
        assertEquals("&pin mut (a + b)", text("pin_temporary", "a + b"))
        assertEquals("&pin mut (S { a: 1 })", text("pin_temporary", "S { a: 1 }"))
        val result = core("pin_temporary", "value") as ExpansionResult.Expanded
        assertEquals(MappedOffset(ExpansionRangeMap.CALL, 0), result.rangeMap.mapExpansionOffsetToSource(result.text.indexOf("value")))
    }

    @Test
    fun `if_debug_assertions keeps its block`() {
        assertEquals("{ check() }", text("if_debug_assertions", "{ check() }"))
        val release = ExpansionContext(configuration = MacroConfiguration(debugAssertions = false))
        assertEquals("if false { check() }", text("if_debug_assertions", "{ check() }", release))
        // A file that can have antt always has them.
        val confined = ExpansionContext(configuration = MacroConfiguration(debugAssertions = false, allowsAnyCondition = false))
        assertEquals("{ check() }", text("if_debug_assertions", "{ check() }", confined))
    }

    @Test
    fun `with_tests calls back with the tests below`() {
        val rules = "{ (§callback:ident) => { builtin # with_tests }; }"
        val io = "{ (§callback:ident) => { builtin # with_io_tests }; }"
        assertEquals("run! { }", MacroTestSupport.text(rules, "run"))
        val tests = listOf(
            MacroConfiguration.TestBelow(7, "low", "adds", false),
            MacroConfiguration.TestBelow(9, "low", "reads", true),
        )
        val context = ExpansionContext(configuration = MacroConfiguration(testsBelow = tests))
        assertEquals("run! { 7 => ::low::adds, }", MacroTestSupport.text(rules, "run", context))
        assertEquals("run! { 9 => ::low::reads, }", MacroTestSupport.text(io, "run", context))
    }

    @Test
    fun `compile_error fails the call`() {
        assertEquals(ExpansionError.REQUESTED, error("compile_error", "\"not here\""))
        assertEquals(ExpansionError.NO_RULE_MATCHES, error("compile_error", ""))
    }

    @Test
    fun `a built-in body with an unknown name is malformed`() {
        MacroTestSupport.assertFails(ExpansionError.MALFORMED_RULES, "{ (§x:expr) => { builtin # no_such_thing } }", "1")
        // And one needs its first variable.
        MacroTestSupport.assertFails(ExpansionError.MALFORMED_RULES, "{ () => { builtin # pin } }", "")
    }

    @Test
    fun `string literals are read and written as the compiler does`() {
        assertEquals("\"a\\\"b\\\\c\\n\\t\\0é\\u{1}\"", StringLiterals.quote("a\"b\\c\n\t\u0000é\u0001"))
        val decoded = StringLiterals.decode("\"a\\n\\x41\\u{e9}b\\\n   c\"")!!
        assertEquals("a\nAébc", decoded.text)
        assertEquals(1, decoded.offset(0))
        assertEquals(2, decoded.offset(1))
        assertTrue(decoded.isVerbatim(0, 1))
        assertEquals("a\\nb", StringLiterals.decode("r#\"a\\nb\"#")!!.text)
        assertNull(StringLiterals.decode("b\"a\""))
        assertNull(StringLiterals.decode("\"a\\q\""))
    }
}
