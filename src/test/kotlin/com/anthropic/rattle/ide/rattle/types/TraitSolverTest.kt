package com.anthropic.rattle.ide.rattle.types

import com.anthropic.rattle.ide.rattle.types.solve.Certainty.MAYBE
import com.anthropic.rattle.ide.rattle.types.solve.Certainty.NO
import com.anthropic.rattle.ide.rattle.types.solve.Certainty.YES
import com.anthropic.rattle.ide.rattle.types.testing.MINI_CORE
import com.anthropic.rattle.ide.rattle.types.testing.Session
import com.anthropic.rattle.ide.rattle.types.testing.TestProgram
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which impl, assumption or rule shows a bound: the order of `find` in `compiler/traits/src/solver.rt`. */
class TraitSolverTest {
    private val program = TestProgram(
        MINI_CORE,
        """
        struct Plain;
        struct Linear;
        #[derive(Clone)] struct Cloned;
        impl Clone for Cloned { fn clone(&self) -> Cloned; }
        struct Meters(i32);
        impl Copy for Meters {}
        struct Wrapper<T>(T);
        impl<T: Clone> Clone for Wrapper<T> { fn clone(&self) -> Wrapper<T>; }

        trait Shape { fn area(&self) -> u32; }
        trait Named { fn name(&self) -> String; }
        trait Solid: Shape + Named {}
        struct Square;
        impl Shape for Square { fn area(&self) -> u32; }
        impl Named for Square { fn name(&self) -> String; }
        impl Solid for Square {}

        trait Fill<X> { fn fill(&self, value: X) -> u32; }
        struct Slot<X>(Option<X>);
        impl<X> Fill<X> for Slot<X> { fn fill(&self, value: X) -> u32; }

        fn generic<T: Clone, U>(t: T, u: U);
        fn bounded<T: Solid>(t: T);
        fn filler<F: Fill<u8>>(target: F) -> u32;
        fn two_fills<F: Fill<u8> + Fill<u16>>(target: F);
        fn copies<T: Copy>(t: T);
        fn returned() -> impl Shape + Clone;
        fn calls<F: Fn(u8) -> bool, G: FnMut(u8)>(f: F, g: G);
        """,
    )

    private fun session(inItem: String? = null) = Session(program, inItem)

    @Test
    fun implsAreFoundByTheirHeader() {
        val s = session()
        assertEquals(YES, s.holds("Square: Shape"))
        assertEquals(NO, s.holds("Plain: Shape"))
        assertEquals("impl Shape for Square", s.source("Square: Shape"))
        assertEquals("none", s.source("Plain: Shape"))
        assertEquals(YES, s.holds("Vec<u8>: IntoIterator"))
        assertEquals("impl IntoIterator for Vec<T, A>", s.source("Vec<u8>: IntoIterator"))
        assertEquals("impl IntoIterator for &Vec<T>", s.source("&Vec<u8>: IntoIterator"))
        assertEquals("impl IntoIterator for &mut Vec<T>", s.source("&mut Vec<u8>: IntoIterator"))
        assertEquals("impl IntoIterator for &[T]", s.source("&[u8]: IntoIterator"))
        assertEquals("impl IntoIterator for &[T; N]", s.source("&[u8; 4]: IntoIterator"))
    }

    @Test
    fun anImplsOwnBoundsHaveToHold() {
        val s = session()
        assertEquals(YES, s.holds("Wrapper<Cloned>: Clone"))
        assertEquals(YES, s.holds("Wrapper<Wrapper<u8>>: Clone"))
        assertEquals(NO, s.holds("Wrapper<Plain>: Clone"))
        assertEquals(NO, s.holds("Wrapper<Wrapper<Plain>>: Clone"))
        assertEquals(YES, s.holds("Vec<String>: Clone"))
        assertEquals(NO, s.holds("Vec<Plain>: Clone"))
        // Selection takes the impl by its header alone, and its bounds become goals.
        assertEquals("impl Clone for Wrapper<T>", s.source("Wrapper<Plain>: Clone"))
    }

    @Test
    fun cloneOfACopyTypeIsCoresFallback() {
        val s = session()
        assertEquals(YES, s.holds("u8: Clone"))
        assertEquals("impl Clone for T", s.source("u8: Clone"))
        assertEquals(YES, s.holds("Meters: Clone"))
        assertEquals(YES, s.holds("&Plain: Clone"))
        assertEquals(YES, s.holds("(u8, bool): Clone"))
        assertEquals(NO, s.holds("Plain: Clone"))
        // A type with its own impl doesn't reach the fallback.
        assertEquals("impl Clone for Cloned", s.source("Cloned: Clone"))
        assertEquals(YES, s.holds("[Cloned; 3]: Clone"))
        assertEquals("impl Clone for [T; N]", s.source("[Cloned; 3]: Clone"))
    }

    @Test
    fun copyIsBuiltInByTheHeadOfTheType() {
        val s = session()
        for (ty in listOf("u8", "bool", "char", "f64", "!", "()", "&Plain", "*mut Plain", "fn(Plain) -> Plain", "(u8, &str)", "[u8; 4]", "&[Plain]", "&str")) {
            assertEquals(ty, YES, s.holds("$ty: Copy"))
        }
        for (ty in listOf("&mut u8", "Plain", "(u8, Plain)", "[Plain; 2]", "Vec<u8>", "String", "&mut [u8]", "Box<u8>")) {
            assertEquals(ty, NO, s.holds("$ty: Copy"))
        }
        assertEquals("builtin", s.source("(u8, bool): Copy"))
        assertEquals(YES, s.holds("Meters: Copy"))
        assertEquals(YES, s.holds("Option<u8>: Copy"))
        assertEquals(NO, s.holds("Option<String>: Copy"))
        assertEquals(YES, s.holds("|u8| -> bool: Copy"))
    }

    @Test
    fun dropIsBuiltInOrFollowsCopy() {
        val s = session()
        assertEquals(YES, s.holds("u8: Drop"))
        assertEquals(YES, s.holds("&mut Plain: Drop"))
        assertEquals(YES, s.holds("(u8, Meters): Drop"))
        // A linear type has no `Drop`, and nor has a tuple that holds one.
        assertEquals(NO, s.holds("Plain: Drop"))
        assertEquals(NO, s.holds("(u8, Plain): Drop"))
    }

    @Test
    fun sendAndSyncGoByContentsAndNegativeImpls() {
        val s = session()
        assertEquals(YES, s.holds("u8: Send"))
        assertEquals(YES, s.holds("Vec<u8>: Send"))
        assertEquals(YES, s.holds("&u8: Send"))
        assertEquals(NO, s.holds("NonNull<u8>: Send"))
        assertEquals(NO, s.holds("*const u8: Send"))
        assertEquals(NO, s.holds("(u8, NonNull<u8>): Send"))
        assertEquals(YES, s.holds("&[u8]: Send"))
        assertEquals(NO, s.holds("&[NonNull<u8>]: Send"))
    }

    @Test
    fun aGoalWithAnUnknownSelfStaysAmbiguous() {
        val s = session()
        assertEquals(MAYBE, s.holds("?a: Shape"))
        assertEquals("ambiguous", s.source("?a: Shape"))
        assertEquals(MAYBE, s.holds("Wrapper<?a>: Clone"))
        assertEquals(MAYBE, s.holds("?a: Copy"))
        // But a number's kind is enough for the rules that every number passes.
        assertEquals(YES, s.holds("?int: Copy"))
        s.unify("?a", "Square")
        assertEquals(YES, s.holds("?a: Shape"))
    }

    @Test
    fun anUnknownTypeNeverFailsAGoal() {
        val s = session()
        val unknown = Ty.Unknown
        val shape = program.trait("Shape")
        assertEquals(YES, s.cx.solver.evaluate(Predicate.Trait(TraitRef(shape, listOf(unknown)))))
        val wrapper = Ty.Adt(program.adt("Wrapper"), listOf(unknown))
        // The impl's bound is about a type that is not known, which is undecided and not a failure.
        assertEquals(MAYBE, s.cx.solver.evaluate(Predicate.Trait(TraitRef(program.trait("Clone"), listOf(wrapper)))))
        // No impl of `Shape` is for a `Wrapper`, but the goal mentions an error, so it isn't reported.
        assertEquals(YES, s.cx.solver.evaluate(Predicate.Trait(TraitRef(shape, listOf(wrapper)))))
    }

    @Test
    fun boundsInScopeComeFirst() {
        val s = session("generic")
        assertEquals(YES, s.holds("T: Clone"))
        assertEquals("bound T: Clone", s.source("T: Clone"))
        assertEquals(NO, s.holds("U: Clone"))
        assertEquals(NO, s.holds("T: Copy"))
        assertEquals(YES, s.holds("Vec<T>: Clone"))
        assertEquals(NO, s.holds("Vec<U>: Clone"))
        assertEquals(YES, s.holds("Wrapper<Option<T>>: Clone"))
        // A `Copy` parameter is `Clone` by the fallback, whose bound the assumption meets.
        val copies = session("copies")
        assertEquals(YES, copies.holds("T: Clone"))
        assertEquals("impl Clone for T", copies.source("T: Clone"))
        assertEquals(YES, copies.holds("T: Drop"))
    }

    @Test
    fun supertraitsOfABoundAreAssumed() {
        val s = session("bounded")
        assertEquals(YES, s.holds("T: Solid"))
        assertEquals(YES, s.holds("T: Shape"))
        assertEquals(YES, s.holds("T: Named"))
        assertEquals("bound T: Shape", s.source("T: Shape"))
        assertEquals(NO, s.holds("T: Clone"))
        assertEquals(YES, session().holds("Square: Solid"))
    }

    @Test
    fun aSoleAssumptionDecidesTheTraitsOtherArguments() {
        val s = session("filler")
        assertEquals("bound F: Fill<u8>", s.source("F: Fill<?x>"))
        s.require("F: Fill<?x>")
        s.solve()
        assertEquals("u8", s.show("?x"))
        assertEquals(NO, s.holds("F: Fill<u16>"))

        // Two that fit leave it open until the argument is known.
        val two = session("two_fills")
        assertEquals("ambiguous", two.source("F: Fill<?x>"))
        two.unify("?x", "u16")
        assertEquals("bound F: Fill<u16>", two.source("F: Fill<?x>"))
    }

    @Test
    fun theOnlyImplDecidesByDeduction() {
        val s = session()
        // Selection never takes an impl that has to decide a general variable.
        assertEquals("ambiguous", s.source("Slot<u8>: Fill<?x>"))
        s.require("Slot<u8>: Fill<?x>")
        s.cx.fulfillment.solve()
        assertEquals("_", s.show("?x"))
        // Deduction fits the stuck bound to the only impl, as an annotation would.
        s.solve()
        assertEquals("u8", s.show("?x"))
        assertTrue(s.pending().isEmpty())
    }

    @Test
    fun whatAReturnedImplTraitPromises() {
        val s = session()
        val opaque = "?o"
        s.cx.unify(s.ty(opaque), program.fnSignature(program.fn("returned")).ret)
        assertEquals(YES, s.holds("?o: Shape"))
        assertEquals(YES, s.holds("?o: Clone"))
        assertEquals(NO, s.holds("?o: Named"))
        assertEquals("bound impl Shape + Clone: Shape", s.source("?o: Shape"))
    }

    @Test
    fun aDynHasTheTraitsThatItLists() {
        val s = session()
        val dyn = (s.ty("&dyn Solid") as Ty.Adt).args[0]
        s.cx.unify(s.ty("?d"), dyn)
        assertEquals(YES, s.holds("?d: Solid"))
        assertEquals(YES, s.holds("?d: Shape"))
        assertEquals(NO, s.holds("?d: Clone"))
        // The reference to it is a struct of the library, with that struct's impls.
        assertEquals(YES, s.holds("&dyn Solid: Copy"))
        assertEquals(NO, s.holds("&dyn Solid: Shape"))
    }

    @Test
    fun closuresFunctionsAndPointersAreCallable() {
        val s = session()
        assertEquals(YES, s.holds("|u8| -> bool: Fn(u8) -> bool"))
        assertEquals(YES, s.holds("|u8| -> bool: FnMut(u8) -> bool"))
        assertEquals(YES, s.holds("|u8| -> bool: FnOnce(u8) -> bool"))
        assertEquals(NO, s.holds("|u8| -> bool: Fn(u16) -> bool"))
        assertEquals(NO, s.holds("|u8| -> bool: Fn(u8) -> char"))
        assertEquals(NO, s.holds("|u8| -> bool: Fn(u8, u8) -> bool"))
        assertEquals(YES, s.holds("fn(u8) -> bool: Fn(u8) -> bool"))
        assertEquals(YES, s.holds("fn(u8) -> bool: FnOnce(u8) -> bool"))
        assertEquals(NO, s.holds("unsafe fn(u8) -> bool: Fn(u8) -> bool"))
        assertEquals(NO, s.holds("u8: Fn(u8) -> bool"))
        // A closure's signature is read off the bound.
        s.require("|u8| -> bool: Fn(?arg) -> ?ret")
        s.solve()
        assertEquals("(u8, bool)", s.show("(?arg, ?ret)"))
    }

    @Test
    fun aBoundOnFnGivesTheOtherCallTraitsByFallback() {
        val s = session("calls")
        assertEquals(YES, s.holds("F: Fn(u8) -> bool"))
        assertEquals(YES, s.holds("F: FnMut(u8) -> bool"))
        assertEquals("impl FnMut<Arguments> for F", s.source("F: FnMut(u8)"))
        assertEquals(NO, s.holds("G: Fn(u8)"))
        assertEquals(YES, s.holds("G: FnMut(u8)"))
        assertEquals("bool", s.normalize("<F as FnMut<(u8,)>>::Output"))
    }

    @Test
    fun fulfillmentSolvesToAFixpoint() {
        val s = session()
        s.require("Wrapper<?a>: Clone")
        s.require("?b: Shape")
        s.solve()
        // The impl for `Wrapper` fits whatever it holds, so it is chosen, and its bound waits.
        assertEquals(listOf("_: Shape", "_: Clone"), s.pending())
        s.unify("?a", "Vec<?c>")
        s.solve()
        // The impl for `Vec` is chosen too, and its bound waits for the element.
        assertEquals(2, s.pending().size)
        s.unify("?c", "Plain")
        s.unify("?b", "Square")
        s.solve()
        assertTrue(s.pending().isEmpty())
        assertEquals(listOf("Plain: Clone"), s.errors())
    }

    @Test
    fun noImplDecidesWhatAReferenceOrABoxPointsTo() {
        val text = """
            trait Takes<X> {}
            struct One;
            impl Takes<&u8> for One {}
            struct Two;
            impl Takes<&u8> for Two {}
            impl Takes<bool> for Two {}
            struct Boxed;
            impl Takes<Box<u8>> for Boxed {}
            impl Takes<bool> for Boxed {}
        """
        val s = Session(TestProgram(MINI_CORE, text))
        // A struct with just one impl of the trait has one way, whatever its arguments are.
        assertTrue(s.deduce("One: Takes<&?a>"))
        assertEquals("u8", s.show("?a"))
        // With two impls, a `&_` could yet be a slice or a `dyn`, which are other types, so it waits.
        assertFalse(s.deduce("Two: Takes<&?b>"))
        assertFalse(s.deduce("Boxed: Takes<Box<?c>>"))
        assertEquals("(_, _)", s.show("(?b, ?c)"))
        // What is not behind a pointer is decided by the only impl that fits.
        assertTrue(s.deduce("Two: Takes<?d>").not())
        s.unify("?d", "&?e")
        assertFalse(s.deduce("Two: Takes<?d>"))
    }

    @Test
    fun aNegativeImplFailsItsGoal() {
        val s = Session(TestProgram(MINI_CORE, "struct Local<T>(T); impl !Send for Local<u8> {} struct Other;"))
        assertEquals(NO, s.holds("Local<u8>: Send"))
        assertEquals(YES, s.holds("Local<bool>: Send"))
        // Whether it says anything of `Local<_>` is not known yet.
        assertEquals(MAYBE, s.holds("Local<?a>: Send"))
        assertEquals(YES, s.holds("Other: Send"))
    }

    @Test
    fun anImplForATypeThatAnErrorHidFitsNothing() {
        val program = TestProgram(MINI_CORE, "trait Shape {} struct Square; struct Round;")
        val broken = object : TypeDatabase by program {
            // `impl Shape for Missing {}`, as the lowering gives it while the name does not resolve.
            val impl = object : ImplDef {}
            override fun implsOfTrait(trait: TraitDef, self: TyFingerprint?): Collection<ImplDef> = listOf(impl)
            override fun implData(impl: ImplDef): ImplData = ImplData(Ty.Unknown, TraitRef(program.trait("Shape"), listOf(Ty.Unknown)))
            override fun generics(def: GenericDef): Generics = if (def === impl) Generics.EMPTY else program.generics(def)
        }
        val cx = com.anthropic.rattle.ide.rattle.types.infer.InferenceContext(broken)
        val square = Ty.Adt(program.adt("Square"), emptyList())
        assertEquals(NO, cx.solver.implements(square, program.trait("Shape")))
    }

    @Test
    fun theChosenImplStaysWithTheGoal() {
        val s = session()
        val obligation = s.cx.requireTrait(program.trait("Clone"), listOf(s.ty("Wrapper<?a>")), cause = "call#1")
        s.unify("?a", "Cloned")
        s.solve()
        assertEquals("impl Clone for Wrapper<T>", s.describe(obligation.source!!))
        assertEquals("call#1", obligation.cause)
        val impl = obligation.source as com.anthropic.rattle.ide.rattle.types.solve.ImplSource.Impl
        assertEquals(listOf("Cloned"), impl.args.map(s::show))
    }

    @Test
    fun aSearchCanBeCancelled() {
        val s = session()
        var steps = 0
        s.cx.solver.checkCanceled = { if (++steps > 2) throw IllegalStateException("cancelled") }
        var cancelled = false
        try {
            repeat(1000) { s.holds("Wrapper<Wrapper<Wrapper<Vec<(u8, $it)>>>>: Clone".replace("$it", "bool")) ; s.holds("[Wrapper<Cloned>; $it]: Clone") }
        } catch (e: IllegalStateException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }

    @Test
    fun aNumberIsDecidedByTheOnlyImplOrByItsDefault() {
        val s = session()
        s.require("?int1: From<u8>")
        s.solve()
        // `u32` and `u64` both take a `u8`, and so does the number itself, so nothing is decided yet.
        assertEquals("{integer}", s.show("?int1"))
        s.finish()
        assertEquals("i32", s.show("?int1"))
        assertFalse(s.errors().isEmpty())
    }
}
