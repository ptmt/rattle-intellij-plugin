package com.anthropic.rattle.ide.rattle.resolve

import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.rattle.resolve.defmap.ModuleTarget
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager

/**
 * The modules of a crate as the PSI sees them: the file of a `mod name;` and the declaration of a file. The def
 * map of the crate decides both ([RattleNameResolutionImpl]).
 */
internal object RattleModules {
    /** The file of `mod name;`, or null for `mod name { .. }` and for a module whose file is missing or not read. */
    fun fileOf(module: RattleModItem): RattleFile? {
        if (module.isInline) return null
        val file = RattleNameResolutionImpl.getInstance(module.project).moduleDeclaredBy(module)?.file ?: return null
        return if (file.isValid) PsiManager.getInstance(module.project).findFile(file) as? RattleFile else null
    }

    /** The `mod name;` that declares the module of [file]; null for the root of a crate and for a file that no `mod` reaches. */
    fun declarationOf(file: RattleFile): RattleModItem? {
        val names = RattleNameResolutionImpl.getInstance(file.project)
        val module = names.moduleDeclaredBy(file) ?: return null
        if (module.parent == null) return null
        return names.psiOf(ModuleTarget(module)) as? RattleModItem
    }

    /**
     * True for what a module, a block, an `impl` or a `trait` can declare by name, as opposed to parameters,
     * bindings and fields. An `impl` is one only when it has a name: `impl Ord for Point as ByX`.
     */
    fun isItem(element: PsiElement): Boolean =
        element is RattleNamedElement && element is RattleItem && (element !is RattleImplItem || element.name != null)
}
