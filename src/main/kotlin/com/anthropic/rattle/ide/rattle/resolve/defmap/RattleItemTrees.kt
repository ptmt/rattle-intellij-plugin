package com.anthropic.rattle.ide.rattle.resolve.defmap

import com.anthropic.rattle.ide.rattle.crates.RattleCrateGraph
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.impl.LoadTextUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.ModificationTracker
import com.intellij.openapi.util.SimpleModificationTracker
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiTreeChangeAdapter
import com.intellij.psi.PsiTreeChangeEvent
import java.util.concurrent.ConcurrentHashMap

/**
 * The item tree of every Rattle file that name resolution has read, and the tracker of the project's structure.
 *
 * A tree is read from the text of its file with no PSI, and kept until the text changes. After an edit the new
 * tree is compared with the old one: when only the body of a function changed, the old tree stays, object and
 * all, so a def map that was built from it is still right, and [structureTracker] does not move.
 *
 * Call it in a read action.
 */
@Service(Service.Level.PROJECT)
class RattleItemTrees(private val project: Project) : Disposable {
    private class Entry(val stamp: Long, val tree: RattleItemTree)

    private val entries = ConcurrentHashMap<VirtualFile, Entry>()

    /** The files whose text may have changed since their tree was read. */
    private val dirty: MutableSet<VirtualFile> = ConcurrentHashMap.newKeySet()
    private val changes = SimpleModificationTracker()

    /** How many trees were read from a text: what a test of invalidation counts. */
    @Volatile
    var readCount = 0L
        private set

    init {
        project.messageBus.connect(this).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                for (event in events) note(event)
            }
        })
        PsiManager.getInstance(project).addPsiTreeChangeListener(object : PsiTreeChangeAdapter() {
            override fun childrenChanged(event: PsiTreeChangeEvent) = note(event)
            override fun childAdded(event: PsiTreeChangeEvent) = note(event)
            override fun childRemoved(event: PsiTreeChangeEvent) = note(event)
            override fun childReplaced(event: PsiTreeChangeEvent) = note(event)
            override fun childMoved(event: PsiTreeChangeEvent) = note(event)
            override fun propertyChanged(event: PsiTreeChangeEvent) = note(event)
        }, this)
        // a file that is typed in before it has any PSI
        EditorFactory.getInstance().eventMulticaster.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                val file = FileDocumentManager.getInstance().getFile(event.document) ?: return
                if (isSource(file.name)) dirty += file
            }
        }, this)
    }

    /**
     * Changes when the declarations of the project may have changed: the text of a `.rt` file changed anywhere
     * but inside the body of a function, a source file or a directory came or went, or the crates changed
     * ([RattleCrateGraph.modificationTracker]). Typing inside a body leaves it as it is.
     */
    val structureTracker: ModificationTracker = ModificationTracker {
        flush()
        changes.modificationCount + RattleCrateGraph.getInstance(project).modificationTracker.modificationCount
    }

    /** The tree of [file] as its text is now; for a file with unsaved or uncommitted changes, as its PSI has it. */
    fun treeOf(file: VirtualFile): RattleItemTree {
        if (!file.isValid) return RattleItemTree.EMPTY
        val provider = PsiManager.getInstance(project).findViewProvider(file)
        val stamp = provider?.modificationStamp ?: file.modificationStamp
        val cached = entries[file]
        if (cached != null && cached.stamp == stamp) return cached.tree
        // no check for cancellation here: the tracker of the structure reads trees too, and has to give a number
        val text: CharSequence = provider?.contents ?: LoadTextUtil.loadText(file)
        val read = RattleItemTreeBuilder.build(text)
        readCount++
        val tree = when {
            cached == null || cached.tree != read -> read
            cached.tree.structureHash == read.structureHash -> cached.tree
            // a signature or a member changed, the names did not: the lists of the old tree stay, so that a
            // comparison with it is quick
            else -> read.withItemsOf(cached.tree)
        }
        entries[file] = Entry(stamp, tree)
        val wasUnknown = cached == null && dirty.remove(file)
        if (wasUnknown || (cached != null && cached.tree.structureHash != read.structureHash)) changes.incModificationCount()
        return tree
    }

    /** Reads again the files that changed, and counts a change for each whose structure is another now. */
    private fun flush() {
        if (dirty.isEmpty()) return
        val application = ApplicationManager.getApplication()
        if (application.isReadAccessAllowed) flushNow() else ReadAction.compute(ThrowableComputable<Unit, RuntimeException> { flushNow() })
    }

    private fun flushNow() {
        for (file in dirty.toTypedArray()) {
            if (!file.isValid) {
                dirty.remove(file)
                entries.remove(file)
                changes.incModificationCount()
            } else if (entries[file] == null) {
                // nothing is known of how it was before
                dirty.remove(file)
                changes.incModificationCount()
            } else {
                treeOf(file)
                dirty.remove(file)
            }
        }
    }

    private fun note(event: PsiTreeChangeEvent) {
        val file = event.file?.virtualFile ?: return
        if (isSource(file.name)) dirty += file
    }

    private fun note(event: VFileEvent) {
        when (event) {
            is VFileContentChangeEvent -> if (isSource(event.file.name)) dirty += event.file
            is VFileCreateEvent -> if (event.isDirectory || isSource(event.childName)) changes.incModificationCount()
            is VFileDeleteEvent -> if (event.file.isDirectory || isSource(event.file.name)) {
                entries.remove(event.file)
                changes.incModificationCount()
            }
            is VFileCopyEvent -> if (event.file.isDirectory || isSource(event.newChildName)) changes.incModificationCount()
            is VFileMoveEvent -> if (event.file.isDirectory || isSource(event.file.name)) changes.incModificationCount()
            is VFilePropertyChangeEvent -> if (event.propertyName == VirtualFile.PROP_NAME &&
                (event.file.isDirectory || isSource(event.oldValue as? String) || isSource(event.newValue as? String))
            ) {
                changes.incModificationCount()
            }
        }
    }

    private fun isSource(name: String?): Boolean = name != null && (name.endsWith(".rt") || name.endsWith(".rs"))

    override fun dispose() {}

    companion object {
        fun getInstance(project: Project): RattleItemTrees = project.service()
    }
}
