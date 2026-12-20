package com.anthropic.rattle.ide.rattle

import com.anthropic.rattle.ide.rattle.psi.RattleFnItem
import com.anthropic.rattle.ide.rattle.refactoring.RattleChangeSignatureConfig
import com.anthropic.rattle.ide.rattle.refactoring.RattleChangeSignatureHandler
import com.anthropic.rattle.ide.rattle.refactoring.RattleChangeSignatureProcessor
import com.anthropic.rattle.ide.rattle.refactoring.RattleParameterInfo
import com.anthropic.rattle.ide.rattle.refactoring.RattleVisibilityKind
import com.intellij.lang.LanguageRefactoringSupport
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RattleChangeSignatureTest : BasePlatformTestCase() {
    private fun checkText(expected: String) = assertEquals(expected, myFixture.file.text)

    fun testReorderAddRemoveRenameParamsVisibilityAndReturnTypeWithNestedCalls() {
        myFixture.configureByText(
            "calc.rt",
            """
            fn combine(a: u32, b: u32, unused: bool) -> u32 {
                a + b
            }
            fn caller() -> u32 {
                combine(combine(1, 2, true), 3, false)
            }
            """.trimIndent(),
        )
        val fn = PsiTreeUtil.findChildrenOfType(myFixture.file, RattleFnItem::class.java).first { it.name == "combine" }
        val config = RattleChangeSignatureConfig(
            fn = fn,
            newName = "merge",
            visibility = RattleVisibilityKind.PUB,
            parameters = listOf(
                RattleParameterInfo(name = "right", typeText = "u64", oldIndex = 1),
                RattleParameterInfo(name = "left", typeText = "u64", oldIndex = 0),
                RattleParameterInfo(name = "bias", typeText = "u64", oldIndex = -1, defaultValue = "0"),
            ),
            returnType = "u64",
        )

        RattleChangeSignatureProcessor(project, config).run()

        checkText(
            """
            pub fn merge(right: u64, left: u64, bias: u64) -> u64 {
                left + right
            }
            fn caller() -> u32 {
                merge(3, merge(2, 1, 0), 0)
            }
            """.trimIndent(),
        )
    }

    fun testParameterRenameUpdatesContractsAndBodySimultaneously() {
        myFixture.configureByText(
            "contract.rt",
            """
            fn add(first: u32, second: u32) -> u32
                requires { first.now < second.now }
            {
                first + second
            }
            fn run() -> u32 { add(1, 2) }
            """.trimIndent(),
        )
        val fn = PsiTreeUtil.findChildrenOfType(myFixture.file, RattleFnItem::class.java).first { it.name == "add" }
        val config = RattleChangeSignatureConfig(
            fn = fn,
            newName = "add",
            visibility = RattleVisibilityKind.PRIVATE,
            parameters = listOf(
                RattleParameterInfo(name = "lo", typeText = "u32", oldIndex = 0),
                RattleParameterInfo(name = "hi", typeText = "u32", oldIndex = 1),
            ),
            returnType = "u32",
        )

        RattleChangeSignatureProcessor(project, config).run()

        checkText(
            """
            fn add(lo: u32, hi: u32) -> u32
                requires { lo.now < hi.now }
            {
                lo + hi
            }
            fn run() -> u32 { add(1, 2) }
            """.trimIndent(),
        )
    }

    fun testMethodCallsAndUfcsCallsPreserveSelfReceiver() {
        myFixture.configureByText(
            "point.rt",
            """
            struct Point { x: u32, y: u32 }
            impl Point {
                fn shift(&self, dx: u32, dy: u32) -> u32 {
                    self.x + dx + self.y + dy
                }
            }
            fn run(p: Point) -> u32 {
                p.shift(1, 2) + Point::shift(&p, 3, 4)
            }
            """.trimIndent(),
        )
        val fn = PsiTreeUtil.findChildrenOfType(myFixture.file, RattleFnItem::class.java).first { it.name == "shift" }
        val config = RattleChangeSignatureConfig(
            fn = fn,
            newName = "offset",
            visibility = RattleVisibilityKind.PUB_CRATE,
            parameters = listOf(
                RattleParameterInfo(name = "dy", typeText = "u32", oldIndex = 1),
                RattleParameterInfo(name = "dx", typeText = "u32", oldIndex = 0),
                RattleParameterInfo(name = "scale", typeText = "u32", oldIndex = -1, defaultValue = "1"),
            ),
            returnType = "u32",
        )

        RattleChangeSignatureProcessor(project, config).run()

        checkText(
            """
            struct Point { x: u32, y: u32 }
            impl Point {
                pub(crate) fn offset(&self, dy: u32, dx: u32, scale: u32) -> u32 {
                    self.x + dx + self.y + dy
                }
            }
            fn run(p: Point) -> u32 {
                p.offset(2, 1, 1) + Point::offset(&p, 4, 3, 1)
            }
            """.trimIndent(),
        )
    }

    fun testTraitAndImplMethodsUpdateTogether() {
        myFixture.configureByText(
            "shape.rt",
            """
            trait Scaler {
                fn scale(&self, factor: u32) -> u32;
            }
            struct Boxed { v: u32 }
            struct Plain { v: u32 }
            impl Scaler for Boxed {
                fn scale(&self, factor: u32) -> u32 {
                    self.v * factor
                }
            }
            impl Scaler for Plain {
                fn scale(&self, k: u32) -> u32 {
                    self.v * k
                }
            }
            fn total(b: Boxed, p: Plain) -> u32 {
                b.scale(2) + p.scale(3)
            }
            """.trimIndent(),
        )
        val implFn = PsiTreeUtil.findChildrenOfType(myFixture.file, RattleFnItem::class.java)
            .first { it.name == "scale" && it.block != null }
        val config = RattleChangeSignatureConfig(
            fn = implFn,
            newName = "rescale",
            visibility = RattleVisibilityKind.PRIVATE,
            parameters = listOf(
                RattleParameterInfo(name = "mult", typeText = "u32", oldIndex = 0),
                RattleParameterInfo(name = "offset", typeText = "u32", oldIndex = -1, defaultValue = "0"),
            ),
            returnType = "u64",
        )

        RattleChangeSignatureProcessor(project, config).run()

        checkText(
            """
            trait Scaler {
                fn rescale(&self, mult: u32, offset: u32) -> u64;
            }
            struct Boxed { v: u32 }
            struct Plain { v: u32 }
            impl Scaler for Boxed {
                fn rescale(&self, mult: u32, offset: u32) -> u64 {
                    self.v * mult
                }
            }
            impl Scaler for Plain {
                fn rescale(&self, k: u32, offset: u32) -> u64 {
                    self.v * k
                }
            }
            fn total(b: Boxed, p: Plain) -> u32 {
                b.rescale(2, 0) + p.rescale(3, 0)
            }
            """.trimIndent(),
        )
    }

    fun testAddAndRemoveReturnType() {
        myFixture.configureByText(
            "ret.rt",
            """
            fn ping(x: u32) {
                let _ = x;
            }
            """.trimIndent(),
        )
        val fn = PsiTreeUtil.findChildOfType(myFixture.file, RattleFnItem::class.java)!!

        // Add return type
        val addRet = RattleChangeSignatureConfig.fromFn(fn).copy(returnType = "bool")
        RattleChangeSignatureProcessor(project, addRet).run()
        checkText(
            """
            fn ping(x: u32) -> bool {
                let _ = x;
            }
            """.trimIndent(),
        )

        // Remove return type
        val fn2 = PsiTreeUtil.findChildOfType(myFixture.file, RattleFnItem::class.java)!!
        val removeRet = RattleChangeSignatureConfig.fromFn(fn2).copy(returnType = "")
        RattleChangeSignatureProcessor(project, removeRet).run()
        checkText(
            """
            fn ping(x: u32) {
                let _ = x;
            }
            """.trimIndent(),
        )
    }

    fun testCrossFileChangeSignatureUpdatesImportsAndCalls() {
        myFixture.addFileToProject("src/lib.rt", "mod math;\nmod app;")
        val math = myFixture.addFileToProject(
            "src/math.rt",
            """
            pub fn sub(a: u32, b: u32) -> u32 {
                a - b
            }
            """.trimIndent(),
        )
        val app = myFixture.addFileToProject(
            "src/app.rt",
            """
            use crate::math::sub;
            fn run() -> u32 {
                sub(10, 3) + crate::math::sub(20, 5)
            }
            """.trimIndent(),
        )
        val fn = PsiTreeUtil.findChildOfType(math, RattleFnItem::class.java)!!
        val config = RattleChangeSignatureConfig(
            fn = fn,
            newName = "diff",
            visibility = RattleVisibilityKind.PUB,
            parameters = listOf(
                RattleParameterInfo(name = "b", typeText = "u32", oldIndex = 1),
                RattleParameterInfo(name = "a", typeText = "u32", oldIndex = 0),
            ),
            returnType = "u32",
        )

        RattleChangeSignatureProcessor(project, config).run()

        assertEquals(
            """
            pub fn diff(b: u32, a: u32) -> u32 {
                a - b
            }
            """.trimIndent(),
            math.text,
        )
        assertEquals(
            """
            use crate::math::diff;
            fn run() -> u32 {
                diff(3, 10) + crate::math::diff(5, 20)
            }
            """.trimIndent(),
            app.text,
        )
    }

    fun testHandlerFindsTargetFromDeclarationCallAndMethodCall() {
        val support = LanguageRefactoringSupport.getInstance().forLanguage(RattleLanguage)
        val handler = support.changeSignatureHandler
        assertTrue(handler is RattleChangeSignatureHandler)

        myFixture.configureByText(
            "targets.rt",
            """
            struct S;
            impl S {
                fn act(&self, a: u32) -> u32 { a }
            }
            fn free(a: u32) -> u32 { a }
            fn run(s: S) -> u32 {
                s.act(1) + free(2)
            }
            """.trimIndent(),
        )
        val file = myFixture.file
        val actFn = PsiTreeUtil.findChildrenOfType(file, RattleFnItem::class.java).first { it.name == "act" }
        val freeFn = PsiTreeUtil.findChildrenOfType(file, RattleFnItem::class.java).first { it.name == "free" }

        // Caret on declaration header
        myFixture.editor.caretModel.moveToOffset(file.text.indexOf("fn free") + 4)
        assertEquals(freeFn, handler!!.findTargetMember(file, myFixture.editor))

        // Caret on method call
        myFixture.editor.caretModel.moveToOffset(file.text.indexOf("s.act(") + 3)
        assertEquals(actFn, handler.findTargetMember(file, myFixture.editor))

        // Caret on free function call
        myFixture.editor.caretModel.moveToOffset(file.text.indexOf("free(2)") + 2)
        assertEquals(freeFn, handler.findTargetMember(file, myFixture.editor))
    }

    fun testRemoveVisibilitySwapParamNamesAndPreview() {
        myFixture.configureByText(
            "swap.rt",
            """
            pub fn sub(a: u32, b: u32) -> u32
                requires { a.now >= b.now }
            {
                a - b
            }
            fn run() -> u32 { sub(5, 2) }
            """.trimIndent(),
        )
        val fn = PsiTreeUtil.findChildrenOfType(myFixture.file, RattleFnItem::class.java).first { it.name == "sub" }
        val config = RattleChangeSignatureConfig(
            fn = fn,
            newName = "sub",
            visibility = RattleVisibilityKind.PRIVATE,
            parameters = listOf(
                RattleParameterInfo(name = "b", typeText = "u32", oldIndex = 0),
                RattleParameterInfo(name = "a", typeText = "u32", oldIndex = 1),
            ),
            returnType = "u32",
        )
        assertEquals("fn sub(b: u32, a: u32) -> u32", config.formatPreview())

        RattleChangeSignatureProcessor(project, config).run()

        checkText(
            """
            fn sub(b: u32, a: u32) -> u32
                requires { b.now >= a.now }
            {
                b - a
            }
            fn run() -> u32 { sub(5, 2) }
            """.trimIndent(),
        )
    }

    fun testRemoveAllParameters() {
        myFixture.configureByText(
            "empty.rt",
            """
            fn greet(a: u32, b: u32) -> u32 { 42 }
            fn run() -> u32 { greet(1, 2) }
            """.trimIndent(),
        )
        val fn = PsiTreeUtil.findChildrenOfType(myFixture.file, RattleFnItem::class.java).first { it.name == "greet" }
        val config = RattleChangeSignatureConfig.fromFn(fn).copy(parameters = emptyList())

        RattleChangeSignatureProcessor(project, config).run()

        checkText(
            """
            fn greet() -> u32 { 42 }
            fn run() -> u32 { greet() }
            """.trimIndent(),
        )
    }
}
