package com.anthropic.rattle.ide.rattle.index

import com.anthropic.rattle.ide.rattle.RattleFileType
import com.anthropic.rattle.ide.rattle.psi.RattleFile
import com.anthropic.rattle.ide.rattle.psi.RattleImplItem
import com.anthropic.rattle.ide.rattle.psi.RattleElementTypes
import com.anthropic.rattle.ide.rattle.psi.RattleNamedElement
import com.anthropic.rattle.ide.rattle.psi.RattleUseTree
import com.anthropic.rattle.ide.rattle.psi.nodesOfTypes
import com.intellij.psi.tree.TokenSet
import com.intellij.psi.PsiFile
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.Processor
import com.intellij.util.indexing.DataIndexer
import com.intellij.util.indexing.DefaultFileTypeSpecificInputFilter
import com.intellij.util.indexing.FileBasedIndex
import com.intellij.util.indexing.FileContent
import com.intellij.util.indexing.ID
import com.intellij.util.indexing.IdFilter
import com.intellij.util.indexing.ScalarIndexExtension
import com.intellij.util.io.EnumeratorStringDescriptor
import com.intellij.util.io.KeyDescriptor

/**
 * Maps the name of every Rattle item (function, struct, enum, variant, field, trait, module, type alias, const,
 * static, ghost member, macro, named `impl`) to the files that declare it, so that resolve, Go to Symbol, and usage counting look a name up
 * instead of parsing every `.rt` file in the project. Parameters, bindings and type parameters are not in it:
 * they are seen only inside their item.
 */
class RattleDeclarationIndex : ScalarIndexExtension<String>() {
    override fun getName(): ID<String, Void> = NAME

    override fun getIndexer(): DataIndexer<String, Void?, FileContent> = DataIndexer { content ->
        val names = HashMap<String, Void?>()
        for (item in collectItems(content.psiFile)) {
            item.name?.let { names[it] = null }
        }
        names
    }

    override fun getKeyDescriptor(): KeyDescriptor<String> = EnumeratorStringDescriptor.INSTANCE

    // Bump whenever the parser starts to see other items in the same text: the stored names are then stale.
    override fun getVersion(): Int = 4

    override fun getInputFilter(): FileBasedIndex.InputFilter = DefaultFileTypeSpecificInputFilter(RattleFileType)

    override fun dependsOnFileContent(): Boolean = true

    companion object {
        val NAME: ID<String, Void> = ID.create("com.anthropic.rattle.declarations")

        /** Files in [scope] that declare an item called [name]. */
        fun filesDeclaring(name: String, scope: GlobalSearchScope): Collection<VirtualFile> =
            FileBasedIndex.getInstance().getContainingFiles(NAME, name, scope)

        /** Feeds every declared item name to [processor]; names of files outside [scope] may be included. */
        fun processAllNames(processor: Processor<in String>, scope: GlobalSearchScope, filter: IdFilter?): Boolean =
            FileBasedIndex.getInstance().processAllKeys(NAME, processor, scope, filter)

        /** The items of [file], cached until the file changes. */
        fun declarationsIn(file: RattleFile): RattleFileDeclarations =
            CachedValuesManager.getCachedValue(file) {
                val impls = nodesOfTypes(file, IMPLS).filterIsInstance<RattleImplItem>()
                val useTrees = nodesOfTypes(file, USE_TREES).filterIsInstance<RattleUseTree>()
                CachedValueProvider.Result.create(RattleFileDeclarations(collectItems(file), impls, useTrees), file)
            }

        private val IMPLS = TokenSet.create(RattleElementTypes.IMPL_ITEM)
        private val USE_TREES = TokenSet.create(RattleElementTypes.USE_TREE)

        /** The declarations with a name: not the `use` items, and not an `impl` without `as Name`. */
        private fun collectItems(file: PsiFile): List<RattleNamedElement> =
            nodesOfTypes(file, RattleElementTypes.DECLARATIONS).filterIsInstance<RattleNamedElement>().filter { it.name != null }
    }
}

/** The items, `impl` blocks and imports of one Rattle file, in document order; the items also by name. */
class RattleFileDeclarations(val all: List<RattleNamedElement>, impls: List<RattleImplItem>, val useTrees: List<RattleUseTree>) {
    private val byName: Map<String, List<RattleNamedElement>> = all.filter { it.name != null }.groupBy { it.name!! }
    private val implsByTarget: Map<String, List<RattleImplItem>> =
        impls.filter { it.targetName != null }.groupBy { it.targetName!! }

    fun named(name: String): List<RattleNamedElement> = byName[name] ?: emptyList()

    /** The `impl` blocks of the file for a type called [typeName]. */
    fun implsOf(typeName: String): List<RattleImplItem> = implsByTarget[typeName] ?: emptyList()
}
