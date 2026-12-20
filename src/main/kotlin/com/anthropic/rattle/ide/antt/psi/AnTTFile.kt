package com.anthropic.rattle.ide.antt.psi

import com.anthropic.rattle.ide.antt.AnTTFileType
import com.anthropic.rattle.ide.antt.AnTTLanguage
import com.intellij.extapi.psi.PsiFileBase
import com.intellij.openapi.fileTypes.FileType
import com.intellij.psi.FileViewProvider
import com.intellij.psi.util.PsiTreeUtil

class AnTTFile(viewProvider: FileViewProvider) : PsiFileBase(viewProvider, AnTTLanguage) {
    override fun getFileType(): FileType = AnTTFileType

    override fun toString(): String = "AnTT File"

    fun namedDeclarations(): List<AnTTNamedElement> =
        PsiTreeUtil.getChildrenOfTypeAsList(this, AnTTNamedElement::class.java)
}
