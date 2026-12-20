package com.anthropic.rattle.ide.rattle.resolve.defmap

import com.anthropic.rattle.ide.rattle.macros.BuiltinDerives
import com.anthropic.rattle.ide.rattle.macros.ExpansionContext
import com.anthropic.rattle.ide.rattle.macros.ExpansionHooks
import com.anthropic.rattle.ide.rattle.macros.ExpansionPosition
import com.anthropic.rattle.ide.rattle.macros.ExpansionResult
import com.anthropic.rattle.ide.rattle.macros.FragmentKind
import com.anthropic.rattle.ide.rattle.macros.FragmentParser
import com.anthropic.rattle.ide.rattle.macros.FragmentRanges
import com.anthropic.rattle.ide.rattle.macros.MacroConfiguration
import com.anthropic.rattle.ide.rattle.macros.MacroDefinition
import com.anthropic.rattle.ide.rattle.macros.MacroExpander
import com.anthropic.rattle.ide.rattle.parser.RattleFragmentKind
import com.anthropic.rattle.ide.rattle.parser.RattleFragments
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import java.io.IOException

/**
 * Tells the macro engine where a fragment ends by parsing it with the parser of the plugin, so that `$e:expr`
 * takes what the grammar says is an expression. A fragment that does not parse is "no fragment": the parser
 * does not tell a wrong start from an error further on.
 */
object RattlePsiFragmentParser : FragmentParser {
    override fun open(text: CharSequence): FragmentParser.Session {
        var session: RattleFragments.Session? = null
        return FragmentParser.Session { kind, offset ->
            val probes = session ?: RattleFragments.Session(text).also { session = it }
            val end = probes.fragmentEnd(offset, kindOf(kind))
            if (end < 0) FragmentParser.NO_FRAGMENT else end
        }
    }

    private fun kindOf(kind: FragmentKind): RattleFragmentKind = when (kind) {
        FragmentKind.BLOCK -> RattleFragmentKind.BLOCK
        FragmentKind.EXPR -> RattleFragmentKind.EXPR
        FragmentKind.IDENT -> RattleFragmentKind.IDENT
        FragmentKind.ITEM -> RattleFragmentKind.ITEM
        FragmentKind.LIFETIME -> RattleFragmentKind.LIFETIME
        FragmentKind.LITERAL -> RattleFragmentKind.LITERAL
        FragmentKind.META -> RattleFragmentKind.META
        FragmentKind.PAT -> RattleFragmentKind.PAT
        FragmentKind.PAT_PARAM -> RattleFragmentKind.PAT_NO_TOP_ALT
        FragmentKind.PATH -> RattleFragmentKind.PATH
        FragmentKind.STMT -> RattleFragmentKind.STMT
        FragmentKind.TT -> RattleFragmentKind.TT
        FragmentKind.TY -> RattleFragmentKind.TYPE
        FragmentKind.VIS -> RattleFragmentKind.VIS
    }
}

/**
 * The engine of package `macros` behind the collector and behind the expansions of the PSI: it reads the rules
 * of a `macro_rules!` once for each def map, and gives each call the context that its module has.
 */
class RattleEngineBackend : RattleMacroBackend {
    val expander = MacroExpander(RattlePsiFragmentParser)

    /** The rules of [macro] as the engine reads them, or null if they are malformed. */
    fun definitionOf(macro: ItemTarget): MacroDefinition? {
        val owner = macro.owner.defMap
        owner.parsedMacros[macro.handle]?.let { return it as? MacroDefinition }
        val item = owner.treeItem(macro.handle) as? TreeMacroDef ?: return null
        val parsed = parse(item.rulesText, item.attrs.macroDeriveAttributes ?: emptyList())
        owner.parsedMacros[macro.handle] = parsed ?: MALFORMED
        return parsed
    }

    fun parse(rulesText: String, helperAttributes: List<String>): MacroDefinition? =
        (MacroDefinition.parse(rulesText, helperAttributes) as? MacroDefinition.ParseResult.Parsed)?.definition

    /** The name that stands for `$crate` of the crate of [macro] in what it writes. */
    fun dollarCrate(macro: ItemTarget): String = RattleDefMap.DOLLAR_CRATE_PREFIX + macro.owner.defMap.number

    /** What a call in [module] at [position] of the crate's text is given, apart from its arguments. */
    fun context(macro: ItemTarget?, module: ModuleData, position: IntArray?, where: ExpansionPosition, hooks: ExpansionHooks? = null): ExpansionContext =
        ExpansionContext(
            crateReplacement = macro?.let(::dollarCrate) ?: "crate",
            position = where,
            configuration = configurationOf(module.defMap),
            hooks = hooks ?: ModuleHooks(module, position),
        )

    private fun configurationOf(defMap: RattleDefMap): MacroConfiguration = MacroConfiguration(
        tests = true,
        features = defMap.features,
        debugAssertions = defMap.debugAssertions,
        // the compiler refuses any condition but `test` in a `.rt` file; here the condition is answered
        allowsAnyCondition = true,
        environment = defMap.environment,
    )

    override fun expand(request: MacroRequest): MacroOutcome {
        val definition = definitionOf(request.macro) ?: return MacroOutcome.Failed("the rules of the macro are malformed")
        val context = context(request.macro, request.module, request.position, ExpansionPosition.ITEMS)
        val result = if (request.isDerive) {
            if (!definition.hasDeriveRules) return MacroOutcome.Failed("the macro has no `derive()` rule")
            expander.expandDerive(definition, request.input, context)
        } else {
            val outer = request.outer?.result as? ExpansionResult.Expanded
            val fragments = if (outer == null || request.argumentsOffset < 0) {
                FragmentRanges.EMPTY
            } else {
                outer.fragments.slice(request.argumentsOffset, request.argumentsOffset + request.input.length)
            }
            expander.expand(definition, request.input, context, fragments)
        }
        return when (result) {
            is ExpansionResult.Expanded -> MacroOutcome.Expanded(result.text, result)
            is ExpansionResult.Failed -> MacroOutcome.Failed(result.error.message)
        }
    }

    override fun hasDeriveRules(macro: ItemTarget, definition: TreeMacroDef): Boolean = definitionOf(macro)?.hasDeriveRules == true

    override fun builtinDerive(traitName: String, itemText: String, module: ModuleData): MacroOutcome.Expanded? {
        // the crate that has the prelude of the language has the traits that the compiler derives
        val core = module.defMap.prelude?.defMap
        val options = if (core == null) {
            BuiltinDerives.Options.DEFAULT
        } else {
            val root = RattleDefMap.DOLLAR_CRATE_PREFIX + core.number
            BuiltinDerives.Options(traitPath = traitPath(core, traitName, root), corePath = root)
        }
        val written = BuiltinDerives.expand(traitName, itemText, options) ?: return null
        return MacroOutcome.Expanded(written.text, written)
    }

    override fun traitDerive(traitPath: String, itemText: String): MacroOutcome.Expanded? {
        val written = BuiltinDerives.expandFor(traitPath, itemText) ?: return null
        return MacroOutcome.Expanded(written.text, written)
    }

    /** The path of the library's trait called [name] from the root of `core`, which [root] stands for. */
    private fun traitPath(core: RattleDefMap, name: String, root: String): String? {
        val trait = core.langItems.values.firstNotNullOfOrNull { target -> (target as? ItemTarget)?.takeIf { it.kind == ItemKind.TRAIT && it.name == name } }
            ?: core.prelude?.get(Namespace.TYPES, name)?.firstNotNullOfOrNull { binding -> (binding.target as? ItemTarget)?.takeIf { it.kind == ItemKind.TRAIT } }
            ?: return null
        val names = ArrayList<String>()
        var module: ModuleData? = trait.owner
        while (module != null && module.parent != null) {
            names += module.name
            module = module.parent
        }
        names.reverse()
        return (listOf(root) + names + name).joinToString("::")
    }

    /** What the built-in macros that ask where they are get for a call among the items of [module]. */
    private inner class ModuleHooks(private val module: ModuleData, private val position: IntArray?) : ExpansionHooks {
        override fun file(): String? = fileOf(module)?.path

        override fun modulePath(): String = module.pathText

        override fun includeStr(path: String): String? {
            val file = fileOf(module)?.parent?.findFileByRelativePath(path) ?: return null
            return try {
                VfsUtilCore.loadText(file)
            } catch (_: IOException) {
                null
            }
        }

        override fun resolveMacro(path: String): MacroDefinition? = definitionAt(module, path, position)
    }

    /** The macro that a path written as text, such as `concat` or `a::b`, means in [module]. */
    fun definitionAt(module: ModuleData, path: String, position: IntArray?): MacroDefinition? {
        val isAbsolute = path.startsWith("::")
        val segments = path.removePrefix("::").split("::").map { it.trim() }.filter { it.isNotEmpty() }
        if (segments.isEmpty()) return null
        val macro = RattleNameLookup.resolveMacro(module, TreePath(segments, isAbsolute), position) ?: return null
        return definitionOf(macro)
    }

    private fun fileOf(module: ModuleData): VirtualFile? {
        var current: ModuleData? = module
        while (current != null) {
            current.file?.let { return it }
            current = current.parent
        }
        return null
    }

    private companion object {
        val MALFORMED = Any()
    }
}
