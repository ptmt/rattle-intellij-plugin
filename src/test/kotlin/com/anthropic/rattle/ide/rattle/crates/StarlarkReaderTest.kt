package com.anthropic.rattle.ide.rattle.crates

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StarlarkReaderTest {
    /** A file's surroundings for the tests: a call of a name that nothing defines is recorded, as a rule's would be. */
    private class Recorder : StarlarkModule() {
        val calls = ArrayList<Pair<String, StarlarkArguments>>()
        val loads = ArrayList<Pair<String, String>>()

        override fun load(label: String, symbol: String): Any {
            loads += label to symbol
            return if (symbol == "LIMIT") 7L else undefined(symbol)
        }

        override fun undefined(name: String): Any = StarlarkCallable { arguments, _ ->
            calls += name to arguments
            if (arguments.named.containsKey("name")) StarlarkNone else StarlarkUnknown
        }

        fun named(function: String): List<Map<String, Any>> = calls.filter { it.first == function }.map { it.second.named }
        operator fun get(name: String): Any? = globals[name]
    }

    private fun run(text: String): Recorder = Recorder().also { StarlarkInterpreter().run(StarlarkParser.parse(text.trimIndent()), it) }

    private fun tokens(text: String): List<String> = StarlarkLexer(text).tokens().map {
        when (it.type) {
            StarlarkTokenType.STRING -> "'${it.value}'"
            StarlarkTokenType.INT, StarlarkTokenType.FLOAT -> it.value.toString()
            StarlarkTokenType.NAME, StarlarkTokenType.OPERATOR -> it.text
            else -> it.type.name
        }
    }

    // ---- the lexer ----

    @Test
    fun `lexes names, numbers, operators and the ends of lines`() {
        assertEquals(
            listOf("x", "=", "1", "+", "31", "//", "2", "NEWLINE", "y", "+=", "1.5", "NEWLINE", "END"),
            tokens("x = 1 + 0x1F // 2\ny += 1.5\n"),
        )
    }

    @Test
    fun `lexes the forms of a string`() {
        assertEquals(
            listOf("'a\"b'", "'it's'", "'tab\there'", "'raw\\n'", "'two\nlines'", "'bytes'", "NEWLINE", "END"),
            tokens("\"a\\\"b\" 'it\\'s' \"tab\\there\" r\"raw\\n\" '''two\nlines''' b\"bytes\""),
        )
    }

    @Test
    fun `a comment and a blank line are no statement`() {
        assertEquals(listOf("a", "NEWLINE", "b", "NEWLINE", "END"), tokens("# first\n\na  # trailing\n   # indented comment\n\nb"))
    }

    @Test
    fun `a new line inside brackets does not end the statement`() {
        assertEquals(listOf("f", "(", "a", ",", "b", ")", "NEWLINE", "END"), tokens("f(\n    a,\n    b\n)\n"))
    }

    @Test
    fun `the body of a def is between an indent and a dedent`() {
        assertEquals(
            listOf("def", "f", "(", ")", ":", "NEWLINE", "INDENT", "pass", "NEWLINE", "DEDENT", "x", "NEWLINE", "END"),
            tokens("def f():\n    pass\nx\n"),
        )
    }

    @Test
    fun `an unclosed string ends with its line`() {
        assertEquals(listOf("a", "=", "'open'", "NEWLINE", "b", "NEWLINE", "END"), tokens("a = \"open\nb\n"))
    }

    // ---- calls and literals ----

    @Test
    fun `reads a call with keyword arguments in any layout`() {
        val module = run(
            """
            rattle_library(name="one",deps=["//a","//b"])
            rattle_library(
                name = "two",  # the name
                deps = [
                    "//a",
                    # a comment between items
                    "//b",
                ],
                uses_core = False,
            )
            rattle_library (
              name
                =
              'three'
            )
            """,
        )
        val calls = module.named("rattle_library")
        assertEquals(listOf("one", "two", "three"), calls.map { it["name"] })
        assertEquals(listOf("//a", "//b"), calls[0]["deps"])
        assertEquals(listOf("//a", "//b"), calls[1]["deps"])
        assertEquals(false, calls[1]["uses_core"])
    }

    @Test
    fun `reads positional, star and double star arguments`() {
        val module = run(
            """
            ARGS = ["b", "c"]
            MORE = {"x": 1, "y": 2}
            f("a", *ARGS, **MORE)
            """,
        )
        val (_, arguments) = module.calls.single()
        assertEquals(listOf("a", "b", "c"), arguments.positional)
        assertEquals(mapOf("x" to 1L, "y" to 2L), arguments.named)
        assertFalse(arguments.isIncomplete)
    }

    @Test
    fun `joins strings and lists with plus and reads variables`() {
        val module = run(
            """
            PREFIX = "//compiler/"
            COMMON = [PREFIX + "base", PREFIX + "syntax"]
            rattle_library(name = "front" + "_end", deps = COMMON + ["//library/std"] + [])
            COMMON += ["//late"]
            """,
        )
        val call = module.named("rattle_library").single()
        assertEquals("front_end", call["name"])
        assertEquals(listOf("//compiler/base", "//compiler/syntax", "//library/std"), call["deps"])
        assertEquals(listOf("//compiler/base", "//compiler/syntax", "//late"), module["COMMON"])
    }

    @Test
    fun `reads tuples, dicts, indexes and slices`() {
        val module = run(
            """
            pair = ("a", 1)
            first, second = pair
            table = {"k": [1, 2, 3], "other": None}
            item = table["k"][-1]
            part = table["k"][1:]
            text = "abcdef"[1:4]
            every_other = "abcdef"[::2]
            backwards = [1, 2, 3][::-1]
            table["new"] = True
            """,
        )
        assertEquals("a", module["first"])
        assertEquals(1L, module["second"])
        assertEquals(3L, module["item"])
        assertEquals(listOf(2L, 3L), module["part"])
        assertEquals("bcd", module["text"])
        assertEquals("ace", module["every_other"])
        assertEquals(listOf(3L, 2L, 1L), module["backwards"])
        assertEquals(true, (module["table"] as Map<*, *>)["new"])
    }

    @Test
    fun `computes with operators as Starlark does`() {
        val module = run(
            """
            a = 1 << 20
            b = a // 8
            c = 7 % 3 + 2 * 3 - 1
            d = not (1 < 2 and "x" in "xyz") or 3 != 3
            e = "b" in ["a", "b"] and "c" not in ("a", "b")
            f = {"a": 1} | {"b": 2}
            g = -a
            h = "ab" * 2
            i = [1, 2] == [1, 2]
            """,
        )
        assertEquals(1048576L, module["a"])
        assertEquals(131072L, module["b"])
        assertEquals(6L, module["c"])
        assertEquals(false, module["d"])
        assertEquals(true, module["e"])
        assertEquals(mapOf("a" to 1L, "b" to 2L), module["f"])
        assertEquals(-1048576L, module["g"])
        assertEquals("abab", module["h"])
        assertEquals(true, module["i"])
    }

    @Test
    fun `formats strings`() {
        val module = run(
            """
            a = "%s_%s_test" % ("proved", "library")
            b = "-s %d" % (1 << 4)
            c = "//library/%s:%s_files" % ("std", "std")
            d = "{}/{name}/{0}".format("x", name = "y")
            e = "100%%" % ()
            f = "src/%s.rt" % "main"
            g = str(14) + str(True) + str(None)
            """,
        )
        assertEquals("proved_library_test", module["a"])
        assertEquals("-s 16", module["b"])
        assertEquals("//library/std:std_files", module["c"])
        assertEquals("x/y/x", module["d"])
        assertEquals("100%", module["e"])
        assertEquals("src/main.rt", module["f"])
        assertEquals("14TrueNone", module["g"])
    }

    @Test
    fun `calls the methods of strings, lists and dicts`() {
        val module = run(
            """
            a = "long_array.rs".split(".")[0]
            b = "panics.rt".removesuffix(".rt")
            c = ":tracer".removeprefix(":")
            d = "a.b.c".partition(".")[0]
            e = "x".startswith(("y", "x"))
            f = ",".join(["a", "b"])
            g = "a.b".replace(".", "_")
            items = [1]
            items.append(2)
            items.extend([3, 4])
            last = items.pop()
            table = {"o3": True}
            h = table.get("o3")
            i = table.get("baseline")
            j = table.get("fuel", 5)
            popped = table.pop("o3")
            k = [key + "=" + str(value) for key, value in {"a": 1, "b": 2}.items()]
            l = "  padded ".strip()
            m = "CRATE".lower() + "x".upper()
            """,
        )
        assertEquals("long_array", module["a"])
        assertEquals("panics", module["b"])
        assertEquals("tracer", module["c"])
        assertEquals("a", module["d"])
        assertEquals(true, module["e"])
        assertEquals("a,b", module["f"])
        assertEquals("a_b", module["g"])
        assertEquals(listOf(1L, 2L, 3L), module["items"])
        assertEquals(4L, module["last"])
        assertEquals(true, module["h"])
        assertSame(StarlarkNone, module["i"])
        assertEquals(5L, module["j"])
        assertEquals(true, module["popped"])
        assertEquals(emptyMap<Any, Any>(), module["table"])
        assertEquals(listOf("a=1", "b=2"), module["k"])
        assertEquals("padded", module["l"])
        assertEquals("crateX", module["m"])
    }

    @Test
    fun `calls the functions that every file has`() {
        val module = run(
            """
            a = len([1, 2, 3]) + len("ab")
            b = sorted(["b", "a", "c"])
            c = [index for index, _ in enumerate(["x", "y"])]
            d = list(range(3))
            e = [left + right for left, right in zip(["a", "b"], ["1", "2"])]
            f = dict(a = 1)
            g = any([False, True]) and all([True, True])
            h = max(1, 5, 3) + min([4, 2])
            i = type("x") == "string"
            j = int("12") + bool("")
            """,
        )
        assertEquals(5L, module["a"])
        assertEquals(listOf("a", "b", "c"), module["b"])
        assertEquals(listOf(0L, 1L), module["c"])
        assertEquals(listOf(0L, 1L, 2L), module["d"])
        assertEquals(listOf("a1", "b2"), module["e"])
        assertEquals(mapOf("a" to 1L), module["f"])
        assertEquals(true, module["g"])
        assertEquals(7L, module["h"])
        assertEquals(true, module["i"])
        assertSame(StarlarkUnknown, module["j"])
    }

    // ---- comprehensions ----

    @Test
    fun `a comprehension over tuples declares a rule for each`() {
        val module = run(
            """
            [
                program_test(
                    name = name,
                    srcs = [name + ".rt"],
                    root = name + ".rt",
                    status = status,
                    deps = deps,
                )
                for name, status, deps in [
                    ("unit", 0, []),
                    ("success", 0, ["//library/std"]),
                    ("failure", 1, ["//library/std"]),
                ]
            ]
            """,
        )
        val calls = module.named("program_test")
        assertEquals(listOf("unit", "success", "failure"), calls.map { it["name"] })
        assertEquals(listOf("unit.rt", "success.rt", "failure.rt"), calls.map { it["root"] })
        assertEquals(listOf(emptyList(), listOf("//library/std"), listOf("//library/std")), calls.map { it["deps"] })
    }

    @Test
    fun `a comprehension may have several loops and conditions`() {
        val module = run(
            """
            names = [kind + "_" + size for kind in ["plain", "hosted"] for size, bits in [("small", 14), ("large", 32)] if bits < 20 or kind == "plain"]
            nested = [[mode + "_library", mode + "_binary"] for mode, proved in [("proved", True), ("unproved", False)]]
            by_name = {name: len(name) for name in ["a", "bb"]}
            filtered = [it for it in [("a", 1), ("b", 2)] if it[1] != 2] + [("c", 3)]
            """,
        )
        assertEquals(listOf("plain_small", "plain_large", "hosted_small"), module["names"])
        assertEquals(listOf(listOf("proved_library", "proved_binary"), listOf("unproved_library", "unproved_binary")), module["nested"])
        assertEquals(mapOf("a" to 1L, "bb" to 2L), module["by_name"])
        assertEquals(listOf(StarlarkTuple(listOf("a", 1L)), StarlarkTuple(listOf("c", 3L))), module["filtered"])
    }

    @Test
    fun `the variable of a comprehension does not stay`() {
        val module = run(
            """
            x = "outer"
            ignored = [x for x in ["inner"]]
            """,
        )
        assertEquals("outer", module["x"])
    }

    // ---- what is not known ----

    @Test
    fun `what a list is joined with stays when the other part is unknown`() {
        val module = run(
            """
            deps = unknown_function("x") + ["//a"]
            more = ["//b"] + some.attribute.of(nothing)
            name = "prefix_" + unknown_function("y")
            """,
        )
        assertEquals(listOf("//a"), module["deps"])
        assertEquals(listOf("//b"), module["more"])
        assertSame(StarlarkUnknown, module["name"])
    }

    @Test
    fun `a condition that is unknown gives both lists, and runs both branches`() {
        val module = run(
            """
            flag = unknown_function()
            deps = ["//a", "//b"] if flag else ["//b", "//c"]
            name = "x" if flag else "y"
            same = "z" if flag else "z"
            if flag:
                rule(name = "then")
            else:
                rule(name = "otherwise")
            if not flag:
                rule(name = "negated")
            """,
        )
        assertEquals(listOf("//a", "//b", "//c"), module["deps"])
        assertSame(StarlarkUnknown, module["name"])
        assertEquals("z", module["same"])
        assertEquals(listOf("then", "otherwise", "negated"), module.named("rule").map { it["name"] })
    }

    @Test
    fun `a condition that is known picks one branch`() {
        val module = run(
            """
            proved = False
            axioms = ["proved_foreign"] if proved else []
            if proved:
                rule(name = "then")
            elif len(axioms) == 0:
                rule(name = "elif")
            else:
                rule(name = "otherwise")
            """,
        )
        assertEquals(emptyList<Any>(), module["axioms"])
        assertEquals(listOf("elif"), module.named("rule").map { it["name"] })
    }

    // ---- load and def ----

    @Test
    fun `load binds the names that it lists`() {
        val module = run(
            """
            load("//tests:defs.bzl", "LIMIT", "program_test", check = "theorem_test")
            check(name = "t", size = LIMIT)
            """,
        )
        assertEquals(listOf("//tests:defs.bzl" to "LIMIT", "//tests:defs.bzl" to "program_test", "//tests:defs.bzl" to "theorem_test"), module.loads)
        assertEquals(7L, module.named("theorem_test").single()["size"])
    }

    @Test
    fun `a macro runs with its defaults, its kwargs and its loops`() {
        val module = run(
            """
            def program_test(name, status = 0, optimize_too = False, **kwargs):
                rattle_binary(name = name, **({"fallback": False} | kwargs))
                kwargs.pop("fuel", None)
                programs = [name]
                if not kwargs.get("o3") and not kwargs.get("baseline"):
                    rattle_binary(name = name + ".baseline", **(kwargs | {"baseline": True}))
                    programs.append(name + ".baseline")
                if optimize_too:
                    for suffix, is_whole in [(".o3", True), (".o3_crates", False)]:
                        rattle_binary(name = name + suffix, **(kwargs | {"o3": True, "whole_program": is_whole}))
                        programs.append(name + suffix)
                for program in programs:
                    run_test(name = program + "_test", program = program, status = status)
                return programs

            made = program_test(name = "app", deps = ["//library/std"], fuel = 3, optimize_too = True)
            program_test("fast", o3 = True)
            """,
        )
        val binaries = module.named("rattle_binary")
        assertEquals(listOf("app", "app.baseline", "app.o3", "app.o3_crates", "fast"), binaries.map { it["name"] })
        assertEquals(mapOf("name" to "app", "fallback" to false, "deps" to listOf("//library/std"), "fuel" to 3L), binaries[0])
        assertEquals(mapOf("name" to "app.baseline", "deps" to listOf("//library/std"), "baseline" to true), binaries[1])
        assertEquals(false, binaries[3]["whole_program"])
        assertEquals(listOf("app_test", "app.baseline_test", "app.o3_test", "app.o3_crates_test", "fast_test"), module.named("run_test").map { it["name"] })
        assertEquals(listOf("app", "app.baseline", "app.o3", "app.o3_crates"), module["made"])
    }

    @Test
    fun `a function may be passed, nested and returned from early`() {
        val module = run(
            """
            def _with_proof(rule, name, deps = [], **kwargs):
                rule(name = name, proved = False, deps = deps, **kwargs)
                if not deps:
                    return
                rule(name = name + ".safe", deps = [dep + ".safe" for dep in deps], **kwargs)

            def provable_library(name, **kwargs):
                _with_proof(rattle_library, name, **kwargs)

            provable_library("leaf")
            provable_library(name = "above", deps = ["//compiler/leaf"], threads = 2)
            double = lambda x: x * 2
            four = double(2)
            """,
        )
        val libraries = module.named("rattle_library")
        assertEquals(listOf("leaf", "above", "above.safe"), libraries.map { it["name"] })
        assertEquals(listOf("//compiler/leaf.safe"), libraries[2]["deps"])
        assertEquals(2L, libraries[2]["threads"])
        assertEquals(4L, module["four"])
    }

    @Test
    fun `a default that a call changes is fresh for the next call`() {
        val module = run(
            """
            def collect(item, into = []):
                into.append(item)
                return into

            first = collect("a")
            second = collect("b")
            """,
        )
        assertEquals(listOf("a"), module["first"])
        assertEquals(listOf("b"), module["second"])
    }

    // ---- what cannot be read ----

    @Test
    fun `a statement that cannot be read is left out and the others stay`() {
        val file = StarlarkParser.parse(
            """
            rattle_library(name = "before")
            this is ? not Starlark at all
            x = = 3
            def broken(:
                rattle_library(name = "inside")
            rattle_library(name = "after")
            """.trimIndent(),
        )
        assertTrue(file.errors.isNotEmpty())
        val module = Recorder().also { StarlarkInterpreter().run(file, it) }
        assertEquals(listOf("before", "after"), module.named("rattle_library").map { it["name"] })
    }

    @Test
    fun `an argument that cannot be read does not take the others with it`() {
        val module = run(
            """
            rattle_library(
                name = "kept",
                deps = [oops oops],
                root = "lib.rt",
            )
            """,
        )
        val call = module.named("rattle_library").single()
        assertEquals("kept", call["name"])
        assertEquals("lib.rt", call["root"])
        assertNull(call["deps"])
    }

    @Test
    fun `a rule that is still being typed does not hide the next one`() {
        val module = run(
            """
            rattle_library(
                name = "typing",
                deps = [
                    "//a",
            rattle_binary(
                name = "next",
            )
            """,
        )
        val typing = module.named("rattle_library").single()
        assertEquals("typing", typing["name"])
        assertEquals(listOf("//a"), typing["deps"])
        assertEquals("next", module.named("rattle_binary").single()["name"])
    }

    @Test
    fun `no text makes the reader fail`() {
        val sample = """
            load("//bazel:rules.bzl", "rattle_library")
            DEPS = ["//a"] + select({":x": ["//b"], "//conditions:default": []})
            [rattle_library(name = n, deps = DEPS, tags = ["%s" % n]) for n in ("a", "b") if n != "c"]
            def f(a, *args, b = 1, **kwargs):
                for i in range(3):
                    if i: continue
                    else: break
                return {k: v for k, v in kwargs.items()}
            x = f(1, 2, 3)[::-1] if DEPS else (lambda: 5)()
        """.trimIndent()
        // every prefix, and every text with one character taken out: none may throw, and none may run long
        for (end in 0..sample.length) run(sample.substring(0, end))
        for (at in sample.indices) run(sample.removeRange(at, at + 1))
        for (garbage in listOf("(((((", ")))))", "[" .repeat(500), "\"", "'''", "\\", "a = 1 +", "def", "def f(", "for x in", "x = [y for", "{:}", "..", "\u0000\u0001")) {
            run(garbage)
        }
    }

    @Test
    fun `a loop that would not end is cut off`() {
        val module = Recorder()
        val file = StarlarkParser.parse(
            """
            rule(name = "before")
            big = [x for x in range(1000000) for y in range(1000000)]
            rule(name = "after")
            """.trimIndent(),
        )
        val finished = StarlarkInterpreter(steps = 100_000).run(file, module)
        assertFalse(finished)
        assertEquals(listOf("before"), module.named("rule").map { it["name"] })
    }

    @Test
    fun `a function that calls itself gives up instead of overflowing`() {
        val module = run(
            """
            def forever(n):
                return forever(n + 1)

            result = forever(0)
            rule(name = "after")
            """,
        )
        assertSame(StarlarkUnknown, module["result"])
        assertEquals(listOf("after"), module.named("rule").map { it["name"] })
    }

    @Test
    fun `sizes that no BUILD file means are refused`() {
        val module = run(
            """
            a = "x" * 100000000000
            b = [1] * 100000000000
            c = range(100000000000)
            ok = len("x" * 10)
            """,
        )
        assertSame(StarlarkUnknown, module["a"])
        assertSame(StarlarkUnknown, module["b"])
        assertSame(StarlarkUnknown, module["c"])
        assertEquals(10L, module["ok"])
    }
}
