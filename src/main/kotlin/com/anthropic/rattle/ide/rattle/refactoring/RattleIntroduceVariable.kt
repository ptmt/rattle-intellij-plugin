package com.anthropic.rattle.ide.rattle.refactoring

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.rattle.resolve.RattleScopes
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.TokenType
import com.intellij.psi.util.PsiTreeUtil

/** Result of introducing a local `let` binding, used to drive in-place rename and tests. */
data class IntroduceVariableResult(
    val binding: RattlePatBinding,
    val references: List<RattleExpr>,
)

/**
 * Core engine for Introduce Variable (`let name = expr;`).
 *
 * Works both on a selection and at the caret, finds duplicate structurally-equivalent occurrences in the
 * enclosing block while respecting variable shadowing, and wraps single-expression closure/match-arm bodies
 * in a block when needed.
 */
object RattleIntroduceVariable {

    /**
     * Candidate expressions for Introduce Variable:
     * - If the editor has a selection, returns the single expression matching the trimmed selection (or empty).
     * - Otherwise returns all valid enclosing expressions at the caret, innermost first.
     */
    fun findCandidateExpressions(file: RattleFile, editor: Editor): List<RattleExpr> {
        val selection = editor.selectionModel
        if (selection.hasSelection()) {
            val expr = findExpressionInRange(file, selection.selectionStart, selection.selectionEnd)
            return listOfNotNull(expr?.takeIf(::isExtractableExpr))
        }
        return findExpressionsAtOffset(file, editor.caretModel.offset)
    }

    /** Finds an exact expression covering `[startOffset, endOffset]` after trimming surrounding trivia. */
    fun findExpressionInRange(file: RattleFile, startOffset: Int, endOffset: Int): RattleExpr? {
        val text = file.text
        var start = startOffset.coerceIn(0, text.length)
        var end = endOffset.coerceIn(start, text.length)
        while (start < end && text[start].isWhitespace()) start++
        while (end > start && text[end - 1].isWhitespace()) end--
        if (start >= end) return null

        val firstLeaf = file.findElementAt(start) ?: return null
        val lastLeaf = file.findElementAt(end - 1) ?: return null
        var candidate: PsiElement? = PsiTreeUtil.findCommonParent(firstLeaf, lastLeaf)
        while (candidate != null && candidate !is RattleFile) {
            if (candidate is RattleExpr && candidate.textRange == TextRange(start, end)) {
                return candidate
            }
            if (candidate.textRange.startOffset < start || candidate.textRange.endOffset > end) break
            candidate = candidate.parent
        }
        return null
    }

    /** Enclosing extractable expressions at [offset], innermost first. */
    fun findExpressionsAtOffset(file: RattleFile, offset: Int): List<RattleExpr> {
        val textLength = file.textLength
        if (textLength == 0) return emptyList()
        val leaf = (file.findElementAt(offset.coerceIn(0, textLength - 1))
            ?.takeUnless { it is PsiWhiteSpace }
            ?: if (offset > 0) file.findElementAt((offset - 1).coerceIn(0, textLength - 1)) else null)
            ?: return emptyList()

        val result = ArrayList<RattleExpr>()
        var current: PsiElement? = leaf
        while (current != null && current !is RattleFile) {
            if (current is RattleFnItem || current is RattleStructItem || current is RattleEnumItem ||
                current is RattleTraitItem || current is RattleImplItem || current is RattleContractBody
            ) {
                break
            }
            if (current is RattleExpr && isExtractableExpr(current)) {
                result += current
            }
            current = current.parent
        }
        return result
    }

    /** Whether [expr] can validly be extracted into a `let` variable. */
    fun isExtractableExpr(expr: RattleExpr): Boolean {
        if (PsiTreeUtil.findChildOfType(expr, PsiErrorElement::class.java) != null) return false
        if (expr is RattleLetExpr || expr is RattleUnderscoreExpr ||
            expr is RattleReturnExpr || expr is RattleBreakExpr || expr is RattleContinueExpr
        ) {
            return false
        }
        if (expr is RattleBinaryExpr && (expr.isAssignment || expr.isCompoundAssignment)) return false

        val parent = expr.parent
        if (parent is RattleBinaryExpr && (parent.isAssignment || parent.isCompoundAssignment) && parent.left === expr) {
            return false
        }
        if (parent is RattleCallExpr && parent.callee === expr && expr is RattlePathExpr) {
            return false
        }
        if (parent is RattleConstArg) return false

        if (expr is RattlePathExpr) {
            val target = expr.path?.reference?.resolve()
            if (target is RattleModItem || target is RattleEnumItem || target is RattleTraitItem) return false
            if (target is RattleStructItem && !target.isUnit) return false
        }

        return findInsertionContainer(expr) != null
    }

    /**
     * Finds structurally equivalent occurrences of [target] in its enclosing block (or single-expression
     * closure/match arm), respecting lexical bindings so shadowed names are never conflated.
     */
    fun findOccurrences(target: RattleExpr): List<RattleExpr> {
        val container = findInsertionContainer(target) ?: return listOf(target)
        val targetTokens = significantTokens(target)
        if (targetTokens.isEmpty()) return listOf(target)
        val targetRefs = resolvedLocalTargets(target)

        // Ensure we don't hoist above any local declaration referenced by `target`
        val minOffset = targetRefs.values.filterNotNull()
            .filter { PsiTreeUtil.isAncestor(container, it, false) }
            .maxOfOrNull { it.textRange.endOffset } ?: container.textRange.startOffset

        val found = ArrayList<RattleExpr>()
        fun walk(element: PsiElement) {
            if (element !== target && (element is RattleItem || element is RattleClosureExpr ||
                    element is RattleLoopExpr || element is RattleWhileExpr || element is RattleForExpr)
            ) {
                return
            }
            if (element is RattleExpr && element.javaClass == target.javaClass &&
                element.textRange.startOffset >= minOffset &&
                !PsiTreeUtil.isAncestor(target, element, true) &&
                !PsiTreeUtil.isAncestor(element, target, true) &&
                isExtractableExpr(element) &&
                significantTokens(element) == targetTokens &&
                resolvedLocalTargets(element) == targetRefs
            ) {
                found += element
                return
            }
            var child = element.firstChild
            while (child != null) {
                walk(child)
                child = child.nextSibling
            }
        }
        walk(container)
        if (target !in found) found += target
        found.sortBy { it.textRange.startOffset }
        return found
    }

    /** Suggests variable names for [target], avoiding collisions with locals visible at the insertion point. */
    fun suggestNames(target: RattleExpr, occurrences: List<RattleExpr> = listOf(target)): List<String> {
        val anchor = findAnchorStatement(occurrences) ?: target
        return RattleRefactoringUtils.suggestVariableNames(target, anchor)
    }

    /** Performs Introduce Variable in a write command and returns the created binding and replacement references. */
    fun introduce(
        project: Project,
        target: RattleExpr,
        occurrences: List<RattleExpr> = listOf(target),
        name: String? = null,
        mutable: Boolean? = null,
    ): IntroduceVariableResult? {
        val sorted = occurrences.distinct().sortedBy { it.textRange.startOffset }
        if (sorted.isEmpty()) return null
        val chosenName = name?.takeIf { RattleRefactoringUtils.isValidIdentifier(it) }
            ?: suggestNames(target, sorted).first()
        val isMut = mutable ?: sorted.any { expr ->
            val parent = expr.parent
            parent is RattleBorrowExpr && parent.isMut
        }

        var result: IntroduceVariableResult? = null
        WriteCommandAction.writeCommandAction(project, target.containingFile)
            .withName("Introduce Variable")
            .run<RuntimeException> {
                result = performIntroduce(project, target, sorted, chosenName, isMut)
            }
        return result
    }

    internal fun performIntroduce(
        project: Project,
        target: RattleExpr,
        sortedOccurrences: List<RattleExpr>,
        name: String,
        mutable: Boolean,
    ): IntroduceVariableResult? {
        val factory = RattlePsiFactory(project)
        val rawExprText = unwrapParens(target).text

        // Case 1: Single-expression closure body or match arm (no enclosing block inside it)
        val wrapperTarget = findSingleExprWrapper(sortedOccurrences)
        if (wrapperTarget != null) {
            return introduceWithBlockWrapper(factory, wrapperTarget, rawExprText, sortedOccurrences, name, mutable)
        }

        // Case 2: Standard insertion inside the common enclosing RattleBlock
        val anchorStmt = findAnchorStatement(sortedOccurrences) ?: return null
        val block = anchorStmt.parent as? RattleBlock ?: return null

        // Subcase 2a: Target is the entire expression of a semicolon-terminated statement `foo();`
        if (sortedOccurrences.size == 1 && anchorStmt is RattleExprStmt && anchorStmt.expr === sortedOccurrences[0] && anchorStmt.hasSemicolon) {
            val letStmt = factory.createLetStmt(name, rawExprText, mutable) ?: return null
            val replaced = anchorStmt.replace(letStmt) as? RattleLetStmt ?: return null
            val binding = replaced.bindings.firstOrNull() ?: return null
            return IntroduceVariableResult(binding, emptyList())
        }

        val indent = RattleRefactoringUtils.lineIndentOf(anchorStmt)
        val letStmt = factory.createLetStmt(name, rawExprText, mutable) ?: return null

        // Replace occurrences in reverse offset order before inserting so offsets/elements stay valid
        val replacements = ArrayList<RattleExpr>(sortedOccurrences.size)
        for (occurrence in sortedOccurrences.asReversed()) {
            val toReplace = if (occurrence.parent is RattleParenExpr && isSimpleNameSafe(occurrence.parent as RattleParenExpr)) {
                occurrence.parent as RattleExpr
            } else {
                occurrence
            }
            val refExpr = factory.createExpr(name) ?: continue
            val replaced = toReplace.replace(refExpr) as? RattleExpr ?: continue
            replacements += replaced
        }
        replacements.reverse()

        // Re-locate anchorStmt if the occurrence itself was anchorStmt's child (anchorStmt is still valid unless replaced)
        val inserted = block.addBefore(letStmt, anchorStmt) as? RattleLetStmt ?: return null
        block.addAfter(factory.createWhiteSpace("\n$indent"), inserted)

        val binding = inserted.bindings.firstOrNull() ?: return null
        return IntroduceVariableResult(binding, replacements)
    }

    private fun introduceWithBlockWrapper(
        factory: RattlePsiFactory,
        wrapperExpr: RattleExpr,
        rawExprText: String,
        sortedOccurrences: List<RattleExpr>,
        name: String,
        mutable: Boolean,
    ): IntroduceVariableResult? {
        val baseIndent = RattleRefactoringUtils.lineIndentOf(wrapperExpr)
        val bodyIndent = "$baseIndent    "
        val wrapperStart = wrapperExpr.textRange.startOffset
        val builder = StringBuilder(wrapperExpr.text)
        for (occ in sortedOccurrences.asReversed()) {
            val relStart = occ.textRange.startOffset - wrapperStart
            val relEnd = occ.textRange.endOffset - wrapperStart
            if (relStart >= 0 && relEnd <= builder.length) {
                builder.replace(relStart, relEnd, name)
            }
        }
        val mutPart = if (mutable) "mut " else ""
        val blockText = "{\n${bodyIndent}let $mutPart$name = $rawExprText;\n$bodyIndent$builder\n$baseIndent}"
        val newBlockExpr = factory.createBlockExpr(blockText) ?: return null
        val replaced = wrapperExpr.replace(newBlockExpr) as? RattleBlockExpr ?: return null
        val block = replaced.block ?: return null
        val letStmt = block.statements.firstOrNull() as? RattleLetStmt ?: return null
        val binding = letStmt.bindings.firstOrNull() ?: return null
        val refs = PsiTreeUtil.findChildrenOfType(block, RattlePathExpr::class.java)
            .filter { it.textRange.startOffset >= letStmt.textRange.endOffset && it.path?.referenceName == name }
        return IntroduceVariableResult(binding, refs)
    }

    private fun unwrapParens(expr: RattleExpr): RattleExpr {
        var current = expr
        while (current is RattleParenExpr) {
            current = current.expr ?: break
        }
        return current
    }

    private fun isSimpleNameSafe(paren: RattleParenExpr): Boolean = paren.parent !is RattleFieldExpr

    /**
     * Finds the innermost enclosing container where a `let` can live: either a [RattleBlock],
     * or a single-expression [RattleClosureExpr] body / [RattleMatchArm] expr that we can wrap in `{ ... }`.
     */
    private fun findInsertionContainer(expr: PsiElement): PsiElement? {
        var current: PsiElement? = expr.parent
        while (current != null && current !is RattleFile) {
            when (current) {
                is RattleBlock -> return current
                is RattleClosureExpr -> if (current.body !is RattleBlockExpr) return current.body
                is RattleMatchArm -> if (current.expr !is RattleBlockExpr) return current.expr
                is RattleItem -> return null
            }
            current = current.parent
        }
        return null
    }

    /** If occurrences live in a single-expression closure body or match arm (no enclosing block inside it), returns that body expr. */
    private fun findSingleExprWrapper(occurrences: List<RattleExpr>): RattleExpr? {
        val common = commonParentOf(occurrences) ?: return null
        var current: PsiElement? = common
        while (current != null && current !is RattleFile) {
            when (current) {
                is RattleBlock -> return null
                is RattleClosureExpr -> return current.body?.takeUnless { it is RattleBlockExpr }
                is RattleMatchArm -> return current.expr?.takeUnless { it is RattleBlockExpr }
                is RattleItem -> return null
            }
            current = current.parent
        }
        return null
    }

    /** The direct statement of the common enclosing [RattleBlock] that contains the earliest occurrence. */
    private fun findAnchorStatement(occurrences: List<RattleExpr>): RattleStmt? {
        val common = commonParentOf(occurrences) ?: return null
        val block = PsiTreeUtil.getParentOfType(common, RattleBlock::class.java, false) ?: return null
        val first = occurrences.minByOrNull { it.textRange.startOffset } ?: return null
        var current: PsiElement? = first
        while (current != null && current.parent !== block) {
            current = current.parent
        }
        return current as? RattleStmt
    }

    private fun commonParentOf(elements: List<PsiElement>): PsiElement? {
        if (elements.isEmpty()) return null
        var common: PsiElement = elements[0]
        for (i in 1 until elements.size) {
            common = PsiTreeUtil.findCommonParent(common, elements[i]) ?: return null
        }
        return common
    }

    private fun significantTokens(element: PsiElement): List<Pair<com.intellij.psi.tree.IElementType, String>> {
        val tokens = ArrayList<Pair<com.intellij.psi.tree.IElementType, String>>()
        fun collect(node: com.intellij.lang.ASTNode) {
            val child = node.firstChildNode
            if (child == null) {
                val type = node.elementType
                if (type != TokenType.WHITE_SPACE && type !in RattleTokenTypes.COMMENTS) {
                    tokens += type to node.text
                }
                return
            }
            var cur: com.intellij.lang.ASTNode? = child
            while (cur != null) {
                collect(cur)
                cur = cur.treeNext
            }
        }
        collect(element.node)
        return tokens
    }

    /** Maps each plain local identifier inside [expr] (by occurrence index) to its resolved local declaration. */
    private fun resolvedLocalTargets(expr: RattleExpr): Map<Int, PsiElement?> {
        val result = LinkedHashMap<Int, PsiElement?>()
        var idx = 0
        for (path in PsiTreeUtil.findChildrenOfType(expr, RattlePath::class.java)) {
            if (path.isPlainName) {
                val name = path.referenceName
                val target = if (name != null) RattleScopes.resolve(path, name) { it is RattlePatBinding || it is RattleSelfParam } else null
                result[idx] = target
                idx++
            }
        }
        return result
    }
}
