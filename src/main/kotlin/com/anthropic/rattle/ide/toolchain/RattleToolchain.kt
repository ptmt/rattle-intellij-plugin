package com.anthropic.rattle.ide.toolchain

import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import com.intellij.openapi.project.Project
import java.io.File

object RattleToolchain {
    fun resolveBazelExecutable(settings: RattleSettings = RattleSettings.getInstance()): String? {
        return resolveExecutable(settings.bazelPath, listOf("bazel", "bazelisk"))
    }

    fun resolveAnTTExecutable(
        project: Project? = null,
        settings: RattleSettings = RattleSettings.getInstance(),
    ): String? {
        val explicit = resolveExplicit(settings.anttPath)
        if (explicit != null) return explicit

        val candidates = mutableListOf<File>()
        val roots = listOfNotNull(
            settings.workspaceRoot.takeIf { it.isNotBlank() }?.let(::File),
            project?.basePath?.let(::File),
        )
        for (root in roots) {
            candidates += File(root, "antt/target/release/antt")
            candidates += File(root, "../antt/target/release/antt")
            candidates += File(root, "target/release/antt")
        }
        candidates.firstOrNull { it.isFile && it.canExecute() }?.let { return it.absolutePath }

        return PathEnvironmentVariableUtil.findInPath("antt")?.absolutePath
    }

    fun resolveRattleExecutable(
        project: Project? = null,
        settings: RattleSettings = RattleSettings.getInstance(),
    ): String? {
        val explicit = resolveExplicit(settings.rattlePath)
        if (explicit != null) return explicit

        val roots = listOfNotNull(
            settings.workspaceRoot.takeIf { it.isNotBlank() }?.let(::File),
            project?.basePath?.let(::File),
        )
        for (root in roots) {
            val built = File(root, "build/rattle")
            if (built.isFile && built.canExecute()) return built.absolutePath
            val nested = File(root, "rattle/build/rattle")
            if (nested.isFile && nested.canExecute()) return nested.absolutePath
        }

        return PathEnvironmentVariableUtil.findInPath("rattle")?.absolutePath
    }

    fun resolveRattleFormatExecutable(
        project: Project? = null,
        settings: RattleSettings = RattleSettings.getInstance(),
    ): String? {
        val explicit = resolveExplicit(settings.rattleFormatPath)
        if (explicit != null) return explicit

        val roots = listOfNotNull(
            settings.workspaceRoot.takeIf { it.isNotBlank() }?.let(::File),
            project?.basePath?.let(::File),
        )
        for (root in roots) {
            val built = File(root, "bazel-bin/tools/format/cli/rattle_format")
            if (built.isFile && built.canExecute()) return built.absolutePath
        }

        return PathEnvironmentVariableUtil.findInPath("rattle_format")?.absolutePath
            ?: PathEnvironmentVariableUtil.findInPath("rattle-format")?.absolutePath
    }

    fun resolveWorkspaceRoot(
        project: Project? = null,
        startFile: File? = null,
        settings: RattleSettings = RattleSettings.getInstance(),
    ): File? {
        settings.workspaceRoot.takeIf { it.isNotBlank() }?.let {
            val f = File(it)
            if (f.isDirectory) return f
        }

        var dir = startFile?.let { if (it.isDirectory) it else it.parentFile }
        while (dir != null) {
            if (File(dir, "MODULE.bazel").isFile || File(dir, "REPO.bazel").isFile || File(dir, "WORKSPACE").isFile) {
                return dir
            }
            dir = dir.parentFile
        }

        val base = project?.basePath?.let(::File)
        if (base != null && base.isDirectory) {
            val nestedRattle = File(base, "rattle")
            if (File(nestedRattle, "MODULE.bazel").isFile && !File(base, "MODULE.bazel").isFile) {
                return nestedRattle
            }
            return base
        }
        return null
    }

    private fun resolveExecutable(configured: String, pathNames: List<String>): String? {
        resolveExplicit(configured)?.let { return it }
        for (name in pathNames) {
            PathEnvironmentVariableUtil.findInPath(name)?.let { return it.absolutePath }
        }
        return null
    }

    private fun resolveExplicit(configured: String): String? {
        val trimmed = configured.trim()
        if (trimmed.isEmpty()) return null
        val file = File(trimmed)
        return if (file.isFile && file.canExecute()) file.absolutePath else trimmed
    }
}
