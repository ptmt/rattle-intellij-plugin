package com.anthropic.rattle.ide.rattle.refactoring

import com.anthropic.rattle.ide.RattleBundle
import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.rattle.types.RattleTypeInference
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Ref
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiReference
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.refactoring.BaseRefactoringProcessor
import com.intellij.refactoring.ui.UsageViewDescriptorAdapter
import com.intellij.usageView.UsageInfo
import com.intellij.usageView.UsageViewDescriptor
import com.intellij.util.containers.MultiMap

/**
 * Executes Change Signature for a Rattle function or method across the project.
 *
 * Keeps trait methods and their `impl` methods synchronized, updates both method-call (`obj.m(...)`) and
 * path/UFCS call sites (`Type::m(&obj, ...)` / `f(...)`), handles nested calls innermost-first, and updates
 * renamed parameter usages across bodies, struct shorthands, macro arguments, and injected AnTT contracts.
 */
class RattleChangeSignatureProcessor(
    project: Project,
    private val config: RattleChangeSignatureConfig,
) : BaseRefactoringProcessor(project) {

    private class RelatedFnUsageInfo(val fn: RattleFnItem) : UsageInfo(fn)

    private class CallSiteUsageInfo(
        val callExpr: RattleCallExpr,
        val calleeRef: PsiReference,
        val hasExplicitSelfArg: Boolean,
    ) : UsageInfo(callExpr)

    private class MethodCallUsageInfo(val methodCall: RattleMethodCallExpr) : UsageInfo(methodCall)

    private class PathRefUsageInfo(val ref: PsiReference) : UsageInfo(ref)

    private class BodyParamRefUsageInfo(val ref: PsiReference, val newParamName: String) : UsageInfo(ref)

    private class ContractParamRefUsageInfo(
        val contractBody: RattleContractBody,
        val rangeInHost: TextRange,
        val newParamName: String,
    ) : UsageInfo(contractBody, rangeInHost.startOffset, rangeInHost.endOffset)

    override fun createUsageViewDescriptor(usages: Array<out UsageInfo>): UsageViewDescriptor =
        object : UsageViewDescriptorAdapter() {
            override fun getElements(): Array<PsiElement> = arrayOf(config.fn)
            override fun getProcessedElementsHeader(): String =
                RattleBundle.message("refactoring.changeSignature.usageHeader")
        }

    override fun getCommandName(): String =
        RattleBundle.message("refactoring.changeSignature.command", config.oldName)

    override fun findUsages(): Array<UsageInfo> {
        val result = ArrayList<UsageInfo>()
        val scope = GlobalSearchScope.projectScope(myProject)
        val relatedFns = RattleTypeInference.relatedMembers(config.fn).filterIsInstance<RattleFnItem>()
        val allDecls = LinkedHashSet<RattleFnItem>().apply {
            add(config.fn)
            addAll(relatedFns)
        }

        for (decl in allDecls) {
            if (decl !== config.fn) {
                result += RelatedFnUsageInfo(decl)
            }
        }

        // 1. Collect function / method call sites & references across all related declarations
        val seenRefs = HashSet<Pair<PsiElement, TextRange>>()
        for (decl in allDecls) {
            for (ref in ReferencesSearch.search(decl, scope).findAll()) {
                val key = ref.element to ref.rangeInElement
                if (!seenRefs.add(key)) continue
                when (val el = ref.element) {
                    is RattleMethodCallExpr -> result += MethodCallUsageInfo(el)
                    is RattlePath -> {
                        val callExpr = enclosingCalleeCall(el)
                        if (callExpr != null) {
                            result += CallSiteUsageInfo(callExpr, ref, hasExplicitSelfArg = decl.selfParam != null)
                        } else {
                            result += PathRefUsageInfo(ref)
                        }
                    }
                    else -> result += PathRefUsageInfo(ref)
                }
            }
        }

        // 2. Collect parameter references for renamed parameters (body, macro args, and injected AnTT contracts)
        val oldPrimaryNames = config.fn.valueParams.map { RattleChangeSignatureConfig.simpleBindingOf(it)?.name }
        val injectedManager = InjectedLanguageManager.getInstance(myProject)

        for (decl in allDecls) {
            val declParams = decl.valueParams
            for (param in config.parameters) {
                if (param.oldIndex < 0) continue
                val oldPrimaryName = oldPrimaryNames.getOrNull(param.oldIndex) ?: continue
                if (param.name == oldPrimaryName) continue

                val declParam = declParams.getOrNull(param.oldIndex) ?: continue
                val binding = RattleChangeSignatureConfig.simpleBindingOf(declParam) ?: continue
                // On related impl/trait methods, only rename if the parameter had the same name as primary
                if (decl !== config.fn && binding.name != oldPrimaryName) continue

                for (ref in ReferencesSearch.search(binding).findAll()) {
                    val refEl = ref.element
                    val host = injectedManager.getInjectionHost(refEl)
                    if (host is RattleContractBody) {
                        val hostRange = injectedManager.injectedToHost(refEl, ref.rangeInElement.shiftRight(refEl.textRange.startOffset))
                        val relRange = hostRange.shiftLeft(host.textRange.startOffset)
                        if (relRange.startOffset >= 0 && relRange.endOffset <= host.textLength) {
                            result += ContractParamRefUsageInfo(host, relRange, param.name)
                        }
                    } else {
                        result += BodyParamRefUsageInfo(ref, param.name)
                    }
                }
            }
        }

        return result.toTypedArray()
    }

    override fun preprocessUsages(refUsages: Ref<Array<UsageInfo>>): Boolean {
        val conflicts = MultiMap<PsiElement, String>()
        val usages = refUsages.get()
        val expectedOldArgCount = config.fn.valueParams.size

        if (config.isParameterSetOrOrderChanged) {
            for (usage in usages) {
                when (usage) {
                    is CallSiteUsageInfo -> {
                        val actualValueArgs = if (usage.hasExplicitSelfArg) (usage.callExpr.args.size - 1).coerceAtLeast(0) else usage.callExpr.args.size
                        if (actualValueArgs != expectedOldArgCount) {
                            conflicts.putValue(
                                usage.callExpr,
                                RattleBundle.message("refactoring.changeSignature.conflict.argCount", usage.callExpr.text, expectedOldArgCount, actualValueArgs),
                            )
                        }
                    }
                    is MethodCallUsageInfo -> {
                        val actualValueArgs = usage.methodCall.args.size
                        if (actualValueArgs != expectedOldArgCount) {
                            conflicts.putValue(
                                usage.methodCall,
                                RattleBundle.message("refactoring.changeSignature.conflict.argCount", usage.methodCall.text, expectedOldArgCount, actualValueArgs),
                            )
                        }
                    }
                }
            }
        }

        return showConflicts(conflicts, usages)
    }

    override fun performRefactoring(usages: Array<out UsageInfo>) {
        val factory = RattlePsiFactory(myProject)
        val oldPrimaryNames = config.fn.valueParams.map { RattleChangeSignatureConfig.simpleBindingOf(it)?.name }

        // Phase 1a: Update injected AnTT contract parameter references grouped by host contract body
        val contractEdits = usages.filterIsInstance<ContractParamRefUsageInfo>().groupBy { it.contractBody }
        for ((host, edits) in contractEdits) {
            if (!host.isValid) continue
            val sorted = edits.sortedByDescending { it.rangeInHost.startOffset }
            val text = StringBuilder(host.text)
            var lastStart = Int.MAX_VALUE
            for (edit in sorted) {
                if (edit.rangeInHost.endOffset > lastStart) continue
                text.replace(edit.rangeInHost.startOffset, edit.rangeInHost.endOffset, edit.newParamName)
                lastStart = edit.rangeInHost.startOffset
            }
            host.updateText(text.toString())
        }

        // Phase 1b: Update body / macro parameter references in reverse offset order
        val bodyParamEdits = usages.filterIsInstance<BodyParamRefUsageInfo>()
            .sortedByDescending { it.ref.element.textRange.startOffset }
        for (edit in bodyParamEdits) {
            if (edit.ref.element.isValid) {
                edit.ref.handleElementRename(edit.newParamName)
            }
        }

        // Phase 2: Update call sites innermost-first so nested calls like `f(f(1, 2), 3)` work cleanly
        val callUsages = usages.filter { it is CallSiteUsageInfo || it is MethodCallUsageInfo }
            .sortedWith(compareByDescending<UsageInfo> { astDepth(it.element) }.thenByDescending { it.element?.textRange?.startOffset ?: 0 })

        for (usage in callUsages) {
            when (usage) {
                is CallSiteUsageInfo -> {
                    val call = usage.callExpr
                    if (!call.isValid) continue
                    if (config.isParameterSetOrOrderChanged) {
                        rebuildCallArgs(factory, call.argList, call.args, usage.hasExplicitSelfArg)
                    }
                    if (config.isNameChanged && usage.calleeRef.element.isValid) {
                        usage.calleeRef.handleElementRename(config.newName)
                    }
                }
                is MethodCallUsageInfo -> {
                    val call = usage.methodCall
                    if (!call.isValid) continue
                    if (config.isParameterSetOrOrderChanged) {
                        rebuildCallArgs(factory, call.argList, call.args, hasExplicitSelfArg = false)
                    }
                    if (config.isNameChanged) {
                        call.reference?.handleElementRename(config.newName)
                    }
                }
            }
        }

        // Phase 2b: Update non-call path references (imports, function pointers, macro args)
        if (config.isNameChanged) {
            val pathRefs = usages.filterIsInstance<PathRefUsageInfo>()
                .sortedByDescending { it.ref.element.textRange.startOffset }
            for (usage in pathRefs) {
                if (usage.ref.element.isValid) {
                    usage.ref.handleElementRename(config.newName)
                }
            }
        }

        // Phase 3: Update the primary declaration and all related trait/impl declarations
        val declsToUpdate = ArrayList<RattleFnItem>()
        declsToUpdate += config.fn
        for (usage in usages) {
            if (usage is RelatedFnUsageInfo && usage.fn.isValid) declsToUpdate += usage.fn
        }

        for (decl in declsToUpdate) {
            if (!decl.isValid) continue
            updateDeclaration(factory, decl, oldPrimaryNames)
        }
    }

    private fun rebuildCallArgs(
        factory: RattlePsiFactory,
        argList: RattleArgList?,
        oldArgs: List<RattleExpr>,
        hasExplicitSelfArg: Boolean,
    ) {
        if (argList == null) return
        val newArgTexts = ArrayList<String>()
        val valueArgs: List<RattleExpr>
        if (hasExplicitSelfArg && oldArgs.isNotEmpty()) {
            newArgTexts += oldArgs[0].text
            valueArgs = oldArgs.drop(1)
        } else {
            valueArgs = oldArgs
        }

        for (param in config.parameters) {
            val argText = if (param.oldIndex >= 0) {
                valueArgs.getOrNull(param.oldIndex)?.text ?: param.defaultValue.ifBlank { "todo!()" }
            } else {
                param.defaultValue.ifBlank { "todo!()" }
            }
            newArgTexts += argText
        }

        val replacement = factory.createArgList(newArgTexts.joinToString(", ")) ?: return
        argList.replace(replacement)
    }

    private fun updateDeclaration(factory: RattlePsiFactory, decl: RattleFnItem, oldPrimaryNames: List<String?>) {
        val isPrimary = decl === config.fn

        // 1. Visibility (only on primary when editable)
        if (isPrimary && config.isVisibilityChanged) {
            RattleRefactoringUtils.applyVisibility(decl, config.visibility)
        }

        // 2. Function name
        if (config.isNameChanged) {
            decl.setName(config.newName)
        }

        // 3. Parameter list
        if (config.isParameterListChanged) {
            val oldDeclParams = decl.valueParams
            val rendered = ArrayList<String>()
            decl.selfParam?.text?.let { rendered += it }
            for (param in config.parameters) {
                if (isPrimary) {
                    val oldPrimaryName = if (param.oldIndex >= 0) oldPrimaryNames.getOrNull(param.oldIndex) else null
                    rendered += param.renderForPrimary(oldPrimaryName)
                } else {
                    rendered += renderParamForRelatedDecl(param, oldDeclParams, oldPrimaryNames)
                }
            }
            val newParamList = factory.createValueParamList(rendered.joinToString(", "))
            if (newParamList != null) {
                decl.valueParamList?.replace(newParamList)
            }
        }

        // 4. Return type
        if (config.isReturnTypeChanged) {
            val newRet = config.normalizedReturnType
            val existingRet = decl.retType
            if (newRet.isEmpty()) {
                if (existingRet != null) {
                    val prev = existingRet.prevSibling
                    if (prev is PsiWhiteSpace) {
                        decl.deleteChildRange(prev, existingRet)
                    } else {
                        existingRet.delete()
                    }
                }
            } else {
                val retNode = factory.createRetType(newRet)
                if (retNode != null) {
                    if (existingRet != null) {
                        existingRet.replace(retNode)
                    } else {
                        val paramList = decl.valueParamList
                        if (paramList != null) {
                            val inserted = decl.addAfter(retNode, paramList)
                            decl.addBefore(factory.createWhiteSpace(" "), inserted)
                        }
                    }
                }
            }
        }
    }

    private fun renderParamForRelatedDecl(
        param: RattleParameterInfo,
        oldDeclParams: List<RattleValueParam>,
        oldPrimaryNames: List<String?>,
    ): String {
        if (param.oldIndex < 0) return "${param.name}: ${param.typeText}"
        val oldDeclParam = oldDeclParams.getOrNull(param.oldIndex) ?: return "${param.name}: ${param.typeText}"
        val oldBinding = RattleChangeSignatureConfig.simpleBindingOf(oldDeclParam)
        val oldPrimaryName = oldPrimaryNames.getOrNull(param.oldIndex)
        val patPart = if (oldBinding == null) {
            oldDeclParam.pat?.text ?: param.name
        } else if (oldBinding.name == oldPrimaryName) {
            if (oldBinding.isMut) "mut ${param.name}" else param.name
        } else {
            // Preserve the implementing method's custom parameter name (e.g. `_` or local alias)
            oldDeclParam.pat?.text ?: param.name
        }
        return "$patPart: ${param.typeText}"
    }

    private fun enclosingCalleeCall(path: RattlePath): RattleCallExpr? {
        if (path.parentPath != null) return null
        val pathExpr = path.parent as? RattlePathExpr ?: return null
        val callExpr = pathExpr.parent as? RattleCallExpr ?: return null
        return if (callExpr.callee === pathExpr) callExpr else null
    }

    private fun astDepth(element: PsiElement?): Int {
        var depth = 0
        var cur = element
        while (cur != null) {
            depth++
            cur = cur.parent
        }
        return depth
    }
}
