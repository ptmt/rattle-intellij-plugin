package com.anthropic.rattle.ide.rattle.macros

/** Where a call stands, which is what its expansion has to be (`Nonterminal` of a `Call` in the compiler). */
enum class ExpansionPosition {
    /** Among the items of a module, an impl or a trait. A derive writes items too. */
    ITEMS,
    /** Among the statements of a block. */
    STATEMENTS,
    /** One `;` at the end of the expansion counts for nothing here. */
    EXPRESSION,
    PATTERN,
    TYPE,
}

/**
 * What a build chooses, as far as macros can see it (`Configuration` in `expand/src/conditions.rt`). The
 * defaults suit an IDE, which wants to see the tests: `cfg!(test)` holds.
 */
class MacroConfiguration(
    /** Whether `test` holds. */
    val tests: Boolean = true,
    /** Each value for which `feature = ".."` holds. */
    val features: Set<String> = emptySet(),
    val debugAssertions: Boolean = true,
    /**
     * Whether a condition may be anything, as in a `.rs` file. In a `.rt` file the only condition is
     * `test`, and any other is [ExpansionError.OTHER_CONDITION].
     */
    val allowsAnyCondition: Boolean = true,
    /** What `env!` and `option_env!` find. */
    val environment: Map<String, String> = emptyMap(),
    /** The tests of the dependencies, which `with_tests!` and `with_io_tests!` list for the harness. */
    val testsBelow: List<TestBelow> = emptyList(),
) {
    /** A dependency's test, which the harness calls as `krate::name`. */
    class TestBelow(val id: Long, val crate: String, val name: String, val hasIo: Boolean)

    /** A file that can have antt always has debug assertions. */
    internal val hasDebugAssertions: Boolean get() = debugAssertions || !allowsAnyCondition

    companion object {
        val DEFAULT: MacroConfiguration = MacroConfiguration()
    }
}

/**
 * What only the IDE knows. Each default is safe: a question with no answer makes the macro that asks fail
 * with the compiler's error for it, and nothing else.
 */
interface ExpansionHooks {
    /** The path of the call's file, for `file!()`. */
    fun file(): String? = null

    /** The line and the column of the call in the source that led to this one, from 1, for `line!()` and `column!()`. */
    fun line(): Int? = null

    fun column(): Int? = null

    /** The crate's name and then each module's, with `::` between them, for `module_path!()`. */
    fun modulePath(): String? = null

    /** The text of a file, by its path from the folder of the call's file, for `include_str!(..)`. */
    fun includeStr(path: String): String? = null

    /**
     * The macro that a path such as `concat` or `$crate::name` means where the call stands. Only `concat!`
     * and the macros that format ask, for an argument that is a call and has to give a literal: the compiler
     * expands those at once (`splice/eager.rt`). A `$crate` comes as [ExpansionContext.crateReplacement].
     */
    fun resolveMacro(path: String): MacroDefinition? = null

    companion object {
        val NONE: ExpansionHooks = object : ExpansionHooks {}
    }
}

/**
 * The compiler's limits (`compiler/limits/src/lib.rt`). [maxSteps] counts the steps of matching and the
 * tokens that are written, for one call here and for all the calls of an item there. [maxDepth] is how deeply
 * calls may nest in [MacroExpander.expandFully], and [maxExpandedLength] how many characters all the calls of
 * one such expansion may write: the compiler has a limit for a whole crate in its place. The engine itself
 * expands one call.
 */
class ExpansionLimits(val maxSteps: Long = 1L shl 22, val maxDepth: Int = 128, val maxExpandedLength: Long = 1L shl 24) {
    companion object {
        val DEFAULT: ExpansionLimits = ExpansionLimits()
    }
}

/** What a call's expansion depends on besides the macro and the arguments. It never changes. */
class ExpansionContext(
    /**
     * The text that a `$crate` of the rules becomes. It has to name the root of the crate that defines the
     * macro from where the call stands, such as `crate` or `::std`. Its tokens are from no source, so the
     * caller can also write a name here that nothing else has, and resolve that itself.
     */
    val crateReplacement: String = "crate",
    val position: ExpansionPosition = ExpansionPosition.ITEMS,
    val configuration: MacroConfiguration = MacroConfiguration.DEFAULT,
    val hooks: ExpansionHooks = ExpansionHooks.NONE,
    val limits: ExpansionLimits = ExpansionLimits.DEFAULT,
    /**
     * Whether a built-in macro that the compiler would refuse still expands, to code of the right type: a
     * macro that formats with a wrong format string then only evaluates its arguments, and `line!()`,
     * `file!()`, `include_str!(..)` and `env!(..)` with no answer from [hooks] or [configuration] give `0u32`
     * or `""`. The error is then [ExpansionResult.Expanded.recovered]. An IDE wants this while a call is being
     * typed.
     */
    val recovers: Boolean = true,
) {
    fun with(
        crateReplacement: String = this.crateReplacement,
        position: ExpansionPosition = this.position,
        hooks: ExpansionHooks = this.hooks,
    ): ExpansionContext = ExpansionContext(crateReplacement, position, configuration, hooks, limits, recovers)

    companion object {
        val DEFAULT: ExpansionContext = ExpansionContext()
    }
}

sealed class ExpansionResult {
    /**
     * [text] is what the call stands for, for the plugin's parser. It is not what a macro that is called in
     * it takes: such a call needs [fragments] with its arguments, as [MacroExpander.expandFully] passes them.
     */
    class Expanded internal constructor(
        val text: String,
        /** Where each part of [text] was written. */
        val rangeMap: ExpansionRangeMap,
        /** The parts of [text] that are one token tree each, since a variable such as `$x:expr` stood there. */
        val fragments: FragmentRanges,
        /** The rule that matched, or `null` where no rule is tried, as for `concat!`. */
        val rule: MacroRule?,
        /** The error that the compiler reports for this call, if the expansion stands in for one. See [ExpansionContext.recovers]. */
        val recovered: ExpansionError?,
    ) : ExpansionResult() {
        internal fun with(rule: MacroRule?, recovered: ExpansionError?): Expanded =
            Expanded(text, rangeMap, fragments, rule, recovered)

        override fun toString(): String = text
    }

    class Failed internal constructor(
        val error: ExpansionError,
        /**
         * Where in the arguments the error is, or -1 if that isn't known. For
         * [ExpansionError.NO_RULE_MATCHES] it is the token at which the rule that got furthest gave up. For
         * [ExpansionError.MISMATCHED_REPETITION] it is -1: [definitionOffset] has the place.
         */
        val callOffset: Int,
        /** Where in the macro's rules the error is, or -1. */
        val definitionOffset: Int = -1,
    ) : ExpansionResult() {
        override fun toString(): String = "$error at $callOffset: ${error.message}"
    }
}
