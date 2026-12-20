package com.anthropic.rattle.ide.rattle.macros

import com.anthropic.rattle.ide.rattle.macros.MacroTokenKind as K

/** The steps that one call may still take: those of matching, and the tokens that it writes (`Fuel` in `lib.rt`). */
internal class Fuel(private var steps: Long) {
    fun spend(count: Int) {
        steps -= count
        if (steps < 0) fail(ExpansionError.REACHED_STEP_LIMIT)
    }
}

/** What a variable matched: the tokens from [first] up to [after], which end at the offset [end] (`Value` in `fragment.rt`). */
internal class FragmentValue(
    val variable: MacroVariable,
    val tokens: MacroTokens,
    /** The index of its first token, and where it starts: that is inside the token if a `>>` was split. */
    val first: Int,
    val start: Int,
    /** The index after its last token, and where it ends: that is inside the last token if a `>>` was split. */
    val after: Int,
    val end: Int,
    /** Whether it was a fragment already, whose brackets this one replaces. */
    val isPassedOn: Boolean,
) {
    val isOneToken: Boolean get() = after == first + 1 && start < end && !tokens.kind(first).isOpener

}

/** What a rule matched, as a tree: a variable's value, a repetition with its iterations, or an iteration. */
internal class MatchNode(val type: Int, val key: Int, val value: FragmentValue?) {
    var children: ArrayList<MatchNode>? = null

    fun add(child: MatchNode) {
        val list = children ?: ArrayList<MatchNode>(4).also { children = it }
        list.add(child)
    }

    /** Whether it binds the variable, or is a repetition or an iteration around where the matcher declares it. */
    fun binds(variable: MacroVariable, tokens: MacroTokens): Boolean = when (type) {
        BIND -> value!!.variable === variable
        else -> variable.nameToken > key && variable.nameToken < tokens.after(key) - 1
    }

    companion object {
        const val ROOT = 0
        const val BIND = 1
        const val ENTER = 2
        const val ITERATE = 3
    }
}

/**
 * Matches a call against one rule. As `compiler/syntax/expand/src/matcher.rt`, it follows every way through
 * the rule at once and never backtracks: at each token, the ways that take that token go on, unless one way
 * wants a fragment there or is at its end. Then that has to be the only way left, or the match is ambiguous.
 */
internal class RuleMatcher(
    private val definition: MacroDefinition,
    private val rule: MacroRule,
    private val input: MacroTokens,
    private val session: FragmentParser.Session,
    private val fuel: Fuel,
    /** A session over the arguments up to an offset, for a parser that isn't the fallback one. */
    private val prefixSession: (Int) -> FragmentParser.Session,
) {
    private val rules = definition.tokens
    private val program = rule.program
    private val stepCount = program.size / 2

    // The token that the ways are at. A fragment that ends inside a `>>` leaves the rest of that token.
    private var tokenIndex = 0
    private var tokenStart = input.start(0)

    // The events of all the ways, each with the one before it on its way.
    private val eventTypes = IntList()
    private val eventKeys = IntList()
    private val eventBefore = IntList()
    private val eventValues = ArrayList<FragmentValue?>()

    /** Where the match stopped, for a call that no rule matches. */
    var reached = 0
        private set

    /** The tree of what the rule matched, or `null` if it doesn't match. */
    fun match(): MatchNode? {
        var ways = IntList()
        var moved = IntList()
        val claims = IntList()
        ways.add(0)
        ways.add(-1)

        while (true) {
            reached = tokenStart
            while (!ways.isEmpty()) {
                val latest = ways.removeLast()
                val place = ways.removeLast()
                fuel.spend(1)
                if (place == stepCount) {
                    if (tokenIndex >= input.size) addClaim(claims, place, latest, FINISH, 0)
                    continue
                }
                val argument = program[place * 2 + 1]
                when (program[place * 2]) {
                    MatcherProgram.JUMP -> addWay(ways, argument, latest)
                    MatcherProgram.FORK -> {
                        addWay(ways, place + 1, latest)
                        addWay(ways, argument, latest)
                    }
                    MatcherProgram.ENTER -> addWay(ways, place + 1, record(MatchNode.ENTER, argument, latest, null))
                    MatcherProgram.ITERATE -> addWay(ways, place + 1, record(MatchNode.ITERATE, argument, latest, null))
                    MatcherProgram.TOKEN -> if (isSame(argument)) addWay(moved, place + 1, latest)
                    MatcherProgram.VARIABLE -> {
                        val end = fragmentEnd(definition.fragmentOf(rule.variables[argument]))
                        if (end >= 0) addClaim(claims, place + 1, latest, argument, end)
                    }
                }
            }

            if (claims.isEmpty()) {
                if (moved.isEmpty()) return null
                val swapped = ways
                ways = moved
                moved = swapped
                moveTo(tokenIndex + 1)
                continue
            }
            if (claims.size > CLAIM_SIZE || !moved.isEmpty()) fail(ExpansionError.AMBIGUOUS_MATCH, tokenStart)

            val place = claims[0]
            val latest = claims[1]
            val variable = claims[2]
            if (variable == FINISH) return tree(latest)
            val value = take(rule.variables[variable], claims[3])
            claims.truncate(0)
            addWay(ways, place, record(MatchNode.BIND, variable, latest, value))
        }
    }

    private fun addWay(ways: IntList, place: Int, latest: Int) {
        ways.add(place)
        ways.add(latest)
    }

    private fun addClaim(claims: IntList, place: Int, latest: Int, variable: Int, end: Int) {
        claims.add(place)
        claims.add(latest)
        claims.add(variable)
        claims.add(end)
    }

    private fun record(type: Int, key: Int, before: Int, value: FragmentValue?): Int {
        eventTypes.add(type)
        eventKeys.add(key)
        eventBefore.add(before)
        eventValues.add(value)
        return eventTypes.size - 1
    }

    /** The events of one way, from its first to the one at `latest`, as a tree. */
    private fun tree(latest: Int): MatchNode {
        val chain = IntList()
        var event = latest
        while (event >= 0) {
            chain.add(event)
            event = eventBefore[event]
        }

        val root = MatchNode(MatchNode.ROOT, -1, null)
        val open = ArrayList<MatchNode>()
        open.add(root)
        for (position in chain.size - 1 downTo 0) {
            val index = chain[position]
            val node = MatchNode(eventTypes[index], eventKeys[index], eventValues[index])
            // What the node is declared at: an iteration around that is its parent.
            val declared = when (node.type) {
                MatchNode.BIND -> node.value!!.variable.nameToken
                else -> node.key
            }
            while (open.size > 1) {
                val top = open[open.size - 1]
                val isParent = when (node.type) {
                    MatchNode.ITERATE -> top.type == MatchNode.ENTER && top.key == node.key
                    else -> top.type == MatchNode.ITERATE && declared > top.key && declared < rules.after(top.key) - 1
                }
                if (isParent) break
                open.removeAt(open.size - 1)
            }
            open[open.size - 1].add(node)
            if (node.type != MatchNode.BIND) open.add(node)
        }
        return root
    }

    private fun kind(): K =
        if (tokenStart == input.start(tokenIndex)) {
            input.kind(tokenIndex)
        } else {
            MacroLexer.punctuationAt(input.text, tokenStart, input.end(tokenIndex)) ?: K.UNKNOWN
        }

    private fun moveTo(index: Int) {
        tokenIndex = index
        tokenStart = input.start(index)
    }

    /** Whether the token here is like the one at `wanted` in the rules (`is_same`). Brackets of fragments never are. */
    private fun isSame(wanted: Int): Boolean {
        val kind = kind()
        val wantedKind = rules.kind(wanted)
        if (kind == K.FRAGMENT_OPEN || kind == K.FRAGMENT_CLOSE || kind == K.END) return false
        if (kind != wantedKind && kind != K.IDENTIFIER) return false
        return when (kind) {
            K.IDENTIFIER, K.LIFETIME, K.NUMBER, K.QUOTED, K.RESERVED, K.UNKNOWN, K.DOLLAR ->
                sameSpelling(tokenIndex, wanted)
            else -> input.startsPair(tokenIndex) == rules.startsPair(wanted)
        }
    }

    private fun sameSpelling(index: Int, wanted: Int): Boolean {
        val length = input.end(index) - input.start(index)
        if (length != rules.end(wanted) - rules.start(wanted)) return false
        val text = input.text
        val wantedText = rules.text
        val start = input.start(index)
        val wantedStart = rules.start(wanted)
        for (offset in 0 until length) if (text[start + offset] != wantedText[wantedStart + offset]) return false
        return true
    }

    /**
     * Where a fragment of this kind that starts at the token ends, or -1 if none can start with it
     * (`fragment_end` and `other_end` in `fragment.rt`).
     */
    private fun fragmentEnd(fragment: FragmentKind): Int {
        val kind = kind()
        if (kind.isCloser) return -1
        val inner = if (kind == K.FRAGMENT_OPEN) input.fragmentKind(tokenIndex) else null
        if (fragment == FragmentKind.STMT) {
            if (inner == FragmentKind.STMT) return input.treeEnd(tokenIndex)
            if (kind == K.POUND || kind == K.SEMICOLON) fail(ExpansionError.UNSUPPORTED_INPUT, tokenStart)
            // A passed-on path would be a struct's name here, though an `$e:expr` ends before the brace.
            val namesStruct = inner == FragmentKind.PATH && input.isA(input.after(tokenIndex), K.OPEN_BRACE)
            if (namesStruct || goesOnAfterBracedMacro()) fail(ExpansionError.UNSUPPORTED_INPUT, tokenStart)
            return parsed(fragment, kind)
        }

        val tree = input.treeEnd(tokenIndex)
        val startsPair = input.startsPair(tokenIndex)
        val isWord = isWord(kind)
        when {
            fragment == FragmentKind.TT -> return tree
            fragment == FragmentKind.LIFETIME && kind == K.LIFETIME -> return tree
            startsPair && (fragment == FragmentKind.ITEM || (kind == K.DOT_DOT && fragment in EXPRESSION_OR_PATTERN)) ->
                fail(ExpansionError.UNSUPPORTED_INPUT, tokenStart)
            startsPair -> return -1
            inner != null && inner == fragment && (fragment == FragmentKind.META || fragment == FragmentKind.VIS ||
                fragment == FragmentKind.TY || fragment == FragmentKind.BLOCK) -> return tree
            fragment in EXPRESSION_OR_PATTERN && inner == FragmentKind.EXPR && endsFragment(input.after(tokenIndex)) ->
                return tree
            fragment == FragmentKind.EXPR && (kind == K.IDENTIFIER || kind == K.NUMBER || kind == K.QUOTED) &&
                tokenStart == input.start(tokenIndex) && endsFragment(tokenIndex + 1) -> return tree
            fragment == FragmentKind.IDENT -> return if (isWord) tree else -1
            fragment == FragmentKind.LITERAL -> {
                if (inner == FragmentKind.EXPR && input.isA(tokenIndex + 1, K.POUND)) {
                    fail(ExpansionError.UNSUPPORTED_INPUT, tokenStart)
                }
                return literalEnd()
            }
            fragment == FragmentKind.VIS -> {
                if (inner != null || kind == K.COMMA) return tokenStart
                // A visibility may be empty, but only before a word or a type.
                if (!isWord && !mayStartType(kind) && ask(FragmentKind.TY) == FragmentParser.NO_FRAGMENT) return -1
                return visibilityEnd(kind)
            }
            fragment == FragmentKind.EXPR && kind == K.LET -> return -1
            (fragment == FragmentKind.PATH || fragment == FragmentKind.META) && (kind == K.LT || kind == K.SHL) -> return -1
            (fragment == FragmentKind.PAT || fragment == FragmentKind.PAT_PARAM) && kind == K.DOT_DOT_EQ -> return -1
            fragment == FragmentKind.LIFETIME -> return -1
            fragment == FragmentKind.BLOCK && kind != K.OPEN_BRACE -> return -1
        }
        if (inner != null && !takes(fragment, inner)) return -1
        return parsed(fragment, kind)
    }

    /** Asks the grammar, and refuses what it may have misread (`parsed_end` and `may_differ` in `fragment.rt`). */
    private fun parsed(fragment: FragmentKind, kind: K): Int {
        var end = ask(fragment)
        if (end == FragmentParser.NO_FRAGMENT) {
            val isWordOfPath = isWord(kind) && (fragment == FragmentKind.PATH || fragment == FragmentKind.META)
            if (isWordOfPath || mayStart(fragment, kind)) fail(ExpansionError.UNSUPPORTED_INPUT, tokenStart)
            return -1
        }
        if (fragment != FragmentKind.STMT) {
            val earlier = earlierEnd(fragment, if (end >= 0) end else Int.MAX_VALUE)
            if (earlier >= 0) end = earlier
        }
        if (end < 0) fail(ExpansionError.SYNTAX, tokenStart)
        if (end < tokenStart) return -1
        if (mayGoOn(fragment, end)) fail(ExpansionError.UNSUPPORTED_INPUT, end)
        return end
    }

    /**
     * The grammar may have read past a tree after which the fragment, if it is complete, has to end
     * (`earlier_end`). `reached` is how far it read. Most of this is about the brackets of earlier fragments,
     * which the grammar sees through or takes for something else.
     */
    private fun earlierEnd(fragment: FragmentKind, reached: Int): Int {
        if (tokenStart != input.start(tokenIndex)) return -1
        val isPattern = fragment == FragmentKind.PAT || fragment == FragmentKind.PAT_PARAM
        var token = tokenIndex
        while (true) {
            val next = input.after(token)
            val after = input.kind(next)
            if (input.start(next) >= reached || after.isCloser) return -1
            val before = input.kind(token)
            val inner = input.fragmentKind(token)
            val nextInner = input.fragmentKind(next)

            // An attribute's value is an expression, and its name isn't.
            val isInExpression = fragment == FragmentKind.EXPR || (fragment == FragmentKind.META && token != tokenIndex)
            val mayEnd = when {
                // That depends on whether the path is a value or a cast's type.
                inner == FragmentKind.PATH && after == K.BANG && isInExpression ->
                    fail(ExpansionError.UNSUPPORTED_INPUT, input.start(token))
                // The compiler's parser reads any `A<B>(C)` as it does `Fn<l>(C)`.
                (before == K.GT || before == K.SHR) && after == K.OPEN_PAREN &&
                    (fragment == FragmentKind.TY || fragment == FragmentKind.PATH) ->
                    fail(ExpansionError.UNSUPPORTED_INPUT, input.start(token))
                inner == FragmentKind.PATH && after == K.OPEN_BRACE -> isInExpression
                // The parser would take a lone `..` for the start of a range.
                (inner == FragmentKind.PAT || inner == FragmentKind.PAT_PARAM) && isPattern -> after != K.OR
                // The parser may not have been shown this attribute.
                after == K.POUND -> fragment != FragmentKind.ITEM
                else -> mayBeMisread(before, inner, after, nextInner, input.isA(next + 1, K.DOT_DOT))
            }
            if (mayEnd) {
                fuel.spend((minOf(reached, input.endOffset) - tokenStart) / 16 + 1)
                val end = when (session) {
                    is ReferenceFragmentParser.TokenSession -> session.fragmentEndAt(fragment, tokenIndex, tokenStart, next)
                    else -> prefixSession(input.start(next)).fragmentEnd(fragment, tokenStart)
                }
                if (end >= 0) return end
            }
            token = next
        }
    }

    /** Whether the grammar could mistake what follows for more of something that is complete (`may_be_misread`). */
    private fun mayBeMisread(before: K, inner: FragmentKind?, after: K, nextInner: FragmentKind?, startsWithDots: Boolean): Boolean {
        // It doesn't see these brackets.
        if (nextInner == FragmentKind.ITEM || nextInner == FragmentKind.META || nextInner == FragmentKind.STMT ||
            nextInner == FragmentKind.VIS
        ) {
            return true
        }
        val isPattern = nextInner == FragmentKind.PAT || nextInner == FragmentKind.PAT_PARAM
        if (isPattern && startsWithDots) return true
        // An operand or a bound is optional here.
        val isOptional = before == K.RETURN || before == K.BREAK || before == K.LIFETIME || before == K.DOT_DOT ||
            before == K.DYN || before == K.IMPL || before == K.PLUS
        if (isOptional && (isPattern || nextInner == FragmentKind.TY || after == K.UNDERSCORE)) return true
        // It takes some types for paths.
        return inner == FragmentKind.TY && after == K.BANG
    }

    /** `m! { .. }` ends a statement as a block does, which the grammar of expressions doesn't know. */
    private fun goesOnAfterBracedMacro(): Boolean {
        var ahead = tokenIndex
        while (ahead < input.size) {
            val kind = input.kind(ahead)
            val isName = kind == K.COLON_COLON || kind == K.CRATE || kind == K.IDENTIFIER || kind == K.SELF_VALUE ||
                kind == K.SUPER || input.fragmentKind(ahead) == FragmentKind.PATH
            if (!isName) break
            ahead = input.after(ahead)
        }
        if (!input.isA(ahead, K.BANG) || !input.isA(ahead + 1, K.OPEN_BRACE)) return false
        val next = input.kind(input.after(ahead + 1))
        return !next.isCloser && next != K.COMMA && next != K.SEMICOLON && next != K.FAT_ARROW && next != K.DOT &&
            next != K.QUESTION
    }

    private fun ask(fragment: FragmentKind): Int = when (session) {
        is ReferenceFragmentParser.TokenSession -> session.fragmentEndAt(fragment, tokenIndex, tokenStart)
        else -> session.fragmentEnd(fragment, tokenStart)
    }

    /** Which brackets of an earlier fragment may start a fragment that the grammar reads. */
    private fun takes(fragment: FragmentKind, inner: FragmentKind): Boolean = when (fragment) {
        FragmentKind.EXPR -> inner == FragmentKind.EXPR || inner == FragmentKind.LITERAL ||
            inner == FragmentKind.BLOCK || inner == FragmentKind.PATH
        FragmentKind.PAT, FragmentKind.PAT_PARAM -> inner == FragmentKind.PAT || inner == FragmentKind.PAT_PARAM ||
            inner == FragmentKind.EXPR || inner == FragmentKind.LITERAL || inner == FragmentKind.PATH
        FragmentKind.TY -> inner == FragmentKind.PATH
        FragmentKind.PATH, FragmentKind.META -> inner == FragmentKind.PATH || inner == FragmentKind.TY
        FragmentKind.ITEM -> true
        else -> false
    }

    /** A word is what an `ident` takes: any name or keyword but `_`. */
    private fun isWord(kind: K): Boolean {
        if (kind == K.UNDERSCORE || kind == K.QUOTED || tokenStart != input.start(tokenIndex)) return false
        return tokenStart < input.end(tokenIndex) && MacroLexer.isWordStart(input.text[tokenStart])
    }

    private fun endsFragment(index: Int): Boolean {
        val kind = input.kind(index)
        return kind.isCloser || kind == K.COMMA || kind == K.SEMICOLON || kind == K.FAT_ARROW
    }

    /** A literal, perhaps after a `-`, or an earlier fragment that is one. */
    private fun literalEnd(): Int {
        val index = pastSign(tokenIndex)
        val isLiteral = when (input.fragmentKind(index)) {
            FragmentKind.EXPR -> {
                val inside = pastSign(index + 1)
                (isLiteral(input.kind(inside)) || input.fragmentKind(inside) == FragmentKind.LITERAL) &&
                    input.after(inside) + 1 == input.after(index)
            }
            FragmentKind.LITERAL -> true
            else -> isLiteral(input.kind(index))
        }
        return if (isLiteral) input.treeEnd(index) else -1
    }

    private fun pastSign(index: Int): Int = if (input.isA(index, K.MINUS)) input.after(index) else index

    private fun isLiteral(kind: K): Boolean = kind == K.NUMBER || kind == K.QUOTED || kind == K.TRUE || kind == K.FALSE

    /** `pub`, `pub(crate)`, `pub(self)`, `pub(super)` or `pub(in path)`, or nothing (`visibility` in the parser). */
    private fun visibilityEnd(kind: K): Int {
        if (kind != K.PUB) return tokenStart
        val open = tokenIndex + 1
        if (!input.isA(open, K.OPEN_PAREN)) return input.end(tokenIndex)
        val second = input.kind(open + 1)
        val isRestriction = second == K.IN ||
            ((second == K.CRATE || second == K.SELF_VALUE || second == K.SUPER) && input.isA(open + 2, K.CLOSE_PAREN))
        return if (isRestriction) input.treeEnd(open) else input.end(tokenIndex)
    }

    private fun mayStartType(kind: K): Boolean = mayStart(FragmentKind.TY, kind)

    /** Whether this token may start a form of the fragment that the compiler's parser lacks. */
    private fun mayStart(fragment: FragmentKind, kind: K): Boolean = when {
        fragment == FragmentKind.ITEM -> true
        kind == K.FRAGMENT_OPEN || kind == K.RESERVED || kind == K.GHOST || kind == K.REQUIRES || kind == K.ENSURES -> true
        fragment == FragmentKind.EXPR || fragment == FragmentKind.STMT -> kind == K.POUND || kind == K.CONST
        fragment == FragmentKind.TY -> kind == K.EXTERN || kind == K.IMPL || kind == K.QUESTION || kind == K.LIFETIME
        fragment == FragmentKind.META -> kind == K.UNSAFE
        else -> false
    }

    /** Whether a form that the compiler's parser lacks goes on past `end`: a type `A + B`, or a `...`. */
    private fun mayGoOn(fragment: FragmentKind, end: Int): Boolean {
        val next = input.indexAt(end)
        if (next > 0 && input.end(next - 1) > end) return false
        return when (input.kind(next)) {
            K.PLUS -> fragment == FragmentKind.TY
            K.DOT -> next > 0 && input.isA(next - 1, K.DOT_DOT) && input.end(next - 1) == end
            else -> false
        }
    }

    /**
     * Moves past the token trees that start before `end`, and gives what they are (`take`). A type may end in
     * the middle of a `>>`, which leaves a `>` to match.
     */
    private fun take(variable: MacroVariable, end: Int): FragmentValue {
        val first = tokenIndex
        val start = tokenStart
        var stop = start
        while (tokenStart < end && !kind().isCloser) {
            if (end < input.end(tokenIndex)) {
                stop = end
                tokenStart = end
            } else {
                stop = input.treeEnd(tokenIndex)
                moveTo(input.after(tokenIndex))
            }
        }

        // A fragment that is passed on gets new brackets. A path keeps its own too, so that it stays one.
        val inner = if (start == input.start(first)) input.fragmentKind(first) else null
        val fragment = variable.kind
        val isPassedOn = inner != null && input.after(first) == tokenIndex && fragment != FragmentKind.TT &&
            !(fragment == FragmentKind.EXPR && inner == FragmentKind.PATH) &&
            !((fragment == FragmentKind.PAT || fragment == FragmentKind.PAT_PARAM) &&
                (inner == FragmentKind.PATH || inner == FragmentKind.EXPR))
        if (isPassedOn && first + 1 < input.after(first) - 1) {
            val close = input.after(first) - 1
            // The text ends with its last token: a parenthesis that the engine wrote may follow that.
            return FragmentValue(variable, input, first + 1, input.start(first + 1), close, input.end(close - 1), true)
        }
        val after = if (tokenStart == input.start(tokenIndex)) tokenIndex else tokenIndex + 1
        return FragmentValue(variable, input, first, start, after, stop, isPassedOn)
    }

    private companion object {
        const val FINISH = -1
        const val CLAIM_SIZE = 4
        val EXPRESSION_OR_PATTERN = setOf(FragmentKind.EXPR, FragmentKind.PAT, FragmentKind.PAT_PARAM)
    }
}
