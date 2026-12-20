package com.anthropic.rattle.ide.rattle.types

import com.anthropic.rattle.ide.rattle.types.lookup.MethodLookupResult
import com.anthropic.rattle.ide.rattle.types.testing.MINI_CORE
import com.anthropic.rattle.ide.rattle.types.testing.Session
import com.anthropic.rattle.ide.rattle.types.testing.TestProgram
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Method lookup in the compiler's order (`compiler/typeck/src/checker/methods/search.rt`). */
class MethodLookupTest {
    private val program = TestProgram(
        MINI_CORE,
        """
        struct Point { x: i32, y: i32 }
        impl Point {
            fn new(x: i32, y: i32) -> Point;
            fn by_value(self) -> i32;
            fn by_ref(&self) -> i32;
            fn by_mut(&mut self) -> i32;
            fn pinned(&pin mut self) -> i32;
            fn boxed(self: Box<Self>) -> i32;
            fn counted(self: &Rc<Self>) -> i32;
            fn generic<T>(&self, value: T) -> (i32, T);
            fn shadowed(&self) -> u8;
        }
        trait Shape { fn area(&self) -> u32; fn scale(self, by: u32) -> Self; fn shadowed(&self) -> u16; }
        impl Shape for Point { fn area(&self) -> u32; fn scale(self, by: u32) -> Point; fn shadowed(&self) -> u16; }
        trait Other { fn area(&self) -> u64; }
        impl Other for Point { fn area(&self) -> u64; }
        struct Circle;
        impl Shape for Circle { fn area(&self) -> u32; fn scale(self, by: u32) -> Circle; fn shadowed(&self) -> u16; }

        // A trait for the reference itself.
        trait Far { fn depth(self) -> u8; }
        impl Far for &Point { fn depth(self) -> u8; }

        struct Wrapper<T>(T);
        impl<T> Deref for Wrapper<T> { type Target = T; fn deref(&self) -> &T; }
        impl<T> Wrapper<T> { fn inner(&self) -> &T; fn by_ref(&self) -> bool; }
        impl<T: Clone> Wrapper<T> { fn cloned_inner(&self) -> T; }
        impl Wrapper<u8> { fn only_bytes(&self) -> u8; }

        trait Loud { fn shout(&self) -> String; }
        impl Loud for str { fn shout(&self) -> String; }
        impl<T> Loud for [T] { fn shout(&self) -> String; }

        trait Describe { fn describe(&self) -> String; }
        impl<T: Shape> Describe for T { fn describe(&self) -> String; }

        fn generic<T: Shape + Clone, U>(t: T, u: U);
        fn iterates<I: Iterator<Item = u8>>(i: I);
        fn returned() -> impl Shape;
        """,
    )

    private fun session(inItem: String? = null, checked: Boolean = false, traits: Set<String>? = null) =
        Session(program, inItem, checked, traits)

    @Test
    fun inherentMethodsByValueAndByBorrow() {
        val s = session()
        assertEquals("Point::by_value(Point) -> i32", s.method("Point", "by_value"))
        assertEquals("Point::by_ref(&Point) -> i32", s.method("Point", "by_ref"))
        assertEquals("Point::by_mut(&mut Point) -> i32", s.method("Point", "by_mut"))
        assertEquals("Point::pinned(&pin mut Point) -> i32", s.method("Point", "pinned"))
        assertEquals("not found", s.method("Point", "missing"))
        // A function with no receiver is no method.
        assertEquals("not found", s.method("Point", "new"))
    }

    @Test
    fun theReceiverIsDereferenced() {
        val s = session()
        assertEquals("Point::by_ref(&Point) -> i32", s.method("&Point", "by_ref"))
        assertEquals("Point::by_ref(&Point) -> i32", s.method("&&Point", "by_ref"))
        assertEquals("Point::by_ref(&Point) -> i32", s.method("&mut Point", "by_ref"))
        assertEquals("Point::by_mut(&mut Point) -> i32", s.method("&mut Point", "by_mut"))
        assertEquals("Point::by_value(Point) -> i32", s.method("&Point", "by_value"))
        assertEquals("Point::by_ref(&Point) -> i32", s.method("Box<Point>", "by_ref"))
        assertEquals("Point::by_ref(&Point) -> i32", s.method("&Rc<Box<Point>>", "by_ref"))
        // The wrapper's own `by_ref` comes first, at the first step, and `Deref` leads on to the point's others.
        assertEquals("Wrapper<T>::by_ref(&Wrapper<Wrapper<Point>>) -> bool", s.method("Wrapper<Wrapper<Point>>", "by_ref"))
        assertEquals("Point::by_mut(&mut Point) -> i32", s.method("Wrapper<Wrapper<Point>>", "by_mut"))
        val found = s.cx.methods.lookup(s.ty("&Rc<Box<Point>>"), "by_ref") as MethodLookupResult.Found
        assertEquals(listOf("&Rc<Box<Point>>", "Rc<Box<Point>>", "Box<Point>"), found.pick.derefs.map(s::show))
        assertEquals(Access.SHARED, found.pick.autoref)
    }

    @Test
    fun selfInAPointer() {
        val s = session()
        assertEquals("Point::boxed(Box<Point>) -> i32", s.method("Box<Point>", "boxed"))
        assertEquals("Point::counted(&Rc<Point>) -> i32", s.method("Rc<Point>", "counted"))
        assertEquals("Point::counted(&Rc<Point>) -> i32", s.method("&Rc<Point>", "counted"))
        // A plain `Point` is in no box.
        assertEquals("not found", s.method("Point", "boxed"))
        assertEquals("not found", s.method("Rc<Point>", "boxed"))
    }

    @Test
    fun inherentComesBeforeATraits() {
        val s = session()
        assertEquals("Point::shadowed(&Point) -> u8", s.method("Point", "shadowed"))
        assertEquals("Shape::shadowed(&Circle) -> u16", s.method("Circle", "shadowed"))
    }

    @Test
    fun traitMethodsNeedTheirTraitInScope() {
        val both = session()
        assertEquals("ambiguous: Shape::area, Other::area", both.method("Point", "area"))
        val shape = session(traits = setOf("Shape"))
        assertEquals("Shape::area(&Point) -> u32", shape.method("Point", "area"))
        assertEquals("Shape::scale(Point, u32) -> Point", shape.method("Point", "scale"))
        assertEquals("Shape::area(&Circle) -> u32", shape.method("&&Circle", "area"))
        val none = session(traits = emptySet())
        assertEquals("not found", none.method("Point", "area"))
        // A type that doesn't implement the trait doesn't get its methods.
        assertEquals("not found", shape.method("Wrapper<u8>", "area"))
        assertEquals("Shape::area(&Point) -> u32", shape.method("Wrapper<Point>", "area"))
    }

    @Test
    fun theImplThatRuns() {
        val s = session()
        assertEquals("<Point as Shape>::area", s.implMethod("Point: Shape", "area"))
        assertEquals("<Circle as Shape>::area", s.implMethod("Circle: Shape", "area"))
        assertEquals("<T as Describe>::describe", s.implMethod("Point: Describe", "describe"))
        // Only a bound is known, so the trait's own declaration is the target.
        assertEquals("Shape::area", session("generic").implMethod("T: Shape", "area"))
    }

    @Test
    fun aTraitForTheReferenceItself() {
        val s = session()
        assertEquals("Far::depth(&Point) -> u8", s.method("&Point", "depth"))
        // A place of the type is borrowed for it.
        assertEquals("Far::depth(&Point) -> u8", s.method("Point", "depth"))
        assertEquals("not found", s.method("Circle", "depth"))
    }

    @Test
    fun blanketImplsApplyWhereTheirBoundsHold() {
        val s = session()
        assertEquals("Describe::describe(&Point) -> String", s.method("Point", "describe"))
        assertEquals("not found", s.method("u8", "describe"))
        assertEquals("Describe::describe(&T) -> String", session("generic").method("T", "describe"))
        assertEquals("not found", session("generic").method("U", "describe"))
    }

    @Test
    fun aParametersBoundsLendTheirMethodsWithNoImport() {
        val s = session("generic", traits = emptySet())
        assertEquals("Shape::area(&T) -> u32", s.method("T", "area"))
        assertEquals("Shape::area(&T) -> u32", s.method("&T", "area"))
        assertEquals("Shape::scale(T, u32) -> T", s.method("T", "scale"))
        assertEquals("Clone::clone(&T) -> T", s.method("T", "clone"))
        assertEquals("not found", s.method("U", "area"))
        assertEquals("Iterator::next(&mut I) -> Option<u8>", session("iterates", traits = emptySet()).method("I", "next"))
    }

    @Test
    fun dynAndImplTraitLendTheirTraits() {
        val s = session(traits = emptySet())
        assertEquals("Shape::area(&dyn Shape) -> u32", s.method("&dyn Shape", "area"))
        assertEquals("Shape::area(&dyn Shape) -> u32", s.method("Box<dyn Shape>", "area"))
        assertEquals("Shape::area(&dyn Shape) -> u32", s.method("&mut dyn Shape", "area"))
        assertEquals("Shape::area(&dyn Shape) -> u32", s.method("Rc<dyn Shape>", "area"))
        assertEquals("Iterator::next(&mut dyn Iterator<Item = u8>) -> Option<u8>", s.method("&mut dyn Iterator<Item = u8>", "next"))
        assertEquals("Iterator::next(&mut dyn Iterator<Item = u8>) -> Option<u8>", s.method("Box<dyn Iterator<Item = u8>>", "next"))
        val opaque = program.fnSignature(program.fn("returned")).ret
        assertEquals("Shape::area(&impl Shape) -> u32", s.method(opaque, "area"))
    }

    @Test
    fun anInherentImplsBoundsPickAmongImpls() {
        val s = session()
        assertEquals("Wrapper<T>::inner(&Wrapper<String>) -> &String", s.method("Wrapper<String>", "inner"))
        assertEquals("Wrapper<T>::cloned_inner(&Wrapper<String>) -> String", s.method("Wrapper<String>", "cloned_inner"))
        assertEquals("Wrapper<u8>::only_bytes(&Wrapper<u8>) -> u8", s.method("Wrapper<u8>", "only_bytes"))
        assertEquals("not found", s.method("Wrapper<String>", "only_bytes"))
    }

    @Test
    fun genericMethodsAndTurbofish() {
        val s = session()
        assertEquals("Point::generic(&Point, _) -> (i32, _)", s.method("Point", "generic"))
        assertEquals("Point::generic(&Point, String) -> (i32, String)", s.method("Point", "generic", "String"))
        assertEquals("Option<T>::ok_or(Option<u8>, &str) -> Result<u8, &str>", s.method("Option<u8>", "ok_or", "&str"))
    }

    @Test
    fun slicesAndTextAreStructsWhoseMethodsTakeThemByValue() {
        val s = session()
        assertEquals("&[T]::len(&[u8]) -> usize", s.method("&[u8]", "len"))
        assertEquals("&[T]::iter(&[u8]) -> Iter<u8>", s.method("&[u8]", "iter"))
        assertEquals("&[T]::first(&[String]) -> Option<&String>", s.method("&[String]", "first"))
        // A `&mut [T]` lends a `&[T]` for the methods of that.
        assertEquals("&[T]::len(&[u8]) -> usize", s.method("&mut [u8]", "len"))
        assertEquals("&mut [T]::swap(&mut [u8], usize, usize) -> ()", s.method("&mut [u8]", "swap"))
        assertEquals("not found", s.method("&[u8]", "swap"))
        assertEquals("&str::len(&str) -> usize", s.method("&str", "len"))
        assertEquals("&str::as_bytes(&str) -> &[u8]", s.method("&str", "as_bytes"))
        assertEquals("&str::chars(&str) -> Chars", s.method("&&str", "chars"))
    }

    @Test
    fun aVecLendsItsSliceAndAStringItsText() {
        val s = session()
        // `Vec` has its own `len`, which comes first, and gets `iter` from the slice that it lends.
        assertEquals("Vec<T, A>::len(&Vec<u8>) -> usize", s.method("Vec<u8>", "len"))
        assertEquals("&[T]::iter(&[u8]) -> Iter<u8>", s.method("Vec<u8>", "iter"))
        assertEquals("&[T]::iter(&[String]) -> Iter<String>", s.method("&Vec<String>", "iter"))
        assertEquals("&mut [T]::iter_mut(&mut [u8]) -> IterMut<u8>", s.method("Vec<u8>", "iter_mut"))
        assertEquals("&[T]::first(&[u8]) -> Option<&u8>", s.method("&mut Vec<u8>", "first"))
        assertEquals("&[T]::iter(&[u8]) -> Iter<u8>", s.method("Box<Vec<u8>>", "iter"))
        assertEquals("String::as_bytes(&String) -> &[u8]", s.method("String", "as_bytes"))
        assertEquals("&str::chars(&str) -> Chars", s.method("String", "chars"))
        assertEquals("&str::len(&str) -> usize", s.method("&String", "len"))
        assertEquals("&str::len(&str) -> usize", s.method("Box<str>", "len"))
        assertEquals("&[T]::len(&[u8]) -> usize", s.method("Rc<[u8]>", "len"))
        val found = s.cx.methods.lookup(s.ty("&Vec<u8>"), "iter") as MethodLookupResult.Found
        assertTrue(found.pick.isUnsized)
        assertEquals(listOf("&Vec<u8>", "Vec<u8>"), found.pick.derefs.map(s::show))
    }

    @Test
    fun arraysLendASlice() {
        val s = session()
        assertEquals("&[T]::len(&[u8]) -> usize", s.method("[u8; 4]", "len"))
        assertEquals("&[T]::iter(&[u8]) -> Iter<u8>", s.method("&[u8; 4]", "iter"))
        assertEquals("&mut [T]::swap(&mut [u8], usize, usize) -> ()", s.method("[u8; 4]", "swap"))
    }

    @Test
    fun traitsThatAreImplementedForStrAndSlices() {
        val s = session()
        assertEquals("<&str as Loud>::shout(&str) -> String", s.method("&str", "shout"))
        assertEquals("<&str as Loud>::shout(&str) -> String", s.method("String", "shout"))
        assertEquals("<&[T] as Loud>::shout(&[u8]) -> String", s.method("&[u8]", "shout"))
        assertEquals("<&[T] as Loud>::shout(&[u8]) -> String", s.method("Vec<u8>", "shout"))
        assertEquals("<&str as ToString>::to_string(&str) -> String", s.method("&str", "to_string"))
        assertEquals("ToString::to_string(&u8) -> String", s.method("u8", "to_string"))
    }

    @Test
    fun theTwoVersionsOfALibraryMember() {
        assertEquals("&[T]::split_at(&[u8], usize) -> (&[u8], &[u8])", session().method("&[u8]", "split_at"))
        val plain = session().cx.methods.lookup(session().ty("&[u8]"), "split_at") as MethodLookupResult.Found
        val checkedSession = session(checked = true)
        val checked = checkedSession.cx.methods.lookup(checkedSession.ty("&[u8]"), "split_at") as MethodLookupResult.Found
        // A module with checked operations sees the version that panics.
        assertTrue(plain.pick.method != checked.pick.method)
        assertTrue(program.implData((checked.pick.owner as ItemOwner.Impl).def).isCheckedVersion)
        assertEquals("&[T]::len(&[u8]) -> usize", checkedSession.method("&[u8]", "len"))
    }

    @Test
    fun anUnknownReceiverPicksNothing() {
        val s = session()
        assertEquals("unknown receiver", s.method("?a", "len"))
        assertEquals("unknown receiver", s.method("&?a", "len"))
        assertEquals("unknown receiver", s.method(Ty.Unknown, "len"))
        // The element is not needed to find a `Vec`'s method.
        assertEquals("Vec<T, A>::len(&Vec<_>) -> usize", s.method("Vec<?b>", "len"))
        assertEquals("Vec<T, A>::push(&mut Vec<_>, _) -> ()", s.method("Vec<?b>", "push"))
    }

    @Test
    fun methodsOfTheLibrarysEnums() {
        val s = session()
        assertEquals("Option<T>::unwrap(Option<u8>) -> u8", s.method("Option<u8>", "unwrap"))
        assertEquals("Option<T>::as_ref(&Option<String>) -> Option<&String>", s.method("Option<String>", "as_ref"))
        assertEquals("Option<T>::unwrap(Option<u8>) -> u8", s.method("&Option<u8>", "unwrap"))
        assertEquals("Result<T, E>::ok(Result<u8, String>) -> Option<u8>", s.method("Result<u8, String>", "ok"))
        assertEquals("Clone::clone(&Option<u8>) -> Option<u8>", s.method("Option<u8>", "clone"))
        assertEquals("Clone::clone(&String) -> String", s.method("&String", "clone"))
        // `Clone` for a reference copies the reference, so the target's own `clone` comes first.
        assertEquals("Clone::clone(&Vec<u8>) -> Vec<u8>", s.method("&Vec<u8>", "clone"))
        assertEquals("Clone::clone(&&Point) -> &Point", s.method("&Point", "clone"))
    }

    @Test
    fun completionListsWhatLookupWouldFind() {
        val s = session(traits = setOf("Shape", "Clone"))
        val names = s.cx.methods.candidates(s.ty("&Wrapper<Point>")).map { program.describe(it.method) }.toSet()
        assertTrue(names.toString(), names.containsAll(setOf("Wrapper<T>::inner", "Wrapper<T>::by_ref", "Point::by_value", "Point::by_mut", "Shape::area", "Shape::scale")))
        // The wrapper's `by_ref` hides the point's.
        assertTrue("Point::by_ref" !in names)
        val vec = s.cx.methods.candidates(s.ty("Vec<u8>")).map { program.describe(it.method) }.toSet()
        assertTrue(vec.toString(), vec.containsAll(setOf("Vec<T, A>::push", "Vec<T, A>::len", "&[T]::iter", "&[T]::first", "&mut [T]::swap")))
    }

    @Test
    fun fieldsThroughDereferences() {
        val s = session()
        assertEquals("i32", s.field("Point", "x"))
        assertEquals("i32", s.field("&mut Box<Point>", "y"))
        assertEquals("no field", s.field("Point", "z"))
        assertEquals("Point", s.field("Wrapper<Point>", "0"))
        assertEquals("i32", s.field("Wrapper<Point>", "x"))
        assertEquals("bool", s.field("&(u8, bool)", "1"))
        assertEquals("Option<String>", s.field("Wrapper<Option<String>>", "0"))
        assertEquals("usize", s.field("Range<usize>", "start"))
        assertEquals(listOf("0", "x", "y"), s.cx.members.fields(s.ty("&Wrapper<Point>")).map { it.field?.let(program::name) ?: "?" })
    }
}
