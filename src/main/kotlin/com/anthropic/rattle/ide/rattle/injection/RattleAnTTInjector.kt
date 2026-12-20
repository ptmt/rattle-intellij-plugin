package com.anthropic.rattle.ide.rattle.injection

import com.anthropic.rattle.ide.antt.AnTTLanguage
import com.anthropic.rattle.ide.rattle.psi.RattleContractBody
import com.intellij.lang.injection.MultiHostInjector
import com.intellij.lang.injection.MultiHostRegistrar
import com.intellij.psi.PsiElement

class RattleAnTTInjector : MultiHostInjector {
    override fun getLanguagesToInject(registrar: MultiHostRegistrar, context: PsiElement) {
        if (context !is RattleContractBody || !context.isValidHost) return
        val inner = context.innerRange()
        if (inner.length == 0) return

        registrar.startInjecting(AnTTLanguage)
            .addPlace(null, null, context, inner)
            .doneInjecting()
    }

    override fun elementsToInjectIn(): List<Class<out PsiElement>> =
        listOf(RattleContractBody::class.java)
}
