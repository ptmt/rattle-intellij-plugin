package com.anthropic.rattle.ide.rattle

import com.anthropic.rattle.ide.rattle.lexer.RattleLexer
import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RattleLexerTest {
    private fun lex(code: String): List<Pair<IElementType, String>> {
        val lexer = RattleLexer()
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
    fun `lexes standard and contract keywords`() {
        val tokens = lex("pub fn foo() requires ensures ghost let mut Self _ async unsafe")
        val types = tokens.map { it.first }
        assertEquals(
            listOf(
                RattleTokenTypes.KW_PUB,
                RattleTokenTypes.KW_FN,
                RattleTokenTypes.IDENTIFIER,
                RattleTokenTypes.LPAREN,
                RattleTokenTypes.RPAREN,
                RattleTokenTypes.KW_REQUIRES,
                RattleTokenTypes.KW_ENSURES,
                RattleTokenTypes.KW_GHOST,
                RattleTokenTypes.KW_LET,
                RattleTokenTypes.KW_MUT,
                RattleTokenTypes.KW_SELF_TYPE,
                RattleTokenTypes.KW_UNDERSCORE,
                RattleTokenTypes.KW_ASYNC,
                RattleTokenTypes.KW_UNSAFE,
            ),
            types,
        )
    }

    @Test
    fun `lexes doc, line, and nested block comments`() {
        val code = """
            //! inner doc
            /// outer doc
            // normal line
            /* outer /* nested */ comment */
            fn ok() {}
        """.trimIndent()
        val tokens = lex(code)
        assertEquals(RattleTokenTypes.DOC_COMMENT, tokens[0].first)
        assertEquals(RattleTokenTypes.DOC_COMMENT, tokens[1].first)
        assertEquals(RattleTokenTypes.LINE_COMMENT, tokens[2].first)
        assertEquals(RattleTokenTypes.BLOCK_COMMENT, tokens[3].first)
        assertEquals("/* outer /* nested */ comment */", tokens[3].second)
        assertEquals(RattleTokenTypes.KW_FN, tokens[4].first)
    }

    @Test
    fun `lexes numbers, ranges, strings, chars, and lifetimes`() {
        val code = """0xFF_u8 0b1010 0o77 3.14e-2f64 0..=10 "hi\n" r#"raw "q""# 'a' '\n' b'x' 'src"""
        val tokens = lex(code)
        assertEquals(
            listOf(
                RattleTokenTypes.NUMBER to "0xFF_u8",
                RattleTokenTypes.NUMBER to "0b1010",
                RattleTokenTypes.NUMBER to "0o77",
                RattleTokenTypes.NUMBER to "3.14e-2f64",
                RattleTokenTypes.NUMBER to "0",
                RattleTokenTypes.DOT_DOT_EQ to "..=",
                RattleTokenTypes.NUMBER to "10",
                RattleTokenTypes.STRING to "\"hi\\n\"",
                RattleTokenTypes.STRING to "r#\"raw \"q\"\"#",
                RattleTokenTypes.CHAR to "'a'",
                RattleTokenTypes.CHAR to "'\\n'",
                RattleTokenTypes.CHAR to "b'x'",
                RattleTokenTypes.LIFETIME to "'src",
            ),
            tokens,
        )
    }

    @Test
    fun `lexes embedded AnTT unicode tokens without bad characters`() {
        val code = """
            fn copy() -> u8
                requires io { specs.Behind io.old [] × (length xs ≤ 4096) }
                ensures io { elim result [ Ok _ ↦ specs.IsDone io.new | Err _ ↦ «fail-state» ] }
            { 0 }
        """.trimIndent()
        val tokens = lex(code)
        assertFalse(tokens.any { it.first == TokenType.BAD_CHARACTER })
        assertTrue(tokens.any { it.first == RattleTokenTypes.ANTT_TOKEN && it.second == "×" })
        assertTrue(tokens.any { it.first == RattleTokenTypes.ANTT_TOKEN && it.second == "≤" })
        assertTrue(tokens.any { it.first == RattleTokenTypes.ANTT_TOKEN && it.second == "↦" })
        assertTrue(tokens.any { it.first == RattleTokenTypes.ANTT_TOKEN && it.second == "«fail-state»" })
    }

    private fun texts(code: String): List<String> = lex(code).map { it.second }

    @Test
    fun `gives the operators that can also close brackets as single characters`() {
        // the parser joins them where an operator stands; in `Vec<Vec<u8>>`, `&&x` and `|| value` they are apart
        assertEquals(listOf(">", ">", ">", ">", "=", ">", "="), texts(">> >>= >="))
        assertEquals(listOf("<", "<", "<", "<=", "<="), texts("<< <<= <="))
        assertEquals(listOf("&", "&", "|", "|", "&=", "|="), texts("&& || &= |="))
        assertEquals(listOf("Vec", "<", "Vec", "<", "u8", ">", ">"), texts("Vec<Vec<u8>>"))
        assertEquals(listOf("->", "=>", "==", "!=", "..=", "..", "::"), texts("-> => == != ..= .. ::"))
        val types = lex(">> && ||").map { it.first }.toSet()
        assertEquals(setOf<IElementType>(RattleTokenTypes.GT, RattleTokenTypes.AND, RattleTokenTypes.OR), types)
        // they are still operators to the highlighter
        assertTrue(types.all { RattleTokenTypes.OPERATORS.contains(it) })
    }

    @Test
    fun `takes only the digits of a number after the dot of a field`() {
        assertEquals(listOf("pair", ".", "0", ".", "1"), texts("pair.0.1"))
        assertEquals(listOf("x", ".", "0", ".", "1", ".", "2"), texts("x.0.1.2"))
        assertEquals(listOf("1", "..", "2"), texts("1..2"))
        assertEquals(listOf("0", "..", "1.5"), texts("0..1.5"))
        assertEquals(listOf("1", ".", "max", "(", "2", ")"), texts("1.max(2)"))
        assertEquals(listOf("1.5", ".", "floor"), texts("1.5.floor"))
        assertEquals(listOf("a", ".", "0", "..", "b", ".", "1"), texts("a.0..b.1"))
        assertEquals(listOf("t", ".", "0", ".", "1"), texts("t.0 .1"))
    }

    @Test
    fun `a number ends as it does for the compiler`() {
        // the cases of `a_token_ends_with_its_suffix` in the compiler's tests
        for ((text, first) in listOf(
            "4a1e-4466" to "4a1e", "1u8.5" to "1u8", "1e5.0" to "1e5", "1e1e+1" to "1e1e", "0x1e-3" to "0x1e",
            "1.2.3" to "1.2", "1_.5_E+3f32.0" to "1_.5_E+3f32", "b'a>" to "b", "1_0. " to "1_0.", "1.5e-3-1" to "1.5e-3",
            "1usize-1" to "1usize",
        )) {
            assertEquals(text, first, texts(text).first())
        }
    }

    @Test
    fun `lexes dollars, raw names, and quotes that are characters or lifetimes`() {
        assertEquals(
            listOf(RattleTokenTypes.DOLLAR to "$", RattleTokenTypes.IDENTIFIER to "name", RattleTokenTypes.COLON to ":", RattleTokenTypes.IDENTIFIER to "ident"),
            lex("\$name:ident"),
        )
        // `r#type` is a name; `r#name` is not one word, since `name` is no keyword
        assertEquals(listOf(RattleTokenTypes.IDENTIFIER to "r#type"), lex("r#type"))
        assertEquals(listOf("r", "#", "name"), texts("r#name"))
        assertEquals(listOf("r", "#", "self"), texts("r#self"))
        assertEquals(listOf(RattleTokenTypes.CHAR to "'≤'", RattleTokenTypes.CHAR to "'\\u{1F600}'", RattleTokenTypes.CHAR to "'\\''"), lex("'≤' '\\u{1F600}' '\\''"))
        assertEquals(listOf(RattleTokenTypes.IDENTIFIER to "b", RattleTokenTypes.LIFETIME to "'a"), lex("b'a"))
        assertEquals(listOf(RattleTokenTypes.LIFETIME to "'a", RattleTokenTypes.COLON to ":", RattleTokenTypes.KW_LOOP to "loop"), lex("'a: loop"))
        assertEquals(listOf(RattleTokenTypes.STRING to "c\"text\"", RattleTokenTypes.STRING to "br#\"raw\"#", RattleTokenTypes.STRING to "cr\"raw\""), lex("c\"text\" br#\"raw\"# cr\"raw\""))
    }

    @Test
    fun `the lexer can restart at any token`() {
        val code = "fn f(a: Vec<Vec<u8>>) -> u8 { pair.0.1 >> 2 && x || 1.5e-3 > 'c' as u8 }"
        val whole = lex(code)
        val lexer = RattleLexer()
        lexer.start(code)
        val starts = ArrayList<Int>()
        while (lexer.tokenType != null) {
            // the state marks the index of a tuple field for the highlighter; it is not needed to go on lexing
            val isIndex = code.substring(lexer.tokenStart, lexer.tokenEnd).let { it == "0" || it == "1" }
            assertEquals(if (isIndex) 1 else 0, lexer.state)
            starts += lexer.tokenStart
            lexer.advance()
        }
        for (start in starts) {
            val restarted = RattleLexer()
            restarted.start(code, start, code.length, 0)
            val rest = mutableListOf<Pair<IElementType, String>>()
            while (restarted.tokenType != null) {
                if (restarted.tokenType != TokenType.WHITE_SPACE) rest += restarted.tokenType!! to code.substring(restarted.tokenStart, restarted.tokenEnd)
                restarted.advance()
            }
            assertEquals("from $start", whole.takeLast(rest.size), rest)
        }
    }
}
