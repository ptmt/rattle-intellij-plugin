package com.anthropic.rattle.ide.antt.highlight

import com.anthropic.rattle.ide.antt.psi.AnTTHoleExpr
import com.anthropic.rattle.ide.antt.psi.AnTTNamedElement
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.psi.PsiElement

class AnTTAnnotator : Annotator {
    override fun annotate(element: PsiElement, holder: AnnotationHolder) {
        when (element) {
            is AnTTNamedElement -> {
                element.nameIdentifier?.let { id ->
                    holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                        .range(id.textRange)
                        .textAttributes(AnTTHighlightKeys.DECL_NAME)
                        .create()
                }
            }
            is AnTTHoleExpr -> {
                holder.newAnnotation(HighlightSeverity.WEAK_WARNING, "Open AnTT proof hole: ${element.text}")
                    .range(element.textRange)
                    .textAttributes(AnTTHighlightKeys.HOLE)
                    .create()
            }
        }
    }
}
