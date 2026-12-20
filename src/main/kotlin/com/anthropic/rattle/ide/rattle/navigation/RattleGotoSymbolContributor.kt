package com.anthropic.rattle.ide.rattle.navigation

import com.anthropic.rattle.ide.rattle.index.RattleDeclarationIndex
import com.anthropic.rattle.ide.rattle.psi.RattleFile
import com.intellij.navigation.ChooseByNameContributorEx
import com.intellij.navigation.NavigationItem
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.Processor
import com.intellij.util.indexing.FindSymbolParameters
import com.intellij.util.indexing.IdFilter

class RattleGotoSymbolContributor : ChooseByNameContributorEx {
    override fun processNames(processor: Processor<in String>, scope: GlobalSearchScope, filter: IdFilter?) {
        RattleDeclarationIndex.processAllNames(processor, scope, filter)
    }

    override fun processElementsWithName(
        name: String,
        processor: Processor<in NavigationItem>,
        parameters: FindSymbolParameters,
    ) {
        val psiManager = PsiManager.getInstance(parameters.project)
        for (vf in RattleDeclarationIndex.filesDeclaring(name, parameters.searchScope)) {
            val file = psiManager.findFile(vf) as? RattleFile ?: continue
            for (item in RattleReference.findNamedElements(file, name)) {
                if (item is NavigationItem && !processor.process(item)) return
            }
        }
    }
}
