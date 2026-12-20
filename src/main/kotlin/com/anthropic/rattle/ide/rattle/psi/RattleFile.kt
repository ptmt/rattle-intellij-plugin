package com.anthropic.rattle.ide.rattle.psi

import com.anthropic.rattle.ide.rattle.RattleFileType
import com.anthropic.rattle.ide.rattle.RattleLanguage
import com.intellij.extapi.psi.PsiFileBase
import com.intellij.openapi.fileTypes.FileType
import com.intellij.psi.FileViewProvider
import com.intellij.psi.PsiElement

/** A `.rt` file: the items of a module. */
class RattleFile(viewProvider: FileViewProvider) : PsiFileBase(viewProvider, RattleLanguage), RattleItemHolder {
    override fun getFileType(): FileType = RattleFileType

    /**
     * For a file that holds what a macro call or a derive expands to: the call, or the struct or the enum of the
     * derive. Such a file is not physical; a walk that leaves it goes on in the code around this element.
     */
    @Volatile
    var expansionContext: PsiElement? = null

    /**
     * For an expansion that is no list of items: the item that its text was put into so that it parses where an
     * expression, a pattern, a type or statements stand. The item is no part of the program; a walk passes it.
     */
    @Volatile
    var expansionWrapper: PsiElement? = null

    override fun getContext(): PsiElement? = expansionContext ?: super.getContext()

    override fun toString(): String = "Rattle File"
}
