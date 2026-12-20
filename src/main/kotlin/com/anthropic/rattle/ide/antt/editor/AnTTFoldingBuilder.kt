package com.anthropic.rattle.ide.antt.editor

import com.anthropic.rattle.ide.antt.lexer.AnTTTokenTypes
import com.anthropic.rattle.ide.antt.psi.AnTTBlock
import com.intellij.lang.ASTNode
import com.intellij.lang.folding.FoldingBuilderEx
import com.intellij.lang.folding.FoldingDescriptor
import com.intellij.openapi.editor.Document
import com.intellij.openapi.project.DumbAware
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil

class AnTTFoldingBuilder : FoldingBuilderEx(), DumbAware {
    override fun buildFoldRegions(root: PsiElement, document: Document, quick: Boolean): Array<FoldingDescriptor> {
        val descriptors = mutableListOf<FoldingDescriptor>()

        for (block in PsiTreeUtil.findChildrenOfType(root, AnTTBlock::class.java)) {
            if (isMultiLine(block, document)) {
                descriptors += FoldingDescriptor(block.node, block.textRange)
            }
        }
        for (comment in PsiTreeUtil.findChildrenOfType(root, PsiComment::class.java)) {
            if (comment.node.elementType == AnTTTokenTypes.BLOCK_COMMENT && isMultiLine(comment, document)) {
                descriptors += FoldingDescriptor(comment.node, comment.textRange)
            }
        }

        return descriptors.toTypedArray()
    }

    override fun getPlaceholderText(node: ASTNode): String = when {
        node.elementType == AnTTTokenTypes.BLOCK_COMMENT -> "{- ... -}"
        node.text.startsWith("[") -> "[ ... ]"
        else -> "{ ... }"
    }

    override fun isCollapsedByDefault(node: ASTNode): Boolean = false

    private fun isMultiLine(element: PsiElement, document: Document): Boolean {
        val range = element.textRange
        if (range.length < 2) return false
        return document.getLineNumber(range.startOffset) < document.getLineNumber(range.endOffset)
    }
}
