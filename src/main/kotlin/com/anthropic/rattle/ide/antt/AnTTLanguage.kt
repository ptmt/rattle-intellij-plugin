package com.anthropic.rattle.ide.antt

import com.intellij.lang.Language

object AnTTLanguage : Language("AnTT") {
    private fun readResolve(): Any = AnTTLanguage

    override fun getDisplayName(): String = "AnTT"
}
