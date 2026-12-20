package com.anthropic.rattle.ide.rattle.parser

import com.anthropic.rattle.ide.rattle.psi.*
import com.intellij.psi.PsiElement

/**
 * The cases of the compiler's own syntax tests, `rattle/compiler/syntax/tests/src/{expressions,patterns,items,
 * literals}.rt`, with the same expected texts: the kind of a node and the text of each of its parts.
 *
 * Where the tree of the plugin differs on purpose, the expected text says what the plugin has, with a comment:
 * a lone name in a pattern is a binding, and parentheses are nodes (they are looked through here).
 *
 * Not here, because the plugin does not do what they test: the cases with `//` or a quote in an AnTT comment
 * inside a clause or a `prove!` (the tokens of AnTT text are those of the Rattle lexer), the characters that a
 * file may not hold, the rule that AnTT text of several lines starts below its brace, and the limit on the
 * length of a file.
 */
class RattleCompilerSyntaxTest : RattleSyntaxTestCase() {
    private fun show(kind: String, vararg parts: PsiElement?): String =
        kind + parts.filterNotNull().joinToString("") { " [${it.text}]" }

    private fun showText(kind: String, vararg parts: String?): String =
        kind + parts.filterNotNull().joinToString("") { " [$it]" }

    /** The compiler has no node for parentheses: `(a)` is just `a`. */
    private fun unwrap(expr: RattleExpr?): RattleExpr? = if (expr is RattleParenExpr) unwrap(expr.expr) else expr

    private fun showExpr(whole: RattleExpr): String = when (val expr = unwrap(whole)!!) {
        is RattleBinaryExpr ->
            show(if (expr.isAssignment || expr.isCompoundAssignment) "Assign" else "Binary", unwrap(expr.left), unwrap(expr.right))
        is RattleRangeExpr -> show("Range", expr.start, expr.end)
        is RattleCastExpr -> show("Cast", expr.expr, expr.typeRef)
        is RattleUnaryExpr -> show(if (expr.isDeref) "Deref" else "Unary", expr.expr)
        is RattleBorrowExpr -> show(if (expr.isRaw) "RawBorrow" else "Borrow", expr.expr)
        is RattleLetExpr -> show("Let", expr.pat, expr.expr)
        is RattleCallExpr -> show("Call", expr.callee, expr.args.first())
        is RattleMethodCallExpr -> show("MethodCall", expr.receiver, expr.nameIdentifier)
        is RattleFieldExpr -> show("Field", expr.receiver, expr.fieldNameElement)
        is RattleIndexExpr -> show("Index", expr.base, expr.index)
        is RattleTryExpr -> show("Try", expr.expr)
        is RattleAwaitExpr -> show("Await", expr.expr)
        is RattleStructLiteral -> show("Struct", expr.path, expr.fields.first().expr, expr.base)
        is RattleTupleExpr -> show("Tuple", expr.exprs.first())
        is RattleArrayExpr -> show("Repeat", expr.repeatValue, expr.repeatCount)
        is RattleClosureExpr ->
            if (expr.isAsync) showText("AsyncClosure", expr.text.removePrefix("async").trim()) else show("Closure", expr.body)
        is RattleMacroExpr -> {
            val call = expr.macroCall!!
            val body = call.contractBody!!
            showText("GhostMacro", call.path!!.text, body.innerRange().substring(body.text))
        }
        is RattleIfExpr -> show("If", expr.condition, expr.thenBlock, expr.elseBranch?.let { it.ifExpr ?: it.block })
        is RattleMatchExpr -> show("Match", expr.scrutinee, expr.arms[1].guard?.expr, expr.arms[1].expr)
        is RattleWhileExpr -> show("While", expr.condition, expr.block)
        is RattleForExpr -> show("For", expr.pat, expr.iterable, expr.block)
        is RattleBlockExpr -> if (expr.isAsync) show("Async", expr.block) else error("no test shows a plain block")
        is RattleDoFinallyExpr -> show("DoFinally", expr.block, expr.finallyBlock)
        is RattleBreakExpr -> show("Break", expr.expr)
        else -> error("no test shows ${expr.javaClass.simpleName}")
    }

    private fun checkExpr(source: String, expected: String) = assertEquals(source, expected, showExpr(expr(source)))

    fun testPrecedence() {
        checkExpr("a = b += c..d", "Assign [a] [b += c..d]")
        checkExpr("a..=b || c", "Range [a] [b || c]")
        checkExpr("..a", "Range [a]")
        checkExpr("a || b && c", "Binary [a] [b && c]")
        checkExpr("a && b == c", "Binary [a] [b == c]")
        checkExpr("a < b | c", "Binary [a] [b | c]")
        checkExpr("a | b ^ c", "Binary [a] [b ^ c]")
        checkExpr("a ^ b & c", "Binary [a] [b & c]")
        checkExpr("a & b >> c", "Binary [a] [b >> c]")
        checkExpr("a << b - c", "Binary [a] [b - c]")
        checkExpr("a + b % c", "Binary [a] [b % c]")
        checkExpr("a - b - c", "Binary [a - b] [c]")
        checkExpr("a * b as u8", "Binary [a] [b as u8]")
        checkExpr("-a as *const Vec<Vec<u8>>", "Cast [-a] [*const Vec<Vec<u8>>]")
        checkExpr("!a.b?", "Unary [a.b?]")
        checkExpr("(a + b) * c", "Binary [a + b] [c]")
        checkExpr("(let A(a) = b == c && d)", "Binary [let A(a) = b == c] [d]")
    }

    fun testTokensThatSplit() {
        checkExpr("&&a", "Borrow [&a]")
        checkExpr("a.0.1", "Field [a.0] [1]")
        checkExpr("1..2", "Range [1] [2]")
        checkExpr("1.5e-3-1", "Binary [1.5e-3] [1]")
        checkExpr("1usize-1", "Binary [1usize] [1]")
        checkExpr("0x1e-1", "Binary [0x1e] [1]")
        checkExpr("|| a || b", "Closure [a || b]")
    }

    fun testWordsThatAreOnlySometimesKeywords() {
        checkExpr("&raw const a", "RawBorrow [a]")
        checkExpr("&raw", "Borrow [raw]")
        checkExpr("&pin mut a", "Borrow [a]")
        checkExpr("*pin.a", "Deref [pin.a]")
    }

    fun testSuffixesAndPrimaries() {
        checkExpr("<A as B<C>>::f::<u8>(a, b,)", "Call [<A as B<C>>::f::<u8>] [a]")
        checkExpr("a.b.f::<u8>()", "MethodCall [a.b] [f]")
        checkExpr("a[b..]", "Index [a] [b..]")
        checkExpr("a.await?", "Try [a.await]")
        checkExpr("S { a, b: 1, ..c }", "Struct [S] [a] [c]")
        checkExpr("(a,)", "Tuple [a]")
        checkExpr("[a; 2]", "Repeat [a] [2]")
        checkExpr("move |a: u8, &b| -> u8 ensures { x } { a }", "Closure [{ a }]")
    }

    /** `prove! { term }` ends where AnTT ends the term, and the statement ends with it: `*a = 1` is the next one. */
    fun testProveEndsWhereAnttEndsItsTerm() {
        fun check(source: String, expected: String) {
            val statements = statements(source)
            assertEquals(source, expected, showExpr((statements[0] as RattleExprStmt).expr!!))
            assertEquals(source, "*a = 1", statements[1].text)
        }
        check("prove! { x' ≡ b'}' } *a = 1", "GhostMacro [prove] [ x' ≡ b'}' ]")
        check("prove! { b'\\\"' ≡ b'{' } *a = 1", "GhostMacro [prove] [ b'\\\"' ≡ b'{' ]")
        // Without a closing quote it is a name, so a brace or a comment can follow.
        check("prove! {b'} *a = 1", "GhostMacro [prove] [b']")
        check("prove! {\n b' -- }\n } *a = 1", "GhostMacro [prove] [\n b' -- }\n ]")
        check("prove! {\n b'\\ -- }\n } *a = 1", "GhostMacro [prove] [\n b'\\ -- }\n ]")
        check("prove! {\n (b')-- }\n } *a = 1", "GhostMacro [prove] [\n (b')-- }\n ]")
        // A comment can still start there.
        check("prove! {\n ..-- }\n } *a = 1", "GhostMacro [prove] [\n ..-- }\n ]")
    }

    fun testBlocks() {
        checkExpr("if a == b { c } else if d {} - 1", "If [a == b] [{ c }] [if d {}]")
        checkExpr("unsafe { a }.f()", "MethodCall [unsafe { a }] [f]")
        checkExpr("match a { A => {} (b, c) if d => e }", "Match [a] [d] [e]")
        checkExpr("'a: while f(S {}) {}", "While [f(S {})] [{}]")
        checkExpr("for a in b.. {}", "For [a] [b..] [{}]")
        checkExpr("async move { a }", "Async [{ a }]")
        checkExpr("async move |a| b", "AsyncClosure [move |a| b]")
        checkExpr("async || { a }", "AsyncClosure [|| { a }]")
        checkExpr("do { a } finally { b }", "DoFinally [{ a }] [{ b }]")
        checkExpr("break 'a b", "Break [b]")
    }

    // ---- patterns and types ---------------------------------------------------------------------------------------

    private fun showPat(pat: RattlePat): String = when (pat) {
        is RattlePatParen -> showPat(pat.pat!!)
        is RattlePatMacro -> show("Macro", pat.macroCall?.path)
        is RattlePatWild -> "Wildcard"
        is RattlePatRest -> "Rest"
        is RattlePatPath -> show("Path", pat.path)
        is RattlePatBinding -> {
            val sub = pat.subPat
            if (sub == null) show("Binding", pat.nameIdentifier) else showText("At", pat.text.substringBefore('@').trim(), sub.text)
        }
        is RattlePatLiteral -> show("Literal", pat.literal)
        is RattlePatRange -> show("Range", pat.start, pat.end)
        is RattlePatRef -> show("Reference", pat.pat)
        is RattlePatTuple -> show("Tuple", pat.pats.first())
        is RattlePatSlice -> show("Slice", pat.pats[1])
        is RattlePatOr -> show("Or", pat.pats[1])
        is RattlePatTupleStruct -> show("Variant", pat.path, pat.pats.first())
        is RattlePatStruct -> show("Struct", pat.path, pat.fields.first().fieldNameElement, pat.fields.first().pat)
        else -> error("no test shows ${pat.javaClass.simpleName}")
    }

    private fun showType(type: RattleTypeRef): String = when (type) {
        is RattlePathType -> show("Path", type.path?.referenceNameElement)
        is RattleRefType -> show("Reference", type.typeRef)
        is RattlePtrType -> show("Pointer", type.typeRef)
        is RattleSliceType -> show("Slice", type.typeRef)
        is RattleArrayType -> show("Array", type.typeRef)
        is RattleTupleType -> show("Tuple", type.typeRefs.first())
        is RattleFnPtrType -> show("Fn", type.params.first().typeRef, type.retType?.typeRef)
        is RattleDynType -> "Dyn"
        is RattleImplType -> "Impl"
        is RattleMacroType -> show("Macro", type.macroCall?.path)
        is RattleNeverType -> "Never"
        is RattleInferType -> "Inferred"
        else -> error("no test shows ${type.javaClass.simpleName}")
    }

    private fun checkPat(source: String, expected: String) = assertEquals(source, expected, showPat(pat(source)))

    private fun checkType(source: String, expected: String) = assertEquals(source, expected, showType(type(source)))

    fun testPatterns() {
        // the compiler has `Path [a]` here: to it a lone name is a path until it is resolved, to the plugin a binding
        checkPat("(a)", "Binding [a]")
        checkPat("pin mut a", "Binding [a]")
        checkPat("ref a @ -1..=B", "At [ref a] [-1..=B]")
        checkPat("b'a'..=b'z'", "Range [b'a'] [b'z']")
        checkPat("&&mut a", "Reference [&mut a]")
        checkPat("(..)", "Tuple [..]")
        checkPat("[a, b @ ..]", "Slice [b @ ..]")
        checkPat("A | B(_)", "Or [B(_)]")
        checkPat("A::B(c, ..)", "Variant [A::B] [c]")
        checkPat("S { mut a, .. }", "Struct [S] [a] [mut a]")
        checkPat("S { a: _ }", "Struct [S] [a] [_]")
    }

    fun testTypes() {
        checkType("<<A as B>::C>::D<'a, 4, E = F>", "Path [D]")
        checkType("&&'a pin mut A", "Reference [&'a pin mut A]")
        checkType("*mut [A]", "Pointer [[A]]")
        checkType("&impl A<B = impl C>", "Reference [impl A<B = impl C>]")
        checkType("[A; N]", "Array [A]")
        checkType("(A,)", "Tuple [A]")
        checkType("for<'a> unsafe fn(&'a A) -> !", "Fn [&'a A] [!]")
        checkType("dyn Fn(A) -> B + Send + 'a", "Dyn")
    }

    // ---- items ----------------------------------------------------------------------------------------------------

    private fun showItem(item: PsiElement): String = when (item) {
        is RattleFnItem -> {
            val clause = item.contractClauses.firstOrNull()?.contractBody
            showText("Function", item.name, clause?.let { it.innerRange().substring(it.text) }, item.block?.text)
        }
        is RattleStructItem -> showText("Struct", item.name)
        is RattleEnumItem -> showText("Enum", item.name, item.variants[1].name)
        is RattleTraitItem -> show("Trait", item.nameIdentifier, item.members.first())
        is RattleImplItem -> show("Impl", item.typeRef, item.members.first())
        is RattleMacroDef -> showText("MacroRules", item.name)
        is RattleMacroItem -> show("Macro", item.macroCall?.path)
        is RattleTypeAliasItem -> showText("TypeAlias", item.name)
        is RattleConstItem -> show("Const", item.nameIdentifier, item.typeRef)
        is RattleStaticItem -> show("Static", item.nameIdentifier, item.typeRef)
        is RattleModItem -> showText("Module", item.name)
        is RattleExternBlock -> show("Extern", item.abiElement, item.members.first())
        is RattleExternCrateItem -> showText("ExternCrate", item.crateName)
        is RattleGhostItem -> showText("Ghost", item.name)
        is RattleGhostUseItem -> show("GhostUse", item)
        is RattleUseItem -> show("Use", item.useTree)
        is RattleAttribute -> showText("InnerAttribute", item.name)
        else -> error("no test shows ${item.javaClass.simpleName}")
    }

    private fun checkItems(text: String, expected: String) {
        val file = parseValid(text)
        val shown = file.children.filter { it is RattleItem || it is RattleAttribute }.joinToString("") { showItem(it) + ";" }
        assertEquals(text, expected, shown)
    }

    fun testItems() {
        checkItems("#![a] use b::{c as _, d::*};", "InnerAttribute [a];Use [b::{c as _, d::*}];")
        checkItems("pub(crate) const unsafe fn f(&'a mut self) { b'}' }", "Function [f] [{ b'}' }];")
        checkItems(
            "struct A(pub (u8, u8)); struct B { pin a: A, ghost b: { x } } struct C<T>(T) where T: D;",
            "Struct [A];Struct [B];Struct [C];",
        )
        checkItems("enum A { B = 1, C(u8), D { a: u8 } }", "Enum [A] [C];")
        checkItems("trait A: B { ghost c: { x }; }", "Trait [A] [ghost c: { x };];")
        checkItems("impl<T> !A for *mut T { type B = u8; }", "Impl [*mut T] [type B = u8;];")
        checkItems(
            "type A<'a>: B where T: 'a; type C<T> where T: D = E<F<'_> = T> where T: G;",
            "TypeAlias [A];TypeAlias [C];",
        )
        checkItems("const A: u8 = 1; static mut B: u8 = 2; mod c;", "Const [A] [u8];Static [B] [u8];Module [c];")
    }

    fun testExternBlocks() {
        checkItems(
            "unsafe extern \"C\" { safe fn f(a: u8) ensures { x }; }",
            "Extern [\"C\"] [safe fn f(a: u8) ensures { x };];",
        )
        checkItems(
            "#[a = \"b\"] extern \"Rust\" { pub type T: Drop + Send; }",
            "Extern [\"Rust\"] [pub type T: Drop + Send;];",
        )
        // an `extern` block names its ABI
        val file = parse("extern {} extern \"C\" { fn f(); }")
        assertEquals(listOf("ABI expected at 6"), errorsOf(file))
        assertEquals(2, file.items.size)
    }

    fun testSafeIsAKeywordOnlyAsAModifier() {
        val items = parseValid("pub safe fn a(); safe static B: u8; unsafe fn safe(); safe!();").items
        assertTrue((items[0] as RattleFnItem).isSafe && !(items[0] as RattleFnItem).isUnsafe)
        assertNotNull((items[1] as RattleStaticItem).word("safe"))
        assertTrue(!(items[2] as RattleFnItem).isSafe && (items[2] as RattleFnItem).isUnsafe)
        assertEquals("safe", (items[2] as RattleFnItem).name)
        assertEquals("safe", (items[3] as RattleMacroItem).macroCall?.macroName)
    }

    fun testAsmIsAKeywordOnlyBeforeFn() {
        val items = parseValid("asm fn a() -> u8 for \"x\" { body } { 1 } fn asm() {} asm!();").items
        assertTrue((items[0] as RattleFnItem).isAsm && !(items[0] as RattleFnItem).isSafe)
        assertEquals("{ 1 }", (items[0] as RattleFnItem).block?.text)
        assertFalse((items[1] as RattleFnItem).isAsm)
        assertTrue(items[2] is RattleMacroItem)
    }

    fun testExternFunctions() {
        val text = "const extern \"C\" fn a() {} pub unsafe extern \"D\" fn b() {} fn c() {}"
        checkItems(text, "Function [a] [{}];Function [b] [{}];Function [c] [{}];")
        val items = parseValid(text).items.map { it as RattleFnItem }
        assertTrue(items[0].isConst && items[1].isUnsafe)
        assertEquals(listOf("C", "D", null), items.map { it.abi })
    }

    fun testExternFunctionTypes() {
        val items = parseValid("type A = extern \"C\" fn(); type B = for<'a> unsafe extern \"D\" fn(&'a u8) -> u8;").items
        assertEquals(listOf("C", "D"), items.map { ((it as RattleTypeAliasItem).typeRef as RattleFnPtrType).abi })
    }

    fun testAnExternFunctionNamesItsAbi() {
        assertEquals(1, errorsOf(parse("extern fn f() {}")).size)
        assertEquals(1, errorsOf(parse("type F = extern fn();")).size)
    }

    fun testAnAttributeMayBeNamedUnsafe() {
        val function = parseValid("#[unsafe(no_mangle)] #[unsafe(export_name = \"g\")] fn f() {}").items.single() as RattleFnItem
        assertEquals(listOf("unsafe", "unsafe"), function.attributes.map { it.name })
        assertEquals(listOf("(no_mangle)", "(export_name = \"g\")"), function.attributes.map { it.tokenTree?.text })
    }

    fun testNamesTheForeignFormsThatItLacks() {
        // the compiler has no `...` either
        assertTrue(errorsOf(parse("extern \"C\" { fn f(a: u8, ...); }")).isNotEmpty())
        assertTrue(errorsOf(parse("extern \"C\" { fn f(a: u8, rest: ...); }")).isNotEmpty())
        assertEquals(listOf("'{' expected at 6"), errorsOf(parse("impl A fn f() {}")))
    }

    fun testGoesOnAfterAnError() {
        fun itemsAfterErrors(text: String): List<String?> {
            val file = parse(text)
            assertTrue(text, errorsOf(file).isNotEmpty())
            return file.items.map { (it as? RattleNamedElement)?.name }
        }
        assertEquals(listOf("a"), itemsAfterErrors("mod a { mod b {"))
        assertEquals(listOf("f", "a"), itemsAfterErrors("#[a] pub fn f(a b) {} mod a;"))
        assertEquals(listOf("a"), itemsAfterErrors("} mod a;"))
        assertEquals(listOf(null, "a"), itemsAfterErrors("impl A { fn () {} } mod a;"))
        assertEquals(listOf("f", "S"), itemsAfterErrors("fn f(a: [u8; 4], b: impl X, c d) {} struct S;"))
        // an expression that is no statement breaks only its own statement
        assertEquals(listOf("f", "a"), itemsAfterErrors("fn f() { + } mod a;"))
    }

    fun testAClauseEndsWhereAnttEndsIt() {
        fun check(text: String) = checkItems("fn f() ensures {$text};", "Function [f] [$text];")
        check("\n a {- 6\" -} -- \" }} requires { False\n")
        check(" P a--b ")
        check(" P {- a -- b {- } -} -} ")
        check("\n P (--}\n) ")
        check(" \"}\\\"\" b'}' b'\\'' x' «}» ")
    }

    fun testAnItemInABodyEndsWhereItWouldInAFile() {
        for (item in listOf(
            "use a::{b, c};",
            "const A: S = if b { S { c } } else { d };",
            "#[derive(Clone)] pub(crate) struct S([u8; 2]);",
            "struct spec {}",
            "const fn f<const N: usize>() -> A<{ N }, { 1 }> where T: B, {}",
            "unsafe fn f() requires { a } total_if { b } ensures c { d } {}",
            "impl<const N: usize> A for *const B {}",
            // a name in an item in a body starts no clause
            "macro_rules! spec {}",
            "impl<T> always {}",
            "impl A<fn()> for canceled {}",
            "fn f() -> &'a mut a::spec {}",
            "fn f() -> &'a spec {}",
            "fn f() -> spec spec { a } {}",
            "extern \"C\" fn f() -> ! where T: 'a spec { a } {}",
        )) {
            val statements = statements("$item{}")
            assertEquals(item, 2, statements.size)
            assertTrue(item, statements[0] is RattleItem)
            assertEquals(item, item, statements[0].text)
        }
    }

    fun testAHintIsAnAttributeOfWhatItStandsBefore() {
        val statements = statements("#[allow(a)] #[clippy::b] let x = S { #[warn(c)] y: #[inline] |#[deny(d)] z| z };")
        val let = statements.single() as RattleLetStmt
        assertEquals(listOf("allow", "b"), let.attributes.map { it.name })
        val field = let.find<RattleStructLiteralField>()
        assertEquals(listOf("warn"), field.attributes.map { it.name })
        val closure = field.expr as RattleClosureExpr
        assertEquals(listOf("inline"), closure.attributes.map { it.name })
        assertEquals(listOf("deny"), closure.valueParams.single().attributes.map { it.name })
    }

    fun testOnlyAFunctionTypeNamesItsInputs() {
        val alias = parseValid("type F = fn(a: u8, _: u8);").items.single() as RattleTypeAliasItem
        assertEquals(listOf("a", "_"), (alias.typeRef as RattleFnPtrType).params.map { it.nameElement?.text })
        assertTrue(errorsOf(parse("type T = (a: u8,);")).isNotEmpty())
    }

    fun testABodyHasNoBracesInCommentsOrRawStrings() {
        for (inside in listOf("/* } /* } */ \" */", "r\"\\\"; \"}\"", "br#\"\"}\"#", "for_r(\"\\\"}\")")) {
            val items = parseValid("fn f() { $inside } fn g() {}").items
            assertEquals(inside, 2, items.size)
        }
    }

    fun testManyClausesFitOnALine() {
        val file = parseValid("fn f() ${"requires { a } ".repeat(20_000)};")
        assertEquals(20_000, (file.items.single() as RattleFnItem).contractClauses.size)
    }

    // ---- literals -------------------------------------------------------------------------------------------------

    private fun showLiteral(source: String): String {
        val literal = expr(source) as RattleLitExpr
        val suffix = literal.suffix.orEmpty()
        return when (literal.kind) {
            RattleLiteralKind.BOOL -> literal.booleanValue.toString()
            RattleLiteralKind.INTEGER -> "${literal.integerValue} $suffix"
            RattleLiteralKind.FLOAT -> "float ${literal.text.removeSuffix(suffix)} $suffix"
            RattleLiteralKind.C_STRING -> (if (literal.isRaw) "raw c " else "c ") + literal.quotedText
            else -> (if (literal.isRaw) "raw " else "") + literal.quotedText
        }
    }

    fun testLiterals() {
        assertEquals("false", showLiteral("false"))
        assertEquals("255 u8", showLiteral("0x__fF_u8"))
        assertEquals("5 i8", showLiteral("0b101i8"))
        assertEquals("float 1_0.5e-3 f32", showLiteral("1_0.5e-3f32"))
        assertEquals("float 1e_3 ", showLiteral("1e_3"))
        assertEquals("1 e_", showLiteral("1e_"))
        assertEquals("\\'", showLiteral("b'\\''"))
        assertEquals("≤", showLiteral("'≤'"))
        assertEquals("a\\\"\\\\", showLiteral("\"a\\\"\\\\\""))
        assertEquals("raw \\", showLiteral("r\"\\\""))
        assertEquals("raw \"#}", showLiteral("br##\"\"#}\"##"))
        assertEquals("raw ", showLiteral("r#\"\"#"))
        assertEquals("c a\\\"", showLiteral("c\"a\\\"\""))
        assertEquals("raw c \"}", showLiteral("cr#\"\"}\"#"))
        assertEquals("float 1_0. ", showLiteral("1_0."))
        assertEquals(RattleLiteralKind.BYTE, (expr("b'a'") as RattleLitExpr).kind)
        assertEquals(RattleLiteralKind.BYTE_STRING, (expr("b\"a\"") as RattleLitExpr).kind)
        assertNull((expr("0x_") as RattleLitExpr).integerValue)
    }

    fun testAFloatCanEndInItsPoint() {
        for (text in listOf("1..2", "1.max(2)", "1u8. max(2)", "a.0.\n b()")) statements(text)
    }
}
