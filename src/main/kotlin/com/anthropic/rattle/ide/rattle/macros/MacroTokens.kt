package com.anthropic.rattle.ide.rattle.macros

/**
 * What one token is to a macro. These are the kinds of the compiler's `TokenKind`
 * (`compiler/syntax/src/token.rt`): `>>`, `&&`, `..=` and the like are one token each, whatever the IDE's
 * lexer makes of them.
 */
enum class MacroTokenKind(val spelling: String? = null) {
    IDENTIFIER,
    /** A lifetime or a label. */
    LIFETIME,
    NUMBER,
    /** A string or a character, perhaps after a prefix. */
    QUOTED,
    /** A keyword that the language doesn't use yet. */
    RESERVED,
    /** A character that starts no token, or a run of characters outside ASCII. */
    UNKNOWN,
    /** The compiler has this as `Unknown` with the spelling `$`. */
    DOLLAR("$"),
    /** What follows the last token. */
    END,

    UNDERSCORE("_"),
    SELF_TYPE("Self"),
    AS("as"),
    ASYNC("async"),
    AWAIT("await"),
    BREAK("break"),
    CONST("const"),
    CONTINUE("continue"),
    CRATE("crate"),
    DO("do"),
    DYN("dyn"),
    ELSE("else"),
    ENSURES("ensures"),
    ENUM("enum"),
    EXTERN("extern"),
    FALSE("false"),
    FINAL("final"),
    FN("fn"),
    FOR("for"),
    GHOST("ghost"),
    IF("if"),
    IMPL("impl"),
    IN("in"),
    LET("let"),
    LOOP("loop"),
    MATCH("match"),
    MOD("mod"),
    MOVE("move"),
    MUT("mut"),
    PUB("pub"),
    REF("ref"),
    REQUIRES("requires"),
    RETURN("return"),
    SELF_VALUE("self"),
    STATIC("static"),
    STRUCT("struct"),
    SUPER("super"),
    TRAIT("trait"),
    TRUE("true"),
    TYPE("type"),
    UNSAFE("unsafe"),
    USE("use"),
    WHERE("where"),
    WHILE("while"),

    SHL_EQ("<<="),
    SHR_EQ(">>="),
    DOT_DOT_EQ("..="),
    SHL("<<"),
    SHR(">>"),
    LE("<="),
    GE(">="),
    EQ_EQ("=="),
    NE("!="),
    AND_AND("&&"),
    OR_OR("||"),
    COLON_COLON("::"),
    ARROW("->"),
    FAT_ARROW("=>"),
    DOT_DOT(".."),
    PLUS_EQ("+="),
    MINUS_EQ("-="),
    STAR_EQ("*="),
    SLASH_EQ("/="),
    PERCENT_EQ("%="),
    AND_EQ("&="),
    OR_EQ("|="),
    CARET_EQ("^="),
    PLUS("+"),
    MINUS("-"),
    STAR("*"),
    SLASH("/"),
    PERCENT("%"),
    AND("&"),
    OR("|"),
    CARET("^"),
    LT("<"),
    GT(">"),
    EQ("="),
    BANG("!"),
    OPEN_PAREN("("),
    CLOSE_PAREN(")"),
    OPEN_BRACKET("["),
    CLOSE_BRACKET("]"),
    OPEN_BRACE("{"),
    CLOSE_BRACE("}"),
    COMMA(","),
    COLON(":"),
    SEMICOLON(";"),
    DOT("."),
    QUESTION("?"),
    POUND("#"),
    AT("@"),

    /**
     * The brackets that keep a fragment such as `$x:expr` together once a macro has written it. They take no
     * text: the compiler spells them as spaces, and here they come from [FragmentRanges].
     */
    FRAGMENT_OPEN,
    FRAGMENT_CLOSE;

    val isKeyword: Boolean get() = ordinal in UNDERSCORE.ordinal..WHILE.ordinal

    val isOpener: Boolean
        get() = this == OPEN_PAREN || this == OPEN_BRACKET || this == OPEN_BRACE || this == FRAGMENT_OPEN

    /** `END` counts, as in the compiler's `is_closer`. */
    val isCloser: Boolean
        get() = this == CLOSE_PAREN || this == CLOSE_BRACKET || this == CLOSE_BRACE || this == FRAGMENT_CLOSE ||
            this == END

    internal fun closer(): MacroTokenKind? = when (this) {
        OPEN_PAREN -> CLOSE_PAREN
        OPEN_BRACKET -> CLOSE_BRACKET
        OPEN_BRACE -> CLOSE_BRACE
        FRAGMENT_OPEN -> FRAGMENT_CLOSE
        else -> null
    }

    internal companion object {
        val ALL: Array<MacroTokenKind> = values()

        private val WORDS: Map<String, MacroTokenKind> = buildMap {
            for (kind in ALL) if (kind.isKeyword) put(kind.spelling!!, kind)
            for (word in listOf(
                "abstract", "become", "box", "gen", "macro", "override", "priv", "try", "typeof", "unsized",
                "virtual", "yield",
            )) put(word, RESERVED)
        }

        /** The kind of a run of letters, digits and `_` that starts with no digit. */
        fun ofWord(word: String): MacroTokenKind = WORDS[word] ?: IDENTIFIER

        /** The punctuation that starts with these characters, as `punctuation` in `compiler/syntax/src/scan.rt`. */
        fun ofPunctuation(first: Char, second: Char, third: Char): MacroTokenKind? = when (first) {
            '<' -> if (second == '<') (if (third == '=') SHL_EQ else SHL) else if (second == '=') LE else LT
            '>' -> if (second == '>') (if (third == '=') SHR_EQ else SHR) else if (second == '=') GE else GT
            '.' -> if (second == '.') (if (third == '=') DOT_DOT_EQ else DOT_DOT) else DOT
            '=' -> if (second == '=') EQ_EQ else if (second == '>') FAT_ARROW else EQ
            '!' -> if (second == '=') NE else BANG
            '&' -> if (second == '&') AND_AND else if (second == '=') AND_EQ else AND
            '|' -> if (second == '|') OR_OR else if (second == '=') OR_EQ else OR
            ':' -> if (second == ':') COLON_COLON else COLON
            '-' -> if (second == '>') ARROW else if (second == '=') MINUS_EQ else MINUS
            '+' -> if (second == '=') PLUS_EQ else PLUS
            '*' -> if (second == '=') STAR_EQ else STAR
            '/' -> if (second == '=') SLASH_EQ else SLASH
            '%' -> if (second == '=') PERCENT_EQ else PERCENT
            '^' -> if (second == '=') CARET_EQ else CARET
            '(' -> OPEN_PAREN
            ')' -> CLOSE_PAREN
            '[' -> OPEN_BRACKET
            ']' -> CLOSE_BRACKET
            '{' -> OPEN_BRACE
            '}' -> CLOSE_BRACE
            ',' -> COMMA
            ';' -> SEMICOLON
            '?' -> QUESTION
            '#' -> POUND
            '@' -> AT
            else -> null
        }
    }
}

/**
 * The tokens of one text as a macro sees them, in one flat list as in `compiler/syntax/expand/src/token.rt`.
 * A bracket knows where its tree ends, so a tree is skipped in one step and nothing nests.
 *
 * The list holds offsets into [text] only, so it is cheap for a call of thousands of lines. It never changes.
 */
class MacroTokens internal constructor(
    val text: CharSequence,
    val size: Int,
    private val kinds: ByteArray,
    private val starts: IntArray,
    private val ends: IntArray,
    private val afters: IntArray,
    private val joint: BooleanArray,
    /** For each [MacroTokenKind.FRAGMENT_OPEN], the ordinal of its [FragmentKind]. */
    private val fragments: ByteArray?,
    /** The index of the `{` of each antt text, in order. Its `}` is the next token. */
    private val anttBraces: IntArray,
    /** Where the lexed part of [text] ends. */
    val endOffset: Int,
) {
    /** Past the last token this is [MacroTokenKind.END], as in the compiler. */
    fun kind(index: Int): MacroTokenKind =
        if (index in 0 until size) MacroTokenKind.ALL[kinds[index].toInt()] else MacroTokenKind.END

    fun start(index: Int): Int = if (index in 0 until size) starts[index] else endOffset

    fun end(index: Int): Int = if (index in 0 until size) ends[index] else endOffset

    /** The index of the token after the tree that this one starts. */
    fun after(index: Int): Int = if (index in 0 until size) afters[index] else size + 1

    /** Whether it was written with nothing between it and the next token. */
    fun isJoint(index: Int): Boolean = index in 0 until size && joint[index]

    fun spelling(index: Int): CharSequence =
        if (index in 0 until size) text.subSequence(starts[index], ends[index]) else ""

    fun spells(index: Int, word: String): Boolean {
        if (index !in 0 until size) return word.isEmpty()
        val start = starts[index]
        if (ends[index] - start != word.length) return false
        for (offset in word.indices) if (text[start + offset] != word[offset]) return false
        return true
    }

    fun isA(index: Int, kind: MacroTokenKind): Boolean = kind(index) == kind

    /** What a [MacroTokenKind.FRAGMENT_OPEN] holds. */
    fun fragmentKind(index: Int): FragmentKind? {
        if (fragments == null || index !in 0 until size || kinds[index] != FRAGMENT_OPEN_ORDINAL) return null
        return FragmentKind.ALL[fragments[index].toInt()]
    }

    /**
     * Whether it is the first of two tokens that count as one tree. The lexer lacks `<-` and `...`, so the
     * compiler makes a pair of each (`are_pair` in `token.rt`).
     */
    fun startsPair(index: Int): Boolean {
        if (index !in 0 until size) return false
        val kind = kinds[index]
        return (kind == LT_ORDINAL || kind == DOT_DOT_ORDINAL) && afters[index] - index > 1
    }

    fun endsPair(index: Int): Boolean = index > 0 && startsPair(index - 1)

    /** Where the tree that a token starts ends in the text. */
    fun treeEnd(index: Int): Int = end(after(index) - 1)

    /** Whether this `{` opens antt text, which is copied as it is and has no tokens of its own. */
    fun opensAntt(index: Int): Boolean = anttBraces.isNotEmpty() && anttBraces.binarySearch(index) >= 0

    /** The index of the first token that starts at `offset` or later. */
    fun indexAt(offset: Int): Int {
        var low = 0
        var high = size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (starts[middle] < offset) low = middle + 1 else high = middle
        }
        return low
    }

    override fun toString(): String = (0 until size).joinToString(" ") { index ->
        when (kind(index)) {
            MacroTokenKind.FRAGMENT_OPEN -> "⟨"
            MacroTokenKind.FRAGMENT_CLOSE -> "⟩"
            else -> spelling(index).toString()
        }
    }

    internal companion object {
        val FRAGMENT_OPEN_ORDINAL = MacroTokenKind.FRAGMENT_OPEN.ordinal.toByte()
        val LT_ORDINAL = MacroTokenKind.LT.ordinal.toByte()
        val DOT_DOT_ORDINAL = MacroTokenKind.DOT_DOT.ordinal.toByte()
    }
}

/** An `int` list that doesn't box. */
internal class IntList(capacity: Int = 16) {
    var items = IntArray(capacity)
        private set
    var size = 0
        private set

    fun add(value: Int) {
        if (size == items.size) items = items.copyOf(maxOf(16, size * 2))
        items[size++] = value
    }

    operator fun get(index: Int): Int = items[index]

    operator fun set(index: Int, value: Int) {
        items[index] = value
    }

    fun removeLast(): Int = items[--size]

    fun last(): Int = items[size - 1]

    fun isEmpty(): Boolean = size == 0

    fun truncate(newSize: Int) {
        size = newSize
    }

    fun toArray(): IntArray = items.copyOf(size)
}
