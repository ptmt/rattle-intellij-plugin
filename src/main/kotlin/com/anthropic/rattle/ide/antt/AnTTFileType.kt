package com.anthropic.rattle.ide.antt

import com.anthropic.rattle.ide.RattleBundle
import com.anthropic.rattle.ide.RattleIcons
import com.intellij.openapi.fileTypes.LanguageFileType
import javax.swing.Icon

object AnTTFileType : LanguageFileType(AnTTLanguage) {
    override fun getName(): String = RattleBundle.message("filetype.antt.name")

    override fun getDescription(): String = RattleBundle.message("filetype.antt.description")

    override fun getDefaultExtension(): String = "antt"

    override fun getIcon(): Icon = RattleIcons.ANTT_FILE
}
