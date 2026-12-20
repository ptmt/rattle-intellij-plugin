package com.anthropic.rattle.ide.rattle.editor

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.intellij.lang.BracePair
import com.intellij.lang.PairedBraceMatcher
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IElementType

class RattlePairedBraceMatcher : PairedBraceMatcher {
    override fun getPairs(): Array<BracePair> = PAIRS

    override fun isPairedBracesAllowedBeforeType(lbraceType: IElementType, contextType: IElementType?): Boolean = true

    override fun getCodeConstructStart(file: PsiFile, openingBraceOffset: Int): Int = openingBraceOffset

    companion object {
        private val PAIRS = arrayOf(
            BracePair(RattleTokenTypes.LBRACE, RattleTokenTypes.RBRACE, true),
            BracePair(RattleTokenTypes.LPAREN, RattleTokenTypes.RPAREN, false),
            BracePair(RattleTokenTypes.LBRACKET, RattleTokenTypes.RBRACKET, false),
        )
    }
}
