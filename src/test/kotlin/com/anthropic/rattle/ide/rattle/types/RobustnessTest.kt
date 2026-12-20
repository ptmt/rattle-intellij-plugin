package com.anthropic.rattle.ide.rattle.types

import com.anthropic.rattle.ide.rattle.types.solve.Certainty
import com.anthropic.rattle.ide.rattle.types.solve.Certainty.MAYBE
import com.anthropic.rattle.ide.rattle.types.solve.Certainty.NO
import com.anthropic.rattle.ide.rattle.types.solve.Certainty.YES
import com.anthropic.rattle.ide.rattle.types.solve.ParamEnv
import com.anthropic.rattle.ide.rattle.types.testing.MINI_CORE
import com.anthropic.rattle.ide.rattle.types.testing.Session
import com.anthropic.rattle.ide.rattle.types.testing.TestProgram
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Programs that would make a naive solver run forever or overflow the stack. The IDE asks on every
 * keystroke about code that is half written, so each of these has to end, and with "don't know".
 */
class RobustnessTest {
    private val program = TestProgram(
        MINI_CORE,
        """
        struct Wrapper<T>(T);

        // An impl that needs an ever larger type.
        trait Grow {}
        impl<T> Grow for Wrapper<T> where Wrapper<Wrapper<T>>: Grow {}

        // Impls that need each other.
        trait Ping {}
        trait Pong {}
        impl<T: Pong> Ping for Wrapper<T> {}
        impl<T: Ping> Pong for Wrapper<T> {}
        impl Ping for u8 {}
        impl Pong for u8 {}
        struct Knot;
        impl Ping for Knot where Knot: Pong {}
        impl Pong for Knot where Knot: Ping {}

        // Supertraits in a circle, and without end.
        trait Chicken: Egg {}
        trait Egg: Chicken {}
        trait Tower<T>: Tower<Vec<T>> { fn top(&self) -> T; }
        fn circular<C: Chicken, T: Tower<u8>>(c: C, t: T);

        // `Deref` in a circle, and to ever larger types.
        struct Mirror;
        impl Deref for Mirror { type Target = Mirror; fn deref(&self) -> &Mirror; }
        struct Left;
        struct Right;
        impl Deref for Left { type Target = Right; fn deref(&self) -> &Right; }
        impl Deref for Right { type Target = Left; fn deref(&self) -> &Left; }
        struct Russian<T>(T);
        impl<T> Deref for Russian<T> { type Target = Russian<Russian<T>>; fn deref(&self) -> &Russian<Russian<T>>; }

        // An associated type that is itself.
        trait Loop { type Next; }
        impl Loop for Knot { type Next = <Knot as Loop>::Next; }
        struct Odd;
        struct Even;
        impl Loop for Odd { type Next = <Even as Loop>::Next; }
        impl Loop for Even { type Next = <Odd as Loop>::Next; }
        impl<T: Loop> Loop for Wrapper<T> { type Next = <Wrapper<Wrapper<T>> as Loop>::Next; }

        // Two impls with one header, as while one is being typed.
        trait Twice { fn once(&self); }
        impl Twice for Knot { fn once(&self); }
        impl Twice for Knot { fn once(&self); }
        """,
    )

    private fun session(inItem: String? = null) = Session(program, inItem)

    @Test
    fun anImplThatNeedsAnEverLargerType() {
        val s = session()
        assertEquals(MAYBE, s.holds("Wrapper<u8>: Grow"))
        s.require("Wrapper<u8>: Grow")
        s.finish()
        // It is neither solved nor an error, and the fulfillment loop has stopped.
        assertTrue(s.errors().isEmpty())
    }

    @Test
    fun implsThatNeedEachOther() {
        val s = session()
        assertEquals(YES, s.holds("Wrapper<Wrapper<Wrapper<u8>>>: Ping"))
        assertEquals(NO, s.holds("Wrapper<Wrapper<bool>>: Ping"))
        // A bound can't rest on itself.
        assertEquals(NO, s.holds("Knot: Ping"))
        assertEquals(NO, s.holds("Knot: Pong"))
        assertEquals(MAYBE, s.holds("Wrapper<?a>: Ping"))
    }

    @Test
    fun supertraitsInACircleOrWithoutEnd() {
        val env = ParamEnv.of(program, program.item("circular") as GenericDef)
        assertTrue(env.traits.size.toString(), env.traits.size in 4..64)
        val s = session("circular")
        assertEquals(YES, s.holds("C: Chicken"))
        assertEquals(YES, s.holds("C: Egg"))
        assertEquals(YES, s.holds("T: Tower<Vec<Vec<u8>>>"))
        assertEquals(NO, s.holds("T: Tower<bool>"))
        assertEquals(NO, s.holds("C: Clone"))
        // The method is found, though which `Tower<_>` it is of stays open.
        assertEquals("Tower::top(&T) -> _", s.method("T", "top"))
    }

    @Test
    fun derefInACircle() {
        val s = session()
        assertEquals("not found", s.method("Mirror", "missing"))
        assertEquals("not found", s.method("&Left", "missing"))
        assertEquals("not found", s.method("Russian<u8>", "missing"))
        assertEquals("no field", s.field("Left", "missing"))
        assertEquals("no field", s.field("Russian<u8>", "0").let { if (it == "u8") "no field" else it })
        assertEquals("mismatch", s.coerce("&Left", "&u8"))
        assertEquals("mismatch", s.coerce("&Russian<u8>", "&bool"))
        assertEquals("can't index", s.index("Mirror", "usize"))
        assertEquals("not callable", s.call(s.ty("Russian<u8>")))
    }

    @Test
    fun anAssociatedTypeThatIsItself() {
        val s = session()
        for (ty in listOf("<Knot as Loop>::Next", "<Odd as Loop>::Next", "<Wrapper<Knot> as Loop>::Next")) {
            val result = s.normalize(ty)
            assertTrue(result, result == "{unknown}" || result == "_")
        }
        s.finish()
        assertTrue(s.errors().isEmpty())
    }

    @Test
    fun twoImplsWithOneHeader() {
        val s = session()
        assertEquals(YES, s.holds("Knot: Twice"))
        assertNotEquals("not found", s.method("Knot", "once"))
    }

    @Test
    fun aTypeThatNestsTooDeeply() {
        val s = session()
        val wrapper = program.adt("Wrapper")
        var deep: Ty = Ty.U8
        repeat(2000) { deep = Ty.Adt(wrapper, listOf(deep)) }
        val clone = program.trait("Clone")
        assertEquals(MAYBE, s.cx.solver.evaluate(Predicate.Trait(TraitRef(clone, listOf(deep)))))
        assertEquals(MAYBE, s.cx.solver.implements(deep, clone))
        s.cx.requireTrait(clone, listOf(deep))
        s.finish()
        assertTrue(s.errors().isEmpty())
    }

    @Test
    fun aProgramWithNoLangItems() {
        // Nothing of the library is there: every operator and loop gives unknown, and nothing throws.
        val bare = Session(TestProgram(null, "struct Point { x: u8 } impl Point { fn get(&self) -> u8; }"))
        assertEquals("Point::get(&Point) -> u8", bare.method("&Point", "get"))
        assertEquals("u8", bare.field("Point", "x"))
        assertEquals("{unknown}", bare.binary("Point", "+", "Point"))
        assertEquals("u8", bare.binary("u8", "+", "u8"))
        assertEquals("bool", bare.binary("Point", "==", "Point"))
        assertEquals("{unknown}", bare.forItem("Point"))
        assertEquals("{unknown}", bare.awaitOutput("Point"))
        assertEquals("can't index", bare.index("Point", "usize"))
        assertEquals("can't try", bare.question("Point", null))
        assertEquals("not callable", bare.call(bare.ty("Point")))
        assertEquals("can't dereference", bare.deref("Point"))
        assertEquals(null, bare.cx.operators.range(true, true, false, Ty.U8))
        assertEquals("mismatch", bare.coerce("Point", "u8"))
        assertEquals(Certainty.NO, bare.cx.implements(bare.ty("Point"), LangItem.COPY))
    }

    @Test
    fun manyGoalsAreCheap() {
        val s = session()
        val started = System.nanoTime()
        var nested = "u8"
        repeat(30) {
            nested = "Vec<Option<($nested, String)>>"
            assertEquals(YES, s.holds("$nested: Clone"))
            assertEquals(NO, s.holds("$nested: Copy"))
            s.method(nested, "len")
            s.normalize("<$nested as IntoIterator>::Item")
        }
        val millis = (System.nanoTime() - started) / 1_000_000
        // It takes some tens of milliseconds, parsing included. The bound only catches a blow-up.
        assertTrue("took $millis ms", millis < 5000)
    }
}
