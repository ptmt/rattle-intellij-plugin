package com.anthropic.rattle.ide.rattle.types

import com.anthropic.rattle.ide.rattle.types.infer.InferenceTable
import com.anthropic.rattle.ide.rattle.types.testing.MINI_CORE
import com.anthropic.rattle.ide.rattle.types.testing.Session
import com.anthropic.rattle.ide.rattle.types.testing.TestProgram
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unification, the kinds of variable, snapshots, and the occurs check. */
class InferenceTableTest {
    private val program = TestProgram(MINI_CORE, "struct Wrapper<T>(T); trait Shape {} struct Square; impl Shape for Square {}")

    private fun session() = Session(program)

    @Test
    fun bindsAVariableInsideAType() {
        val s = session()
        assertTrue(s.unify("Option<?a>", "Option<u8>"))
        assertEquals("u8", s.show("?a"))
        assertTrue(s.unify("Result<?b, ?c>", "Result<Vec<?a>, &str>"))
        assertEquals("(Vec<u8>, &str)", s.show("(?b, ?c)"))
    }

    @Test
    fun differentHeadsDoNotUnify() {
        val s = session()
        assertFalse(s.unify("Option<u8>", "Vec<u8>"))
        assertFalse(s.unify("Option<u8>", "Option<u16>"))
        assertFalse(s.unify("(u8, u8)", "(u8, u8, u8)"))
        assertFalse(s.unify("&u8", "&mut u8"))
        assertFalse(s.unify("&mut u8", "&pin mut u8"))
        assertFalse(s.unify("*const u8", "*mut u8"))
        assertFalse(s.unify("fn(u8) -> u8", "fn(u8, u8) -> u8"))
        assertFalse(s.unify("fn(u8)", "unsafe fn(u8)"))
        assertFalse(s.unify("[u8; 3]", "[u8; 4]"))
        assertFalse(s.unify("!", "u8"))
        assertFalse(s.unify("&[u8]", "&mut [u8]"))
        assertFalse(s.unify("&str", "&[u8]"))
    }

    @Test
    fun aFailedUnificationBindsNothing() {
        val s = session()
        assertFalse(s.unify("(?a, u8)", "(bool, u16)"))
        assertEquals("_", s.show("?a"))
    }

    @Test
    fun aVariableCannotContainItself() {
        val s = session()
        assertFalse(s.unify("?a", "Vec<?a>"))
        assertTrue(s.unify("?b", "Vec<?c>"))
        assertFalse(s.unify("?c", "Option<?b>"))
        assertTrue(s.unify("?a", "?a"))
    }

    @Test
    fun integerAndFloatVariables() {
        val s = session()
        assertTrue(s.unify("?int1", "u8"))
        assertFalse(s.unify("?int2", "bool"))
        assertFalse(s.unify("?int2", "f32"))
        assertFalse(s.unify("?int2", "?float1"))
        assertFalse(s.unify("?float1", "u8"))
        assertTrue(s.unify("?float1", "f32"))
        assertFalse(s.unify("?int3", "Option<u8>"))
        // A general variable takes the kind of the literal that it meets.
        assertTrue(s.unify("?a", "?int4"))
        assertEquals("{integer}", s.show("?a"))
        assertFalse(s.unify("?a", "bool"))
        assertTrue(s.unify("?int4", "?int5"))
        assertTrue(s.unify("?int5", "i64"))
        assertEquals("i64", s.show("?a"))
    }

    @Test
    fun numbersDefaultToI32AndF64() {
        val s = session()
        val ty = s.ty("(?int1, ?float1, ?a, Vec<?int2>)")
        assertEquals("({integer}, {float}, _, Vec<{integer}>)", s.show(ty))
        assertEquals("(i32, f64, {unknown}, Vec<i32>)", s.final(ty))
        assertTrue(s.cx.table.defaultNumbers())
        assertEquals("(i32, f64, _, Vec<i32>)", s.show(ty))
        assertFalse(s.cx.table.defaultNumbers())
    }

    @Test
    fun unknownUnifiesWithAnythingAndDecidesNothing() {
        val table = InferenceTable()
        val a = table.newVar()
        val option = program.adt("Option")
        assertTrue(table.unify(Ty.Unknown, Ty.Bool))
        assertTrue(table.unify(Ty.Adt(option, listOf(Ty.Unknown)), Ty.Adt(option, listOf(Ty.U8))))
        assertTrue(table.unify(a, Ty.Unknown))
        assertSame(a, table.shallowResolve(a))
        assertTrue(table.unify(a, Ty.Bool))
    }

    @Test
    fun snapshotsUndoBindings() {
        val s = session()
        val table = s.cx.table
        s.unify("?a", "u8")
        val snapshot = table.snapshot()
        s.unify("?b", "Vec<?a>")
        s.unify("?c", "?b")
        assertEquals("Vec<u8>", s.show("?c"))
        table.rollbackTo(snapshot)
        assertEquals("(u8, _, _)", s.show("(?a, ?b, ?c)"))
        val inside = table.probe { s.unify("?b", "bool") && s.show("?b") == "bool" }
        assertTrue(inside)
        assertEquals("_", s.show("?b"))
        assertFalse(table.commitIf { s.unify("?b", "bool") && false })
        assertEquals("_", s.show("?b"))
        assertTrue(table.commitIf { s.unify("?b", "bool") })
        assertEquals("bool", s.show("?b"))
    }

    @Test
    fun tellsWhatAUnificationDecided() {
        val s = session()
        val table = s.cx.table
        val goal = s.ty("(?a, ?int1, u8)")
        var snapshot = table.snapshot()
        table.unify(goal, s.ty("(_, _, u8)"))
        assertEquals(InferenceTable.Bound.NOTHING, table.boundSince(snapshot))
        table.rollbackTo(snapshot)

        snapshot = table.snapshot()
        table.unify(goal, s.ty("(_, u16, u8)"))
        assertEquals(InferenceTable.Bound.NUMBERS, table.boundSince(snapshot))
        table.rollbackTo(snapshot)

        snapshot = table.snapshot()
        table.unify(goal, s.ty("(bool, _, u8)"))
        assertEquals(InferenceTable.Bound.GENERAL, table.boundSince(snapshot))
    }

    @Test
    fun structuralTypes() {
        val s = session()
        assertTrue(s.unify("[?a; ?n]", "[u8; 3]"))
        assertEquals("[u8; 3]", s.show("[?a; ?n]"))
        assertTrue(s.unify("fn(?p) -> ?r", "fn(&str) -> Vec<u8>"))
        assertEquals("fn(&str) -> Vec<u8>", s.show("fn(?p) -> ?r"))
        assertTrue(s.unify("&dyn Fn(?x) -> ?y", "&dyn Fn(u8) -> bool"))
        assertEquals("(u8, bool)", s.show("(?x, ?y)"))
        assertFalse(s.unify("&dyn Shape", "&dyn Fn(u8) -> bool"))
        assertTrue(s.unify("&[?e]", "&[char]"))
        assertEquals("char", s.show("?e"))
    }

    @Test
    fun closuresAreEqualOnlyToThemselves() {
        val s = session()
        val first = s.ty("|u8| -> bool")
        val second = s.ty("|u8| -> bool")
        assertFalse(s.cx.unify(first, second))
        assertTrue(s.cx.unify(first, first))
        val open = s.ty("?a")
        assertTrue(s.cx.unify(open, first))
        assertEquals("impl Fn(u8) -> bool", s.show(open))
    }

    @Test
    fun aRunawayTypeFailsInsteadOfOverflowingTheStack() {
        val wrapper = program.adt("Wrapper")
        var left: Ty = Ty.U8
        var right: Ty = Ty.Bool
        repeat(3000) {
            left = Ty.Adt(wrapper, listOf(left))
            right = Ty.Adt(wrapper, listOf(right))
        }
        val table = InferenceTable()
        assertFalse(table.unify(left, right))
        assertEquals(64, left.depth(64))
    }
}
