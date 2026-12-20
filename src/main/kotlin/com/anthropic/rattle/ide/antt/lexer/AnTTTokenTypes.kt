package com.anthropic.rattle.ide.antt.lexer

import com.anthropic.rattle.ide.antt.AnTTLanguage
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.TokenSet

class AnTTTokenType(debugName: String) : IElementType(debugName, AnTTLanguage) {
    override fun toString(): String = "AnTTTokenType.${super.toString()}"
}

object AnTTTokenTypes {
    // Comments
    @JvmField val LINE_COMMENT = AnTTTokenType("LINE_COMMENT")
    @JvmField val BLOCK_COMMENT = AnTTTokenType("BLOCK_COMMENT")

    // Identifiers & literals
    @JvmField val IDENTIFIER = AnTTTokenType("IDENTIFIER")
    @JvmField val TYPE_IDENT = AnTTTokenType("TYPE_IDENT")
    @JvmField val ESCAPED_NAME = AnTTTokenType("ESCAPED_NAME")
    @JvmField val NUMBER = AnTTTokenType("NUMBER")
    @JvmField val BYTE_LITERAL = AnTTTokenType("BYTE_LITERAL")
    @JvmField val STRING = AnTTTokenType("STRING")
    @JvmField val HOLE = AnTTTokenType("HOLE")
    @JvmField val CONSTANT = AnTTTokenType("CONSTANT")

    // Keywords (from antt/editors/antt.tmLanguage.json)
    @JvmField val KW_DATA = AnTTTokenType("data")
    @JvmField val KW_RECORD = AnTTTokenType("record")
    @JvmField val KW_WHERE = AnTTTokenType("where")
    @JvmField val KW_MODULE = AnTTTokenType("module")
    @JvmField val KW_MUTUAL = AnTTTokenType("mutual")
    @JvmField val KW_DERIVING = AnTTTokenType("deriving")
    @JvmField val KW_USE = AnTTTokenType("use")
    @JvmField val KW_MOD = AnTTTokenType("mod")
    @JvmField val KW_PUB = AnTTTokenType("pub")
    @JvmField val KW_PACKAGE = AnTTTokenType("package")
    @JvmField val KW_UNFOLDABLE = AnTTTokenType("unfoldable")
    @JvmField val KW_ABBREV = AnTTTokenType("abbrev")
    @JvmField val KW_AXIOM = AnTTTokenType("axiom")
    @JvmField val KW_UNFOLD = AnTTTokenType("unfold")
    @JvmField val KW_OPEN = AnTTTokenType("open")
    @JvmField val KW_UNFOLDING = AnTTTokenType("unfolding")
    @JvmField val KW_RULESET = AnTTTokenType("ruleset")
    @JvmField val KW_LET = AnTTTokenType("let")
    @JvmField val KW_IN = AnTTTokenType("in")
    @JvmField val KW_DO = AnTTTokenType("do")
    @JvmField val KW_ELIM = AnTTTokenType("elim")
    @JvmField val KW_AS = AnTTTokenType("as")
    @JvmField val KW_INFIX = AnTTTokenType("infix")
    @JvmField val KW_INFIXL = AnTTTokenType("infixl")
    @JvmField val KW_INFIXR = AnTTTokenType("infixr")
    @JvmField val KW_TYPE = AnTTTokenType("Type")
    @JvmField val KW_COE = AnTTTokenType("coe")
    @JvmField val KW_FCOE = AnTTTokenType("fcoe")
    @JvmField val KW_TCOE = AnTTTokenType("tcoe")
    @JvmField val KW_HCOM = AnTTTokenType("hcom")
    @JvmField val KW_COM = AnTTTokenType("com")
    @JvmField val KW_LAMBDA = AnTTTokenType("λ")
    @JvmField val KW_FROM = AnTTTokenType("from")
    @JvmField val KW_INSTANCE = AnTTTokenType("instance")
    @JvmField val KW_INSTANCES = AnTTTokenType("instances")
    @JvmField val KW_PATTERN = AnTTTokenType("pattern")

    // Operators & punctuation
    @JvmField val COLON = AnTTTokenType(":")
    @JvmField val EQ = AnTTTokenType("=")
    @JvmField val ARROW = AnTTTokenType("→")
    @JvmField val MAPSTO = AnTTTokenType("↦")
    @JvmField val TIMES = AnTTTokenType("×")
    @JvmField val PIPE = AnTTTokenType("|")
    @JvmField val UNDERSCORE = AnTTTokenType("_")
    @JvmField val DOT_DOT = AnTTTokenType("..")
    @JvmField val OPERATOR = AnTTTokenType("OPERATOR")

    @JvmField val LPAREN = AnTTTokenType("(")
    @JvmField val RPAREN = AnTTTokenType(")")
    @JvmField val LBRACKET = AnTTTokenType("[")
    @JvmField val RBRACKET = AnTTTokenType("]")
    @JvmField val LBRACE = AnTTTokenType("{")
    @JvmField val RBRACE = AnTTTokenType("}")
    @JvmField val LDOUBLE_BRACE = AnTTTokenType("⦃")
    @JvmField val RDOUBLE_BRACE = AnTTTokenType("⦄")
    @JvmField val HOLE_OPEN = AnTTTokenType("{!")
    @JvmField val HOLE_CLOSE = AnTTTokenType("!}")
    @JvmField val COMMA = AnTTTokenType(",")
    @JvmField val DOT = AnTTTokenType(".")
    @JvmField val SEMICOLON = AnTTTokenType(";")
    @JvmField val AT = AnTTTokenType("@")

    val COMMENTS: TokenSet = TokenSet.create(LINE_COMMENT, BLOCK_COMMENT)
    val STRINGS: TokenSet = TokenSet.create(STRING)

    val KEYWORDS: TokenSet = TokenSet.create(
        KW_DATA, KW_RECORD, KW_WHERE, KW_MODULE, KW_MUTUAL, KW_DERIVING, KW_USE,
        KW_MOD, KW_PUB, KW_PACKAGE, KW_UNFOLDABLE, KW_ABBREV, KW_AXIOM, KW_UNFOLD,
        KW_OPEN, KW_UNFOLDING, KW_RULESET, KW_LET, KW_IN, KW_DO, KW_ELIM, KW_AS,
        KW_INFIX, KW_INFIXL, KW_INFIXR, KW_TYPE, KW_COE, KW_FCOE, KW_TCOE,
        KW_HCOM, KW_COM, KW_LAMBDA, KW_FROM, KW_INSTANCE, KW_INSTANCES, KW_PATTERN,
    )

    val OPERATORS: TokenSet = TokenSet.create(
        COLON, EQ, ARROW, MAPSTO, TIMES, PIPE, UNDERSCORE, DOT_DOT, OPERATOR,
    )

    val KEYWORD_MAP: Map<String, IElementType> = mapOf(
        "data" to KW_DATA,
        "record" to KW_RECORD,
        "where" to KW_WHERE,
        "module" to KW_MODULE,
        "mutual" to KW_MUTUAL,
        "deriving" to KW_DERIVING,
        "use" to KW_USE,
        "mod" to KW_MOD,
        "pub" to KW_PUB,
        "package" to KW_PACKAGE,
        "unfoldable" to KW_UNFOLDABLE,
        "abbrev" to KW_ABBREV,
        "axiom" to KW_AXIOM,
        "unfold" to KW_UNFOLD,
        "open" to KW_OPEN,
        "unfolding" to KW_UNFOLDING,
        "ruleset" to KW_RULESET,
        "let" to KW_LET,
        "in" to KW_IN,
        "do" to KW_DO,
        "elim" to KW_ELIM,
        "as" to KW_AS,
        "infix" to KW_INFIX,
        "infixl" to KW_INFIXL,
        "infixr" to KW_INFIXR,
        "Type" to KW_TYPE,
        "coe" to KW_COE,
        "fcoe" to KW_FCOE,
        "tcoe" to KW_TCOE,
        "hcom" to KW_HCOM,
        "com" to KW_COM,
        "λ" to KW_LAMBDA,
        "from" to KW_FROM,
        "instance" to KW_INSTANCE,
        "instances" to KW_INSTANCES,
        "pattern" to KW_PATTERN,
        "𝕀" to CONSTANT,
        "𝔽" to CONSTANT,
        ":" to COLON,
        "=" to EQ,
        "→" to ARROW,
        "↦" to MAPSTO,
        "×" to TIMES,
        "|" to PIPE,
        "_" to UNDERSCORE,
        ".." to DOT_DOT,
    )
}
