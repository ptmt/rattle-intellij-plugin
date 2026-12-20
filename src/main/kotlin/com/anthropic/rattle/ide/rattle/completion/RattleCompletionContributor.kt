package com.anthropic.rattle.ide.rattle.completion

import com.intellij.psi.util.PsiTreeUtil
import com.anthropic.rattle.ide.rattle.types.RattleTypeInference
import com.anthropic.rattle.ide.rattle.types.RattleMemberVariant
import com.anthropic.rattle.ide.rattle.psi.RattlePath
import com.anthropic.rattle.ide.rattle.psi.RattleNamedElement
import com.anthropic.rattle.ide.rattle.psi.RattleMethodCallExpr
import com.anthropic.rattle.ide.rattle.psi.RattleFieldExpr
import com.anthropic.rattle.ide.rattle.psi.RattleExpr
import com.anthropic.rattle.ide.RattleIcons
import com.anthropic.rattle.ide.rattle.RattleLanguage
import com.anthropic.rattle.ide.rattle.index.RattleDeclarationIndex
import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.anthropic.rattle.ide.rattle.navigation.RattleReference
import com.anthropic.rattle.ide.rattle.resolve.RattleNameResolutionImpl
import com.intellij.codeInsight.completion.*
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.openapi.progress.ProgressManager
import com.intellij.patterns.PlatformPatterns
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.ProcessingContext

class RattleCompletionContributor : CompletionContributor() {
    init {
        extend(
            CompletionType.BASIC,
            PlatformPatterns.psiElement().withLanguage(RattleLanguage),
            object : CompletionProvider<CompletionParameters>() {
                override fun addCompletions(
                    parameters: CompletionParameters,
                    context: ProcessingContext,
                    result: CompletionResultSet,
                ) {
                    val seen = hashSetOf<String>()
                    val names = RattleNameResolutionImpl.getInstance(parameters.position.project)

                    // After `.`: the fields and the methods of the type of what stands before it, and nothing else.
                    // Where the type is not known, the names below are all that there is to offer.
                    val receiver = receiverBefore(parameters)
                    if (receiver != null) {
                        val offered = RattleTypeInference.variantsAfterDot(receiver)
                        for (variant in offered) if (seen.add(variant.name)) result.addElement(lookup(variant))
                        if (offered.isNotEmpty()) return
                    }

                    // After `::`: the names that the module, the enum, the trait or the impl before it has, and nothing else
                    val members = names.membersForCompletion(parameters.position)
                    if (members != null) {
                        // What the types know of a type before the `::`: its variants, and the members of its
                        // impls and of the traits that it has.
                        (parameters.position.parent as? RattlePath)?.let { path ->
                            for (variant in RattleTypeInference.variantsAfterColons(path)) if (seen.add(variant.name)) result.addElement(lookup(variant))
                        }
                        for ((name, kind) in members) {
                            if (seen.add(name)) result.addElement(LookupElementBuilder.create(name).withIcon(iconOf(kind)).withTypeText(kind))
                        }
                        return
                    }

                    // Contract & verification keywords
                    for (kw in CONTRACT_COMPLETIONS) {
                        if (seen.add(kw)) {
                            result.addElement(
                                LookupElementBuilder.create(kw)
                                    .bold()
                                    .withIcon(RattleIcons.TOOL)
                                    .withTypeText("contract"),
                            )
                        }
                    }

                    // Standard Rattle keywords
                    for (kw in STANDARD_KEYWORDS) {
                        if (seen.add(kw)) {
                            result.addElement(LookupElementBuilder.create(kw).bold())
                        }
                    }

                    // Primitive types
                    for (prim in RattleTokenTypes.PRIMITIVE_TYPES) {
                        if (seen.add(prim)) {
                            result.addElement(
                                LookupElementBuilder.create(prim).withTypeText("primitive"),
                            )
                        }
                    }

                    // What is in scope where the caret stands: parameters, bindings of patterns, type parameters
                    for (local in RattleReference.findVisibleLocals(parameters.position)) {
                        val name = local.name ?: continue
                        if (seen.add(name)) {
                            result.addElement(
                                LookupElementBuilder.create(local, name)
                                    .withIcon(local.presentationIcon())
                                    .withTypeText(local.kindLabel()),
                            )
                        }
                    }

                    // What the module has in scope: its items, its imports, what its globs bring, the crates that
                    // it can name, and the preludes. The def map of the crate has the names; no file is parsed.
                    for ((name, kind) in names.namesForCompletion(parameters.originalFile.findElementAt(parameters.offset) ?: parameters.originalFile)) {
                        if (seen.add(name)) result.addElement(LookupElementBuilder.create(name).withIcon(iconOf(kind)).withTypeText(kind))
                    }

                    // Items that are not in scope, by their names alone: the index gives the names, and only those
                    // that match what is typed are looked up. They come last, and each shows the file that has it,
                    // since a path or an import is still to be written for it.
                    val matcher = result.prefixMatcher
                    if (matcher.prefix.isEmpty()) return
                    val project = parameters.position.project
                    val unscoped = ArrayList<String>()
                    RattleDeclarationIndex.processAllNames(
                        { name ->
                            ProgressManager.checkCanceled()
                            if (name !in seen && matcher.prefixMatches(name)) unscoped += name
                            unscoped.size < MAX_PROJECT_NAMES
                        },
                        GlobalSearchScope.projectScope(project),
                        null,
                    )
                    for (name in unscoped) {
                        val item = RattleReference.findProjectNamedElements(project, name).firstOrNull() ?: continue
                        if (seen.add(name)) {
                            result.addElement(
                                LookupElementBuilder.create(item, name)
                                    .withIcon(item.presentationIcon())
                                    .withTypeText(item.containingFile?.name ?: item.kindLabel()),
                            )
                        }
                    }
                    if (unscoped.size >= MAX_PROJECT_NAMES) result.restartCompletionOnAnyPrefixChange()
                }
            },
        )
    }

    /**
     * The expression before the `.` that the caret stands after, in the file as it is: the file that
     * completion works on is a copy with a name put at the caret, and types are kept for the real one.
     */
    private fun receiverBefore(parameters: CompletionParameters): RattleExpr? {
        val receiver = when (val member = parameters.position.parent) {
            is RattleFieldExpr -> member.receiver
            is RattleMethodCallExpr -> member.receiver
            else -> null
        } ?: return null
        if (receiver.textRange.endOffset > parameters.offset) return null
        val range = receiver.textRange
        return PsiTreeUtil.findElementOfClassAtRange(parameters.originalFile, range.startOffset, range.endOffset, RattleExpr::class.java)
    }

    private fun lookup(variant: RattleMemberVariant): LookupElementBuilder {
        val element = variant.element as? RattleNamedElement
        var lookup = if (element != null) LookupElementBuilder.create(element, variant.name).withIcon(element.presentationIcon()) else LookupElementBuilder.create(variant.name)
        variant.tail?.let { lookup = lookup.withTailText(it, true) }
        variant.type?.let { lookup = lookup.withTypeText(it) }
        return lookup
    }

    private fun iconOf(kind: String): javax.swing.Icon = when (kind) {
        "function" -> com.intellij.icons.AllIcons.Nodes.Function
        "struct" -> com.intellij.icons.AllIcons.Nodes.Class
        "enum" -> com.intellij.icons.AllIcons.Nodes.Enum
        "trait" -> com.intellij.icons.AllIcons.Nodes.Interface
        "type" -> com.intellij.icons.AllIcons.Nodes.Type
        "const", "variant" -> com.intellij.icons.AllIcons.Nodes.Constant
        "static" -> com.intellij.icons.AllIcons.Nodes.Field
        "macro" -> com.intellij.icons.AllIcons.Nodes.Template
        "impl" -> com.intellij.icons.AllIcons.Nodes.ClassInitializer
        else -> com.intellij.icons.AllIcons.Nodes.Package
    }

    companion object {
        /** More matches than this are not listed; typing another character narrows them down. */
        private const val MAX_PROJECT_NAMES = 200

        private val CONTRACT_COMPLETIONS = listOf("requires", "ensures", "always", "panics_only_if", "total_if", "spec", "ghost", "prove!")
        private val STANDARD_KEYWORDS = listOf(
            "fn", "pub", "struct", "enum", "trait", "impl", "mod", "use", "type", "const", "static",
            "let", "mut", "if", "else", "match", "loop", "while", "for", "in", "return", "break",
            "continue", "where", "as", "unsafe", "async", "await", "extern", "ref", "move", "dyn",
            "crate", "super", "self", "Self", "true", "false",
        )
    }
}
