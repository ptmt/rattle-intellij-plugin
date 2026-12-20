package com.anthropic.rattle.ide.rattle.types

import com.anthropic.rattle.ide.rattle.types.lookup.AssocItemResult
import com.anthropic.rattle.ide.rattle.types.testing.MINI_CORE
import com.anthropic.rattle.ide.rattle.types.testing.Session
import com.anthropic.rattle.ide.rattle.types.testing.TestProgram
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Whole expressions over the miniature library, driven the way the expression walker will drive the core:
 * look a method up, instantiate it, pass the arguments by coercion, solve, and go on with the result.
 */
class ScenarioTest {
    private val program = TestProgram(
        MINI_CORE,
        """
        struct User { name: String, age: u8 }
        impl User { fn name(&self) -> &str; fn older(&self, than: &User) -> bool; }
        fn users() -> Vec<User>;
        fn parse(text: &str) -> Result<u8, ParseError>;
        struct ParseError;
        async fn load(id: u32) -> Option<User>;
        fn numbers() -> impl Iterator<Item = u32>;
        fn generic<I: IntoIterator<Item = u8>, T: Clone + Default>(items: I, value: T);
        """,
    )

    private fun session(inItem: String? = null) = Session(program, inItem)

    @Test
    fun iteratorChains() {
        assertEquals("Vec<usize>", session().chain("&Vec<String>", "iter()", "map(|_| -> usize)", "collect::<Vec<_>>()"))
        assertEquals("usize", session().chain("Vec<u8>", "iter()", "enumerate()", "filter(|_| -> bool)", "count()"))
        assertEquals("Vec<String>", session().chain("Vec<u8>", "into_iter()", "map(|_| -> String)", "collect::<Vec<String>>()"))
        assertEquals("Vec<bool>", session().chain("Range<usize>", "map(|_| -> bool)", "collect::<Vec<_>>()"))
        assertEquals("Vec<(&u8, &char)>", session().chain("Vec<u8>", "iter()", "zip(&Vec<char>)", "collect::<Vec<_>>()"))
        assertEquals("Vec<String>", session().chain("&[String]", "iter()", "cloned()", "collect::<Vec<_>>()"))
        assertEquals("Option<(usize, char)>", session().chain("&str", "chars()", "enumerate()", "last()"))
        assertEquals("String", session().chain("String", "chars()", "filter(|_| -> bool)", "collect::<String>()"))
        assertEquals("u32", session().chain("Vec<u8>", "iter()", "fold(u32, |_, _| -> u32)"))
        // Nothing says what to collect into, so the type stays unknown and no impl is guessed.
        assertEquals("{unknown}", session().chain("Vec<u8>", "iter()", "collect()"))
    }

    @Test
    fun aClosuresParametersComeFromTheMethodItIsPassedTo() {
        val s = session()
        val iter = s.cx.methods.call(s.ty("&Vec<User>"), "iter")!!
        s.solve()
        assertEquals("Iter<User>", s.show(iter.ret))
        val map = s.cx.methods.call(iter.ret, "map")!!
        s.solve()
        // `F: FnMut(Self::Item) -> B` is pending on the closure's type, and says what `|user|` is.
        assertEquals("fn(&User) -> _", s.show(s.cx.calls.closureSignature(map.params[1])!!))
        val filter = s.cx.methods.call(iter.ret, "filter")!!
        s.solve()
        assertEquals("fn(&&User) -> bool", s.show(s.cx.calls.closureSignature(filter.params[1])!!))
        // Then `user.name()` in the body resolves through both references.
        assertEquals("User::name(&User) -> &str", s.method("&&User", "name"))
        assertEquals("u8", s.field("&&User", "age"))
    }

    @Test
    fun optionAndResult() {
        assertEquals("usize", session().chain("Option<Vec<u8>>", "as_ref()", "map(|_| -> usize)", "unwrap_or(?int)"))
        assertEquals("Result<u8, String>", session().chain("Option<u8>", "ok_or(String)"))
        assertEquals("Option<&String>", session().chain("&Option<String>", "as_ref()"))
        assertEquals("Result<u8, String>", session().chain("Result<u8, ParseError>", "map_err(|_| -> String)"))
        assertEquals("Option<u8>", session().chain("Result<u8, ParseError>", "ok()"))
        assertEquals("Option<String>", session().chain("&mut Option<String>", "take()"))
        assertEquals("Option<u8>", session().chain("Option<Option<u8>>", "and_then(|_| -> Option<u8>)"))
    }

    @Test
    fun associatedFunctionsByPath() {
        val s = session()
        // `Vec::new()` and then `v.push(1u8)`
        val vec = s.ty("Vec<?t>")
        val new = (s.cx.members.assocItem(vec, "new") as AssocItemResult.Found).pick
        val created = s.call(s.cx.members.instantiateFn(new.def as FnDef, new.owner, vec))
        assertEquals("Vec<_>", created)
        val push = s.cx.methods.call(vec, "push")!!
        s.cx.coercion.coerce(s.ty("u8"), push.params[1])
        assertEquals("Vec<u8>", s.show(vec))

        // `String::from("abc")`
        val from = (s.cx.members.assocItem(s.ty("String"), "from") as AssocItemResult.Found).pick
        val function = s.cx.members.instantiateFn(from.def as FnDef, from.owner, from.selfTy)
        assertEquals("String", s.call(function, "&str"))
        assertEquals("fn(&str) -> String", s.show(s.cx.calls.signatureOf(function)!!))

        // `Rc::new(user)` and `Rc::strong_count(&rc)`
        assertEquals("Rc<T>::new", s.assocItem("Rc<User>", "new"))
        assertEquals("Rc<T>::strong_count", s.assocItem("Rc<User>", "strong_count"))
        assertEquals("not found", s.assocItem("Rc<User>", "missing"))
        s.finish()
        assertTrue(s.errors().toString(), s.errors().isEmpty())
    }

    @Test
    fun theExpectedTypeDecidesAGenericResult() {
        // `let n: u32 = 5u8.into();`
        val into = session()
        val callee = into.cx.methods.call(into.ty("u8"), "into")!!
        into.cx.coercion.coerce(callee.ret, into.ty("u32"))
        into.finish()
        assertTrue(into.errors().toString(), into.errors().isEmpty())
        assertEquals("u32", into.show(callee.ret))

        // With nothing expected it stays open, and is no error.
        val open = session()
        assertEquals("{unknown}", open.chain("u8", "into()"))
        assertTrue(open.errors().isEmpty())

        // `let v: Vec<String> = Default::default();`
        val s = session()
        val default = s.cx.members.traitItem(program.trait("Default"), "default")!!
        val function = s.cx.members.instantiateFn(default.def as FnDef, default.owner, default.selfTy)
        val signature = s.cx.calls.callee(function, 0)!!
        s.cx.coercion.coerce(signature.ret, s.ty("Vec<String>"))
        s.finish()
        assertEquals("fn() -> Vec<String>", s.show(s.cx.calls.signatureOf(function)!!))
        assertEquals("<Vec<T> as Default>::default", s.implMethod("Vec<String>: Default", "default"))
    }

    @Test
    fun forLoopsOverChains() {
        val s = session()
        // `for (i, user) in users().iter().enumerate()`
        val users = s.call(s.fnItem("users"))
        assertEquals("Vec<User>", users)
        val enumerated = s.cx.methods.call(s.cx.methods.call(s.ty(users), "iter")!!.ret, "enumerate")!!
        assertEquals("(usize, &User)", s.show(s.cx.operators.forItem(enumerated.ret)))
        // `for n in numbers()`
        assertEquals("u32", s.show(s.cx.operators.forItem(program.fnSignature(program.fn("numbers")).ret)))
        // `for i in 0..users.len()`
        val len = s.cx.methods.call(s.ty(users), "len")!!
        val bound = s.cx.operators.rangeBound(true, true, false, null)
        s.cx.coercion.coerce(s.ty("?int"), bound)
        s.cx.coercion.coerce(len.ret, bound)
        val range = s.cx.operators.range(true, true, false, bound)!!
        assertEquals("Range<usize>", s.show(range))
        assertEquals("usize", s.show(s.cx.operators.forItem(range)))
        s.finish()
        assertTrue(s.errors().toString(), s.errors().isEmpty())
    }

    @Test
    fun questionMarksAndAwait() {
        val s = session()
        // `let n = parse(text)?;` in a function that returns `Result<(), String>`
        val parsed = s.call(s.fnItem("parse"), "&str")
        assertEquals("u8", s.question(parsed, "Result<(), ParseError>"))
        // `load(7).await?.name()` in a function that returns `Option<usize>`
        val future = s.cx.calls.callee(s.fnItem("load"), 1)!!.ret
        val loaded = s.cx.operators.awaitOutput(future)
        assertEquals("Option<User>", s.show(loaded))
        val user = s.cx.operators.question(loaded, s.ty("Option<usize>"))!!
        assertEquals("User::name(&User) -> &str", s.method(user, "name"))
        s.finish()
        assertTrue(s.errors().toString(), s.errors().isEmpty())
    }

    @Test
    fun insideAGenericFunction() {
        val s = session("generic")
        assertEquals("u8", s.forItem("I"))
        assertEquals("IntoIterator::into_iter(I) -> I::IntoIter", s.method("I", "into_iter"))
        // `items.into_iter().map(..)`: the rigid `I::IntoIter` is an iterator of `u8`, by the trait's own bound.
        assertEquals("Vec<u8>", session("generic").chain("I", "into_iter()", "map(|_| -> u8)", "collect::<Vec<_>>()"))
        assertEquals("Clone::clone(&T) -> T", s.method("&T", "clone"))
        val default = s.cx.members.assocItem(s.ty("T"), "default") as AssocItemResult.Found
        assertEquals("fn() -> T", s.show(s.cx.members.instantiateFn(default.pick.def as FnDef, default.pick.owner, default.pick.selfTy)))
    }

    @Test
    fun stringsAndSlices() {
        val s = session()
        assertEquals("&str::len(&str) -> usize", s.method("&String", "len"))
        assertEquals("&[u8]", session().chain("&String", "as_bytes()"))
        assertEquals("Option<&u8>", session().chain("String", "as_bytes()", "first()"))
        assertEquals("Vec<u8>", session().chain("&[u8]", "to_vec()"))
        assertEquals("(&[User], &[User])", session().chain("Vec<User>", "split_at(usize)"))
        assertEquals("Option<&[u8]>", session().chain("&[u8]", "get(Range<usize>)"))
        assertEquals("u8", s.index("Vec<u8>", "?int"))
        assertEquals("LEND", s.coerce("&Vec<User>", "&[User]"))
        assertEquals("&User", s.forItem("&Vec<User>"))
    }
}
