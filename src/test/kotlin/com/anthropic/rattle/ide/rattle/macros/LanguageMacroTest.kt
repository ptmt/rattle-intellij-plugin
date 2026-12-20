package com.anthropic.rattle.ide.rattle.macros

import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.assertSameTokens
import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.m
import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.textOfAll
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Macros of the compiler's own programs under `rattle/tests/language/macros`, with what they have to expand
 * to for those programs to print and return what their tests expect.
 */
class LanguageMacroTest {
    private fun expand(macros: Map<String, String>, name: String, arguments: String): String = textOfAll(macros, name, arguments)

    private fun error(macros: Map<String, String>, name: String, arguments: String): String {
        val failures = ArrayList<String>()
        return when (val result = MacroTestSupport.expandAll(macros, name, arguments, failures = failures)) {
            is ExpansionResult.Failed -> result.error.name
            is ExpansionResult.Expanded -> failures.firstOrNull()?.substringAfter(": ") ?: "expands to ${result.text}"
        }
    }

    /** `statement_fragments/main.rt`, which prints `2 3 3 4 7`, `6`, `5`, `1 4`, `1`, `1 2` and `let a = 1`. */
    private val statements = mapOf(
        "each" to "{ (§(§s:stmt;)*) => { §(§s;)* }; }",
        "both" to "{ (§first:stmt, §last:stmt) => {{ §first; §last }}; }",
        "passed_on" to "{ (§s:stmt) => { both!(§s, 1) }; }",
        "side_by_side" to "{ (§(§s:stmt),*) => {{ §(§s)* 4 }}; }",
        "hidden" to "{ (§s:stmt) => {{ let x = 1; §s; x }}; }",
        "one_or_more" to "{ (§s:stmt) => { 1 }; (§(§t:tt)*) => { 2 }; }",
        "spelled" to "{ (§s:stmt) => { stringify!(§s) }; }",
    )

    @Test
    fun `statements are taken and written one by one`() {
        val each = MacroTestSupport.text(
            statements.getValue("each"),
            """
            let bytes: Vec<u8>= vec![1, 2];
            let (a, b) = (1, 2);
            let Some(c) = Some(3) else { return };
            struct Pair(u8);;
            fn seven() -> u8 { 7 };
            println!("{} {} {} {} {}", bytes.len(), a + b, c, Pair(4).0, seven());
            """.trimIndent(),
        )
        assertSameTokens(
            "let bytes: Vec<u8>= vec![1, 2]; let (a, b) = (1, 2); let Some(c) = Some(3) else { return }; struct Pair(u8);; " +
                "fn seven() -> u8 { 7 }; println!(\"{} {} {} {} {}\", bytes.len(), a + b, c, Pair(4).0, seven());",
            each,
        )
        assertSameTokens("{ let x = add(1, 2); x * 2 }", expand(statements, "both", "let x = add(1, 2), x * 2"))
        assertSameTokens("{ if a > 1 {}; match a { n => n }.max(5) }", expand(statements, "both", "if a > 1 {}, match a { n => n }.max(5)"))
        assertSameTokens("{ let _y = 1; 1 }", expand(statements, "passed_on", "let _y = 1"))
        assertSameTokens("{ fn _f() {} loop { break } 4 }", expand(statements, "side_by_side", "fn _f() {}, loop { break }"))
        assertSameTokens("{ let x = 1; let _x = 2; x }", expand(statements, "hidden", "let _x = 2"))
        assertEquals("1", expand(statements, "one_or_more", "let a"))
        assertEquals("2", expand(statements, "one_or_more", "{} + 1"))
        assertEquals("\"let a = 1\"", expand(statements, "spelled", "let a = 1"))
    }

    @Test
    fun `the variable of a hidden statement is the caller's`() {
        // `hidden!(let _x = 2)` gives 1: the macro's `x` is not the statement's. The map tells them apart.
        val rules = statements.getValue("hidden").m
        val result = MacroTestSupport.expanded(rules, "let x = 2")
        val uses = Regex("\\bx\\b").findAll(result.text).map { result.rangeMap.mapExpansionOffsetToSource(it.range.first)!!.source }.toList()
        assertEquals(listOf(ExpansionRangeMap.DEFINITION, ExpansionRangeMap.CALL, ExpansionRangeMap.DEFINITION), uses)
    }

    /** `rules/src/main.rt`, which returns 0 if each of these is as its test says. */
    private val rules = mapOf(
        "is_expression" to "{ (§whole:expr) => { true }; (§(§token:tt)*) => { false }; }",
        "takes_block" to "{ (§block:block after §(§prefix:tt)*) => { is_expression!(§(§prefix)* §block) }; }",
    )

    @Test
    fun `a block that is passed on is a block wherever it is read again`() {
        for (prefix in listOf("return", "break", "break 'outer", "1..", "|| return", "if ready")) {
            assertEquals(prefix, "true", expand(rules, "takes_block", "{ 0 } after $prefix"))
        }
        // It is never a struct's fields.
        assertEquals("false", expand(rules, "takes_block", "{} after Point"))
        assertEquals("false", expand(rules, "takes_block", "{} after Point::<u8>"))
    }

    /** `fragments/src/main.rt`, which returns 50: see each test for its part of that. */
    private val fragments = mapOf(
        "last_of" to "{ (§others:pat, §tuple:expr, §leave:expr) => {{ let (§others, last) = §tuple; loop { §leave } last }}; }",
        "define_first" to """
            { (§other:ident, §slice:ty) => {
                fn first(all: &§slice) -> u8 {
                    fn pick(x: u8, §other: u8) -> u8 {
                        x
                    }
                    pick(all[0], 100) + [0u8; { let x = 3; let §other = 100; x }].len() as u8
                }
            }; }
        """.trimIndent(),
        "count_to" to "{ (§end:block) => {{ let mut count = 0u8; for _ in 0u8..§end { count += 1; } count }}; }",
        "items" to "{ (§(§item:item)*) => { §(§item)* }; }",
        "after_visibility" to "{ (§visibility:vis 'a) => { 20 }; (§(§other:tt)*) => { 0 }; }",
        "type_or_value" to "{ (§type:ty) => { 0 }; (§value:expr) => { §value }; }",
        "is_whole" to "{ (§pattern:pat) => { 1 }; (§(§other:tt)*) => { 0 }; }",
        "with_end" to "{ (§start:pat) => { is_whole!(§start 5) }; }",
    )

    @Test
    fun `fragments keep their kind wherever they are parsed again`() {
        // 3: the rest pattern and the lone `break` are fragments like any other.
        assertSameTokens(
            "{ let (.., last) = (1u8, 2u8, 3u8); loop { break } last }",
            expand(fragments, "last_of", ".., (1u8, 2u8, 3u8), break"),
        )
        // 3: a block is the end of a range, and not the body of the loop that the range is for.
        assertSameTokens(
            "{ let mut count = 0u8; for _ in 0u8..({ 3 }) { count += 1; } count }",
            expand(fragments, "count_to", "{ 3 }"),
        )
        // 10: items pass through.
        assertSameTokens(
            "fn ten() -> u8 { 10 } mod spec { pub fn ten() -> u8 { super::ten() } }",
            expand(fragments, "items", "fn ten() -> u8 { 10 }\n\nmod spec {\n    pub fn ten() -> u8 { super::ten() }\n}"),
        )
        // 20: an empty visibility may stand before a lifetime.
        assertEquals("20", expand(fragments, "after_visibility", "'a"))
        // 5: the type ends before the call's parentheses, so the first rule doesn't match.
        assertEquals("same::<u8>(5)", expand(fragments, "type_or_value", "same::<u8>(5)"))
        // 0: a `..` that was a whole pattern is no start of `..5`.
        assertEquals("0", expand(fragments, "with_end", ".."))
    }

    @Test
    fun `a name that the caller passes is not the macro's own`() {
        // 7: `pick` returns its first parameter, and the block's `x` stays 3, since `$other` is the caller's `x`.
        val rules = fragments.getValue("define_first").m
        val result = MacroTestSupport.expanded(rules, "x, [u8]")
        assertSameTokens(
            "fn first(all: &[u8]) -> u8 { fn pick(x: u8, x: u8) -> u8 { x } pick(all[0], 100) + [0u8; { let x = 3; let x = 100; x }].len() as u8 }",
            result.text,
        )
        val sources = Regex("\\bx\\b").findAll(result.text).map { result.rangeMap.mapExpansionOffsetToSource(it.range.first)!!.source }.toList()
        val macro = ExpansionRangeMap.DEFINITION
        val caller = ExpansionRangeMap.CALL
        assertEquals(listOf(macro, caller, macro, macro, caller, macro), sources)
    }

    /** `places/src/main.rt`, which returns 0 if each of these is as its test says. */
    private val places = mapOf(
        "nothing" to "{ () => {}; }",
        "declare" to """
            { (§imported:path, §derived:path, §hint:path, §type:ty, §body:block) => {
                use §imported as Bound;

                #[derive(Clone, §derived)]
                struct Wrapper<T>(T);

                impl §imported for §type {}

                #[§hint]
                fn seven<T: §imported + Copy>(shape: T) -> u8 where T: Clone §body
            }; }
        """.trimIndent(),
        "declare_more" to "{ (§type:ty, §number:expr) => { struct Pinned(pin §type); fn counted() -> usize { fn inner() -> Option<&'static Count<§number>> { None } 8 } }; }",
        "wrapped" to "{ (§constructor:path, §callback:path) => {{ §callback! {} §constructor(5) }}; }",
        "is_small" to "{ (§value:expr, §type:ty) => { §value as §type < 4 }; }",
        "is_between" to "{ (§value:expr, §low:expr, §high:literal) => { match §value { §low..=§high => true, _ => false } }; }",
        "count" to "{ (§number:expr) => { Count::<§number>::get() }; }",
        "after_statement" to "{ (§statement:expr) => {{ §statement (6u8) }}; }",
        "same" to "{ (§(§token:tt)*) => {{ §(§token)* }}; }",
    )

    @Test
    fun `fragments stand in every place of the grammar`() {
        assertSameTokens(
            "use shapes::Sides as Bound; #[derive(Clone, Copy)] struct Wrapper<T>(T); impl shapes::Sides for Wrapper<u8> {} " +
                "#[inline] fn seven<T: shapes::Sides + Copy>(shape: T) -> u8 where T: Clone { 7 }",
            expand(places, "declare", "shapes::Sides, Copy, inline, Wrapper<u8>, { 7 }"),
        )
        assertSameTokens(
            "struct Pinned(pin u8); fn counted() -> usize { fn inner() -> Option<&'static Count<{ 3 }>> { None } 8 }",
            expand(places, "declare_more", "u8, { 3 }"),
        )
        // A path with arguments is called with a `::` before them, and a path names a macro.
        assertSameTokens("{ Wrapper::<u8>(5) }", expand(places, "wrapped", "Wrapper<u8>, nothing"))
        assertEquals("3u32 as (u8) < 4", expand(places, "is_small", "3u32, u8"))
        assertSameTokens("match -2i8 { shapes::LOW..=-1 => true, _ => false }", expand(places, "is_between", "-2i8, shapes::LOW, -1"))
        assertEquals("Count::<{ 1 + 2 }>::get()", expand(places, "count", "{ 1 + 2 }"))
        // An `if` is a statement by itself, so the parentheses after it are the block's value and no call.
        assertSameTokens("{ if true {} (6u8) }", expand(places, "after_statement", "if true {}"))
        // The tokens `>>=`, `&&` and `0.0` are written as they came.
        assertEquals(
            "{\n    let it: Wrapper<Wrapper<u8>>= Wrapper(Wrapper(3));\n    **&&it.0.0\n}",
            expand(places, "same", "let it: Wrapper<Wrapper<u8>>= Wrapper(Wrapper(3)); **&&it.0.0"),
        )
    }

    /** `tests/language/errors/macros.rt`, with the errors of its `macros.stderr`. */
    private val errors = mapOf(
        "endless" to "{ () => { endless!() }; }",
        "same" to "{ (§(§token:tt)*) => { §(§token)* }; }",
        "fits" to "{ (§value:expr, §pattern:pat) => { match §value { §pattern => true, _ => false } }; }",
        "equals" to "{ (§value:expr, §constant:path) => { fits!(§value, §constant) }; }",
        "applies" to "{ (§function:ident, §argument:expr) => { §function §argument }; }",
        "returns" to "{ (§type:ty) => { fits!(return §type, _) }; }",
        "discards" to "{ (§(§token:tt)*) => {}; }",
        "joins" to "{ (§(§dollar:tt)*) => { discards!(§(§dollar)* crate); }; }",
        "type_or_tokens" to "{ (§type:ty) => { 0 }; (§(§other:tt)*) => { 1 }; }",
        "statement_or_tokens" to "{ (§statement:stmt) => { 0 }; (§(§other:tt)*) => { 1 }; }",
        "builds" to "{ (§name:path) => { statement_or_tokens!(§name { x: 1 }) }; }",
    )

    @Test
    fun `the compiler's errors are the engine's`() {
        // "macros here nest more deeply, or take more rounds to expand, than `--max-macro-depth` allows"
        assertEquals("REACHED_DEPTH_LIMIT", error(errors, "endless", ""))
        // "no rule of the macro matches these arguments": a `return` takes no type for its operand.
        assertEquals("NO_RULE_MATCHES", error(errors, "returns", "x"))
        // "a macro can't handle these tokens yet": a `$crate` isn't put together.
        assertEquals("UNSUPPORTED_INPUT", error(errors, "joins", "§"))
        // The same: the compiler's parser reads `Option<u8>(x)` as it does `Fn<l>(x)`.
        assertEquals("UNSUPPORTED_INPUT", error(errors, "type_or_tokens", "Option<u8>(x)"))
        // The same: a path that was passed on would be a struct's name before a `{`.
        assertEquals("UNSUPPORTED_INPUT", error(errors, "builds", "a::B"))
        // These two expand, and it is the names in them that are wrong.
        assertSameTokens("match 1u8 { MISSPELLED => true, _ => false }", expand(errors, "equals", "1u8, MISSPELLED"))
        assertEquals("if always { 1 } else { 0 }", expand(errors, "same", "if always { 1 } else { 0 }"))
        // The compiler reports "this macro's arguments or its expansion have a syntax error" for this one, when
        // it parses what the macro wrote. The engine writes it, and the text has that error for a parser to find.
        assertEquals("a_variable_may_have_such_a_name 1 < 2", expand(errors, "applies", "a_variable_may_have_such_a_name, 1 < 2"))
    }
}
