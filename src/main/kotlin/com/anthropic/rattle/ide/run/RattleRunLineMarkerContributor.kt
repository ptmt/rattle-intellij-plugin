package com.anthropic.rattle.ide.run

import com.anthropic.rattle.ide.RattleBundle
import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.anthropic.rattle.ide.rattle.psi.RattleFnItem
import com.intellij.execution.lineMarker.ExecutorAction
import com.intellij.execution.lineMarker.RunLineMarkerContributor
import com.intellij.icons.AllIcons
import com.intellij.psi.PsiElement

class RattleRunLineMarkerContributor : RunLineMarkerContributor() {
    override fun getInfo(element: PsiElement): Info? {
        if (element.node.elementType != RattleTokenTypes.IDENTIFIER) return null
        val fn = element.parent as? RattleFnItem ?: return null
        if (fn.nameIdentifier != element) return null

        val isMain = fn.name == "main"
        val isTest = fn.isTest
        if (!isMain && !isTest) return null

        val icon = if (isTest) AllIcons.RunConfigurations.TestState.Run else AllIcons.RunConfigurations.TestState.Run
        val tooltip = if (isTest) RattleBundle.message("run.gutter.checkDev") else RattleBundle.message("run.gutter.runMain")
        return Info(icon, ExecutorAction.getActions(0)) { tooltip }
    }
}
