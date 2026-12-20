package com.anthropic.rattle.ide.rattle.macros

/** The brackets of a [TokenTree.Group]. */
enum class Delimiter(val open: String, val close: String) {
    PARENTHESIS("(", ")"),
    BRACKET("[", "]"),
    BRACE("{", "}"),
    /** The invisible brackets of a fragment that a macro wrote, which come from [FragmentRanges]. */
    FRAGMENT("", ""),
}

/**
 * A token, or the tokens between two brackets. This is a view of [MacroTokens] for a reader who wants a
 * tree. The engine itself works on the flat list.
 */
sealed class TokenTree {
    /** Where it starts and ends in the text that was read. */
    abstract val startOffset: Int
    abstract val endOffset: Int

    class Leaf internal constructor(
        val kind: MacroTokenKind,
        val text: CharSequence,
        override val startOffset: Int,
        override val endOffset: Int,
        /** Whether nothing was written between it and the next token. */
        val isJoint: Boolean,
    ) : TokenTree() {
        override fun toString(): String = text.toString()
    }

    class Group internal constructor(
        val delimiter: Delimiter,
        /** What an invisible group holds. */
        val fragmentKind: FragmentKind?,
        override val startOffset: Int,
        override val endOffset: Int,
        val children: List<TokenTree>,
    ) : TokenTree() {
        override fun toString(): String =
            children.joinToString(" ", delimiter.open.ifEmpty { "⟨" }, delimiter.close.ifEmpty { "⟩" })
    }

    companion object {
        /** Reads the token trees of a text. Brackets that don't match are an error, with where it was found. */
        fun read(text: CharSequence, fragments: FragmentRanges = FragmentRanges.EMPTY): ReadResult = try {
            val tokens = MacroLexer.lex(text, fragments = fragments)
            ReadResult.Trees(of(tokens, 0, tokens.size), tokens)
        } catch (failure: ExpansionFailure) {
            ReadResult.Failed(failure.error, failure.offset)
        }

        /** The trees that the tokens from `first` up to `after` make. */
        fun of(tokens: MacroTokens, first: Int, after: Int): List<TokenTree> {
            val trees = ArrayList<TokenTree>()
            var index = first
            while (index < after) {
                val kind = tokens.kind(index)
                val next = tokens.after(index)
                if (kind.isOpener) {
                    val delimiter = when (kind) {
                        MacroTokenKind.OPEN_PAREN -> Delimiter.PARENTHESIS
                        MacroTokenKind.OPEN_BRACKET -> Delimiter.BRACKET
                        MacroTokenKind.OPEN_BRACE -> Delimiter.BRACE
                        else -> Delimiter.FRAGMENT
                    }
                    trees.add(
                        Group(
                            delimiter, tokens.fragmentKind(index), tokens.start(index), tokens.end(next - 1),
                            of(tokens, index + 1, next - 1),
                        ),
                    )
                    index = next
                } else {
                    trees.add(Leaf(kind, tokens.spelling(index), tokens.start(index), tokens.end(index), tokens.isJoint(index)))
                    index++
                }
            }
            return trees
        }
    }

    sealed class ReadResult {
        class Trees(val trees: List<TokenTree>, val tokens: MacroTokens) : ReadResult()

        /** [error] is [ExpansionError.UNBALANCED_BRACKETS]. */
        class Failed(val error: ExpansionError, val offset: Int) : ReadResult()
    }
}
