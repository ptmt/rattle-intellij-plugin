package com.anthropic.rattle.ide.rattle.macros

/**
 * Why a macro's rules can't be read or a call can't be expanded. The names and messages are those of `Error`
 * in `compiler/syntax/expand/src/lib.rt`. The errors that only guard contracts (`WritesContract`,
 * `TakesContract`, `ItemInBody` and the like) are left out: the IDE expands such a call anyway.
 */
enum class ExpansionError(val message: String) {
    UNKNOWN_MACRO("no macro with this name is in scope"),
    MALFORMED_RULES("these rules are malformed, or have an unsupported fragment"),
    UNBALANCED_BRACKETS("a macro's brackets have to match"),
    /** Going on could misread the tokens. */
    UNSUPPORTED_INPUT("a macro can't handle these tokens yet"),
    NO_RULE_MATCHES("no rule of the macro matches these arguments"),
    AMBIGUOUS_MATCH("a rule of the macro matches in more than one way"),
    MISMATCHED_REPETITION("the macro's variables don't repeat as its body needs"),
    /** In a fragment of the arguments. */
    SYNTAX("this macro's arguments or its expansion have a syntax error"),
    NO_CONSTANT(
        "a `\$name` in antt text has to be a number with no sign or suffix, `true`, `false`, or a path like " +
            "`specs::Order::less`",
    ),
    /** The compiler's limit is the size of a file; here it is [ExpansionLimits.maxExpansionLength]. */
    TOO_LARGE("this macro's expansion is larger than a file may be"),
    /** The compiler's `Reached(Limit::MacroSteps)`. */
    REACHED_STEP_LIMIT("expanding this item's macros takes more steps than `--max-macro-steps` allows"),
    /** The compiler's `Reached(Limit::MacroDepth)`. Only [MacroExpander.expandFully] nests calls. */
    REACHED_DEPTH_LIMIT(
        "macros here nest more deeply, or take more rounds to expand, than `--max-macro-depth` allows",
    ),
    NEEDS_SOURCE("`line!`, `column!`, `file!` or `include_str!` can't be answered here"),
    NOT_INCLUDED(
        "`include_str!` needs a UTF-8 file inside the folder of the crate's root, and can't get its path from " +
            "a macro",
    ),
    NO_VARIABLE("the build gives no variable of this name, as with `--env`"),
    /** `compile_error!`. */
    REQUESTED("this expands to a `compile_error!`"),
    CANNOT_CONCATENATE("`concat!` takes strings, characters, numbers and booleans, as literals"),
    FORMAT_IS_NO_LITERAL("a format has to be a string literal, such as `\"{}\"`"),
    MALFORMED_FORMAT("this format string is malformed"),
    MISPLACED_FORMAT_ARGUMENT("a format's named arguments come last, and each name once"),
    MISSING_FORMAT_ARGUMENT("this format string has a hole with no argument"),
    UNUSED_FORMAT_ARGUMENT("this format string doesn't use one of its arguments"),
    OTHER_CONDITION("outside a `.rs` file, the only condition is `cfg(test)`"),
    MALFORMED_CONDITION("this condition is malformed"),
}

/**
 * Unwinds to the entry point, which turns it into a result. It has no stack trace, since it is how a call
 * that doesn't match ends and not a failure of the engine.
 */
internal class ExpansionFailure(
    val error: ExpansionError,
    /** In the text that was being read: the arguments, or the rules if [isInDefinition]. It is -1 if unknown. */
    val offset: Int = -1,
    val isInDefinition: Boolean = false,
    /** Whether [offset] counts in the arguments as they were given, and not in a text that was made of them. */
    val isOriginal: Boolean = false,
) : RuntimeException(error.message, null, false, false)

internal fun fail(error: ExpansionError, offset: Int = -1, isInDefinition: Boolean = false): Nothing =
    throw ExpansionFailure(error, offset, isInDefinition)
