package com.anthropic.rattle.ide.rattle.highlight

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.anthropic.rattle.ide.rattle.psi.*
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.psi.PsiElement

class RattleAnnotator : Annotator {
    override fun annotate(element: PsiElement, holder: AnnotationHolder) {
        when (element) {
            is RattleAttribute -> {
                holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                    .range(element.textRange)
                    .textAttributes(RattleHighlightKeys.ATTRIBUTE)
                    .create()
            }
            is RattleFnItem -> {
                element.nameIdentifier?.let { id ->
                    holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                        .range(id.textRange)
                        .textAttributes(RattleHighlightKeys.FUNCTION_DECL)
                        .create()
                }
            }
            is RattleStructItem, is RattleEnumItem, is RattleTraitItem, is RattleTypeAliasItem -> {
                (element as RattleNamedElement).nameIdentifier?.let { id ->
                    holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                        .range(id.textRange)
                        .textAttributes(RattleHighlightKeys.TYPE)
                        .create()
                }
            }
            is RattleContractClause -> {
                val first = element.kindElement
                // `always`, `panics_only_if`, `total_if` and `spec` are identifiers to the lexer
                if (first.node.elementType == RattleTokenTypes.IDENTIFIER) {
                    holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                        .range(first.textRange)
                        .textAttributes(RattleHighlightKeys.CONTRACT_KEYWORD)
                        .create()
                }
                element.labelIdentifier?.let { label ->
                    holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                        .range(label.textRange)
                        .textAttributes(RattleHighlightKeys.LIFETIME)
                        .create()
                }
            }
            is RattleMacroCall -> {
                val path = element.path
                val bang = element.token(RattleTokenTypes.BANG)
                if (path != null && bang != null) {
                    val key = if (element.isProve) RattleHighlightKeys.CONTRACT_KEYWORD else RattleHighlightKeys.MACRO
                    holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                        .range(path.textRange.union(bang.textRange))
                        .textAttributes(key)
                        .create()
                }
            }
            is RattleMacroDef -> {
                element.nameIdentifier?.let { id ->
                    holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                        .range(id.textRange)
                        .textAttributes(RattleHighlightKeys.MACRO)
                        .create()
                }
            }
            is RattlePath -> {
                // the name of a macro and of an attribute has its own colour
                if (element.parent is RattleMacroCall || element.parent is RattleAttribute) return
                val id = element.referenceNameElement ?: return
                if (id.node.elementType != RattleTokenTypes.IDENTIFIER) return
                val text = id.text
                val key = when {
                    text in RattleTokenTypes.PRIMITIVE_TYPES -> RattleHighlightKeys.PRIMITIVE_TYPE
                    text.isNotEmpty() && text[0].isUpperCase() -> RattleHighlightKeys.TYPE
                    else -> null
                }
                if (key != null) {
                    holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                        .range(id.textRange)
                        .textAttributes(key)
                        .create()
                }
            }
        }
    }
}
