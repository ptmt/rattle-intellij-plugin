package com.anthropic.rattle.ide.rattle.index

import com.anthropic.rattle.ide.rattle.RattleFileType
import com.anthropic.rattle.ide.rattle.psi.RattleImplItem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.GlobalSearchScope
import com.anthropic.rattle.ide.rattle.psi.RattleElementTypes
import com.anthropic.rattle.ide.rattle.psi.nodesOfTypes
import com.intellij.psi.tree.TokenSet
import com.intellij.util.indexing.DataIndexer
import com.intellij.util.indexing.DefaultFileTypeSpecificInputFilter
import com.intellij.util.indexing.FileBasedIndex
import com.intellij.util.indexing.FileContent
import com.intellij.util.indexing.ID
import com.intellij.util.indexing.ScalarIndexExtension
import com.intellij.util.io.EnumeratorStringDescriptor
import com.intellij.util.io.KeyDescriptor

/**
 * Maps the name of a type to the files that hold an `impl` block for it, so that the methods of `Buffer` in
 * `Buffer::new()` are found without parsing every `.rt` file of the project.
 */
class RattleImplIndex : ScalarIndexExtension<String>() {
    override fun getName(): ID<String, Void> = NAME

    override fun getIndexer(): DataIndexer<String, Void?, FileContent> = DataIndexer { content ->
        val names = HashMap<String, Void?>()
        for (impl in nodesOfTypes(content.psiFile, IMPLS)) {
            if (impl !is RattleImplItem) continue
            impl.targetName?.let { names[it] = null }
            impl.traitRef?.referenceName?.let { names[TRAIT_KEY_PREFIX + it] = null }
        }
        names
    }

    override fun getKeyDescriptor(): KeyDescriptor<String> = EnumeratorStringDescriptor.INSTANCE

    override fun getVersion(): Int = 3

    override fun getInputFilter(): FileBasedIndex.InputFilter = DefaultFileTypeSpecificInputFilter(RattleFileType)

    override fun dependsOnFileContent(): Boolean = true

    companion object {
        val NAME: ID<String, Void> = ID.create("com.anthropic.rattle.impls")

        private val IMPLS = TokenSet.create(RattleElementTypes.IMPL_ITEM)

        /** Stands before the name of a trait in a key; no name of a type starts with it. */
        private const val TRAIT_KEY_PREFIX = "for "

        /** Files in [scope] with an `impl Trait for ...` block for a trait called [traitName]. */
        fun filesImplementingTrait(traitName: String, scope: GlobalSearchScope): Collection<VirtualFile> =
            FileBasedIndex.getInstance().getContainingFiles(NAME, TRAIT_KEY_PREFIX + traitName, scope)

        /** Files in [scope] with an `impl` block for a type called [typeName]. */
        fun filesImplementing(typeName: String, scope: GlobalSearchScope): Collection<VirtualFile> =
            FileBasedIndex.getInstance().getContainingFiles(NAME, typeName, scope)
    }
}
