package com.anthropic.rattle.ide.rattle.crates

import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * The parsed BUILD, MODULE.bazel and .bzl files. A file is parsed again only when its text changes, so that reading
 * the crates again after one BUILD file changed costs one parse and not a thousand.
 */
internal open class StarlarkSources {
    private class Parsed(val stamp: Any, val file: StarlarkFile)

    private val parsed = ConcurrentHashMap<VirtualFile, Parsed>()

    /** How many files were parsed so far; the tests of the cache read it. */
    val parseCount = AtomicInteger()

    /** A value that changes whenever what [text] gives for [file] does. */
    protected open fun stamp(file: VirtualFile): Any = file.modificationStamp

    protected open fun text(file: VirtualFile): CharSequence? = try {
        VfsUtilCore.loadText(file)
    } catch (_: IOException) {
        null
    }

    /** Null for a file that cannot be read. */
    fun parse(file: VirtualFile): StarlarkFile? {
        if (!file.isValid || file.isDirectory) return null
        val stamp = stamp(file)
        parsed[file]?.takeIf { it.stamp == stamp }?.let { return it.file }
        val text = text(file) ?: return null
        parseCount.incrementAndGet()
        return StarlarkParser.parse(text).also { parsed[file] = Parsed(stamp, it) }
    }

    /** The lines of a file that is not Starlark, like `.bazelignore`. */
    fun lines(file: VirtualFile): List<String> = if (file.isValid && !file.isDirectory) text(file)?.lines() ?: emptyList() else emptyList()

    /** Drops the files that are gone. */
    fun prune() {
        parsed.keys.removeIf { !it.isValid }
    }
}
