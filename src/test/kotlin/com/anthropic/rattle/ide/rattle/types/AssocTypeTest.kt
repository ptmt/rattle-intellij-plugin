package com.anthropic.rattle.ide.rattle.types

import com.anthropic.rattle.ide.rattle.types.solve.Certainty.MAYBE
import com.anthropic.rattle.ide.rattle.types.solve.Certainty.NO
import com.anthropic.rattle.ide.rattle.types.solve.Certainty.YES
import com.anthropic.rattle.ide.rattle.types.testing.MINI_CORE
import com.anthropic.rattle.ide.rattle.types.testing.Session
import com.anthropic.rattle.ide.rattle.types.testing.TestProgram
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Associated types: through an impl, through a bound, rigid, with defaults, generic, and of supertraits. */
class AssocTypeTest {
    private val program = TestProgram(
        MINI_CORE,
        """
        struct Unit;
        struct Wrapper<T>(T);
        struct Pair<T>(T);
        struct Local;

        trait Shape { type Area; type Scale = u8; fn area(&self) -> Self::Area; }
        impl Shape for Unit { type Area = u32; }
        impl<T: Shape> Shape for Wrapper<T> { type Area = Option<T::Area>; type Scale = f64; }

        trait Container { type Item; type Iter: Iterator<Item = Self::Item>; fn items(&self) -> Self::Iter; }
        impl<T> Container for Wrapper<T> { type Item = T; type Iter = OptionIter<T>; }

        // tests/language/families
        trait Family { type Of<T>; fn wrap<T>(&self, value: T) -> Self::Of<T>; }
        struct Boxes;
        impl Family for Boxes { type Of<T> = Box<T>; }
        struct Tagged(u64);
        impl Family for Tagged { type Of<T> = (u64, T); }

        // tests/language/rival_impls/app
        trait Small {}
        impl Small for u8 {}
        trait Gives { type Out: Default; }
        impl<T: Small> Gives for Pair<T> { type Out = u8; }
        impl Gives for Pair<Local> { type Out = String; }

        // tests/language/supertrait_routes
        trait Base: Copy + Add<Output = Self> {}
        trait A0: Base {}
        trait B0: Base {}
        trait A1: A0 + B0 {}
        trait B1: A0 + B0 {}
        trait A2: A1 + B1 {}
        trait B2: A1 + B1 {}
        impl Base for u8 {}
        impl A0 for u8 {}
        impl B0 for u8 {}
        impl A1 for u8 {}
        impl B1 for u8 {}
        impl A2 for u8 {}
        impl B2 for u8 {}
        trait Space { type Scalar: A2; }
        impl Space for () { type Scalar = u8; }

        fn through_bound<I: Iterator<Item = u8>, J: Iterator>(i: I, j: J);
        fn with_container<C: Container>(c: C) where C::Item: Clone;
        fn double<T: A2 + B2>(it: T) -> T;
        fn double_in<S: Space>(it: S::Scalar) -> S::Scalar;
        fn family<F: Family>(f: F) -> F::Of<u8>;
        fn fixed<F: Family<Of<u8> = String>>(f: F);
        fn sums<T: Add<u8, Output = bool> + Add<T>>(t: T);
        """,
    )

    private fun session(inItem: String? = null) = Session(program, inItem)

    @Test
    fun throughTheChosenImpl() {
        val s = session()
        assertEquals("u32", s.normalize("<Unit as Shape>::Area"))
        assertEquals("Option<u32>", s.normalize("<Wrapper<Unit> as Shape>::Area"))
        assertEquals("Option<Option<u32>>", s.normalize("<Wrapper<Wrapper<Unit>> as Shape>::Area"))
        assertEquals("u8", s.normalize("<Vec<u8> as IntoIterator>::Item"))
        assertEquals("IntoIter<u8>", s.normalize("<Vec<u8> as IntoIterator>::IntoIter"))
        assertEquals("&String", s.normalize("<&Vec<String> as IntoIterator>::Item"))
        assertEquals("&mut String", s.normalize("<&mut Vec<String> as IntoIterator>::Item"))
        assertEquals("&u8", s.normalize("<&[u8] as IntoIterator>::Item"))
        assertEquals("u8", s.normalize("<Box<u8> as Deref>::Target"))
        assertEquals("u8", s.normalize("<Vec<u8> as DerefSlice>::Elem"))
        // A projection inside a type is replaced where it stands.
        assertEquals("Vec<(u32, &u8)>", s.normalize("Vec<(<Unit as Shape>::Area, <&[u8] as IntoIterator>::Item)>"))
    }

    @Test
    fun defaultsOfTheTrait() {
        val s = session()
        assertEquals("u8", s.normalize("<Unit as Shape>::Scale"))
        assertEquals("f64", s.normalize("<Wrapper<Unit> as Shape>::Scale"))
    }

    @Test
    fun throughTheFallbackImpls() {
        val s = session()
        // An iterator is its own `IntoIterator`, by core's fallback.
        assertEquals("u8", s.normalize("<IntoIter<u8> as IntoIterator>::Item"))
        assertEquals("Iter<String>", s.normalize("<Iter<String> as IntoIterator>::IntoIter"))
        assertEquals("&String", s.normalize("<Iter<String> as IntoIterator>::Item"))
        assertEquals("usize", s.normalize("<Range<usize> as IntoIterator>::Item"))
    }

    @Test
    fun throughAdapters() {
        val s = session()
        assertEquals("bool", s.normalize("<Map<Iter<u8>, fn(&u8) -> bool> as Iterator>::Item"))
        assertEquals("(usize, &u8)", s.normalize("<Enumerate<Iter<u8>> as Iterator>::Item"))
        assertEquals("(&u8, char)", s.normalize("<Zip<Iter<u8>, Chars> as Iterator>::Item"))
        assertEquals("&u8", s.normalize("<Filter<Iter<u8>, fn(&&u8) -> bool> as Iterator>::Item"))
        assertEquals("u8", s.normalize("<Cloned<Iter<u8>> as Iterator>::Item"))
        // A closure's result is the adapter's item.
        assertEquals("String", s.normalize("<Map<Chars, |char| -> String> as Iterator>::Item"))
    }

    @Test
    fun aBoundFixesTheType() {
        val s = session("through_bound")
        assertEquals("u8", s.normalize("I::Item"))
        assertEquals("u8", s.normalize("<I as Iterator>::Item"))
        // By the fallback, `I: IntoIterator`, and its item is the iterator's.
        assertEquals("u8", s.normalize("<I as IntoIterator>::Item"))
        assertEquals("I", s.normalize("<I as IntoIterator>::IntoIter"))
        assertEquals("(usize, u8)", s.normalize("<Enumerate<I> as Iterator>::Item"))
    }

    @Test
    fun rigidWhereOnlyABoundIsKnown() {
        val s = session("through_bound")
        assertEquals("J::Item", s.normalize("J::Item"))
        assertEquals("(usize, J::Item)", s.normalize("<Enumerate<J> as Iterator>::Item"))
        assertEquals("Option<J::Item>", s.normalize("Option<<J as Iterator>::Item>"))
        // A rigid type is equal to itself and to nothing else.
        assertTrue(s.unify("J::Item", "<J as Iterator>::Item"))
        assertTrue(!s.unify("J::Item", "u8"))
        assertTrue(s.unify("?a", "J::Item"))
        assertEquals("J::Item", s.show("?a"))
    }

    @Test
    fun boundsOnAnAssociatedType() {
        val s = session("with_container")
        // The `where` clause is about the rigid type.
        assertEquals(YES, s.holds("C::Item: Clone"))
        assertEquals(NO, s.holds("C::Item: Copy"))
        // The trait declares `type Iter: Iterator<Item = Self::Item>`, which anyone may assume.
        assertEquals(YES, s.holds("C::Iter: Iterator"))
        assertEquals("C::Item", s.normalize("<C::Iter as Iterator>::Item"))
        assertEquals(NO, s.holds("C::Iter: Clone"))
    }

    @Test
    fun aNestedGoalDecidesTheTypeLater() {
        val s = session()
        val item = s.cx.normalize(s.ty("<?a as IntoIterator>::Item"))
        assertEquals("_", s.show(item))
        assertEquals(1, s.pending().size)
        s.unify("?a", "&Vec<bool>")
        s.solve()
        assertEquals("&bool", s.show(item))
        assertTrue(s.pending().isEmpty())
    }

    @Test
    fun aTypeThatLacksTheTraitGivesUnknown() {
        val s = session()
        assertEquals("{unknown}", s.normalize("<Local as Shape>::Area"))
        assertEquals("Vec<{unknown}>", s.normalize("Vec<<u8 as IntoIterator>::Item>"))
    }

    @Test
    fun genericAssociatedTypes() {
        val s = session()
        assertEquals("Box<u8>", s.normalize("<Boxes as Family>::Of<u8>"))
        assertEquals("(u64, String)", s.normalize("<Tagged as Family>::Of<String>"))
        assertEquals("Box<(u64, bool)>", s.normalize("<Boxes as Family>::Of<<Tagged as Family>::Of<bool>>"))
        val generic = session("family")
        assertEquals("F::Of<u8>", generic.normalize("F::Of<u8>"))
        val fixed = session("fixed")
        assertEquals("String", fixed.normalize("<F as Family>::Of<u8>"))
        assertEquals("F::Of<bool>", fixed.normalize("<F as Family>::Of<bool>"))
    }

    @Test
    fun rivalImplsAreKeptApartByTheirBounds() {
        val s = session()
        // `Local: Small` fails, which rules out the first impl.
        assertEquals("String", s.normalize("<Pair<Local> as Gives>::Out"))
        assertEquals("u8", s.normalize("<Pair<u8> as Gives>::Out"))
        assertEquals("impl Gives for Pair<Local>", s.source("Pair<Local>: Gives"))
        assertEquals("impl Gives for Pair<T>", s.source("Pair<u8>: Gives"))
        assertEquals(NO, s.holds("Pair<bool>: Gives"))
        assertEquals(MAYBE, s.holds("Pair<?a>: Gives"))
    }

    @Test
    fun supertraitsByManyRoutes() {
        val s = session("double")
        assertEquals(YES, s.holds("T: Base"))
        assertEquals(YES, s.holds("T: Copy"))
        assertEquals(YES, s.holds("T: Add<T>"))
        // `Base: Add<Output = Self>` reaches `T` by every route, and all of them say the same.
        assertEquals("T", s.normalize("<T as Add<T>>::Output"))
        assertEquals("T via Add::add", s.binary("T", "+", "T"))

        val space = session("double_in")
        assertEquals(YES, space.holds("S::Scalar: A2"))
        assertEquals(YES, space.holds("S::Scalar: Copy"))
        assertEquals("S::Scalar via Add::add", space.binary("S::Scalar", "+", "S::Scalar"))
        assertEquals("u8", session().normalize("<() as Space>::Scalar"))
    }

    @Test
    fun aTraitAtTwoArguments() {
        val s = session("sums")
        assertEquals("bool", s.normalize("<T as Add<u8>>::Output"))
        assertEquals("<T as Add<T>>::Output", s.normalize("<T as Add<T>>::Output"))
        assertEquals("bool via Add::add", s.binary("T", "+", "u8"))
    }

    @Test
    fun builtInOutputs() {
        val s = session()
        assertEquals("bool", s.normalize("<|u8| -> bool as FnOnce<(u8,)>>::Output"))
        assertEquals("bool", s.normalize("<fn(u8) -> bool as Fn<(u8,)>>::Output"))
        assertEquals("u8", s.normalize("<Ready<u8> as Future>::Output"))
        assertEquals("u8", s.normalize("<Ready<u8> as IntoFuture>::Output"))
    }
}
