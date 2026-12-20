package com.anthropic.rattle.ide.antt.completion

import com.anthropic.rattle.ide.antt.AnTTLanguage
import com.anthropic.rattle.ide.antt.index.AnTTDeclarationIndex
import com.anthropic.rattle.ide.antt.navigation.AnTTReference
import com.anthropic.rattle.ide.antt.psi.AnTTFile
import com.intellij.codeInsight.completion.*
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.openapi.progress.ProgressManager
import com.intellij.patterns.PlatformPatterns
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.ProcessingContext

class AnTTCompletionContributor : CompletionContributor() {
    init {
        extend(
            CompletionType.BASIC,
            PlatformPatterns.psiElement().withLanguage(AnTTLanguage),
            object : CompletionProvider<CompletionParameters>() {
                override fun addCompletions(
                    parameters: CompletionParameters,
                    context: ProcessingContext,
                    result: CompletionResultSet,
                ) {
                    val seen = hashSetOf<String>()

                    for (kw in KEYWORDS) {
                        if (seen.add(kw)) {
                            result.addElement(LookupElementBuilder.create(kw).bold())
                        }
                    }

                    // Convenient Unicode symbol completions
                    for ((symbol, alias) in UNICODE_SYMBOLS) {
                        result.addElement(
                            LookupElementBuilder.create(symbol)
                                .withLookupString(alias)
                                .withTypeText("AnTT symbol ($alias)"),
                        )
                    }

                    val file = parameters.originalFile as? AnTTFile
                    if (file != null) {
                        for (decl in file.namedDeclarations()) {
                            val name = decl.name ?: continue
                            if (seen.add(name)) {
                                result.addElement(
                                    LookupElementBuilder.create(decl, name)
                                        .withIcon(decl.presentationIcon())
                                        .withTypeText(decl.kindLabel()),
                                )
                            }
                        }
                    }

                    // Declarations of the other files: the index gives the names, and only those that match
                    // what is typed are looked up. Loading every file here would stall on a large project.
                    val matcher = result.prefixMatcher
                    if (matcher.prefix.isEmpty()) return
                    val project = parameters.position.project
                    val names = ArrayList<String>()
                    AnTTDeclarationIndex.processAllNames(
                        { name ->
                            ProgressManager.checkCanceled()
                            if (name !in seen && matcher.prefixMatches(name)) names += name
                            names.size < MAX_PROJECT_NAMES
                        },
                        GlobalSearchScope.projectScope(project),
                        null,
                    )
                    for (name in names) {
                        val decl = AnTTReference.findProjectNamedDeclarations(project, name).firstOrNull() ?: continue
                        if (seen.add(name)) {
                            result.addElement(
                                LookupElementBuilder.create(decl, name)
                                    .withIcon(decl.presentationIcon())
                                    .withTypeText(decl.containingFile?.name ?: decl.kindLabel()),
                            )
                        }
                    }
                    if (names.size >= MAX_PROJECT_NAMES) result.restartCompletionOnAnyPrefixChange()
                }
            },
        )
    }

    companion object {
        /** More matches than this are not listed; typing another character narrows them down. */
        private const val MAX_PROJECT_NAMES = 200

        private val KEYWORDS = listOf(
            "from", "use", "pub", "mod", "module", "where", "data", "record", "abbrev",
            "unfoldable", "axiom", "ruleset", "mutual", "deriving", "open", "unfold",
            "unfolding", "let", "in", "do", "elim", "as", "instance", "instances",
            "pattern", "infix", "infixl", "infixr", "Type", "coe", "fcoe", "tcoe",
            "hcom", "com", "refl", "subst", "omega", "grind", "absurd",
        )

        private val UNICODE_SYMBOLS = listOf(
            "→" to "to",
            "↦" to "mapsto",
            "×" to "times",
            "λ" to "lambda",
            "≡" to "equiv",
            "≤" to "le",
            "≥" to "ge",
            "∙" to "trans",
            "⊎" to "sum",
            "∷" to "cons",
            "ℕ" to "Nat",
            "ℤ" to "Int",
            "𝕀" to "Interval",
            "𝔽" to "Cofib",
        )
    }
}
