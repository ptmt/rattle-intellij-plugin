package com.anthropic.rattle.ide.rattle.macros

import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.Library
import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.assertSameTokens
import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.define
import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.m
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a derive sees of a type, the macros with `derive()` rules, and the impls that the compiler adds itself. */
class MacroDeriveTest {
    private val expander = MacroTestSupport.expander

    private fun derive(rules: String, item: String, context: ExpansionContext = ExpansionContext.DEFAULT): ExpansionResult.Expanded =
        when (val result = expander.expandDerive(define(rules), item, context)) {
            is ExpansionResult.Expanded -> result
            is ExpansionResult.Failed -> throw AssertionError("$result\n  item: $item")
        }

    /** A derive that writes back what it was given. */
    private val echo = "{ derive() (§(§t:tt)*) => { §(§t)* } }"

    private fun seen(item: String): String = derive(echo, item).text

    private fun builtin(trait: String, item: String, options: BuiltinDerives.Options = BuiltinDerives.Options(hasMethods = false)): String =
        BuiltinDerives.expand(trait, item, options)!!.text

    @Test
    fun `a derive sees its type without the derives`() {
        assertSameTokens("#[repr(C)] pub struct A { a: u8 }", seen("#[derive(Clone, Echo)]\n#[repr(C)]\n#[derive(Debug)]\npub struct A { a: u8 }"))
        // An attribute of a field is no derive of the type.
        assertSameTokens("struct A { #[derive(x)] a: u8 }", seen("#[derive(Echo)] struct A { #[derive(x)] a: u8 }"))
    }

    @Test
    fun `a derive sees no ghost field`() {
        assertSameTokens(
            "struct Ordered { low: u8, high: u8, }",
            seen("#[derive(Echo)] struct Ordered {\n    low: u8,\n    ghost in_order: { low ≤ high },\n    high: u8,\n}"),
        )
        assertSameTokens("struct A { a: u8, }", seen("struct A { a: u8, pub ghost last: { a ≡ 0 } }"))
        assertSameTokens("struct A { b: u8 }", seen("struct A { #[note] ghost first: { ⊤ }, b: u8 }"))
        assertSameTokens("enum E { A { x: u8, }, B }", seen("enum E { A { x: u8, ghost is_small: { x < 4 } }, B }"))
    }

    @Test
    fun `a derive sees no attribute that a build passes over`() {
        assertSameTokens(
            "#[repr(u8)] enum E { #[error(\"a\")] A, B(#[from] u8), }",
            seen("#[allow(dead_code)] #[repr(u8)] #[deprecated] enum E { #[error(\"a\")] A, #[cfg(test)] B(#[rustfmt::skip] #[from] u8), }"),
        )
    }

    @Test
    fun `a macro's derive sees doc comments as attributes`() {
        assertSameTokens(
            "struct A { #[doc = r\" In centimeters.\"] height: u16, #[doc = \"written\"] width: u16 }",
            seen("/// The type's own doc stays a comment.\n#[derive(Echo)]\nstruct A {\n    /// In centimeters.\n    height: u16,\n    #[doc = \"written\"] width: u16 }")
                .removePrefix("#[doc = r\" The type's own doc stays a comment.\"] "),
        )
        // Not where a ghost field keeps the text apart, and not for a built-in derive.
        assertSameTokens("struct A { a: u8, }", seen("struct A {\n    /// A doc.\n    a: u8,\n    ghost g: { ⊤ } }"))
        val debug = expander.expandDerive(Library.std("Debug"), "struct A {\n    /// A doc.\n    a: u8 }") as ExpansionResult.Expanded
        assertFalse(debug.text, debug.text.contains("doc"))
    }

    @Test
    fun `a derive macro takes the type apart`() {
        // `tests/language/macros/fragments`
        val count = """
            { derive() (struct §name:ident { §(§field:ident: §type:ty,)* }) => {
                impl §name {
                    fn fields() -> u8 {
                        0 §(+ { let §field: §type = 1; §field })*
                    }
                }
            }; }
        """.trimIndent()
        val item = "#[derive(Count)]\nstruct Ordered {\n    low: u8,\n    ghost in_order: { low ≤ high },\n    high: u8,\n}"
        val result = derive(count, item)
        assertSameTokens(
            "impl Ordered { fn fields() -> u8 { 0 + { let low: u8 = 1; low } + { let high: u8 = 1; high } } }",
            result.text,
        )
        // The names map to the type as it is written, past what the derive doesn't see.
        val high = result.text.indexOf("high")
        assertEquals(MappedOffset(ExpansionRangeMap.CALL, item.lastIndexOf("high")), result.rangeMap.mapExpansionOffsetToSource(high))
        assertEquals(MappedOffset(ExpansionRangeMap.CALL, item.indexOf("Ordered")), result.rangeMap.mapExpansionOffsetToSource(result.text.indexOf("Ordered")))
    }

    @Test
    fun `only derive rules take a type, and only the others a call`() {
        val both = "{ derive() (§i:item) => { const DERIVED: u8 = 1; }; (§(§t:tt)*) => { const CALLED: u8 = 2; } }"
        assertEquals("const DERIVED: u8 = 1;", derive(both, "struct A;").text)
        assertEquals("const CALLED: u8 = 2;", MacroTestSupport.text(both, "struct A;"))
        val failed = expander.expandDerive(define("{ (§i:item) => {} }"), "struct A;") as ExpansionResult.Failed
        assertEquals(ExpansionError.NO_RULE_MATCHES, failed.error)
    }

    @Test
    fun `helper attributes reach the derive`() {
        val rules = "{ derive() (§(#[§meta:meta])* enum §name:ident { §(§(#[error(§text:literal)])? §variant:ident),* §(,)? }) => { impl §name { const TEXTS: &[&str] = &[§(§(§text,)?)*]; } } }"
        val result = expander.expandDerive(define(rules, listOf("error")), "#[derive(Texts)] #[repr(u8)] enum E { #[error(\"a\")] A, B, #[error(\"c\")] C }")
        assertEquals("impl E {\n    const TEXTS: &[&str] = &[\"a\", \"c\",];\n}", result.toString())
    }

    @Test
    fun `Debug is the library's macro`() {
        val std = ExpansionContext(crateReplacement = "::std")
        val struct = expander.expandDerive(Library.std("Debug"), "#[derive(Debug)] pub struct Point<T> { x: u8, y: T }", std) as ExpansionResult.Expanded
        assertSameTokens(
            "impl<T> ::std::fmt::Debug for Point<T> where T: ::std::fmt::Debug, { " +
                "fn fmt(&self, __formatter: &mut ::std::fmt::Formatter<'_>) -> ::std::fmt::Result { match self { " +
                "Self { x: __field_0, y: __field_1, } => return ::std::fmt::derived::last(::std::fmt::derived::next(" +
                "::std::fmt::derived::first(__formatter, \"Point\", \"x\", __field_0), __formatter, \"y\", __field_1), __formatter, true), } } }",
            struct.text,
        )
        assertEquals("derive_debug", struct.rule!!.builtinName)
        val name = struct.text.indexOf("Point")
        assertEquals(MappedOffset(ExpansionRangeMap.CALL, 28), struct.rangeMap.mapExpansionOffsetToSource(name))

        val enum = expander.expandDerive(Library.std("Debug"), "enum Shape { Dot, Line(u8, u8), Box { w: u8 }, Empty() }", std)
        assertSameTokens(
            "impl ::std::fmt::Debug for Shape { fn fmt(&self, __formatter: &mut ::std::fmt::Formatter<'_>) -> ::std::fmt::Result { match self { " +
                "Self::Dot {} => return __formatter.write_str(\"Dot\"), " +
                "Self::Line(__field_0, __field_1, ) => return ::std::fmt::derived::last(::std::fmt::derived::next(" +
                "::std::fmt::derived::first(__formatter, \"Line\", \"\", __field_0), __formatter, \"\", __field_1), __formatter, false), " +
                "Self::Box { w: __field_0, } => return ::std::fmt::derived::last(::std::fmt::derived::first(__formatter, \"Box\", \"w\", __field_0), __formatter, true), " +
                "Self::Empty() => return __formatter.write_str(\"Empty\"), } } }",
            enum.toString(),
        )
        val unit = expander.expandDerive(Library.std("Debug"), "struct Unit;", std)
        assertTrue(unit.toString(), unit.toString().contains("match self { Self {} => return __formatter.write_str(\"Unit\"), }"))
        val never = expander.expandDerive(Library.std("Debug"), "enum Never {}", std)
        assertTrue(never.toString(), never.toString().contains("match *self { }"))
    }

    @Test
    fun `Debug keeps the type's own bounds`() {
        // `tests/language/macros/corners`: a `>=` and a `>>=` end a parameter's bounds and start its default.
        val std = ExpansionContext(crateReplacement = "__std")
        val tight = expander.expandDerive(Library.std("Debug"), "struct Tight<T: Into<u8>= u8, U: Into<Option<T>>= T>(T, U);", std)
        assertTrue(
            tight.toString(),
            tight.toString().startsWith("impl<T: Into<u8>, U: Into<Option<T>>> __std::fmt::Debug for Tight<T, U> where T: __std::fmt::Debug, U: __std::fmt::Debug, {"),
        )
        val bounded = expander.expandDerive(
            Library.std("Debug"), "struct Each<'a, I: Iterator, const N: usize> where I::Item: Clone { all: [&'a I::Item; N], next: Option<I> }", std,
        )
        assertTrue(
            bounded.toString(),
            bounded.toString().startsWith(
                "impl<'a, I: Iterator, const N: usize> __std::fmt::Debug for Each<'a, I, N> where I: __std::fmt::Debug, " +
                    "I::Item: __std::fmt::Debug, I::Item: Clone {",
            ),
        )
    }

    @Test
    fun `the compiler's own derives are impls with the parameters' bounds`() {
        assertEquals("impl Clone for Unit {}", builtin("Clone", "#[derive(Clone)] struct Unit;"))
        assertEquals("impl<T> Clone for Wrapper<T> where T: Clone, {}", builtin("Clone", "pub struct Wrapper<T>(pub T);"))
        assertEquals(
            "impl<'a, T: Bound + 'a, const N: usize, U> PartialEq for Wide<'a, T, N, U> where T: PartialEq, U: PartialEq, " +
                "T::Item: PartialEq, U: Other {}",
            builtin("PartialEq", "#[derive(PartialEq)]\npub struct Wide<'a, T: Bound + 'a, const N: usize = 3, U = u8> where U: Other {\n    a: &'a T,\n    b: [U; N],\n    c: Vec<T::Item>,\n}"),
        )
        assertEquals(
            "impl<T> Hash for Pair<T> where T: Hash, T: Copy {}",
            builtin("Hash", "struct Pair<T>(T, T) where T: Copy;"),
        )
        assertEquals("impl<K, V> Ord for Entry<K, V> where K: Ord, V: Ord, {}", builtin("Ord", "enum Entry<K, V> { Empty, Full(K, V) }"))
        // The path of a derive counts by its last name.
        assertEquals("impl Copy for A {}", builtin("core::marker::Copy", "struct A;"))
    }

    @Test
    fun `a derive_where and an enum's Default ask nothing of the parameters`() {
        val unbounded = BuiltinDerives.Options(isBounded = false, hasMethods = false)
        assertEquals("impl<T> Clone for Shared<T> {}", builtin("Clone", "#[derive_where(Clone)] struct Shared<T>(Rc<T>);", unbounded))
        assertEquals("impl<T: Bound> Clone for Shared<T> where T: Other {}", builtin("Clone", "struct Shared<T: Bound>(Rc<T>) where T: Other;", unbounded))
        assertEquals("impl<T> Default for Maybe<T> {}", builtin("Default", "enum Maybe<T> { #[default] None, Some(T) }"))
        assertEquals("impl<T> Default for Holder<T> where T: Default, {}", builtin("Default", "struct Holder<T> { it: T }"))
    }

    @Test
    fun `the impl names the trait as the caller says, and has its methods`() {
        val options = BuiltinDerives.Options(traitPath = "::core::clone::Clone")
        assertEquals(
            "impl<T> ::core::clone::Clone for A<T> where T: ::core::clone::Clone, {\n    fn clone(&self) -> Self { loop {} }\n}",
            BuiltinDerives.expand("Clone", "struct A<T>(T);", options)!!.text,
        )
        val methods = mapOf(
            "Copy" to "impl Copy for A {}",
            "Eq" to "impl Eq for A {}",
            "Default" to "impl Default for A {\n    fn default() -> Self { loop {} }\n}",
            "Drop" to "impl Drop for A {\n    fn drop(&mut self) {}\n}",
            "PartialEq" to "impl PartialEq for A {\n    fn eq(&self, other: &Self) -> bool { loop {} }\n}",
            "PartialOrd" to "impl PartialOrd for A {\n    fn partial_cmp(&self, other: &Self) -> ::core::option::Option<::core::cmp::Ordering> { loop {} }\n}",
            "Ord" to "impl Ord for A {\n    fn cmp(&self, other: &Self) -> ::core::cmp::Ordering { loop {} }\n}",
            "Hash" to "impl Hash for A {\n    fn hash<H: ::core::hash::Hasher>(&self, state: &mut H) {}\n}",
        )
        for ((trait, impl) in methods) assertEquals(impl, MacroExpander.builtinDeriveImpl(trait, "struct A;"))
    }

    @Test
    fun `the impl's names map to the type`() {
        val item = "#[derive(Clone)] struct Holder<T: Bound> where T: Other { it: T }"
        val result = BuiltinDerives.expand("Clone", item)!!
        assertEquals(MappedOffset(ExpansionRangeMap.CALL, item.indexOf("Holder")), result.rangeMap.mapExpansionOffsetToSource(result.text.indexOf("Holder")))
        assertEquals(MappedOffset(ExpansionRangeMap.CALL, item.indexOf("Bound")), result.rangeMap.mapExpansionOffsetToSource(result.text.indexOf("Bound")))
        assertEquals(MappedOffset(ExpansionRangeMap.CALL, item.indexOf("Other")), result.rangeMap.mapExpansionOffsetToSource(result.text.indexOf("Other")))
        assertNull(result.rangeMap.mapExpansionOffsetToSource(result.text.indexOf("Clone")))
    }

    @Test
    fun `only the compiler's traits and only types have such an impl`() {
        assertTrue(BuiltinDerives.isBuiltin("Clone"))
        assertTrue(BuiltinDerives.isBuiltin("std::cmp::PartialOrd"))
        assertFalse(BuiltinDerives.isBuiltin("Debug"))
        assertNull(MacroExpander.builtinDeriveImpl("Debug", "struct A;"))
        assertNull(MacroExpander.builtinDeriveImpl("Clone", "fn f() {}"))
        assertNull(MacroExpander.builtinDeriveImpl("Clone", "struct A {"))
        assertNull(MacroExpander.builtinDeriveImpl("Clone", "union U { a: u8 }"))
        // A loose trait of the library is derived too, once the caller has found that the path names one.
        assertEquals(
            "impl<T> rust::LooseEq for A<T> where T: rust::LooseEq, {}",
            BuiltinDerives.expandFor("rust::LooseEq", "#[derive(rust::LooseEq)] struct A<T>(T);")!!.text,
        )
    }
}
