package com.anthropic.rattle.ide

import com.intellij.openapi.util.IconLoader
import javax.swing.Icon

object RattleIcons {
    @JvmField
    val RATTLE_FILE: Icon = IconLoader.getIcon("/icons/rattleFile.svg", RattleIcons::class.java)

    @JvmField
    val ANTT_FILE: Icon = IconLoader.getIcon("/icons/anttFile.svg", RattleIcons::class.java)

    @JvmField
    val TOOL: Icon = IconLoader.getIcon("/icons/rattleTool.svg", RattleIcons::class.java)
}
