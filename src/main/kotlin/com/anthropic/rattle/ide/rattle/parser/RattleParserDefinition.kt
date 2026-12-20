package com.anthropic.rattle.ide.rattle.parser

import com.anthropic.rattle.ide.rattle.lexer.RattleLexer
import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.anthropic.rattle.ide.rattle.psi.RattleElementTypes
import com.anthropic.rattle.ide.rattle.psi.RattleFile
import com.intellij.lang.ASTNode
import com.intellij.lang.ParserDefinition
import com.intellij.lang.PsiParser
import com.intellij.lexer.Lexer
import com.intellij.openapi.project.Project
import com.intellij.psi.FileViewProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.TokenSet

class RattleParserDefinition : ParserDefinition {
    override fun createLexer(project: Project?): Lexer = RattleLexer()

    override fun createParser(project: Project?): PsiParser = RattleParser()

    override fun getFileNodeType(): IFileElementType = RattleElementTypes.FILE

    override fun getCommentTokens(): TokenSet = RattleTokenTypes.COMMENTS

    override fun getStringLiteralElements(): TokenSet = RattleTokenTypes.STRINGS

    override fun createElement(node: ASTNode): PsiElement = RattleElementTypes.createElement(node)

    override fun createFile(viewProvider: FileViewProvider): PsiFile = RattleFile(viewProvider)
}
