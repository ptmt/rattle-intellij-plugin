package com.anthropic.rattle.ide.rattle.index

import com.anthropic.rattle.ide.rattle.RattleFileType
import com.anthropic.rattle.ide.rattle.psi.RattleNamedElement
import com.anthropic.rattle.ide.rattle.psi.RattleTraitItem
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
 * Maps the name of an item of a trait (`clone`, `encode`, `Target`) to the files that declare a trait with it.
 *
 * A method that a type does not declare itself comes from a trait: a derive, or an `impl<T: Bound> Trait for T`.
 * Hundreds of files can have an `impl` with a `clone`; this index gives the few that declare a trait with one.
 */
class RattleTraitMemberIndex : ScalarIndexExtension<String>() {
    override fun getName(): ID<String, Void> = NAME

    override fun getIndexer(): DataIndexer<String, Void?, FileContent> = DataIndexer { content ->
        val names = HashMap<String, Void?>()
        for (trait in nodesOfTypes(content.psiFile, TRAITS)) {
            if (trait !is RattleTraitItem) continue
            for (member in trait.members) (member as? RattleNamedElement)?.name?.let { names[it] = null }
        }
        names
    }

    override fun getKeyDescriptor(): KeyDescriptor<String> = EnumeratorStringDescriptor.INSTANCE

    override fun getVersion(): Int = 2

    override fun getInputFilter(): FileBasedIndex.InputFilter = DefaultFileTypeSpecificInputFilter(RattleFileType)

    override fun dependsOnFileContent(): Boolean = true

    companion object {
        val NAME: ID<String, Void> = ID.create("com.anthropic.rattle.traitMembers")

        private val TRAITS = TokenSet.create(RattleElementTypes.TRAIT_ITEM)

        /** Files in [scope] that declare a trait with an item called [name]. */
        fun filesDeclaring(name: String, scope: GlobalSearchScope): Collection<VirtualFile> =
            FileBasedIndex.getInstance().getContainingFiles(NAME, name, scope)
    }
}
