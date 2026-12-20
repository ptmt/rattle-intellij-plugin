package com.anthropic.rattle.ide.run

import com.anthropic.rattle.ide.RattleBundle
import com.anthropic.rattle.ide.toolchain.RattleSettings
import com.anthropic.rattle.ide.toolchain.RattleToolchain
import com.intellij.execution.ExecutionException
import com.intellij.execution.Executor
import com.intellij.execution.configurations.*
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessHandlerFactory
import com.intellij.execution.process.ProcessTerminatedListener
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.execution.ParametersListUtil
import javax.swing.JComponent

class RattleRunConfigurationOptions : RunConfigurationOptions() {
    var modeName by string(RattleRunMode.DEV_CHECK.name)
    var target by string("")
    var onlyFilter by string("")
    var extraArgs by string("")
    var workingDir by string("")
}

class RattleRunConfiguration(
    project: Project,
    factory: ConfigurationFactory,
    name: String,
) : RunConfigurationBase<RattleRunConfigurationOptions>(project, factory, name) {

    override fun getOptions(): RattleRunConfigurationOptions =
        super.getOptions() as RattleRunConfigurationOptions

    var mode: RattleRunMode
        get() = runCatching { RattleRunMode.valueOf(options.modeName ?: RattleRunMode.DEV_CHECK.name) }
            .getOrDefault(RattleRunMode.DEV_CHECK)
        set(value) {
            options.modeName = value.name
        }

    var target: String
        get() = options.target.orEmpty()
        set(value) {
            options.target = value
        }

    var onlyFilter: String
        get() = options.onlyFilter.orEmpty()
        set(value) {
            options.onlyFilter = value
        }

    var extraArgs: String
        get() = options.extraArgs.orEmpty()
        set(value) {
            options.extraArgs = value
        }

    var workingDir: String
        get() = options.workingDir.orEmpty()
        set(value) {
            options.workingDir = value
        }

    override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> =
        RattleRunSettingsEditor(project)

    override fun checkConfiguration() {
        if (target.isBlank()) {
            throw RuntimeConfigurationError("Specify a Bazel target (e.g. //tests/programs/cat) or AnTT file.")
        }
    }

    fun buildCommandLine(settings: RattleSettings = RattleSettings.getInstance()): GeneralCommandLine {
        val trimmedTarget = target.trim()
        val extra = if (extraArgs.isBlank()) emptyList() else ParametersListUtil.parse(extraArgs)

        val cmd = when (mode) {
            RattleRunMode.ANTT_CHECK -> {
                val antt = RattleToolchain.resolveAnTTExecutable(project, settings)
                    ?: throw ExecutionException("AnTT executable not found. Configure it in Settings | Languages & Frameworks | Rattle & AnTT.")
                GeneralCommandLine(antt, "check").apply {
                    addParameters(extra)
                    addParameter(trimmedTarget)
                }
            }
            RattleRunMode.DEV_CHECK -> {
                val bazel = resolveBazelOrThrow(settings)
                val devTarget = if (trimmedTarget.endsWith(".dev")) trimmedTarget else "$trimmedTarget.dev"
                GeneralCommandLine(bazel, "run", devTarget).apply {
                    val only = onlyFilter.trim()
                    if (only.isNotEmpty() || extra.isNotEmpty()) {
                        addParameter("--")
                        if (only.isNotEmpty()) {
                            addParameters("--only", only)
                        }
                        addParameters(extra)
                    }
                }
            }
            RattleRunMode.BUILD -> {
                val bazel = resolveBazelOrThrow(settings)
                GeneralCommandLine(bazel, "build").apply {
                    addParameters(extra)
                    addParameter(trimmedTarget)
                }
            }
            RattleRunMode.RUN -> {
                val bazel = resolveBazelOrThrow(settings)
                GeneralCommandLine(bazel, "run", trimmedTarget).apply {
                    if (extra.isNotEmpty()) {
                        addParameter("--")
                        addParameters(extra)
                    }
                }
            }
            RattleRunMode.TEST -> {
                val bazel = resolveBazelOrThrow(settings)
                GeneralCommandLine(bazel, "test").apply {
                    addParameters(extra)
                    addParameter(trimmedTarget)
                }
            }
        }

        val resolvedWorkDir = workingDir.takeIf { it.isNotBlank() }
            ?: RattleToolchain.resolveWorkspaceRoot(project, settings = settings)?.absolutePath
            ?: project.basePath
        if (resolvedWorkDir != null) {
            cmd.withWorkDirectory(resolvedWorkDir)
        }
        return cmd
    }

    private fun resolveBazelOrThrow(settings: RattleSettings): String =
        RattleToolchain.resolveBazelExecutable(settings)
            ?: throw ExecutionException("Bazel executable not found. Configure it in Settings | Languages & Frameworks | Rattle & AnTT.")

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState =
        object : CommandLineState(environment) {
            override fun startProcess(): ProcessHandler {
                val commandLine = buildCommandLine()
                val processHandler = ProcessHandlerFactory.getInstance().createColoredProcessHandler(commandLine)
                ProcessTerminatedListener.attach(processHandler)
                return processHandler
            }
        }
}

class RattleRunSettingsEditor(private val project: Project) : SettingsEditor<RattleRunConfiguration>() {
    private val modeCombo = ComboBox(RattleRunMode.entries.toTypedArray())
    private val targetField = JBTextField()
    private val onlyFilterField = JBTextField()
    private val extraArgsField = JBTextField()
    private val workDirField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.createSingleFolderDescriptor(),
        )
    }

    override fun resetEditorFrom(config: RattleRunConfiguration) {
        modeCombo.selectedItem = config.mode
        targetField.text = config.target
        onlyFilterField.text = config.onlyFilter
        extraArgsField.text = config.extraArgs
        workDirField.text = config.workingDir
    }

    override fun applyEditorTo(config: RattleRunConfiguration) {
        config.mode = (modeCombo.selectedItem as? RattleRunMode) ?: RattleRunMode.DEV_CHECK
        config.target = targetField.text.trim()
        config.onlyFilter = onlyFilterField.text.trim()
        config.extraArgs = extraArgsField.text.trim()
        config.workingDir = workDirField.text.trim()
    }

    override fun createEditor(): JComponent = panel {
        row(RattleBundle.message("run.editor.mode")) {
            cell(modeCombo).align(AlignX.FILL)
        }
        row(RattleBundle.message("run.editor.target")) {
            cell(targetField).align(AlignX.FILL)
        }
        row(RattleBundle.message("run.editor.onlyFilter")) {
            cell(onlyFilterField).align(AlignX.FILL)
        }
        row(RattleBundle.message("run.editor.extraArgs")) {
            cell(extraArgsField).align(AlignX.FILL)
        }
        row(RattleBundle.message("run.editor.workingDir")) {
            cell(workDirField).align(AlignX.FILL)
        }
    }
}
