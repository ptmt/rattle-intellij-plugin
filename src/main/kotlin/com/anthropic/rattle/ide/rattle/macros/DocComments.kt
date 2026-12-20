package com.anthropic.rattle.ide.rattle.macros

import com.anthropic.rattle.ide.rattle.lexer.RattleLexer
import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes

/**
 * A macro sees a doc comment in its arguments as the attribute `#[doc = r".."]`, or as an inner one, and so
 * does a derive in its type (`compiler/syntax/expand/src/docs.rt`). Anywhere else a doc comment is only a
 * comment.
 */
internal object DocComments {
    /** A cheap test that spares most texts the lexer (`may_have_any`). */
    fun mayHaveAny(text: CharSequence): Boolean =
        text.contains('/') && (text.contains("///") || text.contains("//!") || text.contains("/*"))

    /** The text with each doc comment made an attribute, or `null` if it has none. */
    fun toAttributes(text: CharSequence): RewrittenText? {
        if (!mayHaveAny(text)) return null
        var builder: RewrittenText.Builder? = null
        var copied = 0
        val lexer = RattleLexer()
        lexer.start(text, 0, text.length, 0)
        while (lexer.tokenType != null) {
            if (RattleTokenTypes.COMMENTS.contains(lexer.tokenType)) {
                val attribute = attributeFor(text.subSequence(lexer.tokenStart, lexer.tokenEnd))
                if (attribute != null) {
                    val rewritten = builder ?: RewrittenText.Builder(text).also { builder = it }
                    rewritten.copy(copied, lexer.tokenStart)
                    rewritten.insert(attribute)
                    copied = lexer.tokenEnd
                }
            }
            lexer.advance()
        }
        val rewritten = builder ?: return null
        rewritten.copy(copied, text.length)
        return rewritten.build()
    }

    /** It is `null` for a plain comment, such as one that starts with four slashes, or with a slash and three stars. */
    fun attributeFor(comment: CharSequence): String? {
        if (comment.length < 3) return null
        val opener = comment.subSequence(0, 3).toString()
        val rest = comment.subSequence(3, comment.length).toString()
        val pound = when {
            opener == "//!" || opener == "/*!" -> "#!"
            opener == "///" && !rest.startsWith("/") -> "#"
            opener == "/**" && !rest.startsWith("*") -> "#"
            else -> return null
        }
        val inside = if (opener.startsWith("//")) {
            rest.removeSuffix("\r")
        } else {
            if (!rest.endsWith("*/")) return null
            rest.substring(0, rest.length - 2)
        }
        val hashes = hashesFor(inside)
        return "$pound[doc = r$hashes\"${inside.replace("\r\n", "\n")}\"$hashes] "
    }

    /** The fewest with which a raw string can hold this text. */
    private fun hashesFor(text: String): String {
        var hashes = 0
        var needed = 0
        for (char in text) {
            needed = when {
                char == '"' -> 1
                char == '#' && needed > 0 -> needed + 1
                else -> 0
            }
            if (needed > hashes) hashes = needed
        }
        return "#".repeat(hashes)
    }
}
