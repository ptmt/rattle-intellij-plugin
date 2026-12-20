package com.anthropic.rattle.ide.toolchain

import com.anthropic.rattle.ide.RattleBundle
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel

class RattleConfigurable : BoundConfigurable(RattleBundle.message("settings.rattle.displayName")) {
    override fun createPanel(): DialogPanel {
        val settings = RattleSettings.getInstance()
        return panel {
            group(RattleBundle.message("settings.rattle.group.toolchain")) {
                row(RattleBundle.message("settings.rattle.bazelPath")) {
                    textFieldWithBrowseButton(
                        FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor(),
                    )
                        .bindText(settings::bazelPath)
                        .align(AlignX.FILL)
                        .comment(RattleBundle.message("settings.rattle.bazelPath.comment"))
                }
                row(RattleBundle.message("settings.rattle.rattlePath")) {
                    textFieldWithBrowseButton(
                        FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor(),
                    )
                        .bindText(settings::rattlePath)
                        .align(AlignX.FILL)
                        .comment(RattleBundle.message("settings.rattle.rattlePath.comment"))
                }
                row(RattleBundle.message("settings.rattle.rattleFormatPath")) {
                    textFieldWithBrowseButton(
                        FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor(),
                    )
                        .bindText(settings::rattleFormatPath)
                        .align(AlignX.FILL)
                        .comment(RattleBundle.message("settings.rattle.rattleFormatPath.comment"))
                }
                row(RattleBundle.message("settings.rattle.anttPath")) {
                    textFieldWithBrowseButton(
                        FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor(),
                    )
                        .bindText(settings::anttPath)
                        .align(AlignX.FILL)
                        .comment(RattleBundle.message("settings.rattle.anttPath.comment"))
                }
                row(RattleBundle.message("settings.rattle.workspaceRoot")) {
                    textFieldWithBrowseButton(
                        FileChooserDescriptorFactory.createSingleFolderDescriptor(),
                    )
                        .bindText(settings::workspaceRoot)
                        .align(AlignX.FILL)
                        .comment(RattleBundle.message("settings.rattle.workspaceRoot.comment"))
                }
            }
            group(RattleBundle.message("settings.rattle.group.lsp")) {
                row {
                    checkBox(RattleBundle.message("settings.rattle.enableAnTTLsp"))
                        .bindSelected(settings::enableAnTTLsp)
                }
            }
        }
    }

    override fun apply() {
        super.apply()
        restartAnTTLspServers()
    }

    private fun restartAnTTLspServers() {
        // Use reflection so the core plugin has no hard runtime dependency on LSP classes.
        try {
            val helper = Class.forName("com.anthropic.rattle.ide.lsp.AnTTLspRestarter")
            val method = helper.getMethod("restartAll", Array<com.intellij.openapi.project.Project>::class.java)
            method.invoke(null, ProjectManager.getInstance().openProjects)
        } catch (_: Throwable) {
            // LSP module is optional and may not be present in Community editions.
        }
    }
}
