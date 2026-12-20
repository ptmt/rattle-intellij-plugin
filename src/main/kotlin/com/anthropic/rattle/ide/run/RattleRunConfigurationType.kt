package com.anthropic.rattle.ide.run

import com.anthropic.rattle.ide.RattleBundle
import com.anthropic.rattle.ide.RattleIcons
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationTypeBase
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.openapi.project.Project

enum class RattleRunMode(val bundleKey: String) {
    DEV_CHECK("run.mode.dev"),
    BUILD("run.mode.build"),
    RUN("run.mode.run"),
    TEST("run.mode.test"),
    ANTT_CHECK("run.mode.anttCheck"),
    ;

    fun displayName(): String = RattleBundle.message(bundleKey)

    override fun toString(): String = displayName()
}

class RattleRunConfigurationType : ConfigurationTypeBase(
    ID,
    RattleBundle.message("run.config.name"),
    RattleBundle.message("run.config.description"),
    RattleIcons.TOOL,
) {
    init {
        addFactory(RattleRunConfigurationFactory(this))
    }

    companion object {
        const val ID = "RattleRunConfiguration"
    }
}

class RattleRunConfigurationFactory(type: RattleRunConfigurationType) : ConfigurationFactory(type) {
    override fun getId(): String = RattleRunConfigurationType.ID

    override fun createTemplateConfiguration(project: Project): RunConfiguration =
        RattleRunConfiguration(project, this, RattleBundle.message("run.config.name"))

    override fun getOptionsClass(): Class<out RattleRunConfigurationOptions> =
        RattleRunConfigurationOptions::class.java
}
