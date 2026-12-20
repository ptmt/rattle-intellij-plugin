package com.anthropic.rattle.ide.format

import com.anthropic.rattle.ide.RattleBundle
import com.anthropic.rattle.ide.antt.psi.AnTTFile
import com.anthropic.rattle.ide.rattle.psi.RattleFile
import com.anthropic.rattle.ide.toolchain.RattleSettings
import com.anthropic.rattle.ide.toolchain.RattleToolchain
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessAdapter
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.formatting.service.AsyncDocumentFormattingService
import com.intellij.formatting.service.AsyncFormattingRequest
import com.intellij.formatting.service.FormattingService
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class RattleExternalFormattingService : AsyncDocumentFormattingService() {
    override fun getFeatures(): Set<FormattingService.Feature> = emptySet()

    override fun canFormat(file: PsiFile): Boolean = file is RattleFile || file is AnTTFile

    override fun getNotificationGroupId(): String = RattleBundle.message("formatter.notificationGroup")

    override fun getName(): String = RattleBundle.message("formatter.name")

    override fun createFormattingTask(formattingRequest: AsyncFormattingRequest): FormattingTask? {
        val context = formattingRequest.context
        val project = context.project
        val psiFile = context.containingFile
        val isAnTT = psiFile is AnTTFile
        val extension = if (isAnTT) ".antt" else ".rt"
        val tempFile = Files.createTempFile("rattle-fmt-", extension).toFile()
        val plan = buildFormatPlan(
            project = project,
            isAnTT = isAnTT,
            targetFile = tempFile,
            sourceFile = psiFile.virtualFile?.path?.let(::File),
        )
        if (plan == null) {
            tempFile.delete()
            formattingRequest.onError(
                RattleBundle.message("formatter.name"),
                RattleBundle.message("formatter.error.noTool"),
            )
            return null
        }

        return object : FormattingTask {
            @Volatile
            private var handler: OSProcessHandler? = null

            override fun run() {
                try {
                    tempFile.writeText(formattingRequest.documentText, StandardCharsets.UTF_8)
                    val processHandler = OSProcessHandler(plan.commandLine)
                    handler = processHandler
                    processHandler.addProcessListener(object : CapturingProcessAdapter() {
                        override fun processTerminated(event: ProcessEvent) {
                            try {
                                val exitCode = event.exitCode
                                if (exitCode == 0) {
                                    val formatted = if (plan.readsStdout) {
                                        output.stdout
                                    } else {
                                        tempFile.readText(StandardCharsets.UTF_8)
                                    }
                                    formattingRequest.onTextReady(formatted)
                                } else {
                                    val err = output.stderr.ifBlank { output.stdout }.trim()
                                    formattingRequest.onError(
                                        RattleBundle.message("formatter.name"),
                                        RattleBundle.message("formatter.error.failed", exitCode, err),
                                    )
                                }
                            } finally {
                                tempFile.delete()
                            }
                        }
                    })
                    processHandler.startNotify()
                    processHandler.waitFor()
                } catch (e: Exception) {
                    tempFile.delete()
                    formattingRequest.onError(
                        RattleBundle.message("formatter.name"),
                        e.message ?: e.javaClass.simpleName,
                    )
                }
            }

            override fun cancel(): Boolean {
                handler?.destroyProcess()
                tempFile.delete()
                return true
            }

            override fun isRunUnderProgress(): Boolean = true
        }
    }

    data class FormatPlan(
        val commandLine: GeneralCommandLine,
        val readsStdout: Boolean,
    )

    companion object {
        fun buildFormatPlan(
            project: Project?,
            isAnTT: Boolean,
            targetFile: File,
            sourceFile: File? = null,
            settings: RattleSettings = RattleSettings.getInstance(),
        ): FormatPlan? {
            val workDir = RattleToolchain.resolveWorkspaceRoot(project, sourceFile, settings)
            return if (isAnTT) {
                val antt = RattleToolchain.resolveAnTTExecutable(project, settings) ?: return null
                val cmd = GeneralCommandLine(antt, "fmt", "--stdout", targetFile.absolutePath)
                if (workDir != null) cmd.withWorkDirectory(workDir)
                FormatPlan(cmd, readsStdout = true)
            } else {
                val rattleFormat = RattleToolchain.resolveRattleFormatExecutable(project, settings)
                if (rattleFormat != null) {
                    val cmd = GeneralCommandLine(rattleFormat, targetFile.absolutePath)
                    if (workDir != null) cmd.withWorkDirectory(workDir)
                    FormatPlan(cmd, readsStdout = false)
                } else {
                    val bazel = RattleToolchain.resolveBazelExecutable(settings) ?: return null
                    if (workDir == null) return null
                    val cmd = GeneralCommandLine(
                        bazel, "run", "//tools/format/cli:rattle_format", "--", targetFile.absolutePath,
                    ).withWorkDirectory(workDir)
                    FormatPlan(cmd, readsStdout = false)
                }
            }
        }
    }
}
