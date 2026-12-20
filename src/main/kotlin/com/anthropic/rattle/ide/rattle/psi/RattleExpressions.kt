package com.anthropic.rattle.ide.rattle.psi

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.anthropic.rattle.ide.rattle.navigation.RattleFieldReference
import com.anthropic.rattle.ide.rattle.navigation.RattleLabelReference
import com.anthropic.rattle.ide.rattle.navigation.RattleMemberReference
import com.intellij.icons.AllIcons
import com.intellij.lang.ASTNode
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiReference
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.TokenSet
import javax.swing.Icon

/** What a literal token is. */
enum class RattleLiteralKind { INTEGER, FLOAT, STRING, BYTE_STRING, C_STRING, CHAR, BYTE, BOOL }

/** `1`, `0xff_u8`, `1.5e-3f32`, `"text"`, `r#"raw"#`, `b"bytes"`, `c"text"`, `'c'`, `b'c'`, `true` */
class RattleLitExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    /** The token of the literal. */
    val literalElement: PsiElement get() = firstChild

    val kind: RattleLiteralKind get() {
        val text = text
        return when (literalElement.node.elementType) {
            RattleTokenTypes.KW_TRUE, RattleTokenTypes.KW_FALSE -> RattleLiteralKind.BOOL
            RattleTokenTypes.CHAR -> if (text.startsWith("b")) RattleLiteralKind.BYTE else RattleLiteralKind.CHAR
            RattleTokenTypes.STRING -> when {
                text.startsWith("b") -> RattleLiteralKind.BYTE_STRING
                text.startsWith("c") -> RattleLiteralKind.C_STRING
                else -> RattleLiteralKind.STRING
            }
            else -> if (numberSuffixStart(text, true) != integerDigitsEnd(text)) RattleLiteralKind.FLOAT else RattleLiteralKind.INTEGER
        }
    }

    /** True for `r"..."`, `br#"..."#` and `cr"..."`, in which a backslash is only a backslash. */
    val isRaw: Boolean get() = literalElement.node.elementType == RattleTokenTypes.STRING && text.trimStart('b', 'c').startsWith("r")

    /**
     * The suffix of a number: `u8` of `1u8`, `f32` of `1.5f32`, and `f32` of `1f32`, which is still an integer by
     * its digits. Null for a number with no suffix and for any other literal.
     */
    val suffix: String? get() {
        if (literalElement.node.elementType != RattleTokenTypes.NUMBER) return null
        val text = text
        return text.substring(numberSuffixStart(text, true)).takeIf { it.isNotEmpty() }
    }

    /** The value of an integer, whatever its base and suffix: 255 for `0xff_u8`. Null for any other literal. */
    val integerValue: java.math.BigInteger? get() {
        if (kind != RattleLiteralKind.INTEGER) return null
        val text = text
        val radix = when {
            text.startsWith("0x") -> 16
            text.startsWith("0o") -> 8
            text.startsWith("0b") -> 2
            else -> 10
        }
        val digits = text.substring(if (radix == 10) 0 else 2, numberSuffixStart(text, false)).replace("_", "")
        return digits.toBigIntegerOrNull(radix)
    }

    /** The value of a `true` or `false`. */
    val booleanValue: Boolean? get() = when (literalElement.node.elementType) {
        RattleTokenTypes.KW_TRUE -> true
        RattleTokenTypes.KW_FALSE -> false
        else -> null
    }

    /** The text between the quotes of a string or a character, with its escapes as they are written. */
    val quotedText: String? get() {
        val type = literalElement.node.elementType
        if (type != RattleTokenTypes.STRING && type != RattleTokenTypes.CHAR) return null
        val text = text
        val open = text.indexOfFirst { it == '"' || it == '\'' }
        if (open < 0) return null
        val close = text.lastIndexOf(text[open])
        return if (close > open) text.substring(open + 1, close) else text.substring(open + 1)
    }

    private fun integerDigitsEnd(text: String): Int = numberSuffixStart(text, false)

    /** Where the digits end: after the whole part, or also after the fraction and the exponent. */
    private fun numberSuffixStart(text: String, withFraction: Boolean): Int {
        fun digitsEnd(start: Int, radix: Int): Int {
            var end = start
            while (end < text.length && (text[end] == '_' || Character.digit(text[end], radix) >= 0)) end++
            return end
        }
        if (text.length > 1 && text[0] == '0') {
            when (text[1]) {
                'x' -> return digitsEnd(2, 16)
                'o' -> return digitsEnd(2, 8)
                'b' -> return digitsEnd(2, 2)
            }
        }
        var end = digitsEnd(0, 10)
        if (!withFraction) return end
        if (end < text.length && text[end] == '.') end = digitsEnd(end + 1, 10)
        if (end < text.length && (text[end] == 'e' || text[end] == 'E')) {
            var digits = end + 1
            if (digits < text.length && (text[digits] == '+' || text[digits] == '-')) digits++
            while (digits < text.length && text[digits] == '_') digits++
            if (digits < text.length && text[digits].isDigit()) end = digitsEnd(digits, 10)
        }
        return end
    }
}

/** A path that names a value: `x`, `Buffer::new`, `Kind::Plain`, `size_of::<T>`, `self`. */
class RattlePathExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    val path: RattlePath? get() = childOfType()
}

/** `_` on the left of an assignment: `_ = value`. */
class RattleUnderscoreExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr

/** `callee(a, b)` */
class RattleCallExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    val callee: RattleExpr? get() = childOfType()
    val argList: RattleArgList? get() = childOfType()
    val args: List<RattleExpr> get() = argList?.args ?: emptyList()
}

/** `(a, b)` of a call. */
class RattleArgList(node: ASTNode) : RattleElementImpl(node) {
    val args: List<RattleExpr> get() = childrenOfType()
}

/** `receiver.name::<T>(a, b)` */
class RattleMethodCallExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    val receiver: RattleExpr? get() = childOfType()
    val nameIdentifier: PsiElement? get() = token(RattleTokenTypes.IDENTIFIER)
    val methodName: String? get() = nameIdentifier?.text?.let(::unescapedName)
    val typeArgumentList: RattleTypeArgumentList? get() = childOfType()
    val argList: RattleArgList? get() = childOfType()
    val args: List<RattleExpr> get() = argList?.args ?: emptyList()

    /** The method that the name names. */
    override fun getReference(): PsiReference? = if (nameIdentifier == null) null else RattleMemberReference(this)
}

/** `receiver.name` and `receiver.0` */
class RattleFieldExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    val receiver: RattleExpr? get() = childOfType()

    /** The name of the field: an identifier, or a number for a field of a tuple. Null while it is being typed. */
    val fieldNameElement: PsiElement? get() = token(RattleTokenTypes.IDENTIFIER) ?: token(RattleTokenTypes.NUMBER)
    val fieldName: String? get() = fieldNameElement?.text?.let(::unescapedName)

    /** `0` of `pair.0`, or null for a named field. */
    val tupleIndex: Int? get() = token(RattleTokenTypes.NUMBER)?.text?.toIntOrNull()

    /** The field that the name names. */
    override fun getReference(): PsiReference? = if (token(RattleTokenTypes.IDENTIFIER) == null) null else RattleMemberReference(this)
}

/** `base[index]` */
class RattleIndexExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    val base: RattleExpr? get() = exprBefore(RattleTokenTypes.LBRACKET)
    val index: RattleExpr? get() = exprAfter(RattleTokenTypes.LBRACKET)
}

/** `value?` */
class RattleTryExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    val expr: RattleExpr? get() = childOfType()
}

/** `value.await` */
class RattleAwaitExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    val expr: RattleExpr? get() = childOfType()
}

/** `-value`, `!value`, `*value` */
class RattleUnaryExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    val operatorElement: PsiElement get() = firstChild

    /** [RattleTokenTypes.MINUS], [RattleTokenTypes.BANG] or [RattleTokenTypes.STAR]. */
    val operatorType: IElementType get() = operatorElement.node.elementType
    val isDeref: Boolean get() = operatorType == RattleTokenTypes.STAR
    val expr: RattleExpr? get() = childOfType()
}

/** `&place`, `&mut place`, `&pin mut place`, `&pin const place`, `&raw const place`, `&raw mut place` */
class RattleBorrowExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    val isMut: Boolean get() = hasToken(RattleTokenTypes.KW_MUT)

    /** True for `&raw const` and `&raw mut`, which give a pointer. */
    val isRaw: Boolean get() = word("raw") != null

    /** True for `&pin mut` and `&pin const`. */
    val isPinned: Boolean get() = word("pin") != null
    val expr: RattleExpr? get() = childOfType()
}

/** `left + right`, `left == right`, `left && right`, and the assignments `place = value`, `place += value` */
class RattleBinaryExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    val left: RattleExpr? get() = childOfType()
    val operatorElement: PsiElement? get() = node.findChildByType(BINARY_OPERATORS)?.psi

    /** The token of the operator; `>>`, `>=`, `&&` and their like are one token here. */
    val operatorType: IElementType? get() = operatorElement?.node?.elementType

    val right: RattleExpr? get() {
        var child = operatorElement?.nextSibling
        while (child != null) {
            if (child is RattleExpr) return child
            child = child.nextSibling
        }
        return null
    }

    /** True for `=`. */
    val isAssignment: Boolean get() = operatorType == RattleTokenTypes.EQ

    /** True for `+=`, `<<=` and their like. */
    val isCompoundAssignment: Boolean get() = operatorType.let { it != null && it in COMPOUND_ASSIGNMENTS }

    /** True for `&&` and `||`, which do not evaluate their right side when the left decides. */
    val isLazy: Boolean get() = operatorType == RattleTokenTypes.AND_AND || operatorType == RattleTokenTypes.OR_OR
}

internal val COMPOUND_ASSIGNMENTS: TokenSet = TokenSet.create(
    RattleTokenTypes.PLUS_EQ, RattleTokenTypes.MINUS_EQ, RattleTokenTypes.STAR_EQ, RattleTokenTypes.SLASH_EQ,
    RattleTokenTypes.PERCENT_EQ, RattleTokenTypes.AND_EQ, RattleTokenTypes.OR_EQ, RattleTokenTypes.CARET_EQ,
    RattleTokenTypes.SHL_EQ, RattleTokenTypes.SHR_EQ,
)

internal val BINARY_OPERATORS: TokenSet = TokenSet.orSet(
    COMPOUND_ASSIGNMENTS,
    TokenSet.create(
        RattleTokenTypes.EQ, RattleTokenTypes.OR_OR, RattleTokenTypes.AND_AND, RattleTokenTypes.EQ_EQ, RattleTokenTypes.NE,
        RattleTokenTypes.LT, RattleTokenTypes.LE, RattleTokenTypes.GT, RattleTokenTypes.GE, RattleTokenTypes.OR,
        RattleTokenTypes.CARET, RattleTokenTypes.AND, RattleTokenTypes.SHL, RattleTokenTypes.SHR, RattleTokenTypes.PLUS,
        RattleTokenTypes.MINUS, RattleTokenTypes.STAR, RattleTokenTypes.SLASH, RattleTokenTypes.PERCENT,
    ),
)

/** `start..end`, `start..=end`, `start..`, `..end`, `..` */
class RattleRangeExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    private val operator: PsiElement? get() = node.findChildByType(RANGE_OPERATORS)?.psi

    val start: RattleExpr? get() {
        var child = operator?.prevSibling
        while (child != null) {
            if (child is RattleExpr) return child
            child = child.prevSibling
        }
        return null
    }

    val end: RattleExpr? get() {
        var child = operator?.nextSibling
        while (child != null) {
            if (child is RattleExpr) return child
            child = child.nextSibling
        }
        return null
    }

    /** True for `..=`. */
    val isInclusive: Boolean get() = operator?.node?.elementType == RattleTokenTypes.DOT_DOT_EQ
}

/** `value as Type` */
class RattleCastExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    val expr: RattleExpr? get() = childOfType()
    val typeRef: RattleTypeRef? get() = childOfType()
}

/** `Point { x, y: 0, ..base }` */
class RattleStructLiteral(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    val path: RattlePath? get() = childOfType()
    val fields: List<RattleStructLiteralField> get() = childrenOfType()

    /** True when `..` stands in the braces, with a base or without. */
    val hasRest: Boolean get() = hasToken(RattleTokenTypes.DOT_DOT)

    /** `base` of `..base`: the value that gives the fields that are not named. */
    val base: RattleExpr? get() = exprAfter(RattleTokenTypes.DOT_DOT)
}

/** `name: value`, `0: value`, and the shorthand `name` in a struct literal. */
class RattleStructLiteralField(node: ASTNode) : RattleElementImpl(node), RattleAttributeOwner {
    /** True for `name`, which stands for `name: name`. */
    val isShorthand: Boolean get() = !hasToken(RattleTokenTypes.COLON)

    /** The name of the field: an identifier, or a number for a field of a tuple struct. */
    val fieldNameElement: PsiElement? get() =
        if (isShorthand) (expr as? RattlePathExpr)?.path?.referenceNameElement
        else token(RattleTokenTypes.IDENTIFIER) ?: token(RattleTokenTypes.NUMBER)

    val fieldName: String? get() = fieldNameElement?.text?.let(::unescapedName)

    /** The value of the field; for a shorthand, the path of the local of that name. */
    val expr: RattleExpr? get() = childOfType()

    /** The literal of the field. */
    val structLiteral: RattleStructLiteral? get() = parent as? RattleStructLiteral

    /** The field that the name names. */
    override fun getReference(): PsiReference? = if (fieldNameElement == null) null else RattleFieldReference(this)
}

/** `()`, `(a,)`, `(a, b)`; the unit value is the empty tuple. */
class RattleTupleExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    val exprs: List<RattleExpr> get() = childrenOfType()
    val isUnit: Boolean get() = exprs.isEmpty()
}

/** `(value)` */
class RattleParenExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    val expr: RattleExpr? get() = childOfType()
}

/** `[a, b, c]` and the repeat form `[value; count]` */
class RattleArrayExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    /** True for `[value; count]`. */
    val isRepeat: Boolean get() = hasToken(RattleTokenTypes.SEMICOLON)

    /** The elements of the list form; for the repeat form, the value and the count. */
    val exprs: List<RattleExpr> get() = childrenOfType()

    /** `value` of `[value; count]`. */
    val repeatValue: RattleExpr? get() = if (isRepeat) exprBefore(RattleTokenTypes.SEMICOLON) else null

    /** `count` of `[value; count]`. */
    val repeatCount: RattleExpr? get() = if (isRepeat) exprAfter(RattleTokenTypes.SEMICOLON) else null
}

/** `|a, b: B| body`, `move |a| body`, `async move |a| body`, `|a| -> R requires { } { ... }` */
class RattleClosureExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr, RattleAttributeOwner, RattleContractOwner {
    val isMove: Boolean get() = hasToken(RattleTokenTypes.KW_MOVE)
    val isAsync: Boolean get() = hasToken(RattleTokenTypes.KW_ASYNC)
    val valueParamList: RattleValueParamList? get() = childOfType()
    val valueParams: List<RattleValueParam> get() = valueParamList?.valueParams ?: emptyList()
    val retType: RattleRetType? get() = childOfType()

    /** The value of the closure; a block when a return type or a clause stands before it. */
    val body: RattleExpr? get() = childOfType()
}

/** A macro call where an expression or a statement stands: `name!(...)`, `vec![...]`, `prove! { term }`. */
class RattleMacroExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    val macroCall: RattleMacroCall? get() = childOfType()
}

/** `let pattern = value` in the condition of an `if`, a `while` or a match guard; `&&` chains them. */
class RattleLetExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    val pat: RattlePat? get() = childOfType()
    val expr: RattleExpr? get() = childOfType()
}

/** `return` and `return value` */
class RattleReturnExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    val expr: RattleExpr? get() = childOfType()
}

/** `break`, `break 'label`, `break value`, `break 'label value` */
class RattleBreakExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    val label: RattleLabel? get() = childOfType()
    val expr: RattleExpr? get() = childOfType()
}

/** `continue` and `continue 'label` */
class RattleContinueExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    val label: RattleLabel? get() = childOfType()
}

/** A block where an expression stands: `{ }`, `'label: { }`, `unsafe { }`, `const { }`, `async move requires { } { }` */
class RattleBlockExpr(node: ASTNode) : RattleElementImpl(node), RattleLabeledExpr, RattleContractOwner {
    val isUnsafe: Boolean get() = hasToken(RattleTokenTypes.KW_UNSAFE)
    val isAsync: Boolean get() = hasToken(RattleTokenTypes.KW_ASYNC)
    val isMove: Boolean get() = hasToken(RattleTokenTypes.KW_MOVE)
    val isConst: Boolean get() = hasToken(RattleTokenTypes.KW_CONST)
    val block: RattleBlock? get() = childOfType()
}

/** `do { body } finally { cleanup }` */
class RattleDoFinallyExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    val block: RattleBlock? get() = childOfType()

    /** The block after `finally`, which runs however the first one ends. */
    val finallyBlock: RattleBlock? get() = childrenOfType<RattleBlock>().getOrNull(1)
}

/** `if condition { } else if other { } else { }` */
class RattleIfExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    /** The condition; `let` and `&&` chains are expressions too, see [RattleLetExpr]. */
    val condition: RattleExpr? get() = childOfType()
    val thenBlock: RattleBlock? get() = childOfType()
    val elseBranch: RattleElseBranch? get() = childOfType()
}

/** `else { }` and `else if ...` */
class RattleElseBranch(node: ASTNode) : RattleElementImpl(node) {
    /** The block of a plain `else`. */
    val block: RattleBlock? get() = childOfType()

    /** The `if` of `else if`. */
    val ifExpr: RattleIfExpr? get() = childOfType()
}

/** `match scrutinee { arms }` */
class RattleMatchExpr(node: ASTNode) : RattleElementImpl(node), RattleExpr {
    val scrutinee: RattleExpr? get() = childOfType()
    val matchArmList: RattleMatchArmList? get() = childOfType()
    val arms: List<RattleMatchArm> get() = matchArmList?.arms ?: emptyList()
}

/** `{ arms }` of a `match`. */
class RattleMatchArmList(node: ASTNode) : RattleElementImpl(node) {
    val arms: List<RattleMatchArm> get() = childrenOfType()
}

/** `pattern if guard => value,` */
class RattleMatchArm(node: ASTNode) : RattleElementImpl(node), RattleAttributeOwner {
    val pat: RattlePat? get() = childOfType()
    val guard: RattleMatchArmGuard? get() = childOfType()

    /** The value of the arm. */
    val expr: RattleExpr? get() = childOfType()
}

/** `if condition` of a match arm. */
class RattleMatchArmGuard(node: ASTNode) : RattleElementImpl(node) {
    val expr: RattleExpr? get() = childOfType()
}

/** `'label: loop { }` */
class RattleLoopExpr(node: ASTNode) : RattleElementImpl(node), RattleLabeledExpr {
    val block: RattleBlock? get() = childOfType()
}

/** `'label: while condition { }` */
class RattleWhileExpr(node: ASTNode) : RattleElementImpl(node), RattleLabeledExpr {
    val condition: RattleExpr? get() = childOfType()
    val block: RattleBlock? get() = childOfType()
}

/** `'label: for pattern in iterable { }` */
class RattleForExpr(node: ASTNode) : RattleElementImpl(node), RattleLabeledExpr {
    val pat: RattlePat? get() = childOfType()

    /** What the loop goes over. */
    val iterable: RattleExpr? get() = exprAfter(RattleTokenTypes.KW_IN)
    val block: RattleBlock? get() = childOfType()
}

/** `'label:` before a loop or a block. */
class RattleLabelDecl(node: ASTNode) : RattleLocalElementImpl(node) {
    override fun presentationIcon(): Icon = AllIcons.Nodes.Tag
    override fun kindLabel(): String = "label"

    override fun getNameIdentifier(): PsiElement? = token(RattleTokenTypes.LIFETIME)

    /** The name with its quote: `'outer`. */
    override fun getName(): String? = nameIdentifier?.text

    override fun setName(name: String): PsiElement {
        val id = nameIdentifier ?: return this
        RattlePsiFactory(project).createLifetime(name)?.let { id.replace(it) }
        return this
    }
}

/** `'label` of `break 'label` and `continue 'label`. */
class RattleLabel(node: ASTNode) : RattleElementImpl(node) {
    val referenceNameElement: PsiElement? get() = token(RattleTokenTypes.LIFETIME)

    /** The name with its quote: `'outer`. */
    val referenceName: String? get() = referenceNameElement?.text

    override fun getReference(): PsiReference? = RattleLabelReference(this)
}
