package com.anthropic.rattle.ide.rattle.types.psi

import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.rattle.types.RattleTypeInference
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil

/**
 * Code that macros write and code among the arguments of a macro call: both are inferred where the
 * expansion puts them, and a name among the arguments resolves, is found and is renamed through it.
 */
class RattleMacroBodiesTest : RattleInferenceTestCase() {
    fun testMembersInsideTheArgumentsOfAMacroCallResolveThroughTypes() {
        check(ARGUMENTS)
    }

    fun testUsagesOfAMemberAreFoundInsideTheArgumentsOfAMacroCall() {
        val file = check(ARGUMENTS)
        fun usagesOf(element: PsiElement): List<String> = myFixture.findUsages(element)
            .map { usage -> lineOf(file, usage.element!!.textRange.startOffset + (usage.rangeInElement?.startOffset ?: 0)) }.sorted()

        // The call of `Vec::len` in `assert_eq!` is not among the usages of `Point::len`.
        val len = find(file, RattleFnItem::class.java) { it.name == "len" }
        assertEquals(listOf("let plain = p.len();", "println!(\"{} {}\", p.y/*=> Point.y*/, p.len/*=> Point::len*/());"), usagesOf(len))
        val x = find(file, RattleFieldDecl::class.java) { it.name == "x" }
        assertEquals(listOf("assert!(p.x", "fn origin()", "let is_origin"), usagesOf(x).map { it.substringBefore("/*").substringBefore(" -> ").substringBefore(" = ") })
        val origin = find(file, RattleFnItem::class.java) { it.name == "origin" }
        assertEquals(listOf("let made"), usagesOf(origin).map { it.substringBefore("/*") })
    }

    fun testARenameOfAMemberReachesTheArgumentsOfAMacroCall() {
        val file = check(ARGUMENTS)
        myFixture.renameElement(find(file, RattleFnItem::class.java) { it.name == "len" }, "size")
        myFixture.renameElement(find(file, RattleFieldDecl::class.java) { it.name == "x" }, "first")
        myFixture.renameElement(find(file, RattleFnItem::class.java) { it.name == "origin" }, "zero")
        val text = file.text
        assertTrue(text, text.contains("p.size/*=> Point::len*/()"))
        assertTrue(text, text.contains("let plain = p.size();"))
        assertTrue(text, text.contains("assert!(p.first/*=> Point.x*/ > 0);"))
        assertTrue(text, text.contains("found.first/*=> Point.x*/ == 0"))
        assertTrue(text, text.contains("vec![Point::zero/*=> Point::origin*/(), p]"))
        // The method of the library with the same name is another one.
        assertTrue(text, text.contains("assert_eq!(v.len/*=> Vec<T, A>::len*/(), 3);"))
    }

    fun testAFunctionThatAMacroWritesIsInferredAndKept() {
        val file = check(
            """
            macro_rules! counter {
                (${'$'}name:ident) => { fn ${'$'}name(list: Vec<u8>) -> usize { let first = list.first(); let n = list.len(); n } };
            }
            macro_rules! getter {
                (${'$'}name:ident, ${'$'}field:ident, ${'$'}ty:ty) => { fn ${'$'}name(&self) -> ${'$'}ty { let value = self.${'$'}field; value } };
            }
            struct Point { x: u8 }
            impl Point { getter!(get_x, x, u8); }
            counter!(count);

            fn caller(p: Point) {
                let a/*: u8*/ = p.get_x();
                let b/*: usize*/ = count(Vec::new());
            }
            """
        )
        fun written(name: String): RattleFnItem {
            val names = rattleNameResolution(project)
            for (item in PsiTreeUtil.findChildrenOfType(file, RattleMacroItem::class.java)) {
                val items = item.macroCall?.let(names::expansionOf)?.items.orEmpty()
                items.filterIsInstance<RattleFnItem>().firstOrNull { it.name == name }?.let { return it }
            }
            error("no function $name is written by a macro")
        }
        fun typeIn(function: RattleFnItem, name: String): String {
            val binding = PsiTreeUtil.findChildrenOfType(function, RattlePatBinding::class.java).first { it.name == name }
            return render(RattleTypeInference.typeOfBinding(binding), binding)
        }

        val count = written("count")
        assertFalse(count.containingFile.isPhysical)
        assertEquals("usize", typeIn(count, "n"))
        assertEquals("Option<&u8>", typeIn(count, "first"))
        assertEquals("u8", typeIn(written("get_x"), "value"))
        val kept = RattleTypeInference.inferenceOf(count.block!!)
        assertSame("the expansion and the result of its body are kept", kept, RattleTypeInference.inferenceOf(written("count").block!!))

        // An edit of the macro writes another function.
        replace(file, "Vec<u8>) -> usize", "Vec<u16>) -> usize")
        val again = written("count")
        assertNotSame(kept, RattleTypeInference.inferenceOf(again.block!!))
        assertEquals("Option<&u16>", typeIn(again, "first"))
        // And so does an edit of the call.
        replace(file, "getter!(get_x, x, u8)", "getter!(get_x, x, u8); getter!(again, x, u8)")
        assertEquals("u8", typeIn(written("again"), "value"))
    }

    private fun lineOf(file: PsiFile, offset: Int): String {
        val text = file.text
        return text.substring(text.lastIndexOf('\n', offset) + 1, text.indexOf('\n', offset).let { if (it < 0) text.length else it }).trim()
    }

    private fun replace(file: PsiFile, old: String, new: String) {
        WriteCommandAction.runWriteCommandAction(project) {
            val document = PsiDocumentManager.getInstance(project).getDocument(file)!!
            val offset = document.text.indexOf(old)
            assertTrue(offset >= 0)
            document.replaceString(offset, offset + old.length, new)
            PsiDocumentManager.getInstance(project).commitDocument(document)
        }
    }

    private companion object {
        const val ARGUMENTS = """
            struct Point { x: u8, y: u8 }
            impl Point {
                fn len(&self) -> usize { 2 }
                fn origin() -> Point { Point { x: 0, y: 0 } }
            }

            fn checks(p: Point, v: Vec<u8>) {
                assert_eq!(v.len/*=> Vec<T, A>::len*/(), 3);
                assert!(p.x/*=> Point.x*/ > 0);
                println!("{} {}", p.y/*=> Point.y*/, p.len/*=> Point::len*/());
                let made/*: Vec<Point>*/ = vec![Point::origin/*=> Point::origin*/(), p];
                let is_origin/*: bool*/ = matches!(made.first/*=> RefSlice<'a, T>::first*/(), Some(found) if found.x/*=> Point.x*/ == 0);
                let plain = p.len();
            }
        """
    }
}
