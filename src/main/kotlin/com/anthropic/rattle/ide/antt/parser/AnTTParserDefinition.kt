package com.anthropic.rattle.ide.antt.parser

import com.anthropic.rattle.ide.antt.lexer.AnTTLexer
import com.anthropic.rattle.ide.antt.lexer.AnTTTokenTypes
import com.anthropic.rattle.ide.antt.psi.*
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

class AnTTParserDefinition : ParserDefinition {
    override fun createLexer(project: Project?): Lexer = AnTTLexer()

    override fun createParser(project: Project?): PsiParser = AnTTParser()

    override fun getFileNodeType(): IFileElementType = AnTTElementTypes.FILE

    override fun getCommentTokens(): TokenSet = AnTTTokenTypes.COMMENTS

    override fun getStringLiteralElements(): TokenSet = AnTTTokenTypes.STRINGS

    override fun createElement(node: ASTNode): PsiElement = when (node.elementType) {
        AnTTElementTypes.IMPORT_DECL -> AnTTImportDecl(node)
        AnTTElementTypes.MOD_DECL -> AnTTModDecl(node)
        AnTTElementTypes.DATA_DECL -> AnTTDataDecl(node)
        AnTTElementTypes.RECORD_DECL -> AnTTRecordDecl(node)
        AnTTElementTypes.ABBREV_DECL -> AnTTAbbrevDecl(node)
        AnTTElementTypes.AXIOM_DECL -> AnTTAxiomDecl(node)
        AnTTElementTypes.RULESET_DECL -> AnTTRulesetDecl(node)
        AnTTElementTypes.DEF_DECL -> AnTTDefDecl(node)
        AnTTElementTypes.HOLE_EXPR -> AnTTHoleExpr(node)
        AnTTElementTypes.BLOCK -> AnTTBlock(node)
        AnTTElementTypes.IDENT_REF -> AnTTIdentRef(node)
        else -> com.intellij.extapi.psi.ASTWrapperPsiElement(node)
    }

    override fun createFile(viewProvider: FileViewProvider): PsiFile = AnTTFile(viewProvider)
}
