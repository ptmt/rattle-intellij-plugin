package com.anthropic.rattle.ide.rattle.editor

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.intellij.codeInsight.editorActions.SimpleTokenSetQuoteHandler

class RattleQuoteHandler : SimpleTokenSetQuoteHandler(RattleTokenTypes.STRING)
