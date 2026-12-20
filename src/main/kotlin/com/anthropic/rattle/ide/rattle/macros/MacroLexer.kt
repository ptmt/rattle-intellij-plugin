package com.anthropic.rattle.ide.rattle.macros

import com.anthropic.rattle.ide.rattle.lexer.RattleLexer
import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.intellij.psi.TokenType

/**
 * Reads a text into [MacroTokens]. The IDE's lexer says where comments, strings, characters and lifetimes
 * are. The rest goes by the text alone, as `compiler/syntax/src/scan.rt` reads it: punctuation is glued by
 * the compiler's table, a keyword after `r#` is one name, and `1.` is one number. So the result is the same
 * whether the IDE's lexer gives `>>` as one token or as two.
 */
internal object MacroLexer {
    /**
     * [findAntt] is for a macro's rules, where the text of a clause is copied and has no tokens.
     * [fragments] become the invisible brackets of a call that a macro wrote.
     */
    fun lex(
        text: CharSequence,
        start: Int = 0,
        end: Int = text.length,
        findAntt: Boolean = false,
        fragments: FragmentRanges = FragmentRanges.EMPTY,
    ): MacroTokens = Reader(text, start, end, findAntt, fragments, true).read()

    /** The tokens of a piece of code whose brackets needn't match, such as `) { (`. Each is a tree of its own. */
    fun lexLoose(text: CharSequence): MacroTokens = Reader(text, 0, text.length, false, FragmentRanges.EMPTY, false).read()

    fun isWordStart(char: Char): Boolean = char in 'a'..'z' || char in 'A'..'Z' || char == '_'

    fun isWordPart(char: Char): Boolean = isWordStart(char) || char in '0'..'9'

    /** The kind of the token that starts at `offset` and ends by `limit`, for the rest of a split `>>`. */
    fun punctuationAt(text: CharSequence, offset: Int, limit: Int): MacroTokenKind? {
        if (offset >= limit) return null
        return MacroTokenKind.ofPunctuation(text[offset], charAt(text, offset + 1, limit), charAt(text, offset + 2, limit))
    }

    private fun charAt(text: CharSequence, offset: Int, limit: Int): Char = if (offset < limit) text[offset] else '\u0000'

    private class Reader(
        private val text: CharSequence,
        private val start: Int,
        private val end: Int,
        findAntt: Boolean,
        private val fragments: FragmentRanges,
        private val matchesBrackets: Boolean,
    ) {
        private val kinds = IntList()
        private val starts = IntList()
        private val ends = IntList()
        private val afters = IntList()
        private val notJoint = IntList()
        private val open = IntList()
        private val fragmentKinds = IntList()
        private val anttBraces = IntList()
        private val finder: AnttFinder? = if (findAntt && mayHaveAntt(text, start, end)) AnttFinder() else null

        private var nextFragment = 0
        private val openFragments = IntList()

        /** Where the `)` of each fragment's own parentheses is, which is no token. */
        private val hiddenCloses = IntList()

        fun read(): MacroTokens {
            val lexer = RattleLexer()
            lexer.start(text, start, end, 0)
            var position = start
            while (position < end) {
                while (lexer.tokenType != null && lexer.tokenEnd <= position) lexer.advance()
                val type = lexer.tokenType ?: break
                val rawStart = lexer.tokenStart
                val rawEnd = lexer.tokenEnd
                val first = text[position]

                if (rawStart == position && (type == TokenType.WHITE_SPACE || RattleTokenTypes.COMMENTS.contains(type))) {
                    markSpace()
                    position = rawEnd
                    continue
                }

                val kind: MacroTokenKind
                val tokenEnd: Int
                when {
                    rawStart == position && (type == RattleTokenTypes.STRING || type == RattleTokenTypes.CHAR) -> {
                        kind = MacroTokenKind.QUOTED
                        tokenEnd = rawEnd
                    }
                    rawStart == position && type == RattleTokenTypes.LIFETIME -> {
                        kind = MacroTokenKind.LIFETIME
                        tokenEnd = rawEnd
                    }
                    first in '0'..'9' -> {
                        kind = MacroTokenKind.NUMBER
                        tokenEnd = numberEnd(position)
                    }
                    isWordStart(first) -> {
                        val wordEnd = wordEnd(position)
                        val rawNameEnd = rawNameEnd(position, wordEnd)
                        if (rawNameEnd > 0) {
                            kind = MacroTokenKind.IDENTIFIER
                            tokenEnd = rawNameEnd
                        } else {
                            kind = MacroTokenKind.ofWord(text.subSequence(position, wordEnd).toString())
                            tokenEnd = wordEnd
                        }
                    }
                    first == '$' -> {
                        kind = MacroTokenKind.DOLLAR
                        tokenEnd = position + 1
                    }
                    else -> {
                        val punctuation = punctuationAt(text, position, end)
                        if (punctuation != null) {
                            kind = punctuation
                            tokenEnd = position + punctuation.spelling!!.length
                        } else {
                            kind = MacroTokenKind.UNKNOWN
                            // A run outside ASCII is one token, as the IDE's lexer has it.
                            tokenEnd = if (rawStart == position && first.code >= 0x80) rawEnd else position + 1
                        }
                    }
                }

                if (kind == MacroTokenKind.OPEN_BRACE && finder != null && finder.startsText()) {
                    val textEnd = AnttText.end(text, position, end)
                    if (textEnd < 0) fail(ExpansionError.UNBALANCED_BRACKETS, position)
                    anttBraces.add(kinds.size)
                    push(MacroTokenKind.OPEN_BRACE, position, position + 1)
                    push(MacroTokenKind.CLOSE_BRACE, textEnd - 1, textEnd)
                    finder.after = AnttFinder.After.TEXT
                    position = textEnd
                    lexer.start(text, position, end, 0)
                    continue
                }

                finder?.pass(kind, text, position, tokenEnd)
                push(kind, position, tokenEnd)
                position = tokenEnd
            }

            closeFragments(Int.MAX_VALUE)
            if (!open.isEmpty()) fail(ExpansionError.UNBALANCED_BRACKETS, starts[open.last()])

            val size = kinds.size
            val joint = BooleanArray(size) { true }
            for (index in 0 until notJoint.size) joint[notJoint[index]] = false
            val kindBytes = ByteArray(size) { kinds[it].toByte() }
            val fragmentBytes = if (fragments.isEmpty()) null else ByteArray(size) { fragmentKinds[it].toByte() }
            return MacroTokens(
                text, size, kindBytes, starts.toArray(), ends.toArray(), afters.toArray(), joint, fragmentBytes,
                anttBraces.toArray(), end,
            )
        }

        /** White space or a comment follows the last token. */
        private fun markSpace() {
            if (kinds.size > 0 && (notJoint.isEmpty() || notJoint.last() != kinds.size - 1)) notJoint.add(kinds.size - 1)
        }

        private fun push(kind: MacroTokenKind, tokenStart: Int, tokenEnd: Int) {
            if (!fragments.isEmpty()) {
                if (kind == MacroTokenKind.CLOSE_PAREN && !hiddenCloses.isEmpty() && hiddenCloses.last() == tokenStart) {
                    hiddenCloses.removeLast()
                    return
                }
                closeFragments(tokenStart)
                while (nextFragment < fragments.size && fragments.start(nextFragment) <= tokenStart) {
                    val fragmentEnd = fragments.end(nextFragment)
                    val isHidden = fragments.isParenthesized(nextFragment) && kind == MacroTokenKind.OPEN_PAREN &&
                        fragments.start(nextFragment) == tokenStart
                    if (fragmentEnd > tokenStart) {
                        val index = add(MacroTokenKind.FRAGMENT_OPEN, tokenStart, tokenStart)
                        fragmentKinds[index] = fragments.kind(nextFragment).ordinal
                        open.add(index)
                        openFragments.add(fragmentEnd)
                    }
                    nextFragment++
                    // The parentheses that keep the fragment together in the text are no tokens of it.
                    if (isHidden) {
                        hiddenCloses.add(fragmentEnd - 1)
                        return
                    }
                }
            }

            val index = add(kind, tokenStart, tokenEnd)
            if (!matchesBrackets) return
            if (kind.isCloser) {
                close(index, kind)
            } else if (index > 0 && isPair(index - 1, kind)) {
                afters[index - 1] = index + 1
            } else if (kind.isOpener) {
                open.add(index)
            }
        }

        private fun add(kind: MacroTokenKind, tokenStart: Int, tokenEnd: Int): Int {
            val index = kinds.size
            kinds.add(kind.ordinal)
            starts.add(tokenStart)
            ends.add(tokenEnd)
            afters.add(index + 1)
            fragmentKinds.add(0)
            return index
        }

        private fun close(index: Int, kind: MacroTokenKind) {
            if (open.isEmpty()) fail(ExpansionError.UNBALANCED_BRACKETS, starts[index])
            val opener = open.removeLast()
            if (MacroTokenKind.ALL[kinds[opener]].closer() != kind) fail(ExpansionError.UNBALANCED_BRACKETS, starts[index])
            afters[opener] = index + 1
        }

        /** Closes the fragments that end at `offset` or before it. A closing bracket isn't joint. */
        private fun closeFragments(offset: Int) {
            while (!openFragments.isEmpty() && openFragments.last() <= offset) {
                val at = openFragments.removeLast()
                // A fragment can't end inside a bracket that it didn't open.
                if (open.isEmpty() || kinds[open.last()] != MacroTokenKind.FRAGMENT_OPEN.ordinal) continue
                val index = add(MacroTokenKind.FRAGMENT_CLOSE, minOf(at, end), minOf(at, end))
                afters[open.removeLast()] = index + 1
                notJoint.add(index)
            }
        }

        /** `<-` and `...` are two tokens that were written as one. */
        private fun isPair(previous: Int, kind: MacroTokenKind): Boolean {
            val first = MacroTokenKind.ALL[kinds[previous]]
            val mayPair = (first == MacroTokenKind.LT && kind == MacroTokenKind.MINUS) ||
                (first == MacroTokenKind.DOT_DOT && kind == MacroTokenKind.DOT)
            return mayPair && afters[previous] == previous + 1 &&
                (notJoint.isEmpty() || notJoint.last() != previous)
        }

        private fun wordEnd(from: Int): Int {
            var position = from
            while (position < end && isWordPart(text[position])) position++
            return position
        }

        /** Where `r#match` ends, or 0. Only a keyword can be made a name this way (`may_be_raw` in `scan.rt`). */
        private fun rawNameEnd(position: Int, wordEnd: Int): Int {
            if (wordEnd != position + 1 || text[position] != 'r') return 0
            if (wordEnd + 1 >= end || text[wordEnd] != '#' || !isWordPart(text[wordEnd + 1])) return 0
            val nameEnd = wordEnd(wordEnd + 1)
            return when (MacroTokenKind.ofWord(text.subSequence(wordEnd + 1, nameEnd).toString())) {
                MacroTokenKind.IDENTIFIER, MacroTokenKind.UNDERSCORE, MacroTokenKind.CRATE, MacroTokenKind.SELF_TYPE,
                MacroTokenKind.SELF_VALUE, MacroTokenKind.SUPER, MacroTokenKind.ENSURES, MacroTokenKind.GHOST,
                MacroTokenKind.REQUIRES -> 0
                else -> nameEnd
            }
        }

        /** A number's digits, fraction and exponent, and then the rest of its last word (`number_len`). */
        private fun numberEnd(position: Int): Int {
            var at = decimalEnd(position)
            if (at < end && text[at] == '.') {
                val later = if (at + 1 < end) text[at + 1] else '\u0000'
                // The point of `1.`, and not that of `1..2` or `1.max(2)`.
                if (later != '.' && !isWordPart(later)) return at + 1
                if (later in '0'..'9') at = decimalEnd(at + 1)
            }
            if (at + 1 < end && (text[at] == 'e' || text[at] == 'E') && (text[at + 1] == '+' || text[at + 1] == '-')) {
                at += 2
            }
            return wordEnd(at)
        }

        private fun decimalEnd(from: Int): Int {
            var position = from
            while (position < end && (text[position] in '0'..'9' || text[position] == '_')) position++
            return position
        }
    }

    /** A cheap test that spares the finder for most rules: it can find a text only after one of these words. */
    private fun mayHaveAntt(text: CharSequence, start: Int, end: Int): Boolean {
        val part = text.subSequence(start, end)
        return ANTT_WORDS.any { part.contains(it) } || (part.contains("for") && part.contains('"'))
    }

    private val ANTT_WORDS = listOf(
        "ensures", "requires", "ghost", "prove", "always", "canceled", "panics_only_if", "spec", "total_if",
    )
}

/**
 * Finds the antt text among a macro's tokens, as `Finder` in `compiler/syntax/expand/src/antt_text.rt`: a
 * rule needn't parse, so this goes by the tokens before a `{`.
 */
internal class AnttFinder {
    enum class After { OTHER, DOLLAR, PREFIX, FN, KEYWORD, FOR, GHOST, GHOST_NAME, PROVE, OPENING, TEXT }

    var after = After.OTHER
    private var depth = 0

    /** The depth of the function's header that it is in. Only there does a word such as `spec` start a clause. */
    private var header = -1

    fun startsText(): Boolean = after == After.KEYWORD || after == After.GHOST || after == After.OPENING

    fun pass(kind: MacroTokenKind, text: CharSequence, start: Int, end: Int) {
        val previous = after
        val isName = kind == MacroTokenKind.IDENTIFIER
        val isInHeader = header == depth

        if (previous == After.FN && (isName || kind == MacroTokenKind.DOLLAR)) {
            header = depth
        } else if (isInHeader && (kind == MacroTokenKind.SEMICOLON || kind == MacroTokenKind.OPEN_BRACE ||
                kind == MacroTokenKind.CLOSE_BRACE || kind == MacroTokenKind.CLOSE_PAREN ||
                kind == MacroTokenKind.CLOSE_BRACKET)
        ) {
            header = -1
        }
        when (kind) {
            MacroTokenKind.OPEN_PAREN, MacroTokenKind.OPEN_BRACKET, MacroTokenKind.OPEN_BRACE -> depth++
            MacroTokenKind.CLOSE_PAREN, MacroTokenKind.CLOSE_BRACKET, MacroTokenKind.CLOSE_BRACE ->
                if (depth > 0) depth--
            else -> {}
        }

        after = when {
            kind == MacroTokenKind.DOLLAR -> After.DOLLAR
            previous == After.DOLLAR && isName -> After.OTHER
            isName && spells(text, start, end, "prove") && previous != After.KEYWORD && previous != After.GHOST ->
                After.PROVE
            kind == MacroTokenKind.BANG && previous == After.PROVE -> After.OPENING
            kind == MacroTokenKind.COLON && previous == After.GHOST_NAME -> After.OPENING
            kind == MacroTokenKind.ARROW || kind == MacroTokenKind.COLON || kind == MacroTokenKind.COLON_COLON ||
                kind == MacroTokenKind.PLUS || kind == MacroTokenKind.AND || kind == MacroTokenKind.CONST ||
                kind == MacroTokenKind.DYN || kind == MacroTokenKind.IMPL || kind == MacroTokenKind.MUT -> After.PREFIX
            previous == After.PREFIX && isName -> After.OTHER
            kind == MacroTokenKind.FN -> After.FN
            kind == MacroTokenKind.ENSURES || kind == MacroTokenKind.REQUIRES -> After.KEYWORD
            isName && isInHeader && CLAUSE_WORDS.any { spells(text, start, end, it) } -> After.KEYWORD
            kind == MacroTokenKind.FOR && isInHeader -> After.FOR
            previous == After.FOR && text[start] == '"' -> After.OPENING
            kind == MacroTokenKind.GHOST && previous != After.DOLLAR -> After.GHOST
            kind == MacroTokenKind.STAR && previous == After.KEYWORD -> After.KEYWORD
            kind == MacroTokenKind.EQ && (previous == After.GHOST_NAME || previous == After.TEXT) -> After.OPENING
            isName && previous == After.KEYWORD -> After.OPENING
            isName && previous == After.GHOST -> After.GHOST_NAME
            else -> After.OTHER
        }
    }

    private fun spells(text: CharSequence, start: Int, end: Int, word: String): Boolean {
        if (end - start != word.length) return false
        for (index in word.indices) if (text[start + index] != word[index]) return false
        return true
    }

    private companion object {
        val CLAUSE_WORDS = listOf("always", "canceled", "panics_only_if", "spec", "total_if")
    }
}

/** Where a piece of antt text ends, by antt's own rules for comments and strings (`compiler/syntax/src/antt_text.rt`). */
internal object AnttText {
    private const val GAP = 0
    private const val WORD = 1
    private const val LINE_COMMENT = 2
    private const val IN_STRING = 3
    private const val ESCAPED_NAME = 4

    /** Block comments nest: this and above is inside that many `{- -}`. */
    private const val BLOCK_COMMENT = 5

    /** The offset after the `}` that closes the `{` at `start`, or -1 if none does before `limit`. */
    fun end(text: CharSequence, start: Int, limit: Int): Int {
        var mode = GAP
        var depth = 1
        var index = start + 1
        while (index < limit) {
            val first = text[index]
            val second = at(text, index + 1, limit)
            val third = at(text, index + 2, limit)
            if (mode == GAP || mode == WORD) {
                if (first == '{' && second != '-') {
                    depth++
                } else if (first == '}') {
                    if (depth == 1) return index + 1
                    depth--
                }
            }

            var ignored = 0
            when {
                mode == GAP && first == '-' && second == '-' -> mode = LINE_COMMENT
                mode == GAP && literalLength(text, index, limit) != 0 -> {
                    ignored = literalLength(text, index, limit)
                    mode = WORD
                }
                mode == GAP || mode == WORD -> when {
                    first == '{' && second == '-' -> {
                        mode = BLOCK_COMMENT
                        ignored = 1
                    }
                    first == '"' -> mode = IN_STRING
                    first == '«' -> mode = ESCAPED_NAME
                    first == '⦃' || first == '⦄' -> mode = GAP
                    first == '.' && second == 'b' && third == '\'' -> mode = WORD
                    first == ' ' || first == '\n' || first == '(' || first == ')' || first == '{' || first == '}' ||
                        first == '.' || first == ';' || first == ',' || first == '@' -> mode = GAP
                    else -> mode = WORD
                }
                mode >= BLOCK_COMMENT -> when {
                    first == '{' && second == '-' -> {
                        mode++
                        ignored = 1
                    }
                    first == '-' && second == '}' -> {
                        mode = if (mode == BLOCK_COMMENT) GAP else mode - 1
                        ignored = 1
                    }
                }
                first == '\n' -> mode = GAP
                mode == IN_STRING && first == '"' -> mode = GAP
                mode == IN_STRING && first == '\\' && second != '\n' -> ignored = 1
                mode == ESCAPED_NAME && first == '»' -> mode = GAP
            }
            index += 1 + ignored
        }
        return -1
    }

    private fun at(text: CharSequence, index: Int, limit: Int): Char = if (index < limit) text[index] else '\u0000'

    /** How many more characters go with the `b` of a byte literal such as `b'a'`, whose quote starts no string. */
    private fun literalLength(text: CharSequence, start: Int, limit: Int): Int {
        if (at(text, start, limit) != 'b' || at(text, start + 1, limit) != '\'') return 0
        val inner = at(text, start + 2, limit)
        if (inner in ' '..'~' && inner != '\'' && inner != '\\' && closesLiteral(text, start + 3, limit)) return 2
        val escaped = at(text, start + 3, limit)
        if (inner == '\\' && escaped in "\\\"'nrt0" && closesLiteral(text, start + 4, limit)) return 3
        return 0
    }

    private fun closesLiteral(text: CharSequence, index: Int, limit: Int): Boolean {
        if (at(text, index, limit) != '\'') return false
        return when (at(text, index + 1, limit)) {
            ' ', '\n', '(', ')', '{', '}', '.', ';', ',', '@', '"', '«', '»', '⦃', '⦄' -> true
            else -> false
        }
    }
}
