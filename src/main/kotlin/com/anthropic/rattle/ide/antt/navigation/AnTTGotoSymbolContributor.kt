package com.anthropic.rattle.ide.antt.navigation

import com.anthropic.rattle.ide.antt.index.AnTTDeclarationIndex
import com.anthropic.rattle.ide.antt.psi.AnTTFile
import com.intellij.navigation.ChooseByNameContributorEx
import com.intellij.navigation.NavigationItem
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.Processor
import com.intellij.util.indexing.FindSymbolParameters
import com.intellij.util.indexing.IdFilter

class AnTTGotoSymbolContributor : ChooseByNameContributorEx {
    override fun processNames(processor: Processor<in String>, scope: GlobalSearchScope, filter: IdFilter?) {
        AnTTDeclarationIndex.processAllNames(processor, scope, filter)
    }

    override fun processElementsWithName(
        name: String,
        processor: Processor<in NavigationItem>,
        parameters: FindSymbolParameters,
    ) {
        val psiManager = PsiManager.getInstance(parameters.project)
        for (vf in AnTTDeclarationIndex.filesDeclaring(name, parameters.searchScope)) {
            val file = psiManager.findFile(vf) as? AnTTFile ?: continue
            for (decl in file.namedDeclarations()) {
                if (decl.name == name && decl is NavigationItem && !processor.process(decl)) return
            }
        }
    }
}
