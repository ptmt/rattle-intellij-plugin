package com.anthropic.rattle.ide.rattle.refactoring

import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.rattle.resolve.RattleScopes
import com.anthropic.rattle.ide.rattle.types.Access
import com.anthropic.rattle.ide.rattle.types.RattleTypeInference
import com.anthropic.rattle.ide.rattle.types.Ty
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.util.PsiTreeUtil

/** How a captured local variable is passed to an extracted function. */
enum class ExtractedParamPassMode {
    VALUE,
    VALUE_MUT,
    SHARED_REF,
    MUT_REF,
    ALREADY_REF,
}

/** One parameter inferred for the extracted function. */
data class ExtractedParameter(
    val name: String,
    val typeText: String,
    val passMode: ExtractedParamPassMode,
    val declaration: RattlePatBinding,
) {
    fun signatureText(): String = when (passMode) {
        ExtractedParamPassMode.VALUE, ExtractedParamPassMode.ALREADY_REF -> "$name: $typeText"
        ExtractedParamPassMode.VALUE_MUT -> "mut $name: $typeText"
        ExtractedParamPassMode.SHARED_REF -> "$name: &$typeText"
        ExtractedParamPassMode.MUT_REF -> "$name: &mut $typeText"
    }

    fun callArgumentText(): String = when (passMode) {
        ExtractedParamPassMode.VALUE, ExtractedParamPassMode.VALUE_MUT, ExtractedParamPassMode.ALREADY_REF -> name
        ExtractedParamPassMode.SHARED_REF -> "&$name"
        ExtractedParamPassMode.MUT_REF -> "&mut $name"
    }
}

/** Escaping `let` binding declared inside the extracted statements and used after them. */
data class EscapingBinding(
    val name: String,
    val typeText: String,
    val isMut: Boolean,
)

/** Analyzed plan for Extract Function before user confirmation/execution. */
data class ExtractFunctionPlan(
    val file: RattleFile,
    val enclosingFn: RattleFnItem,
    val insertAnchor: PsiElement,
    val insertInsideImpl: Boolean,
    val extractedExpr: RattleExpr?,
    val extractedStmts: List<RattleStmt>,
    val selectionRange: TextRange,
    val selfParamText: String?,
    val syntheticSelfParam: Pair<String, String>?, // (paramDecl, callArg) when moving `self` out of trait impl
    val parameters: List<ExtractedParameter>,
    val returnTypeText: String?,
    val escapingBindings: List<EscapingBinding>,
    val hasTailExpr: Boolean,
    val isAsync: Boolean,
    val genericParamsText: String?,
    val whereClauseText: String?,
    val defaultName: String,
) {
    /** Renders the function header preview for the dialog. */
    fun formatHeaderPreview(name: String, visibility: RattleVisibilityKind): String {
        val parts = StringBuilder()
        if (visibility != RattleVisibilityKind.PRIVATE) {
            parts.append(visibility.keyword).append(' ')
        }
        if (isAsync) parts.append("async ")
        parts.append("fn ").append(name)
        if (!genericParamsText.isNullOrBlank()) parts.append('<').append(genericParamsText).append('>')
        parts.append('(')
        val allParams = ArrayList<String>()
        if (selfParamText != null) allParams += selfParamText
        if (syntheticSelfParam != null) allParams += syntheticSelfParam.first
        for (p in parameters) allParams += p.signatureText()
        parts.append(allParams.joinToString(", "))
        parts.append(')')
        if (!returnTypeText.isNullOrBlank() && returnTypeText != "()") {
            parts.append(" -> ").append(returnTypeText)
        }
        if (!whereClauseText.isNullOrBlank()) {
            parts.append(" where ").append(whereClauseText)
        }
        return parts.toString()
    }
}

/** User-chosen options for Extract Function. */
data class ExtractFunctionConfig(
    val name: String,
    val visibility: RattleVisibilityKind = RattleVisibilityKind.PRIVATE,
)

/** Outcome of analyzing a selection for Extract Function. */
sealed class ExtractFunctionAnalysis {
    data class Ready(val plan: ExtractFunctionPlan) : ExtractFunctionAnalysis()
    data class Error(val message: String) : ExtractFunctionAnalysis()
}

/**
 * Core engine for Extract Function (`Cmd+Opt+M` / `Ctrl+Alt+M`).
 *
 * Extracts either a single expression or a contiguous range of statements inside a function body, inferring
 * captured parameters, mutability/borrowing, `self` receiver, return type, escaping `let` bindings,
 * `async`/`.await`, and used generic parameters + `where` bounds.
 */
object RattleExtractFunction {

    fun analyze(file: RattleFile, startOffset: Int, endOffset: Int): ExtractFunctionAnalysis {
        val text = file.text
        var start = startOffset.coerceIn(0, text.length)
        var end = endOffset.coerceIn(start, text.length)
        while (start < end && text[start].isWhitespace()) start++
        while (end > start && text[end - 1].isWhitespace()) end--
        if (start >= end) {
            return ExtractFunctionAnalysis.Error("Select an expression or one or more statements to extract.")
        }

        // 1. Try single expression first, otherwise contiguous statement range
        val singleExpr = RattleIntroduceVariable.findExpressionInRange(file, start, end)
            ?.takeIf { isExtractableExprForFn(it) }
        val stmts: List<RattleStmt>
        val expr: RattleExpr?
        val range: TextRange

        if (singleExpr != null) {
            // If the selected expression is the sole expression of a non-semicolon tail statement, keep as expression
            expr = singleExpr
            stmts = emptyList()
            range = singleExpr.textRange
        } else {
            val foundStmts = findContiguousStatements(file, start, end)
                ?: return ExtractFunctionAnalysis.Error("Selection must be a valid expression or contiguous statements.")
            expr = null
            stmts = foundStmts
            range = TextRange(foundStmts.first().textRange.startOffset, foundStmts.last().textRange.endOffset)
        }

        val elements: List<PsiElement> = if (expr != null) listOf(expr) else stmts
        if (elements.any { PsiTreeUtil.findChildOfType(it, PsiErrorElement::class.java) != null }) {
            return ExtractFunctionAnalysis.Error("Cannot extract code containing syntax errors.")
        }

        val enclosingFn = findEnclosingFn(elements.first())
            ?: return ExtractFunctionAnalysis.Error("Extract Function is only supported inside a function body.")

        // 2. Validate control flow
        validateControlFlow(elements, range)?.let { return ExtractFunctionAnalysis.Error(it) }
        val isAsync = containsUnboundAwait(elements)

        // 3. Determine placement (inside inherent impl vs after trait impl / free fn)
        val enclosingImpl = RattleRefactoringUtils.enclosingImpl(enclosingFn)
        val isTraitImpl = enclosingImpl != null && enclosingImpl.traitRef != null
        val insertInsideImpl = enclosingImpl != null && !isTraitImpl
        val insertAnchor: PsiElement = if (isTraitImpl) enclosingImpl else enclosingFn

        // 4. Analyze captured inputs and `self`
        val captured = analyzeInputs(elements, range, enclosingFn)
        val usesSelf = captured.usesSelf
        val selfParam = enclosingFn.selfParam

        var selfParamText: String? = null
        var syntheticSelfParam: Pair<String, String>? = null
        if (usesSelf && selfParam != null) {
            if (insertInsideImpl) {
                selfParamText = chooseSelfParamText(selfParam, captured.selfMutated)
            } else if (enclosingImpl != null) {
                val targetType = enclosingImpl.typeRef?.text ?: "Self"
                val refPrefix = when {
                    selfParam.isRef && (selfParam.isMut && captured.selfMutated) -> "&mut "
                    selfParam.isRef -> "&"
                    captured.selfMutated -> "&mut "
                    else -> "&"
                }
                val callArg = if (selfParam.isRef) "self" else if (refPrefix == "&mut ") "&mut self" else "&self"
                syntheticSelfParam = ("this: $refPrefix$targetType" to callArg)
            }
        }

        val parameters = captured.bindings.map { info ->
            buildExtractedParameter(info, enclosingFn, range)
        }

        // 5. Analyze return type & escaping bindings
        val hasTailExpr: Boolean
        val escapingBindings: List<EscapingBinding>
        val returnTypeText: String?

        if (expr != null) {
            hasTailExpr = true
            escapingBindings = emptyList()
            val ty = RattleTypeInference.typeOf(expr)
            returnTypeText = if (ty == null || isUnitTy(ty)) null else RattleRefactoringUtils.renderTypeForSignature(ty, expr)
        } else {
            val lastStmt = stmts.last()
            val enclosingBlock = lastStmt.parent as? RattleBlock
            val isBlockTail = enclosingBlock?.statements?.lastOrNull() === lastStmt
            val candidateTail = if (isBlockTail) (lastStmt as? RattleExprStmt)?.takeIf { !it.hasSemicolon }?.expr else null
            val candidateTy = candidateTail?.let(RattleTypeInference::typeOf)
            val isUnitControlFlow = candidateTail is RattleLoopExpr || candidateTail is RattleWhileExpr ||
                candidateTail is RattleForExpr || (candidateTail is RattleIfExpr && candidateTail.elseBranch == null)
            val tail = candidateTail?.takeUnless { isUnitControlFlow && (candidateTy == null || isUnitTy(candidateTy)) }
            if (tail != null) {
                hasTailExpr = true
                escapingBindings = emptyList()
                returnTypeText = if (candidateTy == null || isUnitTy(candidateTy)) null else RattleRefactoringUtils.renderTypeForSignature(candidateTy, tail)
            } else {
                hasTailExpr = false
                escapingBindings = findEscapingBindings(stmts, range, enclosingFn)
                returnTypeText = when (escapingBindings.size) {
                    0 -> null
                    1 -> escapingBindings[0].typeText
                    else -> escapingBindings.joinToString(", ", "(", ")") { it.typeText }
                }
            }
        }

        // 6. Collect generic parameters & where predicates used by the extracted function
        val genericSources = ArrayList<RattleGenericDeclaration>()
        if (isTraitImpl) genericSources += enclosingImpl
        genericSources += enclosingFn
        val (genericParamsText, whereClauseText) = collectGenerics(
            genericSources,
            elements,
            parameters,
            returnTypeText,
            syntheticSelfParam?.first,
        )

        // 7. Pick a collision-free default function name
        val existingFnNames = collectSiblingFnNames(insertAnchor)
        val defaultName = RattleRefactoringUtils.uniqueName("extracted", existingFnNames)

        return ExtractFunctionAnalysis.Ready(
            ExtractFunctionPlan(
                file = file,
                enclosingFn = enclosingFn,
                insertAnchor = insertAnchor,
                insertInsideImpl = insertInsideImpl,
                extractedExpr = expr,
                extractedStmts = stmts,
                selectionRange = range,
                selfParamText = selfParamText,
                syntheticSelfParam = syntheticSelfParam,
                parameters = parameters,
                returnTypeText = returnTypeText,
                escapingBindings = escapingBindings,
                hasTailExpr = hasTailExpr,
                isAsync = isAsync,
                genericParamsText = genericParamsText,
                whereClauseText = whereClauseText,
                defaultName = defaultName,
            )
        )
    }

    /** Executes the extraction plan inside a single undoable WriteCommandAction. */
    fun extract(project: Project, plan: ExtractFunctionPlan, config: ExtractFunctionConfig): RattleFnItem? {
        var created: RattleFnItem? = null
        WriteCommandAction.writeCommandAction(project, plan.file)
            .withName("Extract Function")
            .run<RuntimeException> {
                created = performExtract(project, plan, config)
            }
        return created
    }

    internal fun performExtract(project: Project, plan: ExtractFunctionPlan, config: ExtractFunctionConfig): RattleFnItem? {
        val factory = RattlePsiFactory(project)
        val anchorIndent = RattleRefactoringUtils.lineIndentOf(plan.insertAnchor)
        val bodyIndent = "$anchorIndent    "

        // Build body text (applying parameter deref rewrites and synthetic `self` -> `this` rewrites if needed)
        val rawBody = buildRewrittenBodyText(plan)
        val firstLineIndent = RattleRefactoringUtils.lineIndentOf(plan.extractedExpr ?: plan.extractedStmts.first())
        val bodyLines = StringBuilder()
        bodyLines.append(RattleRefactoringUtils.reindentLines(firstLineIndent + rawBody, bodyIndent))
        if (plan.escapingBindings.size == 1) {
            bodyLines.append('\n').append(bodyIndent).append(plan.escapingBindings[0].name)
        } else if (plan.escapingBindings.size > 1) {
            bodyLines.append('\n').append(bodyIndent)
                .append(plan.escapingBindings.joinToString(", ", "(", ")") { it.name })
        }

        val header = plan.formatHeaderPreview(config.name, config.visibility)
        val fnText = "$header {\n$bodyLines\n$anchorIndent}"
        val newFn = factory.createFnItem(fnText) ?: return null

        // Build call expression
        val callArgs = ArrayList<String>()
        if (plan.syntheticSelfParam != null) callArgs += plan.syntheticSelfParam.second
        for (p in plan.parameters) callArgs += p.callArgumentText()
        val argsText = callArgs.joinToString(", ")
        val calleePrefix = when {
            plan.insertInsideImpl && plan.selfParamText != null -> "self.${config.name}"
            plan.insertInsideImpl -> "Self::${config.name}"
            else -> config.name
        }
        val awaitSuffix = if (plan.isAsync) ".await" else ""
        val callExprText = "$calleePrefix($argsText)$awaitSuffix"

        // 1. Replace selection with call expression / statement
        if (plan.extractedExpr != null) {
            val replacement = factory.createExpr(callExprText) ?: return null
            plan.extractedExpr.replace(replacement)
        } else {
            val firstStmt = plan.extractedStmts.first()
            val lastStmt = plan.extractedStmts.last()
            val block = firstStmt.parent as? RattleBlock ?: return null
            val callStmtText = when {
                plan.hasTailExpr -> callExprText
                plan.escapingBindings.isEmpty() -> "$callExprText;"
                plan.escapingBindings.size == 1 -> {
                    val b = plan.escapingBindings[0]
                    val mutKw = if (b.isMut) "mut " else ""
                    "let $mutKw${b.name} = $callExprText;"
                }
                else -> {
                    val pat = plan.escapingBindings.joinToString(", ", "(", ")") { b ->
                        if (b.isMut) "mut ${b.name}" else b.name
                    }
                    "let $pat = $callExprText;"
                }
            }
            val newStmt = factory.createStmt(callStmtText) ?: return null
            block.addBefore(newStmt, firstStmt)
            block.deleteChildRange(firstStmt, lastStmt)
        }

        // 2. Insert new function immediately after anchor
        val container = plan.insertAnchor.parent ?: return null
        val inserted = container.addAfter(newFn, plan.insertAnchor) as? RattleFnItem ?: return null
        container.addBefore(factory.createWhiteSpace("\n\n$anchorIndent"), inserted)
        return inserted
    }

    // ---- selection & control flow -----------------------------------------------------------------------------

    private fun isExtractableExprForFn(expr: RattleExpr): Boolean {
        if (PsiTreeUtil.findChildOfType(expr, PsiErrorElement::class.java) != null) return false
        if (expr is RattleLetExpr || expr is RattleUnderscoreExpr) return false
        val parent = expr.parent
        if (parent is RattleBinaryExpr && (parent.isAssignment || parent.isCompoundAssignment) && parent.left === expr) {
            return false
        }
        if (parent is RattleCallExpr && parent.callee === expr && expr is RattlePathExpr) {
            return false
        }
        if (parent is RattleConstArg) return false
        return findEnclosingFn(expr) != null
    }

    private fun findContiguousStatements(file: RattleFile, start: Int, end: Int): List<RattleStmt>? {
        val firstLeaf = file.findElementAt(start) ?: return null
        val lastLeaf = file.findElementAt(end - 1) ?: return null
        val common = PsiTreeUtil.findCommonParent(firstLeaf, lastLeaf) ?: return null
        val block = PsiTreeUtil.getParentOfType(common, RattleBlock::class.java, false) ?: return null

        val matching = block.statements.filter { stmt ->
            stmt.textRange.startOffset >= start && stmt.textRange.endOffset <= end
        }
        if (matching.isEmpty()) return null
        if (matching.first().textRange.startOffset != start || matching.last().textRange.endOffset != end) {
            return null
        }
        return matching
    }

    private fun findEnclosingFn(element: PsiElement): RattleFnItem? {
        var current: PsiElement? = element
        while (current != null && current !is RattleFile) {
            val parent = current.parent
            if (parent is RattleFnItem && current === parent.block) return parent
            current = parent
        }
        return null
    }

    private fun validateControlFlow(elements: List<PsiElement>, selectionRange: TextRange): String? {
        fun walk(el: PsiElement, loopDepth: Int): String? {
            if (el is RattleFnItem || el is RattleClosureExpr) return null
            when (el) {
                is RattleReturnExpr -> return "Cannot extract code containing a 'return' statement."
                is RattleBreakExpr -> {
                    val labelTarget = el.label?.reference?.resolve()
                    if (labelTarget != null) {
                        if (!selectionRange.contains(labelTarget.textRange)) {
                            return "Cannot extract 'break' targeting a label outside the selection."
                        }
                    } else if (loopDepth == 0) {
                        return "Cannot extract 'break' targeting a loop outside the selection."
                    }
                }
                is RattleContinueExpr -> {
                    val labelTarget = el.label?.reference?.resolve()
                    if (labelTarget != null) {
                        if (!selectionRange.contains(labelTarget.textRange)) {
                            return "Cannot extract 'continue' targeting a label outside the selection."
                        }
                    } else if (loopDepth == 0) {
                        return "Cannot extract 'continue' targeting a loop outside the selection."
                    }
                }
            }
            val nextDepth = if (el is RattleLoopExpr || el is RattleWhileExpr || el is RattleForExpr) loopDepth + 1 else loopDepth
            var child = el.firstChild
            while (child != null) {
                walk(child, nextDepth)?.let { return it }
                child = child.nextSibling
            }
            return null
        }
        for (el in elements) {
            walk(el, 0)?.let { return it }
        }
        return null
    }

    private fun containsUnboundAwait(elements: List<PsiElement>): Boolean {
        fun walk(el: PsiElement): Boolean {
            if (el is RattleFnItem) return false
            if (el is RattleClosureExpr && el.isAsync) return false
            if (el is RattleBlockExpr && el.isAsync) return false
            if (el is RattleAwaitExpr) return true
            var child = el.firstChild
            while (child != null) {
                if (walk(child)) return true
                child = child.nextSibling
            }
            return false
        }
        return elements.any(::walk)
    }

    // ---- data-flow: inputs, mutability, escaping outputs ------------------------------------------------------

    private class CapturedBindingInfo(
        val binding: RattlePatBinding,
        val uses: MutableList<RattlePathExpr> = ArrayList(),
        var mutated: Boolean = false,
        var movedByValue: Boolean = false,
    )

    private class InputAnalysis(
        val bindings: List<CapturedBindingInfo>,
        val usesSelf: Boolean,
        val selfMutated: Boolean,
    )

    private fun analyzeInputs(elements: List<PsiElement>, selectionRange: TextRange, enclosingFn: RattleFnItem): InputAnalysis {
        val byBinding = LinkedHashMap<RattlePatBinding, CapturedBindingInfo>()
        var usesSelf = false
        var selfMutated = false

        fun walk(el: PsiElement) {
            if (el is RattleItem) return
            if (el is RattlePathExpr) {
                val path = el.path
                if (path != null && path.qualifier == null && path.typeQualifier == null && !path.hasColonColon) {
                    val name = path.referenceName
                    if (name != null) {
                        val target = RattleScopes.resolve(path, name) { it is RattlePatBinding || it is RattleSelfParam }
                        if (target != null && !selectionRange.contains(target.textRange) && PsiTreeUtil.isAncestor(enclosingFn, target, false)) {
                            val isMutUse = isMutatingUse(el)
                            when (target) {
                                is RattleSelfParam -> {
                                    usesSelf = true
                                    if (isMutUse) selfMutated = true
                                }
                                is RattlePatBinding -> {
                                    val info = byBinding.getOrPut(target) { CapturedBindingInfo(target) }
                                    info.uses += el
                                    if (isMutUse) info.mutated = true
                                    if (isValueMoveUse(el)) info.movedByValue = true
                                }
                            }
                        }
                    }
                }
            }
            var child = el.firstChild
            while (child != null) {
                walk(child)
                child = child.nextSibling
            }
        }
        elements.forEach(::walk)
        return InputAnalysis(byBinding.values.toList(), usesSelf, selfMutated)
    }

    /** True when [expr] is mutated directly (`x = ...`, `x += ...`, `x.f = ...`, `x[i] = ...`, `&mut x`, or `&mut self` method). */
    private fun isMutatingUse(expr: RattleExpr): Boolean {
        var current: PsiElement = expr
        while (true) {
            val parent = current.parent ?: return false
            when (parent) {
                is RattleFieldExpr -> if (parent.receiver === current) current = parent else return false
                is RattleIndexExpr -> if (parent.base === current) current = parent else return false
                is RattleParenExpr -> current = parent
                is RattleBinaryExpr -> return (parent.isAssignment || parent.isCompoundAssignment) && parent.left === current
                is RattleBorrowExpr -> return parent.isMut
                is RattleMethodCallExpr -> {
                    if (parent.receiver !== current) return false
                    val method = parent.reference?.resolve() as? RattleFnItem ?: return false
                    return method.selfParam?.isMut == true
                }
                else -> return false
            }
        }
    }

    /** True when [expr] is used in a position that consumes/moves the value rather than reading through a reference. */
    private fun isValueMoveUse(expr: RattleExpr): Boolean {
        val parent = expr.parent ?: return true
        return when (parent) {
            is RattleBorrowExpr -> false
            is RattleFieldExpr -> parent.receiver !== expr
            is RattleIndexExpr -> parent.base !== expr
            is RattleMethodCallExpr -> {
                if (parent.receiver !== expr) return true
                val method = parent.reference?.resolve() as? RattleFnItem ?: return false
                val selfParam = method.selfParam ?: return false
                !selfParam.isRef
            }
            else -> true
        }
    }

    private fun buildExtractedParameter(
        info: CapturedBindingInfo,
        enclosingFn: RattleFnItem,
        selectionRange: TextRange,
    ): ExtractedParameter {
        val binding = info.binding
        val name = binding.name ?: "arg"
        val inferredTy = RattleTypeInference.typeOfBinding(binding)
        val typeText = RattleRefactoringUtils.renderTypeForSignature(inferredTy, binding)
            ?: explicitTypeOf(binding)
            ?: "_"

        val usedAfter = isBindingUsedAfter(binding, enclosingFn, selectionRange)
        val alreadyRef = inferredTy is Ty.Ref
        val isCopy = inferredTy != null && RattleRefactoringUtils.isCopyType(inferredTy)

        val passMode = when {
            alreadyRef -> ExtractedParamPassMode.ALREADY_REF
            info.mutated && usedAfter -> ExtractedParamPassMode.MUT_REF
            info.mutated -> ExtractedParamPassMode.VALUE_MUT
            usedAfter && !isCopy && !info.movedByValue -> ExtractedParamPassMode.SHARED_REF
            else -> ExtractedParamPassMode.VALUE
        }
        return ExtractedParameter(name, typeText, passMode, binding)
    }

    private fun explicitTypeOf(binding: RattlePatBinding): String? {
        binding.valueParam?.typeRef?.text?.let { return it }
        var p: PsiElement? = binding.parent
        while (p is RattlePat || p is RattlePatField) p = p.parent
        if (p is RattleLetStmt) return p.typeRef?.text
        return null
    }

    private fun isBindingUsedAfter(binding: RattlePatBinding, enclosingFn: RattleFnItem, selectionRange: TextRange): Boolean {
        // If the selection is inside a loop that starts outside `binding`, `binding` may be re-read on the next iteration.
        var ancestor: PsiElement? = enclosingFn.containingFile.findElementAt(selectionRange.startOffset)
        while (ancestor != null && ancestor !== enclosingFn) {
            if ((ancestor is RattleLoopExpr || ancestor is RattleWhileExpr || ancestor is RattleForExpr) &&
                !selectionRange.contains(ancestor.textRange) &&
                !PsiTreeUtil.isAncestor(ancestor, binding, false)
            ) {
                return true
            }
            ancestor = ancestor.parent
        }

        val name = binding.name ?: return false
        val body = enclosingFn.block ?: return false
        for (path in PsiTreeUtil.findChildrenOfType(body, RattlePath::class.java)) {
            if (path.textRange.startOffset < selectionRange.endOffset) continue
            if (!path.isPlainName || path.referenceName != name) continue
            val resolved = RattleScopes.resolve(path, name) { it is RattlePatBinding || it is RattleSelfParam }
            if (resolved === binding) return true
        }
        return false
    }

    private fun findEscapingBindings(
        stmts: List<RattleStmt>,
        selectionRange: TextRange,
        enclosingFn: RattleFnItem,
    ): List<EscapingBinding> {
        val declared = LinkedHashMap<String, RattlePatBinding>()
        for (stmt in stmts) {
            if (stmt is RattleLetStmt) {
                for (binding in stmt.bindings) {
                    if (binding.isConstantLike) continue
                    val name = binding.name ?: continue
                    declared[name] = binding
                }
            }
        }
        if (declared.isEmpty()) return emptyList()

        val result = ArrayList<EscapingBinding>()
        for ((name, binding) in declared) {
            if (!isBindingUsedAfter(binding, enclosingFn, selectionRange)) continue
            val ty = RattleTypeInference.typeOfBinding(binding)
            val typeText = RattleRefactoringUtils.renderTypeForSignature(ty, binding)
                ?: explicitTypeOf(binding)
                ?: "_"
            val mutatedAfter = isBindingMutatedAfter(binding, enclosingFn, selectionRange)
            result += EscapingBinding(name, typeText, binding.isMut || mutatedAfter)
        }
        return result
    }

    private fun isBindingMutatedAfter(binding: RattlePatBinding, enclosingFn: RattleFnItem, selectionRange: TextRange): Boolean {
        val name = binding.name ?: return false
        val body = enclosingFn.block ?: return false
        for (pathExpr in PsiTreeUtil.findChildrenOfType(body, RattlePathExpr::class.java)) {
            if (pathExpr.textRange.startOffset < selectionRange.endOffset) continue
            val path = pathExpr.path ?: continue
            if (!path.isPlainName || path.referenceName != name) continue
            val resolved = RattleScopes.resolve(path, name) { it is RattlePatBinding }
            if (resolved === binding && isMutatingUse(pathExpr)) return true
        }
        return false
    }

    private fun chooseSelfParamText(selfParam: RattleSelfParam, selfMutated: Boolean): String {
        if (selfMutated) return selfParam.text
        // Downgrade `&mut self` to `&self` when `self` is only read in the extracted code
        if (selfParam.isRef && selfParam.isMut && !selfParam.isPinned && selfParam.lifetime == null && selfParam.typeRef == null) {
            return "&self"
        }
        return selfParam.text
    }

    // ---- body text rewriting (for `&mut` / `&` pass-by-ref and synthetic `this`) ------------------------------

    private fun buildRewrittenBodyText(plan: ExtractFunctionPlan): String {
        val fileText = plan.file.text
        val start = plan.selectionRange.startOffset
        val end = plan.selectionRange.endOffset
        val replacements = ArrayList<Pair<TextRange, String>>()

        val refParamsByBinding = plan.parameters
            .filter { it.passMode == ExtractedParamPassMode.MUT_REF || it.passMode == ExtractedParamPassMode.SHARED_REF }
            .associateBy { it.declaration }

        if (refParamsByBinding.isNotEmpty() || plan.syntheticSelfParam != null) {
            val elements: List<PsiElement> = if (plan.extractedExpr != null) listOf(plan.extractedExpr) else plan.extractedStmts
            for (root in elements) {
                for (pathExpr in PsiTreeUtil.findChildrenOfType(root, RattlePathExpr::class.java)) {
                    val path = pathExpr.path ?: continue
                    if (path.qualifier != null || path.typeQualifier != null || path.hasColonColon) continue
                    val name = path.referenceName ?: continue
                    val target = RattleScopes.resolve(path, name) { it is RattlePatBinding || it is RattleSelfParam } ?: continue

                    if (target is RattleSelfParam && plan.syntheticSelfParam != null) {
                        replacements += pathExpr.textRange to "this"
                        continue
                    }

                    val param = refParamsByBinding[target] ?: continue
                    val parent = pathExpr.parent
                    when {
                        // `&mut x` when `x` is already `&mut T`, or `&x` when `x` is already `&T` -> simplify to `x`
                        parent is RattleBorrowExpr &&
                            ((param.passMode == ExtractedParamPassMode.MUT_REF && parent.isMut) ||
                                (param.passMode == ExtractedParamPassMode.SHARED_REF && !parent.isMut)) -> {
                            replacements += parent.textRange to param.name
                        }
                        // Field access, method receiver, index receiver autoderef automatically
                        (parent is RattleFieldExpr && parent.receiver === pathExpr) ||
                            (parent is RattleMethodCallExpr && parent.receiver === pathExpr) ||
                            (parent is RattleIndexExpr && parent.base === pathExpr) -> {
                            // keep as-is
                        }
                        // Direct read or direct reassignment of `&mut T` parameter needs `*x`
                        param.passMode == ExtractedParamPassMode.MUT_REF -> {
                            replacements += pathExpr.textRange to "*${param.name}"
                        }
                    }
                }
            }
        }

        if (replacements.isEmpty()) return fileText.substring(start, end)

        // Apply replacements in reverse order, skipping any nested inside an already-applied outer range
        replacements.sortWith(compareByDescending<Pair<TextRange, String>> { it.first.startOffset }.thenByDescending { it.first.length })
        val builder = StringBuilder(fileText.substring(start, end))
        var lastAppliedStart = Int.MAX_VALUE
        for ((range, text) in replacements) {
            if (range.endOffset > lastAppliedStart) continue
            val relStart = range.startOffset - start
            val relEnd = range.endOffset - start
            if (relStart >= 0 && relEnd <= builder.length) {
                builder.replace(relStart, relEnd, text)
                lastAppliedStart = range.startOffset
            }
        }
        return builder.toString()
    }

    // ---- generics & where clause ------------------------------------------------------------------------------

    private fun collectGenerics(
        sources: List<RattleGenericDeclaration>,
        elements: List<PsiElement>,
        parameters: List<ExtractedParameter>,
        returnTypeText: String?,
        syntheticSelfDecl: String?,
    ): Pair<String?, String?> {
        val allDeclared = LinkedHashMap<String, RattleNamedElement>()
        val allWherePreds = ArrayList<RattleWherePred>()
        for (source in sources) {
            source.typeParamList?.allParams?.forEach { param ->
                param.name?.let { allDeclared.putIfAbsent(it, param) }
            }
            source.whereClause?.predicates?.let { allWherePreds += it }
        }
        if (allDeclared.isEmpty()) return null to null

        val usedNames = LinkedHashSet<String>()
        val identRegex = Regex("'?[A-Za-z_][A-Za-z0-9_]*")

        fun scanText(text: String?) {
            if (text.isNullOrBlank()) return
            for (match in identRegex.findAll(text)) {
                val word = match.value
                if (word in allDeclared) usedNames += word
            }
        }

        for (p in parameters) scanText(p.typeText)
        scanText(returnTypeText)
        scanText(syntheticSelfDecl)

        for (root in elements) {
            for (path in PsiTreeUtil.findChildrenOfType(root, RattlePath::class.java)) {
                val name = path.referenceName ?: continue
                if (name in allDeclared) {
                    val target = RattleScopes.resolve(path, name) { it in allDeclared.values }
                    if (target != null) usedNames += name
                }
            }
            for (lifetime in PsiTreeUtil.findChildrenOfType(root, RattleLifetime::class.java)) {
                val name = lifetime.referenceName ?: continue
                if (name in allDeclared) usedNames += name
            }
        }

        if (usedNames.isEmpty()) return null to null

        // Transitively pull in generic params referenced in bounds of already-used params or matching where predicates
        var changed = true
        while (changed) {
            changed = false
            val snapshot = usedNames.toList()
            for (name in snapshot) {
                val param = allDeclared[name] ?: continue
                val before = usedNames.size
                scanText(param.text)
                if (usedNames.size > before) changed = true
            }
            for (pred in allWherePreds) {
                val subjectText = pred.typeRef?.text ?: pred.lifetime?.text
                if (subjectText != null && identRegex.findAll(subjectText).any { it.value in usedNames }) {
                    val before = usedNames.size
                    scanText(pred.text)
                    if (usedNames.size > before) changed = true
                }
            }
        }

        val orderedParams = allDeclared.entries.filter { it.key in usedNames }.map { it.value.text }
        val matchingPreds = allWherePreds.filter { pred ->
            val subjectText = pred.typeRef?.text ?: pred.lifetime?.text ?: return@filter false
            identRegex.findAll(subjectText).any { it.value in usedNames }
        }.map { it.text }

        val genericsText = orderedParams.takeIf { it.isNotEmpty() }?.joinToString(", ")
        val whereText = matchingPreds.takeIf { it.isNotEmpty() }?.joinToString(", ")
        return genericsText to whereText
    }

    private fun isUnitTy(ty: Ty): Boolean = ty is Ty.Tuple && ty.elements.isEmpty()

    private fun collectSiblingFnNames(anchor: PsiElement): Set<String> {
        val parent = anchor.parent ?: return emptySet()
        return PsiTreeUtil.getChildrenOfTypeAsList(parent, RattleFnItem::class.java)
            .mapNotNull { it.name }
            .toSet()
    }
}
