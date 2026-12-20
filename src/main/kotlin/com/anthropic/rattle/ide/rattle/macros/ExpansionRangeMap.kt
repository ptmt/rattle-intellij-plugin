package com.anthropic.rattle.ide.rattle.macros

/** A place in one of the texts that an expansion was copied from. */
class MappedOffset(
    /** [ExpansionRangeMap.CALL] for the call's arguments, or the number of a definition, from 1. */
    val source: Int,
    /** In the arguments as they were given to the expander, or in [MacroDefinition.text]. */
    val offset: Int,
) {
    val isInCall: Boolean get() = source == ExpansionRangeMap.CALL

    override fun equals(other: Any?): Boolean = other is MappedOffset && other.source == source && other.offset == offset

    override fun hashCode(): Int = source * 31 + offset

    override fun toString(): String = (if (isInCall) "call" else "definition#$source") + "@$offset"
}

/**
 * Where the parts of an expansion were written. Each entry says that some characters of the expansion are a
 * copy, letter for letter, of characters of a source: the call's arguments ([CALL]), for what a variable
 * matched, or a macro's rules, for what the macro wrote. What has no entry was made up by the engine: the
 * white space, the parentheses that keep a fragment together, and most of what a built-in macro writes.
 *
 * This is also what hygiene goes by. A name that maps to a definition was written by the macro, so as a local
 * variable or a label it is not the caller's variable of the same spelling. A name that maps to the call is
 * the caller's.
 *
 * The entries are sorted arrays, and one entry covers a run of tokens if the source has them spaced as the
 * expansion does. After [compose], a map has several definitions: its own come after those of the outer one.
 */
class ExpansionRangeMap internal constructor(
    private val expansionStarts: IntArray,
    private val lengths: IntArray,
    private val sources: IntArray,
    private val sourceStarts: IntArray,
    /** The definition that each source from 1 on stands for. */
    private val definitions: List<MacroDefinition?>,
) {
    /** The entries in the order of the source, made when a caret in the call is first mapped. */
    @Volatile
    private var bySource: IntArray? = null
    private var longest = 0

    val size: Int get() = expansionStarts.size

    /** How many definitions it has text from. Their sources are `1..definitionCount`. */
    val definitionCount: Int get() = definitions.size

    /** The macro that a source stands for, or `null` for [CALL] and for a macro that the caller gave none for. */
    fun definition(source: Int): MacroDefinition? = definitions.getOrNull(source - 1)

    fun expansionStart(entry: Int): Int = expansionStarts[entry]

    fun length(entry: Int): Int = lengths[entry]

    fun source(entry: Int): Int = sources[entry]

    fun sourceStart(entry: Int): Int = sourceStarts[entry]

    /** Where the character at this offset of the expansion was written, or `null` if the engine made it up. */
    fun mapExpansionOffsetToSource(offset: Int): MappedOffset? {
        val entry = entryAt(offset)
        if (entry < 0) return null
        return MappedOffset(sources[entry], sourceStarts[entry] + (offset - expansionStarts[entry]))
    }

    /**
     * Where a whole range of the expansion was written, such as a name's, if it was copied in one piece. It
     * gives the place of its start. An empty range at the end of a copy counts, as a caret after a name does.
     */
    fun mapExpansionRangeToSource(start: Int, end: Int): MappedOffset? {
        var entry = entryAt(start)
        if (entry < 0 && start == end && start > 0) entry = entryAt(start - 1)
        if (entry < 0 || end > expansionStarts[entry] + lengths[entry]) return null
        return MappedOffset(sources[entry], sourceStarts[entry] + (start - expansionStarts[entry]))
    }

    /**
     * Every place in the expansion that the character at this offset of the call's arguments was copied to,
     * in order. There are several if the macro writes its variable more than once, and none if it drops it.
     */
    fun mapCallOffsetToExpansion(callOffset: Int): IntArray = mapSourceOffsetToExpansion(CALL, callOffset)

    /** The same for any source: with a definition's number, it finds what a token of the rules wrote. */
    fun mapSourceOffsetToExpansion(source: Int, offset: Int): IntArray {
        val order = sourceOrder()
        // The last entry that starts at the offset or before it. Those that hold it are at most `longest` back.
        var low = 0
        var high = order.size
        while (low < high) {
            val middle = (low + high) ushr 1
            val entry = order[middle]
            val isBefore = sources[entry] < source || (sources[entry] == source && sourceStarts[entry] <= offset)
            if (isBefore) low = middle + 1 else high = middle
        }
        val found = IntList(2)
        var position = low - 1
        while (position >= 0) {
            val entry = order[position]
            if (sources[entry] != source || sourceStarts[entry] + longest <= offset) break
            if (offset < sourceStarts[entry] + lengths[entry]) {
                found.add(expansionStarts[entry] + (offset - sourceStarts[entry]))
            }
            position--
        }
        return found.toArray().also { it.sort() }
    }

    /**
     * The map of a nested expansion in terms of the outermost call. This map is that of a call which a macro
     * wrote: its "call" is the outer expansion, where its arguments start at [argumentsStart]. The result
     * maps to what [outer] maps to, and this map's definitions are numbered after the outer one's.
     */
    fun compose(outer: ExpansionRangeMap, argumentsStart: Int): ExpansionRangeMap {
        val builder = Builder()
        val sources = IntArray(definitionCount + 1) { if (it == 0) CALL else outer.definitionCount + it }
        addComposed(builder, outer, argumentsStart, 0, sources)
        return builder.build(outer.definitions + definitions)
    }

    /**
     * Adds this map's entries in terms of `outer`, moved by `shift`. `sources` has the number that each of
     * this map's definitions gets.
     */
    internal fun addComposed(builder: Builder, outer: ExpansionRangeMap, argumentsStart: Int, shift: Int, sources: IntArray) {
        for (entry in 0 until size) {
            val start = expansionStarts[entry] + shift
            if (this.sources[entry] != CALL) {
                builder.add(start, lengths[entry], sources[this.sources[entry]], sourceStarts[entry])
                continue
            }
            // A copy from the arguments is a copy of whatever the outer expansion copied there.
            val from = argumentsStart + sourceStarts[entry]
            val to = from + lengths[entry]
            var outerEntry = outer.entryAtOrAfter(from)
            while (outerEntry < outer.size && outer.expansionStarts[outerEntry] < to) {
                val overlapStart = maxOf(from, outer.expansionStarts[outerEntry])
                val overlapEnd = minOf(to, outer.expansionStarts[outerEntry] + outer.lengths[outerEntry])
                if (overlapStart < overlapEnd) {
                    builder.add(
                        start + (overlapStart - from),
                        overlapEnd - overlapStart,
                        outer.sources[outerEntry],
                        outer.sourceStarts[outerEntry] + (overlapStart - outer.expansionStarts[outerEntry]),
                    )
                }
                outerEntry++
            }
        }
    }

    /** Adds the entries that lie in `from..to` of the expansion, cut at its ends and moved by `shift`. */
    internal fun addRange(builder: Builder, from: Int, to: Int, shift: Int) {
        var entry = entryAtOrAfter(from)
        while (entry < size && expansionStarts[entry] < to) {
            val start = maxOf(from, expansionStarts[entry])
            val end = minOf(to, expansionStarts[entry] + lengths[entry])
            if (start < end) {
                builder.add(start + shift, end - start, sources[entry], sourceStarts[entry] + (start - expansionStarts[entry]))
            }
            entry++
        }
    }

    internal fun definitions(): List<MacroDefinition?> = definitions

    /** The entry that holds the offset, or -1. */
    private fun entryAt(offset: Int): Int {
        val entry = lastStartingBy(offset)
        return if (entry >= 0 && offset < expansionStarts[entry] + lengths[entry]) entry else -1
    }

    /** The first entry that holds the offset or starts after it. */
    private fun entryAtOrAfter(offset: Int): Int {
        val entry = lastStartingBy(offset)
        return if (entry >= 0 && offset < expansionStarts[entry] + lengths[entry]) entry else entry + 1
    }

    private fun lastStartingBy(offset: Int): Int {
        var low = 0
        var high = size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (expansionStarts[middle] <= offset) low = middle + 1 else high = middle
        }
        return low - 1
    }

    private fun sourceOrder(): IntArray {
        bySource?.let { return it }
        val order = (0 until size).sortedWith(compareBy<Int> { sources[it] }.thenBy { sourceStarts[it] }).toIntArray()
        longest = lengths.maxOrNull() ?: 0
        bySource = order
        return order
    }

    override fun toString(): String = (0 until size).joinToString(", ") {
        "${expansionStarts[it]}+${lengths[it]}<-${sources[it]}@${sourceStarts[it]}"
    }

    internal class Builder {
        private val expansionStarts = IntList()
        private val lengths = IntList()
        private val sources = IntList()
        private val sourceStarts = IntList()

        /** Entries come in the order of the expansion. One that goes on where the last one ends is joined to it. */
        fun add(expansionStart: Int, length: Int, source: Int, sourceStart: Int) {
            if (length <= 0) return
            val last = expansionStarts.size - 1
            if (last >= 0 && sources[last] == source && expansionStarts[last] + lengths[last] == expansionStart &&
                sourceStarts[last] + lengths[last] == sourceStart
            ) {
                lengths[last] = lengths[last] + length
                return
            }
            expansionStarts.add(expansionStart)
            lengths.add(length)
            sources.add(source)
            sourceStarts.add(sourceStart)
        }

        /** Makes the last entry longer by a space that both texts have. */
        fun extendLast(expansionEnd: Int, source: Int, sourceEnd: Int): Boolean {
            val last = expansionStarts.size - 1
            if (last < 0 || sources[last] != source || expansionStarts[last] + lengths[last] + 1 != expansionEnd ||
                sourceStarts[last] + lengths[last] + 1 != sourceEnd
            ) {
                return false
            }
            lengths[last] = lengths[last] + 1
            return true
        }

        fun build(definitions: List<MacroDefinition?>): ExpansionRangeMap = ExpansionRangeMap(
            expansionStarts.toArray(), lengths.toArray(), sources.toArray(), sourceStarts.toArray(), definitions,
        )
    }

    companion object {
        /** The source that is the call's arguments. */
        const val CALL: Int = 0

        /** The source that is the rules of the macro which was called, in a map that isn't composed. */
        const val DEFINITION: Int = 1

        val EMPTY: ExpansionRangeMap = ExpansionRangeMap(IntArray(0), IntArray(0), IntArray(0), IntArray(0), emptyList())
    }
}

/**
 * How the offsets of a text that was rewritten before it was read go back to the text as it was given: a
 * call's arguments with their doc comments made attributes, or a type without its derives and ghost fields.
 * Each piece that was kept is a copy, and what was put in has no place in the original.
 */
internal class RewrittenText(
    val text: String,
    private val starts: IntArray,
    private val originalStarts: IntArray,
    private val lengths: IntArray,
) {
    /** Where the copy that starts at `offset` and has this length is in the original, or -1 if it is no copy. */
    fun original(offset: Int, length: Int): Int {
        var low = 0
        var high = starts.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (starts[middle] <= offset) low = middle + 1 else high = middle
        }
        val piece = low - 1
        if (piece < 0 || offset + length > starts[piece] + lengths[piece]) return -1
        return originalStarts[piece] + (offset - starts[piece])
    }

    /**
     * This rewriting of a text that `inner` made, as one rewriting of the text that `inner` was made of.
     * Both have few pieces.
     */
    fun over(inner: RewrittenText): RewrittenText {
        val newStarts = IntList()
        val newOriginals = IntList()
        val newLengths = IntList()
        for (piece in starts.indices) {
            val from = originalStarts[piece]
            val to = from + lengths[piece]
            for (innerPiece in inner.starts.indices) {
                val overlapStart = maxOf(from, inner.starts[innerPiece])
                val overlapEnd = minOf(to, inner.starts[innerPiece] + inner.lengths[innerPiece])
                if (overlapStart >= overlapEnd) continue
                newStarts.add(starts[piece] + (overlapStart - from))
                newOriginals.add(inner.originalStarts[innerPiece] + (overlapStart - inner.starts[innerPiece]))
                newLengths.add(overlapEnd - overlapStart)
            }
        }
        return RewrittenText(text, newStarts.toArray(), newOriginals.toArray(), newLengths.toArray())
    }

    class Builder(private val original: CharSequence) {
        private val text = StringBuilder()
        private val starts = IntList()
        private val originalStarts = IntList()
        private val lengths = IntList()

        fun copy(from: Int, to: Int) {
            if (from >= to) return
            starts.add(text.length)
            originalStarts.add(from)
            lengths.add(to - from)
            text.append(original, from, to)
        }

        fun insert(added: CharSequence) {
            text.append(added)
        }

        fun build(): RewrittenText = RewrittenText(text.toString(), starts.toArray(), originalStarts.toArray(), lengths.toArray())
    }
}
