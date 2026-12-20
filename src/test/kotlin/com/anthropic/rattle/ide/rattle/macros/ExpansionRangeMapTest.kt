package com.anthropic.rattle.ide.rattle.macros

import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.define
import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.expanded
import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.m
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Where each part of an expansion was written, in both directions. */
class ExpansionRangeMapTest {
    /** Each name of the expansion with the text that it maps to, as `name<-source:text`. */
    private fun origins(result: ExpansionResult.Expanded, arguments: String, rules: String, vararg names: String): List<String> {
        val found = ArrayList<String>()
        for (name in names) {
            var from = 0
            while (true) {
                val at = result.text.indexOf(name, from)
                if (at < 0) break
                from = at + name.length
                val origin = result.rangeMap.mapExpansionRangeToSource(at, at + name.length)
                val text = when {
                    origin == null -> "made"
                    origin.isInCall -> "call:" + arguments.substring(origin.offset, origin.offset + name.length) + "@" + origin.offset
                    else -> "rules:" + rules.substring(origin.offset, origin.offset + name.length) + "@" + origin.offset
                }
                found.add("$name<-$text")
            }
        }
        return found
    }

    @Test
    fun `a token maps to the call or to the rules`() {
        val rules = "{ (§name:ident, §value:expr) => { let §name = helper(§value) + §value; } }".m
        val arguments = "total, a.b + c"
        val result = expanded(rules, arguments)
        assertEquals("let total = helper(a.b + c) + (a.b + c);", result.text)
        assertEquals(
            listOf(
                "total<-call:total@0", "helper<-rules:helper@${rules.indexOf("helper")}", "a.b + c<-call:a.b + c@7",
                "a.b + c<-call:a.b + c@7", "let<-rules:let@${rules.indexOf("let")}",
            ),
            origins(result, arguments, rules, "total", "helper", "a.b + c", "let"),
        )
        // The parentheses and the spaces are the engine's.
        assertNull(result.rangeMap.mapExpansionOffsetToSource(result.text.lastIndexOf("(a.b")))
        assertNull(result.rangeMap.mapExpansionOffsetToSource(result.text.indexOf(" total")))
        assertEquals(rules, result.rangeMap.definition(ExpansionRangeMap.DEFINITION)!!.text.toString())
        assertEquals(1, result.rangeMap.definitionCount)
    }

    @Test
    fun `an offset of the call maps to every place that it was copied to`() {
        val rules = "{ (§x:ident) => { §x + §x * other.§x } }"
        val result = expanded(rules, "  value ")
        assertEquals("value + value * other.value", result.text)
        assertArrayEquals(intArrayOf(0, 8, 22), result.rangeMap.mapCallOffsetToExpansion(2))
        assertArrayEquals(intArrayOf(4, 12, 26), result.rangeMap.mapCallOffsetToExpansion(6))
        // Past the name, and in the spaces around it, nothing was copied.
        assertArrayEquals(intArrayOf(), result.rangeMap.mapCallOffsetToExpansion(7))
        assertArrayEquals(intArrayOf(), result.rangeMap.mapCallOffsetToExpansion(0))
        // The caret after a name maps as the name's end does.
        assertEquals(MappedOffset(ExpansionRangeMap.CALL, 7), result.rangeMap.mapExpansionRangeToSource(5, 5))
        assertEquals("call@7", result.rangeMap.mapExpansionRangeToSource(5, 5).toString())
    }

    @Test
    fun `a variable that the body drops maps nowhere`() {
        val result = expanded("{ (§a:ident §b:ident) => { §b } }", "x y")
        assertArrayEquals(intArrayOf(), result.rangeMap.mapCallOffsetToExpansion(0))
        assertArrayEquals(intArrayOf(0), result.rangeMap.mapCallOffsetToExpansion(2))
    }

    @Test
    fun `a token of the rules maps to each time that it was written`() {
        val rules = "{ (§(§x:ident)*) => { §(field.§x;)* } }".m
        val result = expanded(rules, "a b c")
        val field = rules.indexOf("field")
        assertEquals(3, result.rangeMap.mapSourceOffsetToExpansion(ExpansionRangeMap.DEFINITION, field).size)
        for (offset in result.rangeMap.mapSourceOffsetToExpansion(ExpansionRangeMap.DEFINITION, field)) {
            assertTrue(result.text.startsWith("field", offset))
        }
    }

    @Test
    fun `tokens that are spaced alike share an entry`() {
        val result = expanded("{ (§e:expr) => { f(§e) } }", "a + b * c.d(e, f)")
        // `f(`, the expression, and `)`.
        assertEquals(3, result.rangeMap.size)
        assertEquals("a + b * c.d(e, f)".length, result.rangeMap.length(1))
        // Arguments that are spaced otherwise than the expansion take more.
        val spread = expanded("{ (§e:expr) => { f(§e) } }", "a  +\n b")
        assertEquals("f(a + b)", spread.text)
        assertEquals(5, spread.rangeMap.size)
        assertArrayEquals(intArrayOf(6), spread.rangeMap.mapCallOffsetToExpansion(6))
    }

    @Test
    fun `a part of a split token maps to that part`() {
        val result = expanded("{ (§n:ident<§t:ty>) => { type §n = §t; } }", "A<Vec<u8>>")
        assertEquals("type A = Vec<u8>;", result.text)
        val closing = result.text.indexOf(">")
        assertEquals(MappedOffset(ExpansionRangeMap.CALL, 8), result.rangeMap.mapExpansionOffsetToSource(closing))
        assertArrayEquals(intArrayOf(closing), result.rangeMap.mapCallOffsetToExpansion(8))
        assertArrayEquals(intArrayOf(), result.rangeMap.mapCallOffsetToExpansion(9))
    }

    @Test
    fun `offsets count in the arguments as they were given, whatever was rewritten`() {
        val arguments = "/// A doc.\nstruct Name;"
        val result = expanded("{ (§(#[§m:meta])* struct §n:ident;) => { §(#[§m])* struct §n {} } }", arguments)
        assertEquals("#[doc = r\" A doc.\"] struct Name {}", result.text)
        val name = result.text.indexOf("Name")
        assertEquals(MappedOffset(ExpansionRangeMap.CALL, arguments.indexOf("Name")), result.rangeMap.mapExpansionOffsetToSource(name))
        // The attribute is made of the comment, and is no copy of it.
        assertNull(result.rangeMap.mapExpansionOffsetToSource(result.text.indexOf("doc")))
        val failed = MacroTestSupport.failure("{ (§(#[§m:meta])* struct §n:ident;) => {} }", "/// A doc.\nstruct Name: x")
        assertEquals(arguments.indexOf("Name") + 4, failed.callOffset)
    }

    @Test
    fun `a nested expansion maps through the outer one`() {
        val outerRules = "{ (§a:expr) => { inner!(§a, extra) } }".m
        val innerRules = "{ (§x:expr, §y:ident) => { §x.method(§y, local) } }".m
        val outer = MacroTestSupport.expander.expand(define(outerRules), "value.field") as ExpansionResult.Expanded
        assertEquals("inner!(value.field, extra)", outer.text)
        val site = MacroCalls.find(outer.text).single()
        val inner = MacroTestSupport.expander.expand(
            define(innerRules), outer.text.subSequence(site.argumentsStart, site.argumentsEnd),
            argumentFragments = outer.fragments.slice(site.argumentsStart, site.argumentsEnd),
        ) as ExpansionResult.Expanded
        assertEquals("value.field.method(extra, local)", inner.text)

        val composed = inner.rangeMap.compose(outer.rangeMap, site.argumentsStart)
        assertEquals(2, composed.definitionCount)
        assertEquals(outerRules, composed.definition(1)!!.text.toString())
        assertEquals(innerRules, composed.definition(2)!!.text.toString())
        // `value` is the caller's, `extra` the outer macro's, and `local` the inner macro's.
        assertEquals(MappedOffset(ExpansionRangeMap.CALL, 0), composed.mapExpansionOffsetToSource(0))
        assertEquals(MappedOffset(1, outerRules.indexOf("extra")), composed.mapExpansionOffsetToSource(inner.text.indexOf("extra")))
        assertEquals(MappedOffset(2, innerRules.indexOf("local")), composed.mapExpansionOffsetToSource(inner.text.indexOf("local")))
        assertEquals(MappedOffset(2, innerRules.indexOf("method")), composed.mapExpansionOffsetToSource(inner.text.indexOf("method")))
        assertArrayEquals(intArrayOf(6), composed.mapCallOffsetToExpansion(6))

        // The same, with the expansion put in the call's place.
        val spliced = MacroExpansions.splice(outer, site.pathStart, site.end, site.argumentsStart, inner, inParentheses = true)
        assertEquals("(value.field.method(extra, local))", spliced.text)
        assertEquals(MappedOffset(ExpansionRangeMap.CALL, 6), spliced.rangeMap.mapExpansionOffsetToSource(7))
        assertEquals(MappedOffset(2, innerRules.indexOf("local")), spliced.rangeMap.mapExpansionOffsetToSource(spliced.text.indexOf("local")))
        assertArrayEquals(intArrayOf(1), spliced.rangeMap.mapCallOffsetToExpansion(0))
    }

    @Test
    fun `splicing keeps what stands around the calls`() {
        val rules = "{ (§a:ident, §b:ident) => { before(§a); one!(§a); between; two!(§b) + after(§b) } }".m
        val outer = expanded(rules, "x, y")
        val sites = MacroCalls.find(outer.text)
        assertEquals(listOf("one", "two"), sites.map { it.path })
        val pair = define("{ (§v:ident) => { [§v, §v] } }")
        val replacements = sites.map { site ->
            val inner = MacroTestSupport.expander.expand(
                pair, outer.text.subSequence(site.argumentsStart, site.argumentsEnd),
            ) as ExpansionResult.Expanded
            MacroExpansions.Replacement(site.pathStart, site.end, site.argumentsStart, inner, false)
        }
        val spliced = MacroExpansions.spliceAll(outer, replacements)
        assertEquals("before(x);\n[x, x];\nbetween;\n[y, y] + after(y)", spliced.text)
        // The caller's `x` is at three places now, and `y` too.
        assertEquals(3, spliced.rangeMap.mapCallOffsetToExpansion(0).size)
        assertEquals(3, spliced.rangeMap.mapCallOffsetToExpansion(3).size)
        for (offset in spliced.rangeMap.mapCallOffsetToExpansion(3)) assertEquals('y', spliced.text[offset])
        val between = spliced.text.indexOf("between")
        assertEquals(MappedOffset(1, rules.indexOf("between")), spliced.rangeMap.mapExpansionOffsetToSource(between))
        val after = spliced.text.indexOf("after")
        assertEquals(MappedOffset(1, rules.indexOf("after")), spliced.rangeMap.mapExpansionOffsetToSource(after))
        // Both inner expansions are of one macro, which is there once.
        assertEquals(2, spliced.rangeMap.definitionCount)
    }

    @Test
    fun `fragments say what stays one token tree`() {
        val result = expanded("{ (§a:expr, §t:ty, §i:ident, §x:tt) => { call!(§a + 1, §t, §i, §x) } }", "p * q, Vec<u8>, name, +")
        assertEquals("call!((p * q) + 1, Vec<u8>, name, +)", result.text)
        assertEquals("expr@6..13, ty@19..26", result.fragments.toString())
        assertEquals("(p * q)", result.text.substring(6, 13))
        assertEquals("Vec<u8>", result.text.substring(19, 26))
    }
}
