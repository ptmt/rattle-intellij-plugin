package com.anthropic.rattle.ide.rattle.codevision

import com.anthropic.rattle.ide.RattleBundle
import com.anthropic.rattle.ide.rattle.RattleFileType
import com.anthropic.rattle.ide.rattle.psi.*
import com.intellij.codeInsight.codeVision.CodeVisionRelativeOrdering
import com.intellij.codeInsight.hints.codeVision.ReferencesCodeVisionProvider
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.search.UsageSearchContext
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.Processor
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shows "N usages" above Rattle types and free-standing functions, constants, and statics.
 * Clicking the hint opens the usages popup, the same as in other languages.
 */
class RattleUsagesCodeVisionProvider : ReferencesCodeVisionProvider() {
    override val id: String = ID

    override val relativeOrderings: List<CodeVisionRelativeOrdering> = emptyList()

    override fun acceptsFile(file: PsiFile): Boolean = file is RattleFile

    /**
     * Types, functions, constants and statics, also those of `impl` and `trait` blocks. A call counts for a method
     * when the type of its receiver is known, or when no other method has the name; see `Resolution.isReliable`.
     */
    override fun acceptsElement(element: PsiElement): Boolean = when (element) {
        is RattleStructItem, is RattleEnumItem, is RattleTraitItem, is RattleTypeAliasItem,
        is RattleFnItem, is RattleConstItem, is RattleStaticItem -> true
        else -> false
    }

    override fun getHint(element: PsiElement, file: PsiFile): String? {
        val usages = countUsages(element as? RattleNamedElement ?: return null) ?: return null
        return when {
            usages.count == 0 -> null
            usages.isLowerBound -> RattleBundle.message("codeVision.usages.atLeast", usages.count)
            else -> RattleBundle.message("codeVision.usages", usages.count)
        }
    }

    class UsageCount(val count: Int, val isLowerBound: Boolean)

    companion object {
        const val ID: String = "rattle.references"

        /** Files that mention the name are parsed to check their references, so only this many are looked at. */
        private const val MAX_FILES_TO_SEARCH = 100

        /** The count shown as "N+ usages" when the name occurs in more than [MAX_FILES_TO_SEARCH] files. */
        private const val LOWER_BOUND = 100

        /**
         * Counts the references to [declaration] in the Rattle files of the project.
         * Returns null when the name is mentioned in too many files to tell how many of the mentions are usages.
         */
        fun countUsages(declaration: RattleNamedElement): UsageCount? {
            val name = declaration.name ?: return null
            val project = declaration.project
            val rattleFiles = GlobalSearchScope.getScopeRestrictedByFileTypes(
                GlobalSearchScope.projectScope(project),
                RattleFileType,
            )

            val candidates = ArrayList<VirtualFile>()
            val sawAllCandidates = PsiSearchHelper.getInstance(project).processCandidateFilesForText(
                rattleFiles,
                UsageSearchContext.IN_CODE,
                true,
                name,
                Processor { file ->
                    candidates += file
                    candidates.size <= MAX_FILES_TO_SEARCH
                },
            )
            val scope = GlobalSearchScope.filesScope(project, candidates)

            val count = AtomicInteger()
            if (sawAllCandidates) {
                ReferencesSearch.search(declaration, scope).forEach(Processor { count.incrementAndGet(); true })
                return UsageCount(count.get(), isLowerBound = false)
            }
            ReferencesSearch.search(declaration, scope).forEach(Processor { count.incrementAndGet() < LOWER_BOUND })
            return if (count.get() >= LOWER_BOUND) UsageCount(LOWER_BOUND, isLowerBound = true) else null
        }
    }
}
