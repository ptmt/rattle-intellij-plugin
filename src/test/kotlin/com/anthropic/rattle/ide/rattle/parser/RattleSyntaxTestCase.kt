package com.anthropic.rattle.ide.rattle.parser

import com.anthropic.rattle.ide.rattle.psi.*
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.ParsingTestCase

/** Parses snippets without a project of files; the tests of the tree and of its accessors build on it. */
abstract class RattleSyntaxTestCase : ParsingTestCase("parser", "rt", RattleParserDefinition()) {
    override fun getTestDataPath(): String = "src/test/testData"

    override fun skipSpaces(): Boolean = true

    protected fun parse(text: String): RattleFile = createPsiFile("snippet", text) as RattleFile

    /** Parses code that must have no syntax error. */
    protected fun parseValid(text: String): RattleFile {
        val file = parse(text)
        assertEquals("errors in: $text", emptyList<String>(), errorsOf(file))
        return file
    }

    protected fun errorsOf(element: PsiElement): List<String> =
        PsiTreeUtil.findChildrenOfType(element, PsiErrorElement::class.java).map { "${it.errorDescription} at ${it.textOffset}" }

    /** The statements of `fn f() { [text] }`. */
    protected fun statements(text: String, valid: Boolean = true): List<RattleStmt> {
        val source = "fn f() { $text }"
        val file = if (valid) parseValid(source) else parse(source)
        return file.childOfType<RattleFnItem>()!!.block!!.statements
    }

    /** The expression of the first statement of `fn f() { [text] }`. */
    protected fun expr(text: String): RattleExpr = (statements(text).first() as RattleExprStmt).expr!!

    /** The pattern of `let [text] = a;`. */
    protected fun pat(text: String): RattlePat = (statements("let $text = a;").first() as RattleLetStmt).pat!!

    /** The type of `let _: [text] = a;`. */
    protected fun type(text: String): RattleTypeRef = (statements("let _: $text = a;").first() as RattleLetStmt).typeRef!!

    protected inline fun <reified T : PsiElement> PsiElement.find(): T = PsiTreeUtil.findChildOfType(this, T::class.java)!!

    protected inline fun <reified T : PsiElement> PsiElement.findAll(): List<T> =
        PsiTreeUtil.findChildrenOfType(this, T::class.java).toList()
}
