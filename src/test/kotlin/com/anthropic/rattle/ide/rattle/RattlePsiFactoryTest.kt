package com.anthropic.rattle.ide.rattle

import com.anthropic.rattle.ide.rattle.psi.*
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** Texts parsed as one kind of thing, which is how the expansion of a macro becomes a tree. */
class RattlePsiFactoryTest : BasePlatformTestCase() {
    fun testTextsParsedAsOneKindOfThing() {
        val factory = RattlePsiFactory(project)

        val expression = factory.parseExpression("a + b * 2")
        assertTrue(expression.element is RattleBinaryExpr)
        assertEquals("a + b * 2", expression.element?.text)
        assertEquals(expression.prefixLength, expression.element!!.textRange.startOffset)
        assertNull(factory.parseExpression("a; b").element)
        assertNull(factory.parseExpression("a +").element)
        assertTrue(factory.parseExpression("x // why\n").element is RattlePathExpr)

        val type = factory.parseType("&'a [Vec<u8>]")
        assertTrue(type.element is RattleRefType)
        assertEquals(type.prefixLength, type.element!!.textRange.startOffset)
        assertNull(factory.parseType("u8, u8").element)

        val pattern = factory.parsePattern("Some(x) | None")
        assertTrue(pattern.element is RattlePatOr)
        assertNull(factory.parsePattern("x = 1").element)

        val statements = factory.parseStatements("let x = 1;\nx + 1")
        assertEquals(listOf("let x = 1;", "x + 1"), statements.element?.statements?.map { it.text })
        assertEquals("x + 1", statements.element?.tailExpr?.text)
        assertEquals(statements.prefixLength, statements.element!!.statements.first().textRange.startOffset)

        val items = factory.parseItems("fn f() {}\nstruct S;")
        assertEquals(listOf("f", "S"), items.element!!.namedItems.map { it.name })
        assertEquals(0, items.prefixLength)

        assertEquals("name", factory.createIdentifier("name")?.text)
        assertNull(factory.createIdentifier("fn"))
        assertNull(factory.createIdentifier("a b"))
        assertEquals("'a", factory.createLifetime("'a")?.text)
        assertEquals("{ x ≤ 1 }", factory.createContractBody("{ x ≤ 1 }")?.text)
    }
}
