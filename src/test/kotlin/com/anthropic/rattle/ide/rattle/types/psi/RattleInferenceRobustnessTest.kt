package com.anthropic.rattle.ide.rattle.types.psi

import com.anthropic.rattle.ide.rattle.psi.RattleFnItem
import com.anthropic.rattle.ide.rattle.psi.RattlePatBinding
import com.anthropic.rattle.ide.rattle.types.RattleTypeInference
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil

/** Code that leads back to itself, code that is half written, and what an edit throws away. */
class RattleInferenceRobustnessTest : RattleInferenceTestCase() {
    fun testDeclarationsThatLeadBackToThemselves() {
        check(
            """
            type A = A;
            type B = C;
            type C = B;
            trait Left: Right { fn left(&self) -> u8; }
            trait Right: Left { fn right(&self) -> u16; }
            struct Loop;
            impl Left for Loop { fn left(&self) -> u8 { 0 } }
            impl Right for Loop { fn right(&self) -> u16 { 0 } }
            trait Marked {}
            struct Wrapper<T>(T);
            impl<T> Marked for Wrapper<T> where Wrapper<T>: Marked {}
            impl<T> Deref for Wrapper<T> { type Target = Wrapper<Wrapper<T>>; fn deref(&self) -> &Wrapper<Wrapper<T>> { loop {} } }
            struct List { next: Option<Box<List>>, value: u8 }
            const FIRST: usize = SECOND;
            const SECOND: usize = FIRST;
            fn needs<T: Marked>(value: T) -> T { value }
            fn recursive(n: u8) -> u8 { if n == 0 { 0 } else { recursive(n - 1)/*: u8*/ } }
            fn opaque() -> impl Marked { opaque() }
            trait Grows { type Next: Grows; fn next(&self) -> Self::Next; }
            impl<T> Grows for Wrapper<T> { type Next = Wrapper<Wrapper<T>>; fn next(&self) -> Wrapper<Wrapper<T>> { loop {} } }

            fn cycles(a: A, b: B, looped: Loop, wrapper: Wrapper<u8>, list: List, both: impl Left) {
                let x/*: {unknown}*/ = a;
                let y/*: {unknown}*/ = b;
                let r/*: u16*/ = looped.right();
                let l/*: u8*/ = looped.left();
                let from_bound/*: u16*/ = both.right();
                let missing/*: {unknown}*/ = wrapper.missing();
                let inner/*: u8*/ = wrapper.0;
                let kept/*: Wrapper<u8>*/ = needs(wrapper);
                let deep/*: u8*/ = list.next.unwrap().next.unwrap().value;
                let array/*: [u8; {unknown}]*/ = [0u8; FIRST];
                let hidden/*: impl Marked*/ = opaque();
                let grown/*: Wrapper<Wrapper<Wrapper<u8>>>*/ = wrapper.next().next();
                let own = |f| f(f);
            }
            """
        )
    }

    /** `doubles_late` of `compiler/typeck/tests/cases/rejected.rt`: each call doubles the type of the first variable. */
    fun testATypeThatDoublesWithEachCallStaysSmall() {
        val calls = (0 until 31).joinToString(" ") { "tie(a$it, a${it + 1});" }
        val lets = (0..31).joinToString(" ") { "let a$it = any_pointer();" }
        val started = System.nanoTime()
        check(
            """
            fn tie<T: Drop>(_pair: *const (T, T), _part: *const T) {}
            fn any_pointer<T>() -> *const T { loop {} }
            fn doubles_late() {
                $lets
                $calls
                let last/*: *const {unknown}*/ = a31;
            }
            """
        )
        assertTrue("it took ${(System.nanoTime() - started) / 1_000_000} ms", System.nanoTime() - started < 20_000_000_000L)
    }

    fun testHalfWrittenCodeIsInferredAsFarAsItGoes() {
        addLibrary()
        myFixture.addFileToProject("app/BUILD.bazel", "rattle_binary(name = \"app\")")
        val file = myFixture.addFileToProject(
            "app/src/main.rt",
            """
            struct Point { x: u8 }
            impl Point { fn get(&self) -> u8 { self.x } }
            fn broken(point: Point, list: Vec<Point>) {
                let known = point.x;
                let a = point.;
                let b = point.get(
                let c = ;
                let d = list.iter().map(|p| p.).
                let e = Point { x: };
                match point { Point { x } => , }
                let f = |a, | a +;
                for in list {}
                let g: = 1;
                if let Some( = list.first() {
                let h = <Point as >::get(&point);
                let i = point.x as ;
                foo::<>(
            """.trimIndent(),
        )
        // Every body is inferred without an error, and what stands before the first mistake has its type.
        unknowns(file)
        val known = find(file, RattlePatBinding::class.java) { it.name == "known" }
        assertEquals("u8", render(RattleTypeInference.typeOfBinding(known), known))
    }

    fun testAnEditInOneBodyKeepsTheResultOfAnother() {
        val file = check(
            """
            fn first() -> u8 { let a/*: u8*/ = 1u8; a }
            fn second() -> u16 { let b/*: u16*/ = 2u16; b }
            """
        )
        fun function(name: String) = find(file, RattleFnItem::class.java) { it.name == name }
        fun result(name: String) = RattleTypeInference.inferenceOf(function(name).block!!)!!

        val first = result("first")
        val second = result("second")
        assertSame("a result is kept while nothing changes", first, result("first"))

        replace(file, "1u8", "7u8")
        assertNotSame("the edited body is inferred again", first, result("first"))
        assertSame("the other body keeps its result", second, result("second"))

        // A signature is a declaration: what any body knows of it may have changed.
        val third = result("first")
        replace(file, "-> u16", "-> u32")
        assertNotSame(second, result("second"))
        assertNotSame(third, result("first"))
        val binding = find(file, RattlePatBinding::class.java) { it.name == "a" }
        assertEquals("u8", render(RattleTypeInference.typeOfBinding(binding), binding))
    }

    fun testANewLocalIsSeenAfterAnEdit() {
        val file = check(
            """
            fn body() -> usize { let text/*: &str*/ = "abc"; text.len() }
            """
        )
        replace(file, "\"abc\"", "String::new()")
        val binding = find(file, RattlePatBinding::class.java) { it.name == "text" }
        assertEquals("String", render(RattleTypeInference.typeOfBinding(binding), binding))
    }

    fun testAnEditOfAnItemInABodyIsSeenByThatBody() {
        val file = check(
            """
            fn outer() -> u8 {
                struct Local { value: u8 }
                impl Local { fn get(&self) -> u8 { self.value } }
                let local = Local { value: 1 };
                let field/*: u8*/ = local.value;
                let got/*: u8*/ = local.get();
                field
            }
            fn other() -> u16 { let b/*: u16*/ = 2u16; b }
            """
        )
        replace(file, "value: u8 }", "value: u32 }")
        replace(file, "fn get(&self) -> u8", "fn get(&self) -> char")
        fun typeOf(name: String) = find(file, RattlePatBinding::class.java) { it.name == name }.let { render(RattleTypeInference.typeOfBinding(it), it) }
        assertEquals("u32", typeOf("field"))
        assertEquals("char", typeOf("got"))
        assertEquals("u16", typeOf("b"))
    }

    fun testACancelledInferenceKeepsNothing() {
        val file = check(
            """
            fn marked() { let a/*: u8*/ = 1u8; }
            fn later(list: Vec<u8>) -> usize { let n = list.len(); n }
            """
        )
        val body = find(file, RattleFnItem::class.java) { it.name == "later" }.block!!
        val indicator = EmptyProgressIndicator()
        var cancelled = false
        try {
            ProgressManager.getInstance().runProcess({
                indicator.cancel()
                RattleTypeInference.inferenceOf(body)
            }, indicator)
        } catch (e: ProcessCanceledException) {
            cancelled = true
        }
        assertTrue("the inference checks for cancellation", cancelled)
        val binding = find(file, RattlePatBinding::class.java) { it.name == "n" }
        assertEquals("usize", render(RattleTypeInference.typeOfBinding(binding), binding))
    }

    private fun replace(file: PsiFile, old: String, new: String) {
        WriteCommandAction.runWriteCommandAction(project) {
            val document = PsiDocumentManager.getInstance(project).getDocument(file)!!
            val offset = document.text.indexOf(old)
            assertTrue(offset >= 0)
            document.replaceString(offset, offset + old.length, new)
            PsiDocumentManager.getInstance(project).commitDocument(document)
        }
        assertTrue(PsiTreeUtil.hasErrorElements(file).not())
    }
}
