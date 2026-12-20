package com.anthropic.rattle.ide.rattle.macros

import com.anthropic.rattle.ide.rattle.macros.MacroTokenKind as K

/**
 * Writes out a rule's body for what its matcher took, as `compiler/syntax/expand/src/transcribe.rt`.
 *
 * A repetition of the body follows the repetitions of the matcher whose variables it uses, at the depth
 * where it stands. Those have to have matched equally often, and there has to be one, or the repetition is
 * mismatched. A variable that is deeper in the matcher than in the body is mismatched too.
 */
internal class MacroTranscriber(
    private val definition: MacroDefinition,
    private val rule: MacroRule,
    private val context: ExpansionContext,
    private val fuel: Fuel,
    private val out: ExpansionOutput,
) {
    private val tokens = definition.tokens

    /** The variables of each repetition of the body, by the index of its `(`. */
    private val variablesIn = HashMap<Int, List<MacroVariable>>()

    fun write(matched: MatchNode) {
        val outermost: List<MatchNode> = matched.children ?: emptyList()
        val open = ArrayList<Repeating>()
        var index = rule.bodyOpen + 1
        while (true) {
            val innermost = open.lastOrNull()
            val started = if (innermost != null) {
                writeFrom(index, innermost.repetition.close, innermost.bindings)
            } else {
                writeFrom(index, rule.bodyClose, outermost)
            }
            if (started != null) open.add(started)

            // The innermost repetition has just started, or has finished an iteration.
            val repeating = open.lastOrNull()
            if (repeating == null) {
                if (out.runsOnAfterStatement()) fail(ExpansionError.UNSUPPORTED_INPUT)
                return
            }
            val repetition = repeating.repetition
            val iteration = repeating.startIteration()
            if (iteration >= 0) {
                if (iteration > 0) separate(repetition)
                index = repetition.open + 1
            } else {
                open.removeAt(open.size - 1)
                // What follows the repetition follows its operator in the rules.
                if (repeating.count > 0) out.setJoint(tokens.isJoint(repetition.after - 1))
                index = repetition.after
            }
        }
    }

    /**
     * Writes a group from `index` to its closing bracket at `close`, or to the next repetition, which it
     * returns unwritten. `bindings` are those of the iterations that the group is in.
     */
    private fun writeFrom(from: Int, close: Int, bindings: List<MatchNode>): Repeating? {
        var index = from
        while (index < close) {
            val kind = tokens.kind(index)
            if (kind == K.DOLLAR && tokens.isA(index + 1, K.OPEN_PAREN)) {
                val repetition = Repetition.read(tokens, index + 1)
                fuel.spend(repetition.after - repetition.open)
                return Repeating(repetition, variablesOf(repetition), bindings, tokens)
            }
            if (kind == K.DOLLAR) {
                val variable = rule.variableAt(tokens, index + 1)
                if (variable != null) {
                    substitute(valueOf(variable, bindings, index), tokens.isJoint(index + 1))
                    index += 2
                    continue
                }
                if (tokens.isA(index + 1, K.CRATE)) {
                    // A `$crate` means the crate that defines the macro, which the caller names.
                    out.made(K.CRATE, context.crateReplacement, tokens.isJoint(index + 1))
                    fuel.spend(1)
                    index += 2
                    continue
                }
            }
            if (kind == K.OPEN_BRACE && tokens.opensAntt(index)) {
                copyText(index, bindings)
                index += 2
                continue
            }
            // A `$crate` that is put together here would mean the wrong crate.
            if (kind == K.CRATE && out.lastKind() == K.DOLLAR) fail(ExpansionError.UNSUPPORTED_INPUT)
            out.token(kind, ExpansionOutput.DEFINITION, tokens.start(index), tokens.end(index), tokens.isJoint(index))
            fuel.spend(1)
            index++
        }
        return null
    }

    /** Writes the separator between two iterations, with spaces that suit it. */
    private fun separate(repetition: Repetition) {
        val separator = repetition.separator
        if (separator < 0) {
            out.setJoint(false)
            return
        }
        val kind = tokens.kind(separator)
        val isTight = kind == K.COLON_COLON || kind == K.DOT
        out.setJoint(isTight || kind == K.COMMA || kind == K.SEMICOLON)
        out.token(kind, ExpansionOutput.DEFINITION, tokens.start(separator), tokens.end(separator), isTight)
        fuel.spend(1)
    }

    private fun variablesOf(repetition: Repetition): List<MacroVariable> = variablesIn.getOrPut(repetition.open) {
        val found = ArrayList<MacroVariable>()
        for (index in repetition.open until repetition.close) {
            if (tokens.isA(index, K.DOLLAR)) {
                rule.variableAt(tokens, index + 1)?.let { found.add(it) }
            } else if (tokens.isA(index, K.OPEN_BRACE) && tokens.opensAntt(index)) {
                forEachName(index) { variable, _, _ -> found.add(variable) }
            }
        }
        found
    }

    /** It fails if the variable is in more repetitions than are open. */
    private fun valueOf(variable: MacroVariable, bindings: List<MatchNode>, at: Int): FragmentValue {
        for (binding in bindings) {
            if (binding.type == MatchNode.BIND && binding.value!!.variable === variable) return binding.value
        }
        fail(ExpansionError.MISMATCHED_REPETITION, tokens.start(at), true)
    }

    /**
     * Writes what a variable matched. A name, a token tree and a lifetime are written as they came. Any
     * other fragment is kept together.
     */
    private fun substitute(value: FragmentValue, joint: Boolean) {
        val fragment = value.variable.kind
        if (value.start >= value.end) return
        if (fragment == FragmentKind.IDENT) {
            val input = value.tokens
            out.token(input.kind(value.first), ExpansionOutput.CALL, value.start, input.end(value.first), joint)
            fuel.spend(1)
            return
        }
        val isBracketed = fragment != FragmentKind.TT && fragment != FragmentKind.LIFETIME
        if (isBracketed) out.open(fragment)
        writeValue(value, out, fuel)
        out.setJoint(joint)
        if (isBracketed) out.close()
    }

    /**
     * Copies a clause's antt text as it is, with each `$name` replaced by what it stands for. The compiler
     * keeps the `$name` and has the prover bind it, and takes only a number, a boolean or a path of the
     * crate's `specs` for it. Here the argument's text is written in its place, whatever it is.
     */
    private fun copyText(open: Int, bindings: List<MatchNode>) {
        val start = tokens.start(open)
        val end = tokens.end(open + 1)
        var copied = start
        forEachName(open) { variable, nameStart, nameEnd ->
            val value = valueOf(variable, bindings, open)
            out.raw(ExpansionOutput.DEFINITION, copied, nameStart, copied != start)
            val path = specPath(value)
            if (path != null) out.rawMade(path, true) else out.raw(ExpansionOutput.CALL, value.start, value.end, true)
            copied = nameEnd
        }
        out.raw(ExpansionOutput.DEFINITION, copied, end, copied != start)
        fuel.spend(end - start)
    }

    /** Calls `action` for each `$name` of the antt text at `open` that is a variable, with where it is written. */
    private inline fun forEachName(open: Int, action: (MacroVariable, Int, Int) -> Unit) {
        if (rule.variables.isEmpty()) return
        val text = tokens.text
        val end = tokens.end(open + 1)
        var index = tokens.start(open)
        while (index < end) {
            // A word is a run of letters, digits and `_`, with any `$` in it (`AnttText::words`).
            if (!isWordChar(text[index]) && text[index] != '$') {
                index++
                continue
            }
            val wordStart = index
            while (index < end && (isWordChar(text[index]) || text[index] == '$')) index++
            if (text[wordStart] == '$') {
                val variable = rule.variable(text.subSequence(wordStart + 1, index))
                if (variable != null) action(variable, wordStart, index)
            }
        }
    }

    private fun isWordChar(char: Char): Boolean = MacroLexer.isWordPart(char)

    /** `specs::Order::Less` is the item `specs.Order.Less` to antt. */
    private fun specPath(value: FragmentValue): String? {
        val input = value.tokens
        if (!input.spells(value.first, "specs") || value.isOneToken) return null
        val path = StringBuilder()
        for (index in value.first until value.after) {
            when (input.kind(index)) {
                K.COLON_COLON -> path.append('.')
                K.IDENTIFIER -> path.append(input.spelling(index))
                K.FRAGMENT_OPEN, K.FRAGMENT_CLOSE -> {}
                else -> return null
            }
        }
        return path.toString()
    }

    /** A repetition in the body, while its iterations are being written (`Repeating`). */
    private class Repeating(
        val repetition: Repetition,
        variables: List<MacroVariable>,
        outer: List<MatchNode>,
        tokens: MacroTokens,
    ) {
        /** The iterations of each repetition of the matcher whose variables this one uses. */
        private val followed = ArrayList<List<MatchNode>>()

        /** The bindings of the current iteration. The first `fixed` are the same in every iteration. */
        val bindings = ArrayList<MatchNode>()
        private val fixed: Int
        val count: Int
        private var started = 0

        init {
            for (binding in outer) {
                if (variables.none { binding.binds(it, tokens) }) continue
                if (binding.type == MatchNode.BIND) bindings.add(binding) else followed.add(binding.children ?: emptyList())
            }
            // It fails unless some of them repeat, and all as often.
            if (followed.isEmpty() || followed.any { it.size != followed[0].size }) {
                fail(ExpansionError.MISMATCHED_REPETITION, tokens.start(repetition.open), true)
            }
            count = followed[0].size
            fixed = bindings.size
        }

        /** The number of the iteration that it starts, or -1 if none is left. */
        fun startIteration(): Int {
            val number = started
            if (number >= count) return -1
            started = number + 1
            while (bindings.size > fixed) bindings.removeAt(bindings.size - 1)
            for (iterations in followed) iterations[number].children?.let { bindings.addAll(it) }
            return number
        }
    }

    companion object {
        /** Writes the tokens of a value as they came, with the brackets of the fragments in it. */
        fun writeValue(value: FragmentValue, out: ExpansionOutput, fuel: Fuel) {
            val input = value.tokens
            for (index in value.first until value.after) {
                when (val kind = input.kind(index)) {
                    K.FRAGMENT_OPEN -> out.open(input.fragmentKind(index)!!)
                    K.FRAGMENT_CLOSE -> out.close()
                    else -> {
                        val start = if (index == value.first) value.start else input.start(index)
                        val end = minOf(input.end(index), value.end)
                        if (start == input.start(index) && end == input.end(index)) {
                            out.token(kind, ExpansionOutput.CALL, start, end, input.isJoint(index))
                        } else {
                            // A part of a token, as one `>` of a `>>`.
                            val part = MacroLexer.punctuationAt(input.text, start, end) ?: K.UNKNOWN
                            out.token(part, ExpansionOutput.CALL, start, end, end == input.end(index) && input.isJoint(index))
                        }
                        fuel.spend(1)
                    }
                }
            }
        }
    }
}
