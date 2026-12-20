package com.anthropic.rattle.ide.rattle.macros

import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.assertSameTokens
import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.m
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The compiler's own tests of its expander, `rattle/compiler/syntax/expand/tests/src/nesting.rt`, with the
 * same rules and arguments. There every path names the one macro `m`, and the expansion is printed with a
 * `|` for each bracket of a fragment. Here a fragment has parentheses or nothing.
 */
class CompilerExpanderTest {
    /** What `m!` writes, with the calls of `m!` in that expanded too. */
    private fun expand(rules: String, arguments: String): ExpansionResult = MacroTestSupport.expandAll(mapOf("m" to rules), "m", arguments)

    private fun text(rules: String, arguments: String): String = when (val result = expand(rules, arguments)) {
        is ExpansionResult.Expanded -> result.text
        is ExpansionResult.Failed -> throw AssertionError(result.toString())
    }

    private fun error(rules: String, arguments: String): ExpansionError? = (expand(rules, arguments) as? ExpansionResult.Failed)?.error

    private fun nested(open: String, inner: String, close: String, depth: Int): String = open.repeat(depth) + inner + close.repeat(depth)

    @Test
    fun `a matcher nests deeply`() {
        val depth = 100_000
        val matcher = nested("§( a ", "§name:ident", " )?", depth)
        val rules = "{ ($matcher) => { struct S; } }"
        assertEquals("struct S;", text(rules, "a ".repeat(depth) + " b"))
    }

    @Test
    fun `a built-in macro finds a deep value`() {
        val depth = 100_000
        val matcher = nested("§( a ", "§name:ident", " )?", depth)
        val rules = "{ (start §(§t:tt)*) => { type T = [u8; { m!(§(§t)*); }]; }; ($matcher) => { builtin # stringify fmt } }"
        assertSameTokens("type T = [u8; { \"b\"; }];", text(rules, "start " + "a ".repeat(depth) + " b"))
    }

    @Test
    fun `a body nests deeply`() {
        // A repetition costs a step per token in it, so the limit on steps allows little more than this.
        val depth = 1_000
        val matcher = nested("§( a ", "§(§name:ident),*", " )?", depth)
        val body = nested("§( ", "§(struct §name);*", " )?", depth)
        val rules = "{ ($matcher) => { $body; } }"
        assertSameTokens("struct B; struct C;", text(rules, "a ".repeat(depth) + " B, C"))
    }

    @Test
    fun `calls nest up to the limit`() {
        val rules = "{ () => {}; (a §(§rest:tt)*) => { struct A; m! { §(§rest)* } struct B; } }"
        val depth = ExpansionLimits.DEFAULT.maxDepth - 1
        assertSameTokens(nested("struct A; ", "", "struct B; ", depth), text(rules, "a ".repeat(depth)))
        assertEquals(ExpansionError.REACHED_DEPTH_LIMIT, error(rules, "a ".repeat(depth + 1)))
    }

    @Test
    fun `a bound in parentheses picks no other rule`() {
        val rules = "{ (§t:ty) => { struct Type; }; (§(§rest:tt)*) => { struct Other; } }"
        for (arguments in listOf("dyn (A)", "impl (A)", "dyn A + (B)", "my_dyn(A)")) assertEquals("struct Type;", text(rules, arguments))
        assertEquals("struct Other;", text(rules, "[A] (B)"))
    }

    @Test
    fun `nothing runs on after a statement`() {
        val rules = "{ (§s:stmt, §t:tt) => { fn f() { §s §t } } }"
        for (arguments in listOf("let a = b, (c)", "b, (c)")) assertEquals(ExpansionError.UNSUPPORTED_INPUT, error(rules, arguments))
        // The compiler also refuses `union U { a: u8 }, a`, when it parses what the macro wrote.
        for (arguments in listOf(";, a", "m! {} + 1, a")) assertTrue(arguments, expand(rules, arguments) is ExpansionResult.Failed)
        assertSameTokens("fn f() { let a = b ; }", text(rules, "let a = b, ;"))
        assertSameTokens("fn f() { struct A {} (c) }", text(rules, "struct A {}, (c)"))
    }

    @Test
    fun `repetitions follow their own variables`() {
        val rules = "{ (§(§m:ident [§(§a:ident)*] [§(§b:ident)*])*) => { §(mod §m { §(type §a = (§m, §b);)* })* } }"
        assertSameTokens("mod x { type A = (x, C); type B = (x, D); } mod y { }", text(rules, "x [A B] [C D] y [] []"))
        assertEquals(ExpansionError.MISMATCHED_REPETITION, error(rules, "x [A] [C] y [A] []"))
    }

    @Test
    fun `a macro writes calls in any position`() {
        val rules = "{ (start §p:path) => { a::m!(item); const A: m<u8>!(A) = { let m![A] = (m!(A)); §p! { A } }; }; " +
            "(item) => { struct S; }; (§a:ident) => { §a } }"
        // The compiler also expands the call with arguments in its path, which is a type's. Only a parser finds that one.
        assertSameTokens("struct S; const A: m<u8>!(A) = { let A = (A); A };", text(rules, "start m"))
    }

    @Test
    fun `a comment in a claim hides no item`() {
        val rules = "{ () => { prove! {\n -- {{\n } } } #![total] m! { () => { prove! {\n -- }}\n } } }"
        assertEquals(ExpansionError.UNBALANCED_BRACKETS, (MacroDefinition.parse(rules) as MacroDefinition.ParseResult.Malformed).error)
    }

    @Test
    fun `a variable named prove starts no claim`() {
        val rules = "{ (§prove:ident) => { §prove! { 1 } }; (1) => { struct One; } }"
        assertEquals("struct One;", text(rules, "m"))
    }
}
