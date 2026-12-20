package com.anthropic.rattle.ide.rattle.macros

import com.anthropic.rattle.ide.rattle.macros.MacroTokenKind as K

/**
 * The fallback [FragmentParser]: a recognizer that needs no PSI, so the engine, its tests and the corpus
 * statistics run on it. The production parser should replace it, since it is only as good as this says:
 *
 * - It reads one level of token trees and never looks inside brackets. So `(1 +)` is an expression here, and
 *   a fragment with an error inside brackets matches where the compiler reports the error.
 * - Operators have no precedence: an expression is operands with operators between them. That gives the
 *   right end, but `a < b < c`, `a..b..c` and `x as T.f()` pass, which the grammar refuses.
 * - A closure's parameters are whatever stands before its closing `|`.
 * - An item ends at its first `;` or `{ .. }` outside the brackets of its header. Generic arguments are told
 *   from a body by counting `<` and `>`, which a `<` or `>>` in a constant argument without braces defeats.
 * - A function's clauses are skipped by their keywords. Contracts in other places of a header aren't known.
 * - It reports a syntax error ([FragmentParser.MALFORMED]) only where a fragment has started and its next
 *   part is missing, and never checks what follows the fragment.
 *
 * The grammar is that of the files in `compiler/syntax/src/parser`, and each function here names the one there.
 */
class ReferenceFragmentParser : FragmentParser {
    override fun open(text: CharSequence): FragmentParser.Session = try {
        TokenSession(MacroLexer.lex(text))
    } catch (failure: ExpansionFailure) {
        // Brackets that don't match: the engine has refused the text before it asks.
        FragmentParser.Session { _, _ -> FragmentParser.MALFORMED }
    }

    /** A session over tokens that are read already, which spares the engine a second lexing. */
    internal fun open(tokens: MacroTokens): TokenSession = TokenSession(tokens)

    internal class TokenSession(private val tokens: MacroTokens) : FragmentParser.Session {
        /** The brackets of fragments that the grammar reads through: an item, a statement and the like. */
        private val transparent: BooleanArray? = transparentBrackets(tokens)

        override fun fragmentEnd(kind: FragmentKind, offset: Int): Int {
            val index = tokens.indexAt(offset)
            return fragmentEndAt(kind, index, offset)
        }

        /**
         * The same, for the token at this index. `start` is inside it if a fragment before took a part of it.
         * With a `limit`, the tokens from that index on aren't there, as if the text ended before them.
         */
        fun fragmentEndAt(kind: FragmentKind, index: Int, start: Int, limit: Int = Int.MAX_VALUE): Int {
            if (index >= tokens.size || index >= limit || start != tokens.start(index)) return FragmentParser.NO_FRAGMENT
            val run = Run(tokens, transparent, index, minOf(limit, tokens.size))
            val isParsed = try {
                when (kind) {
                    FragmentKind.EXPR -> run.expression(true)
                    FragmentKind.TY -> run.type()
                    FragmentKind.PAT -> run.pattern()
                    FragmentKind.PAT_PARAM -> run.alternative()
                    FragmentKind.PATH -> run.path(true)
                    FragmentKind.META -> run.meta()
                    FragmentKind.BLOCK -> run.block()
                    FragmentKind.ITEM -> run.item()
                    FragmentKind.STMT -> run.statement()
                    FragmentKind.VIS -> run.visibility()
                    FragmentKind.IDENT, FragmentKind.TT, FragmentKind.LITERAL, FragmentKind.LIFETIME -> run.tokenTree(kind)
                }
            } catch (overflow: StackOverflowError) {
                false
            }
            if (!run.hasMoved()) {
                return if (isParsed && kind == FragmentKind.VIS) start else FragmentParser.NO_FRAGMENT
            }
            return if (isParsed) run.lastEnd else FragmentParser.MALFORMED
        }
    }

    /**
     * One parse. Each function takes what it names and says whether it was there. After a `false`, the
     * place tells an error from a fragment that can't start: only an error has moved on.
     */
    private class Run(
        private val tokens: MacroTokens,
        private val transparent: BooleanArray?,
        first: Int,
        /** The index at which the tokens end for this parse. */
        private val limit: Int,
    ) {
        private var index = first

        /** How many characters of the token are taken: a `>>` closes two lists of generic arguments. */
        private var taken = 0

        /** Where the last token that was taken ends. */
        var lastEnd = tokens.start(first)
            private set

        /** The first token that the grammar sees. */
        private val begin: Int

        init {
            pass()
            begin = index
        }

        fun hasMoved(): Boolean = index != begin || taken != 0

        // The cursor.

        private fun kind(): K = when {
            index >= limit -> K.END
            taken == 0 -> tokens.kind(index)
            else -> MacroLexer.punctuationAt(tokens.text, tokens.start(index) + taken, tokens.end(index)) ?: K.UNKNOWN
        }

        /** The kind of the token at this index, which is the end if it is past the limit. */
        private fun kindAt(at: Int): K = if (at >= limit) K.END else tokens.kind(at)

        private fun fragmentAt(at: Int): FragmentKind? = if (at >= limit) null else tokens.fragmentKind(at)

        private fun at(kind: K): Boolean = kind() == kind

        private fun second(): K = if (taken == 0) kindAt(index + 1) else K.UNKNOWN

        private fun secondIs(kind: K): Boolean = second() == kind

        private fun atWord(word: String): Boolean = taken == 0 && at(K.IDENTIFIER) && tokens.spells(index, word)

        private fun atByte(char: Char): Boolean {
            val offset = tokens.start(index) + taken
            return index < limit && offset < tokens.end(index) && tokens.text[offset] == char &&
                tokens.kind(index).ordinal in K.SHL_EQ.ordinal..K.AT.ordinal
        }

        private fun fragment(): FragmentKind? = if (taken == 0) fragmentAt(index) else null

        /** Whether an operand that may be left out is: one of these can't be it (`may_be_misread` in `fragment.rt`). */
        private fun atNoOperand(): Boolean {
            val fragment = fragment()
            return at(K.UNDERSCORE) || fragment == FragmentKind.PAT || fragment == FragmentKind.PAT_PARAM ||
                fragment == FragmentKind.TY
        }

        /** Takes the token. */
        private fun bump() {
            lastEnd = tokens.end(index)
            index++
            taken = 0
            pass()
        }

        /** Takes one character of the token, as the `>` of a `>>`. */
        private fun skipByte() {
            taken++
            lastEnd = tokens.start(index) + taken
            if (lastEnd >= tokens.end(index)) {
                index++
                taken = 0
                pass()
            }
        }

        /** Takes the token and, if it is a bracket, all up to the one that closes it. */
        private fun skipTree() {
            lastEnd = tokens.treeEnd(index)
            index = tokens.after(index)
            taken = 0
            pass()
        }

        private fun pass() {
            if (transparent == null) return
            while (index < limit && transparent[index]) index++
        }

        private fun eat(kind: K): Boolean {
            if (!at(kind)) return false
            bump()
            return true
        }

        private fun group(): Boolean {
            val kind = kind()
            if (kind != K.OPEN_PAREN && kind != K.OPEN_BRACKET && kind != K.OPEN_BRACE) return false
            skipTree()
            return true
        }

        private fun eatTree(kind: K): Boolean {
            if (!at(kind)) return false
            skipTree()
            return true
        }

        fun tokenTree(kind: FragmentKind): Boolean {
            val isOne = when (kind) {
                FragmentKind.IDENT -> at(K.IDENTIFIER) || kind().isKeyword && !at(K.UNDERSCORE)
                FragmentKind.LIFETIME -> at(K.LIFETIME)
                FragmentKind.LITERAL -> {
                    if (at(K.MINUS)) bump()
                    isLiteral()
                }
                else -> !kind().isCloser
            }
            if (isOne) skipTree()
            return isOne
        }

        // Expressions: `expressions.rt` and `primaries.rt`.

        /** `structs` is whether a path may start a struct literal. In a condition, the `{` starts the block. */
        fun expression(structs: Boolean): Boolean = operand(structs) && operators(structs)

        /** The operators and their right sides, with no precedence. */
        private fun operators(structs: Boolean): Boolean {
            while (true) {
                val kind = kind()
                when {
                    kind == K.AS -> {
                        bump()
                        if (!type()) return false
                    }
                    kind == K.DOT_DOT || kind == K.DOT_DOT_EQ -> {
                        bump()
                        if (!atExpressionEnd() && !atNoOperand() && (structs || !at(K.OPEN_BRACE)) && !operand(structs)) return false
                    }
                    isBinaryOperator(kind) -> {
                        bump()
                        if (!operand(structs)) return false
                    }
                    else -> return true
                }
            }
        }

        private fun isBinaryOperator(kind: K): Boolean = when (kind) {
            K.EQ, K.PLUS_EQ, K.MINUS_EQ, K.STAR_EQ, K.SLASH_EQ, K.PERCENT_EQ, K.AND_EQ, K.OR_EQ, K.CARET_EQ, K.SHL_EQ,
            K.SHR_EQ, K.OR_OR, K.AND_AND, K.EQ_EQ, K.NE, K.LT, K.LE, K.GT, K.GE, K.OR, K.CARET, K.AND, K.SHL, K.SHR,
            K.PLUS, K.MINUS, K.STAR, K.SLASH, K.PERCENT -> true
            else -> false
        }

        private fun atExpressionEnd(): Boolean {
            val kind = kind()
            return kind.isCloser || kind == K.SEMICOLON || kind == K.COMMA || kind == K.FAT_ARROW
        }

        /** The prefix operators, a primary expression, and its suffixes. */
        private fun operand(structs: Boolean): Boolean {
            while (true) {
                val kind = kind()
                if (kind == K.MINUS || kind == K.BANG || kind == K.STAR) {
                    bump()
                } else if (kind == K.AND || kind == K.AND_AND) {
                    bump()
                    if (atWord("raw") && (secondIs(K.CONST) || secondIs(K.MUT))) {
                        bump()
                        bump()
                    } else {
                        access()
                    }
                } else if (kind == K.DOT_DOT || kind == K.DOT_DOT_EQ) {
                    bump()
                    if (atExpressionEnd() || atNoOperand() || (!structs && at(K.OPEN_BRACE))) return true
                } else {
                    break
                }
            }
            return primary(structs) && suffixes()
        }

        private fun suffixes(): Boolean {
            while (true) {
                when (kind()) {
                    K.DOT -> {
                        bump()
                        if (!member()) return false
                    }
                    K.QUESTION -> bump()
                    K.OPEN_BRACKET, K.OPEN_PAREN -> skipTree()
                    else -> return true
                }
            }
        }

        /** What follows a `.`. */
        private fun member(): Boolean {
            if (eat(K.AWAIT) || eat(K.NUMBER)) return true
            if (!atName()) return false
            bump()
            if (atTurbofish()) {
                bump()
                return genericArgumentList() && eatTree(K.OPEN_PAREN)
            }
            if (at(K.OPEN_PAREN)) skipTree()
            return true
        }

        private fun isLiteral(): Boolean = at(K.NUMBER) || at(K.QUOTED) || at(K.TRUE) || at(K.FALSE)

        private fun primary(structs: Boolean): Boolean {
            val fragment = fragment()
            return when {
                atWord("prove") && secondIs(K.BANG) -> {
                    bump()
                    bump()
                    eatTree(K.OPEN_BRACE)
                }
                atPath() -> fromPath(structs)
                isLiteral() || at(K.UNDERSCORE) -> {
                    bump()
                    true
                }
                at(K.OPEN_PAREN) || at(K.OPEN_BRACKET) -> {
                    skipTree()
                    true
                }
                atBlockLike() -> blockLike()
                at(K.OR) || at(K.OR_OR) || at(K.MOVE) -> closure(structs)
                fragment == FragmentKind.EXPR || fragment == FragmentKind.LITERAL -> {
                    skipTree()
                    true
                }
                else -> keywordExpression(structs)
            }
        }

        private fun keywordExpression(structs: Boolean): Boolean = when {
            eat(K.RETURN) -> atExpressionEnd() || atNoOperand() || expression(true)
            eat(K.BREAK) -> {
                eat(K.LIFETIME)
                (!structs && at(K.OPEN_BRACE)) || atExpressionEnd() || atNoOperand() || expression(true)
            }
            eat(K.CONTINUE) -> {
                eat(K.LIFETIME)
                true
            }
            eat(K.LET) -> pattern() && eat(K.EQ) && expression(structs)
            at(K.ASYNC) -> {
                bump()
                if (at(K.OR) || at(K.OR_OR) || (at(K.MOVE) && (secondIs(K.OR) || secondIs(K.OR_OR)))) {
                    closure(structs)
                } else {
                    eat(K.MOVE)
                    clauses() && block()
                }
            }
            at(K.POUND) -> {
                while (at(K.POUND)) {
                    bump()
                    if (!eatTree(K.OPEN_BRACKET)) return false
                }
                (at(K.OR) || at(K.OR_OR) || at(K.MOVE)) && closure(structs)
            }
            else -> false
        }

        private fun fromPath(structs: Boolean): Boolean {
            if (!path(false)) return false
            if (eat(K.BANG)) return group()
            if (structs && at(K.OPEN_BRACE)) skipTree()
            return true
        }

        private fun closure(structs: Boolean): Boolean {
            eat(K.MOVE)
            if (!eat(K.OR_OR)) {
                if (!eat(K.OR)) return false
                while (!at(K.OR)) {
                    if (kind().isCloser) return false
                    skipTree()
                }
                bump()
            }
            if (at(K.ARROW) || atClause()) {
                if (eat(K.ARROW) && !type()) return false
                return clauses() && block()
            }
            return expression(structs)
        }

        // Blocks: `blocks.rt`.

        private fun atBlock(): Boolean = at(K.OPEN_BRACE) || fragment() == FragmentKind.BLOCK

        fun block(): Boolean {
            if (!atBlock()) return false
            skipTree()
            return true
        }

        private fun atBlockLike(): Boolean = when (kind()) {
            K.OPEN_BRACE, K.IF, K.MATCH, K.WHILE, K.LOOP, K.FOR, K.UNSAFE, K.DO, K.LIFETIME -> true
            K.CONST -> secondIs(K.OPEN_BRACE) || fragmentAt(index + 1) == FragmentKind.BLOCK
            else -> fragment() == FragmentKind.BLOCK
        }

        private fun blockLike(): Boolean = when {
            atBlock() -> block()
            eat(K.IF) -> {
                if (!expression(false) || !block()) return false
                if (!eat(K.ELSE)) return true
                if (at(K.IF) || atBlock()) blockLike() else false
            }
            eat(K.MATCH) -> expression(false) && eatTree(K.OPEN_BRACE)
            eat(K.UNSAFE) -> block()
            eat(K.DO) -> {
                if (!block() || !atWord("finally")) return false
                bump()
                block()
            }
            eat(K.CONST) -> block()
            else -> {
                if (at(K.LIFETIME)) {
                    bump()
                    if (!eat(K.COLON)) return false
                }
                when {
                    eat(K.LOOP) -> block()
                    eat(K.WHILE) -> expression(false) && block()
                    eat(K.FOR) -> pattern() && eat(K.IN) && expression(false) && block()
                    else -> block()
                }
            }
        }

        /**
         * A statement without its `;`, as `fragment_end` in `expand/src/fragment.rt` has it: a `let`, an item, an
         * expression that ends in a block unless a `.` or a `?` follows, or any other expression.
         */
        fun statement(): Boolean {
            if (eat(K.LET)) {
                if (!alternative()) return false
                if (eat(K.COLON) && !type()) return false
                if (!eat(K.EQ)) return true
                if (!expression(true)) return false
                return !eat(K.ELSE) || block()
            }
            if (startsItem()) return item()

            val first = kind()
            val mayBeBlockLike = first != K.AND && first != K.BANG && first != K.IDENTIFIER && first != K.NUMBER &&
                first != K.SELF_VALUE
            if (mayBeBlockLike && atBlockLike()) {
                val start = index
                val end = lastEnd
                if (blockLike() && !at(K.DOT) && !at(K.QUESTION)) return true
                index = start
                taken = 0
                lastEnd = end
            }
            return expression(true)
        }

        // Items: `items.rt`.

        /** `starts_item` in `expand/src/fragment.rt`. */
        private fun startsItem(): Boolean {
            val next = second()
            return when (kind()) {
                K.ENUM, K.EXTERN, K.FN, K.IMPL, K.MOD, K.POUND, K.PUB, K.STATIC, K.STRUCT, K.TRAIT, K.TYPE, K.USE -> true
                K.ASYNC -> next == K.FN || next == K.UNSAFE
                K.CONST, K.UNSAFE -> next != K.OPEN_BRACE && fragmentAt(index + 1) != FragmentKind.BLOCK
                K.IDENTIFIER -> (next == K.BANG && tokens.spells(index, "macro_rules")) ||
                    (next == K.IDENTIFIER && tokens.spells(index, "union"))
                else -> false
            }
        }

        fun item(): Boolean {
            while (at(K.POUND)) {
                bump()
                eat(K.BANG)
                if (!eatTree(K.OPEN_BRACKET)) return false
            }
            visibility()
            eat(K.FINAL)
            if (at(K.CONST) && (secondIs(K.ASYNC) || secondIs(K.UNSAFE) || secondIs(K.EXTERN) || secondIs(K.FN))) bump()
            eat(K.ASYNC)
            if (at(K.UNSAFE) && !secondIs(K.OPEN_BRACE) && fragmentAt(index + 1) != FragmentKind.BLOCK) bump()
            if ((atWord("safe") && (secondIs(K.FN) || secondIs(K.STATIC))) || (atWord("asm") && secondIs(K.FN))) bump()

            return when {
                at(K.USE) || at(K.TYPE) || at(K.STATIC) || at(K.CONST) || at(K.GHOST) -> upToSemicolon()
                at(K.EXTERN) -> {
                    bump()
                    when {
                        at(K.CRATE) -> upToSemicolon()
                        else -> {
                            eat(K.QUOTED)
                            if (at(K.FN)) function() else eatTree(K.OPEN_BRACE)
                        }
                    }
                }
                at(K.MOD) -> {
                    bump()
                    if (!atName()) return false
                    bump()
                    eat(K.SEMICOLON) || eatTree(K.OPEN_BRACE)
                }
                at(K.FN) -> function()
                at(K.STRUCT) || at(K.ENUM) || at(K.TRAIT) || at(K.IMPL) || (atWord("union") && secondIs(K.IDENTIFIER)) ->
                    upToBody()
                atWord("macro_rules") && secondIs(K.BANG) -> {
                    bump()
                    bump()
                    if (!atName()) return false
                    bump()
                    macroArguments()
                }
                atPlainPath() -> path(false) && eat(K.BANG) && macroArguments()
                else -> false
            }
        }

        /** A call's arguments as an item: braces end it, and other brackets take a `;`. */
        private fun macroArguments(): Boolean {
            if (eatTree(K.OPEN_BRACE)) return true
            if (!group()) return false
            eat(K.SEMICOLON)
            return true
        }

        private fun upToSemicolon(): Boolean {
            bump()
            while (!at(K.SEMICOLON)) {
                if (kind().isCloser) return false
                skipTree()
            }
            bump()
            return true
        }

        /** A header up to its `;` or to the braces of its body, which aren't those of a generic argument. */
        private fun upToBody(): Boolean {
            bump()
            var angles = 0
            while (true) {
                when (kind()) {
                    K.SEMICOLON -> {
                        bump()
                        return true
                    }
                    K.OPEN_BRACE -> {
                        skipTree()
                        if (angles <= 0) return true
                    }
                    K.LT -> {
                        angles++
                        bump()
                    }
                    K.SHL -> {
                        angles += 2
                        bump()
                    }
                    K.GT -> {
                        angles--
                        bump()
                    }
                    K.SHR -> {
                        angles -= 2
                        bump()
                    }
                    else -> {
                        if (kind().isCloser) return false
                        skipTree()
                    }
                }
            }
        }

        /** `fn name<..>(..) -> T where .. clauses`, and then a body or a `;`. */
        private fun function(): Boolean {
            bump()
            var angles = 0
            while (true) {
                when {
                    eat(K.SEMICOLON) -> return true
                    at(K.OPEN_BRACE) -> {
                        skipTree()
                        if (angles <= 0) return true
                    }
                    atClause() -> if (!clause()) return false
                    at(K.LT) || at(K.SHL) -> {
                        angles += if (at(K.LT)) 1 else 2
                        bump()
                    }
                    at(K.GT) || at(K.SHR) -> {
                        angles -= if (at(K.GT)) 1 else 2
                        bump()
                    }
                    kind().isCloser -> return false
                    else -> skipTree()
                }
            }
        }

        /** `at_clause` in `types.rt`. */
        private fun atClause(): Boolean = when {
            at(K.REQUIRES) || at(K.ENSURES) || at(K.GHOST) -> true
            at(K.FOR) -> secondIs(K.QUOTED)
            else -> CLAUSE_WORDS.any { atWord(it) } && (secondIs(K.OPEN_BRACE) || secondIs(K.IDENTIFIER))
        }

        private fun clauses(): Boolean {
            while (atClause()) if (!clause()) return false
            return true
        }

        private fun clause(): Boolean {
            if (eat(K.GHOST)) {
                if (!eat(K.IDENTIFIER) || !eat(K.COLON)) return false
            } else if (eat(K.FOR)) {
                if (!eat(K.QUOTED)) return false
            } else {
                bump()
                eat(K.STAR)
                eat(K.IDENTIFIER)
            }
            return eatTree(K.OPEN_BRACE)
        }

        /** `pub`, perhaps with `(crate)`, `(self)`, `(super)` or `(in path)`. Nothing is one too. */
        fun visibility(): Boolean {
            if (!eat(K.PUB)) return true
            if (at(K.OPEN_PAREN)) {
                val inside = kindAt(index + 1)
                val isRestriction = inside == K.IN ||
                    ((inside == K.CRATE || inside == K.SELF_VALUE || inside == K.SUPER) && kindAt(index + 2) == K.CLOSE_PAREN)
                if (isRestriction) skipTree()
            }
            return true
        }

        /** An attribute's inside: a path, and then arguments or a value (`meta` in `macros.rt`). */
        fun meta(): Boolean {
            if (at(K.UNSAFE) && secondIs(K.OPEN_PAREN)) {
                bump()
            } else if (!path(false)) {
                return false
            }
            if (group()) return true
            return !eat(K.EQ) || expression(true)
        }

        // Paths and types: `types.rt`.

        private fun atName(): Boolean = when (kind()) {
            K.IDENTIFIER, K.SELF_VALUE, K.SELF_TYPE, K.CRATE, K.SUPER -> true
            else -> false
        }

        private fun atPlainPath(): Boolean = atName() || at(K.COLON_COLON) || fragment() == FragmentKind.PATH

        private fun atPath(): Boolean = atPlainPath() || atByte('<')

        private fun atTurbofish(): Boolean = at(K.COLON_COLON) && (secondIs(K.LT) || secondIs(K.SHL))

        /** In an expression or a pattern, generic arguments follow a `::`. In a type they follow the name. */
        fun path(isType: Boolean): Boolean {
            if (atByte('<')) {
                // `<T as Trait>::name`
                skipByte()
                if (!type()) return false
                if (eat(K.AS) && !path(true)) return false
                if (!closingAngle() || !eat(K.COLON_COLON)) return false
                return segment(isType) && furtherSegments(isType)
            }
            if (fragment() == FragmentKind.PATH || (isType && fragment() == FragmentKind.TY)) {
                skipTree()
                return true
            }
            if (eat(K.COLON_COLON)) return segment(isType) && furtherSegments(isType)
            return segment(isType) && furtherSegments(isType)
        }

        private fun furtherSegments(isType: Boolean): Boolean {
            while (at(K.COLON_COLON)) {
                bump()
                if (!segment(isType)) return false
            }
            return true
        }

        private fun segment(isType: Boolean): Boolean {
            if (!atName()) return false
            bump()
            if (isType && at(K.OPEN_PAREN)) {
                // `Fn(A) -> B`
                skipTree()
                return resultType()
            }
            if (atTurbofish()) {
                bump()
                return genericArgumentList()
            }
            if (isType && (at(K.LT) || at(K.SHL))) {
                if (!genericArgumentList()) return false
                // The arguments were levels if inputs follow, as in `Fn<l>(A)`.
                if (at(K.OPEN_PAREN)) {
                    skipTree()
                    return resultType()
                }
            }
            return true
        }

        private fun resultType(): Boolean = !eat(K.ARROW) || type()

        private fun genericArgumentList(): Boolean {
            if (!atByte('<')) return false
            skipByte()
            while (!atByte('>')) {
                if (at(K.END) || !genericArgument()) return false
                if (!eat(K.COMMA) && !atByte('>')) return false
            }
            skipByte()
            return true
        }

        private fun genericArgument(): Boolean {
            val fragment = fragment()
            return when {
                at(K.LIFETIME) || isLiteral() -> {
                    bump()
                    true
                }
                eat(K.MINUS) -> eat(K.NUMBER)
                at(K.IDENTIFIER) && secondIs(K.EQ) -> {
                    bump()
                    bump()
                    type()
                }
                atBlock() || fragment == FragmentKind.EXPR || fragment == FragmentKind.LITERAL -> {
                    skipTree()
                    true
                }
                else -> {
                    if (!type()) return false
                    if (eat(K.EQ)) return type()
                    if (eat(K.COLON)) return bounds()
                    true
                }
            }
        }

        private fun closingAngle(): Boolean {
            if (!atByte('>')) return false
            skipByte()
            return true
        }

        fun type(): Boolean {
            while (true) {
                when {
                    atByte('&') -> {
                        skipByte()
                        eat(K.LIFETIME)
                        access()
                    }
                    at(K.STAR) -> {
                        bump()
                        if (!eat(K.CONST) && !eat(K.MUT)) return false
                    }
                    else -> break
                }
            }
            val fragment = fragment()
            return when {
                atPath() -> {
                    if (!path(true)) return false
                    !eat(K.BANG) || group()
                }
                at(K.OPEN_PAREN) || at(K.OPEN_BRACKET) || fragment == FragmentKind.TY -> {
                    skipTree()
                    true
                }
                eat(K.DYN) || eat(K.IMPL) -> bounds()
                at(K.FN) || at(K.FOR) || at(K.UNSAFE) || at(K.EXTERN) -> functionType()
                at(K.BANG) || at(K.UNDERSCORE) -> {
                    bump()
                    true
                }
                else -> false
            }
        }

        private fun functionType(): Boolean {
            if (!binder()) return false
            eat(K.UNSAFE)
            if (eat(K.EXTERN)) eat(K.QUOTED)
            if (!eat(K.FN)) return false
            if (at(K.LT) && !genericArgumentList()) return false
            return eatTree(K.OPEN_PAREN) && resultType()
        }

        /** `for<'a, 'b>`, or nothing. */
        private fun binder(): Boolean {
            if (!eat(K.FOR)) return true
            if (!eat(K.LT)) return false
            while (!atByte('>')) {
                if (!eat(K.LIFETIME)) return false
                if (!eat(K.COMMA) && !atByte('>')) return false
            }
            skipByte()
            return true
        }

        private fun atPin(): Boolean {
            if (!atWord("pin")) return false
            val next = second()
            return next == K.MUT || next == K.CONST || next == K.IDENTIFIER || next == K.SELF_VALUE ||
                fragmentAt(index + 1).let { it == FragmentKind.PATH || it == FragmentKind.TY }
        }

        /** Nothing, `mut`, `pin`, `pin const` or `pin mut`. */
        private fun access() {
            if (atPin()) {
                bump()
                if (!eat(K.CONST)) eat(K.MUT)
            } else {
                eat(K.MUT)
            }
        }

        private fun atBound(): Boolean = when (kind()) {
            K.LIFETIME, K.OPEN_PAREN, K.QUESTION, K.FOR -> true
            K.USE -> secondIs(K.LT)
            else -> atPlainPath() && !atClause() && !(atWord("logic") && secondIs(K.IDENTIFIER))
        }

        private fun bounds(): Boolean {
            while (atBound()) {
                if (!bound()) return false
                if (!eat(K.PLUS)) return !atBound()
            }
            return true
        }

        private fun bound(): Boolean {
            if (eat(K.LIFETIME)) return true
            if (at(K.OPEN_PAREN)) {
                skipTree()
                return true
            }
            if (eat(K.USE)) {
                if (!atByte('<')) return false
                skipByte()
                while (!atByte('>')) {
                    if (!eat(K.LIFETIME) && !(atName() && eat(kind()))) return false
                    if (!eat(K.COMMA) && !atByte('>')) return false
                }
                skipByte()
                return true
            }
            eat(K.QUESTION)
            return binder() && atPlainPath() && path(true)
        }

        // Patterns: `patterns.rt`.

        fun pattern(): Boolean {
            eat(K.OR)
            if (!alternative()) return false
            while (eat(K.OR)) if (!alternative()) return false
            return true
        }

        /** A pattern with no `|` at its top. */
        fun alternative(): Boolean {
            while (atByte('&')) {
                skipByte()
                if (atPin()) return false
                eat(K.MUT)
            }
            val fragment = fragment()
            return when {
                at(K.REF) || at(K.MUT) || atPin() -> {
                    eat(K.REF)
                    access()
                    if (!atName()) return false
                    bump()
                    !eat(K.AT) || alternative()
                }
                at(K.IDENTIFIER) && secondIs(K.AT) -> {
                    bump()
                    bump()
                    alternative()
                }
                atPath() -> {
                    if (!path(false)) return false
                    when {
                        at(K.OPEN_PAREN) || at(K.OPEN_BRACE) -> {
                            skipTree()
                            true
                        }
                        eat(K.BANG) -> group()
                        else -> rangePattern()
                    }
                }
                at(K.UNDERSCORE) -> {
                    bump()
                    true
                }
                at(K.DOT_DOT) || at(K.DOT_DOT_EQ) -> {
                    val isRest = at(K.DOT_DOT) && (secondIs(K.COMMA) || second().isCloser)
                    bump()
                    isRest || optionalConstant()
                }
                at(K.OPEN_PAREN) || at(K.OPEN_BRACKET) || fragment == FragmentKind.PAT || fragment == FragmentKind.PAT_PARAM -> {
                    skipTree()
                    true
                }
                fragment == FragmentKind.EXPR || fragment == FragmentKind.LITERAL -> {
                    skipTree()
                    rangePattern()
                }
                else -> literalPattern() && rangePattern()
            }
        }

        private fun literalPattern(): Boolean {
            eat(K.MINUS)
            if (!isLiteral()) return false
            bump()
            return true
        }

        private fun rangePattern(): Boolean {
            if (!at(K.DOT_DOT) && !at(K.DOT_DOT_EQ)) return true
            bump()
            return optionalConstant()
        }

        private fun optionalConstant(): Boolean {
            val fragment = fragment()
            return when {
                fragment == FragmentKind.EXPR || fragment == FragmentKind.LITERAL -> {
                    skipTree()
                    true
                }
                atPath() -> path(false)
                isLiteral() || at(K.MINUS) -> literalPattern()
                else -> true
            }
        }
    }

    private companion object {
        val CLAUSE_WORDS = listOf("always", "canceled", "panics_only_if", "spec", "total_if")

        fun transparentBrackets(tokens: MacroTokens): BooleanArray? {
            var marks: BooleanArray? = null
            for (index in 0 until tokens.size) {
                val isTransparent = when (tokens.fragmentKind(index)) {
                    FragmentKind.ITEM, FragmentKind.STMT, FragmentKind.VIS, FragmentKind.META -> true
                    else -> false
                }
                if (isTransparent) {
                    val all = marks ?: BooleanArray(tokens.size).also { marks = it }
                    all[index] = true
                    all[tokens.after(index) - 1] = true
                }
            }
            return marks
        }
    }
}
