package com.anthropic.rattle.ide.antt.navigation

import com.anthropic.rattle.ide.antt.lexer.AnTTLexer
import com.anthropic.rattle.ide.antt.lexer.AnTTTokenTypes
import com.anthropic.rattle.ide.antt.psi.AnTTNamedElement
import com.intellij.lang.cacheBuilder.DefaultWordsScanner
import com.intellij.lang.cacheBuilder.WordsScanner
import com.intellij.lang.findUsages.FindUsagesProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.tree.TokenSet

class AnTTFindUsagesProvider : FindUsagesProvider {
    override fun getWordsScanner(): WordsScanner = DefaultWordsScanner(
        AnTTLexer(),
        TokenSet.create(AnTTTokenTypes.IDENTIFIER, AnTTTokenTypes.TYPE_IDENT, AnTTTokenTypes.ESCAPED_NAME),
        AnTTTokenTypes.COMMENTS,
        AnTTTokenTypes.STRINGS,
    )

    override fun canFindUsagesFor(psiElement: PsiElement): Boolean = psiElement is AnTTNamedElement

    override fun getHelpId(psiElement: PsiElement): String? = null

    override fun getType(element: PsiElement): String =
        (element as? AnTTNamedElement)?.kindLabel() ?: ""

    override fun getDescriptiveName(element: PsiElement): String =
        (element as? AnTTNamedElement)?.name ?: ""

    override fun getNodeText(element: PsiElement, useFullName: Boolean): String =
        (element as? AnTTNamedElement)?.name ?: element.text
}
