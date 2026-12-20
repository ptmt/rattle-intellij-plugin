package com.anthropic.rattle.ide.rattle.types

import com.anthropic.rattle.ide.rattle.types.testing.MINI_CORE
import com.anthropic.rattle.ide.rattle.types.testing.Session
import com.anthropic.rattle.ide.rattle.types.testing.TestProgram
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Coercions, in the order of `convert` in `compiler/typeck/src/checker/coercions.rt`. */
class CoercionTest {
    private val program = TestProgram(
        MINI_CORE,
        """
        struct Point { x: u8 }
        trait Area { fn area(&self) -> u8; }
        trait Grow: Area { fn grow(&mut self); }
        impl Area for Point { fn area(&self) -> u8; }
        impl Grow for Point { fn grow(&mut self); }
        struct Stone;
        fn bump(value: &mut u8) -> &mut u8;
        fn same<T>(value: T) -> T;
        unsafe fn danger(value: u8) -> u8;

        // tests/language/derefs
        struct Holder<T>(T);
        impl DerefSlice for Holder<&[u8]> { type Elem = u8; fn deref(&self) -> &[u8]; }
        impl DerefStr for Holder<&str> { fn deref(&self) -> &str; }
        struct RefName(u8);
        impl Copy for RefName {}
        impl RefName { fn first(self) -> u8; }
        impl DerefUnsized for RefName { type Ref = RefName; fn deref(&self) -> RefName; }
        struct NameBuffer(u8);
        impl DerefUnsized for NameBuffer { type Ref = RefName; fn deref(&self) -> RefName; }
        struct Polygon(u8);
        impl DerefUnsized for Polygon { type Ref = &dyn Area; fn deref(&self) -> &dyn Area; }
        impl Area for u8 { fn area(&self) -> u8; }
        """,
    )

    private fun session() = Session(program)

    @Test
    fun equalTypesAndUnification() {
        val s = session()
        assertEquals("NONE", s.coerce("u8", "u8"))
        assertEquals("NONE", s.coerce("Vec<u8>", "Vec<?a>"))
        assertEquals("u8", s.show("?a"))
        assertEquals("mismatch", s.coerce("u8", "u16"))
        assertEquals("mismatch", s.coerce("Vec<u8>", "Vec<u16>"))
        assertEquals("mismatch", s.coerce("Point", "&Point"))
        assertEquals("NONE", s.coerce("?int", "u64"))
        assertEquals("u64", s.show("?int"))
    }

    @Test
    fun aFailedCoercionBindsNothing() {
        val s = session()
        assertEquals("mismatch", s.coerce("(?a, u8)", "(bool, u16)"))
        assertEquals("_", s.show("?a"))
    }

    @Test
    fun neverCoercesToAnything() {
        val s = session()
        assertEquals("NEVER_TO_ANY", s.coerce("!", "u8"))
        assertEquals("NEVER_TO_ANY", s.coerce("!", "Vec<String>"))
        assertEquals("NONE", s.coerce("!", "!"))
        assertEquals("mismatch", s.coerce("u8", "!"))
    }

    @Test
    fun unknownCoercesBothWays() {
        val s = session()
        assertEquals("NONE", s.cx.coercion.coerce(Ty.Unknown, s.ty("u8"))?.name)
        assertEquals("NONE", s.cx.coercion.coerce(s.ty("&Point"), Ty.Unknown)?.name)
    }

    @Test
    fun references() {
        val s = session()
        assertEquals("NONE", s.coerce("&Point", "&Point"))
        assertEquals("REBORROW", s.coerce("&mut Point", "&Point"))
        assertEquals("NONE", s.coerce("&mut Point", "&mut Point"))
        assertEquals("mismatch", s.coerce("&Point", "&mut Point"))
        assertEquals("mismatch", s.coerce("&Point", "&Stone"))
        assertEquals("NONE", s.coerce("&Point", "&?a"))
        assertEquals("Point", s.show("?a"))
    }

    @Test
    fun derefCoercion() {
        val s = session()
        assertEquals("DEREF", s.coerce("&Box<Point>", "&Point"))
        assertEquals("DEREF", s.coerce("&Box<Box<Point>>", "&Point"))
        assertEquals("DEREF", s.coerce("&&Point", "&Point"))
        assertEquals("DEREF", s.coerce("&mut Box<Point>", "&mut Point"))
        assertEquals("DEREF", s.coerce("&mut Box<Point>", "&Point"))
        assertEquals("DEREF", s.coerce("&Rc<Point>", "&Point"))
        assertEquals("mismatch", s.coerce("&Box<Point>", "&Stone"))
        assertEquals("mismatch", s.coerce("Box<Point>", "Point"))
    }

    @Test
    fun rawPointers() {
        val s = session()
        assertEquals("RAW_POINTER", s.coerce("&mut u8", "*mut u8"))
        assertEquals("RAW_POINTER", s.coerce("&mut u8", "*const u8"))
        assertEquals("RAW_POINTER", s.coerce("&u8", "*const u8"))
        assertEquals("RAW_POINTER", s.coerce("*mut u8", "*const u8"))
        assertEquals("mismatch", s.coerce("&u8", "*mut u8"))
        assertEquals("mismatch", s.coerce("*const u8", "*mut u8"))
        assertEquals("mismatch", s.coerce("&u8", "*const u16"))
    }

    @Test
    fun pinnedReferences() {
        val s = session()
        assertEquals("NONE", s.coerce("&pin mut Point", "&pin mut Point"))
        // A `&pin mut T` coerces to `&pin const T`, and that coerces to `&T`.
        assertEquals("PIN", s.coerce("&pin mut Point", "&pin const Point"))
        assertEquals("PIN", s.coerce("&pin const Point", "&Point"))
        assertEquals("REBORROW", s.coerce("&pin mut Point", "&Point"))
        assertEquals("mismatch", s.coerce("&mut Point", "&pin mut Point"))
        assertEquals("mismatch", s.coerce("&Point", "&pin const Point"))
    }

    @Test
    fun functionsAndClosuresToPointers() {
        val s = session()
        assertEquals("FN_TO_POINTER", s.cx.coercion.coerce(s.fnItem("bump"), s.ty("fn(&mut u8) -> &mut u8"))?.name)
        assertEquals("FN_TO_POINTER", s.cx.coercion.coerce(s.fnItem("same", "u8"), s.ty("fn(u8) -> u8"))?.name)
        val generic = s.fnItem("same")
        assertEquals("FN_TO_POINTER", s.cx.coercion.coerce(generic, s.ty("fn(String) -> ?r"))?.name)
        assertEquals("String", s.show("?r"))
        assertEquals(null, s.cx.coercion.coerce(s.fnItem("bump"), s.ty("fn(u8) -> u8")))
        assertEquals("FN_TO_POINTER", s.coerce("|u8| -> bool", "fn(u8) -> bool"))
        assertEquals("mismatch", s.coerce("|u8| -> bool", "fn(u16) -> bool"))
        assertEquals("FN_TO_POINTER", s.cx.coercion.coerce(s.fnItem("danger"), s.ty("unsafe fn(u8) -> u8"))?.name)
    }

    @Test
    fun arraysToSlices() {
        val s = session()
        assertEquals("TO_SLICE", s.coerce("&[u8; 4]", "&[u8]"))
        assertEquals("TO_SLICE", s.coerce("&mut [u8; 4]", "&mut [u8]"))
        assertEquals("TO_SLICE", s.coerce("&mut [u8; 4]", "&[u8]"))
        assertEquals("mismatch", s.coerce("&[u8; 4]", "&mut [u8]"))
        assertEquals("mismatch", s.coerce("&[u8; 4]", "&[u16]"))
        assertEquals("TO_SLICE", s.coerce("&[?int; 2]", "&[u64]"))
        assertEquals("u64", s.show("?int"))
        assertEquals("TO_SLICE", s.coerce("Box<[u8; 4]>", "Box<[u8]>"))
        assertEquals("mismatch", s.coerce("[u8; 4]", "&[u8]"))
    }

    @Test
    fun whatHoldsASliceOrTextLendsIt() {
        val s = session()
        assertEquals("LEND", s.coerce("&Vec<u8>", "&[u8]"))
        assertEquals("LEND", s.coerce("&mut Vec<u8>", "&mut [u8]"))
        assertEquals("LEND", s.coerce("&mut Vec<u8>", "&[u8]"))
        assertEquals("mismatch", s.coerce("&Vec<u8>", "&mut [u8]"))
        assertEquals("LEND", s.coerce("&String", "&str"))
        assertEquals("LEND", s.coerce("&Box<Vec<u8>>", "&[u8]"))
        assertEquals("LEND", s.coerce("&mut [u8]", "&[u8]"))
        assertEquals("mismatch", s.coerce("&[u8]", "&mut [u8]"))
        assertEquals("LEND", s.coerce("&&[u8]", "&[u8]"))
        assertEquals("LEND", s.coerce("&Box<str>", "&str"))
        assertEquals("mismatch", s.coerce("&Vec<u8>", "&str"))
        // A `Vec` is not its slice: only a reference to it lends.
        assertEquals("mismatch", s.coerce("Vec<u8>", "&[u8]"))
    }

    @Test
    fun derefsOfTheProgramsOwnTypes() {
        val s = session()
        // tests/language/derefs: `DerefSlice` with no `DerefSliceMut` lends only a shared slice.
        assertEquals("LEND", s.coerce("&Holder<&[u8]>", "&[u8]"))
        assertEquals("mismatch", s.coerce("&mut Holder<&[u8]>", "&mut [u8]"))
        assertEquals("LEND", s.coerce("&Holder<&str>", "&str"))
        assertEquals("u8", s.index("Holder<&[u8]>", "usize"))
        assertEquals("&[T]::len(&[u8]) -> usize", s.method("Holder<&[u8]>", "len"))
        assertEquals("&str::len(&str) -> usize", s.method("Holder<&str>", "len"))
        // `DerefUnsized` lends a type of the program's own.
        assertEquals("LEND", s.coerce("&NameBuffer", "RefName"))
        assertEquals("LEND", s.coerce("&RefName", "RefName"))
        assertEquals("RefName::first(RefName) -> u8", s.method("NameBuffer", "first"))
        assertEquals("RefName (unsized)", s.deref("NameBuffer"))
        // ... or a `dyn`.
        assertEquals("&dyn Area (unsized)", s.deref("Polygon"))
        assertEquals("Area::area(&dyn Area) -> u8", s.method("Polygon", "area"))
    }

    @Test
    fun toDyn() {
        val s = session()
        assertEquals("TO_DYN", s.coerce("&Point", "&dyn Area"))
        assertEquals("TO_DYN", s.coerce("&mut Point", "&mut dyn Grow"))
        assertEquals("TO_DYN", s.coerce("&mut Point", "&dyn Area"))
        assertEquals("TO_DYN", s.coerce("Box<Point>", "Box<dyn Area>"))
        assertEquals("TO_DYN", s.coerce("Rc<Point>", "Rc<dyn Area>"))
        assertEquals("TO_DYN", s.coerce("&pin mut Ready<u8>", "&pin mut dyn Future<Output = u8>"))
        s.solve()
        assertTrue(s.errors().toString(), s.errors().isEmpty())
        assertEquals("mismatch", s.coerce("&Point", "&mut dyn Area"))
        assertEquals("mismatch", s.coerce("Point", "&dyn Area"))

        // The value has to implement each trait that the `dyn` lists, which is a goal like any other.
        val failing = session()
        assertEquals("TO_DYN", failing.coerce("&Stone", "&dyn Area"))
        failing.solve()
        assertEquals(listOf("Stone: Area"), failing.errors())
        val wrong = session()
        wrong.coerce("&pin mut Ready<u8>", "&pin mut dyn Future<Output = bool>")
        wrong.solve()
        assertEquals(1, wrong.errors().size)
    }

    @Test
    fun dynPointersLendAndUpcast() {
        val s = session()
        assertEquals("LEND", s.coerce("&mut dyn Area", "&dyn Area"))
        assertEquals("NONE", s.coerce("&dyn Area", "&dyn Area"))
        assertEquals("mismatch", s.coerce("&dyn Area", "&mut dyn Area"))
        // To a supertrait, or to fewer traits.
        assertEquals("TO_DYN", s.coerce("&dyn Grow", "&dyn Area"))
        assertEquals("TO_DYN", s.coerce("&(dyn Area + Send)", "&dyn Area"))
        assertEquals("TO_DYN", s.coerce("Box<dyn Grow>", "Box<dyn Area>"))
        assertEquals("mismatch", s.coerce("&dyn Area", "&dyn Grow"))
        // A box has to be borrowed first.
        assertEquals("mismatch", s.coerce("Box<dyn Area>", "&dyn Area"))
        s.solve()
        assertTrue(s.errors().toString(), s.errors().isEmpty())
        // A reference to the box would be a `dyn` of the box itself, which needs the trait for the box.
        // `&*boxed` is how the box's own `dyn` is lent.
        assertEquals("TO_DYN", s.coerce("&Box<dyn Area>", "&dyn Area"))
        s.solve()
        assertEquals(listOf("Box<dyn Area>: Area"), s.errors())
        assertEquals("&dyn Area", s.cx.operators.deref(s.ty("Box<dyn Area>"))!!.let { s.cx.operators.borrow(it.ty, it.isUnsized, Access.SHARED) }?.let(s::show))
    }

    @Test
    fun branchesJoin() {
        val s = session()
        val coercion = s.cx.coercion
        fun join(vararg branches: String): String {
            var joined: Ty? = null
            for (branch in branches) joined = coercion.join(joined, s.ty(branch)) ?: return "mismatch"
            return s.show(joined!!)
        }
        assertEquals("u8", join("u8", "u8"))
        assertEquals("u8", join("!", "u8", "!"))
        assertEquals("!", join("!", "!"))
        assertEquals("u64", join("?int1", "u64"))
        assertEquals("mismatch", join("u8", "bool"))
        // A later `&` weakens the `&mut` before it, and a slice the `&Vec` before it.
        assertEquals("&Point", join("&mut Point", "&Point"))
        assertEquals("&Point", join("&Point", "&mut Point"))
        assertEquals("&[u8]", join("&Vec<u8>", "&[u8]"))
        assertEquals("&[u8]", join("&[u8]", "&Vec<u8>", "&[u8; 2]"))
        assertEquals("&dyn Area", join("&dyn Area", "&Point"))
        assertEquals("Option<u8>", join("Option<?a>", "Option<u8>"))
    }

    @Test
    fun theMethodsOfAPinnedPointerItself() {
        val pinned = TestProgram(MINI_CORE, "#[dyn_form(PinBoxDyn)] struct PinBox<T>(NonNull<T>); #[lang = \"pin_box_dyn\"] struct PinBoxDyn<D> { data: NonNull<u8> } struct Job; impl Job { fn step(&pin mut self) -> u8; fn peek(&self) -> u8; }")
        val s = Session(pinned)
        assertEquals("pin as_mut(&pin mut Job) -> &pin mut Job", s.method("&pin mut Job", "as_mut"))
        assertEquals("pin as_ref(&pin mut Job) -> &pin const Job", s.method("&pin mut Job", "as_ref"))
        assertEquals("pin set(&pin mut Job, Job) -> ()", s.method("&pin mut Job", "set"))
        assertEquals("pin get_mut(&pin mut Job) -> &mut Job", s.method("&pin mut Job", "get_mut"))
        assertEquals("pin get_ref(&pin const Job) -> &Job", s.method("&pin const Job", "get_ref"))
        assertEquals("pin as_mut(PinBox<Job>) -> &pin mut Job", s.method("PinBox<Job>", "as_mut"))
        assertEquals("not found", s.method("PinBox<Job>", "get_mut"))
        // The pointee's own methods are found through the pin.
        assertEquals("Job::step(&pin mut Job) -> u8", s.method("&pin mut Job", "step"))
        assertEquals("Job::peek(&Job) -> u8", s.method("&pin mut Job", "peek"))
        assertEquals("Job::peek(&Job) -> u8", s.method("&pin const Job", "peek"))
        assertEquals("Job::step(&pin mut Job) -> u8", s.method("Job", "step"))
    }

    @Test
    fun aClosureBehindADynPointer() {
        val s = session()
        assertEquals("TO_DYN", s.coerce("&|u8| -> bool", "&dyn Fn(u8) -> bool"))
        assertEquals("TO_DYN", s.coerce("Box<|u8| -> bool>", "Box<dyn FnMut(u8) -> bool>"))
        s.solve()
        assertTrue(s.errors().toString(), s.errors().isEmpty())
        val wrong = session()
        wrong.coerce("&|u8| -> bool", "&dyn Fn(u16) -> bool")
        wrong.solve()
        assertEquals(1, wrong.errors().size)
    }
}
