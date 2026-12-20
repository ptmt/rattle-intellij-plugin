package com.anthropic.rattle.ide.rattle.psi

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.anthropic.rattle.ide.rattle.navigation.RattleBindingReference
import com.anthropic.rattle.ide.rattle.navigation.RattleFieldReference
import com.anthropic.rattle.ide.rattle.resolve.RattleScopes
import com.intellij.icons.AllIcons
import com.intellij.lang.ASTNode
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiReference
import com.intellij.psi.tree.TokenSet
import javax.swing.Icon

/**
 * A name that a pattern binds: `x`, `mut x`, `ref x`, `ref pin mut x`, `x @ Some(_)`. A lone name is always parsed
 * as a binding; whether `LIMIT` or `None` is really a constant or a variant is for the resolver to say, see
 * [isConstantLike].
 */
class RattlePatBinding(node: ASTNode) : RattleLocalElementImpl(node), RattlePat {
    override fun presentationIcon(): Icon = if (isParameter) AllIcons.Nodes.Parameter else AllIcons.Nodes.Variable
    override fun kindLabel(): String = if (isParameter) "parameter" else "variable"

    val isRef: Boolean get() = hasToken(RattleTokenTypes.KW_REF)
    val isMut: Boolean get() = hasToken(RattleTokenTypes.KW_MUT)

    /** True for `pin x`, `pin mut x` and `pin const x`. */
    val isPinned: Boolean get() {
        val first = token(RattleTokenTypes.IDENTIFIER) ?: return false
        return first != nameIdentifier && first.textMatches("pin")
    }

    /** `pin` is a word, so the name is the last identifier before the `@`. */
    override fun getNameIdentifier(): PsiElement? {
        var name: PsiElement? = null
        var child = firstChild
        while (child != null) {
            val type = child.node.elementType
            if (type == RattleTokenTypes.AT) break
            if (type == RattleTokenTypes.IDENTIFIER || type == RattleTokenTypes.KW_SELF) name = child
            child = child.nextSibling
        }
        return name
    }

    /** `Some(_)` of `x @ Some(_)`. */
    val subPat: RattlePat? get() = childOfType()

    /** The parameter whose pattern holds this binding: that of `a` in `fn f(a: A)` and in `|(a, b)| ...`; null for a local. */
    val valueParam: RattleValueParam? get() {
        var holder = parent
        while (holder is RattlePat || holder is RattlePatField) holder = holder.parent
        return holder as? RattleValueParam
    }

    /** True for a name that a parameter of a function binds, as opposed to one of a closure or a local. */
    val isParameter: Boolean get() = valueParam?.isFnParam == true

    /** `origin` of the pattern `Definition { origin, .. }`, which stands for `origin: origin`. */
    val isFieldShorthand: Boolean get() = parent is RattlePatField

    /**
     * True when the name stands for a constant, a static, a unit struct or a unit variant, so that the pattern
     * compares with it and binds nothing. Then the binding has a reference to that item, and declares no name.
     */
    val isConstantLike: Boolean get() = constantTarget != null

    /** The item that the name stands for when [isConstantLike]. */
    val constantTarget: RattleNamedElement? get() = RattleScopes.constantNamedBy(this)

    /** A name that is a constant is a usage of it. */
    override fun getReference(): PsiReference? = if (isConstantLike) RattleBindingReference(this) else null

    /** A shorthand keeps the name of its field: `Definition { origin, .. }` becomes `Definition { origin: source, .. }`. */
    override fun setName(name: String): PsiElement {
        val oldName = this.name
        if (oldName != null && oldName != name && isFieldShorthand) RattlePsiFactory(project).insertFieldName(this, oldName)
        return super.setName(name)
    }
}

/** `_` */
class RattlePatWild(node: ASTNode) : RattleElementImpl(node), RattlePat

/** `..` among the elements of a tuple or a slice pattern. */
class RattlePatRest(node: ASTNode) : RattleElementImpl(node), RattlePat

/** `1`, `-1`, `"text"`, `b'a'`, `true` */
class RattlePatLiteral(node: ASTNode) : RattleElementImpl(node), RattlePat {
    val isNegative: Boolean get() = hasToken(RattleTokenTypes.MINUS)
    val literal: RattleLitExpr? get() = childOfType()
}

/** `0..=9`, `'a'..'z'`, `..=MAX`, `MIN..`; each end is a literal or a path. */
class RattlePatRange(node: ASTNode) : RattleElementImpl(node), RattlePat {
    private val operator: PsiElement? get() = node.findChildByType(RANGE_OPERATORS)?.psi

    val start: RattlePat? get() {
        var child = operator?.prevSibling
        while (child != null) {
            if (child is RattlePat) return child
            child = child.prevSibling
        }
        return null
    }

    val end: RattlePat? get() {
        var child = operator?.nextSibling
        while (child != null) {
            if (child is RattlePat) return child
            child = child.nextSibling
        }
        return null
    }

    /** True for `..=`. */
    val isInclusive: Boolean get() = operator?.node?.elementType == RattleTokenTypes.DOT_DOT_EQ
}

internal val RANGE_OPERATORS: TokenSet = TokenSet.create(RattleTokenTypes.DOT_DOT, RattleTokenTypes.DOT_DOT_EQ)

/** `&pattern` and `&mut pattern` */
class RattlePatRef(node: ASTNode) : RattleElementImpl(node), RattlePat {
    val isMut: Boolean get() = hasToken(RattleTokenTypes.KW_MUT)
    val pat: RattlePat? get() = childOfType()
}

/** `()`, `(a,)`, `(a, b)`, `(first, ..)` */
class RattlePatTuple(node: ASTNode) : RattleElementImpl(node), RattlePat {
    val pats: List<RattlePat> get() = childrenOfType()
}

/** `(pattern)` */
class RattlePatParen(node: ASTNode) : RattleElementImpl(node), RattlePat {
    val pat: RattlePat? get() = childOfType()
}

/** `[first, .., last]`, `[a, rest @ ..]` */
class RattlePatSlice(node: ASTNode) : RattleElementImpl(node), RattlePat {
    val pats: List<RattlePat> get() = childrenOfType()
}

/** `A | B(_) | C`; each alternative binds the same names. */
class RattlePatOr(node: ASTNode) : RattleElementImpl(node), RattlePat {
    val pats: List<RattlePat> get() = childrenOfType()
}

/** A path that names a constant or a unit variant: `Kind::Plain`, `Self::LIMIT`, `<T as Trait>::ZERO`. */
class RattlePatPath(node: ASTNode) : RattleElementImpl(node), RattlePat {
    val path: RattlePath? get() = childOfType()
}

/** `Some(x)`, `Kind::Pair(a, ..)` */
class RattlePatTupleStruct(node: ASTNode) : RattleElementImpl(node), RattlePat {
    val path: RattlePath? get() = childOfType()

    /** The patterns in the parentheses; a `..` among them is a [RattlePatRest]. */
    val pats: List<RattlePat> get() = childrenOfType()
}

/** `Point { x, y: 0, .. }` */
class RattlePatStruct(node: ASTNode) : RattleElementImpl(node), RattlePat {
    val path: RattlePath? get() = childOfType()
    val fields: List<RattlePatField> get() = childrenOfType()

    /** True when `..` stands for the fields that are not named. */
    val hasRest: Boolean get() = hasToken(RattleTokenTypes.DOT_DOT)
}

/** `name: pattern`, `0: pattern`, and the shorthand `name`, `ref mut name` in a struct pattern. */
class RattlePatField(node: ASTNode) : RattleElementImpl(node), RattleAttributeOwner {
    /** True for `name`, which stands for `name: name`. */
    val isShorthand: Boolean get() = !hasToken(RattleTokenTypes.COLON)

    /** The binding of a shorthand. */
    val binding: RattlePatBinding? get() = if (isShorthand) childOfType() else null

    /** The name of the field: an identifier, or a number for a field of a tuple struct. */
    val fieldNameElement: PsiElement? get() =
        if (isShorthand) binding?.nameIdentifier else token(RattleTokenTypes.IDENTIFIER) ?: token(RattleTokenTypes.NUMBER)

    val fieldName: String? get() = fieldNameElement?.text?.let(::unescapedName)

    /** The pattern of the field; for a shorthand, its binding. */
    val pat: RattlePat? get() = childOfType()

    /** The struct pattern of the field. */
    val patStruct: RattlePatStruct? get() = parent as? RattlePatStruct

    /** The field that the name names. */
    override fun getReference(): PsiReference? = if (fieldNameElement == null) null else RattleFieldReference(this)
}

/** A macro call where a pattern stands: `name!(...)`. */
class RattlePatMacro(node: ASTNode) : RattleElementImpl(node), RattlePat {
    val macroCall: RattleMacroCall? get() = childOfType()
}

/** The names that [pat] binds, in source order; those that stand for constants are among them. */
fun bindingsOf(pat: RattlePat?): List<RattlePatBinding> {
    if (pat == null) return emptyList()
    val result = ArrayList<RattlePatBinding>(2)
    collectBindings(pat, result)
    return result
}

private fun collectBindings(element: PsiElement, result: MutableList<RattlePatBinding>) {
    if (element is RattlePatBinding) result += element
    // a pattern that a macro call stands for binds what its expansion binds
    if (element is RattlePatMacro) {
        val expanded = element.macroCall?.let { com.anthropic.rattle.ide.rattle.resolve.RattleNameResolutionImpl.getInstance(it.project).expansionOf(it)?.pat }
        if (expanded != null) collectBindings(expanded, result)
        return
    }
    // only patterns and the fields of struct patterns hold bindings; an expression or a path does not
    var child = element.firstChild
    while (child != null) {
        if (child is RattlePat || child is RattlePatField) collectBindings(child, result)
        child = child.nextSibling
    }
}
