package com.anthropic.rattle.ide.rattle.types

import com.anthropic.rattle.ide.rattle.types.solve.Certainty.MAYBE
import com.anthropic.rattle.ide.rattle.types.solve.Certainty.NO
import com.anthropic.rattle.ide.rattle.types.solve.Certainty.YES
import com.anthropic.rattle.ide.rattle.types.testing.MINI_CORE
import com.anthropic.rattle.ide.rattle.types.testing.Session
import com.anthropic.rattle.ide.rattle.types.testing.TestProgram
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Scenarios from the compiler's own tests, as far as they are about types and not about bodies:
 * `compiler/traits/tests/src/solving.rt`, `compiler/typeck/tests/cases/accepted.rt`, and
 * `tests/language/{inference,rival_impls,cyclic_impls,held_impls}`.
 */
class CompilerCasesTest {
    // ---- compiler/traits/tests/src/solving.rt -------------------------------------------------------------

    @Test
    fun aSoleImplDecidesOnlyNumbers() {
        val text = "trait Index<I> {} struct List; impl Index<usize> for List {}"
        val general = Session(TestProgram(MINI_CORE, text))
        assertEquals("ambiguous", general.source("List: Index<?i>"))
        general.require("List: Index<?i>")
        general.cx.fulfillment.solve()
        assertEquals("_", general.show("?i"))

        val number = Session(TestProgram(MINI_CORE, text))
        number.require("List: Index<?int>")
        number.cx.fulfillment.solve()
        assertEquals("usize", number.show("?int"))

        val two = Session(TestProgram(MINI_CORE, "$text impl Index<u8> for List {}"))
        two.require("List: Index<?int>")
        two.cx.fulfillment.solve()
        assertEquals("{integer}", two.show("?int"))
    }

    @Test
    fun anAssociatedTypeComesThroughImpls() {
        val s = Session(
            TestProgram(
                MINI_CORE,
                """
                trait Source { type Item; }
                impl Source for u8 { type Item = bool; }
                impl<S: Source> Source for Box<S> { type Item = S::Item; }
                """,
            )
        )
        s.require("Box<Box<u8>>: Source<Item = ?i>")
        s.cx.fulfillment.solve()
        assertEquals("bool", s.show("?i"))
        assertTrue(s.pending().isEmpty())
    }

    @Test
    fun anAssumptionDecidesArgumentsAndAssociatedTypes() {
        val program = TestProgram(
            MINI_CORE,
            "trait Map<A> { type Out; } trait Sub: Map<bool, Out = bool> {} struct S; fn caller() where S: Sub;",
        )
        val arguments = Session(program, "caller")
        arguments.require("S: Map<?a>")
        arguments.cx.fulfillment.solve()
        assertEquals("bool", arguments.show("?a"))

        val output = Session(program, "caller")
        output.require("S: Map<bool, Out = ?o>")
        output.cx.fulfillment.solve()
        assertEquals("bool", output.show("?o"))
    }

    @Test
    fun probingHeedsBoundsAndChangesNothing() {
        val s = Session(TestProgram(MINI_CORE, "trait A {} impl<T: Copy> A for (T,) {} trait B {} impl B for (u8,) {}"))
        val vars = s.cx.table.bindingCount
        assertNotEquals(NO, s.holds("(?int,): A"))
        assertNotEquals(NO, s.holds("(?int,): B"))
        assertEquals(NO, s.holds("(&mut ?int,): A"))
        assertEquals(NO, s.holds("(bool,): B"))
        assertEquals(vars, s.cx.table.bindingCount)
        assertEquals("{integer}", s.show("?int"))
    }

    @Test
    fun aRememberedWitnessCostsNothing() {
        // Two traits that need each other at every level: 2^40 goals without memory.
        val s = Session(
            TestProgram(
                MINI_CORE,
                """
                trait A {} impl A for bool {} impl<T: A + B> A for (T,) {}
                trait B {} impl B for bool {} impl<T: A + B> B for (T,) {}
                """,
            )
        )
        val nested = "(".repeat(40) + "bool" + ",)".repeat(40)
        assertEquals(YES, s.holds("$nested: A"))
        assertEquals(NO, s.holds("${nested.replace("bool", "u8")}: A"))
    }

    // ---- compiler/typeck/tests/cases/accepted.rt ----------------------------------------------------------

    private val accepted = TestProgram(
        MINI_CORE,
        """
        struct Point { x: u8, pub y: u64 }
        impl Copy for Point {}
        struct Pair(u8, pub bool);
        impl Copy for Pair {}
        trait Area { fn area(&self) -> u8; }
        trait Grow { fn grow(&mut self); }
        trait Source { type Item; fn next(&self) -> Self::Item; }
        trait Large { fn size(self) -> u64; }
        trait Small { fn size(&self) -> u8; }
        impl Area for Point { fn area(&self) -> u8; }
        impl Grow for Point { fn grow(&mut self); }
        impl Source for Point { type Item = u64; fn next(&self) -> u64; }
        impl Large for Point { fn size(self) -> u64; }
        impl Small for Point { fn size(&self) -> u8; }

        fn apply<F: FnOnce(&Point) -> R, R>(f: F, point: Point) -> R;
        fn first<S: Source>(source: &S) -> S::Item;
        fn same<T>(value: T) -> T;
        fn bump(value: &mut u8) -> &mut u8;
        fn measure(f: &dyn Fn(&Point) -> u8, point: Point) -> u8;

        trait Choice { type Chosen; fn choose(self) -> Self::Chosen; }
        impl Choice for &Point { type Chosen = u8; fn choose(self) -> u8; }
        impl Choice for &Pair { type Chosen = u8; fn choose(self) -> u8; }
        impl Choice for &[u8] { type Chosen = u8; fn choose(self) -> u8; }
        impl Choice for &mut [u8] { type Chosen = u16; fn choose(self) -> u16; }
        impl Point { fn choose(&self) -> bool; }
        impl Pair { fn choose(&mut self) -> bool; }

        trait Produce { type Made: Copy; fn produce(&self) -> Self::Made; }
        trait Refine: Produce {}
        trait Conditions<A: Refine, B> where B: Copy, A::Made: Produce<Made = u8> {
            fn by_method(&self, a: &A) -> A::Made;
            fn by_path(&self, a: &A) -> u8;
            fn by_copy(&self, b: &B) -> [B; 2];
        }

        trait OnlyU16 {}
        impl OnlyU16 for u16 {}
        struct Bounded<U: OnlyU16>(U);
        trait Width { type Of; }
        impl Width for u16 { type Of = bool; }
        impl Width for i32 { type Of = u8; }
        fn width<T: Width>(value: &T) -> Option<T::Of>;
        fn same_u16<T: OnlyU16>(x: &T) -> &T;
        trait OnlyUnique {}
        impl OnlyUnique for &mut u8 {}
        fn only_unique<T: OnlyUnique>(x: T) -> T;
        """,
    )

    private fun accepted(inItem: String? = null) = Session(accepted, inItem)

    @Test
    fun associatedTypes() {
        // `first(&point) + 1`
        val s = accepted()
        assertEquals("u64", s.callFn("first", null, "&Point"))
        assertTrue(s.errors().isEmpty())
    }

    @Test
    fun receiversChoose() {
        // `(point.size(), lent.size())` is a `(u64, u8)`: a place takes `self`, a reference `&self`.
        val s = accepted()
        assertEquals("Large::size(Point) -> u64", s.method("Point", "size"))
        assertEquals("Small::size(&Point) -> u8", s.method("&Point", "size"))
    }

    @Test
    fun closuresLearnFromBounds() {
        // `apply(|p| p.x + p.area(), point)`
        val s = accepted()
        val apply = s.fnItem("apply")
        val signature = s.cx.calls.callee(apply, 2)!!
        s.cx.solve()
        val closure = s.cx.calls.closureSignature(signature.params[0])!!
        assertEquals("fn(&Point) -> _", s.show(closure))
        // The body gives the result, which is the call's.
        s.cx.unify(closure.ret, s.ty("u8"))
        s.cx.coercion.coerce(s.ty("Point"), signature.params[1])
        s.cx.coercion.coerce(Ty.Closure(accepted.newClosure(), closure.params, closure.ret), signature.params[0])
        s.finish()
        assertEquals("u8", s.final(signature.ret))
        assertTrue(s.errors().toString(), s.errors().isEmpty())
    }

    @Test
    fun closuresLearnFromDyn() {
        // `measure(&|p| p.x, point)`
        val s = accepted()
        val signature = s.cx.calls.callee(s.fnItem("measure"), 2)!!
        assertEquals("fn(&Point) -> u8", s.show(s.cx.calls.closureSignature(signature.params[0])!!))
    }

    @Test
    fun closuresAreCalled() {
        // `let add = |y| x + y; let lent = &add; lent(add(1))`
        val s = accepted()
        val add = s.ty("|?y| -> ?r")
        assertEquals("_", s.call(add, "?int"))
        s.cx.unify(s.ty("?r"), s.cx.operators.binary(com.anthropic.rattle.ide.rattle.types.lookup.BinaryOp.ADD, s.ty("u8"), s.ty("?y")).ty)
        assertEquals("u8", s.call(Ty.ref(add), "u8"))
        assertEquals("impl Fn(u8) -> u8", s.show(add))
    }

    @Test
    fun pointersToFunctions() {
        // `let f: fn(&mut u8) -> &mut u8 = bump; let g = same::<u8>; g(*f(&mut x))`
        val s = accepted()
        assertEquals("FN_TO_POINTER", s.cx.coercion.coerce(s.fnItem("bump"), s.ty("fn(&mut u8) -> &mut u8"))?.name)
        assertEquals("u8", s.call(s.fnItem("same", "u8"), "u8"))
    }

    @Test
    fun derefs() {
        // `let point: &Point = boxed; point.x + boxed.x + boxed.area()`
        val s = accepted()
        assertEquals("DEREF", s.coerce("&Box<Box<Point>>", "&Point"))
        assertEquals("u8", s.field("&Box<Box<Point>>", "x"))
        assertEquals("Area::area(&Point) -> u8", s.method("&Box<Box<Point>>", "area"))
    }

    @Test
    fun slices() {
        // `let all: &mut [u8] = &mut array; all[0] = 1; let seen: &[u8] = all;`
        // `seen[seen.len() - 1] + array.split_at(1).0[0]`
        val s = accepted()
        assertEquals("TO_SLICE", s.coerce("&mut [u8; 4]", "&mut [u8]"))
        assertEquals("u8", s.index("&mut [u8]", "?int1"))
        assertEquals("LEND", s.coerce("&mut [u8]", "&[u8]"))
        assertEquals("&[T]::len(&[u8]) -> usize", s.method("&[u8]", "len"))
        assertEquals("&[T]::split_at(&[u8], usize) -> (&[u8], &[u8])", s.method("[u8; 4]", "split_at"))
        assertEquals("&[u8]", s.field("(&[u8], &[u8])", "0"))
        assertEquals("u8", s.index("&[u8]", "?int2"))
    }

    @Test
    fun objects() {
        // `let changing: &mut dyn Grow = &mut point; changing.grow(); let seen: &dyn Area = &point; seen.area()`
        val s = accepted()
        assertEquals("TO_DYN", s.coerce("&mut Point", "&mut dyn Grow"))
        assertEquals("Grow::grow(&mut dyn Grow) -> ()", s.method("&mut dyn Grow", "grow"))
        assertEquals("TO_DYN", s.coerce("&Point", "&dyn Area"))
        assertEquals("Area::area(&dyn Area) -> u8", s.method("&dyn Area", "area"))
        s.solve()
        assertTrue(s.errors().isEmpty())
    }

    @Test
    fun inherentMethodsComeFirst() {
        // `point.choose()` for a `&Point` is the inherent `bool`, not the `Choice` of `&Point`.
        assertEquals("Point::choose(&Point) -> bool", accepted().method("&Point", "choose"))
    }

    @Test
    fun sharedBorrowsComeFirst() {
        // `pair.choose()` for a `Pair`: the trait's method for `&Pair`, before the inherent `&mut self`.
        assertEquals("Choice::choose(&Pair) -> u8", accepted().method("Pair", "choose"))
    }

    @Test
    fun slicesAreTakenAsTheyAre() {
        // `bytes.choose()` for a `&mut [u8]` is the impl for `&mut [u8]`.
        assertEquals("Choice::choose(&mut [u8]) -> u16", accepted().method("&mut [u8]", "choose"))
        assertEquals("Choice::choose(&[u8]) -> u8", accepted().method("&[u8]", "choose"))
    }

    @Test
    fun anImplNeedsItsBounds() {
        // `x.clone()` for a `&mut u8` clones the `u8`: `&mut u8` is not `Copy`, so it has no `Clone`.
        assertEquals("Clone::clone(&u8) -> u8", accepted().method("&mut u8", "clone"))
    }

    @Test
    fun slicesCoerceThroughReferences() {
        assertEquals("LEND", accepted().coerce("&&[u8]", "&[u8]"))
    }

    @Test
    fun aTraitsWhereClausesAreAssumedInItsMethods() {
        val s = accepted("Conditions::by_method")
        // `a.produce()`: `A: Refine`, whose supertrait has the method.
        assertEquals("Produce::produce(&A) -> A::Made", s.method("&A", "produce"))
        // `A::produce(a).produce()`: `A::Made: Produce<Made = u8>`.
        assertEquals("Produce::produce(&A::Made) -> u8", s.method("A::Made", "produce"))
        // `[*b; 2]`: `B: Copy`.
        assertEquals(YES, s.holds("B: Copy"))
        assertEquals(YES, s.holds("A::Made: Copy"))
    }

    @Test
    fun decidedByAStructsBound() {
        // `let n = 0; let _b = Bounded(n); width(&n)` is an `Option<bool>`.
        val s = accepted()
        val bounded = s.constructor("Bounded")
        assertEquals("Bounded<u16>", s.call(bounded, "?int"))
        assertEquals("u16", s.show("?int"))
        assertEquals("Option<bool>", s.callFn("width", null, "&?int"))
    }

    @Test
    fun theExpectedTypeDecidesAParameter() {
        // `same_u16(b)` for a `&Box<u16>`, where a `&u16` is expected.
        val s = accepted()
        assertEquals("&u16", s.callFn("same_u16", "&u16", "&Box<u16>"))
        assertTrue(s.errors().isEmpty())
        // With nothing expected, the argument decides, and the bound fails.
        val unexpected = accepted()
        assertEquals("&Box<u16>", unexpected.callFn("same_u16", null, "&Box<u16>"))
        assertEquals(listOf("Box<u16>: OnlyU16"), unexpected.errors())
    }

    @Test
    fun laterBranches() {
        // `only_unique(&mut *unique)`
        val s = accepted()
        assertEquals("&mut u8", s.callFn("only_unique", null, "&mut u8"))
        assertTrue(s.errors().isEmpty())
    }

    // ---- tests/language/inference -------------------------------------------------------------------------

    private val inference = TestProgram(
        MINI_CORE,
        """
        trait Fill<X> { fn fill(&self, value: X) -> u32; }
        struct Slot<X>(Option<X>);
        impl<X> Fill<X> for Slot<X> { fn fill(&self, value: X) -> u32; }
        fn fill_with_byte<F: Fill<u8>>(target: F) -> u32;
        struct Percent(u8);
        impl TryFrom<u8> for Percent { type Error = (); fn try_from(value: u8) -> Result<Percent, ()>; }

        trait Heavy {}
        impl Heavy for bool {}
        struct Crate<X>(X);
        impl<X: Heavy> Fill<i32> for Crate<X> { fn fill(&self, value: i32) -> u32; }
        impl<X> Fill<u8> for Crate<X> { fn fill(&self, value: u8) -> u32; }

        trait Lend<X> { fn lend(&self) -> &X; }
        impl<X> Lend<X> for X { fn lend(&self) -> &X; }
        fn from_a_bound<L: Lend<Percent>>(owner: L);
        fn beside_a_bound<T: From<u8>>(value: T);

        trait Beside<X> { fn beside(&self, other: &X); }
        impl Beside<Percent> for Percent {}
        """,
    )

    @Test
    fun fromTheOnlyImpl() {
        // `fill_with_byte(Slot(None))`: the bound `Slot<_>: Fill<u8>` has one impl, which says what the slot holds.
        val s = Session(inference)
        val slot = s.call(s.constructor("Slot"), "Option<?x>")
        assertEquals("Slot<_>", slot)
        assertEquals("u32", s.callFn("fill_with_byte", null, "Slot<?x>"))
        assertEquals("u8", s.show("?x"))
        // `Percent::try_from(50)`
        assertEquals("TryFrom::try_from", Session(inference).assocItem("Percent", "try_from"))
        // The argument is a number, so no `From` could make another `TryFrom`, and the only impl is taken.
        assertEquals("<Percent as TryFrom<u8>>::try_from", Session(inference).implMethod("Percent: TryFrom<?int>", "try_from"))
        assertEquals("TryFrom::try_from", Session(inference).implMethod("Percent: TryFrom<?t>", "try_from"))
    }

    @Test
    fun fromTheOnlyImplThatHolds() {
        // `Crate('a').fill(1)` is the `u8` impl, since `char: Heavy` fails. `Crate(true).fill(1)` could be
        // either, so the number gets its default and the `i32` impl is taken.
        val s = Session(inference)
        val letter = s.cx.methods.call(s.ty("Crate<char>"), "fill")!!
        s.cx.unify(letter.params[1], s.ty("?int1"))
        s.solve()
        assertEquals("u8", s.show("?int1"))

        val truth = s.cx.methods.call(s.ty("Crate<bool>"), "fill")!!
        s.cx.unify(truth.params[1], s.ty("?int2"))
        s.solve()
        assertEquals("{integer}", s.show("?int2"))
        s.finish()
        assertEquals("i32", s.show("?int2"))
        assertTrue(s.errors().toString(), s.errors().isEmpty())
    }

    @Test
    fun fromABound() {
        // `owner.lend().0` and `L::lend(&owner).0`: the bound `L: Lend<Percent>` decides `X`, though the
        // blanket impl would fit `L` too. That is the exception for `value.method()` and `T::function`.
        val s = Session(inference, "from_a_bound")
        assertEquals("Lend::lend(&L) -> &Percent", s.method("L", "lend"))
        val path = s.cx.members.instantiateFn(inference.item("Lend::lend") as FnDef, selfTy = s.ty("L"))
        assertEquals("fn(&L) -> &Percent", s.show(path))
        // Elsewhere a bound and an impl that could each decide the type leave it open.
        assertEquals("ambiguous", s.source("L: Lend<?x>"))
    }

    @Test
    fun besideABound() {
        // `let unrelated = 300;` inside `fn beside_a_bound<T: From<u8>>`: the bound says nothing of a number.
        val s = Session(inference, "beside_a_bound")
        val number = s.ty("?int")
        s.finish()
        assertEquals("i32", s.show(number))
    }

    @Test
    fun coercedToTheOnlyImpl() {
        // `percent.beside(&percent)` for a `&Percent`: the impl says that one `&` comes off the `&&Percent`.
        val s = Session(inference)
        val callee = s.cx.methods.call(s.ty("&Percent"), "beside")!!
        s.solve()
        assertEquals("&Percent", s.show(callee.params[1]))
        assertEquals("DEREF", s.cx.coercion.coerce(s.ty("&&Percent"), callee.params[1])?.name)
    }

    // ---- tests/language/rival_impls/app -------------------------------------------------------------------

    private val rivals = TestProgram(
        MINI_CORE,
        """
        struct Listed;
        struct Local;
        struct Pair<T>(T);
        trait Display { fn fmt(&self) -> String; }
        impl Display for u8 { fn fmt(&self) -> String; }
        impl Display for Box<Local> { fn fmt(&self) -> String; }

        trait Name { fn name(&self) -> String; }
        impl<T: Display> Name for T { fn name(&self) -> String; }
        impl Name for Pair<u8> { fn name(&self) -> String; }

        trait Call { fn invoke(&self) -> u8; }
        impl<F: Fn() -> u8> Call for F { fn invoke(&self) -> u8; }
        impl Call for String { fn invoke(&self) -> u8; }
        impl<A: Call, B: Call> Call for (A, B) { fn invoke(&self) -> u8; }

        trait Small {}
        impl Small for u8 {}
        trait Depth { fn depth(&self) -> u8; }
        impl Depth for Listed { fn depth(&self) -> u8; }
        impl<T: Depth> Depth for (T, Local) { fn depth(&self) -> u8; }
        impl<T: Depth, U: Small> Depth for (T, U) { fn depth(&self) -> u8; }

        trait Far { fn depth(self) -> u8; }
        impl Far for &(Listed, Listed) { fn depth(self) -> u8; }

        impl<T: Add<Output = T>> Add for Pair<T> { type Output = T; fn add(self, other: Pair<T>) -> T; }
        impl Add<Pair<f32>> for Pair<f64> { type Output = u8; fn add(self, other: Pair<f32>) -> u8; }
        """,
    )

    @Test
    fun aBlanketImplAndAnImplForOneType() {
        val s = Session(rivals)
        // `Pair<u8>: Display` fails, so the blanket impl is ruled out and the impl for `Pair<u8>` is left.
        assertEquals("impl Name for Pair<u8>", s.source("Pair<u8>: Name"))
        assertEquals("impl Name for T", s.source("u8: Name"))
        assertEquals("impl Name for T", s.source("Box<Local>: Name"))
        assertEquals(NO, s.holds("Pair<u16>: Name"))
        assertEquals(NO, s.holds("Local: Name"))
    }

    @Test
    fun rivalsOverClosuresAndTuples() {
        val s = Session(rivals)
        assertEquals("impl Call for F", s.source("|| -> u8: Call"))
        assertEquals("impl Call for String", s.source("String: Call"))
        assertEquals("impl Call for (A, B)", s.source("(String, || -> u8): Call"))
        assertEquals(YES, s.holds("(String, (fn() -> u8, String)): Call"))
        assertEquals(NO, s.holds("(String, u8): Call"))
        assertEquals(NO, s.holds("|| -> u16: Call"))
    }

    @Test
    fun twoImplsForOneTupleAreKeptApartByTheirBounds() {
        val s = Session(rivals)
        // `Local: Small` fails, and `u8` is not `Local`.
        assertEquals("impl Depth for (T, Local)", s.source("(Listed, Local): Depth"))
        assertEquals("impl Depth for (T, U)", s.source("(Listed, u8): Depth"))
        assertEquals(YES, s.holds("((Listed, Local), u8): Depth"))
        assertEquals(NO, s.holds("(Listed, bool): Depth"))
        assertEquals(MAYBE, s.holds("(Listed, ?a): Depth"))
    }

    @Test
    fun lookupPassesOverAnImplWhoseBoundsFail() {
        val s = Session(rivals)
        // `(((Listed, Local), 0u8), Local).depth() == 12`: each level picks the impl whose bounds hold.
        assertEquals("Depth::depth(&(((Listed, Local), u8), Local)) -> u8", s.method("(((Listed, Local), u8), Local)", "depth"))
        // `(Listed, Listed).depth() == 99`: neither impl of `Depth` holds, so the other trait's method for
        // the reference is found, though it takes a borrow.
        assertEquals("Far::depth(&(Listed, Listed)) -> u8", s.method("(Listed, Listed)", "depth"))
        // `Box::new(Local).name() == "boxed"` and `Pair(1).name() == "255"`
        assertEquals("<T as Name>::name", s.implMethod("Box<Local>: Name", "name"))
        assertEquals("<Pair<u8> as Name>::name", s.implMethod("Pair<u8>: Name", "name"))
        assertEquals("Name::name(&Pair<u8>) -> String", s.method("Pair<?int>", "name").replace("{integer}", "u8"))
    }

    @Test
    fun rivalsWithAnotherOperand() {
        val s = Session(rivals)
        assertEquals("u8 via Add::add", s.binary("Pair<f64>", "+", "Pair<f32>"))
        assertEquals("f64 via Add::add", s.binary("Pair<f64>", "+", "Pair<f64>"))
        assertEquals("u8 via Add::add", s.binary("Pair<u8>", "+", "Pair<u8>"))
        s.solve()
        assertTrue(s.errors().toString(), s.errors().isEmpty())
    }

    // ---- tests/language/cyclic_impls ----------------------------------------------------------------------

    @Test
    fun aBoundCannotJustifyItself() {
        val program = TestProgram(
            MINI_CORE,
            """
            trait Cyclic { type Item; }
            trait Other { type Item; }
            trait Pair { type First; }
            struct Outer<T>(T);
            struct Inner<T>(T);
            struct Both<A, B>(A, B);
            impl<A: Cyclic, B: Other> Pair for Both<A, B> { type First = u8; }
            impl<T> Cyclic for Outer<T> where Inner<T>: Cyclic { type Item = u8; }
            impl<T> Cyclic for Inner<T> where Inner<T>: Cyclic { type Item = u8; }
            fn first<U: Other>(value: <Both<Outer<U>, U> as Pair>::First) where Outer<U>: Cyclic;
            """,
        )
        val s = Session(program)
        assertEquals(NO, s.holds("Inner<u8>: Cyclic"))
        assertEquals(NO, s.holds("Outer<u8>: Cyclic"))
        // Inside `first`, the `where` clause is an assumption, so the header's type is well formed.
        val inside = Session(program, "first")
        assertEquals(YES, inside.holds("Outer<U>: Cyclic"))
        assertEquals("u8", inside.normalize("<Both<Outer<U>, U> as Pair>::First"))
        assertEquals("fn(u8)", inside.show(inside.cx.calls.signatureOf(inside.fnItem("first", "U"))!!))
    }
}
