package com.anthropic.rattle.ide.rattle.parser

import com.anthropic.rattle.ide.rattle.parser.RattleFragmentKind.*
import com.anthropic.rattle.ide.rattle.psi.*

/** Where the fragments of macros end, and texts parsed as one kind of thing. */
class RattleFragmentTest : RattleSyntaxTestCase() {
    /** The text of the fragment of [kind] at the start of [text], or null when none starts there. */
    private fun fragment(kind: RattleFragmentKind, text: String, offset: Int = 0): String? {
        val end = RattleFragments.fragmentEnd(text, offset, kind)
        return if (end < 0) null else text.substring(offset, end)
    }

    fun testExpressions() {
        assertEquals("a + b * c", fragment(EXPR, "a + b * c, d"))
        assertEquals("f(x, y).g::<T>()?", fragment(EXPR, "f(x, y).g::<T>()? ; rest"))
        assertEquals("S { a: 1 }", fragment(EXPR, "S { a: 1 } => 2"))
        assertEquals("if a { b } else { c }", fragment(EXPR, "if a { b } else { c } d"))
        assertEquals("|x| x + 1", fragment(EXPR, "|x| x + 1, y"))
        assertEquals("a", fragment(EXPR, "a b"))
        assertEquals("x >> 2 >= y", fragment(EXPR, "x >> 2 >= y)"))
        assertNull(fragment(EXPR, ", a"))
        assertNull(fragment(EXPR, ""))
        // a fragment with a syntax error is no fragment
        assertNull(fragment(EXPR, "f(a, "))
        assertNull(fragment(EXPR, "a + "))
    }

    fun testTypesPatternsAndPaths() {
        assertEquals("Vec<Vec<u8>>", fragment(TYPE, "Vec<Vec<u8>>, b"))
        assertEquals("&'a mut [T; 4]", fragment(TYPE, "&'a mut [T; 4] = x"))
        assertEquals("dyn Fn(A) -> B + Send", fragment(TYPE, "dyn Fn(A) -> B + Send> x"))
        assertNull(fragment(TYPE, "= u8"))

        assertEquals("Some(x) | None", fragment(PAT, "Some(x) | None => 1"))
        assertEquals("Some(x)", fragment(PAT_NO_TOP_ALT, "Some(x) | None => 1"))
        assertEquals("Point { x, .. }", fragment(PAT, "Point { x, .. } = p"))
        assertEquals("0..=9", fragment(PAT, "0..=9 if a"))
        assertNull(fragment(PAT, "=> 1"))

        assertEquals("a::b::C<T>", fragment(PATH, "a::b::C<T>::{d}"))
        assertEquals("<T as Trait>::Item", fragment(PATH, "<T as Trait>::Item + 1"))
        assertNull(fragment(PATH, "1 + 2"))
    }

    fun testItemsStatementsAndBlocks() {
        assertEquals("#[a] pub fn f() {}", fragment(ITEM, "#[a] pub fn f() {} fn g() {}"))
        assertEquals("struct S;", fragment(ITEM, "struct S; rest"))
        assertEquals("m! { a }", fragment(ITEM, "m! { a } fn g() {}"))
        assertNull(fragment(ITEM, "let x = 1;"))
        assertEquals("fn f() {} struct S;", fragment(ITEMS, "fn f() {} struct S;"))
        assertEquals("", fragment(ITEMS, ""))

        // a statement leaves its `;` to the rule around it
        assertEquals("let x: u8 = 1", fragment(STMT, "let x: u8 = 1; y"))
        assertEquals("let Some(x) = y else { return }", fragment(STMT, "let Some(x) = y else { return }; z"))
        assertEquals("f(a)", fragment(STMT, "f(a); g()"))
        assertEquals("if a { }", fragment(STMT, "if a { } b"))
        assertEquals("fn f() {}", fragment(STMT, "fn f() {} b"))
        assertNull(fragment(STMT, "; a"))
        assertEquals("let x = 1; f(x); x", fragment(STMTS, "let x = 1; f(x); x }"))

        assertEquals("{ a; b }", fragment(BLOCK, "{ a; b } c"))
        assertNull(fragment(BLOCK, "a"))
        assertEquals("match a { _ => 1 }", fragment(BLOCK_LIKE, "match a { _ => 1 } + 2"))
        assertEquals("unsafe { a }", fragment(BLOCK_LIKE, "unsafe { a }.b"))
        assertNull(fragment(BLOCK_LIKE, "a + b"))
    }

    fun testSmallFragments() {
        assertEquals("derive(Clone, Copy)", fragment(META, "derive(Clone, Copy)] struct"))
        assertEquals("doc = \"text\"", fragment(META, "doc = \"text\"]"))
        assertEquals("clippy::all", fragment(META, "clippy::all]"))
        assertEquals("unsafe(no_mangle)", fragment(META, "unsafe(no_mangle)]"))

        assertEquals("pub(crate)", fragment(VIS, "pub(crate) fn f()"))
        assertEquals("pub", fragment(VIS, "pub (u8, u8)"))
        assertEquals("", fragment(VIS, "fn f()"))

        assertEquals("-1", fragment(LITERAL, "-1 + 2"))
        assertEquals("\"text\"", fragment(LITERAL, "\"text\", a"))
        assertEquals("true", fragment(LITERAL, "true"))
        assertNull(fragment(LITERAL, "a"))
        assertNull(fragment(LITERAL, "- a"))

        assertEquals("'a", fragment(LIFETIME, "'a, T"))
        assertNull(fragment(LIFETIME, "'c'"))

        assertEquals("name", fragment(IDENT, "name: u8"))
        assertEquals("fn", fragment(IDENT, "fn f"))
        assertEquals("self", fragment(IDENT, "self.x"))
        assertNull(fragment(IDENT, "_ = 1"))
        assertNull(fragment(IDENT, "1"))

        assertEquals("(a [b] {c})", fragment(TT, "(a [b] {c}) d"))
        assertEquals("a", fragment(TT, "a b"))
        assertEquals(">", fragment(TT, ">> b")) // the lexer gives `>>` as two tokens
        assertEquals("$", fragment(TT, "\$x"))
        assertNull(fragment(TT, ") a"))
        assertNull(fragment(TT, "(a"))
    }

    fun testASessionProbesOneTextManyTimes() {
        val text = "  a + b, /* note */ Vec<u8> ; let x = 1 ; pub fn"
        val session = RattleFragments.Session(text)
        fun probe(kind: RattleFragmentKind, start: String): String? {
            val offset = text.indexOf(start)
            val end = session.fragmentEnd(offset, kind)
            return if (end < 0) null else text.substring(offset, end)
        }
        repeat(3) {
            assertEquals("a + b", probe(EXPR, "a + b"))
            assertEquals("b", probe(EXPR, "b,"))
            assertEquals("Vec<u8>", probe(TYPE, "Vec"))
            assertEquals("u8", probe(TYPE, "u8"))
            assertEquals("let x = 1", probe(STMT, "let"))
            assertEquals("pub", probe(VIS, "pub"))
            assertNull(probe(ITEM, "pub fn"))
            assertNull(probe(EXPR, ", /*"))
        }
        // spaces and comments before the fragment are passed over; those after it are not part of it
        assertEquals(7, session.fragmentEnd(0, EXPR))
        assertEquals(text.indexOf(" ;"), session.fragmentEnd(text.indexOf(" /* note"), TYPE))
        // an offset inside a token starts nothing
        assertEquals(-1, session.fragmentEnd(text.indexOf("ec<u8>"), TYPE))
        assertEquals(-1, session.fragmentEnd(text.length, EXPR))
        assertEquals(text.length, session.fragmentEnd(text.length, VIS))
    }

    fun testAFragmentHasTheNodesItHasInAFile() {
        val builder = com.intellij.lang.PsiBuilderFactory.getInstance()
            .createBuilder(RattleParserDefinition(), com.anthropic.rattle.ide.rattle.lexer.RattleLexer(), "a.b(c) + 1 rest")
        val root = builder.mark()
        assertTrue(RattleParser.parseFragment(builder, EXPR))
        assertEquals("rest", builder.tokenText)
        while (!builder.eof()) builder.advanceLexer()
        root.done(RattleElementTypes.FILE)
        val expression = builder.treeBuilt.firstChildNode
        assertEquals(RattleElementTypes.BINARY_EXPR, expression.elementType)
        assertEquals(RattleElementTypes.METHOD_CALL_EXPR, expression.firstChildNode.elementType)
    }
}
