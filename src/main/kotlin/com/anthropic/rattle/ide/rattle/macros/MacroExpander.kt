package com.anthropic.rattle.ide.rattle.macros

import com.anthropic.rattle.ide.rattle.macros.MacroTokenKind as K

/**
 * Expands one call of a `macro_rules!` macro to text, as `compiler/syntax/expand` does to tokens.
 *
 * It holds nothing between calls but the [FragmentParser], so one instance serves every thread. It reads no
 * PSI and no files: the caller finds the macro that a name means, gives its rules as a [MacroDefinition] and
 * the call's arguments as text, and parses the text that comes back.
 *
 * The engine expands one call. A call in the expansion is the caller's to expand, with the part of
 * [ExpansionResult.Expanded.fragments] that lies in its arguments, and to splice in with [MacroExpansions].
 * [expandFully] does that for a caller that has no parser of its own, such as a test.
 */
class MacroExpander(private val fragmentParser: FragmentParser = ReferenceFragmentParser()) {
    /**
     * What `name!(arguments)` stands for. [argumentsText] is what the call has between its brackets.
     *
     * The first rule that isn't a `derive()` rule and matches is written out. A rule whose body is
     * `builtin # NAME ..` is written by the engine itself, and for a few names the macro's own rules aren't
     * tried at all, as in the compiler: `concat`, `line`, `column`, `file`, `module_path` and `include_str`.
     *
     * [argumentFragments] is for a call that a macro wrote: the fragments of the expansion that lie in the
     * arguments, counted from their start. With them an `$x:expr` that the outer macro passed on is one token
     * tree, as the compiler has it. Without them it is whatever its tokens are.
     */
    fun expand(
        definition: MacroDefinition,
        argumentsText: CharSequence,
        context: ExpansionContext = ExpansionContext.DEFAULT,
        argumentFragments: FragmentRanges = FragmentRanges.EMPTY,
    ): ExpansionResult = expand(definition, argumentsText, context, argumentFragments, Fuel(context.limits.maxSteps))

    /** The same, with the steps that are left of those that several calls share. */
    internal fun expand(
        definition: MacroDefinition,
        argumentsText: CharSequence,
        context: ExpansionContext,
        argumentFragments: FragmentRanges,
        fuel: Fuel,
    ): ExpansionResult = run(context) {
        // A doc comment in a macro's own expansion is no token, so only a call in the source has any.
        val rewritten = if (argumentFragments.isEmpty()) DocComments.toAttributes(argumentsText) else null
        val arguments = Arguments.read(argumentsText, rewritten, argumentFragments)
        MacroCall(this, definition, context, arguments, fuel, 0).expand()
    }

    /**
     * What the derive macro adds next to a type. [itemText] is the `struct` or the `enum` with its attributes.
     * The macro's `derive()` rules see it as the compiler shows it (`expand/src/derive.rt`): without its
     * `#[derive(..)]`, without its ghost fields, without the attributes that mean nothing to a build, such as
     * `#[allow(..)]`, and with each doc comment inside it as `#[doc = r".."]`, unless the macro is built in.
     * A `#[cfg(..)]` is left out too and what it stands on is kept, whatever the condition: the IDE shows
     * every configuration at once.
     */
    fun expandDerive(
        definition: MacroDefinition,
        itemText: CharSequence,
        context: ExpansionContext = ExpansionContext.DEFAULT,
    ): ExpansionResult = run(context.with(position = ExpansionPosition.ITEMS)) {
        val input = DeriveInput.of(itemText, keepsDocs = !definition.isBuiltin)
        val arguments = Arguments.read(itemText, input, FragmentRanges.EMPTY)
        val call = MacroCall(this, definition, context, arguments, Fuel(context.limits.maxSteps), 0)
        call.guarded { call.apply(isDerive = true) }
    }

    /**
     * Expands a call and then every call in what it writes, up to [ExpansionLimits.maxDepth] deep and up to
     * [ExpansionLimits.maxExpandedLength] characters, beyond which it fails with [ExpansionError.TOO_LARGE]. Each
     * call has its own [ExpansionLimits.maxSteps]: the compiler counts those for an item, and a macro that
     * writes modules gives each call in them a new count. In a path that a macro wrote, a `$crate` is the
     * [ExpansionContext.crateReplacement] of the call that wrote it. [resolve]
     * says which macro a path such as `vec` or `crate::assert` means. A call whose macro it doesn't know stays
     * as it is, and so does one that fails: only the outermost call's failure fails the whole. [onFailure] hears
     * of each call that is left because it fails, with its path. The offsets of such a failure are in that
     * call's arguments.
     *
     * Where a call stands is guessed from the tokens around it, since the engine has no parser: a call
     * between statements or items writes those, and any other writes an expression, a pattern or a type,
     * which gets parentheses if it is more than one token tree. So the integration should rather walk the
     * PSI of each expansion itself, and use this as its example.
     */
    fun expandFully(
        definition: MacroDefinition,
        argumentsText: CharSequence,
        context: ExpansionContext = ExpansionContext.DEFAULT,
        onFailure: ((path: String, failure: ExpansionResult.Failed) -> Unit)? = null,
        resolve: (path: String) -> ResolvedMacro?,
    ): ExpansionResult {
        val first = expand(definition, argumentsText, context)
        if (first !is ExpansionResult.Expanded) return first
        return try {
            MacroExpansions.expandCalls(this, first, context, resolve, onFailure)
        } catch (failure: ExpansionFailure) {
            ExpansionResult.Failed(failure.error, -1)
        }
    }

    /** A session for these tokens. The fallback parser reads them as they are. */
    internal fun session(arguments: Arguments): FragmentParser.Session = when (fragmentParser) {
        is ReferenceFragmentParser -> fragmentParser.open(arguments.tokens)
        else -> fragmentParser.open(arguments.text)
    }

    /** A session over the arguments up to an offset, as if they ended there. */
    internal fun prefixSession(arguments: Arguments, end: Int): FragmentParser.Session =
        fragmentParser.open(arguments.text.subSequence(0, end))

    private inline fun run(context: ExpansionContext, expand: () -> MacroCall): ExpansionResult = try {
        val done = expand()
        done.out.render(context.position).with(done.rule, done.recovered)
    } catch (failure: ExpansionFailure) {
        if (failure.isInDefinition) {
            ExpansionResult.Failed(failure.error, -1, failure.offset)
        } else {
            ExpansionResult.Failed(failure.error, failure.offset)
        }
    } catch (overflow: StackOverflowError) {
        // Only brackets nest without a bound, and those of a file can't be this deep.
        ExpansionResult.Failed(ExpansionError.TOO_LARGE, -1)
    }

    companion object {
        /**
         * The impl that the compiler adds for one of the derives that it has built in: `Clone`, `Copy`,
         * `Default`, `Drop`, `Eq`, `Hash`, `Ord`, `PartialEq` and `PartialOrd`. It is `null` for any other
         * name, which is a macro's, and for a text that is no `struct` or `enum`. See [BuiltinDerives].
         */
        fun builtinDeriveImpl(
            traitName: String,
            itemText: CharSequence,
            options: BuiltinDerives.Options = BuiltinDerives.Options.DEFAULT,
        ): String? = BuiltinDerives.expand(traitName, itemText, options)?.text
    }
}

/**
 * The macro that a path means, for [MacroExpander.expandFully]. [crateReplacement] is what a `$crate` of its
 * rules becomes, if that isn't what the context of the outermost call says: a macro of another crate needs
 * its own.
 */
class ResolvedMacro(val definition: MacroDefinition, val crateReplacement: String? = null)

/** A call's arguments as they are read: perhaps rewritten, and then as tokens. */
internal class Arguments(
    /** The text that the tokens' offsets are in. */
    val text: CharSequence,
    /** How [text] goes back to the arguments as they were given, if it isn't those. */
    val map: RewrittenText?,
    val tokens: MacroTokens,
) {
    /** Where an offset of [text] is in the arguments as they were given, or -1. */
    fun original(offset: Int): Int = if (map == null || offset < 0) offset else map.original(offset, 0)

    companion object {
        fun read(original: CharSequence, rewritten: RewrittenText?, fragments: FragmentRanges): Arguments {
            val text: CharSequence = rewritten?.text ?: original
            val tokens = try {
                MacroLexer.lex(text, fragments = fragments)
            } catch (failure: ExpansionFailure) {
                fail(failure.error, if (rewritten == null) failure.offset else rewritten.original(failure.offset, 0))
            }
            return Arguments(text, rewritten, tokens)
        }
    }
}

/** One call while it is expanded: what `Expander::call` and `Expander::apply` do in `splice.rt` and `splice/eager.rt`. */
internal class MacroCall(
    val expander: MacroExpander,
    val definition: MacroDefinition,
    val context: ExpansionContext,
    val arguments: Arguments,
    val fuel: Fuel,
    /** How many calls that are expanded at once, for a literal, this one is in. */
    private val depth: Int,
) {
    var out = ExpansionOutput(arguments.text, definition).also { it.callMap = arguments.map }
        private set

    /** The rule that matched. */
    var rule: MacroRule? = null
        private set

    /** The compiler's error, if the expansion stands in for one. */
    var recovered: ExpansionError? = null

    private val session: FragmentParser.Session by lazy(LazyThreadSafetyMode.NONE) { expander.session(arguments) }

    /** Some built-in macros read their arguments before any rule does. */
    fun expand(): MacroCall = guarded {
        if (depth > context.limits.maxDepth) fail(ExpansionError.REACHED_DEPTH_LIMIT)
        val builtin = definition.builtinName
        when {
            builtin == "concat" -> {
                BuiltinMacros.concat(this)
                this
            }
            builtin != null && builtin in BuiltinMacros.QUESTIONS -> {
                BuiltinMacros.answer(this, builtin)
                this
            }
            builtin != null && builtin in BuiltinMacros.TAKE_TEMPLATE && !startsWithString() ->
                withTemplate() ?: apply(false)
            else -> apply(false)
        }
    }

    /** Runs a part of this call. An error's place then counts in the arguments as they were given. */
    inline fun guarded(action: () -> MacroCall): MacroCall = try {
        action()
    } catch (failure: ExpansionFailure) {
        if (failure.isInDefinition || failure.isOriginal || arguments.map == null) throw failure
        throw ExpansionFailure(failure.error, arguments.original(failure.offset), isOriginal = true)
    }

    /** What the first rule that matches writes (`Expander::apply`). */
    fun apply(isDerive: Boolean): MacroCall {
        var reached = 0
        for (candidate in definition.rules) {
            if (candidate.isDerive != isDerive) continue
            val matcher = RuleMatcher(definition, candidate, arguments.tokens, session, fuel) { end ->
                expander.prefixSession(arguments, end)
            }
            val matched = matcher.match()
            if (matched == null) {
                reached = maxOf(reached, matcher.reached)
                continue
            }
            rule = candidate
            if (candidate.builtinName != null) {
                BuiltinMacros.write(this, candidate, matched)
            } else {
                MacroTranscriber(definition, candidate, context, fuel, out).write(matched)
            }
            return this
        }
        fail(ExpansionError.NO_RULE_MATCHES, reached)
    }

    /** Writes into a new output, for a part that may be thrown away. */
    fun <T> withOutput(replacement: ExpansionOutput, action: () -> T): T {
        val saved = out
        out = replacement
        try {
            return action()
        } finally {
            out = saved
        }
    }

    fun newOutput(): ExpansionOutput = ExpansionOutput(arguments.text, definition).also { it.callMap = arguments.map }

    /** The macro that a path in the arguments names, for a call that has to give a literal at once. */
    fun find(path: String): MacroDefinition = context.hooks.resolveMacro(path) ?: fail(ExpansionError.UNKNOWN_MACRO)

    /** The text that another macro writes for these arguments, with one space between its tokens. */
    fun expandToText(called: MacroDefinition, argumentsText: CharSequence, fragments: FragmentRanges): String {
        val inner = MacroCall(expander, called, context, Arguments.read(argumentsText, null, fragments), fuel, depth + 1)
        return inner.expand().out.plainText()
    }

    private fun startsWithString(): Boolean {
        val tokens = arguments.tokens
        var index = 0
        while (tokens.isA(index, K.FRAGMENT_OPEN)) index++
        return index < tokens.size && tokens.text[tokens.start(index)] == '"'
    }

    /**
     * Replaces a first argument that is a call by the text that it gives, for the macros that format
     * (`with_template` in `splice/eager.rt`). It gives `null` if the first argument is no call.
     */
    private fun withTemplate(): MacroCall? {
        val tokens = arguments.tokens
        var end = 0
        while (end < tokens.size && !tokens.isA(end, K.COMMA)) end = tokens.after(end)
        if (end == 0 || MacroCalls.wholeCall(tokens, 0, end) == null) return null

        val text = BuiltinMacros.join(this, listOf(tokens.start(0) to tokens.end(end - 1)), false)
        val restStart = if (end < tokens.size) tokens.start(end) else arguments.text.length
        val rewritten = RewrittenText.Builder(arguments.text)
        rewritten.insert(StringLiterals.quote(text))
        if (restStart > 0 && restStart < arguments.text.length) rewritten.copy(restStart, arguments.text.length)
        val built = rewritten.build()
        // The rest of the arguments keeps its place in the text that was given, through both rewritings.
        val map = arguments.map
        val combined = if (map == null) built else built.over(map)
        val literal = Arguments(built.text, combined, MacroLexer.lex(built.text))
        val call = MacroCall(expander, definition, context, literal, fuel, depth)
        return call.guarded { call.apply(false) }
    }
}
