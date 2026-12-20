package com.anthropic.rattle.ide.antt

import com.anthropic.rattle.ide.antt.lexer.AnTTLexer
import com.anthropic.rattle.ide.antt.lexer.AnTTTokenTypes
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AnTTLexerTest {
    private fun lex(code: String): List<Pair<IElementType, String>> {
        val lexer = AnTTLexer()
        lexer.start(code)
        val tokens = mutableListOf<Pair<IElementType, String>>()
        while (lexer.tokenType != null) {
            val tt = lexer.tokenType!!
            if (tt != TokenType.WHITE_SPACE) {
                tokens += tt to code.substring(lexer.tokenStart, lexer.tokenEnd)
            }
            lexer.advance()
        }
        return tokens
    }

    @Test
    fun `lexes AnTT keywords, types, constants, holes, and comments`() {
        val code = """
            -- line comment
            {- nested {- block -} comment -}
            from Prim.Native.Nat use ℕ, ◌≤◌
            abbrev pub Lags : List ℕ → Type 0
            pub write_all-needs ⦃t : 𝕀⦄ : 𝔽 → ?goal
            x = {! todo !}
            y = «escaped-name» b'\x0a' "str" 0xFF 4096
        """.trimIndent()
        val tokens = lex(code)
        assertFalse(tokens.any { it.first == TokenType.BAD_CHARACTER })
        assertEquals(AnTTTokenTypes.LINE_COMMENT, tokens[0].first)
        assertEquals(AnTTTokenTypes.BLOCK_COMMENT, tokens[1].first)
        assertEquals("{- nested {- block -} comment -}", tokens[1].second)

        val map = tokens.toMap()
        assertEquals("from", tokens.first { it.first == AnTTTokenTypes.KW_FROM }.second)
        assertEquals("use", tokens.first { it.first == AnTTTokenTypes.KW_USE }.second)
        assertEquals("ℕ", tokens.first { it.first == AnTTTokenTypes.TYPE_IDENT && it.second == "ℕ" }.second)
        assertEquals("abbrev", tokens.first { it.first == AnTTTokenTypes.KW_ABBREV }.second)
        assertEquals("→", tokens.first { it.first == AnTTTokenTypes.ARROW }.second)
        assertEquals("Type", tokens.first { it.first == AnTTTokenTypes.KW_TYPE }.second)
        assertEquals("write_all-needs", tokens.first { it.first == AnTTTokenTypes.IDENTIFIER && it.second == "write_all-needs" }.second)
        assertEquals("⦃", tokens.first { it.first == AnTTTokenTypes.LDOUBLE_BRACE }.second)
        assertEquals("⦄", tokens.first { it.first == AnTTTokenTypes.RDOUBLE_BRACE }.second)
        assertEquals("𝕀", tokens.first { it.first == AnTTTokenTypes.CONSTANT && it.second == "𝕀" }.second)
        assertEquals("𝔽", tokens.first { it.first == AnTTTokenTypes.CONSTANT && it.second == "𝔽" }.second)
        assertEquals("?goal", tokens.first { it.first == AnTTTokenTypes.HOLE }.second)
        assertEquals("{!", tokens.first { it.first == AnTTTokenTypes.HOLE_OPEN }.second)
        assertEquals("!}", tokens.first { it.first == AnTTTokenTypes.HOLE_CLOSE }.second)
        assertEquals("«escaped-name»", tokens.first { it.first == AnTTTokenTypes.ESCAPED_NAME }.second)
        assertEquals("b'\\x0a'", tokens.first { it.first == AnTTTokenTypes.BYTE_LITERAL }.second)
        assertEquals("\"str\"", tokens.first { it.first == AnTTTokenTypes.STRING }.second)
        assertEquals("0xFF", tokens.first { it.first == AnTTTokenTypes.NUMBER && it.second == "0xFF" }.second)
        assertEquals("4096", tokens.first { it.first == AnTTTokenTypes.NUMBER && it.second == "4096" }.second)
        assertFalse(map.isEmpty())
    }
}
