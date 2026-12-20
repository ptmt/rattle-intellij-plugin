package com.anthropic.rattle.ide.antt.parser

import com.anthropic.rattle.ide.antt.lexer.AnTTTokenTypes
import com.anthropic.rattle.ide.antt.psi.AnTTElementTypes
import com.intellij.lang.ASTNode
import com.intellij.lang.PsiBuilder
import com.intellij.lang.PsiParser
import com.intellij.psi.tree.IElementType

class AnTTParser : PsiParser {
    override fun parse(root: IElementType, builder: PsiBuilder): ASTNode {
        val rootMark = builder.mark()
        while (!builder.eof()) {
            val before = builder.currentOffset
            parseTopLevel(builder)
            if (builder.currentOffset == before && !builder.eof()) {
                builder.advanceLexer()
            }
        }
        rootMark.done(root)
        return builder.treeBuilt
    }

    private fun parseTopLevel(builder: PsiBuilder) {
        if (!isAtLineStart(builder)) {
            parseExprToken(builder)
            return
        }

        val mark = builder.mark()
        var hasPrefix = false
        while (builder.tokenType in DECL_MODIFIERS) {
            hasPrefix = true
            builder.advanceLexer()
        }

        when (builder.tokenType) {
            AnTTTokenTypes.KW_FROM -> {
                builder.advanceLexer()
                consumeUntilNextTopLevel(builder)
                mark.done(AnTTElementTypes.IMPORT_DECL)
            }
            AnTTTokenTypes.KW_MOD, AnTTTokenTypes.KW_MODULE -> {
                builder.advanceLexer()
                consumeDeclName(builder)
                consumeUntilNextTopLevel(builder)
                mark.done(AnTTElementTypes.MOD_DECL)
            }
            AnTTTokenTypes.KW_DATA -> {
                builder.advanceLexer()
                consumeModifiersAndName(builder)
                consumeUntilNextTopLevel(builder)
                mark.done(AnTTElementTypes.DATA_DECL)
            }
            AnTTTokenTypes.KW_RECORD -> {
                builder.advanceLexer()
                if (builder.tokenType == AnTTTokenTypes.LBRACE) {
                    // `record { ... }` expression, not a record declaration
                    mark.rollbackTo()
                    parseExprToken(builder)
                } else {
                    consumeModifiersAndName(builder)
                    consumeUntilNextTopLevel(builder)
                    mark.done(AnTTElementTypes.RECORD_DECL)
                }
            }
            AnTTTokenTypes.KW_ABBREV, AnTTTokenTypes.KW_UNFOLDABLE -> {
                builder.advanceLexer()
                consumeModifiersAndName(builder)
                consumeUntilNextTopLevel(builder)
                mark.done(AnTTElementTypes.ABBREV_DECL)
            }
            AnTTTokenTypes.KW_AXIOM -> {
                builder.advanceLexer()
                consumeModifiersAndName(builder)
                consumeUntilNextTopLevel(builder)
                mark.done(AnTTElementTypes.AXIOM_DECL)
            }
            AnTTTokenTypes.KW_RULESET -> {
                builder.advanceLexer()
                consumeModifiersAndName(builder)
                consumeUntilNextTopLevel(builder)
                mark.done(AnTTElementTypes.RULESET_DECL)
            }
            AnTTTokenTypes.IDENTIFIER, AnTTTokenTypes.TYPE_IDENT, AnTTTokenTypes.ESCAPED_NAME -> {
                if (isTypeSignatureHead(builder)) {
                    builder.advanceLexer() // declaration name
                    consumeUntilNextTopLevel(builder)
                    mark.done(AnTTElementTypes.DEF_DECL)
                } else if (hasPrefix) {
                    mark.rollbackTo()
                    parseExprToken(builder)
                } else {
                    mark.drop()
                    parseExprToken(builder)
                }
            }
            else -> {
                if (hasPrefix) {
                    mark.rollbackTo()
                } else {
                    mark.drop()
                }
                parseExprToken(builder)
            }
        }
    }

    private fun isTypeSignatureHead(builder: PsiBuilder): Boolean {
        var i = 1
        var braceDepth = 0
        while (i <= 24) {
            val tt = builder.lookAhead(i) ?: return false
            when (tt) {
                AnTTTokenTypes.LBRACE, AnTTTokenTypes.LDOUBLE_BRACE -> braceDepth++
                AnTTTokenTypes.RBRACE, AnTTTokenTypes.RDOUBLE_BRACE -> if (braceDepth > 0) braceDepth-- else return false
                AnTTTokenTypes.COLON if braceDepth == 0 -> return true
                AnTTTokenTypes.EQ if braceDepth == 0 -> return false
            }
            i++
        }
        return false
    }

    private fun consumeModifiersAndName(builder: PsiBuilder) {
        while (builder.tokenType in DECL_MODIFIERS) {
            builder.advanceLexer()
        }
        consumeDeclName(builder)
    }

    private fun consumeDeclName(builder: PsiBuilder) {
        val tt = builder.tokenType
        if (tt == AnTTTokenTypes.IDENTIFIER || tt == AnTTTokenTypes.TYPE_IDENT || tt == AnTTTokenTypes.ESCAPED_NAME) {
            builder.advanceLexer()
        }
    }

    private fun consumeUntilNextTopLevel(builder: PsiBuilder) {
        while (!builder.eof() && !isAtLineStart(builder)) {
            val before = builder.currentOffset
            parseExprToken(builder)
            if (builder.currentOffset == before && !builder.eof()) {
                builder.advanceLexer()
            }
        }
    }

    private fun parseExprToken(builder: PsiBuilder) {
        when (builder.tokenType) {
            AnTTTokenTypes.HOLE -> {
                val m = builder.mark()
                builder.advanceLexer()
                m.done(AnTTElementTypes.HOLE_EXPR)
            }
            AnTTTokenTypes.HOLE_OPEN -> {
                val m = builder.mark()
                parseBalanced(builder, AnTTTokenTypes.HOLE_OPEN, AnTTTokenTypes.HOLE_CLOSE)
                m.done(AnTTElementTypes.HOLE_EXPR)
            }
            AnTTTokenTypes.LBRACE -> parseBlock(builder, AnTTTokenTypes.LBRACE, AnTTTokenTypes.RBRACE)
            AnTTTokenTypes.LBRACKET -> parseBlock(builder, AnTTTokenTypes.LBRACKET, AnTTTokenTypes.RBRACKET)
            AnTTTokenTypes.IDENTIFIER, AnTTTokenTypes.TYPE_IDENT -> {
                val m = builder.mark()
                builder.advanceLexer()
                m.done(AnTTElementTypes.IDENT_REF)
            }
            else -> if (!builder.eof()) builder.advanceLexer()
        }
    }

    private fun parseBlock(builder: PsiBuilder, open: IElementType, close: IElementType) {
        val m = builder.mark()
        builder.advanceLexer() // open
        while (!builder.eof() && builder.tokenType != close) {
            val before = builder.currentOffset
            parseExprToken(builder)
            if (builder.currentOffset == before && !builder.eof()) {
                builder.advanceLexer()
            }
        }
        if (builder.tokenType == close) builder.advanceLexer()
        m.done(AnTTElementTypes.BLOCK)
    }

    private fun parseBalanced(builder: PsiBuilder, open: IElementType, close: IElementType) {
        builder.advanceLexer()
        var depth = 1
        while (!builder.eof() && depth > 0) {
            when (builder.tokenType) {
                open -> {
                    depth++
                    builder.advanceLexer()
                }
                close -> {
                    depth--
                    builder.advanceLexer()
                }
                else -> builder.advanceLexer()
            }
        }
    }

    private fun isAtLineStart(builder: PsiBuilder): Boolean {
        val offset = builder.currentOffset
        if (offset == 0) return true
        val text = builder.originalText
        return offset - 1 < text.length && text[offset - 1] == '\n'
    }

    companion object {
        private val DECL_MODIFIERS = setOf(
            AnTTTokenTypes.KW_PUB,
            AnTTTokenTypes.KW_INSTANCE,
            AnTTTokenTypes.KW_PATTERN,
            AnTTTokenTypes.KW_MUTUAL,
        )
    }
}
