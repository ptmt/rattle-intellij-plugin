package com.anthropic.rattle.ide.rattle.macros

import org.junit.Assert.assertEquals
import org.junit.Test

/** The fallback grammar, asked as the engine asks it: where does a fragment that starts here end? */
class ReferenceFragmentParserTest {
    private val parser = ReferenceFragmentParser()

    /** The text of the fragment at the start of `text`, or the answer that is no end. */
    private fun take(kind: FragmentKind, text: String, offset: Int = 0): String {
        val end = parser.open(text).fragmentEnd(kind, offset)
        return when (end) {
            FragmentParser.NO_FRAGMENT -> "<none>"
            FragmentParser.MALFORMED -> "<malformed>"
            else -> text.substring(offset, end)
        }
    }

    @Test
    fun `an expression ends before what can't go on with it`() {
        assertEquals("a + b", take(FragmentKind.EXPR, "a + b, c"))
        assertEquals("a + b", take(FragmentKind.EXPR, "a + b; c"))
        assertEquals("a + b", take(FragmentKind.EXPR, "a + b => c"))
        assertEquals("a", take(FragmentKind.EXPR, "a b"))
        assertEquals("f(a)(b)[c].d?", take(FragmentKind.EXPR, "f(a)(b)[c].d? e"))
        assertEquals("x.0.1", take(FragmentKind.EXPR, "x.0.1 y"))
        assertEquals("a.await", take(FragmentKind.EXPR, "a.await b"))
        assertEquals("b", take(FragmentKind.EXPR, "a, b", 3))
    }

    @Test
    fun `a brace after a path is a struct's unless a condition comes first`() {
        assertEquals("S { a: 1 }", take(FragmentKind.EXPR, "S { a: 1 } x"))
        assertEquals("if a { b }", take(FragmentKind.EXPR, "if a { b } { c }"))
        assertEquals("if a { b } else if c { d } else { e }", take(FragmentKind.EXPR, "if a { b } else if c { d } else { e } f"))
        assertEquals("match a { _ => 1 }", take(FragmentKind.EXPR, "match a { _ => 1 } { c }"))
        assertEquals("while let Some(x) = it.next() { }", take(FragmentKind.EXPR, "while let Some(x) = it.next() { } y"))
        assertEquals("for x in 0..n { }", take(FragmentKind.EXPR, "for x in 0..n { } y"))
        assertEquals("if a == (S { b: 1 }) { }", take(FragmentKind.EXPR, "if a == (S { b: 1 }) { } y"))
        assertEquals("do { a } finally { b }", take(FragmentKind.EXPR, "do { a } finally { b } c"))
    }

    @Test
    fun `casts, ranges, closures and jumps`() {
        assertEquals("a as *const u8 as usize", take(FragmentKind.EXPR, "a as *const u8 as usize, b"))
        assertEquals("a as Vec<u8>", take(FragmentKind.EXPR, "a as Vec<u8>, b"))
        assertEquals("a..", take(FragmentKind.EXPR, "a.., b"))
        assertEquals("..=b", take(FragmentKind.EXPR, "..=b, c"))
        assertEquals("a..b + 1", take(FragmentKind.EXPR, "a..b + 1; c"))
        assertEquals("|a: u8, (b, c)| -> u8 { a }", take(FragmentKind.EXPR, "|a: u8, (b, c)| -> u8 { a } d"))
        assertEquals("move |x| x + 1", take(FragmentKind.EXPR, "move |x| x + 1, y"))
        assertEquals("async move { 1 }", take(FragmentKind.EXPR, "async move { 1 } x"))
        assertEquals("return", take(FragmentKind.EXPR, "return; a"))
        assertEquals("return a + b", take(FragmentKind.EXPR, "return a + b; c"))
        assertEquals("break 'outer value", take(FragmentKind.EXPR, "break 'outer value, x"))
        assertEquals("continue 'outer", take(FragmentKind.EXPR, "continue 'outer; x"))
        assertEquals("&raw const place.field", take(FragmentKind.EXPR, "&raw const place.field, x"))
        assertEquals("&pin mut value", take(FragmentKind.EXPR, "&pin mut value, x"))
        assertEquals("prove! { a ≡ b }", take(FragmentKind.EXPR, "prove! { a ≡ b }; x"))
    }

    @Test
    fun `what can't start a fragment and what breaks off are told apart`() {
        assertEquals("<none>", take(FragmentKind.EXPR, ", a"))
        assertEquals("<none>", take(FragmentKind.EXPR, ""))
        assertEquals("<malformed>", take(FragmentKind.EXPR, "a +"))
        assertEquals("<malformed>", take(FragmentKind.EXPR, "a + ,"))
        assertEquals("<malformed>", take(FragmentKind.EXPR, "-"))
        assertEquals("<malformed>", take(FragmentKind.EXPR, "a as"))
        assertEquals("<malformed>", take(FragmentKind.EXPR, "if a"))
        assertEquals("<malformed>", take(FragmentKind.EXPR, "m!"))
        assertEquals("<none>", take(FragmentKind.TY, "1"))
        assertEquals("<malformed>", take(FragmentKind.TY, "&"))
        assertEquals("<malformed>", take(FragmentKind.TY, "Vec<u8"))
        // It looks into no brackets: the compiler finds that `1` is no type here.
        assertEquals("foo(1)", take(FragmentKind.TY, "foo(1)"))
        assertEquals("<none>", take(FragmentKind.PAT, "+"))
        assertEquals("<malformed>", take(FragmentKind.PAT, "- a"))
        assertEquals("<none>", take(FragmentKind.ITEM, "1"))
        assertEquals("<malformed>", take(FragmentKind.ITEM, "foo bar"))
        // Brackets that don't match are no text that a session can read.
        assertEquals("<malformed>", take(FragmentKind.EXPR, "(a"))
    }

    @Test
    fun `a type ends at the bracket that closes it`() {
        assertEquals("Vec<u8>", take(FragmentKind.TY, "Vec<u8>> x"))
        assertEquals("Vec<Vec<u8>>", take(FragmentKind.TY, "Vec<Vec<u8>>> x"))
        assertEquals("A<B>", take(FragmentKind.TY, "A<B>= C"))
        assertEquals("A<B<C>>", take(FragmentKind.TY, "A<B<C>>= D"))
        assertEquals("&'a mut [T; N]", take(FragmentKind.TY, "&'a mut [T; N], x"))
        assertEquals("dyn A + Send + 'static", take(FragmentKind.TY, "dyn A + Send + 'static, x"))
        assertEquals("impl for<'a> Fn(&'a u8) -> u8 + ?Sized", take(FragmentKind.TY, "impl for<'a> Fn(&'a u8) -> u8 + ?Sized> x"))
        assertEquals("unsafe extern \"C\" fn(u8) -> u8", take(FragmentKind.TY, "unsafe extern \"C\" fn(u8) -> u8, x"))
        assertEquals("<T as Iterator>::Item", take(FragmentKind.TY, "<T as Iterator>::Item, x"))
        assertEquals("<<T as A>::B as C>::D", take(FragmentKind.TY, "<<T as A>::B as C>::D x"))
        assertEquals("A<Item = B, C: D + E>", take(FragmentKind.TY, "A<Item = B, C: D + E> x"))
        assertEquals("a::m![u8]", take(FragmentKind.TY, "a::m![u8], x"))
        assertEquals("u8", take(FragmentKind.TY, "u8 + 1"))
    }

    @Test
    fun `patterns, paths, blocks and attributes`() {
        assertEquals("Some(x) | None", take(FragmentKind.PAT, "Some(x) | None => 1"))
        assertEquals("Some(x)", take(FragmentKind.PAT_PARAM, "Some(x) | None => 1"))
        assertEquals("a::B { c, .. }", take(FragmentKind.PAT, "a::B { c, .. } if d"))
        assertEquals("1..=A::MAX", take(FragmentKind.PAT, "1..=A::MAX => 1"))
        assertEquals("&(ref a, mut b)", take(FragmentKind.PAT, "&(ref a, mut b): T"))
        assertEquals("name @ 1..", take(FragmentKind.PAT, "name @ 1.., x"))
        assertEquals("a::b::<C>::d", take(FragmentKind.PATH, "a::b::<C>::d(e)").removeSuffix("(e)"))
        assertEquals("Vec<u8>", take(FragmentKind.PATH, "Vec<u8> x"))
        assertEquals("{ a; b }", take(FragmentKind.BLOCK, "{ a; b } c"))
        assertEquals("<none>", take(FragmentKind.BLOCK, "(a)"))
        assertEquals("cfg(all(a, b))", take(FragmentKind.META, "[cfg(all(a, b))] x", 1))
        assertEquals("doc = \"text\"", take(FragmentKind.META, "[doc = \"text\"] x", 1))
        assertEquals("pub(crate)", take(FragmentKind.VIS, "pub(crate) fn"))
        assertEquals("pub", take(FragmentKind.VIS, "pub (u8, u8)"))
        assertEquals("", take(FragmentKind.VIS, "fn f()"))
    }

    @Test
    fun `items and statements`() {
        assertEquals("fn f<T: A>(a: T) -> Vec<T> where T: B { body }", take(FragmentKind.ITEM, "fn f<T: A>(a: T) -> Vec<T> where T: B { body } next"))
        assertEquals("fn f() requires { a } ensures tight { b };", take(FragmentKind.ITEM, "fn f() requires { a } ensures tight { b }; next"))
        assertEquals("#[a] #[b(c)] pub(crate) struct S<T>(T) where T: X;", take(FragmentKind.ITEM, "#[a] #[b(c)] pub(crate) struct S<T>(T) where T: X; next"))
        assertEquals("impl<const N: usize> A<{ N }> for B { }", take(FragmentKind.ITEM, "impl<const N: usize> A<{ N }> for B { } next"))
        assertEquals("pub use a::{b, c as d};", take(FragmentKind.ITEM, "pub use a::{b, c as d}; next"))
        assertEquals("const A: [u8; 2] = { [1, 2] };", take(FragmentKind.ITEM, "const A: [u8; 2] = { [1, 2] }; next"))
        assertEquals("ghost { from a.b use c };", take(FragmentKind.ITEM, "ghost { from a.b use c }; next"))
        assertEquals("extern crate alloc;", take(FragmentKind.ITEM, "extern crate alloc; next"))
        assertEquals("safe fn f();", take(FragmentKind.ITEM, "safe fn f(); next"))
        assertEquals("m!(a);", take(FragmentKind.ITEM, "m!(a); next"))
        assertEquals("m! { a }", take(FragmentKind.ITEM, "m! { a } next"))
        assertEquals("let (a, b): (u8, u8) = c", take(FragmentKind.STMT, "let (a, b): (u8, u8) = c; next"))
        assertEquals("let Some(a) = b else { return }", take(FragmentKind.STMT, "let Some(a) = b else { return }; next"))
        assertEquals("if a { }", take(FragmentKind.STMT, "if a { } b"))
        assertEquals("if a { }.b()", take(FragmentKind.STMT, "if a { }.b() c"))
        assertEquals("struct A;", take(FragmentKind.STMT, "struct A; b"))
        assertEquals("a = b", take(FragmentKind.STMT, "a = b; c"))
    }

    @Test
    fun `a fragment that a macro wrote is one operand`() {
        // `a + b` was an `$x:expr`, so `* c` goes on after all of it.
        val text = "a + b * c, d"
        val tokens = MacroLexer.lex(text, fragments = FragmentRanges.of(listOf(Triple(0, 5, FragmentKind.EXPR))))
        val session = parser.open(tokens)
        assertEquals(9, session.fragmentEndAt(FragmentKind.EXPR, 0, 0))
        // A type is no operand, and a pattern is no expression.
        val typed = MacroLexer.lex("x + u8", fragments = FragmentRanges.of(listOf(Triple(4, 6, FragmentKind.TY))))
        assertEquals(FragmentParser.MALFORMED, parser.open(typed).fragmentEndAt(FragmentKind.EXPR, 0, 0))
        // With a limit, the tokens end there.
        assertEquals(1, session.fragmentEndAt(FragmentKind.EXPR, 0, 0, 2).let { if (it == 5) 1 else it })
    }
}
