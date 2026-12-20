package com.anthropic.rattle.ide.bazel

import com.anthropic.rattle.ide.antt.AnTTFileType
import com.anthropic.rattle.ide.rattle.RattleFileType
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Finds the directories of a workspace that hold Rattle or AnTT sources. */
object RattleSourceRoots {
    private val EXTENSIONS: Set<String> = setOf(RattleFileType.defaultExtension, AnTTFileType.defaultExtension)

    /**
     * The topmost directories under [workspaceRoot] that directly contain a `.rt` or `.antt` file. Each one is meant
     * to be indexed with all its subdirectories, so a new subdirectory of sources is covered without a new search.
     *
     * The search does not follow symbolic links (which skips the `bazel-*` output links) or enter hidden directories.
     * [checkCanceled] is called once per directory.
     */
    fun find(workspaceRoot: Path, checkCanceled: () -> Unit = {}): List<Path> {
        val roots = ArrayList<Path>()
        val pending = ArrayDeque<Path>().apply { add(workspaceRoot) }
        while (pending.isNotEmpty()) {
            checkCanceled()
            val dir = pending.removeFirst()
            val subdirs = ArrayList<Path>()
            var hasSources = false
            try {
                Files.newDirectoryStream(dir).use { entries ->
                    for (entry in entries) {
                        when {
                            Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS) ->
                                if (!entry.fileName.toString().startsWith(".")) subdirs.add(entry)
                            !hasSources && isSource(entry) -> hasSources = true
                        }
                    }
                }
            } catch (_: IOException) {
                continue // Unreadable, or deleted during the search.
            }
            if (hasSources) roots.add(dir) else pending.addAll(subdirs.sorted())
        }
        return roots
    }

    private fun isSource(file: Path): Boolean =
        file.fileName.toString().substringAfterLast('.', "") in EXTENSIONS &&
            Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
}
