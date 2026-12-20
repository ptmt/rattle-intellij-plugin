package com.anthropic.rattle.ide.rattle.navigation

import com.anthropic.rattle.ide.rattle.lexer.RattleLexer
import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.anthropic.rattle.ide.rattle.psi.RattleNamedElement
import com.intellij.lang.cacheBuilder.DefaultWordsScanner
import com.intellij.lang.cacheBuilder.WordsScanner
import com.intellij.lang.findUsages.FindUsagesProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.tree.TokenSet

class RattleFindUsagesProvider : FindUsagesProvider {
    override fun getWordsScanner(): WordsScanner = DefaultWordsScanner(
        RattleLexer(),
        TokenSet.create(RattleTokenTypes.IDENTIFIER),
        RattleTokenTypes.COMMENTS,
        RattleTokenTypes.STRINGS,
    )

    override fun canFindUsagesFor(psiElement: PsiElement): Boolean = psiElement is RattleNamedElement

    override fun getHelpId(psiElement: PsiElement): String? = null

    override fun getType(element: PsiElement): String =
        (element as? RattleNamedElement)?.kindLabel() ?: ""

    override fun getDescriptiveName(element: PsiElement): String =
        (element as? RattleNamedElement)?.name ?: ""

    override fun getNodeText(element: PsiElement, useFullName: Boolean): String =
        (element as? RattleNamedElement)?.name ?: element.text
}
