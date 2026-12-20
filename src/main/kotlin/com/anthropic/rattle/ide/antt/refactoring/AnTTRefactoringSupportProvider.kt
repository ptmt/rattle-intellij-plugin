package com.anthropic.rattle.ide.antt.refactoring

import com.anthropic.rattle.ide.antt.psi.AnTTNamedElement
import com.intellij.lang.refactoring.RefactoringSupportProvider
import com.intellij.psi.PsiElement

/** Turns on Rename in the editor and Safe Delete for the declarations of an AnTT file. */
class AnTTRefactoringSupportProvider : RefactoringSupportProvider() {
    override fun isMemberInplaceRenameAvailable(element: PsiElement, context: PsiElement?): Boolean =
        element is AnTTNamedElement

    override fun isSafeDeleteAvailable(element: PsiElement): Boolean = element is AnTTNamedElement
}
