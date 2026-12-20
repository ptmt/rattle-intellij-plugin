package com.anthropic.rattle.ide.rattle

import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.rattle.refactoring.RattleNamesValidator
import com.anthropic.rattle.ide.rattle.refactoring.RattleRefactoringSupportProvider
import com.intellij.lang.LanguageNamesValidation
import com.intellij.lang.LanguageRefactoringSupport
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.refactoring.BaseRefactoringProcessor
import com.intellij.refactoring.safeDelete.SafeDeleteProcessor
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RattleRefactoringTest : BasePlatformTestCase() {
    fun testRenameOfAParameterReachesItsContractAndStopsAtAClosureParameterOfTheSameName() {
        myFixture.configureByText(
            "run.rt",
            """
            fn run(cou<caret>nt: u32) -> u32
                requires { count.now < 10 }
            {
                let total = count + 1;
                let doubled = |count: u32| count * 2;
                total + doubled(count)
            }
            """.trimIndent(),
        )

        myFixture.renameElementAtCaret("amount")

        myFixture.checkResult(
            """
            fn run(amount: u32) -> u32
                requires { amount.now < 10 }
            {
                let total = amount + 1;
                let doubled = |count: u32| count * 2;
                total + doubled(amount)
            }
            """.trimIndent(),
        )
    }

    fun testRenameOfABindingStopsWhereAPatternBindsTheNameAgain() {
        myFixture.configureByText(
            "run.rt",
            """
            fn run(input: Option<u32>) -> u32 {
                let to<caret>tal = 1;
                if let Some(total) = lookup(total) {
                    return total;
                }
                match input {
                    Some(total) if total > 2 => total,
                    other => total,
                }
            }
            """.trimIndent(),
        )

        myFixture.renameElementAtCaret("sum")

        myFixture.checkResult(
            """
            fn run(input: Option<u32>) -> u32 {
                let sum = 1;
                if let Some(total) = lookup(sum) {
                    return total;
                }
                match input {
                    Some(total) if total > 2 => total,
                    other => sum,
                }
            }
            """.trimIndent(),
        )
    }

    fun testRenameOfAFieldWritesShorthandsInFull() {
        myFixture.configureByText(
            "point.rt",
            """
            struct Point { <caret>x: u32, y: u32 }
            fn make(x: u32) -> Point {
                let y = 0;
                Point { x, y }
            }
            fn read(point: Point) -> u32 {
                let Point { x, y: other } = point;
                x + other + point.x
            }
            """.trimIndent(),
        )

        myFixture.renameElementAtCaret("left")

        myFixture.checkResult(
            """
            struct Point { left: u32, y: u32 }
            fn make(x: u32) -> Point {
                let y = 0;
                Point { left: x, y }
            }
            fn read(point: Point) -> u32 {
                let Point { left: x, y: other } = point;
                x + other + point.left
            }
            """.trimIndent(),
        )
    }

    fun testRenameOfALocalKeepsTheFieldOfAShorthand() {
        myFixture.configureByText(
            "point.rt",
            """
            struct Point { x: u32, y: u32 }
            fn make(<caret>x: u32) -> Point {
                Point { x, y: x }
            }
            fn read(point: Point) -> u32 {
                let Point { x, y } = point;
                x + y
            }
            """.trimIndent(),
        )

        myFixture.renameElementAtCaret("start")
        val binding = PsiTreeUtil.findChildrenOfType(myFixture.file, RattlePatBinding::class.java).first { it.name == "x" }
        myFixture.renameElement(binding, "first")

        myFixture.checkResult(
            """
            struct Point { x: u32, y: u32 }
            fn make(start: u32) -> Point {
                Point { x: start, y: start }
            }
            fn read(point: Point) -> u32 {
                let Point { x: first, y } = point;
                first + y
            }
            """.trimIndent(),
        )
    }

    fun testRenameOfATraitMethodRenamesItsImplementationsAndTheirCalls() {
        myFixture.configureByText(
            "shape.rt",
            """
            trait Shape {
                fn area(&self) -> u32;
                fn twice(&self) -> u32 { self.area() * 2 }
            }
            struct Square { side: u32 }
            struct Circle { radius: u32 }
            impl Shape for Square {
                fn ar<caret>ea(&self) -> u32 { self.side }
            }
            impl Shape for Circle {
                fn area(&self) -> u32 { self.radius }
            }
            impl Circle {
                fn area_of_hole(&self) -> u32 { 0 }
            }
            fn total(square: Square, circle: &Circle, any: impl Shape) -> u32 {
                square.area() + circle.area() + square.twice() + any.area()
            }
            """.trimIndent(),
        )

        // started at one implementation: the trait and the other implementation follow
        myFixture.renameElementAtCaret("surface")

        myFixture.checkResult(
            """
            trait Shape {
                fn surface(&self) -> u32;
                fn twice(&self) -> u32 { self.surface() * 2 }
            }
            struct Square { side: u32 }
            struct Circle { radius: u32 }
            impl Shape for Square {
                fn surface(&self) -> u32 { self.side }
            }
            impl Shape for Circle {
                fn surface(&self) -> u32 { self.radius }
            }
            impl Circle {
                fn area_of_hole(&self) -> u32 { 0 }
            }
            fn total(square: Square, circle: &Circle, any: impl Shape) -> u32 {
                square.surface() + circle.surface() + square.twice() + any.surface()
            }
            """.trimIndent(),
        )
    }

    fun testRenameOfTraitAssociatedTypeAndConstRenamesImplsAndTypePaths() {
        val file = myFixture.configureByText(
            "shape.rt",
            """
            trait Shape {
                type Un<caret>it;
                const SIDES: usize;
                fn unit(&self) -> Self::Unit;
            }
            struct Square;
            impl Shape for Square {
                type Unit = u16;
                const SIDES: usize = 4;
                fn unit(&self) -> Self::Unit { 1 }
            }
            fn take<S: Shape>(s: S) -> S::Unit {
                let _a: Square::Unit = s.unit();
                let _b: <Square as Shape>::Unit = 2;
                let _n: usize = Square::SIDES + S::SIDES + <Square as Shape>::SIDES;
                s.unit()
            }
            """.trimIndent(),
        )

        myFixture.renameElementAtCaret("Measure")
        val sides = PsiTreeUtil.findChildrenOfType(file, RattleConstItem::class.java).last { it.name == "SIDES" }
        myFixture.renameElement(sides, "EDGES")

        myFixture.checkResult(
            """
            trait Shape {
                type Measure;
                const EDGES: usize;
                fn unit(&self) -> Self::Measure;
            }
            struct Square;
            impl Shape for Square {
                type Measure = u16;
                const EDGES: usize = 4;
                fn unit(&self) -> Self::Measure { 1 }
            }
            fn take<S: Shape>(s: S) -> S::Measure {
                let _a: Square::Measure = s.unit();
                let _b: <Square as Shape>::Measure = 2;
                let _n: usize = Square::EDGES + S::EDGES + <Square as Shape>::EDGES;
                s.unit()
            }
            """.trimIndent(),
        )
    }

    fun testFindUsagesAndRenameDisambiguateFieldsAndMethodsByType() {
        val file = myFixture.configureByText(
            "types.rt",
            """
            struct Point { <caret>x: u8 }
            struct Other { x: u8 }
            impl Point { fn len(&self) -> usize { self.x as usize } }
            impl Other { fn len(&self) -> usize { self.x as usize } }
            fn run(p: Point, o: Other) -> usize {
                let a = p.x;
                let b = o.x;
                p.len() + o.len() + Point::len(&p) + Other::len(&o)
            }
            """.trimIndent(),
        )
        val pointX = PsiTreeUtil.findChildrenOfType(file, RattleFieldDecl::class.java).first { it.name == "x" }
        val pointLen = PsiTreeUtil.findChildrenOfType(file, RattleFnItem::class.java).first { it.name == "len" }
        assertEquals(2, myFixture.findUsages(pointX).size)
        assertEquals(2, myFixture.findUsages(pointLen).size)

        myFixture.renameElementAtCaret("left")
        myFixture.renameElement(pointLen, "size")

        myFixture.checkResult(
            """
            struct Point { left: u8 }
            struct Other { x: u8 }
            impl Point { fn size(&self) -> usize { self.left as usize } }
            impl Other { fn len(&self) -> usize { self.x as usize } }
            fn run(p: Point, o: Other) -> usize {
                let a = p.left;
                let b = o.x;
                p.size() + o.len() + Point::size(&p) + Other::len(&o)
            }
            """.trimIndent(),
        )
    }

    fun testRenameOfAModuleRenamesItsFileAndTheDirectoryOfItsSubmodules() {
        myFixture.addFileToProject("src/shapes.rt", "pub mod round;\npub struct Square;\npub fn make() -> Square { Square }")
        myFixture.addFileToProject("src/shapes/round.rt", "use super::Square;\npub struct Circle;")
        val lib = myFixture.addFileToProject(
            "src/lib.rt",
            """
            mod shapes;
            use shapes::Square;
            use crate::shapes::round::Circle;
            fn build() -> crate::shapes::Square { shapes::make() }
            """.trimIndent(),
        )
        val module = PsiTreeUtil.findChildOfType(lib, RattleModItem::class.java)!!

        myFixture.renameElement(module, "figures")

        assertEquals(
            """
            mod figures;
            use figures::Square;
            use crate::figures::round::Circle;
            fn build() -> crate::figures::Square { figures::make() }
            """.trimIndent(),
            lib.text,
        )
        assertNotNull(myFixture.findFileInTempDir("src/figures.rt"))
        assertNotNull(myFixture.findFileInTempDir("src/figures/round.rt"))
        assertNull(myFixture.findFileInTempDir("src/shapes.rt"))

        // and from the side of the file
        val file = myFixture.psiManager.findFile(myFixture.findFileInTempDir("src/figures.rt"))!!
        myFixture.renameElement(file, "forms.rt")

        assertTrue(lib.text, lib.text.startsWith("mod forms;\nuse forms::Square;\nuse crate::forms::round::Circle;"))
        assertNotNull(myFixture.findFileInTempDir("src/forms/round.rt"))
    }

    fun testRenameKeepsTheNameThatAnImportGives() {
        myFixture.addFileToProject("src/lib.rt", "mod store;\nmod user;")
        val store = myFixture.addFileToProject("src/store.rt", "pub struct Buffer;\nimpl Buffer { pub fn new() -> Buffer { Buffer } }")
        val user = myFixture.addFileToProject(
            "src/user.rt",
            """
            use crate::store::Buffer as B;
            fn build() -> B { B::new() }
            """.trimIndent(),
        )

        myFixture.renameElement(PsiTreeUtil.findChildOfType(store, RattleStructItem::class.java)!!, "Chunk")

        assertEquals("pub struct Chunk;\nimpl Chunk { pub fn new() -> Chunk { Chunk } }", store.text)
        assertEquals("use crate::store::Chunk as B;\nfn build() -> B { B::new() }", user.text)
    }

    fun testRenameOfALabelAndOfALifetime() {
        myFixture.configureByText(
            "labels.rt",
            """
            fn first<'a>(items: &'a [u8], other: &'static u8) -> &'a u8 {
                'ou<caret>ter: loop {
                    'inner: loop { break 'outer; }
                    continue 'outer;
                }
            }
            """.trimIndent(),
        )
        myFixture.renameElementAtCaret("'scan")
        val lifetime = PsiTreeUtil.findChildOfType(myFixture.file, RattleLifetimeParam::class.java)!!
        myFixture.renameElement(lifetime, "'items")

        myFixture.checkResult(
            """
            fn first<'items>(items: &'items [u8], other: &'static u8) -> &'items u8 {
                'scan: loop {
                    'inner: loop { break 'scan; }
                    continue 'scan;
                }
            }
            """.trimIndent(),
        )
    }

    fun testNewNamesAreCheckedAndRenameInTheEditorIsOffered() {
        val validator = LanguageNamesValidation.INSTANCE.forLanguage(RattleLanguage)
        assertTrue(validator is RattleNamesValidator)
        assertTrue(validator.isIdentifier("x1", project))
        assertTrue(validator.isIdentifier("safe", project)) // a word of contracts, but a plain name elsewhere
        for (name in listOf("fn", "Self", "a b", "1x", "", "a::b")) {
            assertFalse(name, validator.isIdentifier(name, project))
        }
        assertTrue(validator.isKeyword("match", project))

        val file = myFixture.configureByText("names.rt", "struct Pair<T> { first: T }\nfn swap(pair: Pair<u8>) { let other = pair; }")
        val support = LanguageRefactoringSupport.getInstance().forLanguage(RattleLanguage)
        assertTrue(support is RattleRefactoringSupportProvider)
        fun <T : PsiElement> find(type: Class<T>): T = PsiTreeUtil.findChildOfType(file, type)!!
        val bindings = PsiTreeUtil.findChildrenOfType(file, RattlePatBinding::class.java).toList()
        assertEquals(listOf(true, false), bindings.map { it.isParameter })
        for (local in bindings + find(RattleTypeParam::class.java)) {
            assertTrue(local.text, support.isInplaceRenameAvailable(local, null))
        }
        for (item in listOf(find(RattleStructItem::class.java), find(RattleFnItem::class.java), find(RattleFieldDecl::class.java))) {
            assertTrue(item.text, support.isMemberInplaceRenameAvailable(item, null))
            assertFalse(item.text, support.isInplaceRenameAvailable(item, null))
        }
    }

    fun testSafeDeleteRemovesAnUnusedItemAndRefusesAUsedOne() {
        val file = myFixture.configureByText(
            "items.rt",
            """
            fn unused() {}
            fn used() {}
            fn main() { used(); }
            """.trimIndent(),
        )
        fun function(name: String) = PsiTreeUtil.findChildrenOfType(file, RattleFnItem::class.java).first { it.name == name }

        SafeDeleteProcessor.createInstance(project, null, arrayOf<PsiElement>(function("unused")), false, false).run()
        assertEquals("fn used() {}\nfn main() { used(); }", file.text.trim())

        try {
            SafeDeleteProcessor.createInstance(project, null, arrayOf<PsiElement>(function("used")), false, false).run()
            fail("a used function was deleted")
        } catch (_: BaseRefactoringProcessor.ConflictsInTestsException) {
        }
        assertEquals("fn used() {}\nfn main() { used(); }", file.text.trim())
    }
}
