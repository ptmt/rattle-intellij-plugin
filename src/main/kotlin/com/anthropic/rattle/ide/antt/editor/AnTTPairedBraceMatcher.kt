package com.anthropic.rattle.ide.antt.editor

import com.anthropic.rattle.ide.antt.lexer.AnTTTokenTypes
import com.intellij.lang.BracePair
import com.intellij.lang.PairedBraceMatcher
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IElementType

class AnTTPairedBraceMatcher : PairedBraceMatcher {
    override fun getPairs(): Array<BracePair> = PAIRS

    override fun isPairedBracesAllowedBeforeType(lbraceType: IElementType, contextType: IElementType?): Boolean = true

    override fun getCodeConstructStart(file: PsiFile, openingBraceOffset: Int): Int = openingBraceOffset

    companion object {
        private val PAIRS = arrayOf(
            BracePair(AnTTTokenTypes.LBRACE, AnTTTokenTypes.RBRACE, true),
            BracePair(AnTTTokenTypes.LDOUBLE_BRACE, AnTTTokenTypes.RDOUBLE_BRACE, false),
            BracePair(AnTTTokenTypes.HOLE_OPEN, AnTTTokenTypes.HOLE_CLOSE, false),
            BracePair(AnTTTokenTypes.LPAREN, AnTTTokenTypes.RPAREN, false),
            BracePair(AnTTTokenTypes.LBRACKET, AnTTTokenTypes.RBRACKET, false),
        )
    }
}
