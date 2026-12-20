package com.anthropic.rattle.ide.rattle.psi

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.intellij.lang.ASTNode

/** `{ statements }`: the body of a function, a loop, an `if`, or a block expression. */
class RattleBlock(node: ASTNode) : RattleElementImpl(node), RattleItemHolder {
    /** The statements and items in source order. */
    val statements: List<RattleStmt> get() = childrenOfType()

    /**
     * The expression that gives the block its value: the last statement, when it is an expression with no `;`
     * after it. Null when the block ends with a `;`, a `let` or an item, or is empty.
     */
    val tailExpr: RattleExpr? get() {
        var child = lastChild
        while (child != null) {
            if (child is RattleStmt) return (child as? RattleExprStmt)?.takeIf { !it.hasSemicolon }?.expr
            child = child.prevSibling
        }
        return null
    }
}

/** `let pattern: Type = value;` and `let pattern = value else { ... };` */
class RattleLetStmt(node: ASTNode) : RattleElementImpl(node), RattleStmt, RattleAttributeOwner {
    val pat: RattlePat? get() = childOfType()
    val typeRef: RattleTypeRef? get() = childOfType()

    /** The value after `=`. */
    val initializer: RattleExpr? get() = exprAfter(RattleTokenTypes.EQ)

    /** The block after `else`, which runs when the pattern does not match and never ends normally. */
    val elseBlock: RattleBlock? get() = childOfType()

    /** The names that the pattern binds; they are seen after the statement. */
    val bindings: List<RattlePatBinding> get() = bindingsOf(pat)
}

/** An expression as a statement: `call();`, `if a { }`, and the last `value` of a block. */
class RattleExprStmt(node: ASTNode) : RattleElementImpl(node), RattleStmt, RattleAttributeOwner {
    val expr: RattleExpr? get() = childOfType()

    /** False for the expression that ends a block and gives it its value, and for `if a { }` and its like. */
    val hasSemicolon: Boolean get() = lastChild?.node?.elementType == RattleTokenTypes.SEMICOLON
}

/** A lone `;` */
class RattleEmptyStmt(node: ASTNode) : RattleElementImpl(node), RattleStmt
