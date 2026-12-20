package com.anthropic.rattle.ide.rattle.macros

import com.anthropic.rattle.ide.rattle.macros.MacroTokenKind as K

/**
 * What a rule writes, as a list of tokens that know where they are from, and then as text.
 *
 * The compiler keeps a fragment together with invisible brackets. A text has none, so [render] writes
 * parentheses where the grammar would otherwise read the fragment's tokens differently, and nowhere else:
 *
 * - An `expr` (or a `literal` with a sign) gets them unless it stands alone, as between two commas, or
 *   binds tightly enough: a path, a call, a field and the like bind more tightly than anything around them,
 *   and `-x` only needs them before a `.`, a `?` or a call's brackets. Generic arguments count as operators
 *   here, so `a::<T>()` may get parentheses that it didn't need. One with a `{ .. }` gets them before a `{`,
 *   as in `if $condition {`.
 * - A `pat` with a `|` at its top gets them unless it stands alone, as before a `=>`.
 * - A `ty` with a `+` at its top gets them after a `&`, a `*const` and the like, and any `ty` gets them
 *   between an `as` and a `<`, which would otherwise start its arguments.
 * - An `expr` that ends in a block, such as an `if`, gets none where a statement may start: there it is a
 *   statement by itself, whatever follows. After a name or a value it gets none either, since they would
 *   read as a call's arguments where the compiler finds an error.
 * - A `block` or an `expr` in braces gets them after the dots of a range, where the grammar of a loop's
 *   header would take the brace for the loop's body.
 * - Nothing else ever gets them: a block, a statement, an item and a name mean something else inside them.
 *
 * One more thing is written that the compiler doesn't need: a `path` or a `ty` with generic arguments gets a
 * `::` before them where it is called or starts a struct literal, as `Wrapper::<u8>(5)`.
 *
 * Spaces follow the macro's rules: tokens that the rules write together stay together, and so do those of
 * an argument. A space is added where two tokens would otherwise read as one. Down to the first level of
 * braces and outside parentheses, a line ends after a `;`, after a `}` that something new follows, and after
 * the `{` and before the `}` of braces that hold statements or items.
 */
internal class ExpansionOutput(
    /** The arguments as the tokens were read from them, which may be rewritten: see [callMap]. */
    private val callText: CharSequence,
    private val definition: MacroDefinition?,
) {
    private val kinds = IntList(64)
    private val sources = IntList(64)
    private val starts = IntList(64)
    private val ends = IntList(64)
    private val flags = IntList(64)
    private val made = ArrayList<String>()

    /** How the arguments were rewritten before they were read, if they were. */
    var callMap: RewrittenText? = null

    val size: Int get() = kinds.size

    /** How many characters the tokens have, without the spaces between them. */
    var weight: Long = 0
        private set

    /** A token of the arguments or of the rules. `joint` is whether the next token may follow with no space. */
    fun token(kind: K, source: Int, start: Int, end: Int, joint: Boolean) {
        add(kind.ordinal, source, start, end, if (joint) JOINT else 0)
        weight += end - start
    }

    /** A token that the engine makes up. */
    fun made(kind: K, text: String, joint: Boolean) {
        made.add(text)
        add(kind.ordinal, MADE, made.size - 1, 0, if (joint) JOINT else 0)
        weight += text.length
    }

    /** Text that is copied as it is, such as a piece of antt. All but the first piece of a text is `glued`. */
    fun raw(source: Int, start: Int, end: Int, glued: Boolean) {
        add(RAW, source, start, end, if (glued) GLUED else 0)
        weight += end - start
    }

    fun rawMade(text: String, glued: Boolean) {
        made.add(text)
        add(RAW, MADE, made.size - 1, 0, if (glued) GLUED else 0)
        weight += text.length
    }

    fun open(fragment: FragmentKind) {
        add(K.FRAGMENT_OPEN.ordinal, MADE, fragment.ordinal, 0, 0)
    }

    fun close() {
        add(K.FRAGMENT_CLOSE.ordinal, MADE, 0, 0, 0)
    }

    /** Whether the next token may follow the last one that was written with no space. */
    fun setJoint(joint: Boolean) {
        var index = size - 1
        while (index >= 0 && isMarker(index)) index--
        if (index >= 0) flags[index] = if (joint) flags[index] or JOINT else flags[index] and JOINT.inv()
    }

    /** The kind of the last token that was written, or `null` if that is none or a piece of text. */
    fun lastKind(): K? {
        var index = size - 1
        while (index >= 0 && isMarker(index)) index--
        return if (index >= 0) kindOf(index) else null
    }

    /**
     * Whether the grammar could take what follows a `$s:stmt` for more of it (`runs_on_after_statement` in
     * `compiler/syntax/src/input.rt`). An item or a block shows its end. A `let`, a macro's call and any other
     * expression need a `;`, a `,`, a `=>` or a closing bracket after them.
     */
    fun runsOnAfterStatement(): Boolean {
        val openEnded = ArrayList<Boolean>()
        var hasEnded = false
        var index = 0
        while (index < size) {
            when (val kind = kindOf(index)) {
                null -> if (hasEnded) return true
                K.FRAGMENT_CLOSE -> if (openEnded.isNotEmpty() && openEnded.removeAt(openEnded.size - 1)) hasEnded = true
                K.CLOSE_BRACE, K.CLOSE_BRACKET, K.CLOSE_PAREN, K.COMMA, K.FAT_ARROW, K.SEMICOLON -> hasEnded = false
                else -> {
                    if (hasEnded) return true
                    if (kind == K.FRAGMENT_OPEN) openEnded.add(starts[index] == FragmentKind.STMT.ordinal && isOpenEnded(index + 1))
                }
            }
            index++
        }
        return false
    }

    /** Whether the statement that starts at this token is a `let`, a macro's call or an expression that ends in no block. */
    private fun isOpenEnded(first: Int): Boolean {
        if (first >= size) return false
        var last = first
        var depth = 0
        var isCall = false
        var index = first
        // The statement ends at the bracket that closes its fragment.
        while (index < size) {
            val kind = kindOf(index)
            if (kind == K.FRAGMENT_OPEN) depth++
            if (kind == K.FRAGMENT_CLOSE && --depth < 0) break
            if (kind != K.FRAGMENT_OPEN && kind != K.FRAGMENT_CLOSE) {
                if (kind == K.BANG && index > first) isCall = true
                last = index
            }
            index++
        }
        return when (kindOf(first)) {
            K.LET -> true
            K.ENUM, K.EXTERN, K.FN, K.IMPL, K.MOD, K.POUND, K.PUB, K.STATIC, K.STRUCT, K.TRAIT, K.TYPE, K.USE, K.CONST,
            K.UNSAFE, K.ASYNC -> false
            K.OPEN_BRACE, K.IF, K.MATCH, K.WHILE, K.LOOP, K.FOR, K.DO, K.LIFETIME -> kindOf(last) != K.CLOSE_BRACE
            K.IDENTIFIER -> isCall || kindOf(last) != K.CLOSE_BRACE || !(textOf(first) == "union" || textOf(first) == "macro_rules")
            else -> true
        }
    }

    /** Appends another output, whose tokens are from the same texts. */
    fun append(other: ExpansionOutput) {
        for (index in 0 until other.size) {
            var start = other.starts[index]
            if (other.sources[index] == MADE && !other.isMarker(index)) {
                made.add(other.made[start])
                start = made.size - 1
            }
            add(other.kinds[index], other.sources[index], start, other.ends[index], other.flags[index])
        }
        weight += other.weight
    }

    /** The text of all its tokens with one space between them, for a built-in macro that reads what it wrote. */
    fun plainText(): String {
        val text = StringBuilder()
        for (index in 0 until size) {
            if (isMarker(index)) continue
            if (text.isNotEmpty()) text.append(' ')
            text.append(textOf(index))
        }
        return text.toString()
    }

    private fun add(kind: Int, source: Int, start: Int, end: Int, flag: Int) {
        kinds.add(kind)
        sources.add(source)
        starts.add(start)
        ends.add(end)
        flags.add(flag)
    }

    private fun isMarker(index: Int): Boolean =
        kinds[index] == K.FRAGMENT_OPEN.ordinal || kinds[index] == K.FRAGMENT_CLOSE.ordinal

    private fun textOf(index: Int): CharSequence = when (sources[index]) {
        CALL -> callText.subSequence(starts[index], ends[index])
        DEFINITION -> definition!!.text.subSequence(starts[index], ends[index])
        else -> made[starts[index]]
    }

    private fun kindOf(index: Int): K? = if (kinds[index] == RAW) null else K.ALL[kinds[index]]

    // Rendering.

    /**
     * The text, with where it is from and where its fragments are. In the position of an expression, one `;`
     * at the end counts for nothing (`without_last_semicolon` in `splice/appending.rt`).
     */
    fun render(position: ExpansionPosition): ExpansionResult.Expanded {
        val dropLastSemicolon = position == ExpansionPosition.EXPRESSION
        // Where the expansion of a call among statements starts, a statement starts.
        val startsStatement = position == ExpansionPosition.STATEMENTS
        var count = size
        if (dropLastSemicolon) {
            var last = count - 1
            while (last >= 0 && isMarker(last)) last--
            if (last >= 0 && kinds[last] == K.SEMICOLON.ordinal) {
                // Only markers follow it, so those move down by one.
                for (index in last until count - 1) copyElement(index + 1, index)
                count--
            }
        }

        val matches = matchBrackets(count)
        val text = StringBuilder((weight + weight / 4).toInt().coerceAtMost(1 shl 24))
        val map = ExpansionRangeMap.Builder()
        val fragments = FragmentRanges.Builder()
        val fragmentStarts = IntArray(count) { -1 }
        val hasParentheses = BooleanArray(count)
        val waiting = IntList()

        var lastKind: K? = null
        var isFirst = true
        var lastIsRaw = false
        var lastJoint = true
        var lastSource = MADE
        var lastEnd = -1
        var lastLength = 0
        var lastOriginalEnd = -1
        var parentheses = 0
        var braces = 0

        // The end of a path that is written in an expression, and how many of its `<` are open.
        var valuePathEnd = -1
        var angles = 0

        // For each open brace, whether it holds a body, whose lines are broken.
        val bodies = ArrayList<Boolean>()

        fun separate(kind: K?, source: Int, start: Int, first: CharSequence, glued: Boolean, following: Char) {
            if (isFirst || glued) return
            if (source != MADE && source == lastSource && start == lastEnd) return
            val isInBody = bodies.isNotEmpty() && bodies[bodies.size - 1]
            val breaksLine = when {
                kind == K.CLOSE_BRACE -> isInBody
                lastKind == K.OPEN_BRACE -> isInBody
                lastKind == K.SEMICOLON -> parentheses == 0 && braces <= 1 && !followsOnLine(kind)
                lastKind == K.CLOSE_BRACE -> parentheses == 0 && braces <= 1 && startsLine(kind)
                else -> false
            }
            if (breaksLine) {
                text.append('\n')
                val depth = if (kind == K.CLOSE_BRACE) braces - 1 else braces
                for (level in 0 until depth) text.append("    ")
                return
            }
            // A bracket holds what is in it close, and a comma follows what it ends.
            val isTight = lastKind == K.OPEN_PAREN || lastKind == K.OPEN_BRACKET || kind == K.CLOSE_PAREN ||
                kind == K.CLOSE_BRACKET || kind == K.COMMA || kind == K.SEMICOLON
            if (isTight && !lastIsRaw && kind != null) return
            if (!lastJoint || lastIsRaw || kind == null || needsSpace(text, lastKind, lastLength, kind, first, following)) {
                text.append(' ')
            }
        }

        fun written(kind: K?, joint: Boolean, source: Int, end: Int, length: Int, index: Int) {
            isFirst = false
            lastKind = kind
            lastIsRaw = kind == null
            lastJoint = joint
            lastSource = source
            lastEnd = end
            lastLength = length
            when (kind) {
                K.OPEN_PAREN, K.OPEN_BRACKET -> parentheses++
                K.CLOSE_PAREN, K.CLOSE_BRACKET -> if (parentheses > 0) parentheses--
                K.OPEN_BRACE -> {
                    braces++
                    bodies.add(index >= 0 && parentheses == 0 && braces <= 1 && isBody(index, matches))
                }
                K.CLOSE_BRACE -> {
                    if (braces > 0) braces--
                    if (bodies.isNotEmpty()) bodies.removeAt(bodies.size - 1)
                }
                else -> {}
            }
        }

        for (index in 0 until count) {
            when (kinds[index]) {
                K.FRAGMENT_OPEN.ordinal -> {
                    val close = matches[index]
                    val fragment = FragmentKind.ALL[starts[index]]
                    val before = if (isFirst) (if (startsStatement) K.SEMICOLON else null) else lastKind
                    val after = nextKind(close, count)
                    if (valuePathEnd < 0 && isValuePath(fragment, before, after)) {
                        valuePathEnd = close
                        angles = 0
                    }
                    if (close > index + 1 && needsParentheses(fragment, index, close, before, after, matches)) {
                        hasParentheses[index] = true
                        separate(K.OPEN_PAREN, MADE, -1, "(", false, ' ')
                        for (position in 0 until waiting.size) fragmentStarts[waiting[position]] = text.length
                        waiting.truncate(0)
                        fragmentStarts[index] = text.length
                        text.append('(')
                        written(K.OPEN_PAREN, true, MADE, -1, 1, -1)
                        lastOriginalEnd = -1
                    } else {
                        waiting.add(index)
                    }
                }
                K.FRAGMENT_CLOSE.ordinal -> {
                    val open = matches[index]
                    if (index == valuePathEnd) valuePathEnd = -1
                    if (open < 0) continue
                    if (hasParentheses[open]) {
                        text.append(')')
                        written(K.CLOSE_PAREN, lastJoint, MADE, -1, 1, -1)
                        lastOriginalEnd = -1
                    }
                    val fragment = FragmentKind.ALL[starts[open]]
                    if (fragmentStarts[open] >= 0 && isKeptTogether(fragment)) {
                        fragments.add(fragmentStarts[open], text.length, fragment, hasParentheses[open])
                    }
                }
                else -> {
                    val kind = kindOf(index)
                    val source = sources[index]
                    val piece = textOf(index)
                    if (valuePathEnd >= 0) {
                        // In an expression, a path's arguments follow a `::`.
                        val isName = lastKind == K.IDENTIFIER || lastKind == K.SELF_TYPE
                        if (angles == 0 && isName && (kind == K.LT || kind == K.SHL)) {
                            text.append("::")
                            written(K.COLON_COLON, true, MADE, -1, 2, -1)
                            lastOriginalEnd = -1
                        }
                        when (kind) {
                            K.LT -> angles++
                            K.SHL -> angles += 2
                            K.GT -> angles--
                            K.SHR -> angles -= 2
                            else -> {}
                        }
                    }
                    separate(kind, source, starts[index], piece, flags[index] and GLUED != 0, firstCharAfter(index, count))
                    val offset = text.length
                    for (position in 0 until waiting.size) fragmentStarts[waiting[position]] = offset
                    waiting.truncate(0)
                    text.append(piece)

                    if (source != MADE) {
                        val original = if (source == CALL && callMap != null) {
                            callMap!!.original(starts[index], piece.length)
                        } else {
                            starts[index]
                        }
                        if (original >= 0) {
                            // One space in both texts keeps the run of tokens in one entry.
                            val sourceText = if (source == CALL) callText else definition!!.text
                            if (source == lastSource && original == lastOriginalEnd + 1 && offset > 0 &&
                                text[offset - 1] == ' ' && starts[index] > 0 && sourceText[starts[index] - 1] == ' '
                            ) {
                                map.extendLast(offset, source, original)
                            }
                            map.add(offset, piece.length, source, original)
                            lastOriginalEnd = original + piece.length
                        } else {
                            lastOriginalEnd = -1
                        }
                    } else {
                        lastOriginalEnd = -1
                    }
                    written(kind, flags[index] and JOINT != 0, source, ends[index], piece.length, index)
                }
            }
        }
        return ExpansionResult.Expanded(
            text.toString(), map.build(listOf(definition)), fragments.build(), null, null,
        )
    }

    private fun copyElement(from: Int, to: Int) {
        kinds[to] = kinds[from]
        sources[to] = sources[from]
        starts[to] = starts[from]
        ends[to] = ends[from]
        flags[to] = flags[from]
    }

    /** For each bracket, the index of the one that it goes with, or -1. */
    private fun matchBrackets(count: Int): IntArray {
        val matches = IntArray(count) { -1 }
        val open = IntList()
        for (index in 0 until count) {
            val kind = kindOf(index) ?: continue
            if (kind.isOpener) {
                open.add(index)
            } else if (kind.isCloser && !open.isEmpty() && kindOf(open.last())?.closer() == kind) {
                val opener = open.removeLast()
                matches[opener] = index
                matches[index] = opener
            }
        }
        // A bracket that nothing closes ends where the output does.
        while (!open.isEmpty()) matches[open.removeLast()] = count
        return matches
    }

    /** The kind of the next token that has text. Antt text counts as a brace. */
    private fun nextKind(after: Int, count: Int): K? {
        var index = after + 1
        while (index < count && isMarker(index)) index++
        if (index >= count) return null
        return kindOf(index) ?: K.OPEN_BRACE
    }

    private fun isKeptTogether(fragment: FragmentKind): Boolean =
        fragment != FragmentKind.IDENT && fragment != FragmentKind.TT && fragment != FragmentKind.LIFETIME

    /**
     * Whether a path stands where a value does: before a call's arguments, or before a struct's fields where
     * an expression may start. There `A<B>` has to be `A::<B>`.
     */
    private fun isValuePath(fragment: FragmentKind, before: K?, after: K?): Boolean {
        if (fragment != FragmentKind.PATH && fragment != FragmentKind.TY) return false
        return after == K.OPEN_PAREN || (after == K.OPEN_BRACE && startsExpression(before) && before != K.COLON)
    }

    private fun needsParentheses(
        fragment: FragmentKind,
        open: Int,
        close: Int,
        previous: K?,
        after: K?,
        matches: IntArray,
    ): Boolean {
        val shape = shapeOf(open + 1, close, matches)
        // After a cast's type, a `<` would start that type's arguments.
        if (fragment == FragmentKind.TY && previous == K.AS && (after == K.LT || after == K.SHL)) return true
        // After a range's dots, a `{` starts the body of the loop that the range is for, and not its end.
        val isAfterDots = previous == K.DOT_DOT || previous == K.DOT_DOT_EQ
        if (isAfterDots && kindOf(open + 1) == K.OPEN_BRACE && (fragment == FragmentKind.BLOCK || fragment == FragmentKind.EXPR)) return true
        // `..` alone is a whole range, and whatever follows it would be read as its end: `(..).len()`
        if (fragment == FragmentKind.EXPR && close == open + 2 && kindOf(open + 1) == K.DOT_DOT) {
            return !(startsExpression(previous) && endsExpression(after))
        }
        if (shape and SINGLE != 0) return false
        return when (fragment) {
            FragmentKind.EXPR, FragmentKind.LITERAL -> {
                val beforeBrace = after == K.OPEN_BRACE && shape and HAS_BRACE != 0
                // An expression that ends in a block is a statement by itself where one may start.
                val isStatement = shape and BLOCK_LIKE != 0 &&
                    (previous == K.SEMICOLON || previous == K.OPEN_BRACE || previous == K.CLOSE_BRACE)
                when {
                    isStatement -> false
                    // After a name or a value, parentheses would read as a call, where the compiler finds an error.
                    !mayPrecedeOperand(previous) -> false
                    shape and LOOSE != 0 -> beforeBrace || !(startsExpression(previous) && endsExpression(after))
                    shape and PREFIX != 0 -> beforeBrace || after == K.DOT || after == K.QUESTION ||
                        after == K.OPEN_PAREN || after == K.OPEN_BRACKET
                    else -> beforeBrace
                }
            }
            FragmentKind.PAT, FragmentKind.PAT_PARAM ->
                shape and HAS_BAR != 0 && !(startsPattern(previous) && endsPattern(after)) ||
                    (shape and HAS_BAR != 0 && previous == K.OR && after == K.OR)
            FragmentKind.TY -> shape and HAS_PLUS != 0 && (previous == K.AND || previous == K.AND_AND ||
                previous == K.LIFETIME || previous == K.MUT || previous == K.CONST || previous == K.STAR)
            else -> false
        }
    }

    /** What the tokens from `first` up to `end` look like at their top level. */
    private fun shapeOf(first: Int, end: Int, matches: IntArray): Int {
        var shape = 0
        var trees = 0
        var index = first
        var isStart = true
        while (index < end) {
            val kind = kindOf(index)
            trees++
            if (kind == null) {
                shape = shape or HAS_BRACE
            } else if (kind.isOpener) {
                if (kind == K.OPEN_BRACE) shape = shape or HAS_BRACE
                index = if (matches[index] > index) matches[index] else end
            } else {
                when (kind) {
                    K.MINUS, K.BANG, K.STAR, K.AND, K.AND_AND ->
                        shape = shape or (if (isStart) PREFIX else LOOSE)
                    K.OR, K.OR_OR -> shape = shape or LOOSE or HAS_BAR
                    K.PLUS -> shape = shape or LOOSE or HAS_PLUS
                    K.AS, K.DOT_DOT, K.DOT_DOT_EQ, K.EQ, K.PLUS_EQ, K.MINUS_EQ, K.STAR_EQ, K.SLASH_EQ, K.PERCENT_EQ,
                    K.AND_EQ, K.OR_EQ, K.CARET_EQ, K.SHL_EQ, K.SHR_EQ, K.EQ_EQ, K.NE, K.LT, K.LE, K.GT, K.GE,
                    K.CARET, K.SHL, K.SHR, K.SLASH, K.PERCENT, K.FAT_ARROW, K.RETURN, K.BREAK, K.CONTINUE, K.IF,
                    K.MATCH, K.WHILE, K.LOOP, K.FOR, K.UNSAFE, K.DO, K.LIFETIME, K.MOVE, K.ASYNC, K.LET, K.CONST,
                    K.MUT, K.REF, K.AT, K.POUND -> shape = shape or LOOSE
                    else -> {}
                }
            }
            isStart = false
            index++
        }
        if (trees <= 1) shape = shape or SINGLE
        if (isBlockLike(first, end, matches)) shape = shape or BLOCK_LIKE
        return shape
    }

    /**
     * Whether the tokens are one expression that ends in a block: `if c {} else {}`, `match x {}`, a loop, a
     * block. After its first braces only an `else`, an `else if ..` or a `finally` with braces may follow.
     */
    private fun isBlockLike(first: Int, end: Int, matches: IntArray): Boolean {
        when (kindOf(first)) {
            K.OPEN_BRACE, K.IF, K.MATCH, K.WHILE, K.LOOP, K.FOR, K.UNSAFE, K.DO, K.LIFETIME, K.CONST -> {}
            else -> return false
        }
        var index = first
        while (index < end && kindOf(index) != K.OPEN_BRACE) {
            val kind = kindOf(index) ?: return false
            index = if (kind.isOpener && matches[index] > index) matches[index] + 1 else index + 1
        }
        // After each block: nothing, or what leads to the next one.
        while (index < end) {
            if (kindOf(index) != K.OPEN_BRACE || matches[index] <= index) return false
            index = matches[index] + 1
            if (index >= end) return true
            val kind = kindOf(index)
            val isFinally = kind == K.IDENTIFIER && textOf(index) == "finally"
            if (kind != K.ELSE && !isFinally) return false
            index++
            if (kindOf(index) == K.IF) {
                while (index < end && kindOf(index) != K.OPEN_BRACE) {
                    val inner = kindOf(index) ?: return false
                    index = if (inner.isOpener && matches[index] > index) matches[index] + 1 else index + 1
                }
            }
        }
        return false
    }

    /** Whether an operand can stand after this token. After a value, a `(` starts a call's arguments. */
    private fun mayPrecedeOperand(before: K?): Boolean = when (before) {
        K.IDENTIFIER, K.SELF_VALUE, K.SELF_TYPE, K.CRATE, K.SUPER, K.NUMBER, K.QUOTED, K.TRUE, K.FALSE, K.UNDERSCORE,
        K.CLOSE_PAREN, K.CLOSE_BRACKET, K.QUESTION -> false
        else -> true
    }

    private fun startsExpression(before: K?): Boolean = when (before) {
        null, K.OPEN_PAREN, K.OPEN_BRACKET, K.OPEN_BRACE, K.CLOSE_BRACE, K.COMMA, K.SEMICOLON, K.FAT_ARROW, K.EQ,
        K.PLUS_EQ, K.MINUS_EQ, K.STAR_EQ, K.SLASH_EQ, K.PERCENT_EQ, K.AND_EQ, K.OR_EQ, K.CARET_EQ, K.SHL_EQ,
        K.SHR_EQ, K.RETURN, K.IN, K.IF, K.WHILE, K.MATCH, K.COLON -> true
        else -> false
    }

    private fun endsExpression(after: K?): Boolean = when (after) {
        null, K.CLOSE_PAREN, K.CLOSE_BRACKET, K.CLOSE_BRACE, K.COMMA, K.SEMICOLON, K.FAT_ARROW, K.OPEN_BRACE,
        K.ELSE -> true
        else -> false
    }

    private fun startsPattern(before: K?): Boolean = when (before) {
        null, K.OPEN_PAREN, K.OPEN_BRACKET, K.OPEN_BRACE, K.CLOSE_BRACE, K.COMMA, K.SEMICOLON, K.LET, K.FOR, K.OR,
        K.FAT_ARROW -> true
        else -> false
    }

    private fun endsPattern(after: K?): Boolean = when (after) {
        null, K.CLOSE_PAREN, K.CLOSE_BRACKET, K.CLOSE_BRACE, K.COMMA, K.FAT_ARROW, K.EQ, K.IF, K.IN, K.OR -> true
        else -> false
    }

    /**
     * Whether the braces that open here hold a body: statements, items, members, or arms with blocks, and not
     * a literal's fields or one expression.
     */
    private fun isBody(open: Int, matches: IntArray): Boolean {
        val close = matches[open]
        var hasArrow = false
        var index = open + 1
        while (index < close) {
            when (val kind = kindOf(index)) {
                null, K.SEMICOLON, K.FN, K.LET, K.STRUCT, K.ENUM, K.IMPL, K.TRAIT, K.MOD, K.USE, K.TYPE, K.CONST, K.STATIC,
                K.PUB -> return true
                K.FAT_ARROW -> hasArrow = true
                K.OPEN_BRACE -> if (hasArrow) return true
                else -> {}
            }
            val kind = kindOf(index)
            if (kind != null && kind.isOpener && matches[index] > index) index = matches[index]
            index++
        }
        return false
    }

    /** Whether this token goes on the line of the `;` before it. */
    private fun followsOnLine(next: K?): Boolean = when (next) {
        K.SEMICOLON, K.COMMA, K.CLOSE_PAREN, K.CLOSE_BRACKET, K.CLOSE_BRACE -> true
        else -> false
    }

    /** Whether this token starts something new after a `}`: a name, a keyword or an attribute, and no operator. */
    private fun startsLine(next: K?): Boolean = when {
        next == null -> true
        next == K.ELSE || next == K.AS -> false
        else -> next.spelling == null || next.isKeyword || next == K.POUND
    }

    /** The first character of the token after this one, or a space. */
    private fun firstCharAfter(index: Int, count: Int): Char {
        var next = index + 1
        while (next < count && isMarker(next)) next++
        if (next >= count) return ' '
        val text = textOf(next)
        return if (text.isEmpty()) ' ' else text[0]
    }

    companion object {
        const val CALL = ExpansionRangeMap.CALL
        const val DEFINITION = ExpansionRangeMap.DEFINITION
        const val MADE = -1

        private const val RAW = -1

        private const val JOINT = 1
        private const val GLUED = 2

        private const val SINGLE = 1
        private const val PREFIX = 2
        private const val LOOSE = 4
        private const val HAS_BRACE = 8
        private const val HAS_BAR = 16
        private const val HAS_PLUS = 32
        private const val BLOCK_LIKE = 64

        /**
         * Whether two tokens that are written with nothing between them would be read as other tokens. `text`
         * ends with the first, which has `length` characters.
         */
        fun needsSpace(text: CharSequence, last: K?, length: Int, next: K, first: CharSequence, following: Char): Boolean {
            if (last == null || text.isEmpty() || first.isEmpty()) return false
            val before = text[text.length - 1]
            val after = first[0]
            val isWordBefore = MacroLexer.isWordPart(before)
            if (isWordBefore && (MacroLexer.isWordPart(after) || after == '"' || after == '\'' || after == '#')) return true
            if (last == K.QUOTED && MacroLexer.isWordPart(after)) return true
            // `1.max(2)` is a call, but `1.0` and `1.)` are numbers.
            if (last == K.NUMBER && next == K.DOT) return !MacroLexer.isWordStart(following) && following != '.'
            if (last == K.NUMBER && after == '.') return true
            // Two signs read better apart, and two `>` close two lists as well as a `>>` does.
            if ((last == K.MINUS && next == K.MINUS) || (last == K.PLUS && next == K.PLUS)) return true
            if (last == K.GT && next == K.GT) return false
            if (last == K.LIFETIME && after == '\'') return true
            if (before == '/' && (after == '/' || after == '*')) return true
            // `<-` and `...` are pairs to the compiler.
            if (before == '<' && after == '-') return true
            if (last == K.DOT_DOT && after == '.') return true
            if (last.spelling == null || next.spelling == null || length > 3 || last.isKeyword || next.isKeyword) return false
            if (last.isOpener || last.isCloser || next.isOpener || next.isCloser) return false

            // Punctuation glues if the compiler's lexer takes more than the first token from the two.
            val start = text.length - length
            val joined = StringBuilder(6).append(text, start, text.length).append(first, 0, minOf(2, first.length))
            val glued = K.ofPunctuation(
                joined[0], if (joined.length > 1) joined[1] else '\u0000', if (joined.length > 2) joined[2] else '\u0000',
            )
            return glued == null || glued.spelling!!.length != length
        }
    }
}
