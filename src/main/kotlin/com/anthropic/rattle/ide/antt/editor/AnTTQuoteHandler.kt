package com.anthropic.rattle.ide.antt.editor

import com.anthropic.rattle.ide.antt.lexer.AnTTTokenTypes
import com.intellij.codeInsight.editorActions.SimpleTokenSetQuoteHandler

class AnTTQuoteHandler : SimpleTokenSetQuoteHandler(AnTTTokenTypes.STRING)
