package com.anthropic.rattle.ide.run

import java.io.File

data class RattleBazelTarget(
    val workspaceRoot: File,
    val label: String,
    val ruleKind: String,
)

object RattleBazelTargetResolver {
    private val RULE_REGEX = Regex(
        """(rattle_binary|rattle_library|rattle_test|program_test)\s*\(([^)]*)\)""",
        setOf(RegexOption.DOT_MATCHES_ALL),
    )
    private val NAME_REGEX = Regex("""name\s*=\s*"([^"]+)"""")

    fun resolveForFile(file: File, workspaceRootHint: File? = null): RattleBazelTarget? {
        val buildFile = findNearestBuildFile(file) ?: return null
        val packageDir = buildFile.parentFile ?: return null
        val workspaceRoot = workspaceRootHint?.takeIf { isAncestor(it, packageDir) }
            ?: findWorkspaceRoot(packageDir)
            ?: return null

        val relPath = workspaceRoot.toPath().relativize(packageDir.toPath()).toString()
            .replace(File.separatorChar, '/')
        val pkg = if (relPath.isEmpty() || relPath == ".") "//" else "//$relPath"

        val content = runCatching { buildFile.readText() }.getOrNull() ?: return null
        val match = RULE_REGEX.find(content)
        val ruleKind = match?.groupValues?.get(1) ?: "rattle_binary"
        val ruleBody = match?.groupValues?.get(2).orEmpty()
        val name = NAME_REGEX.find(ruleBody)?.groupValues?.get(1) ?: packageDir.name
        val label = if (pkg == "//") "//:$name" else "$pkg:$name"

        return RattleBazelTarget(
            workspaceRoot = workspaceRoot,
            label = label,
            ruleKind = ruleKind,
        )
    }

    private fun findNearestBuildFile(file: File): File? {
        var dir = if (file.isDirectory) file else file.parentFile
        while (dir != null) {
            val buildBazel = File(dir, "BUILD.bazel")
            if (buildBazel.isFile) return buildBazel
            val build = File(dir, "BUILD")
            if (build.isFile) return build
            if (File(dir, "MODULE.bazel").isFile || File(dir, "REPO.bazel").isFile || File(dir, "WORKSPACE").isFile) {
                return null
            }
            dir = dir.parentFile
        }
        return null
    }

    private fun findWorkspaceRoot(startDir: File): File? {
        var dir: File? = startDir
        while (dir != null) {
            if (File(dir, "MODULE.bazel").isFile || File(dir, "REPO.bazel").isFile || File(dir, "WORKSPACE").isFile) {
                return dir
            }
            dir = dir.parentFile
        }
        return null
    }

    private fun isAncestor(ancestor: File, child: File): Boolean =
        child.toPath().normalize().startsWith(ancestor.toPath().normalize())
}
