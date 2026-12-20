package com.anthropic.rattle.ide.rattle

import com.anthropic.rattle.ide.RattleBundle
import com.anthropic.rattle.ide.RattleIcons
import com.intellij.openapi.fileTypes.LanguageFileType
import javax.swing.Icon

object RattleFileType : LanguageFileType(RattleLanguage) {
    override fun getName(): String = RattleBundle.message("filetype.rattle.name")

    override fun getDescription(): String = RattleBundle.message("filetype.rattle.description")

    override fun getDefaultExtension(): String = "rt"

    override fun getIcon(): Icon = RattleIcons.RATTLE_FILE
}
