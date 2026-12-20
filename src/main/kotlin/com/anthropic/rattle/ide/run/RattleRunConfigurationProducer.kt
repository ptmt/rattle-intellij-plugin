package com.anthropic.rattle.ide.run

import com.anthropic.rattle.ide.antt.psi.AnTTFile
import com.anthropic.rattle.ide.rattle.psi.RattleFile
import com.anthropic.rattle.ide.rattle.psi.RattleFnItem
import com.anthropic.rattle.ide.toolchain.RattleToolchain
import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.actions.LazyRunConfigurationProducer
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.openapi.util.Ref
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import java.io.File

class RattleRunConfigurationProducer : LazyRunConfigurationProducer<RattleRunConfiguration>() {
    override fun getConfigurationFactory(): ConfigurationFactory =
        ConfigurationTypeUtil.findConfigurationType(RattleRunConfigurationType::class.java)
            .configurationFactories
            .first()

    override fun setupConfigurationFromContext(
        configuration: RattleRunConfiguration,
        context: ConfigurationContext,
        sourceElement: Ref<PsiElement>,
    ): Boolean {
        val element = sourceElement.get() ?: return false
        val psiFile = element.containingFile ?: return false
        val vf = psiFile.virtualFile ?: return false
        val ioFile = File(vf.path)

        return when (psiFile) {
            is AnTTFile -> {
                configuration.name = "AnTT check ${vf.name}"
                configuration.mode = RattleRunMode.ANTT_CHECK
                configuration.target = ioFile.absolutePath
                configuration.workingDir = RattleToolchain.resolveWorkspaceRoot(context.project, ioFile)?.absolutePath
                    ?: ioFile.parent.orEmpty()
                true
            }
            is RattleFile -> {
                val fn = PsiTreeUtil.getParentOfType(element, RattleFnItem::class.java, false)
                val workspaceHint = RattleToolchain.resolveWorkspaceRoot(context.project, ioFile)
                val resolved = RattleBazelTargetResolver.resolveForFile(ioFile, workspaceHint) ?: return false

                when {
                    fn != null && fn.isTest -> {
                        configuration.name = "Rattle test ${fn.name ?: resolved.label}"
                        configuration.mode = RattleRunMode.TEST
                        configuration.target = resolved.label
                    }
                    fn != null && fn.name == "main" -> {
                        configuration.name = "Rattle run ${resolved.label}"
                        configuration.mode = RattleRunMode.RUN
                        configuration.target = resolved.label
                    }
                    else -> {
                        configuration.name = "Rattle check ${resolved.label}.dev"
                        configuration.mode = RattleRunMode.DEV_CHECK
                        configuration.target = resolved.label
                        configuration.onlyFilter = fn?.name.orEmpty()
                    }
                }
                configuration.workingDir = resolved.workspaceRoot.absolutePath
                true
            }
            else -> false
        }
    }

    override fun isConfigurationFromContext(
        configuration: RattleRunConfiguration,
        context: ConfigurationContext,
    ): Boolean {
        val element = context.psiLocation ?: return false
        val psiFile = element.containingFile ?: return false
        val vf = psiFile.virtualFile ?: return false
        val ioFile = File(vf.path)

        return when (psiFile) {
            is AnTTFile -> configuration.mode == RattleRunMode.ANTT_CHECK && configuration.target == ioFile.absolutePath
            is RattleFile -> {
                val resolved = RattleBazelTargetResolver.resolveForFile(
                    ioFile,
                    RattleToolchain.resolveWorkspaceRoot(context.project, ioFile),
                ) ?: return false
                configuration.target == resolved.label
            }
            else -> false
        }
    }
}
