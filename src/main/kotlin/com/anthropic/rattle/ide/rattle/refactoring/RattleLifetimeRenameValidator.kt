package com.anthropic.rattle.ide.rattle.refactoring

import com.anthropic.rattle.ide.rattle.lexer.RattleLexer
import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.anthropic.rattle.ide.rattle.psi.RattleLabelDecl
import com.anthropic.rattle.ide.rattle.psi.RattleLifetimeParam
import com.intellij.patterns.ElementPattern
import com.intellij.patterns.PlatformPatterns
import com.intellij.patterns.StandardPatterns
import com.intellij.psi.PsiElement
import com.intellij.refactoring.rename.RenameInputValidator
import com.intellij.util.ProcessingContext

/** The new name of a lifetime or a label starts with a quote: `'a`, `'outer`. */
class RattleLifetimeRenameValidator : RenameInputValidator {
    override fun getPattern(): ElementPattern<out PsiElement> = StandardPatterns.or(
        PlatformPatterns.psiElement(RattleLifetimeParam::class.java),
        PlatformPatterns.psiElement(RattleLabelDecl::class.java),
    )

    override fun isInputValid(newName: String, element: PsiElement, context: ProcessingContext): Boolean {
        if (newName == "'static" || newName == "'_") return false
        val lexer = RattleLexer()
        lexer.start(newName)
        return lexer.tokenType == RattleTokenTypes.LIFETIME && lexer.tokenEnd == newName.length
    }
}
