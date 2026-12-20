package com.anthropic.rattle.ide.rattle.navigation

import com.anthropic.rattle.ide.rattle.psi.*
import com.intellij.ide.projectView.PresentationData
import com.intellij.ide.structureView.*
import com.intellij.ide.util.treeView.smartTree.SortableTreeElement
import com.intellij.ide.util.treeView.smartTree.Sorter
import com.intellij.ide.util.treeView.smartTree.TreeElement
import com.intellij.lang.PsiStructureViewFactory
import com.intellij.navigation.ItemPresentation
import com.intellij.openapi.editor.Editor
import com.intellij.psi.NavigatablePsiElement
import com.intellij.psi.PsiFile

class RattleStructureViewFactory : PsiStructureViewFactory {
    override fun getStructureViewBuilder(psiFile: PsiFile): StructureViewBuilder =
        object : TreeBasedStructureViewBuilder() {
            override fun createStructureViewModel(editor: Editor?): StructureViewModel =
                RattleStructureViewModel(psiFile, editor)
        }
}

class RattleStructureViewModel(psiFile: PsiFile, editor: Editor?) :
    StructureViewModelBase(psiFile, editor, RattleStructureViewElement(psiFile)),
    StructureViewModel.ElementInfoProvider {

    override fun getSorters(): Array<Sorter> = arrayOf(Sorter.ALPHA_SORTER)

    override fun isAlwaysShowsPlus(element: StructureViewTreeElement): Boolean = false

    override fun isAlwaysLeaf(element: StructureViewTreeElement): Boolean {
        val value = element.value
        return value is RattleFnItem || value is RattleConstItem || value is RattleStaticItem ||
            value is RattleTypeAliasItem || value is RattleEnumVariant || value is RattleFieldDecl ||
            value is RattleGhostItem || value is RattleGhostUseItem || value is RattleMacroDef
    }
}

class RattleStructureViewElement(private val element: NavigatablePsiElement) :
    StructureViewTreeElement, SortableTreeElement {

    override fun getValue(): Any = element

    override fun navigate(requestFocus: Boolean) = element.navigate(requestFocus)

    override fun canNavigate(): Boolean = element.canNavigate()

    override fun canNavigateToSource(): Boolean = element.canNavigateToSource()

    override fun getAlphaSortKey(): String = element.name ?: element.presentation?.presentableText ?: ""

    override fun getPresentation(): ItemPresentation = element.presentation ?: PresentationData()

    override fun getChildren(): Array<TreeElement> = when (element) {
        is RattleFile -> itemsOf(element)
        is RattleStructItem -> element.fields.map(::RattleStructureViewElement).toTypedArray()
        is RattleEnumItem -> element.variants.map(::RattleStructureViewElement).toTypedArray()
        is RattleTraitItem -> itemsOf(element.itemList)
        is RattleImplItem -> itemsOf(element.itemList)
        is RattleModItem -> itemsOf(element.itemList)
        is RattleExternBlock -> itemsOf(element.itemList)
        else -> emptyArray()
    }

    /** The items that have a name to show: not a `use`, and not a macro call. */
    private fun itemsOf(holder: RattleItemHolder?): Array<TreeElement> {
        if (holder == null) return emptyArray()
        return holder.items
            .filter { it is RattleNamedElement || it is RattleGhostUseItem || it is RattleExternBlock }
            .filterIsInstance<NavigatablePsiElement>()
            .map(::RattleStructureViewElement)
            .toTypedArray()
    }
}
