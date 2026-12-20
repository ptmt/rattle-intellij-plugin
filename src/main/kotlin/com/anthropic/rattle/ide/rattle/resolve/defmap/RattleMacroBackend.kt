package com.anthropic.rattle.ide.rattle.resolve.defmap

/** What the collector asks of the macro engine for one call among items or one derive. */
class MacroRequest(
    /** The `macro_rules!` that the path of the call means. */
    val macro: ItemTarget,
    /** Its rules with their brackets, and the names of its `#[macro_derive(attributes(..))]`. */
    val rulesText: String,
    val helperAttributes: List<String>,
    /** True for a `#[derive(..)]`: [input] is then the text of the struct or the enum, and the `derive()` rules apply. */
    val isDerive: Boolean,
    /** What stands between the brackets of the call. */
    val input: String,
    /** The module of the call. */
    val module: ModuleData,
    /**
     * For a call that a macro wrote: the expansion that holds it, and where its arguments start in the text of
     * that expansion. The engine takes the fragments of that text that lie in the arguments from there.
     */
    val outer: ExpansionData?,
    val argumentsOffset: Int,
    /** The place of the call in the text of the crate. */
    val position: IntArray?,
)

sealed class MacroOutcome {
    /** [result] is the engine's own result, kept for the PSI of the expansion: its range map and its fragments. */
    class Expanded(val text: String, val result: Any?) : MacroOutcome()

    class Failed(val reason: String) : MacroOutcome()
}

/**
 * The macro engine as the collector sees it. The engine of package `macros` stands behind it
 * ([RattleEngineBackend]); a def map that is built without one expands nothing, and its macro calls are listed
 * as failed.
 */
interface RattleMacroBackend {
    fun expand(request: MacroRequest): MacroOutcome

    /** Whether the macro has `derive()` rules, so that it can stand in a `#[derive(..)]`. */
    fun hasDeriveRules(macro: ItemTarget, definition: TreeMacroDef): Boolean

    /**
     * The impl that the compiler adds for a derive that it has built in (`Clone`, `Copy`, `Default`, `Drop`,
     * `Eq`, `Hash`, `Ord`, `PartialEq`, `PartialOrd`), or null for any other name and for a text that is no
     * struct or enum. "A derive's bare name means the library's trait, even if that isn't in scope."
     */
    fun builtinDerive(traitName: String, itemText: String, module: ModuleData): MacroOutcome.Expanded?

    /**
     * The impl, with no methods, for a derive whose path names a trait and no macro: the compiler derives the
     * library's loose traits this way (`is_derivable` of `compiler/resolve/src/steps/derived.rt`).
     */
    fun traitDerive(traitPath: String, itemText: String): MacroOutcome.Expanded?

    /** Whether the name is one that the compiler derives itself, whatever macros are in scope. */
    fun isBuiltinDerive(traitName: String): Boolean = traitName in BUILTIN_DERIVES

    companion object {
        /** `is_built_in` of `compiler/resolve/src/macros.rt`, without `prove`. */
        val BUILTIN_DERIVES = setOf("Clone", "Copy", "Default", "Drop", "Eq", "Hash", "Ord", "PartialEq", "PartialOrd")
    }
}
