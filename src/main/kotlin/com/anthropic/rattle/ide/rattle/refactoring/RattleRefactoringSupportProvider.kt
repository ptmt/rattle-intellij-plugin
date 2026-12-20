package com.anthropic.rattle.ide.rattle.refactoring

import com.anthropic.rattle.ide.rattle.psi.RattleLocalElementImpl
import com.anthropic.rattle.ide.rattle.psi.RattleNamedElement
import com.anthropic.rattle.ide.rattle.resolve.RattleModules
import com.intellij.lang.refactoring.RefactoringSupportProvider
import com.intellij.psi.PsiElement
import com.intellij.refactoring.RefactoringActionHandler
import com.intellij.refactoring.changeSignature.ChangeSignatureHandler

/**
 * Turns on Rattle refactorings: in-place Rename, Safe Delete, Introduce Variable, Extract Function, and Change Signature.
 *
 * A parameter, a binding and a type parameter are used only inside their item, so their rename is a plain edit of
 * one file. An item can be used anywhere, so its rename searches the project when the new name is typed.
 */
class RattleRefactoringSupportProvider : RefactoringSupportProvider() {
    override fun isInplaceRenameAvailable(element: PsiElement, context: PsiElement?): Boolean =
        element is RattleLocalElementImpl

    override fun isMemberInplaceRenameAvailable(element: PsiElement, context: PsiElement?): Boolean =
        element is RattleNamedElement && element !is RattleLocalElementImpl

    override fun isSafeDeleteAvailable(element: PsiElement): Boolean = RattleModules.isItem(element)

    override fun isInplaceIntroduceAvailable(element: PsiElement, context: PsiElement?): Boolean = true

    override fun getIntroduceVariableHandler(): RefactoringActionHandler = RattleIntroduceVariableHandler()

    override fun getExtractMethodHandler(): RefactoringActionHandler = RattleExtractFunctionHandler()

    override fun getChangeSignatureHandler(): ChangeSignatureHandler = RattleChangeSignatureHandler()
}
