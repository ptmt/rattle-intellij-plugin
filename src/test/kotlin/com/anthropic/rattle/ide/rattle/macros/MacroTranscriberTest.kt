package com.anthropic.rattle.ide.rattle.macros

import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.assertExpands
import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.assertFails
import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.expanded
import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.failure
import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.m
import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.text
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a rule's body writes: repetitions, `$crate`, and the text that the tokens become. */
class MacroTranscriberTest {
    @Test
    fun `a repetition writes its separator between iterations`() {
        assertEquals("[a, b, c]", text("{ (§(§x:ident)*) => { [§(§x),*] } }", "a b c"))
        assertEquals("a || b || c", text("{ (§(§x:ident),*) => { §(§x)||* } }", "a, b, c"))
        // A `+` after the parentheses is the operator, and the `*` after it is a token.
        assertEquals("a b*", text("{ (§(§x:ident),*) => { §(§x)+* } }", "a, b"))
        assertEquals("a::b::c", text("{ (§(§x:ident)*) => { §(§x)::* } }", "a b c"))
        assertEquals("a.b.c", text("{ (§(§x:ident)*) => { §(§x).* } }", "a b c"))
        assertEquals("a b c", text("{ (§(§x:ident),*) => { §(§x)* } }", "a, b, c"))
        assertEquals("[]", text("{ (§(§x:ident)*) => { [§(§x),*] } }", ""))
        assertEquals("f(a, b)", text("{ (§(§x:ident)*) => { f(§(§x),*) } }", "a b"))
    }

    @Test
    fun `an optional part is written if it matched`() {
        val rules = "{ (§a:ident §(: §t:ty)? §(= §e:expr)?) => { let §a §(: §t)? §(= §e)?; } }"
        assertExpands("let x;", rules, "x")
        assertExpands("let x: u8;", rules, "x: u8")
        assertExpands("let x = 1;", rules, "x = 1")
        assertExpands("let x: u8 = 1;", rules, "x: u8 = 1")
    }

    @Test
    fun `a plus needs one iteration`() {
        val rules = "{ (§(§x:ident),+) => { §(§x)* } }"
        assertExpands("a b", rules, "a, b")
        assertFails(ExpansionError.NO_RULE_MATCHES, rules, "")
    }

    @Test
    fun `nested repetitions follow their own variables`() {
        val rules = "{ (§(§m:ident [§(§a:ident)*] [§(§b:ident)*])*) => { §(mod §m { §(type §a = (§m, §b);)* })* } }"
        assertExpands("mod x { type A = (x, C); type B = (x, D); } mod y { }", rules, "x [A B] [C D] y [] []")
        assertFails(ExpansionError.MISMATCHED_REPETITION, rules, "x [A] [C] y [A] []")
    }

    @Test
    fun `an outer variable is the same in each inner iteration`() {
        val rules = "{ (§t:ty: §(§f:ident),*; §(§g:ident §(§h:literal)*);*) => { §(fn §f() -> §t;)* §(§(const §g: §t = §h;)*)* } }"
        assertExpands(
            "fn a() -> u8; fn b() -> u8; const X: u8 = 1; const X: u8 = 2; const Y: u8 = 3;",
            rules, "u8: a, b; X 1 2; Y 3",
        )
    }

    @Test
    fun `a repetition that follows no repeating variable is mismatched`() {
        assertFails(ExpansionError.MISMATCHED_REPETITION, "{ (§a:ident) => { §(§a)* } }", "x")
        assertFails(ExpansionError.MISMATCHED_REPETITION, "{ (§(§a:ident)*) => { §(x)* } }", "a b")
        // A variable can't be written outside the repetitions that it was matched in.
        assertFails(ExpansionError.MISMATCHED_REPETITION, "{ (§(§a:ident)*) => { §a } }", "x y")
        assertFails(ExpansionError.MISMATCHED_REPETITION, "{ (§(§(§a:ident)*);*) => { §(§a)* } }", "x y; z")
        // Two variables in one repetition have to repeat equally often.
        assertFails(ExpansionError.MISMATCHED_REPETITION, "{ (§(§a:ident)*; §(§b:ident)*) => { §(§a §b)* } }", "x y; z")
        val failed = failure("{ (§a:ident) => { §(§a)* } }", "x")
        assertEquals(-1, failed.callOffset)
        assertEquals("{ (\$a:ident) => { ".length, failed.definitionOffset - 1)
    }

    @Test
    fun `a dollar that names no variable is written as it is`() {
        val rules = "{ (§name:ident) => { macro_rules! §name { (§x:expr) => { §x + §name }; } } }"
        assertExpands("macro_rules! add { (§x:expr) => { §x + add }; }", rules, "add")
    }

    @Test
    fun `a dollar crate is what the caller says`() {
        val rules = "{ () => { §crate::a::b(§crate::C) } }"
        assertEquals("crate::a::b(crate::C)", text(rules, ""))
        assertEquals("::std::a::b(::std::C)", text(rules, "", ExpansionContext(crateReplacement = "::std")))
        assertEquals("__std::a::b(__std::C)", text(rules, "", ExpansionContext(crateReplacement = "__std")))
        // One that the body puts together would mean the wrong crate.
        assertFails(ExpansionError.UNSUPPORTED_INPUT, "{ (§(§d:tt)*) => { §(§d)* crate } }", "§")
    }

    @Test
    fun `an expression keeps its place among operators`() {
        val product = "{ (§a:expr, §b:expr) => { §a * §b } }"
        assertEquals("(1 + 2) * b", text(product, "1 + 2, b"))
        assertEquals("a * (b - c)", text(product, "a, b - c"))
        assertEquals("a.b(c) * d[0]", text(product, "a.b(c), d[0]"))
        assertEquals("-a * !b", text(product, "-a, !b"))
        assertEquals("(a as u8) * (|x| x)", text(product, "a as u8, |x| x"))
        assertEquals("(if a { 1 } else { 2 }) * (x = y)", text(product, "if a { 1 } else { 2 }, x = y"))
        assertEquals("(a) * [b]", text(product, "(a), [b]"))
    }

    @Test
    fun `an expression that stands alone gets no parentheses`() {
        assertEquals("f(1 + 2, a - b)", text("{ (§a:expr, §b:expr) => { f(§a, §b) } }", "1 + 2, a - b"))
        assertEquals("let x = 1 + 2;", text("{ (§a:expr) => { let x = §a; } }", "1 + 2"))
        assertEquals("[1 + 2; 3 * 4]", text("{ (§a:expr, §b:expr) => { [§a; §b] } }", "1 + 2, 3 * 4"))
        assertEquals("return a || b", text("{ (§a:expr) => { return §a } }", "a || b"))
        assertEquals("S { field: a + b }", text("{ (§a:expr) => { S { field: §a } } }", "a + b"))
        assertEquals("match x { _ => a + b, }", text("{ (§a:expr) => { match x { _ => §a, } } }", "a + b"))
        assertEquals("x += a + b;", text("{ (§a:expr) => { x += §a; } }", "a + b"))
    }

    @Test
    fun `a prefix operator only needs parentheses before a suffix`() {
        assertEquals("(-x).abs()", text("{ (§a:expr) => { §a.abs() } }", "-x"))
        assertEquals("(&x)[0]", text("{ (§a:expr) => { §a[0] } }", "&x"))
        assertEquals("(*x)?", text("{ (§a:expr) => { §a? } }", "*x"))
        assertEquals("1 - -x", text("{ (§a:expr) => { 1 - §a } }", "-x"))
        assertEquals("-x as u8", text("{ (§a:expr) => { §a as u8 } }", "-x"))
        assertEquals("(-1).pow(2)", text("{ (§a:literal) => { §a.pow(2) } }", "-1"))
        assertEquals("1.pow(2)", text("{ (§a:literal) => { §a.pow(2) } }", "1"))
    }

    @Test
    fun `a struct literal gets parentheses before a block`() {
        assertEquals("if (x == S { a: 1 }) {}", text("{ (§c:expr) => { if §c {} } }", "x == S { a: 1 }"))
        assertEquals("if (S { a: 1 }) {}", text("{ (§c:expr) => { if §c {} } }", "S { a: 1 }"))
        assertEquals("if a == b {}", text("{ (§c:expr) => { if §c {} } }", "a == b"))
        assertEquals("match (if a { b } else { c }) {}", text("{ (§c:expr) => { match §c {} } }", "if a { b } else { c }"))
        assertEquals("while a.b() {}", text("{ (§c:expr) => { while §c {} } }", "a.b()"))
    }

    @Test
    fun `nothing but an expression, a pattern and a type gets parentheses`() {
        assertEquals("{\n    a;\n    b\n} + 1", text("{ (§b:block) => { §b + 1 } }", "{ a; b }"))
        assertEquals("{ a } + 1", text("{ (§b:block) => { §b + 1 } }", "{ a }"))
        assertEquals("let a = 1;\nx", text("{ (§s:stmt) => { §s; x } }", "let a = 1"))
        // The compiler refuses a statement that what follows would run on from.
        assertFails(ExpansionError.UNSUPPORTED_INPUT, "{ (§s:stmt) => { §s.c() } }", "a + b")
        assertEquals("{ a + b; c }", text("{ (§s:stmt) => {{ §s; c }} }", "a + b").replace("\n    ", " ").replace("\n", " "))
        assertEquals("a + b.c", text("{ (§(§t:tt)*) => { §(§t)*.c } }", "a + b"))
        assertEquals("fn f() {}\nfn g() {}", text("{ (§i:item) => { §i fn g() {} } }", "fn f() {}"))
        assertEquals("a::b::c", text("{ (§p:path) => { §p::c } }", "a::b"))
        assertEquals("x.y", text("{ (§i:ident) => { §i.y } }", "x"))
        assertEquals("#[a(b)] pub(crate) struct S;", text("{ (§m:meta §v:vis) => { #[§m] §v struct S; } }", "a(b) pub(crate)"))
    }

    @Test
    fun `a pattern with alternatives gets parentheses where they would part`() {
        assertEquals("match x { A | B => 1 }", text("{ (§p:pat) => { match x { §p => 1 } } }", "A | B"))
        assertEquals("match x { Some(A | B) => 1 }", text("{ (§p:pat) => { match x { Some(§p) => 1 } } }", "A | B"))
        assertEquals("match x { &(A | B) => 1 }", text("{ (§p:pat) => { match x { &§p => 1 } } }", "A | B"))
        assertEquals("match x { n @ (A | B) => 1 }", text("{ (§p:pat) => { match x { n @ §p => 1 } } }", "A | B"))
        assertEquals("match x { &A => 1 }", text("{ (§p:pat) => { match x { &§p => 1 } } }", "A"))
        assertEquals("let (a, ..) = x;", text("{ (§p:pat) => { let (a, §p) = x; } }", ".."))
    }

    @Test
    fun `a type gets parentheses where its end would be lost`() {
        assertEquals("&(dyn A + B)", text("{ (§t:ty) => { &§t } }", "dyn A + B"))
        assertEquals("&dyn A", text("{ (§t:ty) => { &§t } }", "dyn A"))
        assertEquals("x as (u8) < 4", text("{ (§t:ty) => { x as §t < 4 } }", "u8"))
        assertEquals("x as u8 + 4", text("{ (§t:ty) => { x as §t + 4 } }", "u8"))
        assertEquals("Vec<Vec<u8>>", text("{ (§t:ty) => { Vec<§t> } }", "Vec<u8>"))
    }

    @Test
    fun `after a name, an expression gets no parentheses that would make a call`() {
        // The compiler finds a syntax error here, and so does a parser of this text.
        assertEquals("f 1 < 2", text("{ (§f:ident, §a:expr) => { §f §a } }", "f, 1 < 2"))
    }

    @Test
    fun `tokens that would join get a space`() {
        assertEquals("a - -b", text("{ (§(§t:tt)*) => { a -§(§t)* } }", "-b"))
        assertEquals("a & & b", text("{ (§t:tt) => { a &§t b } }", "&"))
        assertEquals("x = = y", text("{ (§t:tt) => { x =§t y } }", "="))
        assertEquals("a b", text("{ (§a:ident §b:ident) => { §a§b } }", "a b"))
        assertEquals("1.max(2)", text("{ (§a:literal) => { §a.max(2) } }", "1"))
        assertEquals("1 .0", text("{ (§a:literal) => { §a.0 } }", "1"))
        assertEquals("(1 .)", text("{ (§a:literal) => { (§a.) } }", "1"))
        assertEquals("a / / b", text("{ (§t:tt) => { a /§t b } }", "/"))
        assertEquals("1 a", text("{ (§a:literal §b:ident) => { §a§b } }", "1 a"))
        assertEquals("'a 'b'", text("{ (§a:lifetime §b:literal) => { §a§b } }", "'a 'b'"))
        assertEquals("a . . b", text("{ (§t:tt) => { a .§t b } }", "."))
        assertEquals("x < - 1", text("{ (§t:tt) => { x <§t 1 } }", "-"))
        assertEquals("Vec<Vec<u8>> = x", text("{ (§t:ty) => { Vec<§t> = x } }", "Vec<u8>"))
    }

    @Test
    fun `tokens that are written together stay together`() {
        assertEquals("a.b(c)[d]?", text("{ (§(§t:tt)*) => { §(§t)* } }", "a.b(c)[d]?"))
        assertEquals("Foo::<u8>::new(1, 2)", text("{ (§t:ty) => { Foo::<§t>::new(1, 2) } }", "u8"))
        assertEquals("&mut x.y", text("{ (§e:expr) => { &mut §e } }", "x.y"))
        assertEquals("a + b", text("{ (§a:ident) => { §a   +\n b } }", "a"))
    }

    @Test
    fun `lines end after semicolons and braces at the top`() {
        val expansion = text(
            "{ (§(§n:ident),*) => { §(struct §n; impl §n { fn new() -> Self { let it = §n; it } fn id(&self) -> u8 { 0 } })* } }", "A, B",
        )
        assertEquals(
            """
            struct A;
            impl A {
                fn new() -> Self { let it = A; it }
                fn id(&self) -> u8 { 0 }
            }
            struct B;
            impl B {
                fn new() -> Self { let it = B; it }
                fn id(&self) -> u8 { 0 }
            }
            """.trimIndent(),
            expansion,
        )
        assertEquals("{\n    let a = [1; 2];\n    a\n}", text("{ () => {{ let a = [1; 2]; a }} }", ""))
        assertEquals("if a { b } else { c }", text("{ () => { if a { b } else { c } } }", ""))
        assertEquals("if a {\n    b;\n} else { c }\nd", text("{ () => { if a { b; } else { c } d } }", ""))
        assertEquals("S { a: 1 } == b", text("{ () => { S { a: 1 } == b } }", ""))
        assertEquals("f(|| { a; b }, {}).c;", text("{ () => { f(|| { a; b }, {}).c; } }", ""))
    }

    @Test
    fun `one semicolon after an expression counts for nothing`() {
        val context = ExpansionContext(position = ExpansionPosition.EXPRESSION)
        assertEquals("a + 1", text("{ (§a:expr) => { §a + 1; } }", "a", context))
        assertEquals("a + 1;", text("{ (§a:expr) => { §a + 1; } }", "a"))
        assertEquals("a;", text("{ (§a:expr) => { §a;; } }", "a", context))
    }

    @Test
    fun `antt text is copied as it is with its names replaced`() {
        val rules = """
            { (§(§name:ident: §integer:ty, §limit:literal;)*) => {§(
                pub fn §name(count: §integer) -> §integer
                    requires { count < §limit }
                    ensures { result ≡ count + 1 -- up to §limit
                    }
                {
                    count + 1
                }
            )*}; }
        """.trimIndent()
        val expansion = text(rules, "next_small: u8, 255; next_large: u16, 0xffff;")
        assertTrue(expansion, expansion.contains("requires { count < 255 }"))
        assertTrue(expansion, expansion.contains("ensures { result ≡ count + 1 -- up to 255\n"))
        assertTrue(expansion, expansion.contains("requires { count < 0xffff }"))
        MacroTestSupport.assertSameTokens(
            "pub fn next_small(count: u8) -> u8 requires {} ensures {} { count + 1 } pub fn next_large(count: u16) -> u16 requires {} ensures {} { count + 1 }",
            expansion,
        )
        // A path of the crate's `specs` is that item to antt.
        val ghost = "{ (§order:path) => { impl A { ghost is_before = { §order }; } } }"
        assertTrue(text(ghost, "specs::Order::less").contains("ghost is_before = { specs.Order.less };"))
        // A name in antt text repeats like any other.
        assertFails(ExpansionError.MISMATCHED_REPETITION, "{ (§(§l:literal)*) => { fn f() requires { 0 < §l } {} } }", "1 2")
    }

    @Test
    fun `a call that writes too much runs out of steps`() {
        val context = ExpansionContext(limits = ExpansionLimits(maxSteps = 200))
        val rules = "{ (§(§x:tt)*) => { §(§x §x §x §x)* } }"
        assertFails(ExpansionError.REACHED_STEP_LIMIT, rules, "a ".repeat(100), context)
        assertEquals("a a a a", expanded(rules, "a", context).text)
        // Two repetitions that may both be empty go round forever, which the steps end.
        assertFails(ExpansionError.REACHED_STEP_LIMIT, "{ (§(§(a)*)*) => {} }", "a b")
    }
}
