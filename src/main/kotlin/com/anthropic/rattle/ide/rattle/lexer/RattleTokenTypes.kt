package com.anthropic.rattle.ide.rattle.lexer

import com.anthropic.rattle.ide.rattle.RattleLanguage
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.TokenSet

class RattleTokenType(debugName: String) : IElementType(debugName, RattleLanguage) {
    override fun toString(): String = "RattleTokenType.${super.toString()}"
}

object RattleTokenTypes {
    // Comments
    @JvmField val LINE_COMMENT = RattleTokenType("LINE_COMMENT")
    @JvmField val BLOCK_COMMENT = RattleTokenType("BLOCK_COMMENT")
    @JvmField val DOC_COMMENT = RattleTokenType("DOC_COMMENT")

    // Identifiers & literals
    @JvmField val IDENTIFIER = RattleTokenType("IDENTIFIER")
    @JvmField val LIFETIME = RattleTokenType("LIFETIME")
    @JvmField val NUMBER = RattleTokenType("NUMBER")
    @JvmField val STRING = RattleTokenType("STRING")
    @JvmField val CHAR = RattleTokenType("CHAR")
    @JvmField val ANTT_TOKEN = RattleTokenType("ANTT_TOKEN")

    // Standard keywords (from rattle/compiler/syntax/src/keyword.rt)
    @JvmField val KW_UNDERSCORE = RattleTokenType("_")
    @JvmField val KW_SELF_TYPE = RattleTokenType("Self")
    @JvmField val KW_AS = RattleTokenType("as")
    @JvmField val KW_ASYNC = RattleTokenType("async")
    @JvmField val KW_AWAIT = RattleTokenType("await")
    @JvmField val KW_BREAK = RattleTokenType("break")
    @JvmField val KW_CONST = RattleTokenType("const")
    @JvmField val KW_CONTINUE = RattleTokenType("continue")
    @JvmField val KW_CRATE = RattleTokenType("crate")
    @JvmField val KW_DO = RattleTokenType("do")
    @JvmField val KW_DYN = RattleTokenType("dyn")
    @JvmField val KW_ELSE = RattleTokenType("else")
    @JvmField val KW_ENUM = RattleTokenType("enum")
    @JvmField val KW_EXTERN = RattleTokenType("extern")
    @JvmField val KW_FALSE = RattleTokenType("false")
    @JvmField val KW_FINAL = RattleTokenType("final")
    @JvmField val KW_FN = RattleTokenType("fn")
    @JvmField val KW_FOR = RattleTokenType("for")
    @JvmField val KW_IF = RattleTokenType("if")
    @JvmField val KW_IMPL = RattleTokenType("impl")
    @JvmField val KW_IN = RattleTokenType("in")
    @JvmField val KW_LET = RattleTokenType("let")
    @JvmField val KW_LOOP = RattleTokenType("loop")
    @JvmField val KW_MATCH = RattleTokenType("match")
    @JvmField val KW_MOD = RattleTokenType("mod")
    @JvmField val KW_MOVE = RattleTokenType("move")
    @JvmField val KW_MUT = RattleTokenType("mut")
    @JvmField val KW_PUB = RattleTokenType("pub")
    @JvmField val KW_REF = RattleTokenType("ref")
    @JvmField val KW_RETURN = RattleTokenType("return")
    @JvmField val KW_SELF = RattleTokenType("self")
    @JvmField val KW_STATIC = RattleTokenType("static")
    @JvmField val KW_STRUCT = RattleTokenType("struct")
    @JvmField val KW_SUPER = RattleTokenType("super")
    @JvmField val KW_TRAIT = RattleTokenType("trait")
    @JvmField val KW_TRUE = RattleTokenType("true")
    @JvmField val KW_TYPE = RattleTokenType("type")
    @JvmField val KW_UNSAFE = RattleTokenType("unsafe")
    @JvmField val KW_USE = RattleTokenType("use")
    @JvmField val KW_WHERE = RattleTokenType("where")
    @JvmField val KW_WHILE = RattleTokenType("while")
    @JvmField val KW_RESERVED = RattleTokenType("RESERVED_KEYWORD")

    // Rattle contract & verification keywords
    @JvmField val KW_REQUIRES = RattleTokenType("requires")
    @JvmField val KW_ENSURES = RattleTokenType("ensures")
    @JvmField val KW_GHOST = RattleTokenType("ghost")

    // Punctuation & operators (from rattle/compiler/syntax/src/token.rt).
    // The lexer gives `<<`, `<<=`, `>>`, `>>=`, `>=`, `&&` and `||` as single characters; the parser joins them
    // into these tokens where an operator stands, see `RattleParsing.binaryOperator`.
    @JvmField val SHL_EQ = RattleTokenType("<<=")
    @JvmField val SHR_EQ = RattleTokenType(">>=")
    @JvmField val DOT_DOT_EQ = RattleTokenType("..=")
    @JvmField val SHL = RattleTokenType("<<")
    @JvmField val SHR = RattleTokenType(">>")
    @JvmField val LE = RattleTokenType("<=")
    @JvmField val GE = RattleTokenType(">=")
    @JvmField val EQ_EQ = RattleTokenType("==")
    @JvmField val NE = RattleTokenType("!=")
    @JvmField val AND_AND = RattleTokenType("&&")
    @JvmField val OR_OR = RattleTokenType("||")
    @JvmField val COLON_COLON = RattleTokenType("::")
    @JvmField val ARROW = RattleTokenType("->")
    @JvmField val FAT_ARROW = RattleTokenType("=>")
    @JvmField val DOT_DOT = RattleTokenType("..")
    @JvmField val PLUS_EQ = RattleTokenType("+=")
    @JvmField val MINUS_EQ = RattleTokenType("-=")
    @JvmField val STAR_EQ = RattleTokenType("*=")
    @JvmField val SLASH_EQ = RattleTokenType("/=")
    @JvmField val PERCENT_EQ = RattleTokenType("%=")
    @JvmField val AND_EQ = RattleTokenType("&=")
    @JvmField val OR_EQ = RattleTokenType("|=")
    @JvmField val CARET_EQ = RattleTokenType("^=")
    @JvmField val PLUS = RattleTokenType("+")
    @JvmField val MINUS = RattleTokenType("-")
    @JvmField val STAR = RattleTokenType("*")
    @JvmField val SLASH = RattleTokenType("/")
    @JvmField val PERCENT = RattleTokenType("%")
    @JvmField val AND = RattleTokenType("&")
    @JvmField val OR = RattleTokenType("|")
    @JvmField val CARET = RattleTokenType("^")
    @JvmField val LT = RattleTokenType("<")
    @JvmField val GT = RattleTokenType(">")
    @JvmField val EQ = RattleTokenType("=")
    @JvmField val BANG = RattleTokenType("!")
    @JvmField val LPAREN = RattleTokenType("(")
    @JvmField val RPAREN = RattleTokenType(")")
    @JvmField val LBRACKET = RattleTokenType("[")
    @JvmField val RBRACKET = RattleTokenType("]")
    @JvmField val LBRACE = RattleTokenType("{")
    @JvmField val RBRACE = RattleTokenType("}")
    @JvmField val COMMA = RattleTokenType(",")
    @JvmField val COLON = RattleTokenType(":")
    @JvmField val SEMICOLON = RattleTokenType(";")
    @JvmField val DOT = RattleTokenType(".")
    @JvmField val QUESTION = RattleTokenType("?")
    @JvmField val POUND = RattleTokenType("#")
    @JvmField val AT = RattleTokenType("@")
    @JvmField val DOLLAR = RattleTokenType("$")

    val COMMENTS: TokenSet = TokenSet.create(LINE_COMMENT, BLOCK_COMMENT, DOC_COMMENT)
    val STRINGS: TokenSet = TokenSet.create(STRING, CHAR)

    val CONTRACT_KEYWORDS: TokenSet = TokenSet.create(KW_REQUIRES, KW_ENSURES, KW_GHOST)

    val KEYWORDS: TokenSet = TokenSet.create(
        KW_UNDERSCORE, KW_SELF_TYPE, KW_AS, KW_ASYNC, KW_AWAIT, KW_BREAK, KW_CONST,
        KW_CONTINUE, KW_CRATE, KW_DO, KW_DYN, KW_ELSE, KW_ENUM, KW_EXTERN, KW_FALSE,
        KW_FINAL, KW_FN, KW_FOR, KW_IF, KW_IMPL, KW_IN, KW_LET, KW_LOOP, KW_MATCH,
        KW_MOD, KW_MOVE, KW_MUT, KW_PUB, KW_REF, KW_RETURN, KW_SELF, KW_STATIC,
        KW_STRUCT, KW_SUPER, KW_TRAIT, KW_TRUE, KW_TYPE, KW_UNSAFE, KW_USE, KW_WHERE,
        KW_WHILE, KW_RESERVED,
    )

    val OPERATORS: TokenSet = TokenSet.create(
        SHL_EQ, SHR_EQ, DOT_DOT_EQ, SHL, SHR, LE, GE, EQ_EQ, NE, AND_AND, OR_OR,
        COLON_COLON, ARROW, FAT_ARROW, DOT_DOT, PLUS_EQ, MINUS_EQ, STAR_EQ, SLASH_EQ,
        PERCENT_EQ, AND_EQ, OR_EQ, CARET_EQ, PLUS, MINUS, STAR, SLASH, PERCENT, AND,
        OR, CARET, LT, GT, EQ, BANG, QUESTION, AT, DOLLAR,
    )

    val KEYWORD_MAP: Map<String, IElementType> = mapOf(
        "_" to KW_UNDERSCORE,
        "Self" to KW_SELF_TYPE,
        "as" to KW_AS,
        "async" to KW_ASYNC,
        "await" to KW_AWAIT,
        "break" to KW_BREAK,
        "const" to KW_CONST,
        "continue" to KW_CONTINUE,
        "crate" to KW_CRATE,
        "do" to KW_DO,
        "dyn" to KW_DYN,
        "else" to KW_ELSE,
        "ensures" to KW_ENSURES,
        "enum" to KW_ENUM,
        "extern" to KW_EXTERN,
        "false" to KW_FALSE,
        "final" to KW_FINAL,
        "fn" to KW_FN,
        "for" to KW_FOR,
        "ghost" to KW_GHOST,
        "if" to KW_IF,
        "impl" to KW_IMPL,
        "in" to KW_IN,
        "let" to KW_LET,
        "loop" to KW_LOOP,
        "match" to KW_MATCH,
        "mod" to KW_MOD,
        "move" to KW_MOVE,
        "mut" to KW_MUT,
        "pub" to KW_PUB,
        "ref" to KW_REF,
        "requires" to KW_REQUIRES,
        "return" to KW_RETURN,
        "self" to KW_SELF,
        "static" to KW_STATIC,
        "struct" to KW_STRUCT,
        "super" to KW_SUPER,
        "trait" to KW_TRAIT,
        "true" to KW_TRUE,
        "type" to KW_TYPE,
        "unsafe" to KW_UNSAFE,
        "use" to KW_USE,
        "where" to KW_WHERE,
        "while" to KW_WHILE,
        // Reserved keywords from keyword.rt
        "abstract" to KW_RESERVED,
        "become" to KW_RESERVED,
        "box" to KW_RESERVED,
        "gen" to KW_RESERVED,
        "macro" to KW_RESERVED,
        "override" to KW_RESERVED,
        "priv" to KW_RESERVED,
        "try" to KW_RESERVED,
        "typeof" to KW_RESERVED,
        "unsized" to KW_RESERVED,
        "virtual" to KW_RESERVED,
        "yield" to KW_RESERVED,
    )

    /** Words that stay themselves after `r#`: `r#type` is a name, `r#self` is not. */
    val NEVER_RAW: Set<String> = setOf("_", "crate", "Self", "self", "super", "ensures", "ghost", "requires")

    val PRIMITIVE_TYPES: Set<String> = setOf(
        "bool", "char", "str",
        "u8", "u16", "u32", "u64", "u128", "usize",
        "i8", "i16", "i32", "i64", "i128", "isize",
        "f32", "f64",
    )
}
