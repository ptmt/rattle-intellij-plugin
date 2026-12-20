package com.anthropic.rattle.ide.rattle.types.psi

import com.anthropic.rattle.ide.rattle.crates.RattleCrateGraph
import com.anthropic.rattle.ide.rattle.psi.RattleBlock
import com.anthropic.rattle.ide.rattle.psi.RattleFile
import com.anthropic.rattle.ide.rattle.psi.RattleFnItem
import com.anthropic.rattle.ide.rattle.psi.RattleItem
import com.anthropic.rattle.ide.rattle.psi.RattleMacroItem
import com.anthropic.rattle.ide.rattle.resolve.RattleNameResolution
import com.anthropic.rattle.ide.rattle.resolve.RattleNameResolutionImpl
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.SimpleModificationTracker
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiTreeChangeAdapter
import com.intellij.psi.PsiTreeChangeEvent
import com.intellij.psi.impl.PsiTreeChangeEventImpl
import com.intellij.psi.util.PsiTreeUtil

/**
 * The name resolution that the type side asks: the def maps of the crates, with macro expansion. This is the one
 * place of the type side that says which implementation it is.
 */
fun rattleNameResolution(project: Project): RattleNameResolution = RattleNameResolutionImpl.getInstance(project)

/**
 * Tells an edit inside the body of a function from an edit that may change declarations.
 *
 * The inference of a body is kept until that body changes, or until a declaration anywhere may have changed
 * ([RattleNameResolution.structureTracker]). The contract of name resolution gives the second; this gives the
 * first, as a stamp on the function whose body was edited. An edit inside a body that touches an item in it
 * (a nested function, a local struct, an impl) changes a declaration that name resolution's tracker does not
 * watch, since it stands in a body: [structure] counts those, and [declarationsStamp] has both.
 */
internal class RattleChangeTracker private constructor(project: Project) : PsiTreeChangeAdapter() {
    /** Counts the edits of items that stand in bodies. Those outside bodies are name resolution's to count. */
    val structure = SimpleModificationTracker()

    init {
        // The crate graph is a service of the project, so its end is the end of this listener.
        PsiManager.getInstance(project).addPsiTreeChangeListener(this, RattleCrateGraph.getInstance(project))
    }

    override fun childrenChanged(event: PsiTreeChangeEvent) = changed(event)
    override fun childAdded(event: PsiTreeChangeEvent) = changed(event)
    override fun childRemoved(event: PsiTreeChangeEvent) = changed(event)
    override fun childReplaced(event: PsiTreeChangeEvent) = changed(event)
    override fun childMoved(event: PsiTreeChangeEvent) = changed(event)

    private fun changed(event: PsiTreeChangeEvent) {
        // The event that closes every change says only that its file changed: the ones before it said where.
        if ((event as? PsiTreeChangeEventImpl)?.isGenericChange == true) return
        // A file that comes or goes, and a BUILD file, which decides the crates, move name resolution's tracker.
        if (event.file !is RattleFile) return
        val parent = event.parent
        val owner = if (parent == null || touchesItem(event)) null else bodyOwnerOf(parent)
        if (owner == null) {
            structure.incModificationCount()
        } else {
            owner.putUserData(BODY_STAMP, (owner.getUserData(BODY_STAMP) ?: 0L) + 1)
        }
    }

    private fun touchesItem(event: PsiTreeChangeEvent): Boolean {
        val changed = listOfNotNull(event.child, event.oldChild, event.newChild)
        if (changed.isEmpty()) return (event.parent as? RattleBlock)?.items?.isNotEmpty() == true
        return changed.any { it is RattleItem || PsiTreeUtil.findChildOfType(it, RattleItem::class.java) != null }
    }

    companion object {
        private val TRACKER = Key.create<RattleChangeTracker>("rattle.types.changes")
        private val BODY_STAMP = Key.create<Long>("rattle.types.bodyStamp")

        fun getInstance(project: Project): RattleChangeTracker {
            project.getUserData(TRACKER)?.let { return it }
            synchronized(TRACKER) {
                project.getUserData(TRACKER)?.let { return it }
                return RattleChangeTracker(project).also { project.putUserData(TRACKER, it) }
            }
        }

        /**
         * Changes when a declaration may have changed, in a module or in a body: what the lowered
         * declarations and the results of bodies are kept by.
         */
        fun declarationsStamp(project: Project): Long =
            rattleNameResolution(project).structureTracker.modificationCount + getInstance(project).structure.modificationCount

        /** How many times the body of this function was edited since its declaration was last parsed. */
        fun bodyStamp(owner: PsiElement): Long = owner.getUserData(BODY_STAMP) ?: 0L

        /**
         * The function whose body holds [element], if nothing between them is an item: an edit there changes
         * what the body means and nothing else.
         */
        fun bodyOwnerOf(element: PsiElement): RattleFnItem? {
            var current: PsiElement? = element
            while (current != null && current !is PsiFile) {
                val parent = current.parent
                if (current is RattleBlock && parent is RattleFnItem) return parent
                if (current is RattleItem && current !is RattleMacroItem) return null
                current = parent
            }
            return null
        }
    }
}
