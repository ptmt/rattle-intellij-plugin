package com.anthropic.rattle.ide.rattle.lexer

import com.intellij.lexer.LexerBase
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType

class RattleLexer : LexerBase() {
    private var buffer: CharSequence = ""
    private var startOffset: Int = 0
    private var endOffset: Int = 0
    private var tokenStart: Int = 0
    private var tokenEnd: Int = 0
    private var tokenType: IElementType? = null
    private var isTupleIndex: Boolean = false

    override fun start(buffer: CharSequence, startOffset: Int, endOffset: Int, initialState: Int) {
        this.buffer = buffer
        this.startOffset = startOffset
        this.endOffset = endOffset
        this.tokenStart = startOffset
        this.tokenEnd = startOffset
        this.tokenType = null
        advance()
    }

    /**
     * 1 for a number that is read as the index of a tuple field, 0 for any other token. The state is computed
     * from the text, never carried along: the lexer can start at any token with any state. It is there for the
     * highlighter of the editor, which lexes again only up to the first token whose start, type and state are
     * what they were; `0.1` and the `0` of `pair.0.1` differ in nothing else.
     */
    override fun getState(): Int = if (isTupleIndex) 1 else 0

    override fun getTokenType(): IElementType? = tokenType

    override fun getTokenStart(): Int = tokenStart

    override fun getTokenEnd(): Int = tokenEnd

    override fun getBufferSequence(): CharSequence = buffer

    override fun getBufferEnd(): Int = endOffset

    override fun advance() {
        tokenStart = tokenEnd
        isTupleIndex = false
        if (tokenStart >= endOffset) {
            tokenType = null
            return
        }

        val ch = buffer[tokenStart]

        // Whitespace
        if (ch.isWhitespace()) {
            var pos = tokenStart + 1
            while (pos < endOffset && buffer[pos].isWhitespace()) pos++
            tokenEnd = pos
            tokenType = TokenType.WHITE_SPACE
            return
        }

        // Line & block comments
        if (ch == '/' && tokenStart + 1 < endOffset) {
            val next = buffer[tokenStart + 1]
            if (next == '/') {
                var pos = tokenStart + 2
                while (pos < endOffset && buffer[pos] != '\n') pos++
                val isDoc = (tokenStart + 2 < pos) &&
                    ((buffer[tokenStart + 2] == '!') ||
                        (buffer[tokenStart + 2] == '/' && (tokenStart + 3 >= pos || buffer[tokenStart + 3] != '/')))
                tokenEnd = pos
                tokenType = if (isDoc) RattleTokenTypes.DOC_COMMENT else RattleTokenTypes.LINE_COMMENT
                return
            }
            if (next == '*') {
                val isDoc = (tokenStart + 2 < endOffset) &&
                    ((buffer[tokenStart + 2] == '!') ||
                        (buffer[tokenStart + 2] == '*' && tokenStart + 3 < endOffset &&
                            buffer[tokenStart + 3] != '*' && buffer[tokenStart + 3] != '/'))
                var pos = tokenStart + 2
                var depth = 1
                while (pos < endOffset && depth > 0) {
                    if (buffer[pos] == '/' && pos + 1 < endOffset && buffer[pos + 1] == '*') {
                        depth++
                        pos += 2
                    } else if (buffer[pos] == '*' && pos + 1 < endOffset && buffer[pos + 1] == '/') {
                        depth--
                        pos += 2
                    } else {
                        pos++
                    }
                }
                tokenEnd = pos
                tokenType = if (isDoc) RattleTokenTypes.DOC_COMMENT else RattleTokenTypes.BLOCK_COMMENT
                return
            }
        }

        // Raw strings: r"...", r#"..."#, br"...", br#"..."#, cr"...", cr#"..."#
        val rawEnd = matchRawString(tokenStart)
        if (rawEnd > tokenStart) {
            tokenEnd = rawEnd
            tokenType = RattleTokenTypes.STRING
            return
        }

        // Prefixed strings/chars: b"...", c"...", b'...'
        if ((ch == 'b' || ch == 'c') && tokenStart + 1 < endOffset) {
            val next = buffer[tokenStart + 1]
            if (next == '"') {
                tokenEnd = scanQuoted(tokenStart + 1, '"')
                tokenType = RattleTokenTypes.STRING
                return
            }
            // `b'a` is the name `b` and the lifetime `'a`
            if (ch == 'b' && next == '\'') {
                val charEnd = tryScanCharLiteral(tokenStart + 1)
                if (charEnd > tokenStart + 1) {
                    tokenEnd = charEnd
                    tokenType = RattleTokenTypes.CHAR
                    return
                }
            }
        }

        // Strings
        if (ch == '"') {
            tokenEnd = scanQuoted(tokenStart, '"')
            tokenType = RattleTokenTypes.STRING
            return
        }

        // Char literal or lifetime/label
        if (ch == '\'') {
            val charEnd = tryScanCharLiteral(tokenStart)
            if (charEnd > tokenStart) {
                tokenEnd = charEnd
                tokenType = RattleTokenTypes.CHAR
                return
            }
            if (tokenStart + 1 < endOffset && isIdentPart(buffer[tokenStart + 1])) {
                var pos = tokenStart + 2
                while (pos < endOffset && isIdentPart(buffer[pos])) pos++
                tokenEnd = pos
                tokenType = RattleTokenTypes.LIFETIME
                return
            }
            tokenEnd = tokenStart + 1
            tokenType = TokenType.BAD_CHARACTER
            return
        }

        // Numbers
        if (ch in '0'..'9') {
            tokenEnd = scanNumber(tokenStart)
            tokenType = RattleTokenTypes.NUMBER
            return
        }

        // Identifiers & keywords
        if (isIdentStart(ch)) {
            var pos = tokenStart + 1
            while (pos < endOffset && isIdentPart(buffer[pos])) pos++
            // `r#type`: a keyword used as a name
            if (pos == tokenStart + 1 && ch == 'r' && pos + 1 < endOffset && buffer[pos] == '#' && isIdentStart(buffer[pos + 1])) {
                var end = pos + 2
                while (end < endOffset && isIdentPart(buffer[end])) end++
                val word = buffer.subSequence(pos + 1, end).toString()
                if (word in RattleTokenTypes.KEYWORD_MAP && word !in RattleTokenTypes.NEVER_RAW) {
                    tokenEnd = end
                    tokenType = RattleTokenTypes.IDENTIFIER
                    return
                }
            }
            tokenEnd = pos
            val word = buffer.subSequence(tokenStart, tokenEnd).toString()
            tokenType = RattleTokenTypes.KEYWORD_MAP[word] ?: RattleTokenTypes.IDENTIFIER
            return
        }

        // Escaped AnTT name inside contract blocks: «...»
        if (ch == '«') {
            var pos = tokenStart + 1
            while (pos < endOffset && buffer[pos] != '»' && buffer[pos] != '\n') pos++
            if (pos < endOffset && buffer[pos] == '»') pos++
            tokenEnd = pos
            tokenType = RattleTokenTypes.ANTT_TOKEN
            return
        }

        // `..=` is the only sign of three characters. `<<`, `>>`, `>=`, `&&`, `||` and those that start with them
        // come as single characters, and the parser joins them where an operator stands: in `Vec<Vec<u8>>`,
        // `&&x` and `|| value` they are not operators.
        if (ch == '.' && tokenStart + 2 < endOffset && buffer[tokenStart + 1] == '.' && buffer[tokenStart + 2] == '=') {
            tokenEnd = tokenStart + 3
            tokenType = RattleTokenTypes.DOT_DOT_EQ
            return
        }

        // 2-char punctuation
        if (tokenStart + 1 < endOffset) {
            val c1 = buffer[tokenStart + 1]
            val two = when {
                ch == '<' && c1 == '=' -> RattleTokenTypes.LE
                ch == '=' && c1 == '=' -> RattleTokenTypes.EQ_EQ
                ch == '!' && c1 == '=' -> RattleTokenTypes.NE
                ch == ':' && c1 == ':' -> RattleTokenTypes.COLON_COLON
                ch == '-' && c1 == '>' -> RattleTokenTypes.ARROW
                ch == '=' && c1 == '>' -> RattleTokenTypes.FAT_ARROW
                ch == '.' && c1 == '.' -> RattleTokenTypes.DOT_DOT
                ch == '+' && c1 == '=' -> RattleTokenTypes.PLUS_EQ
                ch == '-' && c1 == '=' -> RattleTokenTypes.MINUS_EQ
                ch == '*' && c1 == '=' -> RattleTokenTypes.STAR_EQ
                ch == '/' && c1 == '=' -> RattleTokenTypes.SLASH_EQ
                ch == '%' && c1 == '=' -> RattleTokenTypes.PERCENT_EQ
                ch == '&' && c1 == '=' -> RattleTokenTypes.AND_EQ
                ch == '|' && c1 == '=' -> RattleTokenTypes.OR_EQ
                ch == '^' && c1 == '=' -> RattleTokenTypes.CARET_EQ
                else -> null
            }
            if (two != null) {
                tokenEnd = tokenStart + 2
                tokenType = two
                return
            }
        }

        // 1-char punctuation
        val one = when (ch) {
            '+' -> RattleTokenTypes.PLUS
            '-' -> RattleTokenTypes.MINUS
            '*' -> RattleTokenTypes.STAR
            '/' -> RattleTokenTypes.SLASH
            '%' -> RattleTokenTypes.PERCENT
            '&' -> RattleTokenTypes.AND
            '|' -> RattleTokenTypes.OR
            '^' -> RattleTokenTypes.CARET
            '<' -> RattleTokenTypes.LT
            '>' -> RattleTokenTypes.GT
            '=' -> RattleTokenTypes.EQ
            '!' -> RattleTokenTypes.BANG
            '(' -> RattleTokenTypes.LPAREN
            ')' -> RattleTokenTypes.RPAREN
            '[' -> RattleTokenTypes.LBRACKET
            ']' -> RattleTokenTypes.RBRACKET
            '{' -> RattleTokenTypes.LBRACE
            '}' -> RattleTokenTypes.RBRACE
            ',' -> RattleTokenTypes.COMMA
            ':' -> RattleTokenTypes.COLON
            ';' -> RattleTokenTypes.SEMICOLON
            '.' -> RattleTokenTypes.DOT
            '?' -> RattleTokenTypes.QUESTION
            '#' -> RattleTokenTypes.POUND
            '@' -> RattleTokenTypes.AT
            '$' -> RattleTokenTypes.DOLLAR
            else -> null
        }
        if (one != null) {
            tokenEnd = tokenStart + 1
            tokenType = one
            return
        }

        // Non-ASCII tokens inside embedded AnTT contract blocks (e.g., ≡, ≤, ×, →, ↦, λ, ℕ, ⦃, ⦄)
        if (ch.code >= 0x80) {
            var pos = tokenStart + 1
            while (pos < endOffset && buffer[pos].code >= 0x80 && !buffer[pos].isWhitespace() &&
                buffer[pos] != '«' && buffer[pos] != '»' && buffer[pos] != '⦃' && buffer[pos] != '⦄'
            ) {
                pos++
            }
            tokenEnd = pos
            tokenType = RattleTokenTypes.ANTT_TOKEN
            return
        }

        tokenEnd = tokenStart + 1
        tokenType = TokenType.BAD_CHARACTER
    }

    private fun matchRawString(start: Int): Int {
        var pos = start
        if (pos < endOffset && (buffer[pos] == 'b' || buffer[pos] == 'c')) {
            pos++
        }
        if (pos >= endOffset || buffer[pos] != 'r') return start
        pos++
        var hashes = 0
        while (pos < endOffset && buffer[pos] == '#') {
            hashes++
            pos++
        }
        if (pos >= endOffset || buffer[pos] != '"') return start
        pos++
        while (pos < endOffset) {
            if (buffer[pos] == '"') {
                var closing = 0
                while (closing < hashes && pos + 1 + closing < endOffset && buffer[pos + 1 + closing] == '#') {
                    closing++
                }
                if (closing == hashes) {
                    return pos + 1 + hashes
                }
            }
            pos++
        }
        return endOffset
    }

    private fun scanQuoted(quoteStart: Int, quote: Char): Int {
        var pos = quoteStart + 1
        while (pos < endOffset) {
            val c = buffer[pos]
            if (c == '\\') {
                pos += if (pos + 1 < endOffset) 2 else 1
            } else if (c == quote) {
                return pos + 1
            } else {
                pos++
            }
        }
        return endOffset
    }

    /** The end of the character that starts at the quote, or [quoteStart] when the quote starts a lifetime. */
    private fun tryScanCharLiteral(quoteStart: Int): Int {
        val pos = quoteStart + 1
        if (pos >= endOffset || buffer[pos] == '\n') return quoteStart
        if (buffer[pos] == '\\') {
            var p = pos
            while (p < endOffset && buffer[p] != '\n') {
                if (buffer[p] == '\\') {
                    p += 2
                } else if (buffer[p] == '\'') {
                    return p + 1
                } else {
                    p++
                }
            }
            return quoteStart
        }
        if (buffer[pos] == '\'') return quoteStart
        // a character outside the basic plane takes two `Char`s
        val length = if (Character.isHighSurrogate(buffer[pos]) && pos + 1 < endOffset) 2 else 1
        return if (pos + length < endOffset && buffer[pos + length] == '\'') pos + length + 1 else quoteStart
    }

    /**
     * The digits, fraction and exponent of a number, and then the rest of its last word: `0xFF_u8`, `1.5e-3f32`.
     * After the `.` of a field access only the digits are taken, so that `pair.0.1` has two indices and not the
     * float `0.1`.
     */
    private fun scanNumber(start: Int): Int {
        if (isAfterFieldDot(start)) {
            isTupleIndex = true
            return wordEnd(start)
        }
        var end = decimalEnd(start)
        // the point of `1.`, and not that of `1..2` or `1.max(2)`
        if (charAt(end) == '.' && charAt(end + 1) != '.' && !isIdentPart(charAt(end + 1))) return end + 1
        if (charAt(end) == '.' && charAt(end + 1) in '0'..'9') end = decimalEnd(end + 1)
        // the `e-` of `1e-3`; an exponent with no sign is read as a suffix is
        if ((charAt(end) == 'e' || charAt(end) == 'E') && (charAt(end + 1) == '+' || charAt(end + 1) == '-')) end += 2
        return wordEnd(end)
    }

    /** True after the `.` of `pair.0`, and not after the `..` of `0..1`. */
    private fun isAfterFieldDot(start: Int): Boolean =
        start > 0 && buffer[start - 1] == '.' && (start < 2 || buffer[start - 2] != '.')

    private fun charAt(index: Int): Char = if (index < endOffset) buffer[index] else '\u0000'

    private fun decimalEnd(start: Int): Int {
        var end = start
        while (end < endOffset && (buffer[end] in '0'..'9' || buffer[end] == '_')) end++
        return end
    }

    private fun wordEnd(start: Int): Int {
        var end = start
        while (end < endOffset && isIdentPart(buffer[end])) end++
        return end
    }

    private fun isIdentStart(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c == '_'

    private fun isIdentPart(c: Char): Boolean = isIdentStart(c) || c in '0'..'9'
}
