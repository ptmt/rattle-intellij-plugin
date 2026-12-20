package com.anthropic.rattle.ide.rattle.macros

import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.m
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MacroTokensTest {
    private fun kinds(text: String): List<MacroTokenKind> {
        val tokens = MacroLexer.lex(text.m)
        return (0 until tokens.size).map { tokens.kind(it) }
    }

    private fun spellings(text: String): List<String> {
        val tokens = MacroLexer.lex(text.m)
        return (0 until tokens.size).map { tokens.spelling(it).toString() }
    }

    @Test
    fun `punctuation is glued as the compiler glues it`() {
        assertEquals(listOf("a", ">>=", "b", ">>", "c", "&&", "d", "..=", "e", "::", "<", "f", ">"), spellings("a>>=b>>c&&d..=e::<f>"))
        assertEquals(listOf(">", ">"), spellings("> >"))
        assertEquals(listOf("<<=", "=>", "->", "!=", "==", "||", "|=", "^="), spellings("<<= => -> != == || |= ^="))
        assertEquals(
            listOf(MacroTokenKind.SHR, MacroTokenKind.AND_AND, MacroTokenKind.DOT_DOT_EQ, MacroTokenKind.FAT_ARROW),
            kinds(">> && ..= =>"),
        )
    }

    @Test
    fun `words are names, keywords, and reserved words`() {
        assertEquals(
            listOf(
                MacroTokenKind.IDENTIFIER, MacroTokenKind.FN, MacroTokenKind.SELF_VALUE, MacroTokenKind.SELF_TYPE,
                MacroTokenKind.UNDERSCORE, MacroTokenKind.RESERVED, MacroTokenKind.REQUIRES, MacroTokenKind.TRUE,
            ),
            kinds("name fn self Self _ yield requires true"),
        )
    }

    @Test
    fun `a keyword after r# is one name`() {
        assertEquals(listOf("r#match", "+", "r", "#", "name"), spellings("r#match + r#name"))
        assertEquals(MacroTokenKind.IDENTIFIER, kinds("r#match")[0])
    }

    @Test
    fun `a number takes its point, its exponent and its suffix`() {
        assertEquals(listOf("(", "1.", ")"), spellings("(1.)"))
        assertEquals(listOf("1", "..", "2"), spellings("1..2"))
        assertEquals(listOf("1", ".", "max", "(", "2", ")"), spellings("1.max(2)"))
        assertEquals(listOf("1.5e-3f32", "0x1F_u8", "x", ".", "0.1"), spellings("1.5e-3f32 0x1F_u8 x.0.1"))
    }

    @Test
    fun `strings, characters and lifetimes are one token each`() {
        assertEquals(
            listOf(MacroTokenKind.QUOTED, MacroTokenKind.QUOTED, MacroTokenKind.QUOTED, MacroTokenKind.LIFETIME, MacroTokenKind.QUOTED),
            kinds("\"a b\" r#\"c \"d\" \"# b'x' 'label '\\n'"),
        )
    }

    @Test
    fun `a dollar is a token of its own`() {
        assertEquals(listOf("§", "x", ":", "expr", "§", "(", ")", "*"), spellings("§x:expr §()*").map { it.replace('$', '§') })
        assertEquals(MacroTokenKind.DOLLAR, kinds("§")[0])
    }

    @Test
    fun `comments are no tokens and part tokens`() {
        val tokens = MacroLexer.lex("a/* b */+ // c\n -d")
        assertEquals(listOf("a", "+", "-", "d"), (0 until tokens.size).map { tokens.spelling(it).toString() })
        assertFalse(tokens.isJoint(0))
        assertFalse(tokens.isJoint(1))
        assertTrue(tokens.isJoint(2))
        // The last token counts as joint, as in the compiler.
        assertTrue(tokens.isJoint(3))
    }

    @Test
    fun `a bracket knows where its tree ends`() {
        val tokens = MacroLexer.lex("f(a, [b]) { c }")
        assertEquals(2, tokens.after(0) - 0 + 1)
        assertEquals(8, tokens.after(1))
        assertEquals(7, tokens.after(4))
        assertEquals(11, tokens.after(8))
        assertEquals(9, tokens.treeEnd(1))
    }

    @Test
    fun `brackets that don't match are an error with its place`() {
        for ((text, offset) in listOf("(a]" to 2, "a)" to 1, "f(a" to 1, "{ ( }" to 4)) {
            val result = TokenTree.read(text)
            assertTrue(text, result is TokenTree.ReadResult.Failed)
            result as TokenTree.ReadResult.Failed
            assertEquals(ExpansionError.UNBALANCED_BRACKETS, result.error)
            assertEquals(text, offset, result.offset)
        }
    }

    @Test
    fun `the arrow of a view and three dots are pairs`() {
        val tokens = MacroLexer.lex("a <-b ... c < -d")
        assertTrue(tokens.startsPair(1))
        assertEquals(3, tokens.after(1))
        assertTrue(tokens.startsPair(4))
        assertTrue(tokens.endsPair(5))
        assertFalse(tokens.startsPair(7))
    }

    @Test
    fun `token trees nest and keep their offsets`() {
        val result = TokenTree.read("a(b [c]) d") as TokenTree.ReadResult.Trees
        assertEquals(3, result.trees.size)
        val group = result.trees[1] as TokenTree.Group
        assertEquals(Delimiter.PARENTHESIS, group.delimiter)
        assertEquals(1, group.startOffset)
        assertEquals(8, group.endOffset)
        val inner = group.children[1] as TokenTree.Group
        assertEquals(Delimiter.BRACKET, inner.delimiter)
        val leaf = inner.children[0] as TokenTree.Leaf
        assertEquals("c", leaf.text.toString())
        assertEquals(5, leaf.startOffset)
        assertEquals(6, leaf.endOffset)
        assertEquals("a (b [c]) d", result.trees.joinToString(" "))
    }

    @Test
    fun `fragments are invisible brackets`() {
        val text = "x + (a * b) - y"
        val fragments = FragmentRanges.of(listOf(Triple(4, 11, FragmentKind.EXPR), Triple(0, 1, FragmentKind.EXPR)))
        val tokens = MacroLexer.lex(text, fragments = fragments)
        assertEquals("⟨ x ⟩ + ⟨ ( a * b ) ⟩ - y", tokens.toString())
        assertEquals(FragmentKind.EXPR, tokens.fragmentKind(0))
        assertEquals(3, tokens.after(0))
        assertEquals(11, tokens.after(4))
        // A closing bracket is never joint, and an opening one always is.
        assertTrue(tokens.isJoint(4))
        assertFalse(tokens.isJoint(10))
        val trees = (TokenTree.read(text, fragments) as TokenTree.ReadResult.Trees).trees
        assertEquals(Delimiter.FRAGMENT, (trees[2] as TokenTree.Group).delimiter)
        assertEquals(FragmentKind.EXPR, (trees[2] as TokenTree.Group).fragmentKind)
    }

    @Test
    fun `fragment ranges are sliced for a call's arguments`() {
        val fragments = FragmentRanges.of(listOf(Triple(10, 14, FragmentKind.TY), Triple(2, 20, FragmentKind.EXPR), Triple(30, 31, FragmentKind.PAT)))
        assertEquals("expr@2..20, ty@10..14, pat@30..31", fragments.toString())
        assertEquals("ty@2..6", fragments.slice(8, 18).toString())
        assertTrue(fragments.slice(11, 13).isEmpty())
    }

    @Test
    fun `the antt text of a clause is only its braces`() {
        val text = "fn f(count: u8) -> u8 requires { count < §limit -- a } here\n } ensures tight { result ≡ \"}\" } { count }".m
        val tokens = MacroLexer.lex(text, findAntt = true)
        val spellings = (0 until tokens.size).map { tokens.spelling(it).toString() }
        assertEquals(
            listOf("fn", "f", "(", "count", ":", "u8", ")", "->", "u8", "requires", "{", "}", "ensures", "tight", "{", "}", "{", "count", "}"),
            spellings,
        )
        assertTrue(tokens.opensAntt(10))
        assertTrue(tokens.opensAntt(14))
        assertFalse(tokens.opensAntt(16))
        assertEquals("{ count < \$limit -- a } here\n }", text.substring(tokens.start(10), tokens.end(11)))
    }

    @Test
    fun `antt text is found after a ghost, a prove and a clause's word`() {
        fun antt(text: String): List<String> {
            val source = text.m
            val tokens = MacroLexer.lex(source, findAntt = true)
            return (0 until tokens.size).filter { tokens.opensAntt(it) }.map { source.substring(tokens.start(it), tokens.end(it + 1)) }
        }
        assertEquals(listOf("{ λ it. it ≡ 0 }"), antt("impl A { ghost is_default = { λ it. it ≡ 0 }; fn f() { g() } }"))
        assertEquals(listOf("{ ℕ }", "{ 1 }"), antt("ghost size: { ℕ } = { 1 };"))
        assertEquals(listOf("{ a ≡ b }"), antt("fn f() { prove! { a ≡ b }; { 1 } }"))
        assertEquals(listOf("{ x }"), antt("fn f() spec { x } { spec { y } }"))
        assertEquals(listOf("{ low ≤ high }"), antt("struct S { low: u8, ghost in_order: { low ≤ high }, high: u8 }"))
        // A variable that is named like a clause's word starts none.
        assertEquals(emptyList<String>(), antt("(§ghost:ident) => { §ghost { 1 } }"))
    }

    @Test
    fun `a token is found by its offset`() {
        val tokens = MacroLexer.lex("ab + cd")
        assertEquals(0, tokens.indexAt(0))
        assertEquals(1, tokens.indexAt(1))
        assertEquals(1, tokens.indexAt(3))
        assertEquals(2, tokens.indexAt(5))
        assertEquals(3, tokens.indexAt(7))
        assertEquals(MacroTokenKind.END, tokens.kind(3))
        assertNull(tokens.fragmentKind(0))
    }
}
