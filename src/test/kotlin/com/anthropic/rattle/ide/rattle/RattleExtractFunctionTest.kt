package com.anthropic.rattle.ide.rattle

import com.anthropic.rattle.ide.rattle.psi.RattleFile
import com.anthropic.rattle.ide.rattle.refactoring.ExtractFunctionAnalysis
import com.anthropic.rattle.ide.rattle.refactoring.ExtractFunctionConfig
import com.anthropic.rattle.ide.rattle.refactoring.RattleExtractFunction
import com.anthropic.rattle.ide.rattle.refactoring.RattleExtractFunctionHandler
import com.anthropic.rattle.ide.rattle.refactoring.RattleVisibilityKind
import com.intellij.lang.LanguageRefactoringSupport
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RattleExtractFunctionTest : BasePlatformTestCase() {
    private fun checkText(expected: String) = assertEquals(expected, myFixture.file.text)

    private fun extractSelected(name: String, visibility: RattleVisibilityKind = RattleVisibilityKind.PRIVATE) {
        val file = myFixture.file as RattleFile
        val sel = myFixture.editor.selectionModel
        val analysis = RattleExtractFunction.analyze(file, sel.selectionStart, sel.selectionEnd)
        assertTrue("Expected Ready but got $analysis", analysis is ExtractFunctionAnalysis.Ready)
        val plan = (analysis as ExtractFunctionAnalysis.Ready).plan
        assertNotNull(RattleExtractFunction.extract(project, plan, ExtractFunctionConfig(name, visibility)))
    }

    fun testExtractExpressionWithInferredParametersAndReturnType() {
        myFixture.configureByText(
            "math.rt",
            """
            fn compute(a: u32, b: u32) -> u32 {
                let scale = 2u32;
                let total = <selection>a * scale + b</selection>;
                total + 1
            }
            """.trimIndent(),
        )

        extractSelected("weighted_sum")

        checkText(
            """
            fn compute(a: u32, b: u32) -> u32 {
                let scale = 2u32;
                let total = weighted_sum(a, scale, b);
                total + 1
            }

            fn weighted_sum(a: u32, scale: u32, b: u32) -> u32 {
                a * scale + b
            }
            """.trimIndent(),
        )
    }

    fun testExtractStatementsWithEscapingBindingAndVisibility() {
        myFixture.configureByText(
            "steps.rt",
            """
            fn process(x: u32, y: u32) -> u32 {
                <selection>let a = x + 1;
                let b = a + y;</selection>
                b * 2
            }
            """.trimIndent(),
        )

        extractSelected("combine", RattleVisibilityKind.PUB_CRATE)

        checkText(
            """
            fn process(x: u32, y: u32) -> u32 {
                let b = combine(x, y);
                b * 2
            }

            pub(crate) fn combine(x: u32, y: u32) -> u32 {
                let a = x + 1;
                let b = a + y;
                b
            }
            """.trimIndent(),
        )
    }

    fun testExtractStatementsWithMultipleEscapingBindings() {
        myFixture.configureByText(
            "multi.rt",
            """
            fn split(n: u32) -> u32 {
                <selection>let lo = n / 2;
                let hi = n - lo;</selection>
                lo + hi
            }
            """.trimIndent(),
        )

        extractSelected("halves")

        checkText(
            """
            fn split(n: u32) -> u32 {
                let (lo, hi) = halves(n);
                lo + hi
            }

            fn halves(n: u32) -> (u32, u32) {
                let lo = n / 2;
                let hi = n - lo;
                (lo, hi)
            }
            """.trimIndent(),
        )
    }

    fun testExtractMutatingStatementsUsedAfterPassesMutRef() {
        myFixture.configureByText(
            "mut.rt",
            """
            fn bump(delta: u32) -> u32 {
                let mut total = 10u32;
                <selection>total += delta;</selection>
                total
            }
            """.trimIndent(),
        )

        extractSelected("add_delta")

        checkText(
            """
            fn bump(delta: u32) -> u32 {
                let mut total = 10u32;
                add_delta(&mut total, delta);
                total
            }

            fn add_delta(total: &mut u32, delta: u32) {
                *total += delta;
            }
            """.trimIndent(),
        )
    }

    fun testExtractMethodInsideInherentImplUsingSelf() {
        myFixture.configureByText(
            "point.rt",
            """
            struct Point { x: u32, y: u32 }
            impl Point {
                fn update(&mut self, k: u32) -> u32 {
                    let s = <selection>self.x + self.y</selection>;
                    self.x = k;
                    s
                }
            }
            """.trimIndent(),
        )

        extractSelected("sum")

        checkText(
            """
            struct Point { x: u32, y: u32 }
            impl Point {
                fn update(&mut self, k: u32) -> u32 {
                    let s = self.sum();
                    self.x = k;
                    s
                }

                fn sum(&self) -> u32 {
                    self.x + self.y
                }
            }
            """.trimIndent(),
        )
    }

    fun testExtractAssociatedFnInsideInherentImplWithoutSelf() {
        myFixture.configureByText(
            "point.rt",
            """
            struct Point { x: u32, y: u32 }
            impl Point {
                fn make(a: u32, b: u32) -> Point {
                    let sum = <selection>a + b</selection>;
                    Point { x: sum, y: b }
                }
            }
            """.trimIndent(),
        )

        extractSelected("add")

        checkText(
            """
            struct Point { x: u32, y: u32 }
            impl Point {
                fn make(a: u32, b: u32) -> Point {
                    let sum = Self::add(a, b);
                    Point { x: sum, y: b }
                }

                fn add(a: u32, b: u32) -> u32 {
                    a + b
                }
            }
            """.trimIndent(),
        )
    }

    fun testExtractInsideTraitImplPlacesHelperAfterImpl() {
        myFixture.configureByText(
            "trait_impl.rt",
            """
            trait Eval {
                fn eval(&self, x: u32) -> u32;
            }
            struct Scale { factor: u32 }
            impl Eval for Scale {
                fn eval(&self, x: u32) -> u32 {
                    <selection>x * 2</selection> + self.factor
                }
            }
            """.trimIndent(),
        )

        extractSelected("double")

        checkText(
            """
            trait Eval {
                fn eval(&self, x: u32) -> u32;
            }
            struct Scale { factor: u32 }
            impl Eval for Scale {
                fn eval(&self, x: u32) -> u32 {
                    double(x) + self.factor
                }
            }

            fn double(x: u32) -> u32 {
                x * 2
            }
            """.trimIndent(),
        )
    }

    fun testExtractPropagatesUsedGenericParametersAndWhereBounds() {
        myFixture.configureByText(
            "gen.rt",
            """
            trait Clone { fn clone(&self) -> Self; }
            fn dup<T, U>(x: T, _u: U) -> T where T: Clone {
                <selection>x.clone()</selection>
            }
            """.trimIndent(),
        )

        extractSelected("copy_one")

        checkText(
            """
            trait Clone { fn clone(&self) -> Self; }
            fn dup<T, U>(x: T, _u: U) -> T where T: Clone {
                copy_one(x)
            }

            fn copy_one<T>(x: T) -> T where T: Clone {
                x.clone()
            }
            """.trimIndent(),
        )
    }

    fun testExtractAsyncCodeMarksFunctionAsyncAndAddsAwait() {
        myFixture.configureByText(
            "async_fn.rt",
            """
            async fn fetch(id: u32) -> u32 { id }
            async fn load(id: u32) -> u32 {
                <selection>fetch(id).await + 1</selection>
            }
            """.trimIndent(),
        )

        extractSelected("fetch_next")

        checkText(
            """
            async fn fetch(id: u32) -> u32 { id }
            async fn load(id: u32) -> u32 {
                fetch_next(id).await
            }

            async fn fetch_next(id: u32) -> u32 {
                fetch(id).await + 1
            }
            """.trimIndent(),
        )
    }

    fun testControlFlowValidationRejectsEarlyReturnAndOuterBreak() {
        myFixture.configureByText(
            "cf.rt",
            """
            fn run(a: u32) -> u32 {
                <selection>if a == 0 { return 1; }</selection>
                a
            }
            """.trimIndent(),
        )
        val file1 = myFixture.file as RattleFile
        val sel1 = myFixture.editor.selectionModel
        assertTrue(RattleExtractFunction.analyze(file1, sel1.selectionStart, sel1.selectionEnd) is ExtractFunctionAnalysis.Error)

        myFixture.configureByText(
            "loop.rt",
            """
            fn run() {
                loop {
                    <selection>break;</selection>
                }
            }
            """.trimIndent(),
        )
        val file2 = myFixture.file as RattleFile
        val sel2 = myFixture.editor.selectionModel
        assertTrue(RattleExtractFunction.analyze(file2, sel2.selectionStart, sel2.selectionEnd) is ExtractFunctionAnalysis.Error)
    }

    fun testExtractHandlerIsRegisteredOnRefactoringSupportProvider() {
        myFixture.configureByText(
            "handler.rt",
            """
            fn f(a: u32) -> u32 {
                <selection>a + 1</selection>
            }
            """.trimIndent(),
        )
        val handler = LanguageRefactoringSupport.getInstance().forLanguage(RattleLanguage).extractMethodHandler
        assertTrue(handler is RattleExtractFunctionHandler)
        handler!!.invoke(project, myFixture.editor, myFixture.file, null)

        checkText(
            """
            fn f(a: u32) -> u32 {
                extracted(a)
            }

            fn extracted(a: u32) -> u32 {
                a + 1
            }
            """.trimIndent(),
        )
    }

    fun testExtractAllowsInternalBreakInsideContainedLoop() {
        myFixture.configureByText(
            "contained_loop.rt",
            """
            fn scan(limit: u32) {
                <selection>let mut i = 0u32;
                loop {
                    if i >= limit { break; }
                    i += 1;
                }</selection>
            }
            """.trimIndent(),
        )

        extractSelected("run_loop")

        checkText(
            """
            fn scan(limit: u32) {
                run_loop(limit);
            }

            fn run_loop(limit: u32) {
                let mut i = 0u32;
                loop {
                    if i >= limit { break; }
                    i += 1;
                }
            }
            """.trimIndent(),
        )
    }

    fun testExtractMutatedVariableNotUsedAfterPassesByMutValue() {
        myFixture.configureByText(
            "mut_val.rt",
            """
            fn finish(x: u32) -> u32 {
                let mut n = x;
                <selection>n += 1;
                n * 2</selection>
            }
            """.trimIndent(),
        )

        extractSelected("step")

        checkText(
            """
            fn finish(x: u32) -> u32 {
                let mut n = x;
                step(n)
            }

            fn step(mut n: u32) -> u32 {
                n += 1;
                n * 2
            }
            """.trimIndent(),
        )
    }

    fun testExtractInsideTraitImplUsingSelfPassesSyntheticReceiver() {
        myFixture.configureByText(
            "trait_self.rt",
            """
            trait Eval { fn eval(&self, x: u32) -> u32; }
            struct Scale { factor: u32 }
            impl Eval for Scale {
                fn eval(&self, x: u32) -> u32 {
                    <selection>self.factor * x</selection>
                }
            }
            """.trimIndent(),
        )

        extractSelected("apply_factor")

        checkText(
            """
            trait Eval { fn eval(&self, x: u32) -> u32; }
            struct Scale { factor: u32 }
            impl Eval for Scale {
                fn eval(&self, x: u32) -> u32 {
                    apply_factor(self, x)
                }
            }

            fn apply_factor(this: &Scale, x: u32) -> u32 {
                this.factor * x
            }
            """.trimIndent(),
        )
    }
}
