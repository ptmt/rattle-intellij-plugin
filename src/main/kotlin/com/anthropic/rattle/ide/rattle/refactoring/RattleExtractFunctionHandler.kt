package com.anthropic.rattle.ide.rattle.refactoring

import com.anthropic.rattle.ide.RattleBundle
import com.anthropic.rattle.ide.rattle.psi.RattleExpr
import com.anthropic.rattle.ide.rattle.psi.RattleFile
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Pass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.refactoring.IntroduceTargetChooser
import com.intellij.refactoring.RefactoringActionHandler
import com.intellij.refactoring.util.CommonRefactoringUtil

/**
 * Handles Refactor -> Extract Function (`Cmd+Opt+M` / `Ctrl+Alt+M`) in Rattle files.
 *
 * When a range is selected, analyzes that expression or statement range directly. When invoked at the caret
 * without a selection, offers enclosing expressions via [IntroduceTargetChooser].
 */
class RattleExtractFunctionHandler : RefactoringActionHandler {

    override fun invoke(project: Project, editor: Editor, file: PsiFile, dataContext: DataContext?) {
        if (file !is RattleFile) return
        if (!CommonRefactoringUtil.checkReadOnlyStatus(project, file)) return

        val selection = editor.selectionModel
        if (selection.hasSelection()) {
            runAnalysisAndExtract(project, editor, file, selection.selectionStart, selection.selectionEnd)
            return
        }

        val candidates = RattleIntroduceVariable.findExpressionsAtOffset(file, editor.caretModel.offset)
        if (candidates.isEmpty()) {
            CommonRefactoringUtil.showErrorHint(
                project,
                editor,
                RattleBundle.message("refactoring.extractFunction.noSelection"),
                RattleBundle.message("refactoring.extractFunction.title"),
                null,
            )
            return
        }

        if (candidates.size == 1 || ApplicationManager.getApplication().isUnitTestMode) {
            val expr = candidates.first()
            runAnalysisAndExtract(project, editor, file, expr.textRange.startOffset, expr.textRange.endOffset)
            return
        }

        IntroduceTargetChooser.showChooser(
            editor,
            candidates,
            object : Pass<RattleExpr>() {
                override fun pass(selected: RattleExpr) {
                    runAnalysisAndExtract(project, editor, file, selected.textRange.startOffset, selected.textRange.endOffset)
                }
            },
            { it.text.replace(Regex("\\s+"), " ").take(60) },
        )
    }

    override fun invoke(project: Project, elements: Array<out PsiElement>, dataContext: DataContext?) {
        // Extract Function is always invoked from the editor.
    }

    private fun runAnalysisAndExtract(project: Project, editor: Editor, file: RattleFile, startOffset: Int, endOffset: Int) {
        when (val analysis = RattleExtractFunction.analyze(file, startOffset, endOffset)) {
            is ExtractFunctionAnalysis.Error -> {
                CommonRefactoringUtil.showErrorHint(
                    project,
                    editor,
                    analysis.message,
                    RattleBundle.message("refactoring.extractFunction.title"),
                    null,
                )
            }
            is ExtractFunctionAnalysis.Ready -> {
                val plan = analysis.plan
                val config = if (ApplicationManager.getApplication().isUnitTestMode) {
                    ExtractFunctionConfig(plan.defaultName, RattleVisibilityKind.PRIVATE)
                } else {
                    val dialog = RattleExtractFunctionDialog(project, plan)
                    if (!dialog.showAndGet()) return
                    dialog.getConfig()
                }
                RattleExtractFunction.extract(project, plan, config)
            }
        }
    }
}
