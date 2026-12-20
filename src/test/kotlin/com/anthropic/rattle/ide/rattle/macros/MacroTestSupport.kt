package com.anthropic.rattle.ide.rattle.macros

import org.junit.Assert.assertEquals
import org.junit.Assert.fail

/**
 * What the tests of the engine share. They need no IDE: the engine reads text and writes text.
 *
 * A macro's rules are full of `$`, which Kotlin's strings take for their own. So the tests write `§` for
 * it, and every text that goes into the engine passes through [m].
 */
internal object MacroTestSupport {
    val expander = MacroExpander()

    /** The text with a `$` for each `§`. */
    val String.m: String get() = replace('§', '$')

    fun define(rules: String, helpers: List<String> = emptyList()): MacroDefinition =
        when (val result = MacroDefinition.parse(rules.m, helpers)) {
            is MacroDefinition.ParseResult.Parsed -> result.definition
            is MacroDefinition.ParseResult.Malformed ->
                throw AssertionError("rules don't parse: ${result.error} at ${result.offset} in $rules")
        }

    fun malformed(rules: String): ExpansionError = when (val result = MacroDefinition.parse(rules.m)) {
        is MacroDefinition.ParseResult.Parsed -> throw AssertionError("rules parse: $rules")
        is MacroDefinition.ParseResult.Malformed -> result.error
    }

    fun expand(
        rules: String,
        arguments: String,
        context: ExpansionContext = ExpansionContext.DEFAULT,
    ): ExpansionResult = expander.expand(define(rules), arguments.m, context)

    fun expanded(
        rules: String,
        arguments: String,
        context: ExpansionContext = ExpansionContext.DEFAULT,
    ): ExpansionResult.Expanded = when (val result = expand(rules, arguments, context)) {
        is ExpansionResult.Expanded -> result
        is ExpansionResult.Failed -> throw AssertionError("$result\n  rules: $rules\n  arguments: $arguments")
    }

    fun text(rules: String, arguments: String, context: ExpansionContext = ExpansionContext.DEFAULT): String =
        expanded(rules, arguments, context).text

    fun failure(rules: String, arguments: String, context: ExpansionContext = ExpansionContext.DEFAULT): ExpansionResult.Failed =
        when (val result = expand(rules, arguments, context)) {
            is ExpansionResult.Expanded -> throw AssertionError("expands to: ${result.text}")
            is ExpansionResult.Failed -> result
        }

    /** The tokens of a text with one space between them, so that two texts compare whatever their spaces are. */
    fun spaced(text: String): String {
        val tokens = MacroLexer.lex(text, findAntt = true)
        return (0 until tokens.size).joinToString(" ") { tokens.spelling(it) }
    }

    /** Whether the call expands to these tokens, however they are spaced. */
    fun assertExpands(expected: String, rules: String, arguments: String, context: ExpansionContext = ExpansionContext.DEFAULT) {
        assertEquals(spaced(expected.m), spaced(text(rules, arguments, context)))
    }

    fun assertSameTokens(expected: String, actual: String) {
        assertEquals(spaced(expected.m), spaced(actual))
    }

    fun assertFails(expected: ExpansionError, rules: String, arguments: String, context: ExpansionContext = ExpansionContext.DEFAULT) {
        when (val result = expand(rules, arguments, context)) {
            is ExpansionResult.Expanded -> fail("expected $expected, but it expands to: ${result.text}")
            is ExpansionResult.Failed -> assertEquals(expected, result.error)
        }
    }

    /**
     * Expands `name!(arguments)` and every call in what it writes. `macros` has the rules of each name, and
     * the library's macros are there too.
     */
    fun expandAll(
        macros: Map<String, String>,
        name: String,
        arguments: String,
        context: ExpansionContext = ExpansionContext.DEFAULT,
        failures: MutableList<String>? = null,
    ): ExpansionResult {
        val definitions = macros.mapValues { define(it.value) }
        val library = if (name in definitions) null else Library.find(name)!!
        val first = definitions[name] ?: library!!.definition
        return expander.expandFully(
            first, arguments.m, if (library == null) context else context.with(crateReplacement = library.crateReplacement!!),
            onFailure = { path, failure -> failures?.add("$path: ${failure.error}") },
        ) { path ->
            val last = path.substringAfterLast("::")
            definitions[last]?.let { ResolvedMacro(it) } ?: Library.find(last)
        }
    }

    fun textOfAll(macros: Map<String, String>, name: String, arguments: String): String {
        val failures = ArrayList<String>()
        return when (val result = expandAll(macros, name, arguments, failures = failures)) {
            is ExpansionResult.Expanded -> {
                if (failures.isNotEmpty()) throw AssertionError("calls failed: $failures in ${result.text}")
                result.text
            }
            is ExpansionResult.Failed -> throw AssertionError("$result\n  macro: $name\n  arguments: $arguments")
        }
    }

    /** The library's own macros, from copies of its files. `std` hides `core`, as its prelude does. */
    object Library {
        private val std = read("std_macros.rt")
        private val core = read("core_macros.rt")

        fun std(name: String): MacroDefinition = std.getValue(name)

        fun core(name: String): MacroDefinition = core.getValue(name)

        /** The macro that a name means in a crate that has `std`. A `$crate` of its rules is its own crate. */
        fun find(name: String): ResolvedMacro? =
            std[name]?.let { ResolvedMacro(it, "::std") } ?: core[name]?.let { ResolvedMacro(it, "::core") }

        private fun read(file: String): Map<String, MacroDefinition> {
            val text = MacroTestSupport::class.java.getResource("/macros/$file")!!.readText()
            val found = HashMap<String, MacroDefinition>()
            for (site in MacroCalls.find(text)) {
                val name = site.definedName ?: continue
                val result = MacroDefinition.parse(text.subSequence(site.rulesStart, site.end))
                found[name] = (result as MacroDefinition.ParseResult.Parsed).definition
            }
            return found
        }
    }
}
