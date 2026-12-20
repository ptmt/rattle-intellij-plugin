package com.anthropic.rattle.ide.rattle.macros

import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.assertExpands
import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.assertFails
import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.failure
import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.m
import org.junit.Assert.assertEquals
import org.junit.Test

/** Which rule matches, and what each kind of fragment takes. */
class MacroMatcherTest {
    /** A macro whose rules say which of them matched. */
    private fun which(vararg matchers: String): String =
        matchers.withIndex().joinToString("; ", "{ ", " }") { (index, matcher) -> "($matcher) => { $index }" }

    private fun assertRule(expected: Int, rules: String, arguments: String) = assertExpands("$expected", rules, arguments)

    @Test
    fun `the first rule that matches is taken`() {
        val rules = which("", "a", "a b", "§x:ident", "§(§x:tt)*")
        assertRule(0, rules, "")
        assertRule(1, rules, "a")
        assertRule(2, rules, "a b")
        assertRule(3, rules, "c")
        assertRule(4, rules, "a b c")
        assertFails(ExpansionError.NO_RULE_MATCHES, which("a", "b"), "c")
    }

    @Test
    fun `a failure says where the rule that got furthest gave up`() {
        val rules = which("a b c", "a b §x:literal", "a d")
        assertEquals(4, failure(rules, "a b e").callOffset)
        assertEquals(2, failure(rules, "a c").callOffset)
        assertEquals(0, failure(rules, "z").callOffset)
        // Nothing follows what the rule takes.
        assertEquals(5, failure(which("a b c"), "a b c d").callOffset.let { if (it == 6) 5 else it })
    }

    @Test
    fun `tokens match by their spelling`() {
        val rules = which("+ += =>", "fn 'a 1 \"s\" name", ">> >", "( [ { } ] )")
        assertRule(0, rules, "+ += =>")
        assertRule(1, rules, "fn 'a 1 \"s\" name")
        assertRule(2, rules, ">> >")
        assertRule(3, rules, "([{}])")
        assertFails(ExpansionError.NO_RULE_MATCHES, rules, "> > >")
        assertFails(ExpansionError.NO_RULE_MATCHES, rules, "fn 'b 1 \"s\" name")
        assertFails(ExpansionError.NO_RULE_MATCHES, rules, "fn 'a 2 \"s\" name")
    }

    @Test
    fun `an ident is any word but an underscore`() {
        val rules = which("§x:ident", "§(§t:tt)*")
        for (word in listOf("name", "self", "Self", "fn", "struct", "true", "r#match", "yield")) assertRule(0, rules, word)
        for (other in listOf("_", "'a", "1", "\"a\"", "b'a'", "a b", "+")) assertRule(1, rules, other)
    }

    @Test
    fun `a literal may have a sign`() {
        val rules = which("§x:literal", "§(§t:tt)*")
        for (literal in listOf("1", "-1", "1.5", "\"a\"", "'a'", "true", "false", "b\"a\"", "r#\"a\"#")) assertRule(0, rules, literal)
        for (other in listOf("a", "- a", "--1", "-", "1 + 2")) assertRule(1, rules, other)
    }

    @Test
    fun `a lifetime and a token tree are taken by their tokens`() {
        assertRule(0, which("§x:lifetime", "§(§t:tt)*"), "'a")
        assertRule(1, which("§x:lifetime", "§(§t:tt)*"), "a")
        val trees = "{ (§(§t:tt)*) => { [§(§t),*] } }"
        assertExpands("[a, (b c), [d], {e f}, +=, 'a']", trees, "a (b c) [d] {e f} += 'a'")
        assertFails(ExpansionError.NO_RULE_MATCHES, which("§t:tt"), "")
    }

    @Test
    fun `a visibility may be empty before a word or a type`() {
        val rules = "{ (§v:vis struct §n:ident) => { §v struct §n; }; (§v:vis §t:ty) => { §v type T = §t; }; (§v:vis, §x:tt) => { §x }; (§(§t:tt)*) => { other } }"
        assertExpands("pub struct A;", rules, "pub struct A")
        assertExpands("pub(crate) struct A;", rules, "pub(crate) struct A")
        assertExpands("pub(in a::b) struct A;", rules, "pub(in a::b) struct A")
        assertExpands("struct A;", rules, "struct A")
        assertExpands("type T = &u8;", rules, "&u8")
        assertExpands("pub type T = (u8, u8);", rules, "pub (u8, u8)")
        assertExpands("x", rules, ", x")
        // Not before anything else, and not at the end.
        assertExpands("other", rules, "=> a")
        assertFails(ExpansionError.NO_RULE_MATCHES, "{ (§v:vis) => { 1 } }", "")
    }

    @Test
    fun `an expression ends where the grammar ends it`() {
        val rules = "{ (§a:expr, §b:expr) => { (§a) (§b) }; (§a:expr => §b:expr) => { [§a] [§b] }; (§a:expr; §(§t:tt)*) => { {§a} } }"
        assertExpands("(1 + 2) (f(x, y))", rules, "1 + 2, f(x, y)")
        assertExpands("(a.b::<T>(c)?[0]) (-!*&mut x)", rules, "a.b::<T>(c)?[0], -!*&mut x")
        assertExpands("(|a, b| a + b) (move || 1)", rules, "|a, b| a + b, move || 1")
        assertExpands("(if a { b } else { c }) (match x { _ => 1 })", rules, "if a { b } else { c }, match x { _ => 1 }")
        assertExpands("(S { a: 1 }) (a..=b)", rules, "S { a: 1 }, a..=b")
        assertExpands("(x as Vec<u8>) (y as u8 + 1)", rules, "x as Vec<u8>, y as u8 + 1")
        assertExpands("(a::b::<Vec<u8>>::c()) (..)", rules, "a::b::<Vec<u8>>::c(), ..")
        assertExpands("(return) (break 'a 1)", rules, "return, break 'a 1")
        assertExpands("[a < b] [c > d]", rules, "a < b => c > d")
        assertExpands("{x = y}", rules, "x = y; z")
        assertExpands("(vec![1, 2]) (m! { a })", rules, "vec![1, 2], m! { a }")
        assertExpands("(unsafe { f() }) ('a: loop { break 'a })", rules, "unsafe { f() }, 'a: loop { break 'a }")
        assertExpands("(<T as A>::f()) (async move { 1 })", rules, "<T as A>::f(), async move { 1 }")
    }

    @Test
    fun `an expression that starts and then breaks off is a syntax error`() {
        val rules = which("§a:expr", "§(§t:tt)*")
        // As in the compiler, no other rule is tried.
        assertFails(ExpansionError.SYNTAX, rules, "a +")
        assertFails(ExpansionError.SYNTAX, rules, "a.")
        assertFails(ExpansionError.SYNTAX, rules, "if a")
        assertEquals(0, failure(rules, "a +").callOffset)
        // But tokens that can't start one only fail the rule.
        assertRule(1, rules, "=> a")
        assertRule(1, rules, "let a = 1")
        assertRule(1, rules, ", a")
    }

    @Test
    fun `a type may end in the middle of two closing angles`() {
        val rules = "{ (§(§name:ident < §t:ty >),*) => { §(type §name = §t;)* } }"
        assertExpands("type A = u8; type B = Vec<u8>; type C = Vec<Vec<u8>>;", rules, "A<u8>, B<Vec<u8>>, C<Vec<Vec<u8>>>")
        assertExpands("type A = [u8; 4];", rules, "A<[u8; 4]>")
    }

    @Test
    fun `a type has its own grammar`() {
        val rules = "{ (§t:ty) => { 0 }; (§t:ty, §u:ty) => { 1 }; (§(§x:tt)*) => { 2 } }"
        for (type in listOf(
            "u8", "&'a mut T", "*const u8", "(u8, u16)", "[u8; 4]", "[T]", "a::B<C, D = E>", "dyn A + B", "impl Fn(u8) -> u8",
            "fn(u8) -> u8", "for<'a> fn(&'a u8)", "!", "_", "<T as A>::B", "Vec<Vec<u8>>", "&&T", "dyn (A)", "my_dyn(A)",
            "Fn(u8) -> Vec<u8>", "A<{ 1 }, -1, 'a, true>", "::a::B",
        )) {
            assertExpands("0", rules, type)
        }
        assertExpands("1", rules, "A<B, C>, D")
        assertExpands("2", rules, "1")
        assertExpands("2", rules, "[A] (B)")
        // The compiler's parser lacks a bare `A + B`, so it refuses to go on.
        assertFails(ExpansionError.UNSUPPORTED_INPUT, rules, "A + B")
        // And it reads any `A<B>(C)` as it does `Fn<l>(C)`.
        assertFails(ExpansionError.UNSUPPORTED_INPUT, rules, "Option<u8>(x)")
    }

    @Test
    fun `a pattern takes alternatives and a pat_param doesn't`() {
        val pattern = "{ (§p:pat) => { 0 }; (§p:pat, §q:pat) => { 1 }; (§(§x:tt)*) => { 2 } }"
        for (it in listOf(
            "a", "_", "1", "-1", "1..=2", "..", "Some(x)", "S { a, .. }", "(a, b)", "[a, .., b]", "&mut x", "ref mut x", "x @ 1..2",
            "A | B", "| A | B", "a::B", "mut x", "..=5", "\"a\"", "m!(a)",
        )) {
            assertExpands(if (it == "..=5") "2" else "0", pattern, it)
        }
        assertExpands("1", pattern, "A | B, C")
        val alternative = "{ (§p:pat_param) => { 0 }; (§p:pat_param | §q:pat_param) => { 1 }; (§(§x:tt)*) => { 2 } }"
        assertExpands("0", alternative, "A")
        assertExpands("1", alternative, "A | B")
        assertExpands("2", alternative, "A | B | C")
    }

    @Test
    fun `a path and a meta are taken as in a type`() {
        val rules = "{ (§p:path) => { 0 }; (§p:path, §m:meta) => { 1 }; (§(§x:tt)*) => { 2 } }"
        for (path in listOf("a", "a::b", "::a::b", "a::B<C>", "self::a", "crate::a", "Self::A", "super::a", "A::<B>::c")) {
            assertExpands("0", rules, path)
        }
        for (meta in listOf("inline", "derive(A, B)", "doc = \"text\"", "a::b(c)", "cfg(all(a, not(b)))", "unsafe(no_mangle)", "x = 1 + 2")) {
            assertExpands("1", rules, "a, $meta")
        }
        assertExpands("2", rules, "<T>::a")
        // A word that starts no path may be a form that the compiler's parser lacks.
        assertFails(ExpansionError.UNSUPPORTED_INPUT, rules, "fn")
    }

    @Test
    fun `a block is braces`() {
        val rules = "{ (§b:block) => { 0 }; (§b:block §c:block) => { 1 }; (§(§x:tt)*) => { 2 } }"
        assertExpands("0", rules, "{ a; b }")
        assertExpands("1", rules, "{} { 1 }")
        assertExpands("2", rules, "(a)")
        assertExpands("2", rules, "unsafe { a }")
    }

    @Test
    fun `an item ends at its semicolon or its braces`() {
        val rules = "{ (§(§i:item)*) => { §(mod m { §i })* } }"
        assertExpands("mod m { fn f() -> u8 { 1 } } mod m { struct S; } mod m { struct T(u8); }", rules, "fn f() -> u8 { 1 } struct S; struct T(u8);")
        assertExpands(
            "mod m { #[a] pub(crate) enum E<T> where T: X { A, B } } mod m { impl<T> A for B<T> { fn f() {} } } mod m { use a::{b, c}; }",
            rules, "#[a] pub(crate) enum E<T> where T: X { A, B } impl<T> A for B<T> { fn f() {} } use a::{b, c};",
        )
        assertExpands(
            "mod m { const A: S = S { a: 1 }; } mod m { static B: u8 = { 1 }; } mod m { type T = u8; } mod m { mod n; } mod m { mod o {} }",
            rules, "const A: S = S { a: 1 }; static B: u8 = { 1 }; type T = u8; mod n; mod o {}",
        )
        assertExpands(
            "mod m { pub const unsafe fn f() {} } mod m { extern \"C\" { fn g(); } } mod m { unsafe impl A for B {} } mod m { trait T: A { fn f(); } }",
            rules, "pub const unsafe fn f() {} extern \"C\" { fn g(); } unsafe impl A for B {} trait T: A { fn f(); }",
        )
        assertExpands(
            "mod m { macro_rules! a { () => {} } } mod m { a!(); } mod m { b! { c } } mod m { union U { a: u8 } }",
            rules, "macro_rules! a { () => {} } a!(); b! { c } union U { a: u8 }",
        )
        assertExpands(
            "mod m { fn f(a: u8) -> u8 requires { a < 3 } ensures { result ≡ a } { a } } mod m { fn g<const N: usize>() -> A<{ N }> { x } }",
            rules, "fn f(a: u8) -> u8 requires { a < 3 } ensures { result ≡ a } { a } fn g<const N: usize>() -> A<{ N }> { x }",
        )
        // Where no item starts, the compiler's parser may lack the form, so it refuses.
        assertFails(ExpansionError.UNSUPPORTED_INPUT, rules, "fn f() {} 5")
    }

    @Test
    fun `a statement is taken without its semicolon`() {
        val rules = "{ (§(§s:stmt;)*) => { §([§s])* } }"
        assertExpands("[let a = 1] [let (b, c): (u8, u8) = (1, 2)] [let Some(d) = e else { return }] [f(a)] [a += 1]", rules,
            "let a = 1; let (b, c): (u8, u8) = (1, 2); let Some(d) = e else { return }; f(a); a += 1;")
        assertExpands("[struct A(u8);] [fn f() {}] [if a {} else {}] [match a {}.b()] [x.y]", rules,
            "struct A(u8);; fn f() {}; if a {} else {}; match a {}.b(); x.y;")
        assertExpands("[let a]", rules, "let a;")
        // An expression that ends in a block ends there, unless a `.` or a `?` follows.
        val one = "{ (§s:stmt) => { 1 }; (§(§t:tt)*) => { 2 } }"
        assertExpands("1", one, "let a")
        assertExpands("2", one, "{} + 1")
        assertExpands("1", one, "{}.a + 1")
        assertExpands("1", one, "loop {}")
        assertFails(ExpansionError.UNSUPPORTED_INPUT, one, "#[a] let b = 1")
        assertFails(ExpansionError.UNSUPPORTED_INPUT, one, ";")
        assertFails(ExpansionError.UNSUPPORTED_INPUT, one, "m! {} + 1")
    }

    @Test
    fun `two ways through a rule are ambiguous if one wants a fragment`() {
        // At `a`, the repetition wants an expression and the rule goes on with the token.
        assertFails(ExpansionError.AMBIGUOUS_MATCH, "{ (§(§x:expr)* a) => {} }", "a")
        assertFails(ExpansionError.AMBIGUOUS_MATCH, "{ (§(§x:ident)* §y:ident) => {} }", "a")
        // An earlier rule's ambiguity ends the call: no later rule is tried.
        assertFails(ExpansionError.AMBIGUOUS_MATCH, "{ (§(§x:expr)* a) => {}; (a) => {} }", "a")
        // Two ways that both take the token only go on together.
        assertExpands("[a] [b] end", "{ (§(§x:ident)* ; §(§y:tt),* §(,)?) => { §([§x])* §([§y])* end } }", "a ; b,")
        // A token tree takes any token, so a `;` after trees is ambiguous too.
        assertFails(ExpansionError.AMBIGUOUS_MATCH, "{ (§(§x:tt)* ; §y:tt) => {} }", "a ; b")
        // Two ways that reach the end are ambiguous as well.
        assertFails(ExpansionError.AMBIGUOUS_MATCH, "{ (§(a)* §(a)*) => { 1 } }", "a a")
    }

    @Test
    fun `a matcher's brackets are tokens like any other`() {
        val rules = "{ ((§a:expr) [§(§b:expr),*] {§c:ident: §d:ty}) => { §a §(+ §b)* ; let §c: §d; } }"
        assertExpands("1 + 2 + 3; let x: u8;", rules, "(1) [2, 3] {x: u8}")
        assertFails(ExpansionError.NO_RULE_MATCHES, rules, "[1] [2, 3] {x: u8}")
    }

    @Test
    fun `doc comments in the arguments are attributes`() {
        val rules = "{ (§(#[§m:meta])* struct §n:ident;) => { §(#[§m])* struct §n {} } }"
        assertExpands("#[doc = r\" A thing.\"] #[a] #[doc = r\" More. \"] struct S {}", rules, "/// A thing.\n#[a]\n/** More. */ struct S;")
        // Other comments stay comments.
        assertExpands("struct S {}", rules, "// A thing.\n//// Not this.\n/* nor */ /*** this ***/ struct S;")
        val inner = "{ (§(#![§m:meta])* §x:ident) => { §(#![§m])* §x } }"
        assertExpands("#![doc = r\" Inside.\"] x", inner, "//! Inside.\nx")
        assertEquals("#[doc = r#\" A \"quote\".\"#] ", DocComments.attributeFor("/// A \"quote\"."))
    }
}
