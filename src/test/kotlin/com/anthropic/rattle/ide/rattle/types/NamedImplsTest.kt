package com.anthropic.rattle.ide.rattle.types

import com.anthropic.rattle.ide.rattle.types.solve.Certainty.NO
import com.anthropic.rattle.ide.rattle.types.solve.Certainty.YES
import com.anthropic.rattle.ide.rattle.types.testing.MINI_CORE
import com.anthropic.rattle.ide.rattle.types.testing.Session
import com.anthropic.rattle.ide.rattle.types.testing.TFn
import com.anthropic.rattle.ide.rattle.types.testing.TestProgram
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Named impls (`tests/language/named_impls`, `tests/programs/orders/README.md`). */
class NamedImplsTest {
    private val program = TestProgram(
        MINI_CORE,
        """
        struct Point { x: u8, y: u8 }
        trait Order { fn cmp(&self, other: &Self) -> Ordering; }
        impl Order for Point { fn cmp(&self, other: &Point) -> Ordering; }
        impl Order for Point as ByY { fn cmp(&self, other: &Point) -> Ordering; }
        impl Order for Point as ByX { fn cmp(&self, other: &Point) -> Ordering; }
        impl<T: Order> Order for T as Reversed { fn cmp(&self, other: &T) -> Ordering; }
        impl Order for u8 { fn cmp(&self, other: &u8) -> Ordering; }

        trait Widen { type Wide: Copy; const BITS: u8; fn widen(self) -> Self::Wide; }
        impl Widen for u8 as Short { type Wide = u16; const BITS: u8; fn widen(self) -> u16; }
        impl Widen for u8 as Long { type Wide = u64; const BITS: u8; fn widen(self) -> u64; }

        fn is_less<T: Order + Copy>(a: T, b: T) -> bool;
        fn generic<T: Order>(a: T);
        """,
    )

    @Test
    fun aSearchNeverFindsANamedImpl() {
        val s = Session(program)
        assertEquals("impl Order for Point", s.source("Point: Order"))
        // `u8` has no default `Widen`, and each name would give another type.
        assertEquals(NO, s.holds("u8: Widen"))
        assertEquals("{unknown}", s.normalize("<u8 as Widen>::Wide"))
        // The blanket `Reversed` gives no type an order.
        assertEquals(NO, s.holds("bool: Order"))
        assertEquals("Order::cmp(&Point, &Point) -> Ordering", s.method("Point", "cmp"))
        assertEquals("<Point as Order>::cmp", s.implMethod("Point: Order", "cmp"))
    }

    @Test
    fun anImportOverridesTheDefaultInItsModule() {
        val s = Session(program, imports = listOf("ByY"))
        assertEquals("impl Order for Point as ByY", s.source("Point: Order"))
        assertEquals(YES, s.holds("Point: Order"))
        // Another type keeps its default.
        assertEquals("impl Order for u8", s.source("u8: Order"))
        val named = s.implMethod("Point: Order", "cmp")
        assertEquals("<Point as Order>::cmp", named)
        val method = s.cx.solver.implMethod(s.traitRef("Point: Order"), "cmp") as TFn
        assertTrue(method === program.implData(program.namedImpl("ByY")).methods["cmp"])
        // An import gives `u8` the trait that it has no default for.
        val widened = Session(program, imports = listOf("Long"))
        assertEquals("u64", widened.normalize("<u8 as Widen>::Wide"))
    }

    @Test
    fun twoImportsThatFitAreStuckForGood() {
        val s = Session(program, imports = listOf("ByY", "ByX"))
        assertEquals("ambiguous", s.source("Point: Order"))
        assertEquals("ambiguous", Session(program, imports = listOf("Short", "Long")).source("u8: Widen"))
    }

    @Test
    fun anImportOfAnImplForABareParameterOverridesNothing() {
        val s = Session(program, imports = listOf("Reversed"))
        assertEquals("impl Order for Point", s.source("Point: Order"))
        assertEquals(NO, s.holds("bool: Order"))
    }

    @Test
    fun aBoundInScopeStillComesFirst() {
        val s = Session(program, "generic", imports = listOf("ByY"))
        assertEquals("bound T: Order", s.source("T: Order"))
    }

    @Test
    fun aNameIsItsImplsTypeAndHasItsMembers() {
        val s = Session(program)
        // `is_less::<ByY>(LOW, LEFT)`: the parameter is `Point`.
        assertEquals("Point", s.show("ByY"))
        assertEquals("bool", s.callFn("is_less", null, "ByY", "Point"))
        // `ByY::cmp`, `Long::Wide`, `Short::BITS`
        val byY = listOf<ImplDef>(program.namedImpl("ByY"))
        val cmp = s.cx.members.namedImplItem(byY, "cmp")!!
        assertTrue(cmp.def === program.implData(program.namedImpl("ByY")).methods["cmp"])
        assertEquals("fn(&Point, &Point) -> Ordering", s.show(s.cx.members.instantiateFn(cmp.def as FnDef, cmp.owner, cmp.selfTy)))
        assertEquals("u64", s.cx.members.namedImplAssocType(listOf(program.namedImpl("Long")), "Wide")?.let(s::show))
        assertEquals("u16", s.cx.members.namedImplAssocType(listOf(program.namedImpl("Short")), "Wide")?.let(s::show))
        val bits = s.cx.members.namedImplItem(listOf(program.namedImpl("Short")), "BITS")!!
        assertEquals("u8", s.show(s.cx.members.constType(bits.def as ConstDef, bits.selfTy)))
        assertEquals(null, s.cx.members.namedImplItem(byY, "missing"))
    }
}
