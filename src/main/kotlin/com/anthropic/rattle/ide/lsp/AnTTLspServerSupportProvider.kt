package com.anthropic.rattle.ide.lsp

import com.anthropic.rattle.ide.RattleBundle
import com.anthropic.rattle.ide.toolchain.RattleSettings
import com.anthropic.rattle.ide.toolchain.RattleToolchain
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspServerManager
import com.intellij.platform.lsp.api.LspServerSupportProvider
import com.intellij.platform.lsp.api.ProjectWideLspServerDescriptor

class AnTTLspServerSupportProvider : LspServerSupportProvider {
    override fun fileOpened(
        project: Project,
        file: VirtualFile,
        serverStarter: LspServerSupportProvider.LspServerStarter,
    ) {
        if (!isAnTTFile(file)) return
        val settings = RattleSettings.getInstance()
        if (!settings.enableAnTTLsp) return

        val executable = RattleToolchain.resolveAnTTExecutable(project, settings) ?: return
        serverStarter.ensureServerStarted(AnTTLspServerDescriptor(project, executable))
    }

    companion object {
        fun isAnTTFile(file: VirtualFile): Boolean =
            file.extension.equals("antt", ignoreCase = true)
    }
}

class AnTTLspServerDescriptor(
    project: Project,
    private val executablePath: String,
) : ProjectWideLspServerDescriptor(project, RattleBundle.message("lsp.antt.serverName")) {

    override fun isSupportedFile(file: VirtualFile): Boolean =
        AnTTLspServerSupportProvider.isAnTTFile(file)

    override fun createCommandLine(): GeneralCommandLine {
        val cmd = GeneralCommandLine(executablePath, "lsp", "--stdio")
        val workDir = RattleToolchain.resolveWorkspaceRoot(project)?.absolutePath ?: project.basePath
        if (workDir != null) {
            cmd.withWorkDirectory(workDir)
        }
        return cmd
    }
}

object AnTTLspRestarter {
    @JvmStatic
    fun restartAll(projects: Array<Project>) {
        for (project in projects) {
            if (!project.isDisposed) {
                LspServerManager.getInstance(project)
                    .stopAndRestartIfNeeded(AnTTLspServerSupportProvider::class.java)
            }
        }
    }
}
