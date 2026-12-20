package com.anthropic.rattle.ide.rattle.resolve

import com.anthropic.rattle.ide.rattle.RattleLanguage
import com.anthropic.rattle.ide.rattle.macros.ExpansionHooks
import com.anthropic.rattle.ide.rattle.macros.ExpansionPosition
import com.anthropic.rattle.ide.rattle.macros.ExpansionRangeMap
import com.anthropic.rattle.ide.rattle.macros.ExpansionResult
import com.anthropic.rattle.ide.rattle.macros.FragmentRanges
import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.anthropic.rattle.ide.rattle.macros.MacroDefinition
import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.rattle.resolve.defmap.ExpansionData
import com.anthropic.rattle.ide.rattle.resolve.defmap.ItemTarget
import com.anthropic.rattle.ide.rattle.resolve.defmap.ModuleData
import com.anthropic.rattle.ide.rattle.resolve.defmap.RattleDefMap
import com.anthropic.rattle.ide.rattle.resolve.defmap.RattleEngineBackend
import com.anthropic.rattle.ide.rattle.resolve.defmap.TreeSource
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.util.CachedValue
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * What stands behind a file that holds an expansion: where its text is from, and how its places go back to the
 * text of the call. A file of a derive has one too, with the struct or the enum in the place of the call.
 */
internal class ExpansionInfo(
    val file: RattleFile,
    /** The macro call, or the struct or the enum of a derive. */
    val context: PsiElement,
    /** For an expansion that the def map of the crate has: its name there, and the module of its items. */
    val source: TreeSource.Expansion?,
    val module: ModuleData?,
    /** The map between the text of the expansion and the arguments; null where the engine gave none. */
    val rangeMap: ExpansionRangeMap?,
    /** The parts of the text that are one token tree each for a macro that is called in it. */
    val fragments: FragmentRanges,
    /** How many characters stand in the file before the text of the expansion. */
    val prefixLength: Int,
    val textLength: Int,
    /** The macro that wrote it, when that is an element of a block and no item of a def map. */
    val localMacro: RattleMacroDef?,
) {
    /** Where the text that the expansion was made from starts in the file of [context]: the arguments, or the item. */
    val sourceStart: Int
        get() = when (context) {
            is RattleMacroCall -> (context.tokenTree?.textRange?.startOffset ?: context.textRange.startOffset) + 1
            else -> context.textRange.startOffset
        }

    /** The range in the file of [context] that [element] of the expansion was copied from, or null if the macro wrote it. */
    fun sourceRangeOf(element: PsiElement): TextRange? {
        val map = rangeMap ?: return null
        val range = element.textRange
        val start = range.startOffset - prefixLength
        if (start < 0 || start + range.length > textLength) return null
        val mapped = map.mapExpansionRangeToSource(start, start + range.length) ?: return null
        if (!mapped.isInCall) return null
        val from = sourceStart + mapped.offset
        return TextRange(from, from + range.length)
    }

    /** The leaves of the expansion that the text at [offset] of the file of [context] was copied to. */
    fun expandedElementsAt(offset: Int): List<PsiElement> {
        val map = rangeMap ?: return emptyList()
        val places = map.mapCallOffsetToExpansion(offset - sourceStart)
        if (places.isEmpty()) return emptyList()
        return places.toList().mapNotNull { file.findElementAt(it + prefixLength) }
    }

    companion object {
        val KEY: Key<ExpansionInfo> = Key.create("rattle.expansion")

        fun of(file: PsiFile?): ExpansionInfo? = if (file is RattleFile && file.expansionContext != null) file.getUserData(KEY) else null
    }
}

/** The answer of [RattleNameResolution.expansionOf]. */
internal class RattleMacroExpansionImpl(
    override val call: RattleMacroCall,
    val info: ExpansionInfo,
    private val position: RattleMacroContext,
    private val findDefinition: () -> PsiElement?,
) : RattleMacroExpansion {
    override val definition: PsiElement? by lazy(LazyThreadSafetyMode.PUBLICATION, findDefinition)

    override val file: RattleFile get() = info.file

    private val block: RattleBlock? get() = (info.file.expansionWrapper as? RattleFnItem)?.block

    override val items: List<RattleItem> get() = if (position == RattleMacroContext.ITEM) info.file.items else emptyList()

    override val statements: List<RattleStmt> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val block = if (position == RattleMacroContext.STMT) block else null
        if (block == null) {
            emptyList()
        } else {
            val all = block.statements
            val value = block.tailExpr
            if (value == null) all else all.filter { (it as? RattleExprStmt)?.expr !== value }
        }
    }

    override val expr: RattleExpr?
        get() = when (position) {
            RattleMacroContext.EXPR -> (info.file.expansionWrapper as? RattleConstItem)?.expr
            RattleMacroContext.STMT -> block?.tailExpr
            else -> null
        }

    override val typeRef: RattleTypeRef?
        get() = if (position == RattleMacroContext.TYPE) (info.file.expansionWrapper as? RattleTypeAliasItem)?.typeRef else null

    override val pat: RattlePat?
        get() = if (position == RattleMacroContext.PAT) PsiTreeUtil.findChildOfType(info.file.expansionWrapper, RattleLetStmt::class.java)?.pat else null

    override fun expandedElementsAt(offsetInCall: Int): List<PsiElement> = info.expandedElementsAt(offsetInCall)

    override fun sourceRangeOf(element: PsiElement): TextRange? = info.sourceRangeOf(element)
}

/**
 * Makes the PSI of expansions. A call among the items of a module has the text that the def map of its crate
 * recorded, so the items of its file are at the positions that the def map knows. Any other call (in a body, in
 * the braces of an impl or a trait, in the place of a type or a pattern) is expanded when it is asked for, with
 * the macro that its path means at its place.
 */
internal class RattleMacroExpansions(private val project: Project, private val names: RattleNameResolutionImpl) {
    private class MacroSource(val definition: MacroDefinition, val target: ItemTarget?, val local: RattleMacroDef?)

    private val engine: RattleEngineBackend? get() = names.defMapsService.macroBackend as? RattleEngineBackend

    /** An expansion, or why there is none. */
    class Outcome(val expansion: RattleMacroExpansionImpl?, val failure: String?)

    fun expansionOf(call: RattleMacroCall): RattleMacroExpansionImpl? = outcomeOf(call).expansion

    /** What [call] expands to, or the reason that it does not: the macro is not found, or the engine's error. */
    fun outcomeOf(call: RattleMacroCall): Outcome {
        if (call.isProve) return Outcome(null, "`prove!` is ghost code and no macro")
        if (call.tokenTree == null) return Outcome(null, "the call has no arguments yet")
        val ofDefMap = Flag()
        // what a def map recorded changes only with the structure of the project; any other with any text
        val dependencies = {
            if (ofDefMap.isSet) arrayOf<Any>(names.structureTracker) else arrayOf<Any>(PsiModificationTracker.MODIFICATION_COUNT, names.structureTracker)
        }
        return RattleCycles.cached(call, OUTCOME, NEEDS_ITSELF, dependencies) {
            val recorded = recorded(call)
            ofDefMap.isSet = recorded != null
            recorded ?: expand(call)
        }
    }

    /**
     * What the two blocks above share. The platform checks in tests that a kept value is asked for with the
     * same captured context each time, and a local `var` is a box that equals only itself; this one equals
     * any other, since it says nothing before the value is worked out.
     */
    private class Flag {
        var isSet = false
        override fun equals(other: Any?): Boolean = other is Flag
        override fun hashCode(): Int = 0
    }

    /**
     * Whether what [call], a call among statements, expands to can declare a name for the statements around it:
     * a `let`, an item, or a call that may do so in turn, at the top of what a rule writes. Most calls among
     * statements cannot (`assert!`, `println!`), and a walk of scopes leaves those unexpanded.
     */
    fun mayDeclare(call: RattleMacroCall): Boolean {
        val engine = engine ?: return false
        val path = call.path ?: return false
        val definition = macroOf(path, engine)?.definition ?: return false
        return mayDeclare.computeIfAbsent(definition, ::writesDeclarations)
    }

    private val mayDeclare = java.util.Collections.synchronizedMap(java.util.WeakHashMap<MacroDefinition, Boolean>())

    private fun writesDeclarations(definition: MacroDefinition): Boolean {
        for (rule in definition.rules) {
            if (rule.isDerive || rule.builtinName != null) continue
            val body = definition.text.subSequence(rule.bodyRange.first, rule.bodyRange.last + 1)
            val lexer = com.anthropic.rattle.ide.rattle.lexer.RattleLexer()
            lexer.start(body)
            var depth = 0
            var previous: com.intellij.psi.tree.IElementType? = null
            var beforePrevious: com.intellij.psi.tree.IElementType? = null
            // the brackets of a `$( .. )` do not nest what they hold
            val transparent = ArrayList<Boolean>()
            while (true) {
                val type = lexer.tokenType ?: break
                if (type != com.intellij.psi.TokenType.WHITE_SPACE && type !in RattleTokenTypes.COMMENTS) {
                    when {
                        type == RattleTokenTypes.LPAREN || type == RattleTokenTypes.LBRACKET || type == RattleTokenTypes.LBRACE -> {
                            // `name!(..)` at the top is a call that may write a declaration itself
                            if (depth == 1 && previous == RattleTokenTypes.BANG && beforePrevious == RattleTokenTypes.IDENTIFIER) return true
                            val isRepetition = previous == RattleTokenTypes.DOLLAR && type == RattleTokenTypes.LPAREN
                            transparent += isRepetition
                            if (!isRepetition) depth++
                        }
                        type == RattleTokenTypes.RPAREN || type == RattleTokenTypes.RBRACKET || type == RattleTokenTypes.RBRACE -> {
                            if (transparent.isNotEmpty() && !transparent.removeAt(transparent.lastIndex)) depth--
                        }
                        depth == 1 && type in DECLARING -> return true
                        // a variable at the top may stand for statements or items of the caller
                        depth == 1 && previous == RattleTokenTypes.DOLLAR && type == RattleTokenTypes.IDENTIFIER -> {
                            val name = lexer.tokenText
                            val kind = rule.variables.firstOrNull { it.name == name }?.kind
                            if (kind == com.anthropic.rattle.ide.rattle.macros.FragmentKind.STMT || kind == com.anthropic.rattle.ide.rattle.macros.FragmentKind.ITEM ||
                                kind == com.anthropic.rattle.ide.rattle.macros.FragmentKind.TT
                            ) {
                                return true
                            }
                        }
                    }
                    beforePrevious = previous
                    previous = type
                }
                lexer.advance()
            }
        }
        return false
    }

    /** The file of what the derive number [index] adds next to [item], when the def map of the crate has it. */
    fun deriveExpansion(item: RattleItem, index: Int): ExpansionInfo? {
        val files = CachedValuesManager.getCachedValue(item) {
            CachedValueProvider.Result.create(ConcurrentHashMap<Int, ExpansionInfo>(), names.structureTracker)
        }
        files[index]?.let { return it }
        val handle = names.handleOf(item) ?: return null
        val module = names.moduleOf(item) ?: return null
        val data = module.defMap.expansions[TreeSource.Expansion(handle, index)] ?: return null
        val made = ofData(data, item, RattleMacroContext.ITEM)
        return files.putIfAbsent(index, made) ?: made
    }

    /**
     * For a call that the def map expanded: true and its expansion, or true and null if the def map could not
     * expand it. Null for a call that is no item of a module.
     */
    private fun recorded(call: RattleMacroCall): Outcome? {
        val item = call.parent as? RattleMacroItem ?: return null
        val handle = names.handleOf(item) ?: return null
        val module = names.moduleOf(item) ?: return null
        val data = module.defMap.expansions[TreeSource.Expansion(handle)]
        if (data == null) {
            val reason = module.defMap.failedExpansions.firstOrNull { it.derive < 0 && it.site == handle }?.reason
            return Outcome(null, reason ?: "the def map of the crate has no such call")
        }
        val info = ofData(data, call, RattleMacroContext.ITEM)
        return Outcome(RattleMacroExpansionImpl(call, info, RattleMacroContext.ITEM) { data.macro?.let { names.psiOf(it) } }, null)
    }

    private fun ofData(data: ExpansionData, context: PsiElement, position: RattleMacroContext): ExpansionInfo {
        val result = data.result as? ExpansionResult.Expanded
        return makeFile(data.text, context, position, data.source, data.module, result?.rangeMap, result?.fragments ?: FragmentRanges.EMPTY, null)
    }

    private fun expand(call: RattleMacroCall): Outcome {
        val engine = engine ?: return Outcome(null, "no macro engine")
        val path = call.path ?: return Outcome(null, "the call has no path")
        val arguments = call.tokenTree?.contentText ?: return Outcome(null, "the call has no arguments yet")
        val module = names.moduleOf(call) ?: return Outcome(null, "the call stands in no module")
        val macro = macroOf(path, engine) ?: return Outcome(null, "no macro with this name is in scope")
        if (!macro.definition.hasCallRules) return Outcome(null, "the macro has only `derive()` rules")
        val position = call.context
        val where = when (position) {
            RattleMacroContext.ITEM -> ExpansionPosition.ITEMS
            RattleMacroContext.STMT -> ExpansionPosition.STATEMENTS
            RattleMacroContext.EXPR -> ExpansionPosition.EXPRESSION
            RattleMacroContext.TYPE -> ExpansionPosition.TYPE
            RattleMacroContext.PAT -> ExpansionPosition.PATTERN
        }
        // a call that a macro wrote takes the fragments of that macro's text that lie in its arguments
        val outer = ExpansionInfo.of(call.containingFile)
        val fragments = if (outer == null) {
            FragmentRanges.EMPTY
        } else {
            val start = (call.tokenTree?.textRange?.startOffset ?: 0) + 1 - outer.prefixLength
            outer.fragments.slice(start, start + arguments.length)
        }
        val context = engine.context(macro.target, module, names.positionOf(call, module), where, CallHooks(call, module, engine))
        val result = when (val expanded = engine.expander.expand(macro.definition, arguments, context, fragments)) {
            is ExpansionResult.Expanded -> expanded
            is ExpansionResult.Failed -> return Outcome(null, expanded.error.message)
        }
        val info = makeFile(result.text, call, position, null, null, result.rangeMap, result.fragments, macro.local)
        return Outcome(RattleMacroExpansionImpl(call, info, position) { macro.local ?: macro.target?.let { names.psiOf(it) } }, null)
    }

    /** The macro that the path of a call means where it stands: a `macro_rules!` of a def map, or one of a block. */
    private fun macroOf(path: RattlePath, engine: RattleEngineBackend): MacroSource? {
        when (val found = names.scoped(path)) {
            is RattleNameResolutionImpl.Scoped.Def -> {
                val target = found.bindings.firstNotNullOfOrNull { binding -> binding.target as? ItemTarget } ?: return null
                val definition = engine.definitionOf(target) ?: return null
                return MacroSource(definition, target, null)
            }
            is RattleNameResolutionImpl.Scoped.Local -> {
                val written = found.elements.firstNotNullOfOrNull { it as? RattleMacroDef } ?: return null
                val definition = localDefinition(written, engine) ?: return null
                return MacroSource(definition, null, written)
            }
            else -> return null
        }
    }

    /** The rules of a `macro_rules!` that is no item of a def map: one in a block, or among the items of an impl. */
    private fun localDefinition(written: RattleMacroDef, engine: RattleEngineBackend): MacroDefinition? =
        CachedValuesManager.getCachedValue(written) {
            val rules = written.tokenTree?.text
            val helpers = written.attributes.flatMap { it.macroDeriveAttributes }
            CachedValueProvider.Result.create(rules?.let { engine.parse(it, helpers) }, PsiModificationTracker.MODIFICATION_COUNT)
        }

    /**
     * Parses [text] where a call in the place [position] stands: items as they are, and anything else inside an
     * item that gives it its place.
     */
    private fun makeFile(
        text: String,
        context: PsiElement,
        position: RattleMacroContext,
        source: TreeSource.Expansion?,
        module: ModuleData?,
        rangeMap: ExpansionRangeMap?,
        fragments: FragmentRanges,
        localMacro: RattleMacroDef?,
    ): ExpansionInfo {
        val prefix = when (position) {
            RattleMacroContext.ITEM -> ""
            RattleMacroContext.STMT -> "fn f() {\n"
            RattleMacroContext.EXPR -> "const _: () = "
            RattleMacroContext.TYPE -> "type T = "
            RattleMacroContext.PAT -> "fn f() { let "
        }
        val suffix = when (position) {
            RattleMacroContext.ITEM -> ""
            RattleMacroContext.STMT -> "\n}"
            RattleMacroContext.EXPR, RattleMacroContext.TYPE -> "\n;"
            RattleMacroContext.PAT -> "\n; }"
        }
        val file = PsiFileFactory.getInstance(project).createFileFromText("expansion.rt", RattleLanguage, prefix + text + suffix, false, false) as RattleFile
        file.expansionContext = context
        if (position != RattleMacroContext.ITEM) file.expansionWrapper = file.items.firstOrNull()
        val info = ExpansionInfo(file, context, source, module, rangeMap, fragments, prefix.length, text.length, localMacro)
        file.putUserData(ExpansionInfo.KEY, info)
        return info
    }

    /** What the built-in macros that ask where they are get for a call in the PSI. */
    private inner class CallHooks(private val call: RattleMacroCall, private val module: ModuleData, private val engine: RattleEngineBackend) : ExpansionHooks {
        /** The call in the source that led to this one. */
        private val origin: PsiElement by lazy(LazyThreadSafetyMode.NONE) {
            var element: PsiElement = call
            while (true) element = (element.containingFile as? RattleFile)?.expansionContext ?: break
            element
        }

        override fun file(): String? = origin.containingFile?.originalFile?.virtualFile?.path

        override fun line(): Int? = lineAndColumn()?.first

        override fun column(): Int? = lineAndColumn()?.second

        private fun lineAndColumn(): Pair<Int, Int>? {
            val text = origin.containingFile?.viewProvider?.contents ?: return null
            val offset = origin.textRange.startOffset
            if (offset > text.length) return null
            var line = 1
            var lineStart = 0
            for (index in 0 until offset) {
                if (text[index] == '\n') {
                    line++
                    lineStart = index + 1
                }
            }
            return Pair(line, offset - lineStart + 1)
        }

        override fun modulePath(): String = module.pathText

        override fun includeStr(path: String): String? {
            val folder = origin.containingFile?.originalFile?.virtualFile?.parent ?: return null
            val file = folder.findFileByRelativePath(path) ?: return null
            return try {
                VfsUtilCore.loadText(file)
            } catch (_: IOException) {
                null
            }
        }

        override fun resolveMacro(path: String): MacroDefinition? = engine.definitionAt(module, path, names.positionOf(call, module))
    }

    companion object {
        /** The tokens that start a declaration where a statement stands. */
        private val DECLARING = com.intellij.psi.tree.TokenSet.create(
            RattleTokenTypes.KW_LET, RattleTokenTypes.KW_FN, RattleTokenTypes.KW_STRUCT, RattleTokenTypes.KW_ENUM, RattleTokenTypes.KW_TRAIT,
            RattleTokenTypes.KW_IMPL, RattleTokenTypes.KW_MOD, RattleTokenTypes.KW_USE, RattleTokenTypes.KW_CONST, RattleTokenTypes.KW_STATIC,
            RattleTokenTypes.KW_TYPE, RattleTokenTypes.KW_EXTERN, RattleTokenTypes.KW_PUB,
        )
        private val OUTCOME: Key<CachedValue<Outcome>> = Key.create("rattle.names.expansion")
        private val NEEDS_ITSELF = Outcome(null, "the expansion needs itself")

        /** The name that stands for `$crate` in the text of an expansion, for a reader of that text. */
        fun isDollarCrate(name: String): Boolean = name.startsWith(RattleDefMap.DOLLAR_CRATE_PREFIX)
    }
}
