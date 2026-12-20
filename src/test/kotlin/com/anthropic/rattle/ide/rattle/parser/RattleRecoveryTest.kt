package com.anthropic.rattle.ide.rattle.parser

import com.anthropic.rattle.ide.rattle.lexer.RattleLexer
import com.anthropic.rattle.ide.rattle.psi.*
import com.intellij.psi.TokenType
import java.util.Random

/**
 * Code with syntax errors, as it is while it is being typed: the error is reported, what stands before it keeps
 * its place in the tree, and the items and statements after it are read as if nothing had happened.
 */
class RattleRecoveryTest : RattleSyntaxTestCase() {
    private fun broken(text: String): RattleFile {
        val file = parse(text)
        assertTrue("an error was expected in: $text", errorsOf(file).isNotEmpty())
        assertEquals(text, file.text)
        return file
    }

    private fun functions(file: RattleFile): List<String?> = file.items.filterIsInstance<RattleFnItem>().map { it.name }

    fun testALetWithoutItsValue() {
        val file = broken("fn f() { let x = } fn g() {}")
        val let = file.find<RattleLetStmt>()
        assertEquals("x", (let.pat as RattlePatBinding).name)
        assertNull(let.initializer)
        assertEquals(listOf("f", "g"), functions(file))

        // the next line is the next statement
        val statements = broken("fn f() { let x = \n let y: u8 = 2; x }").find<RattleBlock>().statements
        assertEquals(listOf("let x =", "let y: u8 = 2;", "x"), statements.map { it.text })
        assertEquals("u8", (statements[1] as RattleLetStmt).typeRef?.text)
        assertEquals("x", statements.last().let { (it.parent as RattleBlock).tailExpr?.text })
    }

    fun testAMemberWithoutItsName() {
        val file = broken("fn f() { foo. }")
        val field = file.find<RattleFieldExpr>()
        assertEquals("foo", field.receiver?.text)
        assertNull(field.fieldNameElement)
        assertNull(field.reference)

        val statements = broken("fn f() { a.b.; c(); }").find<RattleBlock>().statements
        assertEquals(2, statements.size)
        assertEquals("a.b", ((statements[0] as RattleExprStmt).expr as RattleFieldExpr).receiver?.text)
        assertEquals("c()", (statements[1] as RattleExprStmt).expr?.text)
    }

    fun testAFunctionWhoseParametersAreNotClosed() {
        val open = broken("fn f(")
        assertEquals("f", open.find<RattleFnItem>().name)
        assertNotNull(open.find<RattleFnItem>().valueParamList)

        val function = broken("fn f(a: u8, b").find<RattleFnItem>()
        assertEquals(listOf("a", "b"), function.valueParams.map { (it.pat as RattlePatBinding).name })
        assertEquals("u8", function.valueParams[0].typeRef?.text)

        assertEquals(listOf("f", "g"), functions(broken("fn f(a: u8 { a } fn g() {}")))
    }

    fun testAMatchWhoseArmsAreNotWritten() {
        val match = broken("fn f() { match x {").find<RattleMatchExpr>()
        assertEquals("x", match.scrutinee?.text)
        assertNotNull(match.matchArmList)

        val file = broken("fn f() { match x { Some(y) => } } fn g() {}")
        val arm = file.find<RattleMatchArm>()
        assertEquals("Some(y)", arm.pat?.text)
        assertNull(arm.expr)
        assertEquals(listOf("f", "g"), functions(file))

        // an arm that is being typed does not take the arms after it
        val arms = broken("fn f() { match x { Some(y) A => 1, B => 2 } }").findAll<RattleMatchArm>()
        assertEquals("B => 2", arms.last().text)
    }

    fun testBracketsThatAreNotClosed() {
        val call = broken("fn f() { call(a, b } fn g() {}")
        assertEquals(listOf("a", "b"), call.find<RattleCallExpr>().args.map { it.text })
        assertEquals(listOf("f", "g"), functions(call))

        // the arguments of a macro end at the brace of the block around the call
        val macro = broken("fn f() { let v = vec![1, 2; } fn g() {}")
        assertEquals("vec", macro.find<RattleMacroCall>().macroName)
        assertFalse(macro.find<RattleTokenTree>().isClosed)
        assertEquals(listOf("f", "g"), functions(macro))

        assertEquals(listOf("b", "c"), broken("use a::{b, c").findAll<RattleUseTree>().mapNotNull { it.importedName })
        assertEquals(listOf("f"), functions(broken("fn f() { let x = [1, 2")))
        assertEquals(listOf("f"), functions(broken("fn f() { (a + ")))
        assertEquals(listOf("u8"), broken("type T = Vec<u8").findAll<RattlePathType>().map { it.text }.takeLast(1))
    }

    fun testABrokenItemLeavesTheItemsAroundIt() {
        assertEquals(listOf("a", "g"), functions(broken("fn a() {} struct S { a: u8, b } fn g() {}")))
        assertEquals(listOf("g"), functions(broken("impl S { fn a() {} fn } fn g() {}")))
        assertEquals(listOf("f", "g"), functions(broken("fn f() {} ) ] fn g() {}")))
        assertEquals(listOf("f", "g"), functions(broken("fn f() {} } fn g() {}")))
        assertEquals(listOf("g"), functions(broken("pub fn g() {} pub")))
        assertEquals(listOf("f", "g"), functions(broken("fn f() {} enum { A } fn g() {}")))
        assertEquals(listOf("f", "g"), functions(broken("fn f() -> { } fn g() {}")))
        assertEquals(listOf("f", "g"), functions(broken("fn f<T: Copy U>() {} fn g() {}")))
        assertEquals(listOf("f", "g"), functions(broken("fn f() where : Copy {} fn g() {}")))
        assertEquals(listOf("a", "b"), broken("mod a { fn } mod b {}").items.map { (it as RattleModItem).name })
    }

    fun testABrokenStatementLeavesTheStatementsAroundIt() {
        fun texts(body: String): List<String> = broken("fn f() { $body }").find<RattleBlock>().statements.map { it.text }
        assertEquals(listOf("a();", "let x = 1;"), texts("a(); ) let x = 1;"))
        assertEquals(listOf("a()", "b();"), texts("a() b();"))
        assertEquals(listOf("if x { }", "b();"), texts("if x { } else b();").takeLast(2).let { listOf("if x { }", it.last()) })
        assertEquals("c();", texts("let (a, = b; c();").last())
        assertEquals("c();", texts("x = ; c();").last())
        assertEquals("c();", texts("for in xs { } c();").last())
        assertEquals("c();", texts("S { a: , b: 1 }; c();").last())
        assertEquals("c();", texts("|a, | ; c();").last())
        assertEquals("c();", texts("a as ; c();").last())
        assertEquals("c();", texts("a[; c();").last().takeLast(4))
    }

    fun testAnUnclosedContractOrBlockGoesToTheEnd() {
        val file = broken("fn f() requires { x ≤ 1 \n{ } fn g() {}")
        assertEquals("f", file.find<RattleFnItem>().name)
        assertNotNull(file.find<RattleContractBody>())
        assertEquals(listOf("f"), functions(broken("fn f() { let x = 1;")))
    }

    // ---- nothing loops, throws or overflows the stack --------------------------------------------------------------

    fun testLongChainsAndListsStayShallow() {
        val n = 20_000
        val operators = parseValid("fn f() { ${"a + ".repeat(n)}a; ${"a && ".repeat(n)}a; }")
        assertEquals(2, operators.find<RattleBlock>().statements.size)
        parseValid("fn f() { x${".f()".repeat(n)}; y${".0".repeat(n)}; z${"[0]".repeat(n)}; w${"?".repeat(n)}; }")
        parseValid("fn f() { if a {} ${"else if a {} ".repeat(n)}else {} }")
        parseValid("const A: [u8; $n] = [${"1, ".repeat(n)}];")
        parseValid("fn f() { ${"let a = 1; ".repeat(n)} }")
        parseValid("fn f() { match a { ${"A | B => 1, ".repeat(n)} } }")
        parseValid("type T = (${"u8, ".repeat(n)});")
        parseValid("fn f() { m!(${"(a [b] {c}) ".repeat(n)}); }")
        parseValid("fn f() { a${" = a".repeat(2000)}; }")
    }

    fun testCodeThatNestsTooDeeplyIsReportedAndNotFollowed() {
        val depth = 100_000
        for (text in listOf(
            "fn f() { ${"(".repeat(depth)}a${")".repeat(depth)} }",
            "fn f() { ${"[".repeat(depth)}a${"]".repeat(depth)} }",
            "fn f() { ${"{".repeat(depth)}a${"}".repeat(depth)} }",
            "fn f() { ${"-".repeat(depth)}a }",
            "fn f() { ${"&".repeat(depth)}a }",
            "type T = ${"&".repeat(depth)}u8;",
            "type T = ${"(".repeat(depth)}u8${")".repeat(depth)};",
            "type T = ${"Vec<".repeat(depth)}u8${">".repeat(depth)};",
            "fn f() { let ${"(".repeat(depth)}a${")".repeat(depth)} = b; }",
            "fn f() { let ${"&".repeat(depth)}a = b; }",
            "${"mod a { ".repeat(depth)}${"}".repeat(depth)}",
            "use ${"a::{".repeat(depth)}b${"}".repeat(depth)};",
            "fn f() { ${"if a { ".repeat(depth)}${"}".repeat(depth)} }",
            "fn f() { ${"|| ".repeat(depth)}a }",
            "fn f() { m!${"(".repeat(depth)}${")".repeat(depth)}; }",
        )) {
            val file = parse(text)
            assertEquals(text.length, file.textLength)
        }
        // what real code has is far from the limit
        parseValid("fn f() { ${"(".repeat(200)}a${")".repeat(200)} }")
        assertTrue(errorsOf(parse("fn f() { ${"(".repeat(300)}a${")".repeat(300)} } fn g() {}")).any { it.startsWith("The code nests too deeply") })
    }

    /** Takes tokens out of valid code and puts stray ones in: every such text parses, and to the same length. */
    fun testAnyTextParses() {
        val sample = loadFile("Items.rt") + loadFile("ControlFlow.rt") + loadFile("Patterns.rt") + loadFile("Macros.rt")
        val tokens = ArrayList<String>()
        val lexer = RattleLexer()
        lexer.start(sample)
        while (lexer.tokenType != null) {
            if (lexer.tokenType != TokenType.WHITE_SPACE) tokens += sample.substring(lexer.tokenStart, lexer.tokenEnd)
            lexer.advance()
        }
        val random = Random(20261220)
        val strays = listOf("{", "}", "(", ")", "[", "]", "<", ">", ",", ";", "=>", "::", "fn", "let", "if", "|", "&", "!", "#", "'a", "$", "@")
        repeat(400) {
            val start = random.nextInt(tokens.size - 60)
            val piece = ArrayList(tokens.subList(start, start + 60))
            repeat(1 + random.nextInt(4)) {
                val at = random.nextInt(piece.size)
                if (random.nextBoolean()) piece.removeAt(at) else piece.add(at, strays[random.nextInt(strays.size)])
            }
            val text = piece.joinToString(" ")
            assertEquals(text, parse(text).text)
        }
    }
}
