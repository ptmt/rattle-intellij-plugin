package com.anthropic.rattle.ide.rattle.refactoring

import com.anthropic.rattle.ide.RattleBundle
import com.anthropic.rattle.ide.rattle.psi.RattleExpr
import com.anthropic.rattle.ide.rattle.psi.RattleFile
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Pass
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.refactoring.IntroduceTargetChooser
import com.intellij.refactoring.RefactoringActionHandler
import com.intellij.refactoring.introduce.inplace.InplaceVariableIntroducer
import com.intellij.refactoring.introduce.inplace.OccurrencesChooser
import com.intellij.refactoring.util.CommonRefactoringUtil

/**
 * Handles Refactor -> Introduce Variable (`Cmd+Opt+V` / `Ctrl+Alt+V`) in Rattle files.
 *
 * Offers expression target selection when invoked at the caret, occurrence choice when identical expressions
 * exist in the enclosing block, and in-place variable renaming with suggested names.
 */
class RattleIntroduceVariableHandler : RefactoringActionHandler {

    override fun invoke(project: Project, editor: Editor, file: PsiFile, dataContext: DataContext?) {
        if (file !is RattleFile) return
        if (!CommonRefactoringUtil.checkReadOnlyStatus(project, file)) return

        val candidates = RattleIntroduceVariable.findCandidateExpressions(file, editor)
        if (candidates.isEmpty()) {
            CommonRefactoringUtil.showErrorHint(
                project,
                editor,
                RattleBundle.message("refactoring.introduceVariable.noExpression"),
                RattleBundle.message("refactoring.introduceVariable.title"),
                null,
            )
            return
        }

        if (candidates.size == 1 || ApplicationManager.getApplication().isUnitTestMode) {
            chooseOccurrencesAndIntroduce(project, editor, candidates.first())
            return
        }

        IntroduceTargetChooser.showChooser(
            editor,
            candidates,
            object : Pass<RattleExpr>() {
                override fun pass(selected: RattleExpr) {
                    chooseOccurrencesAndIntroduce(project, editor, selected)
                }
            },
            { it.text.replace(Regex("\\s+"), " ").take(60) },
        )
    }

    override fun invoke(project: Project, elements: Array<out PsiElement>, dataContext: DataContext?) {
        // Introduce Variable is always invoked from the editor.
    }

    private fun chooseOccurrencesAndIntroduce(project: Project, editor: Editor, target: RattleExpr) {
        val occurrences = RattleIntroduceVariable.findOccurrences(target)
        if (occurrences.size <= 1 || ApplicationManager.getApplication().isUnitTestMode) {
            doIntroduce(project, editor, target, listOf(target))
            return
        }

        OccurrencesChooser.simpleChooser<RattleExpr>(editor).showChooser(
            target,
            occurrences,
            object : Pass<OccurrencesChooser.ReplaceChoice>() {
                override fun pass(choice: OccurrencesChooser.ReplaceChoice) {
                    val chosen = if (choice == OccurrencesChooser.ReplaceChoice.ALL) occurrences else listOf(target)
                    doIntroduce(project, editor, target, chosen)
                }
            },
        )
    }

    private fun doIntroduce(project: Project, editor: Editor, target: RattleExpr, occurrences: List<RattleExpr>) {
        val suggested = RattleIntroduceVariable.suggestNames(target, occurrences)
        val initialName = suggested.firstOrNull() ?: "value"
        val result = RattleIntroduceVariable.introduce(project, target, occurrences, initialName) ?: return

        PsiDocumentManager.getInstance(project).doPostponedOperationsAndUnblockDocument(editor.document)
        val binding = result.binding
        val nameId = binding.nameIdentifier ?: return
        editor.caretModel.moveToOffset(nameId.textRange.startOffset)
        editor.selectionModel.removeSelection()

        if (!ApplicationManager.getApplication().isUnitTestMode) {
            val introducer = object : InplaceVariableIntroducer<RattleExpr>(
                binding,
                editor,
                project,
                RattleBundle.message("refactoring.introduceVariable.title"),
                result.references.toTypedArray(),
                null,
            ) {}
            introducer.performInplaceRefactoring(LinkedHashSet(suggested))
        }
    }
}
