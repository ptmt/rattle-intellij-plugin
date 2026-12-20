package com.anthropic.rattle.ide.antt.lexer

import com.intellij.lexer.LexerBase
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType

class AnTTLexer : LexerBase() {
    private var buffer: CharSequence = ""
    private var startOffset: Int = 0
    private var endOffset: Int = 0
    private var tokenStart: Int = 0
    private var tokenEnd: Int = 0
    private var tokenType: IElementType? = null

    override fun start(buffer: CharSequence, startOffset: Int, endOffset: Int, initialState: Int) {
        this.buffer = buffer
        this.startOffset = startOffset
        this.endOffset = endOffset
        this.tokenStart = startOffset
        this.tokenEnd = startOffset
        this.tokenType = null
        advance()
    }

    override fun getState(): Int = 0

    override fun getTokenType(): IElementType? = tokenType

    override fun getTokenStart(): Int = tokenStart

    override fun getTokenEnd(): Int = tokenEnd

    override fun getBufferSequence(): CharSequence = buffer

    override fun getBufferEnd(): Int = endOffset

    override fun advance() {
        tokenStart = tokenEnd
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

        // Nested block comment `{- ... -}`
        if (ch == '{' && tokenStart + 1 < endOffset && buffer[tokenStart + 1] == '-') {
            var pos = tokenStart + 2
            var depth = 1
            while (pos < endOffset && depth > 0) {
                if (buffer[pos] == '{' && pos + 1 < endOffset && buffer[pos + 1] == '-') {
                    depth++
                    pos += 2
                } else if (buffer[pos] == '-' && pos + 1 < endOffset && buffer[pos + 1] == '}') {
                    depth--
                    pos += 2
                } else {
                    pos++
                }
            }
            tokenEnd = pos
            tokenType = AnTTTokenTypes.BLOCK_COMMENT
            return
        }

        // Hole delimiters `{!` and `!}`
        if (ch == '{' && tokenStart + 1 < endOffset && buffer[tokenStart + 1] == '!') {
            tokenEnd = tokenStart + 2
            tokenType = AnTTTokenTypes.HOLE_OPEN
            return
        }
        if (ch == '!' && tokenStart + 1 < endOffset && buffer[tokenStart + 1] == '}') {
            tokenEnd = tokenStart + 2
            tokenType = AnTTTokenTypes.HOLE_CLOSE
            return
        }

        // Line comment `-- ...`
        if (ch == '-' && tokenStart + 1 < endOffset && buffer[tokenStart + 1] == '-') {
            var pos = tokenStart + 2
            while (pos < endOffset && buffer[pos] != '\n') pos++
            tokenEnd = pos
            tokenType = AnTTTokenTypes.LINE_COMMENT
            return
        }

        // Escaped name `«...»`
        if (ch == '«') {
            var pos = tokenStart + 1
            while (pos < endOffset && buffer[pos] != '»' && !buffer[pos].isWhitespace()) pos++
            if (pos < endOffset && buffer[pos] == '»') pos++
            tokenEnd = pos
            tokenType = AnTTTokenTypes.ESCAPED_NAME
            return
        }

        // String literal `"..."`
        if (ch == '"') {
            var pos = tokenStart + 1
            while (pos < endOffset && buffer[pos] != '\n') {
                if (buffer[pos] == '\\') {
                    pos += if (pos + 1 < endOffset) 2 else 1
                } else if (buffer[pos] == '"') {
                    pos++
                    break
                } else {
                    pos++
                }
            }
            tokenEnd = pos
            tokenType = AnTTTokenTypes.STRING
            return
        }

        // Byte literal `b'...'`
        if (ch == 'b' && tokenStart + 1 < endOffset && buffer[tokenStart + 1] == '\'') {
            var pos = tokenStart + 2
            while (pos < endOffset && buffer[pos] != '\n') {
                if (buffer[pos] == '\\') {
                    pos += if (pos + 1 < endOffset) 2 else 1
                } else if (buffer[pos] == '\'') {
                    pos++
                    break
                } else {
                    pos++
                }
            }
            tokenEnd = pos
            tokenType = AnTTTokenTypes.BYTE_LITERAL
            return
        }

        // Single-char structural delimiters
        val delim = when (ch) {
            '(' -> AnTTTokenTypes.LPAREN
            ')' -> AnTTTokenTypes.RPAREN
            '[' -> AnTTTokenTypes.LBRACKET
            ']' -> AnTTTokenTypes.RBRACKET
            '{' -> AnTTTokenTypes.LBRACE
            '}' -> AnTTTokenTypes.RBRACE
            '⦃' -> AnTTTokenTypes.LDOUBLE_BRACE
            '⦄' -> AnTTTokenTypes.RDOUBLE_BRACE
            ',' -> AnTTTokenTypes.COMMA
            ';' -> AnTTTokenTypes.SEMICOLON
            '@' -> AnTTTokenTypes.AT
            else -> null
        }
        if (delim != null) {
            tokenEnd = tokenStart + 1
            tokenType = delim
            return
        }

        // Dot or `..`
        if (ch == '.') {
            if (tokenStart + 1 < endOffset && buffer[tokenStart + 1] == '.' &&
                (tokenStart + 2 >= endOffset || isWordBoundary(buffer[tokenStart + 2]))
            ) {
                tokenEnd = tokenStart + 2
                tokenType = AnTTTokenTypes.DOT_DOT
            } else {
                tokenEnd = tokenStart + 1
                tokenType = AnTTTokenTypes.DOT
            }
            return
        }

        // Word-like token (identifiers, keywords, numbers, holes, operators)
        var pos = tokenStart + 1
        while (pos < endOffset && !isWordBoundary(buffer[pos])) {
            // Stop before `!}` inside a hole
            if (buffer[pos] == '!' && pos + 1 < endOffset && buffer[pos + 1] == '}') break
            pos++
        }
        tokenEnd = pos
        val text = buffer.subSequence(tokenStart, tokenEnd).toString()

        tokenType = classifyWord(text)
    }

    private fun classifyWord(text: String): IElementType {
        AnTTTokenTypes.KEYWORD_MAP[text]?.let { return it }

        if (text.startsWith("?")) return AnTTTokenTypes.HOLE

        if (isNumberLiteral(text)) return AnTTTokenTypes.NUMBER

        val first = text[0]
        if (first in 'A'..'Z' || first == 'ℕ' || first == 'ℤ' || first == 'ℚ' || first == 'ℝ') {
            return AnTTTokenTypes.TYPE_IDENT
        }

        if (isSymbolicOperator(text)) return AnTTTokenTypes.OPERATOR

        return AnTTTokenTypes.IDENTIFIER
    }

    private fun isNumberLiteral(text: String): Boolean {
        if (text.startsWith("0x") && text.length > 2) {
            return text.substring(2).all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == '_' }
        }
        if (text.startsWith("0o") && text.length > 2) {
            return text.substring(2).all { it in '0'..'7' || it == '_' }
        }
        if (text.startsWith("0b") && text.length > 2) {
            return text.substring(2).all { it == '0' || it == '1' || it == '_' }
        }
        return text[0] in '0'..'9' && text.all { it in '0'..'9' || it == '_' }
    }

    private fun isSymbolicOperator(text: String): Boolean {
        return text.all { c -> !c.isLetterOrDigit() && c != '_' && c != '\'' }
    }

    private fun isWordBoundary(c: Char): Boolean =
        c.isWhitespace() || c == '"' || c == '(' || c == ')' || c == '[' || c == ']' ||
            c == ',' || c == '.' || c == ';' || c == '@' || c == '{' || c == '}' ||
            c == '«' || c == '»' || c == '⦃' || c == '⦄'
}
