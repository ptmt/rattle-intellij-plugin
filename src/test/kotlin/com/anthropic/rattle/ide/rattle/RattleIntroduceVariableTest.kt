package com.anthropic.rattle.ide.rattle

import com.anthropic.rattle.ide.rattle.psi.RattleFile
import com.anthropic.rattle.ide.rattle.refactoring.RattleIntroduceVariable
import com.anthropic.rattle.ide.rattle.refactoring.RattleIntroduceVariableHandler
import com.intellij.lang.LanguageRefactoringSupport
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RattleIntroduceVariableTest : BasePlatformTestCase() {
    private fun checkText(expected: String) = assertEquals(expected, myFixture.file.text)

    fun testIntroduceSelectedExpressionWithSmartNameAndCollisionAvoidance() {
        myFixture.configureByText(
            "calc.rt",
            """
            struct Point { x: u32, y: u32 }
            fn sum(p: Point) -> u32 {
                let x = 1;
                x + <selection>p.x</selection>
            }
            """.trimIndent(),
        )
        val file = myFixture.file as RattleFile
        val candidates = RattleIntroduceVariable.findCandidateExpressions(file, myFixture.editor)
        assertEquals(1, candidates.size)
        val expr = candidates.single()
        val suggestions = RattleIntroduceVariable.suggestNames(expr)
        assertEquals("x1", suggestions.first())

        RattleIntroduceVariable.introduce(project, expr)

        checkText(
            """
            struct Point { x: u32, y: u32 }
            fn sum(p: Point) -> u32 {
                let x = 1;
                let x1 = p.x;
                x + x1
            }
            """.trimIndent(),
        )
    }

    fun testIntroduceStandaloneSemicolonStatementReplacesItWithLet() {
        myFixture.configureByText(
            "run.rt",
            """
            fn compute(a: u32) -> u32 { a + 1 }
            fn run(a: u32) {
                <selection>compute(a)</selection>;
            }
            """.trimIndent(),
        )
        val handler = LanguageRefactoringSupport.getInstance().forLanguage(RattleLanguage).introduceVariableHandler
        assertTrue(handler is RattleIntroduceVariableHandler)
        handler!!.invoke(project, myFixture.editor, myFixture.file, null)

        checkText(
            """
            fn compute(a: u32) -> u32 { a + 1 }
            fn run(a: u32) {
                let compute = compute(a);
            }
            """.trimIndent(),
        )
    }

    fun testIntroduceTailExpressionPreservesReturnValue() {
        myFixture.configureByText(
            "tail.rt",
            """
            fn double_sum(a: u32, b: u32) -> u32 {
                <selection>a + b</selection>
            }
            """.trimIndent(),
        )
        val file = myFixture.file as RattleFile
        val expr = RattleIntroduceVariable.findCandidateExpressions(file, myFixture.editor).single()
        RattleIntroduceVariable.introduce(project, expr, name = "total")

        checkText(
            """
            fn double_sum(a: u32, b: u32) -> u32 {
                let total = a + b;
                total
            }
            """.trimIndent(),
        )
    }

    fun testReplaceAllOccurrencesRespectsShadowing() {
        myFixture.configureByText(
            "dup.rt",
            """
            fn run(x: u32) -> u32 {
                let a = <selection>x + 1</selection>;
                let b = (x + 1) * 2;
                let x = 10;
                let c = x + 1;
                a + b + c
            }
            """.trimIndent(),
        )
        val file = myFixture.file as RattleFile
        val target = RattleIntroduceVariable.findCandidateExpressions(file, myFixture.editor).single()
        val occurrences = RattleIntroduceVariable.findOccurrences(target)
        assertEquals(2, occurrences.size)

        RattleIntroduceVariable.introduce(project, target, occurrences, name = "next")

        checkText(
            """
            fn run(x: u32) -> u32 {
                let next = x + 1;
                let a = next;
                let b = next * 2;
                let x = 10;
                let c = x + 1;
                a + b + c
            }
            """.trimIndent(),
        )
    }

    fun testIntroduceInsideSingleExpressionClosureWrapsBodyInBlock() {
        myFixture.configureByText(
            "closure.rt",
            """
            fn make() {
                let f = |x: u32| <selection>x * 2</selection> + 1;
            }
            """.trimIndent(),
        )
        val file = myFixture.file as RattleFile
        val target = RattleIntroduceVariable.findCandidateExpressions(file, myFixture.editor).single()
        RattleIntroduceVariable.introduce(project, target, name = "doubled")

        checkText(
            """
            fn make() {
                let f = |x: u32| {
                    let doubled = x * 2;
                    doubled + 1
                };
            }
            """.trimIndent(),
        )
    }

    fun testIntroduceInsideMatchArmWrapsArmInBlock() {
        myFixture.configureByText(
            "arm.rt",
            """
            enum Opt { Some(u32), None }
            fn run(o: Opt) -> u32 {
                match o {
                    Opt::Some(v) => <selection>v + 1</selection> + v,
                    Opt::None => 0,
                }
            }
            """.trimIndent(),
        )
        val file = myFixture.file as RattleFile
        val target = RattleIntroduceVariable.findCandidateExpressions(file, myFixture.editor).single()
        RattleIntroduceVariable.introduce(project, target, name = "inc")

        checkText(
            """
            enum Opt { Some(u32), None }
            fn run(o: Opt) -> u32 {
                match o {
                    Opt::Some(v) => {
                        let inc = v + 1;
                        inc + v
                    },
                    Opt::None => 0,
                }
            }
            """.trimIndent(),
        )
    }

    fun testAssignmentTargetIsNotExtractable() {
        myFixture.configureByText(
            "assign.rt",
            """
            fn run() {
                let mut x = 1;
                <selection>x</selection> = 2;
            }
            """.trimIndent(),
        )
        val file = myFixture.file as RattleFile
        val candidates = RattleIntroduceVariable.findCandidateExpressions(file, myFixture.editor)
        assertTrue(candidates.isEmpty())
    }

    fun testCaretWithoutSelectionFindsInnermostToOutermostCandidates() {
        myFixture.configureByText(
            "caret.rt",
            """
            fn run(a: u32, b: u32) -> u32 {
                (a + <caret>b) * 2
            }
            """.trimIndent(),
        )
        val file = myFixture.file as RattleFile
        val candidates = RattleIntroduceVariable.findCandidateExpressions(file, myFixture.editor)
        assertEquals(listOf("b", "a + b", "(a + b)", "(a + b) * 2"), candidates.map { it.text })
    }
}
