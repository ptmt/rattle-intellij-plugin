package com.anthropic.rattle.ide.rattle.macros

import com.anthropic.rattle.ide.rattle.macros.MacroTokenKind as K

/** A `path!(..)` in a text, or a `macro_rules! name { .. }`. The offsets are in that text. */
class MacroCallSite internal constructor(
    /** The path as it is written, without spaces: `vec`, `crate::assert`, or `macro_rules` for a definition. */
    val path: String,
    val pathStart: Int,
    /** The name that a `macro_rules!` defines, or `null` for a call. */
    val definedName: String?,
    val delimiter: Delimiter,
    /** What is between the brackets: a call's arguments, or a definition's rules. */
    val argumentsStart: Int,
    val argumentsEnd: Int,
    /** After the closing bracket. */
    val end: Int,
    /** The tokens just before and after it, which say where it stands. */
    internal val before: K?,
    internal val after: K?,
    /** Where the token after it ends, or -1. */
    internal val afterEnd: Int,
) {
    val isDefinition: Boolean get() = definedName != null

    /** The rules of a definition with their brackets, as [MacroDefinition.parse] takes them. */
    val rulesStart: Int get() = argumentsStart - 1

    override fun toString(): String = if (isDefinition) "macro_rules! $definedName" else "$path!"
}

/**
 * Finds the calls of macros in a text by its tokens alone, which is all that a macro's expansion needs:
 * a path, a `!` and brackets. The PSI knows better where a call is in a file.
 */
object MacroCalls {
    /**
     * The calls and the definitions in a text, in order. A call inside another call's arguments or inside a
     * definition's rules isn't found: those are tokens until the outer macro has written them. `prove! { .. }`
     * is no macro's call. Antt text is passed over, as far as [AnttFinder] finds it.
     */
    fun find(text: CharSequence): List<MacroCallSite> = try {
        find(MacroLexer.lex(text, findAntt = true))
    } catch (failure: ExpansionFailure) {
        emptyList()
    }

    internal fun find(tokens: MacroTokens): List<MacroCallSite> {
        val found = ArrayList<MacroCallSite>()
        var index = 0
        while (index < tokens.size) {
            if (tokens.opensAntt(index)) {
                index += 2
                continue
            }
            val site = callAt(tokens, index)
            if (site != null) {
                found.add(site)
                index = tokens.indexAt(site.end)
                // A zero-width bracket of a fragment may end at the same place.
                while (index < tokens.size && tokens.start(index) < site.end) index++
                continue
            }
            // A path that calls nothing is passed as a whole, so that its last name starts no call.
            val pathEnd = pathEnd(tokens, index)
            index = if (pathEnd > index) pathEnd else index + 1
        }
        return found
    }

    /** The call that these tokens are, if they are nothing else. A fragment's brackets around it don't count. */
    internal fun wholeCall(tokens: MacroTokens, first: Int, after: Int): MacroCallSite? {
        var start = first
        var end = after
        while (start < end && tokens.isA(start, K.FRAGMENT_OPEN) && tokens.after(start) == end) {
            start++
            end--
        }
        val site = callAt(tokens, start) ?: return null
        if (site.isDefinition) return null
        val last = if (end > 0) tokens.end(end - 1) else 0
        return if (site.end == last) site else null
    }

    /** Where the path that starts at this token ends: `a::b`, `::a`, `$crate::a`. It is `index` if none starts there. */
    private fun pathEnd(tokens: MacroTokens, index: Int): Int {
        var at = index
        if (tokens.isA(at, K.DOLLAR) && tokens.isA(at + 1, K.CRATE)) at++
        if (tokens.isA(at, K.COLON_COLON)) at++
        if (!isName(tokens.kind(at))) return index
        at++
        while (tokens.isA(at, K.COLON_COLON) && isName(tokens.kind(at + 1))) at += 2
        return at
    }

    private fun isName(kind: K): Boolean =
        kind == K.IDENTIFIER || kind == K.CRATE || kind == K.SUPER || kind == K.SELF_VALUE

    private fun callAt(tokens: MacroTokens, index: Int): MacroCallSite? {
        // A `$p:path` that a macro wrote names the macro as well as the path's own tokens do.
        val isFragment = tokens.fragmentKind(index) == FragmentKind.PATH
        val pathEnd = if (isFragment) tokens.after(index) else pathEnd(tokens, index)
        if (pathEnd == index || !tokens.isA(pathEnd, K.BANG)) return null
        val path = buildString {
            for (part in index until pathEnd) {
                if (!tokens.isA(part, K.FRAGMENT_OPEN) && !tokens.isA(part, K.FRAGMENT_CLOSE)) append(tokens.spelling(part))
            }
        }
        var open = pathEnd + 1
        var definedName: String? = null
        if (path == "macro_rules") {
            // The name may be a variable of a macro that writes this one.
            if (tokens.isA(open, K.DOLLAR)) open++
            if (tokens.kind(open).isOpener) return null
            definedName = tokens.spelling(open).toString()
            open++
        } else if (path == "prove") {
            return null
        }
        val delimiter = when (tokens.kind(open)) {
            K.OPEN_PAREN -> Delimiter.PARENTHESIS
            K.OPEN_BRACKET -> Delimiter.BRACKET
            K.OPEN_BRACE -> Delimiter.BRACE
            else -> return null
        }
        val close = tokens.after(open) - 1
        var before = index - 1
        while (before >= 0 && (tokens.isA(before, K.FRAGMENT_OPEN) || tokens.isA(before, K.FRAGMENT_CLOSE))) before--
        var after = close + 1
        while (tokens.isA(after, K.FRAGMENT_OPEN) || tokens.isA(after, K.FRAGMENT_CLOSE)) after++
        return MacroCallSite(
            path, tokens.start(index), definedName, delimiter, tokens.end(open), tokens.start(close), tokens.end(close),
            if (before >= 0) tokens.kind(before) else null,
            if (after < tokens.size) tokens.kind(after) else null,
            if (after < tokens.size) tokens.end(after) else -1,
        )
    }
}

/** Puts the expansions of the calls that a macro wrote in the place of those calls. */
object MacroExpansions {
    /** A call in an expansion, and what goes in its place. */
    class Replacement(
        /** Where the call is in the outer expansion, from its path to its closing bracket. */
        val callStart: Int,
        val callEnd: Int,
        /** Where its arguments start there, which is what [inner]'s map counts from. */
        val argumentsStart: Int,
        /** What the call expands to. */
        val inner: ExpansionResult.Expanded,
        /**
         * Whether the expansion stands in parentheses, as that of a call in an expression, a pattern or a
         * type has to if it is more than one token tree. A call among statements or items takes none.
         */
        val inParentheses: Boolean,
    )

    /** [outer] with one call replaced. See [spliceAll]. */
    fun splice(
        outer: ExpansionResult.Expanded,
        callStart: Int,
        callEnd: Int,
        argumentsStart: Int,
        inner: ExpansionResult.Expanded,
        inParentheses: Boolean,
    ): ExpansionResult.Expanded = spliceAll(outer, listOf(Replacement(callStart, callEnd, argumentsStart, inner, inParentheses)))

    /**
     * [outer] with each call replaced by its expansion. The calls don't overlap. The result maps to the
     * sources of [outer]: what an inner expansion copied from its arguments is a copy of whatever the outer
     * one copied there. Its definitions are those of [outer] and then those of the inner ones, each once.
     * This takes time in the size of the result, however many calls there are.
     */
    fun spliceAll(outer: ExpansionResult.Expanded, replacements: List<Replacement>): ExpansionResult.Expanded {
        if (replacements.isEmpty()) return outer
        val ordered = replacements.sortedBy { it.callStart }
        val text = StringBuilder(outer.text.length + ordered.sumOf { it.inner.text.length + 2 })
        val map = ExpansionRangeMap.Builder()
        val fragments = FragmentRanges.Builder()
        val definitions = ArrayList<MacroDefinition?>(outer.rangeMap.definitions())
        val numbers = java.util.IdentityHashMap<MacroDefinition, Int>()
        for ((index, definition) in definitions.withIndex()) if (definition != null) numbers.putIfAbsent(definition, index + 1)

        // How far the text after each call has moved.
        val shifts = IntArray(ordered.size)
        var position = 0
        var recovered = outer.recovered
        for ((index, replacement) in ordered.withIndex()) {
            val inner = replacement.inner
            text.append(outer.text, position, replacement.callStart)
            outer.rangeMap.addRange(map, position, replacement.callStart, text.length - replacement.callStart)
            if (replacement.inParentheses) text.append('(')
            val innerStart = text.length
            text.append(inner.text)
            if (replacement.inParentheses) text.append(')')

            // The inner map's definitions get the numbers that they have in the result.
            val innerDefinitions = inner.rangeMap.definitions()
            val sources = IntArray(innerDefinitions.size + 1)
            for ((source, definition) in innerDefinitions.withIndex()) {
                sources[source + 1] = if (definition == null) {
                    definitions.add(null)
                    definitions.size
                } else {
                    numbers.getOrPut(definition) {
                        definitions.add(definition)
                        definitions.size
                    }
                }
            }
            inner.rangeMap.addComposed(map, outer.rangeMap, replacement.argumentsStart, innerStart, sources)
            for (fragment in 0 until inner.fragments.size) {
                fragments.add(
                    inner.fragments.start(fragment) + innerStart, inner.fragments.end(fragment) + innerStart,
                    inner.fragments.kind(fragment), inner.fragments.isParenthesized(fragment),
                )
            }
            position = replacement.callEnd
            shifts[index] = text.length - position
            recovered = recovered ?: inner.recovered
        }
        text.append(outer.text, position, outer.text.length)
        outer.rangeMap.addRange(map, position, outer.text.length, text.length - outer.text.length)

        // A fragment around a call grows with it. One inside a call went into the macro.
        for (fragment in 0 until outer.fragments.size) {
            val start = outer.fragments.start(fragment)
            val end = outer.fragments.end(fragment)
            val before = lastEndingBy(ordered, start)
            val after = lastEndingBy(ordered, end)
            val startsInside = before + 1 < ordered.size && ordered[before + 1].callStart < start
            val endsInside = after + 1 < ordered.size && ordered[after + 1].callStart < end
            if (startsInside || endsInside) continue
            fragments.add(
                start + (if (before >= 0) shifts[before] else 0), end + (if (after >= 0) shifts[after] else 0),
                outer.fragments.kind(fragment), outer.fragments.isParenthesized(fragment),
            )
        }
        return ExpansionResult.Expanded(text.toString(), map.build(definitions), fragments.build(), outer.rule, recovered)
    }

    /** The index of the last replacement whose call ends at `offset` or before it, or -1. */
    private fun lastEndingBy(ordered: List<Replacement>, offset: Int): Int {
        var low = 0
        var high = ordered.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (ordered[middle].callEnd <= offset) low = middle + 1 else high = middle
        }
        return low - 1
    }

    /** A part of an expansion that a call wrote, with the tokens that stand around it. */
    private class Written(val start: Int, val end: Int, val before: K?, val after: K?)

    /** See [MacroExpander.expandFully]. */
    internal fun expandCalls(
        expander: MacroExpander,
        first: ExpansionResult.Expanded,
        context: ExpansionContext,
        resolve: (String) -> ResolvedMacro?,
        onFailure: ((path: String, failure: ExpansionResult.Failed) -> Unit)?,
    ): ExpansionResult.Expanded {
        var current = first
        // Each pass expands the calls that the pass before wrote, so its number is how deeply they nest.
        var written = listOf(Written(0, first.text.length, null, null))
        var depth = 1
        var length = first.text.length.toLong()
        while (written.isNotEmpty()) {
            val replacements = ArrayList<Replacement>()
            val around = ArrayList<Written>()
            for (part in written) {
                val tokens = try {
                    MacroLexer.lex(current.text, part.start, part.end, findAntt = true)
                } catch (failure: ExpansionFailure) {
                    continue
                }
                for (site in MacroCalls.find(tokens)) {
                    if (site.isDefinition) continue
                    val resolved = resolve(site.path) ?: continue
                    val definition = resolved.definition
                    if (!definition.hasCallRules) continue
                    if (depth >= context.limits.maxDepth) fail(ExpansionError.REACHED_DEPTH_LIMIT)
                    // At the ends of what a call wrote stands what stood around that call.
                    val before = site.before ?: part.before
                    val after = site.after ?: part.after
                    val position = positionOf(site, before, after)
                    val result = expander.expand(
                        definition,
                        current.text.subSequence(site.argumentsStart, site.argumentsEnd),
                        context.with(crateReplacement = resolved.crateReplacement ?: context.crateReplacement, position = position),
                        current.fragments.slice(site.argumentsStart, site.argumentsEnd),
                    )
                    if (result !is ExpansionResult.Expanded) {
                        onFailure?.invoke(site.path, result as ExpansionResult.Failed)
                        continue
                    }
                    length += result.text.length
                    if (length > context.limits.maxExpandedLength) fail(ExpansionError.TOO_LARGE)
                    val inParentheses = position == ExpansionPosition.EXPRESSION && needsParentheses(before, after, result.text)
                    // A call that is an item takes its `;` with it, and so may one that writes whole statements.
                    val takesSemicolon = position == ExpansionPosition.STATEMENTS && site.after == K.SEMICOLON &&
                        site.delimiter != Delimiter.BRACE && endsItself(result.text)
                    val callEnd = if (takesSemicolon) site.afterEnd else site.end
                    replacements.add(Replacement(site.pathStart, callEnd, site.argumentsStart, result, inParentheses))
                    around.add(
                        if (inParentheses) Written(0, 0, K.OPEN_PAREN, K.CLOSE_PAREN) else Written(0, 0, before, after),
                    )
                }
            }
            if (replacements.isEmpty()) break
            current = spliceAll(current, replacements)

            // Only what the calls of this pass wrote can have new calls.
            var shift = 0
            written = replacements.mapIndexed { index, replacement ->
                val start = replacement.callStart + shift + (if (replacement.inParentheses) 1 else 0)
                val end = start + replacement.inner.text.length
                shift = end + (if (replacement.inParentheses) 1 else 0) - replacement.callEnd
                Written(start, end, around[index].before, around[index].after)
            }
            depth++
        }
        return current
    }

    /** A call between statements or items writes those. Any other writes one expression, pattern or type. */
    private fun positionOf(site: MacroCallSite, before: K?, after: K?): ExpansionPosition {
        // After a `]` stands an attribute's item. A call can't follow an index.
        val startsStatement = before == null || before == K.SEMICOLON || before == K.OPEN_BRACE || before == K.CLOSE_BRACE ||
            before == K.CLOSE_BRACKET
        val endsStatement = after == null || after == K.SEMICOLON || site.delimiter == Delimiter.BRACE
        // A call that ends a block is its value, so it is an expression too.
        return if (startsStatement && endsStatement) ExpansionPosition.STATEMENTS else ExpansionPosition.EXPRESSION
    }

    /** Whether an expansion is nothing, or ends with a `;`, or is an item: then a `;` after its call adds nothing. */
    private fun endsItself(expansion: String): Boolean {
        val text = expansion.trim()
        if (text.isEmpty() || text.endsWith(";")) return true
        if (!text.endsWith("}")) return false
        val word = text.takeWhile { MacroLexer.isWordPart(it) }
        return text.startsWith("#") || word in ITEM_WORDS
    }

    private val ITEM_WORDS = setOf(
        "pub", "fn", "struct", "enum", "union", "impl", "trait", "mod", "use", "type", "const", "static", "extern",
        "unsafe", "macro_rules",
    )

    private fun needsParentheses(before: K?, after: K?, expansion: String): Boolean {
        val standsAlone = when (before) {
            null, K.OPEN_PAREN, K.OPEN_BRACKET, K.OPEN_BRACE, K.CLOSE_BRACE, K.COMMA, K.SEMICOLON, K.FAT_ARROW, K.EQ,
            K.RETURN, K.COLON, K.LET -> true
            else -> false
        } && when (after) {
            null, K.CLOSE_PAREN, K.CLOSE_BRACKET, K.CLOSE_BRACE, K.COMMA, K.SEMICOLON, K.FAT_ARROW, K.EQ -> true
            else -> false
        }
        if (standsAlone) return false
        val tokens = try {
            MacroLexer.lex(expansion, findAntt = true)
        } catch (failure: ExpansionFailure) {
            return false
        }
        // A path, a call, a field and the like bind more tightly than anything around them.
        var index = 0
        while (index < tokens.size) {
            when (tokens.kind(index)) {
                K.IDENTIFIER, K.SELF_VALUE, K.SELF_TYPE, K.CRATE, K.SUPER, K.COLON_COLON, K.DOT, K.NUMBER, K.QUOTED, K.TRUE,
                K.FALSE, K.OPEN_PAREN, K.OPEN_BRACKET, K.QUESTION, K.AWAIT -> {}
                else -> return true
            }
            index = tokens.after(index)
        }
        return false
    }
}
