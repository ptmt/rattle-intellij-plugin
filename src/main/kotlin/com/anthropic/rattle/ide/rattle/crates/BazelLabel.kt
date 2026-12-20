package com.anthropic.rattle.ide.rattle.crates

import com.intellij.openapi.vfs.VFileProperty
import com.intellij.openapi.vfs.VirtualFile
import java.util.TreeSet

/**
 * `@repository//package/path:name`. [repository] is null for a label that names none, which is then in the
 * repository of the file that wrote it; [packagePath] is empty for the package at the top of a repository.
 */
internal data class BazelLabel(val repository: String?, val packagePath: String, val name: String) {
    override fun toString(): String = (repository?.let { "@$it" } ?: "") + "//" + packagePath + ":" + name

    companion object {
        /**
         * Reads a label as Bazel does: `//pkg` is `//pkg:pkg`, `:name` and `name` are in [currentPackage], `@repo` is
         * `@repo//:repo`. Null for what is no label of one target, like `//pkg/...`.
         */
        fun parse(text: String, currentPackage: String): BazelLabel? {
            var rest = text.trim()
            if (rest.isEmpty() || rest.endsWith("/...") || rest.endsWith(":all") || rest.endsWith(":*")) return null
            var repository: String? = null
            if (rest.startsWith("@")) {
                // `@@name` is a canonical name, which the reader takes like an apparent one
                val body = rest.trimStart('@')
                val slashes = body.indexOf("//")
                if (slashes < 0) return if (body.isEmpty() || body.contains(':') || body.contains('/')) null else BazelLabel(body, "", body)
                repository = body.substring(0, slashes)
                rest = body.substring(slashes)
            }
            if (rest.startsWith("//")) {
                val path = rest.substring(2)
                val colon = path.indexOf(':')
                val packagePath = (if (colon < 0) path else path.substring(0, colon)).trim('/')
                val name = if (colon < 0) packagePath.substringAfterLast('/') else path.substring(colon + 1)
                return if (name.isEmpty()) null else BazelLabel(repository, packagePath, name)
            }
            if (repository != null) return null
            val name = rest.removePrefix(":")
            return if (name.isEmpty()) null else BazelLabel(null, currentPackage, name)
        }
    }
}

/**
 * A label and the repository that it is in when it names none. A string in a BUILD file is relative to that file's
 * repository, a `Label("...")` of a .bzl file to the repository of the .bzl file. [base] is null for a label of the
 * Rattle rules when the reader does not know where they come from.
 */
internal class BazelLabelReference(val label: BazelLabel, val base: BazelWorkspace?) {
    override fun toString(): String = label.toString()
}

/** The value of `Label("...")`. */
internal class BazelLabelValue(val reference: BazelLabelReference) : StarlarkObject, StarlarkPrintable {
    private val label: BazelLabel get() = reference.label

    override fun attribute(name: String): Any? = when (name) {
        "name" -> label.name
        "package" -> label.packagePath
        "repo_name", "workspace_name" -> label.repository ?: ""
        "same_package_label" -> StarlarkCallable { arguments, _ ->
            (arguments.positional.firstOrNull() as? String)?.let { BazelLabelValue(BazelLabelReference(label.copy(name = it), reference.base)) }
                ?: StarlarkUnknown
        }
        "relative" -> StarlarkCallable { arguments, _ ->
            (arguments.positional.firstOrNull() as? String)?.let { BazelLabel.parse(it, label.packagePath) }?.let { relative ->
                BazelLabelValue(BazelLabelReference(if (relative.repository == null) relative.copy(repository = label.repository) else relative, reference.base))
            } ?: StarlarkUnknown
        }
        else -> null
    }

    override fun print(): String = label.toString()
    override fun equals(other: Any?): Boolean = other is BazelLabelValue && other.label == label && other.reference.base === reference.base
    override fun hashCode(): Int = label.hashCode()
}

/** The patterns of `glob()` and of `ignore_directories()`: `*` inside a name, `**` for any number of directories. */
internal object BazelGlob {
    /** More files than a `glob` of a BUILD file means; the search stops there. */
    private const val MAX_VISITED = 200_000

    fun isPackage(directory: VirtualFile): Boolean = buildFile(directory) != null

    fun buildFile(directory: VirtualFile): VirtualFile? =
        (directory.findChild("BUILD.bazel") ?: directory.findChild("BUILD"))?.takeIf { !it.isDirectory }

    /**
     * The paths from [directory] of the files that match one of [include] and none of [exclude], sorted, as Bazel
     * gives them. Like Bazel's, the search does not enter a directory that is a package of its own.
     */
    fun files(directory: VirtualFile, include: List<String>, exclude: List<String>, excludeDirectories: Boolean): List<String> {
        val found = TreeSet<String>()
        var visited = 0

        fun walk(current: VirtualFile, segments: List<String>, index: Int, prefix: String) {
            if (index == segments.size || visited > MAX_VISITED) return
            val segment = segments[index]
            val isLast = index == segments.lastIndex
            fun take(child: VirtualFile) {
                visited++
                val isDirectory = child.isDirectory
                if (isDirectory && (child.`is`(VFileProperty.SYMLINK) || isPackage(child))) return
                if (isLast) {
                    if (!isDirectory || !excludeDirectories) found += prefix + child.name
                } else if (isDirectory) {
                    walk(child, segments, index + 1, prefix + child.name + "/")
                }
            }
            when {
                segment == "**" -> {
                    walk(current, segments, index + 1, prefix)
                    for (child in current.children) {
                        visited++
                        if (child.isDirectory) {
                            if (child.`is`(VFileProperty.SYMLINK) || isPackage(child)) continue
                            if (isLast && !excludeDirectories) found += prefix + child.name
                            walk(child, segments, index, prefix + child.name + "/")
                        } else if (isLast) {
                            found += prefix + child.name
                        }
                    }
                }
                '*' in segment -> for (child in current.children) if (matchesName(segment, child.name)) take(child)
                else -> current.findChild(segment)?.let(::take)
            }
        }

        for (pattern in include) walk(directory, pattern.split('/').filter { it.isNotEmpty() }, 0, "")
        if (exclude.isNotEmpty()) found.removeIf { path -> exclude.any { matches(it, path) } }
        return found.toList()
    }

    fun matches(pattern: String, path: String): Boolean =
        matches(pattern.split('/').filter { it.isNotEmpty() }, 0, path.split('/').filter { it.isNotEmpty() }, 0)

    fun matches(pattern: List<String>, patternIndex: Int, path: List<String>, pathIndex: Int): Boolean {
        if (patternIndex == pattern.size) return pathIndex == path.size
        if (pattern[patternIndex] == "**") {
            return (pathIndex..path.size).any { matches(pattern, patternIndex + 1, path, it) }
        }
        return pathIndex < path.size && matchesName(pattern[patternIndex], path[pathIndex]) &&
            matches(pattern, patternIndex + 1, path, pathIndex + 1)
    }

    /** Whether [name] matches [pattern], in which `*` stands for any characters. */
    fun matchesName(pattern: String, name: String): Boolean {
        var p = 0
        var n = 0
        var star = -1
        var afterStar = 0
        while (n < name.length) {
            when {
                p < pattern.length && pattern[p] == '*' -> {
                    star = p++
                    afterStar = n
                }
                p < pattern.length && pattern[p] == name[n] -> {
                    p++
                    n++
                }
                star >= 0 -> {
                    p = star + 1
                    n = ++afterStar
                }
                else -> return false
            }
        }
        while (p < pattern.length && pattern[p] == '*') p++
        return p == pattern.length
    }
}
