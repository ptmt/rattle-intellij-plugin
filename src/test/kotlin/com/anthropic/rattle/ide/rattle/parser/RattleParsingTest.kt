package com.anthropic.rattle.ide.rattle.parser

import com.intellij.psi.PsiErrorElement
import com.intellij.psi.util.PsiTreeUtil

/**
 * Compares the tree of each `src/test/testData/parser/NAME.rt` with the dump in `NAME.txt`. A test whose dump is
 * missing writes it and fails, so a new case is added by writing its `.rt` file and reading the dump that comes.
 */
class RattleParsingTest : RattleSyntaxTestCase() {
    /** Parses the file of the test; valid code must come out with no error element. */
    private fun check(isValid: Boolean) {
        doTest(true)
        if (isValid) {
            val errors = PsiTreeUtil.findChildrenOfType(myFile, PsiErrorElement::class.java)
            assertTrue(
                "unexpected errors: " + errors.joinToString { "'${it.errorDescription}' at ${it.textOffset}" },
                errors.isEmpty(),
            )
        } else {
            assertNotNull("an error was expected", PsiTreeUtil.findChildOfType(myFile, PsiErrorElement::class.java))
        }
    }

    fun testItems() = check(true)
    fun testTypes() = check(true)
    fun testPatterns() = check(true)
    fun testExpressions() = check(true)
    fun testControlFlow() = check(true)
    fun testStatements() = check(true)
    fun testMacros() = check(true)
    fun testAttributes() = check(true)
    fun testContracts() = check(true)
    fun testGenerics() = check(true)
    fun testTokensThatSplit() = check(true)
}
