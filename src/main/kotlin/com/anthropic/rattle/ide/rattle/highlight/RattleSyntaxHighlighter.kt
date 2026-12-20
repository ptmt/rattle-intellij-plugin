package com.anthropic.rattle.ide.rattle.highlight

import com.anthropic.rattle.ide.rattle.lexer.RattleLexer
import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.intellij.lexer.Lexer
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.HighlighterColors
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.colors.TextAttributesKey.createTextAttributesKey
import com.intellij.openapi.fileTypes.SyntaxHighlighter
import com.intellij.openapi.fileTypes.SyntaxHighlighterBase
import com.intellij.openapi.fileTypes.SyntaxHighlighterFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType

object RattleHighlightKeys {
    @JvmField val KEYWORD: TextAttributesKey =
        createTextAttributesKey("RATTLE_KEYWORD", DefaultLanguageHighlighterColors.KEYWORD)
    @JvmField val CONTRACT_KEYWORD: TextAttributesKey =
        createTextAttributesKey("RATTLE_CONTRACT_KEYWORD", DefaultLanguageHighlighterColors.METADATA)
    @JvmField val IDENTIFIER: TextAttributesKey =
        createTextAttributesKey("RATTLE_IDENTIFIER", DefaultLanguageHighlighterColors.IDENTIFIER)
    @JvmField val TYPE: TextAttributesKey =
        createTextAttributesKey("RATTLE_TYPE", DefaultLanguageHighlighterColors.CLASS_NAME)
    @JvmField val PRIMITIVE_TYPE: TextAttributesKey =
        createTextAttributesKey("RATTLE_PRIMITIVE_TYPE", DefaultLanguageHighlighterColors.KEYWORD)
    @JvmField val FUNCTION_DECL: TextAttributesKey =
        createTextAttributesKey("RATTLE_FUNCTION_DECL", DefaultLanguageHighlighterColors.FUNCTION_DECLARATION)
    @JvmField val MACRO: TextAttributesKey =
        createTextAttributesKey("RATTLE_MACRO", DefaultLanguageHighlighterColors.FUNCTION_CALL)
    @JvmField val ATTRIBUTE: TextAttributesKey =
        createTextAttributesKey("RATTLE_ATTRIBUTE", DefaultLanguageHighlighterColors.METADATA)
    @JvmField val LIFETIME: TextAttributesKey =
        createTextAttributesKey("RATTLE_LIFETIME", DefaultLanguageHighlighterColors.LABEL)
    @JvmField val STRING: TextAttributesKey =
        createTextAttributesKey("RATTLE_STRING", DefaultLanguageHighlighterColors.STRING)
    @JvmField val NUMBER: TextAttributesKey =
        createTextAttributesKey("RATTLE_NUMBER", DefaultLanguageHighlighterColors.NUMBER)
    @JvmField val LINE_COMMENT: TextAttributesKey =
        createTextAttributesKey("RATTLE_LINE_COMMENT", DefaultLanguageHighlighterColors.LINE_COMMENT)
    @JvmField val BLOCK_COMMENT: TextAttributesKey =
        createTextAttributesKey("RATTLE_BLOCK_COMMENT", DefaultLanguageHighlighterColors.BLOCK_COMMENT)
    @JvmField val DOC_COMMENT: TextAttributesKey =
        createTextAttributesKey("RATTLE_DOC_COMMENT", DefaultLanguageHighlighterColors.DOC_COMMENT)
    @JvmField val OPERATOR: TextAttributesKey =
        createTextAttributesKey("RATTLE_OPERATOR", DefaultLanguageHighlighterColors.OPERATION_SIGN)
    @JvmField val BRACES: TextAttributesKey =
        createTextAttributesKey("RATTLE_BRACES", DefaultLanguageHighlighterColors.BRACES)
    @JvmField val BRACKETS: TextAttributesKey =
        createTextAttributesKey("RATTLE_BRACKETS", DefaultLanguageHighlighterColors.BRACKETS)
    @JvmField val PARENTHESES: TextAttributesKey =
        createTextAttributesKey("RATTLE_PARENTHESES", DefaultLanguageHighlighterColors.PARENTHESES)
    @JvmField val PUNCTUATION: TextAttributesKey =
        createTextAttributesKey("RATTLE_PUNCTUATION", DefaultLanguageHighlighterColors.COMMA)
    @JvmField val BAD_CHARACTER: TextAttributesKey =
        createTextAttributesKey("RATTLE_BAD_CHARACTER", HighlighterColors.BAD_CHARACTER)
}

class RattleSyntaxHighlighter : SyntaxHighlighterBase() {
    override fun getHighlightingLexer(): Lexer = RattleLexer()

    override fun getTokenHighlights(tokenType: IElementType): Array<TextAttributesKey> = when {
        RattleTokenTypes.CONTRACT_KEYWORDS.contains(tokenType) -> arrayOf(RattleHighlightKeys.CONTRACT_KEYWORD)
        RattleTokenTypes.KEYWORDS.contains(tokenType) -> arrayOf(RattleHighlightKeys.KEYWORD)
        tokenType == RattleTokenTypes.IDENTIFIER -> arrayOf(RattleHighlightKeys.IDENTIFIER)
        tokenType == RattleTokenTypes.LIFETIME -> arrayOf(RattleHighlightKeys.LIFETIME)
        tokenType == RattleTokenTypes.STRING || tokenType == RattleTokenTypes.CHAR -> arrayOf(RattleHighlightKeys.STRING)
        tokenType == RattleTokenTypes.NUMBER -> arrayOf(RattleHighlightKeys.NUMBER)
        tokenType == RattleTokenTypes.DOC_COMMENT -> arrayOf(RattleHighlightKeys.DOC_COMMENT)
        tokenType == RattleTokenTypes.LINE_COMMENT -> arrayOf(RattleHighlightKeys.LINE_COMMENT)
        tokenType == RattleTokenTypes.BLOCK_COMMENT -> arrayOf(RattleHighlightKeys.BLOCK_COMMENT)
        RattleTokenTypes.OPERATORS.contains(tokenType) -> arrayOf(RattleHighlightKeys.OPERATOR)
        tokenType == RattleTokenTypes.ANTT_TOKEN -> arrayOf(RattleHighlightKeys.OPERATOR)
        tokenType == RattleTokenTypes.LBRACE || tokenType == RattleTokenTypes.RBRACE -> arrayOf(RattleHighlightKeys.BRACES)
        tokenType == RattleTokenTypes.LBRACKET || tokenType == RattleTokenTypes.RBRACKET -> arrayOf(RattleHighlightKeys.BRACKETS)
        tokenType == RattleTokenTypes.LPAREN || tokenType == RattleTokenTypes.RPAREN -> arrayOf(RattleHighlightKeys.PARENTHESES)
        tokenType == RattleTokenTypes.COMMA || tokenType == RattleTokenTypes.SEMICOLON ||
            tokenType == RattleTokenTypes.COLON || tokenType == RattleTokenTypes.DOT ||
            tokenType == RattleTokenTypes.POUND -> arrayOf(RattleHighlightKeys.PUNCTUATION)
        tokenType == TokenType.BAD_CHARACTER -> arrayOf(RattleHighlightKeys.BAD_CHARACTER)
        else -> TextAttributesKey.EMPTY_ARRAY
    }
}

class RattleSyntaxHighlighterFactory : SyntaxHighlighterFactory() {
    override fun getSyntaxHighlighter(project: Project?, virtualFile: VirtualFile?): SyntaxHighlighter =
        RattleSyntaxHighlighter()
}
