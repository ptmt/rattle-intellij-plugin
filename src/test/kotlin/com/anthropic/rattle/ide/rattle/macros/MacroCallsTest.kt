package com.anthropic.rattle.ide.rattle.macros

import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.assertSameTokens
import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.define
import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.m
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Finding calls in a text, expanding what they write, and plugging in another grammar. */
class MacroCallsTest {
    @Test
    fun `calls and definitions are found by their tokens`() {
        val text = """
            macro_rules! double { (§x:expr) => { inner!(§x) * 2 } }
            fn f() -> u8 {
                let a = vec![1, double!(2)];
                if !(a.is_empty()) && a != b { crate::log::note! { "x" }; }
                ::std::assert!(a.len() == 2);
                prove! { a ≡ a };
                self::m!()
            }
        """.trimIndent().m
        val sites = MacroCalls.find(text)
        assertEquals(listOf("macro_rules! double", "vec!", "crate::log::note!", "::std::assert!", "self::m!"), sites.map { it.toString() })
        val definition = sites[0]
        assertTrue(definition.isDefinition)
        assertEquals("double", definition.definedName)
        assertEquals("{ (\$x:expr) => { inner!(\$x) * 2 } }", text.substring(definition.rulesStart, definition.end))
        // A call in another call's arguments is that macro's tokens.
        val vec = sites[1]
        assertEquals("1, double!(2)", text.substring(vec.argumentsStart, vec.argumentsEnd))
        assertEquals(Delimiter.BRACKET, vec.delimiter)
        assertEquals("vec![1, double!(2)]", text.substring(vec.pathStart, vec.end))
        assertEquals(Delimiter.BRACE, sites[2].delimiter)
        assertFalse(vec.isDefinition)
        assertNull(vec.definedName)
        assertTrue(MacroCalls.find("a ! b; x != y; !(z)").isEmpty())
        assertTrue(MacroCalls.find("f(a").isEmpty())
    }

    @Test
    fun `the calls that a macro writes are expanded in turn`() {
        val macros = mapOf(
            "outer" to "{ (§a:expr) => { middle!(§a, 1) + middle!(2, §a) } }",
            "middle" to "{ (§x:expr, §y:expr) => { inner!(§x) - §y } }",
            "inner" to "{ (§z:expr) => { §z * 3 } }",
        )
        assertEquals("(((p + q) * 3) - 1) + ((2 * 3) - (p + q))", MacroTestSupport.textOfAll(macros, "outer", "p + q"))
    }

    @Test
    fun `a call among statements writes statements, and any other an expression`() {
        val macros = mapOf(
            "all" to "{ () => { fn f() -> u8 { declare!(a); declare! { b } let c = sum!(a, b); sum!(c, 1) } } }",
            "declare" to "{ (§n:ident) => { let §n = 1; } }",
            "sum" to "{ (§x:expr, §y:expr) => { §x + §y; } }",
        )
        assertSameTokens("fn f() -> u8 { let a = 1; let b = 1; let c = a + b; c + 1 }", MacroTestSupport.textOfAll(macros, "all", ""))
    }

    @Test
    fun `a call that fails stays, and the caller hears of it`() {
        val macros = mapOf(
            "outer" to "{ () => { known!(1) + unknown!(2) + broken!(3) } }",
            "known" to "{ (§x:expr) => { §x } }",
            "broken" to "{ (a) => { 0 } }",
        )
        val failures = ArrayList<String>()
        val result = MacroTestSupport.expandAll(macros, "outer", "", failures = failures) as ExpansionResult.Expanded
        assertEquals("1 + unknown!(2) + broken!(3)", result.text)
        assertEquals(listOf("broken: NO_RULE_MATCHES"), failures)
    }

    @Test
    fun `a macro of another crate has its own dollar crate`() {
        val outer = define("{ () => { §crate::local() + §crate::helper!() } }")
        val helper = define("{ () => { §crate::theirs() } }")
        val result = MacroTestSupport.expander.expandFully(outer, "", ExpansionContext(crateReplacement = "crate")) { path ->
            if (path == "crate::helper") ResolvedMacro(helper, "::other") else null
        }
        assertEquals("crate::local() + ::other::theirs()", result.toString())
    }

    @Test
    fun `an expansion that grows without end is too large`() {
        val macros = mapOf("grow" to "{ (§(§t:tt)*) => { grow!(§(§t)* §(§t)*) grow!(§(§t)* §(§t)*) } }")
        val limits = ExpansionLimits(maxExpandedLength = 10_000)
        val result = MacroTestSupport.expandAll(macros, "grow", "a b c d", ExpansionContext(limits = limits))
        assertEquals(ExpansionError.TOO_LARGE, (result as ExpansionResult.Failed).error)
    }

    /** A grammar that knows one thing: an expression is a run of words. */
    private class WordsParser : FragmentParser {
        val opened = ArrayList<String>()

        override fun open(text: CharSequence): FragmentParser.Session {
            opened.add(text.toString())
            return FragmentParser.Session { kind, offset ->
                if (kind != FragmentKind.EXPR) return@Session FragmentParser.NO_FRAGMENT
                var end = offset
                while (end < text.length && (text[end].isLetter() || text[end] == ' ')) end++
                while (end > offset && text[end - 1] == ' ') end--
                if (end == offset) FragmentParser.NO_FRAGMENT else end
            }
        }
    }

    @Test
    fun `another grammar can be plugged in`() {
        val words = WordsParser()
        val expander = MacroExpander(words)
        val rules = define("{ (§a:expr, §b:expr; §i:ident §t:tt) => { [§a] [§b] §i §t } }")
        val result = expander.expand(rules, "one two, three; x (y)")
        assertEquals("[one two] [three] x (y)", result.toString())
        // One session serves the whole call.
        assertEquals(listOf("one two, three; x (y)"), words.opened)
        // The engine still takes names, token trees, literals and lifetimes itself.
        assertEquals("[1] [2] x y", expander.expand(rules, "1, 2; x y").toString())
        assertEquals("NO_RULE_MATCHES at 0: no rule of the macro matches these arguments", expander.expand(rules, "1 + 1, 2; x y").toString())
    }
}
