package com.anthropic.rattle.ide.rattle.refactoring

import com.anthropic.rattle.ide.rattle.RattleFileType
import com.anthropic.rattle.ide.rattle.psi.RattleConstItem
import com.anthropic.rattle.ide.rattle.psi.RattleFile
import com.anthropic.rattle.ide.rattle.psi.RattleFnItem
import com.anthropic.rattle.ide.rattle.psi.RattleModItem
import com.anthropic.rattle.ide.rattle.psi.RattleNamedElement
import com.anthropic.rattle.ide.rattle.psi.RattleTypeAliasItem
import com.anthropic.rattle.ide.rattle.resolve.RattleModules
import com.anthropic.rattle.ide.rattle.types.RattleTypeInference
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.refactoring.rename.RenamePsiElementProcessor

/**
 * Renames what has to change together with a Rattle declaration: `mod name;` and the file `name.rt` (or the
 * directory of `name/mod.rt`), with the directory of its submodules; and a member of a trait with the members
 * of the `impl` blocks that implement it.
 *
 * A usage under another name, as `T` after `use syntax::TokenKind as T;`, keeps that name: usages are searched
 * by the name of the declaration, so they are not among what is renamed.
 */
class RattleRenameProcessor : RenamePsiElementProcessor() {
    override fun canProcessElement(element: PsiElement): Boolean = element is RattleNamedElement || element is RattleFile

    override fun prepareRenaming(element: PsiElement, newName: String, allRenames: MutableMap<PsiElement, String>) {
        when (element) {
            // A member of a trait and the members of the impls that implement it are one name.
            is RattleFnItem, is RattleConstItem, is RattleTypeAliasItem -> {
                for (related in RattleTypeInference.relatedMembers(element as RattleNamedElement)) {
                    if (related != element) allRenames[related] = newName
                }
            }
            is RattleFile -> {
                val moduleName = newName.removeSuffix(".${RattleFileType.defaultExtension}")
                if (!RattleNamesValidator().isIdentifier(moduleName, element.project)) return
                declarationOf(element)?.let { allRenames[it] = moduleName }
                submoduleDirectory(element)?.let { allRenames[it] = moduleName }
            }
            is RattleModItem -> {
                if (element.isInline) return
                val file = RattleModules.fileOf(element) ?: return
                if (file.virtualFile?.nameWithoutExtension == "mod") {
                    // `name/mod.rt`: the directory carries the name
                    file.containingDirectory?.let { allRenames[it] = newName }
                } else {
                    allRenames[file] = "$newName.${RattleFileType.defaultExtension}"
                    submoduleDirectory(file)?.let { allRenames[it] = newName }
                }
            }
        }
    }

    /** `mod name;` in the parent module for the file `name.rt`. */
    private fun declarationOf(file: RattleFile): RattleModItem? = RattleModules.declarationOf(file)

    /** The directory `name/` next to `name.rt`, which holds the submodules of `name`. */
    private fun submoduleDirectory(file: RattleFile): PsiElement? {
        val name = file.virtualFile?.nameWithoutExtension ?: return null
        return file.containingDirectory?.findSubdirectory(name)
    }
}
