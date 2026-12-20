package com.anthropic.rattle.ide.antt.navigation

import com.anthropic.rattle.ide.antt.AnTTLanguage
import com.anthropic.rattle.ide.antt.index.AnTTDeclarationIndex
import com.anthropic.rattle.ide.antt.psi.AnTTAxiomDecl
import com.anthropic.rattle.ide.antt.psi.AnTTFile
import com.anthropic.rattle.ide.antt.psi.AnTTIdentRef
import com.anthropic.rattle.ide.antt.psi.AnTTNamedElement
import com.anthropic.rattle.ide.rattle.psi.RattleContractBody
import com.anthropic.rattle.ide.rattle.resolve.RattleResolver
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.*
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil

class AnTTReference(element: AnTTIdentRef, rangeInElement: TextRange) :
    PsiReferenceBase<AnTTIdentRef>(element, rangeInElement), PsiPolyVariantReference {

    override fun multiResolve(incompleteCode: Boolean): Array<ResolveResult> =
        targets(element).map(::PsiElementResolveResult).toTypedArray()

    override fun resolve(): PsiElement? = targets(element).firstOrNull()

    override fun getVariants(): Array<Any> = emptyArray()

    override fun handleElementRename(newElementName: String): PsiElement {
        val dummyFile = PsiFileFactory.getInstance(element.project)
            .createFileFromText("dummy.antt", AnTTLanguage, "axiom $newElementName : Type 0")
        val identifier = PsiTreeUtil.findChildOfType(dummyFile, AnTTAxiomDecl::class.java)?.nameIdentifier ?: return element
        val old = element.firstChild ?: return element
        old.replace(identifier)
        return element
    }

    companion object {
        /** The declarations called [name] in the `.antt` files of the project that declare such a name. */
        fun findProjectNamedDeclarations(project: Project, name: String): List<AnTTNamedElement> {
            val psiManager = PsiManager.getInstance(project)
            val result = mutableListOf<AnTTNamedElement>()
            for (vf in AnTTDeclarationIndex.filesDeclaring(name, GlobalSearchScope.projectScope(project))) {
                val file = psiManager.findFile(vf) as? AnTTFile ?: continue
                result += file.namedDeclarations().filter { it.name == name }
            }
            return result
        }

        /** What [ref] can refer to, cached until the next PSI change. */
        private fun targets(ref: AnTTIdentRef): List<PsiElement> =
            CachedValuesManager.getCachedValue(ref) {
                CachedValueProvider.Result.create(doResolve(ref), PsiModificationTracker.MODIFICATION_COUNT)
            }

        /** `now` of `variant.now` is a part of `variant`, not a name of its own. */
        private fun isAfterDot(ref: AnTTIdentRef): Boolean {
            val offset = ref.textRange.startOffset
            return offset > 0 && ref.containingFile.text[offset - 1] == '.'
        }

        private fun doResolve(ref: AnTTIdentRef): List<PsiElement> {
            val name = ref.referenceName()
            if (name.isBlank()) return emptyList()

            // In a contract of a Rattle function, a name can be a parameter or a local of that function
            val host = InjectedLanguageManager.getInstance(ref.project).getInjectionHost(ref)
            if (host is RattleContractBody && !isAfterDot(ref)) {
                RattleResolver.localDeclaration(host, name)?.let { return listOf(it) }
            }

            // The declarations of the current file win over those of the other files
            val currentFile = ref.containingFile as? AnTTFile
            if (currentFile != null) {
                val inFile = currentFile.namedDeclarations().filter { it.name == name }
                if (inFile.isNotEmpty()) return inFile
            }
            return findProjectNamedDeclarations(ref.project, name)
        }
    }
}
