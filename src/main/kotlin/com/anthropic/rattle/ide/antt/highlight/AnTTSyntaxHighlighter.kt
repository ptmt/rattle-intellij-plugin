package com.anthropic.rattle.ide.antt.highlight

import com.anthropic.rattle.ide.antt.lexer.AnTTLexer
import com.anthropic.rattle.ide.antt.lexer.AnTTTokenTypes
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

object AnTTHighlightKeys {
    @JvmField val KEYWORD: TextAttributesKey =
        createTextAttributesKey("ANTT_KEYWORD", DefaultLanguageHighlighterColors.KEYWORD)
    @JvmField val CONSTANT: TextAttributesKey =
        createTextAttributesKey("ANTT_CONSTANT", DefaultLanguageHighlighterColors.CONSTANT)
    @JvmField val IDENTIFIER: TextAttributesKey =
        createTextAttributesKey("ANTT_IDENTIFIER", DefaultLanguageHighlighterColors.IDENTIFIER)
    @JvmField val ESCAPED_NAME: TextAttributesKey =
        createTextAttributesKey("ANTT_ESCAPED_NAME", DefaultLanguageHighlighterColors.LOCAL_VARIABLE)
    @JvmField val TYPE: TextAttributesKey =
        createTextAttributesKey("ANTT_TYPE", DefaultLanguageHighlighterColors.CLASS_NAME)
    @JvmField val DECL_NAME: TextAttributesKey =
        createTextAttributesKey("ANTT_DECL_NAME", DefaultLanguageHighlighterColors.FUNCTION_DECLARATION)
    @JvmField val HOLE: TextAttributesKey =
        createTextAttributesKey("ANTT_HOLE", DefaultLanguageHighlighterColors.METADATA)
    @JvmField val STRING: TextAttributesKey =
        createTextAttributesKey("ANTT_STRING", DefaultLanguageHighlighterColors.STRING)
    @JvmField val NUMBER: TextAttributesKey =
        createTextAttributesKey("ANTT_NUMBER", DefaultLanguageHighlighterColors.NUMBER)
    @JvmField val LINE_COMMENT: TextAttributesKey =
        createTextAttributesKey("ANTT_LINE_COMMENT", DefaultLanguageHighlighterColors.LINE_COMMENT)
    @JvmField val BLOCK_COMMENT: TextAttributesKey =
        createTextAttributesKey("ANTT_BLOCK_COMMENT", DefaultLanguageHighlighterColors.BLOCK_COMMENT)
    @JvmField val OPERATOR: TextAttributesKey =
        createTextAttributesKey("ANTT_OPERATOR", DefaultLanguageHighlighterColors.OPERATION_SIGN)
    @JvmField val BRACES: TextAttributesKey =
        createTextAttributesKey("ANTT_BRACES", DefaultLanguageHighlighterColors.BRACES)
    @JvmField val BRACKETS: TextAttributesKey =
        createTextAttributesKey("ANTT_BRACKETS", DefaultLanguageHighlighterColors.BRACKETS)
    @JvmField val PARENTHESES: TextAttributesKey =
        createTextAttributesKey("ANTT_PARENTHESES", DefaultLanguageHighlighterColors.PARENTHESES)
    @JvmField val PUNCTUATION: TextAttributesKey =
        createTextAttributesKey("ANTT_PUNCTUATION", DefaultLanguageHighlighterColors.COMMA)
    @JvmField val BAD_CHARACTER: TextAttributesKey =
        createTextAttributesKey("ANTT_BAD_CHARACTER", HighlighterColors.BAD_CHARACTER)
}

class AnTTSyntaxHighlighter : SyntaxHighlighterBase() {
    override fun getHighlightingLexer(): Lexer = AnTTLexer()

    override fun getTokenHighlights(tokenType: IElementType): Array<TextAttributesKey> = when {
        AnTTTokenTypes.KEYWORDS.contains(tokenType) -> arrayOf(AnTTHighlightKeys.KEYWORD)
        tokenType == AnTTTokenTypes.CONSTANT -> arrayOf(AnTTHighlightKeys.CONSTANT)
        tokenType == AnTTTokenTypes.TYPE_IDENT -> arrayOf(AnTTHighlightKeys.TYPE)
        tokenType == AnTTTokenTypes.ESCAPED_NAME -> arrayOf(AnTTHighlightKeys.ESCAPED_NAME)
        tokenType == AnTTTokenTypes.IDENTIFIER -> arrayOf(AnTTHighlightKeys.IDENTIFIER)
        tokenType == AnTTTokenTypes.HOLE || tokenType == AnTTTokenTypes.HOLE_OPEN ||
            tokenType == AnTTTokenTypes.HOLE_CLOSE -> arrayOf(AnTTHighlightKeys.HOLE)
        tokenType == AnTTTokenTypes.STRING -> arrayOf(AnTTHighlightKeys.STRING)
        tokenType == AnTTTokenTypes.NUMBER || tokenType == AnTTTokenTypes.BYTE_LITERAL -> arrayOf(AnTTHighlightKeys.NUMBER)
        tokenType == AnTTTokenTypes.LINE_COMMENT -> arrayOf(AnTTHighlightKeys.LINE_COMMENT)
        tokenType == AnTTTokenTypes.BLOCK_COMMENT -> arrayOf(AnTTHighlightKeys.BLOCK_COMMENT)
        AnTTTokenTypes.OPERATORS.contains(tokenType) -> arrayOf(AnTTHighlightKeys.OPERATOR)
        tokenType == AnTTTokenTypes.LBRACE || tokenType == AnTTTokenTypes.RBRACE ||
            tokenType == AnTTTokenTypes.LDOUBLE_BRACE || tokenType == AnTTTokenTypes.RDOUBLE_BRACE ->
            arrayOf(AnTTHighlightKeys.BRACES)
        tokenType == AnTTTokenTypes.LBRACKET || tokenType == AnTTTokenTypes.RBRACKET ->
            arrayOf(AnTTHighlightKeys.BRACKETS)
        tokenType == AnTTTokenTypes.LPAREN || tokenType == AnTTTokenTypes.RPAREN ->
            arrayOf(AnTTHighlightKeys.PARENTHESES)
        tokenType == AnTTTokenTypes.COMMA || tokenType == AnTTTokenTypes.DOT ||
            tokenType == AnTTTokenTypes.SEMICOLON || tokenType == AnTTTokenTypes.AT ->
            arrayOf(AnTTHighlightKeys.PUNCTUATION)
        tokenType == TokenType.BAD_CHARACTER -> arrayOf(AnTTHighlightKeys.BAD_CHARACTER)
        else -> TextAttributesKey.EMPTY_ARRAY
    }
}

class AnTTSyntaxHighlighterFactory : SyntaxHighlighterFactory() {
    override fun getSyntaxHighlighter(project: Project?, virtualFile: VirtualFile?): SyntaxHighlighter =
        AnTTSyntaxHighlighter()
}
