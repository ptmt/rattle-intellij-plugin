package com.anthropic.rattle.ide.rattle.macros

/**
 * The rules of one `macro_rules!`, read as `compiler/syntax/expand/src/rules.rt` reads them. It never changes
 * once it is parsed, so one instance serves every call from any thread.
 */
class MacroDefinition private constructor(
    /** The tokens of [text]. A clause's antt text has no tokens: it is only its two braces. */
    internal val tokens: MacroTokens,
    /** In the order in which they are tried. */
    val rules: List<MacroRule>,
    /** Whether a rule has a `|` after a `pat`, as only those written before or-patterns do. */
    internal val predatesOrPatterns: Boolean,
    /** The attributes of `#[macro_derive(attributes(..))]`, which its `derive()` rules read. */
    val helperAttributes: Set<String>,
) {
    /** The text that was parsed. A [MappedOffset] of a definition counts from its start. */
    val text: CharSequence get() = tokens.text

    /** Whether it can stand in a `#[derive(..)]`. */
    val hasDeriveRules: Boolean get() = rules.any { it.isDerive }

    /** Whether it can be called as `name!(..)`. */
    val hasCallRules: Boolean get() = rules.any { !it.isDerive }

    /**
     * The `NAME` of the first rule whose body is `builtin # NAME ..`, which the compiler writes itself, or
     * `null`. A few names decide how the call is read before any rule is tried: see [MacroExpander.expand].
     */
    val builtinName: String? get() = rules.firstNotNullOfOrNull { it.builtinName }

    val isBuiltin: Boolean get() = builtinName != null

    /** What a `pat` matches here: in an older macro, a pattern stops at a `|` (`fragment_of`). */
    internal fun fragmentOf(variable: MacroVariable): FragmentKind =
        if (variable.kind == FragmentKind.PAT && predatesOrPatterns) FragmentKind.PAT_PARAM else variable.kind

    sealed class ParseResult {
        class Parsed(val definition: MacroDefinition) : ParseResult()

        /**
         * [error] is [ExpansionError.MALFORMED_RULES], [ExpansionError.UNBALANCED_BRACKETS] or
         * [ExpansionError.UNSUPPORTED_INPUT], and [offset] is where in the text it was found, or -1.
         */
        class Malformed(val error: ExpansionError, val offset: Int) : ParseResult()
    }

    companion object {
        /**
         * Reads the rules of `macro_rules! name { (matcher) => { body }; .. }`. [rulesText] is what follows
         * the name: the rules with their brackets, of any of the three kinds, and perhaps the `;` after
         * them. The rules alone are read too.
         *
         * A rule is `(matcher) => { body }` or `derive() (matcher) => { body }`, with any brackets, and a `;`
         * between two rules. Rattle has no attribute rules and no `$$` or `${..}`.
         */
        fun parse(rulesText: CharSequence, helperAttributes: Collection<String> = emptyList()): ParseResult = try {
            ParseResult.Parsed(read(rulesText, helperAttributes))
        } catch (failure: ExpansionFailure) {
            ParseResult.Malformed(failure.error, failure.offset)
        }

        private fun read(text: CharSequence, helpers: Collection<String>): MacroDefinition {
            val tokens = MacroLexer.lex(text, findAntt = true)
            var first = 0
            var last = tokens.size
            if (last > 0 && tokens.isA(last - 1, MacroTokenKind.SEMICOLON) && tokens.after(0) == last - 1) last--
            // One group is the rules with their brackets, unless it is the matcher of a rule without them.
            if (tokens.kind(0).isOpener && tokens.after(0) == last) {
                first = 1
                last--
            } else if (tokens.kind(0).isOpener && !tokens.isA(tokens.after(0), MacroTokenKind.FAT_ARROW)) {
                // The rules' brackets close before the text ends: whoever cut it out went past their end.
                fail(ExpansionError.UNBALANCED_BRACKETS, tokens.start(tokens.after(0)))
            }

            val rules = ArrayList<MacroRule>()
            var index = first
            while (index < last) {
                val isDerive = tokens.spells(index, "derive") && tokens.isA(index + 1, MacroTokenKind.OPEN_PAREN) &&
                    tokens.isA(index + 2, MacroTokenKind.CLOSE_PAREN)
                val matcher = if (isDerive) index + 3 else index
                if (matcher >= last || !isBracket(tokens.kind(matcher))) malformed(tokens, matcher)
                val body = tokens.after(matcher) + 1
                if (body >= last || !tokens.isA(body - 1, MacroTokenKind.FAT_ARROW) || !isBracket(tokens.kind(body))) {
                    malformed(tokens, body - 1)
                }
                index = tokens.after(body) + 1
                if (index <= last && !tokens.isA(index - 1, MacroTokenKind.SEMICOLON)) malformed(tokens, index - 1)
                rules.add(RuleReader(tokens, isDerive, matcher, body).read())
            }
            return MacroDefinition(
                tokens, rules, rules.any { it.hasBarAfterPattern(tokens) }, helpers.toSet(),
            )
        }

        private fun isBracket(kind: MacroTokenKind): Boolean =
            kind == MacroTokenKind.OPEN_PAREN || kind == MacroTokenKind.OPEN_BRACKET || kind == MacroTokenKind.OPEN_BRACE

        private fun malformed(tokens: MacroTokens, index: Int): Nothing =
            fail(ExpansionError.MALFORMED_RULES, tokens.start(index))
    }
}

/** A `$name:fragment` of a rule's matcher. */
class MacroVariable internal constructor(
    val name: String,
    /** As it is written. See [MacroDefinition.fragmentOf] for a `pat`. */
    val kind: FragmentKind,
    /** The index of its name among the definition's tokens. */
    internal val nameToken: Int,
    /** How many repetitions of the matcher it is in. */
    val depth: Int,
)

/** One `(matcher) => { body }`. */
class MacroRule internal constructor(
    /** Whether it is a `derive() (matcher) => { body }`, which takes a type and not a call's arguments. */
    val isDerive: Boolean,
    /** The index of the matcher's opening bracket, and that of the body's. */
    internal val matcherOpen: Int,
    internal val bodyOpen: Int,
    internal val bodyClose: Int,
    /** In the order of the matcher. A built-in body reads them by position. */
    val variables: List<MacroVariable>,
    /** The matcher as a small program: see [MatcherProgram]. */
    internal val program: IntArray,
    /** The `NAME` of a body that is `builtin # NAME ..`. */
    val builtinName: String?,
    /** Where the matcher and the body are in the definition's text, with their brackets. */
    val matcherRange: IntRange,
    val bodyRange: IntRange,
) {
    private val byName: Map<String, MacroVariable> = variables.associateBy { it.name }

    internal fun variable(name: CharSequence): MacroVariable? = byName[name.toString()]

    /** The variable that this token of the body names, if a `$` precedes it. */
    internal fun variableAt(tokens: MacroTokens, nameToken: Int): MacroVariable? {
        if (variables.isEmpty() || nameToken >= bodyClose) return null
        val kind = tokens.kind(nameToken)
        if (kind.isOpener || kind.isCloser || kind == MacroTokenKind.DOLLAR) return null
        return byName[tokens.spelling(nameToken).toString()]
    }

    /** Whether a `|` may come right after a `pat`, other than by starting the next iteration. */
    internal fun hasBarAfterPattern(tokens: MacroTokens): Boolean {
        var followsPattern = false
        val skippedTo = HashSet<Int>()
        var step = 0
        while (step < program.size) {
            val place = step / 2
            if (place in skippedTo) followsPattern = true
            val argument = program[step + 1]
            when (program[step]) {
                MatcherProgram.TOKEN -> {
                    if (followsPattern && tokens.isA(argument, MacroTokenKind.OR)) return true
                    followsPattern = false
                }
                MatcherProgram.VARIABLE -> followsPattern = variables[argument].kind == FragmentKind.PAT
                MatcherProgram.FORK -> if (followsPattern) skippedTo.add(argument)
            }
            step += 2
        }
        return false
    }
}

/**
 * The steps that a matcher compiles to (`compiler/syntax/expand/src/program.rt`). A step is two numbers: what
 * it does, and a token, a variable or another step. A repetition is
 *
 * ```text
 * Enter  Fork(end)  Iterate  ..  Fork(end)  Token(separator)  Jump(Iterate)
 * ```
 *
 * where a `+` has a `Jump` for the first `Fork`, and a `?` has nothing after its body.
 */
internal object MatcherProgram {
    /** Takes a token like the one at this index of the definition. */
    const val TOKEN = 0
    const val VARIABLE = 1

    /** Goes on both here and at another step. */
    const val FORK = 2
    const val JUMP = 3

    /** These start a repetition and each of its iterations. Their argument is the index of its `(`. */
    const val ENTER = 4
    const val ITERATE = 5
}

/** A `$( .. ) sep? op` in a matcher or a body. */
internal class Repetition(
    /** The index of its `(`. */
    val open: Int,
    val close: Int,
    /** The index of its separator, or -1. */
    val separator: Int,
    val operator: MacroTokenKind,
) {
    /** The index of the token that follows its operator. */
    val after: Int get() = close + 2 + (if (separator >= 0) 1 else 0)

    fun holds(index: Int): Boolean = index in (open + 1) until close

    companion object {
        fun read(tokens: MacroTokens, open: Int): Repetition {
            val close = tokens.after(open) - 1
            val next = close + 1
            val kind = tokens.kind(next)
            if (kind.isOpener || kind.isCloser) fail(ExpansionError.MALFORMED_RULES, tokens.start(open))
            if (tokens.startsPair(next)) fail(ExpansionError.UNSUPPORTED_INPUT, tokens.start(next))
            if (isOperator(kind)) return Repetition(open, close, -1, kind)
            val following = tokens.kind(tokens.after(next))
            if (!isOperator(following)) fail(ExpansionError.MALFORMED_RULES, tokens.start(open))
            return Repetition(open, close, next, following)
        }

        private fun isOperator(kind: MacroTokenKind): Boolean =
            kind == MacroTokenKind.STAR || kind == MacroTokenKind.PLUS || kind == MacroTokenKind.QUESTION
    }
}

/** Compiles one rule's matcher (`Rule::compile` in `rules.rt`). */
private class RuleReader(
    private val tokens: MacroTokens,
    private val isDerive: Boolean,
    private val matcher: Int,
    private val body: Int,
) {
    private val steps = IntList()
    private val variables = ArrayList<MacroVariable>()
    private val names = HashSet<String>()

    fun read(): MacroRule {
        // Each open repetition, with the step that may skip it and the bracket that closes the group around it.
        val open = ArrayList<Repetition>()
        val entries = IntList()
        val outerCloses = IntList()
        var close = tokens.after(matcher) - 1
        var index = matcher + 1
        while (true) {
            if (index >= close) {
                if (open.isEmpty()) break
                val repetition = open.removeAt(open.size - 1)
                close(entries.removeLast(), repetition)
                close = outerCloses.removeLast()
                index = repetition.after
            } else if (!tokens.isA(index, MacroTokenKind.DOLLAR) || index + 1 == close) {
                push(MatcherProgram.TOKEN, index)
                index++
            } else if (tokens.isA(index + 1, MacroTokenKind.OPEN_PAREN)) {
                val repetition = Repetition.read(tokens, index + 1)
                push(MatcherProgram.ENTER, repetition.open)
                entries.add(reserve())
                push(MatcherProgram.ITERATE, repetition.open)
                open.add(repetition)
                outerCloses.add(close)
                close = repetition.close
                index = repetition.open + 1
            } else if (tokens.isA(index + 1, MacroTokenKind.CRATE)) {
                // A `$crate` is one token to the compiler, which only another `$crate` matches.
                push(MatcherProgram.TOKEN, index)
                push(MatcherProgram.TOKEN, index + 1)
                index += 2
            } else if (tokens.isA(index + 2, MacroTokenKind.COLON) && index + 3 < close &&
                names.add(tokens.spelling(index + 1).toString())
            ) {
                val kind = FragmentKind.named(tokens.spelling(index + 3))
                    ?: fail(ExpansionError.MALFORMED_RULES, tokens.start(index + 3))
                push(MatcherProgram.VARIABLE, variables.size)
                variables.add(MacroVariable(tokens.spelling(index + 1).toString(), kind, index + 1, open.size))
                index += 4
            } else {
                fail(ExpansionError.MALFORMED_RULES, tokens.start(index))
            }
        }

        val bodyClose = tokens.after(body) - 1
        val isBuiltin = tokens.spells(body + 1, "builtin") && tokens.isA(body + 2, MacroTokenKind.POUND) &&
            body + 3 < bodyClose
        return MacroRule(
            isDerive, matcher, body, bodyClose, variables, steps.toArray(),
            if (isBuiltin) tokens.spelling(body + 3).toString() else null,
            tokens.start(matcher) until tokens.end(tokens.after(matcher) - 1),
            tokens.start(body) until tokens.end(bodyClose),
        )
    }

    private fun push(operation: Int, argument: Int) {
        steps.add(operation)
        steps.add(argument)
    }

    /** Adds a step that does nothing yet, and gives its place. */
    private fun reserve(): Int {
        val place = steps.size / 2
        push(MatcherProgram.JUMP, place + 1)
        return place
    }

    private fun forkToEnd(place: Int) {
        steps[place * 2] = MatcherProgram.FORK
        steps[place * 2 + 1] = steps.size / 2
    }

    /** Ends the repetition whose first step after `Enter` is at `entry`. */
    private fun close(entry: Int, repetition: Repetition) {
        if (repetition.operator != MacroTokenKind.QUESTION) {
            val exit = reserve()
            if (repetition.separator >= 0) push(MatcherProgram.TOKEN, repetition.separator)
            push(MatcherProgram.JUMP, entry + 1)
            forkToEnd(exit)
        }
        if (repetition.operator != MacroTokenKind.PLUS) forkToEnd(entry)
    }
}
