package com.anthropic.rattle.ide.rattle.refactoring

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.rattle.resolve.RattleScopes
import com.anthropic.rattle.ide.rattle.types.Access
import com.anthropic.rattle.ide.rattle.types.FloatKind
import com.anthropic.rattle.ide.rattle.types.InferKind
import com.anthropic.rattle.ide.rattle.types.IntKind
import com.anthropic.rattle.ide.rattle.types.RattleTypeInference
import com.anthropic.rattle.ide.rattle.types.Ty
import com.anthropic.rattle.ide.rattle.types.TyFolder
import com.anthropic.rattle.ide.rattle.types.superFold
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.util.PsiTreeUtil

/** Visibility choices offered by Rattle refactoring dialogs. */
enum class RattleVisibilityKind(val keyword: String, val label: String) {
    PRIVATE("", "private"),
    PUB("pub", "pub"),
    PUB_CRATE("pub(crate)", "pub(crate)"),
    PUB_SUPER("pub(super)", "pub(super)");

    override fun toString(): String = label

    companion object {
        fun fromPsi(visibility: RattleVisibility?): RattleVisibilityKind {
            val text = visibility?.text?.replace(Regex("\\s+"), "") ?: return PRIVATE
            return when (text) {
                "pub" -> PUB
                "pub(crate)" -> PUB_CRATE
                "pub(super)" -> PUB_SUPER
                else -> PUB
            }
        }
    }
}

internal object RattleRefactoringUtils {
    private val validator = RattleNamesValidator()

    fun isValidIdentifier(name: String): Boolean = validator.isIdentifier(name, null)

    /**
     * Renders [ty] into valid Rattle type syntax for a function signature, replacing unconstrained numeric
     * inference variables (`{integer}` / `{float}`) with `i32` / `f64`, and returning null if any part of
     * the type is unknown or cannot be written in a signature.
     */
    fun renderTypeForSignature(ty: Ty?, place: PsiElement): String? {
        if (ty == null) return null
        var hasUnknown = false
        val folder = object : TyFolder() {
            override fun fold(ty: Ty): Ty = when (ty) {
                is Ty.Unknown -> {
                    hasUnknown = true
                    ty
                }
                is Ty.Infer -> when (ty.kind) {
                    InferKind.INTEGER -> Ty.Int(IntKind.I32)
                    InferKind.FLOAT -> Ty.Float(FloatKind.F64)
                    InferKind.GENERAL -> {
                        hasUnknown = true
                        ty
                    }
                }
                is Ty.Closure, is Ty.FnDef -> {
                    hasUnknown = true
                    ty
                }
                else -> ty.superFold(this)
            }
        }
        val resolved = folder.fold(ty)
        if (hasUnknown) return null
        val rendered = RattleTypeInference.render(resolved, place)
        if (rendered.contains("{unknown}") || rendered.contains("{integer}") || rendered.contains("{float}")) return null
        return rendered
    }

    /** True for types that are trivially `Copy` in Rattle (primitives, shared references, raw pointers, fn pointers, tuples of Copy). */
    fun isCopyType(ty: Ty): Boolean = when (ty) {
        is Ty.Bool, is Ty.Char, is Ty.Int, is Ty.Float, is Ty.Never, is Ty.RawPtr, is Ty.FnPtr -> true
        is Ty.Ref -> ty.access == Access.SHARED
        is Ty.Tuple -> ty.elements.all(::isCopyType)
        is Ty.Array -> isCopyType(ty.element)
        is Ty.Infer -> ty.kind == InferKind.INTEGER || ty.kind == InferKind.FLOAT
        else -> false
    }

    /** Leading horizontal whitespace on the line where [element] starts. */
    fun lineIndentOf(element: PsiElement): String {
        val fileText = element.containingFile?.text ?: return ""
        val start = element.textRange.startOffset
        var lineStart = start
        while (lineStart > 0 && fileText[lineStart - 1] != '\n') lineStart--
        var indentEnd = lineStart
        while (indentEnd < start && (fileText[indentEnd] == ' ' || fileText[indentEnd] == '\t')) indentEnd++
        return fileText.substring(lineStart, indentEnd)
    }

    /** Dedents a multi-line snippet by its common leading indent and re-indents every line by [targetIndent]. */
    fun reindentLines(text: String, targetIndent: String): String {
        val lines = text.lines()
        if (lines.isEmpty()) return ""
        val nonBlank = lines.filter { it.isNotBlank() }
        val commonIndent = nonBlank.minOfOrNull { line -> line.takeWhile { it == ' ' || it == '\t' }.length } ?: 0
        return lines.joinToString("\n") { line ->
            if (line.isBlank()) ""
            else targetIndent + line.drop(commonIndent.coerceAtMost(line.takeWhile { it == ' ' || it == '\t' }.length))
        }
    }

    /** Converts `CamelCase` or `PascalCase` into `snake_case`. */
    fun toSnakeCase(name: String): String {
        val clean = name.removePrefix("r#").trim('_')
        if (clean.isEmpty()) return ""
        val out = StringBuilder(clean.length + 4)
        for (i in clean.indices) {
            val ch = clean[i]
            if (ch.isUpperCase()) {
                val prevLower = i > 0 && clean[i - 1].isLowerCase()
                val nextLower = i > 0 && i + 1 < clean.length && clean[i - 1].isUpperCase() && clean[i + 1].isLowerCase()
                if (prevLower || nextLower) out.append('_')
                out.append(ch.lowercaseChar())
            } else if (ch.isLetterOrDigit() || ch == '_') {
                out.append(ch)
            }
        }
        return out.toString().trim('_')
    }

    /** Names currently declared at [anchor] plus any bindings declared inside the same enclosing block. */
    fun collectOccupiedLocalNames(anchor: PsiElement): Set<String> {
        val occupied = LinkedHashSet<String>()
        RattleScopes.processDeclarations(anchor) { name, decl ->
            if (decl is RattlePatBinding || decl is RattleSelfParam) occupied += name
            true
        }
        val block = PsiTreeUtil.getParentOfType(anchor, RattleBlock::class.java, false)
        if (block != null) {
            for (binding in PsiTreeUtil.findChildrenOfType(block, RattlePatBinding::class.java)) {
                binding.name?.let { occupied += it }
            }
        }
        return occupied
    }

    /** Returns [base] if unused, otherwise `base1`, `base2`, ... */
    fun uniqueName(base: String, occupied: Set<String>): String {
        val normalized = base.takeIf { isValidIdentifier(it) } ?: "value"
        if (normalized !in occupied) return normalized
        var n = 1
        while ("$normalized$n" in occupied) n++
        return "$normalized$n"
    }

    /** Suggests idiomatic snake_case variable names for [expr], guaranteed not to collide with locals at [anchor]. */
    fun suggestVariableNames(expr: RattleExpr, anchor: PsiElement): List<String> {
        val occupied = collectOccupiedLocalNames(anchor)
        val raw = LinkedHashSet<String>()

        fun addCandidate(name: String?) {
            val snake = name?.let(::toSnakeCase)?.takeIf { it.isNotEmpty() && isValidIdentifier(it) } ?: return
            raw += snake
        }

        when (expr) {
            is RattleFieldExpr -> addCandidate(expr.fieldName)
            is RattleMethodCallExpr -> {
                val method = expr.methodName
                if (method != null) {
                    val stripped = method
                        .removePrefix("get_")
                        .removePrefix("to_")
                        .removePrefix("as_")
                        .removePrefix("into_")
                        .removePrefix("compute_")
                        .removePrefix("calc_")
                        .removePrefix("find_")
                    if (stripped != method && stripped.isNotEmpty()) addCandidate(stripped)
                    addCandidate(method)
                }
            }
            is RattleCallExpr -> {
                val calleePath = (expr.callee as? RattlePathExpr)?.path
                val fnName = calleePath?.referenceName
                if (fnName != null) {
                    if (fnName in setOf("new", "default", "from", "with_capacity", "empty", "zero", "one")) {
                        addCandidate(calleePath.qualifier?.referenceName)
                    } else {
                        val stripped = fnName.removePrefix("get_").removePrefix("make_").removePrefix("create_").removePrefix("build_")
                        if (stripped != fnName && stripped.isNotEmpty()) addCandidate(stripped)
                        addCandidate(fnName)
                    }
                }
            }
            is RattleStructLiteral -> addCandidate(expr.path?.referenceName)
            is RattlePathExpr -> addCandidate(expr.path?.referenceName)
            is RattleIndexExpr -> {
                val baseName = (expr.base as? RattlePathExpr)?.path?.referenceName
                if (baseName != null && baseName.endsWith("s") && baseName.length > 2) {
                    addCandidate(baseName.dropLast(1))
                } else {
                    addCandidate("item")
                }
            }
        }

        // Also suggest from inferred type name
        val ty = RattleTypeInference.typeOf(expr)
        val rendered = renderTypeForSignature(ty, expr)
        if (rendered != null) {
            val cleanType = rendered.removePrefix("&mut ").removePrefix("&").substringBefore('<').substringAfterLast("::")
            when (cleanType) {
                "bool" -> addCandidate("flag")
                "str", "String" -> addCandidate("text")
                "usize", "isize" -> addCandidate("count")
                else -> if (cleanType.firstOrNull()?.isUpperCase() == true) addCandidate(cleanType)
            }
        }

        raw += "value"
        return raw.map { uniqueName(it, occupied) }.distinct()
    }

    /** Updates or inserts/removes visibility on [fn]. */
    fun applyVisibility(fn: RattleFnItem, visibility: RattleVisibilityKind) {
        val factory = RattlePsiFactory(fn.project)
        val existing = fn.visibility
        if (visibility == RattleVisibilityKind.PRIVATE) {
            if (existing != null) {
                val next = existing.nextSibling
                if (next is PsiWhiteSpace) {
                    fn.deleteChildRange(existing, next)
                } else {
                    existing.delete()
                }
            }
            return
        }
        val newVis = factory.createVisibility(visibility.keyword) ?: return
        if (existing != null) {
            existing.replace(newVis)
        } else {
            // Insert before the first non-attribute, non-whitespace token (e.g. `const`, `async`, `unsafe`, `fn`)
            var anchor: PsiElement? = fn.firstChild
            while (anchor != null && (anchor is RattleAttribute || anchor is PsiWhiteSpace || anchor.node.elementType in RattleTokenTypes.COMMENTS)) {
                anchor = anchor.nextSibling
            }
            if (anchor != null) {
                val inserted = fn.addBefore(newVis, anchor)
                fn.addAfter(factory.createWhiteSpace(" "), inserted)
            }
        }
    }

    /** True when [fn] is a direct member of a `trait` or of a trait `impl Trait for Type`. */
    fun isTraitOrTraitImplMethod(fn: RattleFnItem): Boolean {
        val holder = (fn.parent as? RattleItemList)?.parent ?: return false
        return holder is RattleTraitItem || (holder is RattleImplItem && holder.traitRef != null)
    }

    /** Enclosing `impl` item when [fn] is directly declared in an `impl { ... }` block. */
    fun enclosingImpl(fn: RattleFnItem): RattleImplItem? =
        (fn.parent as? RattleItemList)?.parent as? RattleImplItem
}
