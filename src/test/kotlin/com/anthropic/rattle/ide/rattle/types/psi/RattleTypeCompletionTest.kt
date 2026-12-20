package com.anthropic.rattle.ide.rattle.types.psi

import com.intellij.codeInsight.lookup.LookupElementPresentation

/** Completion after `.` and after `Type::` offers what the type has. */
class RattleTypeCompletionTest : RattleInferenceTestCase() {
    fun testFieldsAndMethodsAfterADot() {
        val names = complete("fn body(p: Point, v: Vec<Point>, t: (u8, bool), b: Box<Point>) { p.<caret> }")
        assertEquals(setOf("x", "y", "len", "name"), names.filter { it in setOf("x", "y", "len", "name", "origin", "ZERO", "fn", "push") }.toSet())
        // The type of a field and the signature of a method stand beside the name.
        assertEquals("x u8", shown("x"))
        assertEquals("len() usize", shown("len"))
        assertEquals("scaled(by: u16, round: bool) Point", shown("scaled"))
    }

    fun testMethodsOfWhatAReceiverLends() {
        val names = complete("fn body(p: Point, v: Vec<Point>, t: (u8, bool), b: Box<Point>) { v.<caret> }")
        assertEquals(emptyList<String>(), listOf("push", "pop", "len", "iter", "first", "is_empty") - names.toSet())
        assertFalse(names.contains("x") || names.contains("fn") || names.contains("Point"))
        assertEquals("push(value: T) null", shown("push"))
    }

    fun testElementsOfATupleAndFieldsThroughABox() {
        assertEquals(listOf("0", "1"), complete("fn body(p: Point, v: Vec<Point>, t: (u8, bool), b: Box<Point>) { t.<caret> }").filter { it.length == 1 })
        assertEquals("1 bool", shown("1"))
        val boxed = complete("fn body(p: Point, v: Vec<Point>, t: (u8, bool), b: Box<Point>) { let n = b.<caret>; }")
        assertEquals(emptyList<String>(), listOf("x", "y", "len", "name") - boxed.toSet())
    }

    fun testAPrefixNarrowsTheMembers() {
        val names = complete("fn body(p: Point, v: Vec<Point>) { p.le<caret> }")
        assertTrue(names.toString(), names.contains("len") && !names.contains("x") && !names.contains("name"))
    }

    fun testMembersOfATypeAfterColons() {
        val names = complete("fn body() { Point::<caret> }")
        assertEquals(emptyList<String>(), listOf("origin", "ZERO", "len", "scaled", "name") - names.toSet())
        assertFalse(names.contains("x") || names.contains("fn"))
        assertEquals("origin() Point", shown("origin"))
        assertEquals("ZERO u8", shown("ZERO"))
    }

    fun testVariantsAndFunctionsOfAnEnumAndMembersOfABound() {
        val ofEnum = complete("fn body() { Shape::<caret> }")
        assertEquals(emptyList<String>(), listOf("Circle", "Square", "unit") - ofEnum.toSet())
        val ofBound = complete("fn body<T: Named + Default>() { T::<caret> }")
        assertEquals(setOf("name", "default"), ofBound.filter { it in setOf("name", "default", "origin", "fn") }.toSet())
        val ofSelf = complete("impl Point { fn again() -> Point { Self::<caret> } }")
        assertEquals(emptyList<String>(), listOf("origin", "ZERO", "len") - ofSelf.toSet())
    }

    fun testQualifiedTypePathsAfterColons() {
        val asTrait = complete("fn body() { <Point as Named>::<caret> }")
        assertEquals(listOf("name"), asTrait)
        assertEquals("name() &str", shown("name"))
        val bareType = complete("fn body() { <Point>::<caret> }")
        assertEquals(emptyList<String>(), listOf("origin", "ZERO", "len", "scaled", "name") - bareType.toSet())
        assertFalse(bareType.contains("fn") || bareType.contains("x"))
    }

    fun testAnUnknownReceiverFallsBackToTheNamesInScope() {
        val names = complete("fn body(p: Point) { missing.<caret> }")
        assertTrue(names.toString(), names.contains("p") && names.contains("Point"))
    }

    private var presentations: Map<String, String> = emptyMap()

    /** What the popup shows for a name: the name, what follows it, and the type. */
    private fun shown(name: String): String? = presentations[name]

    private fun complete(body: String): List<String> {
        val code = DECLARATIONS + body
        val offset = code.indexOf("<caret>")
        if (myFixture.tempDirFixture.getFile("library/core/src/lib.rt") == null) {
            addLibrary()
            myFixture.addFileToProject("app/BUILD.bazel", "rattle_binary(name = \"app\")")
        }
        val path = "app/src/main.rt"
        val text = code.replace("<caret>", "")
        val existing = myFixture.tempDirFixture.getFile(path)
        val file = if (existing == null) myFixture.addFileToProject(path, text).virtualFile else existing.also { myFixture.saveText(it, text) }
        myFixture.configureFromExistingVirtualFile(file)
        myFixture.editor.caretModel.moveToOffset(offset)
        val lookups = myFixture.completeBasic() ?: return emptyList()
        presentations = lookups.associate { lookup ->
            val presentation = LookupElementPresentation()
            lookup.renderElement(presentation)
            lookup.lookupString to "${presentation.itemText}${presentation.tailText.orEmpty()} ${presentation.typeText}"
        }
        return lookups.map { it.lookupString }
    }

    private companion object {
        const val DECLARATIONS = """
struct Point { x: u8, y: u16 }
impl Point {
    const ZERO: u8 = 0;
    fn len(&self) -> usize { 2 }
    fn origin() -> Point { Point { x: 0, y: 0 } }
    fn scaled(&self, by: u16, round: bool) -> Point { Point::origin() }
}
trait Named { fn name(&self) -> &str; }
impl Named for Point { fn name(&self) -> &str { "point" } }
enum Shape { Circle(u8), Square { side: u8 } }
impl Shape { fn unit() -> Shape { Shape::Circle(1) } }
"""
    }
}
