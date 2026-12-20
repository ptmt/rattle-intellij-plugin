package com.anthropic.rattle.ide.rattle.parser

/**
 * Finds where a piece of AnTT text ends, by AnTT's own rules for comments, strings and names; a port of
 * `rattle/compiler/syntax/src/antt_text.rt`. In `{ P (--}` a brace is in a comment, in `{ "}" }` in a string, in
 * `{ «}» }` in a name, and in `{ b'}' }` in a byte literal: none of them closes the text.
 */
internal object AnttText {
    private const val GAP = 0
    private const val WORD = 1
    private const val LINE_COMMENT = 2
    private const val IN_STRING = 3
    private const val ESCAPED_NAME = 4

    /** A block comment `{- -}` with `mode - BLOCK_COMMENT` more of them open around it. */
    private const val BLOCK_COMMENT = 5

    /** The offset after the `}` that closes the `{` at [start], or -1 when the text ends before it. */
    fun end(text: CharSequence, start: Int): Int {
        var mode = GAP
        var depth = 1
        var index = start + 1
        while (index < text.length) {
            val char = text[index]
            val next = at(text, index + 1)
            if (mode == GAP || mode == WORD) {
                if (char == '{' && next != '-') {
                    depth++
                } else if (char == '}') {
                    if (depth == 1) return index + 1
                    depth--
                }
            }
            var skipped = 0
            when (mode) {
                GAP, WORD -> {
                    val literal = if (mode == GAP) byteLiteralLength(text, index) else 0
                    when {
                        mode == GAP && char == '-' && next == '-' -> mode = LINE_COMMENT
                        literal != 0 -> {
                            mode = WORD
                            skipped = literal
                        }
                        char == '{' && next == '-' -> {
                            mode = BLOCK_COMMENT
                            skipped = 1
                        }
                        char == '"' -> mode = IN_STRING
                        char == '«' -> mode = ESCAPED_NAME
                        char == '⦃' || char == '⦄' -> mode = GAP
                        // `x.b'"'`: after a dot the quote is part of the name
                        char == '.' && next == 'b' && at(text, index + 2) == '\'' -> mode = WORD
                        endsWord(char) -> mode = GAP
                        else -> mode = WORD
                    }
                }
                LINE_COMMENT -> if (char == '\n') mode = GAP
                IN_STRING -> when {
                    char == '\n' || char == '"' -> mode = GAP
                    char == '\\' && next != '\n' -> skipped = 1
                }
                ESCAPED_NAME -> if (char == '\n' || char == '»') mode = GAP
                else -> when {
                    char == '{' && next == '-' -> {
                        mode++
                        skipped = 1
                    }
                    char == '-' && next == '}' -> {
                        mode = if (mode == BLOCK_COMMENT) GAP else mode - 1
                        skipped = 1
                    }
                }
            }
            index += 1 + skipped
        }
        return -1
    }

    private fun at(text: CharSequence, index: Int): Char = if (index < text.length) text[index] else '\u0000'

    private fun endsWord(char: Char): Boolean = when (char) {
        ' ', '\n', '(', ')', '{', '}', '.', ';', ',', '@' -> true
        else -> false
    }

    /** How many more characters the byte literal `b'x'` or `b'\n'` at [start] has after its `b`, or 0. */
    private fun byteLiteralLength(text: CharSequence, start: Int): Int {
        if (at(text, start) != 'b' || at(text, start + 1) != '\'') return 0
        val first = at(text, start + 2)
        if (first in ' '..'~' && first != '\'' && first != '\\' && closesLiteral(text, start + 3)) return 2
        if (first == '\\' && at(text, start + 3) in "\\\"'nrt0" && closesLiteral(text, start + 4)) return 3
        return 0
    }

    private fun closesLiteral(text: CharSequence, index: Int): Boolean {
        if (at(text, index) != '\'') return false
        val after = at(text, index + 1)
        return endsWord(after) || after == '"' || after == '«' || after == '»' || after == '⦃' || after == '⦄'
    }
}
