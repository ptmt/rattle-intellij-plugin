package com.anthropic.rattle.ide.rattle.types.psi

import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.rattle.types.RattleTypeInference
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil

/** [RattleTypeInference] as the IDE calls it: completion, related members, rendering, and places with no body. */
class RattleTypeInferenceApiTest : RattleInferenceTestCase() {
    fun testMembersThatAReceiverOffers() {
        val file = check(
            """
            use core::Deref;

            struct Point { x: u8, y: u8 }
            impl Point {
                fn get(&self) -> u8 { self.x }
                fn take(self) -> u8 { self.x }
            }
            trait Named { fn name(&self) -> &str; }
            impl Named for Point { fn name(&self) -> &str { "p" } }
            trait Other { fn other(&self); }

            fn members(point: &Point, list: Vec<Point>, tuple: (u8, bool), boxed: Box<Point>) {
                let a/*: &Point*/ = point;
                let b = list;
                let c = tuple;
                let d = boxed;
            }
            """
        )
        fun methods(name: String) = RattleTypeInference.methodsOf(initializer(file, name)).mapNotNull { it.name }.toSet()
        fun fields(name: String) = RattleTypeInference.fieldsOf(initializer(file, name)).map { describe(it) }

        // A shared reference is `Copy`, so it has what the library gives every such type.
        assertEquals(setOf("get", "take", "name", "clone", "drop", "into"), methods("a"))
        assertEquals(listOf("Point.x", "Point.y"), fields("a"))
        // A `Vec` has its own methods and those of the slice that it lends.
        // No `clone`: a `Point` is not `Clone`, so its `Vec` is not either.
        assertEquals(emptySet<String>(), setOf("push", "pop", "len", "is_empty", "iter", "first", "to_vec", "into_iter") - methods("b"))
        assertFalse(methods("b").contains("clone"))
        assertEquals(emptySet<String>(), methods("b").intersect(setOf("take", "other", "name")))
        assertEquals(emptyList<String>(), fields("c"))
        // Through the box: its own fields come first, then those of what it points to.
        assertEquals(emptySet<String>(), setOf("get", "take", "name", "deref") - methods("d"))
        assertEquals(emptyList<String>(), listOf("Point.x", "Point.y") - fields("d").toSet())
    }

    fun testMembersThatStandForOneAnother() {
        val file = check(
            """
            trait Shape {
                const SIDES: u8;
                type Unit;
                fn area(&self) -> u32;
                fn describe(&self) -> u32 { self.area()/*: u32*/ }
            }
            struct Square;
            struct Circle;
            impl Shape for Square { const SIDES: u8 = 4; type Unit = u8; fn area(&self) -> u32 { 1 } }
            impl Shape for Circle { const SIDES: u8 = 0; type Unit = u16; fn area(&self) -> u32 { 2 } fn describe(&self) -> u32 { 3 } }
            impl Circle { fn area_of_hole(&self) -> u32 { 0 } const SIDES_OF_HOLE: u8 = 0; }
            fn area() -> u32 { 0 }
            """
        )
        fun related(type: Class<out RattleNamedElement>, name: String, index: Int = 0): List<String> {
            val member = PsiTreeUtil.findChildrenOfType(file, type).filter { it.name == name }[index]
            return RattleTypeInference.relatedMembers(member).map { describe(it) }
        }
        val areas = listOf("Shape::area", "<Square as Shape>::area", "<Circle as Shape>::area")
        assertEquals(areas, related(RattleFnItem::class.java, "area", 0))
        assertEquals(areas, related(RattleFnItem::class.java, "area", 1))
        assertEquals(areas, related(RattleFnItem::class.java, "area", 2))
        assertEquals(listOf("area"), related(RattleFnItem::class.java, "area", 3))
        assertEquals(listOf("Shape::describe", "<Circle as Shape>::describe"), related(RattleFnItem::class.java, "describe"))
        assertEquals(listOf("Circle::area_of_hole"), related(RattleFnItem::class.java, "area_of_hole"))
        assertEquals(listOf("Shape::SIDES", "<Square as Shape>::SIDES", "<Circle as Shape>::SIDES"), related(RattleConstItem::class.java, "SIDES", 1))
        assertEquals(listOf("Shape::Unit", "<Square as Shape>::Unit", "<Circle as Shape>::Unit"), related(RattleTypeAliasItem::class.java, "Unit"))
    }

    fun testTypesAreWrittenAsAProgrammerWould() {
        val file = check(
            """
            trait Shape { fn area(&self) -> u32; }
            fn pick<T: Clone>(value: &T, shape: impl Shape, object: &dyn Shape, boxed: Box<dyn Shape + Send>) {
                let a/*: Vec<Option<&str>>*/ = Vec::<Option<&str>>::new();
                let b/*: fn(u8) -> bool*/ = { let f: fn(u8) -> bool = |n| n > 1; f };
                let c/*: &T*/ = value;
                let d/*: impl Shape*/ = shape;
                let e/*: &dyn Shape*/ = object;
                let f/*: Box<dyn Shape + Send>*/ = boxed;
                let g/*: (u8, [bool; 2], ())*/ = (1u8, [true, false], ());
                let h/*: &mut [u16]*/ = &mut [1u16, 2][..];
                let i/*: *const u8*/ = &raw const g.0;
                let j/*: &pin mut u8*/ = &pin mut 1u8;
                let k/*: Result<Vec<u8>, String>*/ = Ok::<Vec<u8>, String>(Vec::new());
                let l/*: T*/ = value.clone();
            }
            """
        )
        assertEquals("Vec<Option<&str>>", RattleTypeInference.renderedTypeOf(initializer(file, "a")))
    }

    fun testAPlaceWithNoBodyHasNoAnswer() {
        val file = check(
            """
            #[derive(Clone)]
            struct Point { x: u8, y: [u8; 2/*: usize*/] }
            trait Shape { fn area(&self) -> u32; }
            fn signature(point: Point) -> Point { point }
            """
        )
        val struct = find(file, RattleStructItem::class.java) { true }
        val field = find(file, RattleFieldDecl::class.java) { it.name == "x" }
        val declared = find(file, RattleFnItem::class.java) { it.name == "area" }
        assertNull(RattleTypeInference.inferenceOf(struct))
        assertNull(RattleTypeInference.inferenceOf(field))
        assertNull(RattleTypeInference.inferenceOf(declared))
        assertNull(RattleTypeInference.resolveMember(field))
        assertNull(RattleTypeInference.resolveField(field))
        assertNull(RattleTypeInference.typeOfBinding(field))
        // A path in a signature is in no body.
        val inSignature = find(file, RattlePath::class.java) { it.text == "Point" && PsiTreeUtil.getParentOfType(it, RattleRetType::class.java) != null }
        assertEquals(emptyList<Any>(), RattleTypeInference.resolveTypeRelativePath(inSignature))
        assertEquals(listOf(field), RattleTypeInference.relatedMembers(field))
    }

    fun testPathsThroughATypeOutsideABody() {
        check(
            """
            trait Shape {
                type Unit;
                const SIDES: usize;
                fn unit(&self) -> Self::Unit/*=> Shape::Unit*/;
                fn make() -> Self;
            }
            struct Square;
            impl Shape for Square {
                type Unit = u16;
                const SIDES: usize = 4;
                fn unit(&self) -> Self::Unit/*=> <Square as Shape>::Unit | Shape::Unit*/ { 1 }
                fn make() -> Square { Square }
            }
            fn first<I: Iterator>(items: I) -> Option<I::Item/*=> Iterator::Item*/> { None }
            fn second<I>(items: I) -> I::IntoIter/*=> IntoIterator::IntoIter*/
            where I: IntoIterator, I::Item/*=> IntoIterator::Item*/: Clone
            {
                let unit: Option<<Square as Shape>::Unit> = None;
                let item: Option<I::Item/*=> IntoIterator::Item*/> = None;
                items.into_iter()
            }
            struct Holder<I: Iterator, S: Shape> {
                item: I::Item/*=> Iterator::Item*/,
                unit: S::Unit/*=> Shape::Unit*/,
                sides: [u8; Square::SIDES/*=> <Square as Shape>::SIDES | Shape::SIDES*/],
            }
            type SquareUnit = Square::Unit/*=> <Square as Shape>::Unit | Shape::Unit*/;
            impl<I: Iterator, S: Shape> Holder<I, S> where I::Item/*=> Iterator::Item*/: Clone {}
            enum Tree { Leaf, Node }
            type Alias = Tree;
            impl Tree {
                fn leaf() -> Self { Self::Leaf/*=> Tree::Leaf*/ }
                fn node() -> Tree { Alias::Node/*=> Tree::Node*/ }
                fn is_leaf(&self) -> bool { match self { Self::Leaf/*=> Tree::Leaf*/ => true, Alias::Node/*=> Tree::Node*/ => false } }
            }
            fn values<S: Shape>() -> usize {
                let a/*: usize*/ = S::SIDES/*=> Shape::SIDES*/;
                let b/*: usize*/ = Square::SIDES/*=> <Square as Shape>::SIDES | Shape::SIDES*/;
                let c/*: Square*/ = Square::make/*=> <Square as Shape>::make | Shape::make*/();
                a + b
            }
            """
        )
    }

    /** A library with no macros: the call is not expanded, and a few macros still have a type. */
    fun testMacrosWhoseTypeIsEvident() {
        check(
            withMacros = false,
            code = """
            fn macros(name: &str) -> u8 {
                let a/*: ()*/ = println!("{}", name);
                let b/*: String*/ = format!("{}", name);
                let c/*: bool*/ = matches!(name, "x");
                let d/*: ()*/ = assert!(c);
                let e/*: &str*/ = stringify!(a b);
                let f/*: u32*/ = line!();
                let g/*: Vec<{unknown}>*/ = vec![1u8, 2];
                let h/*: usize*/ = g.len();
                let i/*: {unknown}*/ = custom!(1);
                let j/*: ()*/ = assert_eq!(a, d);
                if c { panic!("x") } else { unreachable!() }
            }
            """
        )
    }

    /** The expression after `=` of `let name = ..`. */
    private fun initializer(file: PsiFile, name: String): RattleExpr {
        val binding = find(file, RattlePatBinding::class.java) { it.name == name }
        return PsiTreeUtil.getParentOfType(binding, RattleLetStmt::class.java)!!.initializer!!
    }
}
