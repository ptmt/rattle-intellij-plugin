package com.anthropic.rattle.ide.rattle.types

import com.anthropic.rattle.ide.rattle.types.testing.MINI_CORE
import com.anthropic.rattle.ide.rattle.types.testing.Session
import com.anthropic.rattle.ide.rattle.types.testing.TestProgram
import org.junit.Assert.assertEquals
import org.junit.Test

/** Types are written as a Rattle programmer writes them, and the test parser reads them back. */
class TyPrinterTest {
    private val program = TestProgram(
        MINI_CORE,
        """
        struct Unit;
        struct Pair<A, B = u8>(A, B);
        trait Shape { type Area; fn area(&self) -> Self::Area; }
        trait Family { type Of<T>; }
        fn make() -> impl Iterator<Item = u8> + Clone;
        async fn fetch(id: u32) -> String;
        fn generic<T: Shape, const N: usize>(shape: T, sizes: [u8; N]) -> T::Area;
        """,
    )

    private fun roundTrip(text: String, inItem: String? = null) {
        val session = Session(program, inItem)
        assertEquals(text, session.show(session.ty(text)))
    }

    @Test
    fun scalarsTuplesAndPointers() {
        for (text in listOf(
            "u8", "isize", "f32", "bool", "char", "!", "()", "(u8,)", "(u8, bool)", "&u8", "&mut u8", "&pin mut u8",
            "*const u8", "*mut u8", "[u8; 4]", "fn(u8, bool) -> char", "fn()", "unsafe fn(u8)",
        )) roundTrip(text)
    }

    @Test
    fun structsAndDefaults() {
        roundTrip("Unit")
        roundTrip("Vec<Option<&str>>")
        roundTrip("Result<Vec<u8>, String>")
        // An argument that is its parameter's default is left out.
        val session = Session(program)
        assertEquals("Pair<bool>", session.show("Pair<bool, u8>"))
        assertEquals("Pair<bool, char>", session.show("Pair<bool, char>"))
        assertEquals("Vec<u8>", session.show("Vec<u8, Global>"))
    }

    @Test
    fun sugarForTheLibrarysPointers() {
        for (text in listOf(
            "&[u8]", "&mut [u8]", "&str", "&dyn Shape<Area = u8>", "&mut dyn Shape<Area = u8>", "&(dyn Shape<Area = u8> + Send)",
            "Box<dyn Shape<Area = u8>>", "Box<[u8]>", "Box<str>", "Rc<[u8]>", "Rc<str>", "Rc<dyn Fn(u8) -> bool>",
            "&pin const u8", "&pin mut dyn Future<Output = u8>", "&dyn Fn(u8, u8)", "Vec<Box<dyn FnMut() -> u8>>",
        )) roundTrip(text)
        val session = Session(program)
        assertEquals("&[u8]", session.show("RefSlice<u8>"))
        assertEquals("&str", session.show("RefStr"))
    }

    @Test
    fun inferenceVariablesAndUnknown() {
        val session = Session(program)
        assertEquals("Vec<_>", session.show("Vec<?a>"))
        assertEquals("({integer}, {float})", session.show("(?int, ?float)"))
        assertEquals("{unknown}", TyPrinter(program).render(Ty.Unknown))
        assertEquals("Option<{unknown}>", TyPrinter(program).render(Ty.Adt(program.adt("Option"), listOf(Ty.Unknown))))
    }

    @Test
    fun parametersAndAssociatedTypes() {
        roundTrip("T", "generic")
        roundTrip("T::Area", "generic")
        roundTrip("[T; N]", "generic")
        roundTrip("<Unit as Shape>::Area")
        roundTrip("<Unit as Family>::Of<u8>")
        roundTrip("<Vec<u8> as IntoIterator>::Item")
        roundTrip("<u8 as Add<u8>>::Output")
    }

    @Test
    fun functionsClosuresAndOpaqueTypes() {
        val session = Session(program)
        assertEquals("fn() -> impl Iterator<Item = u8> + Clone", session.show(session.fnItem("make")))
        assertEquals("impl Iterator<Item = u8> + Clone", session.show(program.fnSignature(program.fn("make")).ret))
        assertEquals("impl Future<Output = String>", session.show(program.fnSignature(program.fn("fetch")).ret))
        assertEquals("impl Fn(u8, bool) -> char", session.show("|u8, bool| -> char"))
        val generic = session.fnItem("generic", "Unit", "3")
        assertEquals("fn(Unit, [u8; 3]) -> <Unit as Shape>::Area", session.show(generic))
    }

    @Test
    fun predicates() {
        val session = Session(program, "generic")
        val printer = TyPrinter(program)
        assertEquals("T: Shape", printer.render(session.traitRef("T: Shape")))
        assertEquals("u8: Add<u8>", printer.render(session.traitRef("u8: Add")))
        assertEquals(
            listOf("Vec<u8>: IntoIterator", "<Vec<u8> as IntoIterator>::Item == u8"),
            session.predicates("Vec<u8>: IntoIterator<Item = u8>").map(printer::render),
        )
    }
}
