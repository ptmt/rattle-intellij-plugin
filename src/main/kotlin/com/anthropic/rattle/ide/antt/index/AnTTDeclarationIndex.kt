package com.anthropic.rattle.ide.antt.index

import com.anthropic.rattle.ide.antt.AnTTFileType
import com.anthropic.rattle.ide.antt.psi.AnTTFile
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.GlobalSearchScope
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
 * Maps the name of every top-level AnTT declaration to the files that declare it, so that resolve, Go to Symbol,
 * and completion look a name up instead of parsing every `.antt` file in the project.
 */
class AnTTDeclarationIndex : ScalarIndexExtension<String>() {
    override fun getName(): ID<String, Void> = NAME

    override fun getIndexer(): DataIndexer<String, Void?, FileContent> = DataIndexer { content ->
        val names = HashMap<String, Void?>()
        (content.psiFile as? AnTTFile)?.namedDeclarations()?.forEach { declaration ->
            declaration.name?.let { names[it] = null }
        }
        names
    }

    override fun getKeyDescriptor(): KeyDescriptor<String> = EnumeratorStringDescriptor.INSTANCE

    // Bump whenever the parser starts to see other declarations in the same text: the stored names are then stale.
    override fun getVersion(): Int = 1

    override fun getInputFilter(): FileBasedIndex.InputFilter = DefaultFileTypeSpecificInputFilter(AnTTFileType)

    override fun dependsOnFileContent(): Boolean = true

    companion object {
        val NAME: ID<String, Void> = ID.create("com.anthropic.antt.declarations")

        /** Files in [scope] that declare something called [name]. */
        fun filesDeclaring(name: String, scope: GlobalSearchScope): Collection<VirtualFile> =
            FileBasedIndex.getInstance().getContainingFiles(NAME, name, scope)

        /** Feeds every declared name to [processor]; names of files outside [scope] may be included. */
        fun processAllNames(processor: Processor<in String>, scope: GlobalSearchScope, filter: IdFilter?): Boolean =
            FileBasedIndex.getInstance().processAllKeys(NAME, processor, scope, filter)
    }
}
