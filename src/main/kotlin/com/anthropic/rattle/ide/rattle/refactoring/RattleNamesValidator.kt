package com.anthropic.rattle.ide.rattle.refactoring

import com.anthropic.rattle.ide.rattle.lexer.RattleLexer
import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.intellij.lang.refactoring.NamesValidator
import com.intellij.openapi.project.Project

/** Tells Rename which new names Rattle accepts: one identifier that is not a keyword. */
class RattleNamesValidator : NamesValidator {
    override fun isKeyword(name: String, project: Project?): Boolean = name in RattleTokenTypes.KEYWORD_MAP

    override fun isIdentifier(name: String, project: Project?): Boolean {
        if (name.isEmpty()) return false
        val lexer = RattleLexer()
        lexer.start(name)
        return lexer.tokenType == RattleTokenTypes.IDENTIFIER && lexer.tokenEnd == name.length
    }
}
