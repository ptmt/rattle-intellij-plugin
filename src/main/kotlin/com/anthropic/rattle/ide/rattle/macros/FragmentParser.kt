package com.anthropic.rattle.ide.rattle.macros

/** What a macro's variable can match: `Fragment` in `compiler/syntax/src/tokens.rt`. Rattle has no others. */
enum class FragmentKind(val specifier: String) {
    BLOCK("block"),
    EXPR("expr"),
    IDENT("ident"),
    ITEM("item"),
    LIFETIME("lifetime"),
    LITERAL("literal"),
    META("meta"),
    PAT("pat"),
    /** A pattern with no `|` at its top. A `pat` means this in a macro that predates or-patterns. */
    PAT_PARAM("pat_param"),
    PATH("path"),
    STMT("stmt"),
    TT("tt"),
    TY("ty"),
    VIS("vis");

    companion object {
        internal val ALL: Array<FragmentKind> = values()

        /** `null` for a name that the compiler refuses with `MalformedRules`, such as `expr_2021`. */
        fun named(specifier: CharSequence): FragmentKind? = ALL.firstOrNull { it.specifier.contentEquals(specifier) }
    }
}

/**
 * Says where a fragment ends. The matcher decides everything else, so an implementation is only the
 * grammar: the production one is an adapter over the PSI parser, and [ReferenceFragmentParser] is the
 * fallback that the engine and its tests run on.
 *
 * The engine asks only for the kinds that need a grammar: [FragmentKind.EXPR], [FragmentKind.TY],
 * [FragmentKind.PAT], [FragmentKind.PAT_PARAM], [FragmentKind.PATH], [FragmentKind.META],
 * [FragmentKind.BLOCK], [FragmentKind.ITEM], [FragmentKind.STMT] and [FragmentKind.VIS]. It finds the end of
 * an `ident`, a `tt`, a `literal` and a `lifetime` itself.
 *
 * An implementation holds no state between sessions, and a session is used by one thread.
 */
interface FragmentParser {
    /**
     * A session over one text, which is a call's arguments without their brackets. Probes are cheap and may
     * go back and forth.
     */
    fun open(text: CharSequence): Session

    fun interface Session {
        /**
         * The offset just after the longest fragment of [kind] that starts at [offset], which is where a
         * token starts. The fragment needn't reach the end of the text: for `a + b, c` an `expr` ends before
         * the comma. As in the compiler (`parsed_end` in `fragment.rt`), the answer is:
         *
         * - [NO_FRAGMENT] if no such fragment can start with that token. The rule may still match another way.
         * - [MALFORMED] if one starts there and then has a syntax error, as `a +` does before a `)`. The
         *   compiler reports that and tries no other rule. An implementation that can't tell the two apart
         *   may answer [NO_FRAGMENT].
         * - For a `vis`, [offset] itself if the visibility is empty.
         * - For a `stmt`, the end without the statement's `;`.
         * - For a `ty`, perhaps the middle of a `>>`, a `>=` or a `>>=`: a type may end there.
         */
        fun fragmentEnd(kind: FragmentKind, offset: Int): Int
    }

    companion object {
        const val NO_FRAGMENT: Int = -1
        const val MALFORMED: Int = -2
    }
}

/**
 * Where the fragments of a text are: each `$x:expr` and the like that a macro wrote into its expansion stays
 * one token tree for the next macro that takes it, as the compiler's invisible brackets make it. A text has
 * no place for those, so they travel beside it.
 *
 * The ranges are in order of their start, an outer one before those inside it, and never overlap otherwise.
 */
class FragmentRanges internal constructor(
    private val starts: IntArray,
    private val ends: IntArray,
    private val kinds: ByteArray,
    private val parenthesized: BooleanArray,
) {
    val size: Int get() = starts.size

    fun start(index: Int): Int = starts[index]

    fun end(index: Int): Int = ends[index]

    fun kind(index: Int): FragmentKind = FragmentKind.ALL[kinds[index].toInt()]

    /**
     * Whether the range starts and ends with parentheses that the engine wrote to keep the fragment together
     * in the text. They are no tokens of the fragment: a macro that takes it doesn't see them.
     */
    fun isParenthesized(index: Int): Boolean = parenthesized[index]

    fun isEmpty(): Boolean = starts.isEmpty()

    /** Those that lie inside `from..to`, counted from `from`. This is what a call in that range passes on. */
    fun slice(from: Int, to: Int): FragmentRanges {
        if (isEmpty()) return this
        val builder = Builder()
        for (index in 0 until size) {
            if (starts[index] >= from && ends[index] <= to) {
                builder.add(starts[index] - from, ends[index] - from, kind(index), parenthesized[index])
            }
        }
        return builder.build()
    }

    override fun toString(): String =
        (0 until size).joinToString(", ") { "${kind(it).specifier}@${start(it)}..${end(it)}" }

    internal class Builder {
        private val starts = IntList()
        private val ends = IntList()
        private val kinds = IntList()
        private val parenthesized = IntList()

        fun add(start: Int, end: Int, kind: FragmentKind, isParenthesized: Boolean = false) {
            starts.add(start)
            ends.add(end)
            kinds.add(kind.ordinal)
            parenthesized.add(if (isParenthesized) 1 else 0)
        }

        /** They are sorted here, since a nested expansion adds its own after the outer ones. */
        fun build(): FragmentRanges {
            val count = starts.size
            if (count == 0) return EMPTY
            val order = (0 until count).sortedWith(
                compareBy<Int> { starts[it] }.thenByDescending { ends[it] }.thenBy { it },
            )
            return FragmentRanges(
                IntArray(count) { starts[order[it]] },
                IntArray(count) { ends[order[it]] },
                ByteArray(count) { kinds[order[it]].toByte() },
                BooleanArray(count) { parenthesized[order[it]] != 0 },
            )
        }
    }

    companion object {
        val EMPTY: FragmentRanges = FragmentRanges(IntArray(0), IntArray(0), ByteArray(0), BooleanArray(0))

        /** For a caller that has the ranges from elsewhere. They may come in any order. */
        fun of(ranges: List<Triple<Int, Int, FragmentKind>>): FragmentRanges {
            val builder = Builder()
            for ((start, end, kind) in ranges) builder.add(start, end, kind)
            return builder.build()
        }
    }
}
