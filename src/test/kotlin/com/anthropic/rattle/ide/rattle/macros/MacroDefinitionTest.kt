package com.anthropic.rattle.ide.rattle.macros

import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.define
import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.m
import com.anthropic.rattle.ide.rattle.macros.MacroTestSupport.malformed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MacroDefinitionTest {
    @Test
    fun `rules are read with any brackets`() {
        for (rules in listOf(
            "{ (§a:expr) => { §a }; [§b:ty] => ( §b ); {} => [] }",
            "( (§a:expr) => { §a }; [§b:ty] => ( §b ); {} => []; );",
            "[ (§a:expr) => { §a }; [§b:ty] => ( §b ); {} => []; ]",
            "(§a:expr) => { §a }; [§b:ty] => ( §b ); {} => []",
        )) {
            val definition = define(rules)
            assertEquals(rules, 3, definition.rules.size)
            assertEquals(listOf("a"), definition.rules[0].variables.map { it.name })
            assertEquals(FragmentKind.TY, definition.rules[1].variables[0].kind)
            assertTrue(definition.rules[2].variables.isEmpty())
            assertTrue(definition.hasCallRules)
            assertFalse(definition.hasDeriveRules)
            assertNull(definition.builtinName)
        }
    }

    @Test
    fun `a rule says where its matcher and its body are`() {
        val text = "{ (§a:expr) => { §a + 1 }; }".m
        val rule = define(text).rules[0]
        assertEquals("(\$a:expr)", text.substring(rule.matcherRange.first, rule.matcherRange.last + 1))
        assertEquals("{ \$a + 1 }", text.substring(rule.bodyRange.first, rule.bodyRange.last + 1))
    }

    @Test
    fun `a macro with no rules matches nothing`() {
        assertTrue(define("{}").rules.isEmpty())
        MacroTestSupport.assertFails(ExpansionError.NO_RULE_MATCHES, "{}", "")
    }

    @Test
    fun `every fragment has its name`() {
        val rules = "{ (§a:block §b:expr §c:ident §d:item §e:lifetime §f:literal §g:meta §h:pat §i:pat_param §j:path §k:stmt §l:tt §m:ty §n:vis) => {} }"
        assertEquals(FragmentKind.entries.toList(), define(rules).rules[0].variables.map { it.kind })
        assertEquals(ExpansionError.MALFORMED_RULES, malformed("{ (§a:expr_2021) => {} }"))
        assertEquals(ExpansionError.MALFORMED_RULES, malformed("{ (§a:pat_param_2) => {} }"))
    }

    @Test
    fun `derive rules and built-in bodies are told apart`() {
        val definition = define("{ derive() (§item:item) => { builtin # derive_debug §crate::fmt }; (§x:tt) => { §x } }")
        assertTrue(definition.hasDeriveRules)
        assertTrue(definition.hasCallRules)
        assertTrue(definition.rules[0].isDerive)
        assertFalse(definition.rules[1].isDerive)
        assertEquals("derive_debug", definition.builtinName)
        assertEquals("derive_debug", definition.rules[0].builtinName)
        assertNull(definition.rules[1].builtinName)
        assertTrue(definition.isBuiltin)
        // `derive` alone is a name that the matcher takes.
        assertFalse(define("{ (derive) => {} }").hasDeriveRules)
    }

    @Test
    fun `a variable knows how deeply it repeats`() {
        val rule = define("{ (§a:ident §(§b:ident §(§c:ident),*);* §(§d:ident)?) => {} }").rules[0]
        assertEquals(listOf("a" to 0, "b" to 1, "c" to 2, "d" to 1), rule.variables.map { it.name to it.depth })
    }

    @Test
    fun `a variable may be named by a keyword`() {
        val rule = define("{ (§struct:ident, §type:ty, §self:expr) => { §struct §type §self } }").rules[0]
        assertEquals(listOf("struct", "type", "self"), rule.variables.map { it.name })
    }

    @Test
    fun `malformed rules are an error and no crash`() {
        for (rules in listOf(
            "{ (§a:expr) { §a } }",
            "{ (§a:expr) => §a }",
            "{ (§a:expr) => { §a } (§b:expr) => { §b } }",
            "{ a => {} }",
            "{ (§a:expr §a:expr) => {} }",
            "{ (§a) => {} }",
            "{ (§a:) => {} }",
            "{ (§(§a:expr)) => {} }",
            "{ (§(§a:expr),) => {} }",
            "{ (§(§a:expr)[]*) => {} }",
            "{ (§§) => {} }",
            "{ derive (§a:item) => {} }",
            "{ () => {}; ; }",
        )) {
            assertEquals(rules, ExpansionError.MALFORMED_RULES, malformed(rules))
        }
        assertEquals(ExpansionError.UNBALANCED_BRACKETS, malformed("{ (§a:expr => {} }"))
        assertEquals(ExpansionError.UNBALANCED_BRACKETS, malformed("{ () => { ] } }"))
    }

    @Test
    fun `a dollar at the end of a matcher is a token`() {
        val definition = define("{ (a §) => { 1 }; (§crate) => { 2 } }")
        assertEquals(2, definition.rules.size)
        MacroTestSupport.assertExpands("1", "{ (a §) => { 1 } }", "a §")
    }

    @Test
    fun `a bar after a pattern makes the macro an older one`() {
        // Such a macro was written before or-patterns, so its `pat` stops at a `|`.
        val older = "{ (§(§p:pat)|+ => §e:expr) => { match 0 { §(§p)|+ => §e } } }"
        MacroTestSupport.assertExpands("match 0 { 1 | 2 => true }", older, "1 | 2 => true")
        // A `|` that only starts the next iteration doesn't count.
        val newer = "{ (§(§p:pat),+ => §e:expr) => { match 0 { §(§p)|+ => §e } } }"
        MacroTestSupport.assertExpands("match 0 { 1 | 2 | 3 => true }", newer, "1 | 2, 3 => true")
    }

    @Test
    fun `helper attributes are kept with the rules`() {
        val definition = define("{ derive() (§item:item) => {} }", listOf("error", "from"))
        assertEquals(setOf("error", "from"), definition.helperAttributes)
    }
}
