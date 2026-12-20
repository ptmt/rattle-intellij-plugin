package com.anthropic.rattle.ide.rattle.psi

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.intellij.lang.ASTNode
import com.intellij.openapi.util.TextRange
import com.intellij.psi.LiteralTextEscaper
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiLanguageInjectionHost
import com.intellij.psi.util.PsiTreeUtil

/**
 * A clause between a signature and a body: `requires { }`, `ensures* name { }`, `always io { }`,
 * `panics_only_if { }`, `total_if { }`, `spec { }`, `canceled { }`, the ghost parameter `ghost name: { type }`,
 * and `for "target" { }` of an `asm fn`.
 */
class RattleContractClause(node: ASTNode) : RattleElementImpl(node) {
    /** The first word: `requires`, `ensures`, `always`, ..., `ghost`, `for`. */
    val kindElement: PsiElement get() = firstChild

    val clauseKind: String get() = kindElement.text

    /** True for `requires*` and `ensures*`. */
    val isStarred: Boolean get() = hasToken(RattleTokenTypes.STAR)

    /** True for `ghost name: { type }`, a parameter that exists only in the proof. */
    val isGhostParam: Boolean get() = kindElement.node.elementType == RattleTokenTypes.KW_GHOST

    /** `name` of `ensures name { }`, of `always io { }` and of `ghost name: { }`; null when the clause has none. */
    val labelIdentifier: PsiElement? get() {
        var child = kindElement.nextSibling
        while (child != null) {
            if (child.node.elementType == RattleTokenTypes.IDENTIFIER) return child
            child = child.nextSibling
        }
        return null
    }

    /** `"x86-64-v3"` of `for "x86-64-v3" { }`, with its quotes. */
    val targetElement: PsiElement? get() = token(RattleTokenTypes.STRING)

    val contractBody: RattleContractBody? get() = childOfType()
}

/** `{ term }`: AnTT text in braces. The AnTT language is injected into it. */
class RattleContractBody(node: ASTNode) : RattleElementImpl(node), PsiLanguageInjectionHost {
    override fun isValidHost(): Boolean = textLength >= 2 && text.startsWith("{") && text.endsWith("}")

    override fun updateText(text: String): PsiLanguageInjectionHost {
        val replacement = RattlePsiFactory(project).createContractBody(text)
        return if (replacement != null) replace(replacement) as PsiLanguageInjectionHost else this
    }

    override fun createLiteralTextEscaper(): LiteralTextEscaper<out PsiLanguageInjectionHost> =
        LiteralTextEscaper.createSimple(this)

    /** The range of the text between the braces. */
    fun innerRange(): TextRange =
        if (textLength >= 2) TextRange(1, textLength - 1) else TextRange(0, textLength)

    /** The function, closure, block, field, ghost item or `prove!` that the term belongs to. */
    val owner: PsiElement? get() = PsiTreeUtil.skipParentsOfType(this, RattleContractClause::class.java)
}
