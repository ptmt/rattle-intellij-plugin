package com.anthropic.rattle.ide.rattle.refactoring

import com.anthropic.rattle.ide.RattleBundle
import com.anthropic.rattle.ide.rattle.psi.RattleCallExpr
import com.anthropic.rattle.ide.rattle.psi.RattleFile
import com.anthropic.rattle.ide.rattle.psi.RattleFnItem
import com.anthropic.rattle.ide.rattle.psi.RattleMethodCallExpr
import com.anthropic.rattle.ide.rattle.psi.RattlePath
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.refactoring.changeSignature.ChangeSignatureHandler
import com.intellij.refactoring.util.CommonRefactoringUtil

/**
 * Handles Refactor -> Change Signature (`Cmd+F6` / `Ctrl+F6`) for Rattle functions and methods.
 *
 * Resolves the target function whether the caret is on its declaration header, on a method call, on a
 * function call expression, or on a path referencing the function.
 */
class RattleChangeSignatureHandler : ChangeSignatureHandler {

    override fun findTargetMember(file: PsiFile, editor: Editor): PsiElement? {
        if (file !is RattleFile) return null
        val offset = editor.caretModel.offset
        val leaf = (file.findElementAt(offset) ?: if (offset > 0) file.findElementAt(offset - 1) else null) ?: return null
        return findTargetMember(leaf)
    }

    override fun findTargetMember(element: PsiElement): PsiElement? {
        if (element is RattleFnItem) return element

        // 1. Caret on a path referencing a function (e.g. `foo(1)` or `Type::method(&x)`)
        val path = PsiTreeUtil.getParentOfType(element, RattlePath::class.java, false)
        if (path != null) {
            val resolved = path.reference?.resolve()
            if (resolved is RattleFnItem) return resolved
        }

        // 2. Caret on a method call (`receiver.method(...)`)
        val methodCall = PsiTreeUtil.getParentOfType(element, RattleMethodCallExpr::class.java, false)
        if (methodCall != null) {
            val resolved = methodCall.reference?.resolve()
            if (resolved is RattleFnItem) return resolved
        }

        // 3. Caret inside a call expression's argument list or parens (`foo(|1, 2)`)
        val callExpr = PsiTreeUtil.getParentOfType(element, RattleCallExpr::class.java, false)
        if (callExpr != null) {
            val calleeRef = (callExpr.callee as? com.anthropic.rattle.ide.rattle.psi.RattlePathExpr)?.path?.reference
            val resolved = calleeRef?.resolve()
            if (resolved is RattleFnItem) return resolved
        }

        // 4. Caret anywhere in the header of a `RattleFnItem` (outside its `{ ... }` body)
        val fn = PsiTreeUtil.getParentOfType(element, RattleFnItem::class.java, false)
        if (fn != null) {
            val body = fn.block
            if (body == null || !PsiTreeUtil.isAncestor(body, element, false)) {
                return fn
            }
        }

        return null
    }

    override fun invoke(project: Project, editor: Editor, file: PsiFile, dataContext: DataContext?) {
        val target = findTargetMember(file, editor) as? RattleFnItem
        if (target == null) {
            CommonRefactoringUtil.showErrorHint(
                project,
                editor,
                targetNotFoundMessage,
                RattleBundle.message("refactoring.changeSignature.title"),
                null,
            )
            return
        }
        invokeOnFn(project, target, editor)
    }

    override fun invoke(project: Project, elements: Array<out PsiElement>, dataContext: DataContext?) {
        val target = elements.firstOrNull()?.let(::findTargetMember) as? RattleFnItem ?: return
        val editor = dataContext?.let { CommonDataKeys.EDITOR.getData(it) }
        invokeOnFn(project, target, editor)
    }

    override fun getTargetNotFoundMessage(): String =
        RattleBundle.message("refactoring.changeSignature.notFound")

    private fun invokeOnFn(project: Project, fn: RattleFnItem, editor: Editor?) {
        if (!CommonRefactoringUtil.checkReadOnlyStatus(project, fn)) return
        val dialog = RattleChangeSignatureDialog(project, fn)
        dialog.show()
    }
}
