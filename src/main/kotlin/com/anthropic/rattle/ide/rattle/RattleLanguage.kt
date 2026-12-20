package com.anthropic.rattle.ide.rattle

import com.intellij.lang.Language

object RattleLanguage : Language("Rattle") {
    private fun readResolve(): Any = RattleLanguage

    override fun getDisplayName(): String = "Rattle"
}
