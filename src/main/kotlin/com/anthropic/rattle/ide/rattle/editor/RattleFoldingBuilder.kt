package com.anthropic.rattle.ide.rattle.editor

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.anthropic.rattle.ide.rattle.psi.*
import com.intellij.lang.ASTNode
import com.intellij.lang.folding.FoldingBuilderEx
import com.intellij.lang.folding.FoldingDescriptor
import com.intellij.openapi.editor.Document
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil

class RattleFoldingBuilder : FoldingBuilderEx(), DumbAware {
    override fun buildFoldRegions(root: PsiElement, document: Document, quick: Boolean): Array<FoldingDescriptor> {
        val descriptors = mutableListOf<FoldingDescriptor>()

        // the braces of blocks, of the items of a module or an `impl`, of the fields of a type, of the arms of a
        // `match`, of the groups of a `use`, and of the arguments or rules of a macro
        PsiTreeUtil.processElements(root) { element ->
            when (element) {
                is RattleBlock, is RattleItemList, is RattleBlockFields, is RattleEnumBody, is RattleMatchArmList,
                is RattleUseGroup -> if (isMultiLine(element, document)) {
                    descriptors += FoldingDescriptor(element.node, element.textRange)
                }
                is RattleTokenTree -> if (element.parent !is RattleTokenTree && isMultiLine(element, document)) {
                    descriptors += FoldingDescriptor(element.node, element.textRange)
                }
                is RattleStructLiteral, is RattlePatStruct -> {
                    val open = element.node.findChildByType(RattleTokenTypes.LBRACE)
                    if (open != null) {
                        val range = TextRange(open.startOffset, element.textRange.endOffset)
                        if (document.getLineNumber(range.startOffset) < document.getLineNumber(range.endOffset)) {
                            descriptors += FoldingDescriptor(element.node, range)
                        }
                    }
                }
            }
            true
        }
        for (contract in PsiTreeUtil.findChildrenOfType(root, RattleContractBody::class.java)) {
            if (isMultiLine(contract, document)) {
                descriptors += FoldingDescriptor(contract.node, contract.textRange)
            }
        }
        for (comment in PsiTreeUtil.findChildrenOfType(root, PsiComment::class.java)) {
            if (comment.node.elementType == RattleTokenTypes.BLOCK_COMMENT && isMultiLine(comment, document)) {
                descriptors += FoldingDescriptor(comment.node, comment.textRange)
            }
        }

        return descriptors.toTypedArray()
    }

    override fun getPlaceholderText(node: ASTNode): String = when (node.elementType) {
        RattleTokenTypes.BLOCK_COMMENT -> "/* ... */"
        else -> "{ ... }"
    }

    override fun isCollapsedByDefault(node: ASTNode): Boolean = false

    private fun isMultiLine(element: PsiElement, document: Document): Boolean {
        val range = element.textRange
        if (range.length < 2) return false
        return document.getLineNumber(range.startOffset) < document.getLineNumber(range.endOffset)
    }
}
