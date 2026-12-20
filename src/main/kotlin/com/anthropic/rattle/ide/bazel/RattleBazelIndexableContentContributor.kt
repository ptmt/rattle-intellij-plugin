package com.anthropic.rattle.ide.bazel

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.platform.backend.workspace.WorkspaceModel
import com.intellij.platform.workspace.storage.url.VirtualFileUrl
import org.jetbrains.bazel.config.rootDir
import org.jetbrains.bazel.workspace.indexing.IndexableContent
import org.jetbrains.bazel.workspace.indexing.IndexableContentContributor

/**
 * Lets the Bazel plugin index Rattle and AnTT sources.
 *
 * The Bazel plugin indexes only the sources of the targets it understands (Java, Kotlin, Python, ...). It leaves
 * the rest of the project directories in the project but unindexed, and `rattle_library` is not one of the targets
 * it understands. Without an index, Find Usages, usage counts, cross-file resolve, and Go to Symbol find nothing.
 *
 * The Bazel plugin asks for this content on each sync, so a directory of Rattle files created after a sync is
 * indexed only after the next one. New files in a directory found by an earlier sync are indexed right away.
 */
class RattleBazelIndexableContentContributor : IndexableContentContributor {
    override fun getIndexableContent(project: Project): IndexableContent {
        val root = project.rootDir.toNioPath()
        val urlManager = WorkspaceModel.getInstance(project).getVirtualFileUrlManager()
        val roots = RattleSourceRoots.find(root, ProgressManager::checkCanceled)
            .mapTo(LinkedHashSet()) { urlManager.getOrCreateFromUrl(VfsUtilCore.pathToUrl(it.toString())) }
        return RattleIndexableContent(recursiveRoots = roots)
    }
}

private class RattleIndexableContent(
    override val recursiveRoots: Set<VirtualFileUrl>,
    override val nonRecursiveRoots: Set<VirtualFileUrl> = emptySet(),
) : IndexableContent
