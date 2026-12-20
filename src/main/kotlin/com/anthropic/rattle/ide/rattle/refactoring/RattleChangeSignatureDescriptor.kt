package com.anthropic.rattle.ide.rattle.refactoring

import com.anthropic.rattle.ide.rattle.psi.RattleFnItem
import com.anthropic.rattle.ide.rattle.psi.RattlePatBinding
import com.anthropic.rattle.ide.rattle.psi.RattleValueParam

/** One non-`self` parameter entry in a Change Signature refactoring. */
data class RattleParameterInfo(
    var name: String,
    var typeText: String,
    val oldIndex: Int,
    var defaultValue: String = "",
    val isMut: Boolean = false,
    val rawPatText: String? = null,
) {
    val isNew: Boolean get() = oldIndex < 0

    fun renderForPrimary(oldPrimaryName: String?): String {
        val patPart = if (oldIndex >= 0 && rawPatText != null && name == oldPrimaryName) {
            rawPatText
        } else if (isMut) {
            "mut $name"
        } else {
            name
        }
        return "$patPart: $typeText"
    }
}

/** Full specification of a Change Signature operation on a Rattle function or method. */
data class RattleChangeSignatureConfig(
    val fn: RattleFnItem,
    val newName: String,
    val visibility: RattleVisibilityKind,
    val parameters: List<RattleParameterInfo>,
    val returnType: String,
    val isVisibilityEditable: Boolean = !RattleRefactoringUtils.isTraitOrTraitImplMethod(fn),
) {
    val oldName: String = fn.name ?: ""
    val oldVisibility: RattleVisibilityKind = RattleVisibilityKind.fromPsi(fn.visibility)
    val oldReturnType: String = fn.retType?.typeRef?.text?.trim() ?: ""
    private val oldParamSnapshots: List<Pair<String, String>> = fn.valueParams.map { old ->
        val oldBinding = simpleBindingOf(old)
        val oldName = oldBinding?.name ?: old.pat?.text ?: ""
        val oldType = old.typeRef?.text?.trim() ?: ""
        oldName to oldType
    }

    val isNameChanged: Boolean = newName != oldName
    val isVisibilityChanged: Boolean = isVisibilityEditable && visibility != oldVisibility

    val normalizedReturnType: String = returnType.trim().let { if (it == "()") "" else it }
    val normalizedOldReturnType: String = oldReturnType.trim().let { if (it == "()") "" else it }
    val isReturnTypeChanged: Boolean = normalizedReturnType != normalizedOldReturnType

    val isParameterSetOrOrderChanged: Boolean =
        parameters.size != oldParamSnapshots.size || parameters.withIndex().any { (idx, p) -> p.oldIndex != idx }

    val isParameterListChanged: Boolean =
        isParameterSetOrOrderChanged || parameters.withIndex().any { (idx, p) ->
            val (oldName, oldType) = oldParamSnapshots.getOrNull(idx) ?: return@any true
            p.name != oldName || p.typeText.trim() != oldType
        }

    /** Formats a live signature preview string for the Change Signature dialog. */
    fun formatPreview(): String {
        val sb = StringBuilder()
        if (isVisibilityEditable && visibility != RattleVisibilityKind.PRIVATE) {
            sb.append(visibility.keyword).append(' ')
        }
        if (fn.isConst) sb.append("const ")
        if (fn.isAsync) sb.append("async ")
        if (fn.isUnsafe) sb.append("unsafe ")
        if (fn.isExtern) {
            sb.append("extern ")
            fn.abiElement?.text?.let { sb.append(it).append(' ') }
        }
        sb.append("fn ").append(newName)
        fn.typeParamList?.text?.let { sb.append(it) }
        sb.append('(')
        val renderedParams = ArrayList<String>()
        fn.selfParam?.text?.let { renderedParams += it }
        val oldNames = fn.valueParams.map { simpleBindingOf(it)?.name ?: it.pat?.text }
        for (p in parameters) {
            renderedParams += p.renderForPrimary(if (p.oldIndex >= 0) oldNames.getOrNull(p.oldIndex) else null)
        }
        sb.append(renderedParams.joinToString(", "))
        sb.append(')')
        if (normalizedReturnType.isNotEmpty()) {
            sb.append(" -> ").append(normalizedReturnType)
        }
        fn.whereClause?.text?.let { sb.append(' ').append(it) }
        return sb.toString()
    }

    companion object {
        /** Builds the initial, unmodified [RattleChangeSignatureConfig] from an existing [RattleFnItem]. */
        fun fromFn(fn: RattleFnItem): RattleChangeSignatureConfig {
            val params = fn.valueParams.mapIndexed { idx, param ->
                val binding = simpleBindingOf(param)
                val name = binding?.name ?: param.pat?.text ?: "arg$idx"
                val typeText = param.typeRef?.text?.trim() ?: "_"
                val rawPat = if (binding == null) param.pat?.text else null
                RattleParameterInfo(
                    name = name,
                    typeText = typeText,
                    oldIndex = idx,
                    defaultValue = "",
                    isMut = binding?.isMut == true,
                    rawPatText = rawPat,
                )
            }
            return RattleChangeSignatureConfig(
                fn = fn,
                newName = fn.name ?: "",
                visibility = RattleVisibilityKind.fromPsi(fn.visibility),
                parameters = params,
                returnType = fn.retType?.typeRef?.text?.trim() ?: "",
            )
        }

        /** Returns the single [RattlePatBinding] when [param]'s pattern is a simple binding (`x`, `mut x`), else null. */
        fun simpleBindingOf(param: RattleValueParam?): RattlePatBinding? = param?.pat as? RattlePatBinding
    }
}
