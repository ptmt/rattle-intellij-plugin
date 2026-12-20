package com.anthropic.rattle.ide.rattle.types

import com.anthropic.rattle.ide.rattle.types.testing.MINI_CORE
import com.anthropic.rattle.ide.rattle.types.testing.Session
import com.anthropic.rattle.ide.rattle.types.testing.TestProgram
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Operators, indexing, `?`, `for`, `await` and calls (`compiler/typeck/src/checker/operators.rt` and its neighbours). */
class OperatorsTest {
    private val program = TestProgram(
        MINI_CORE,
        """
        // tests/language/inference and tests/language/operators
        struct Meters(i32);
        impl Copy for Meters {}
        impl Add for Meters { type Output = Meters; fn add(self, other: Meters) -> Meters; }
        impl Add<&Meters> for Meters { type Output = Meters; fn add(self, other: &Meters) -> Meters; }
        impl Mul<i32> for Meters { type Output = Meters; fn mul(self, factor: i32) -> Meters; }
        impl Mul<u8> for Meters { type Output = (); fn mul(self, factor: u8); }
        impl Sub<u8> for Meters { type Output = u64; fn sub(self, other: u8) -> u64; }
        impl Neg for Meters { type Output = Meters; fn neg(self) -> Meters; }
        impl AddAssign for Meters { fn add_assign(&mut self, other: Meters); }
        impl Index<&[u8]> for Meters { type Output = i32; fn index(&self, index: &[u8]) -> &i32; }
        impl PartialEq for Meters {}
        impl LoosePartialEq<i32> for Meters { fn eq(&self, other: &i32) -> bool; }

        struct Grid { cells: Vec<u8> }
        impl Index<(usize, usize)> for Grid { type Output = u8; fn index(&self, index: (usize, usize)) -> &u8; }

        struct Counter;
        impl Iterator for Counter { type Item = u32; fn next(&mut self) -> Option<u32>; }
        struct Bag;
        impl IntoIterator for Bag { type Item = char; type IntoIter = Chars; fn into_iter(self) -> Chars; }

        struct ParseError;
        struct AppError;
        impl From<ParseError> for AppError { fn from(error: ParseError) -> AppError; }

        struct Later;
        impl IntoFuture for Later { type Output = u8; type IntoFuture = Ready<u8>; fn into_future(self) -> Ready<u8>; }

        fn add_two(a: u8, b: u8) -> u8;
        fn identity<T>(value: T) -> T;
        fn apply<X>(function: impl Fn(X) -> u32, value: X) -> u32;
        async fn fetch(id: u32) -> String;
        fn generic<T: Add<Output = T> + Copy, F: Fn(u8) -> bool, G: FnOnce() -> String>(t: T, f: F, g: G);
        struct Rgb(u8, u8, u8);
        enum Shape { Circle(f64), Rect { w: f64, h: f64 }, Empty }
        """,
    )

    private fun session(inItem: String? = null, checked: Boolean = false) = Session(program, inItem, checked)

    @Test
    fun arithmeticOnScalarsIsBuiltIn() {
        val s = session()
        assertEquals("u8", s.binary("u8", "+", "u8"))
        assertEquals("f64", s.binary("f64", "*", "f64"))
        assertEquals("bool", s.binary("bool", "&", "bool"))
        // A literal takes the other operand's type.
        assertEquals("u8", s.binary("u8", "+", "?int1"))
        assertEquals("u8", s.show("?int1"))
        assertEquals("u16", s.binary("?int2", "-", "u16"))
        assertEquals("u16", s.show("?int2"))
        assertEquals("{integer}", s.binary("?int3", "*", "?int4"))
        // A shift's amount has a type of its own.
        assertEquals("u64", s.binary("u64", "<<", "u8"))
        assertEquals("u64", s.binary("u64", ">>", "?int5"))
        assertEquals("{integer}", s.show("?int5"))
    }

    @Test
    fun arithmeticReadsANumberThroughAReference() {
        val s = session()
        assertEquals("u8", s.binary("&u8", "+", "u8"))
        assertEquals("u8", s.binary("u8", "+", "&u8"))
        assertEquals("i32", s.binary("&i32", "*", "&i32"))
        assertEquals("u8", s.unary("-", "&u8"))
    }

    @Test
    fun overloadedArithmeticCallsTheTraitsFirstMethod() {
        val s = session()
        assertEquals("Meters via Add::add", s.binary("Meters", "+", "Meters"))
        assertEquals("Meters via Add::add", s.binary("Meters", "+", "&Meters"))
        assertEquals("u64 via Sub::sub", s.binary("Meters", "-", "u8"))
        assertEquals("Meters via Neg::neg", s.unary("-", "Meters"))
        assertEquals("bool", s.unary("!", "bool"))
        assertEquals("() via AddAssign::add_assign", s.assign("Meters", "+=", "Meters"))
        assertEquals("()", s.assign("u8", "+=", "u8"))
    }

    @Test
    fun theOnlyImplSaysWhatTheRightOperandIs() {
        val s = session()
        // `Meters - _` has one impl, so the operand is coerced to a `u8` before it is checked.
        assertEquals("u8", s.cx.operators.rightOperandExpectation(com.anthropic.rattle.ide.rattle.types.lookup.BinaryOp.SUB, s.ty("Meters"))?.let(s::show))
        // `Meters + _` has two.
        assertEquals(null, s.cx.operators.rightOperandExpectation(com.anthropic.rattle.ide.rattle.types.lookup.BinaryOp.ADD, s.ty("Meters")))
        assertEquals("u8", s.cx.operators.rightOperandExpectation(com.anthropic.rattle.ide.rattle.types.lookup.BinaryOp.ADD, s.ty("u8"))?.let(s::show))
    }

    @Test
    fun aProductWaitsForItsNumbersDefault() {
        // `Meters(2) * 3`: neither `Mul<i32>` nor `Mul<u8>` is chosen until the number gets its default.
        val s = session()
        val call = s.cx.operators.binary(com.anthropic.rattle.ide.rattle.types.lookup.BinaryOp.MUL, s.ty("Meters"), s.ty("?int1"))
        s.solve()
        assertEquals("_", s.show(call.ty))
        s.finish()
        assertEquals("Meters", s.show(call.ty))
        assertEquals("i32", s.show("?int1"))
        assertTrue(s.errors().isEmpty())
    }

    @Test
    fun operatorsOfATypeParameterComeFromItsBounds() {
        val s = session("generic")
        assertEquals("T via Add::add", s.binary("T", "+", "T"))
    }

    @Test
    fun comparisons() {
        val s = session()
        assertEquals("bool", s.binary("u8", "==", "u8"))
        assertEquals("bool", s.binary("char", "<", "char"))
        assertEquals("bool", s.binary("u8", "<", "?int1"))
        assertEquals("u8", s.show("?int1"))
        assertEquals("bool", s.binary("&u8", "==", "&u8"))
        // Plain Rattle's `PartialEq` takes no argument, so both sides have one type.
        assertEquals("bool", s.binary("Meters", "==", "?a"))
        assertEquals("Meters", s.show("?a"))
        assertTrue(s.errors().isEmpty())
        s.binary("Rgb", "==", "Rgb")
        assertEquals(listOf("Rgb: PartialEq"), s.errors())
        assertEquals("bool", s.binary("bool", "&&", "bool"))
    }

    @Test
    fun theRustDialectComparesAcrossTwoTypes() {
        val s = session(checked = true)
        assertEquals("bool via LoosePartialEq::eq", s.binary("Meters", "==", "i32"))
        assertEquals("bool via LoosePartialEq::eq", s.binary("Meters", "==", "Meters"))
        assertEquals("bool via LoosePartialEq::eq", s.binary("String", "==", "String"))
        assertTrue(s.errors().toString(), s.errors().isEmpty())
        s.binary("Meters", "==", "bool")
        assertEquals(listOf("Meters: LoosePartialEq<bool>"), s.errors())
    }

    @Test
    fun dereference() {
        val s = session()
        assertEquals("u8", s.deref("&u8"))
        assertEquals("u8", s.deref("&mut u8"))
        assertEquals("u8", s.deref("*const u8"))
        assertEquals("u8", s.deref("Box<u8>"))
        assertEquals("String", s.deref("Rc<String>"))
        // `*vec` is an unsized place, of the type of the most that the vector can lend.
        assertEquals("&mut [u8] (unsized)", s.deref("Vec<u8>"))
        assertEquals("&str (unsized)", s.deref("String"))
        assertEquals("&[u8] (unsized)", s.deref("&[u8]"))
        assertEquals("&dyn Fn(u8) (unsized)", s.deref("&dyn Fn(u8)"))
        assertEquals("can't dereference", s.deref("u8"))
    }

    @Test
    fun indexing() {
        val s = session()
        assertEquals("u8", s.index("[u8; 4]", "usize"))
        assertEquals("u8", s.index("&[u8]", "?int1"))
        assertEquals("usize", s.show("?int1"))
        assertEquals("String", s.index("Vec<String>", "usize"))
        assertEquals("String", s.index("&mut Vec<String>", "usize"))
        assertEquals("u8", s.index("Box<[u8]>", "usize"))
        // A type's own `Index` comes first, and the only impl says what the index is.
        assertEquals("u8", s.index("Grid", "(?int2, ?int3)"))
        assertEquals("(usize, usize)", s.show("(?int2, ?int3)"))
        assertEquals("i32", s.index("Meters", "&[u8]"))
        assertEquals("i32", s.index("Meters", "&[u8; 2]"))
        assertEquals("can't index", s.index("Rgb", "usize"))
    }

    @Test
    fun aRangeCutsASlice() {
        val s = session()
        assertEquals("&mut [u8] (unsized)", s.index("Vec<u8>", "Range<usize>"))
        assertEquals("&[u8]", s.borrowIndex("Vec<u8>", "Range<usize>"))
        assertEquals("&mut [u8]", s.borrowIndex("Vec<u8>", "RangeFrom<usize>", Access.UNIQUE))
        assertEquals("&[u8]", s.borrowIndex("&[u8]", "RangeTo<usize>"))
        assertEquals("&[String]", s.borrowIndex("[String; 3]", "RangeFull"))
        assertEquals("&u8", s.borrowIndex("Vec<u8>", "usize"))
        assertTrue(s.errors().toString(), s.errors().isEmpty())
        assertEquals("can't lend", s.borrowIndex("&[u8]", "RangeFull", Access.UNIQUE))
    }

    @Test
    fun ranges() {
        val s = session()
        val ops = s.cx.operators
        assertEquals("Range<usize>", s.show(ops.range(true, true, false, Ty.USIZE)!!))
        assertEquals("RangeInclusive<u8>", s.show(ops.range(true, true, true, Ty.U8)!!))
        assertEquals("RangeFrom<u8>", s.show(ops.range(true, false, false, Ty.U8)!!))
        assertEquals("RangeTo<u8>", s.show(ops.range(false, true, false, Ty.U8)!!))
        assertEquals("RangeFull", s.show(ops.range(false, false, false, Ty.U8)!!))
        assertEquals(null, ops.range(true, false, true, Ty.U8))
        // An expected range gives the type that the bounds are coerced to.
        assertEquals("u64", s.show(ops.rangeBound(true, true, false, s.ty("Range<u64>"))))
        assertEquals("_", s.show(ops.rangeBound(true, true, false, s.ty("Vec<u64>"))))
    }

    @Test
    fun question() {
        val s = session()
        assertEquals("u8", s.question("Option<u8>", "Option<String>"))
        assertEquals("u8", s.question("Result<u8, ParseError>", "Result<(), ParseError>"))
        // A `Result`'s error is converted by `From`.
        assertEquals("u8", s.question("Result<u8, ParseError>", "Result<(), AppError>"))
        assertTrue(s.errors().toString(), s.errors().isEmpty())
        assertEquals("u8", s.question("ControlFlow<char, u8>", "ControlFlow<char, u32>"))
        // On a `Poll`, it applies to the `Result` inside, which may be in an `Option`.
        assertEquals("Poll<Option<u8>>", s.question("Poll<Option<Result<u8, u8>>>", "Poll<Result<u8, u8>>"))
        assertEquals("Poll<u8>", s.question("Poll<Result<u8, u8>>", "Poll<Result<u8, u8>>"))
        assertEquals("can't try", s.question("Vec<u8>", "Option<u8>"))
        assertEquals("can't try", s.question("Poll<u8>", "Poll<u8>"))
        assertEquals("u8", s.question("Option<u8>", null))

        val failing = session()
        failing.question("Result<u8, AppError>", "Result<u8, ParseError>")
        assertEquals(listOf("ParseError: From<AppError>"), failing.errors())
    }

    @Test
    fun theReturnedTypeLearnsFromAQuestion() {
        val s = session()
        assertEquals("u8", s.question("Option<u8>", "?ret"))
        assertEquals("Option<_>", s.show("?ret"))
        assertEquals("u8", s.question("Result<u8, ParseError>", "Result<?ok, ?err>"))
        s.finish()
        // Nothing but the conversion says what the error is, so it stays open.
        assertEquals("{unknown}", s.final(s.ty("?err")))
    }

    @Test
    fun forLoops() {
        val s = session()
        assertEquals("u32", s.forItem("Counter"))
        assertEquals("char", s.forItem("Bag"))
        assertEquals("u8", s.forItem("Vec<u8>"))
        assertEquals("&u8", s.forItem("&Vec<u8>"))
        assertEquals("&mut String", s.forItem("&mut Vec<String>"))
        assertEquals("&u8", s.forItem("&[u8]"))
        assertEquals("&u8", s.forItem("&[u8; 3]"))
        assertEquals("usize", s.forItem("Range<usize>"))
        assertEquals("u8", s.forItem("Option<u8>"))
        assertEquals("(usize, &u8)", s.forItem("Enumerate<Iter<u8>>"))
        assertEquals("u32", s.forItem("&mut Counter"))
        assertTrue(s.errors().toString(), s.errors().isEmpty())
        // An integer range whose number nothing else decides counts in `i32`.
        val item = s.cx.operators.forItem(s.ty("Range<?int1>"))
        s.finish()
        assertEquals("i32", s.show(item))
        assertEquals("{unknown}", session().forItem("u8"))
    }

    @Test
    fun await() {
        val s = session()
        assertEquals("u8", s.awaitOutput("Ready<u8>"))
        assertEquals("u8", s.awaitOutput("Later"))
        val future = s.call(s.fnItem("fetch"), "u32")
        assertEquals("impl Future<Output = String>", future)
        assertEquals("String", s.show(s.cx.operators.awaitOutput(program.fnSignature(program.fn("fetch")).ret)))
        assertEquals("u8", s.awaitOutput("&pin mut dyn Future<Output = u8>"))
        assertEquals("{unknown}", s.awaitOutput("u8"))
    }

    @Test
    fun callsOfFunctionsPointersAndClosures() {
        val s = session()
        assertEquals("u8", s.call(s.fnItem("add_two"), "u8", "u8"))
        assertEquals("String", s.call(s.fnItem("identity"), "String"))
        assertEquals("bool", s.call(s.ty("fn(u8) -> bool"), "u8"))
        assertEquals("bool", s.call(s.ty("&fn(u8) -> bool"), "u8"))
        assertEquals("char", s.call(s.ty("|u8| -> char"), "u8"))
        assertEquals("not callable", s.call(s.ty("u8")))
        // A generic function's parameters are decided by its arguments.
        val identity = s.fnItem("identity")
        assertEquals("Vec<u8>", s.call(identity, "Vec<u8>"))
        assertEquals("fn(Vec<u8>) -> Vec<u8>", s.show(identity))
    }

    @Test
    fun constructorsAreFunctions() {
        val s = session()
        val rgb = s.cx.members.instantiateFn(program.variant("Rgb"))
        assertEquals("fn(u8, u8, u8) -> Rgb", s.show(rgb))
        assertEquals("Rgb", s.call(rgb, "u8", "u8", "u8"))
        val some = s.cx.members.instantiateFn(program.variant("Option", "Some"))
        assertEquals("Option<String>", s.call(some, "String"))
        val circle = s.cx.members.instantiateFn(program.variant("Shape", "Circle"))
        assertEquals("fn(f64) -> Shape", s.show(circle))
        // It coerces to a function pointer, and is callable through the `Fn` traits.
        assertEquals("FN_TO_POINTER", s.cx.coercion.coerce(some, s.ty("fn(String) -> Option<String>"))?.name)
    }

    @Test
    fun callsThroughTheFnTraits() {
        val s = session("generic")
        assertEquals("bool", s.call(s.ty("F"), "u8"))
        assertEquals("bool", s.call(s.ty("&F"), "u8"))
        assertEquals("String", s.call(s.ty("G")))
        assertEquals("u8", s.call(s.ty("&dyn Fn(u8) -> u8"), "u8"))
        assertEquals("u8", s.call(s.ty("Box<dyn FnMut(u8) -> u8>"), "u8"))
        assertEquals("not callable", s.call(s.ty("T"), "u8"))
    }

    @Test
    fun aClosureTakesItsSignatureFromTheBoundThatWaitsForIt() {
        // tests/language/inference: `apply(|it| it.count_zeros(), 7u8)`
        val s = session()
        val apply = s.fnItem("apply")
        assertEquals("u32", s.call(apply, "|_| -> _", "u8"))
        s.finish()
        assertTrue(s.errors().toString(), s.errors().isEmpty())
        val function = (s.cx.calls.signatureOf(apply)!!.params[0])
        assertEquals("impl Fn(u8) -> u32", s.show(function))
    }

    @Test
    fun aFloatLiteralIsAMaybeNanWhereOneIsExpected() {
        val withNan = TestProgram(MINI_CORE, "#[lang = \"maybe_nan\"] struct MaybeNan<T>;")
        val s = Session(withNan)
        assertEquals("MaybeNan<f64>", s.show(s.cx.floatLiteral(null, s.ty("MaybeNan<f64>"))))
        assertEquals("{float}", s.show(s.cx.floatLiteral(null, s.ty("f32"))))
        assertEquals("{float}", s.show(s.cx.floatLiteral(null, null)))
        assertEquals("f32", s.show(s.cx.floatLiteral(FloatKind.F32, s.ty("MaybeNan<f64>"))))
        assertEquals("u8", s.show(s.cx.intLiteral(IntKind.U8)))
        assertEquals("{integer}", s.show(s.cx.intLiteral(null)))
    }
}
