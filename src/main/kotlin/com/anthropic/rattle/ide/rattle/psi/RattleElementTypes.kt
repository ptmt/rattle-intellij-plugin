package com.anthropic.rattle.ide.rattle.psi

import com.anthropic.rattle.ide.rattle.RattleLanguage
import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.lang.ASTNode
import com.intellij.psi.PsiElement
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.TokenSet

/** The type of a node of the tree, with the constructor of its PSI class. */
class RattleElementType(debugName: String, val factory: ((ASTNode) -> PsiElement)? = null) :
    IElementType(debugName, RattleLanguage) {
    override fun toString(): String = "RattleElementType.${super.toString()}"
}

/**
 * The nodes of the tree, one for each form of `rattle/compiler/syntax/src/form.rt` (some forms share a node, and
 * the tree keeps the parentheses that the compiler drops). The comment of each PSI class shows its syntax.
 */
object RattleElementTypes {
    @JvmField val FILE = IFileElementType(RattleLanguage)

    private fun type(name: String, factory: (ASTNode) -> PsiElement): RattleElementType = RattleElementType(name, factory)

    // ---- items ------------------------------------------------------------------------------------------------
    @JvmField val FN_ITEM = type("FN_ITEM", ::RattleFnItem)
    @JvmField val STRUCT_ITEM = type("STRUCT_ITEM", ::RattleStructItem)
    @JvmField val ENUM_ITEM = type("ENUM_ITEM", ::RattleEnumItem)
    @JvmField val ENUM_BODY = type("ENUM_BODY", ::RattleEnumBody)
    @JvmField val ENUM_VARIANT = type("ENUM_VARIANT", ::RattleEnumVariant)
    @JvmField val TRAIT_ITEM = type("TRAIT_ITEM", ::RattleTraitItem)
    @JvmField val IMPL_ITEM = type("IMPL_ITEM", ::RattleImplItem)
    @JvmField val MOD_ITEM = type("MOD_ITEM", ::RattleModItem)
    @JvmField val USE_ITEM = type("USE_ITEM", ::RattleUseItem)
    @JvmField val TYPE_ALIAS_ITEM = type("TYPE_ALIAS_ITEM", ::RattleTypeAliasItem)
    @JvmField val CONST_ITEM = type("CONST_ITEM", ::RattleConstItem)
    @JvmField val STATIC_ITEM = type("STATIC_ITEM", ::RattleStaticItem)
    @JvmField val GHOST_ITEM = type("GHOST_ITEM", ::RattleGhostItem)
    @JvmField val GHOST_USE_ITEM = type("GHOST_USE_ITEM", ::RattleGhostUseItem)
    @JvmField val EXTERN_BLOCK = type("EXTERN_BLOCK", ::RattleExternBlock)
    @JvmField val EXTERN_CRATE_ITEM = type("EXTERN_CRATE_ITEM", ::RattleExternCrateItem)
    @JvmField val MACRO_DEF = type("MACRO_DEF", ::RattleMacroDef)
    @JvmField val MACRO_ITEM = type("MACRO_ITEM", ::RattleMacroItem)

    /** The braces of a `mod`, an `impl`, a `trait` or an `extern` block, with the items between them. */
    @JvmField val ITEM_LIST = type("ITEM_LIST", ::RattleItemList)
    @JvmField val BLOCK_FIELDS = type("BLOCK_FIELDS", ::RattleBlockFields)
    @JvmField val TUPLE_FIELDS = type("TUPLE_FIELDS", ::RattleTupleFields)
    @JvmField val FIELD_DECL = type("FIELD_DECL", ::RattleFieldDecl)
    @JvmField val TUPLE_FIELD = type("TUPLE_FIELD", ::RattleTupleField)
    @JvmField val VALUE_PARAM_LIST = type("VALUE_PARAM_LIST", ::RattleValueParamList)
    @JvmField val VALUE_PARAM = type("VALUE_PARAM", ::RattleValueParam)
    @JvmField val SELF_PARAM = type("SELF_PARAM", ::RattleSelfParam)
    @JvmField val RET_TYPE = type("RET_TYPE", ::RattleRetType)
    @JvmField val VISIBILITY = type("VISIBILITY", ::RattleVisibility)
    @JvmField val ATTRIBUTE = type("ATTRIBUTE", ::RattleAttribute)

    // ---- use trees --------------------------------------------------------------------------------------------
    @JvmField val USE_TREE = type("USE_TREE", ::RattleUseTree)
    @JvmField val USE_GROUP = type("USE_GROUP", ::RattleUseGroup)
    @JvmField val USE_ALIAS = type("USE_ALIAS", ::RattleUseAlias)

    // ---- contracts --------------------------------------------------------------------------------------------
    @JvmField val CONTRACT_CLAUSE = type("CONTRACT_CLAUSE", ::RattleContractClause)
    @JvmField val CONTRACT_BODY = type("CONTRACT_BODY", ::RattleContractBody)

    // ---- macros -----------------------------------------------------------------------------------------------
    @JvmField val MACRO_CALL = type("MACRO_CALL", ::RattleMacroCall)
    @JvmField val TOKEN_TREE = type("TOKEN_TREE", ::RattleTokenTree)

    // ---- paths ------------------------------------------------------------------------------------------------
    @JvmField val PATH = type("PATH", ::RattlePath)
    @JvmField val TYPE_QUALIFIER = type("TYPE_QUALIFIER", ::RattleTypeQualifier)
    @JvmField val TYPE_ARGUMENT_LIST = type("TYPE_ARGUMENT_LIST", ::RattleTypeArgumentList)
    @JvmField val ASSOC_TYPE_BINDING = type("ASSOC_TYPE_BINDING", ::RattleAssocTypeBinding)
    @JvmField val CONST_ARG = type("CONST_ARG", ::RattleConstArg)
    @JvmField val FN_SUGAR_ARGS = type("FN_SUGAR_ARGS", ::RattleFnSugarArgs)
    @JvmField val LIFETIME = type("LIFETIME", ::RattleLifetime)

    // ---- generics ---------------------------------------------------------------------------------------------
    @JvmField val TYPE_PARAM_LIST = type("TYPE_PARAM_LIST", ::RattleTypeParamList)
    @JvmField val TYPE_PARAM = type("TYPE_PARAM", ::RattleTypeParam)
    @JvmField val LIFETIME_PARAM = type("LIFETIME_PARAM", ::RattleLifetimeParam)
    @JvmField val CONST_PARAM = type("CONST_PARAM", ::RattleConstParam)
    @JvmField val LEVEL_PARAM = type("LEVEL_PARAM", ::RattleLevelParam)
    @JvmField val TYPE_BOUND_LIST = type("TYPE_BOUND_LIST", ::RattleTypeBoundList)
    @JvmField val TYPE_BOUND = type("TYPE_BOUND", ::RattleTypeBound)
    @JvmField val FOR_LIFETIMES = type("FOR_LIFETIMES", ::RattleForLifetimes)
    @JvmField val WHERE_CLAUSE = type("WHERE_CLAUSE", ::RattleWhereClause)
    @JvmField val WHERE_PRED = type("WHERE_PRED", ::RattleWherePred)
    @JvmField val LOGIC_PRED = type("LOGIC_PRED", ::RattleLogicPred)
    @JvmField val LEVEL_BOUND_PRED = type("LEVEL_BOUND_PRED", ::RattleLevelBoundPred)

    // ---- types ------------------------------------------------------------------------------------------------
    @JvmField val PATH_TYPE = type("PATH_TYPE", ::RattlePathType)
    @JvmField val REF_TYPE = type("REF_TYPE", ::RattleRefType)
    @JvmField val PTR_TYPE = type("PTR_TYPE", ::RattlePtrType)
    @JvmField val SLICE_TYPE = type("SLICE_TYPE", ::RattleSliceType)
    @JvmField val ARRAY_TYPE = type("ARRAY_TYPE", ::RattleArrayType)
    @JvmField val TUPLE_TYPE = type("TUPLE_TYPE", ::RattleTupleType)
    @JvmField val PAREN_TYPE = type("PAREN_TYPE", ::RattleParenType)
    @JvmField val FN_PTR_TYPE = type("FN_PTR_TYPE", ::RattleFnPtrType)
    @JvmField val FN_PTR_PARAM = type("FN_PTR_PARAM", ::RattleFnPtrParam)
    @JvmField val DYN_TYPE = type("DYN_TYPE", ::RattleDynType)
    @JvmField val IMPL_TYPE = type("IMPL_TYPE", ::RattleImplType)
    @JvmField val NEVER_TYPE = type("NEVER_TYPE", ::RattleNeverType)
    @JvmField val INFER_TYPE = type("INFER_TYPE", ::RattleInferType)
    @JvmField val MACRO_TYPE = type("MACRO_TYPE", ::RattleMacroType)

    // ---- patterns ---------------------------------------------------------------------------------------------
    @JvmField val PAT_BINDING = type("PAT_BINDING", ::RattlePatBinding)
    @JvmField val PAT_WILD = type("PAT_WILD", ::RattlePatWild)
    @JvmField val PAT_REST = type("PAT_REST", ::RattlePatRest)
    @JvmField val PAT_LITERAL = type("PAT_LITERAL", ::RattlePatLiteral)
    @JvmField val PAT_RANGE = type("PAT_RANGE", ::RattlePatRange)
    @JvmField val PAT_REF = type("PAT_REF", ::RattlePatRef)
    @JvmField val PAT_TUPLE = type("PAT_TUPLE", ::RattlePatTuple)
    @JvmField val PAT_PAREN = type("PAT_PAREN", ::RattlePatParen)
    @JvmField val PAT_SLICE = type("PAT_SLICE", ::RattlePatSlice)
    @JvmField val PAT_OR = type("PAT_OR", ::RattlePatOr)
    @JvmField val PAT_PATH = type("PAT_PATH", ::RattlePatPath)
    @JvmField val PAT_TUPLE_STRUCT = type("PAT_TUPLE_STRUCT", ::RattlePatTupleStruct)
    @JvmField val PAT_STRUCT = type("PAT_STRUCT", ::RattlePatStruct)
    @JvmField val PAT_FIELD = type("PAT_FIELD", ::RattlePatField)
    @JvmField val PAT_MACRO = type("PAT_MACRO", ::RattlePatMacro)

    // ---- statements -------------------------------------------------------------------------------------------
    @JvmField val BLOCK = type("BLOCK", ::RattleBlock)
    @JvmField val LET_STMT = type("LET_STMT", ::RattleLetStmt)
    @JvmField val EXPR_STMT = type("EXPR_STMT", ::RattleExprStmt)
    @JvmField val EMPTY_STMT = type("EMPTY_STMT", ::RattleEmptyStmt)

    // ---- expressions ------------------------------------------------------------------------------------------
    @JvmField val LIT_EXPR = type("LIT_EXPR", ::RattleLitExpr)
    @JvmField val PATH_EXPR = type("PATH_EXPR", ::RattlePathExpr)
    @JvmField val UNDERSCORE_EXPR = type("UNDERSCORE_EXPR", ::RattleUnderscoreExpr)
    @JvmField val CALL_EXPR = type("CALL_EXPR", ::RattleCallExpr)
    @JvmField val ARG_LIST = type("ARG_LIST", ::RattleArgList)
    @JvmField val METHOD_CALL_EXPR = type("METHOD_CALL_EXPR", ::RattleMethodCallExpr)
    @JvmField val FIELD_EXPR = type("FIELD_EXPR", ::RattleFieldExpr)
    @JvmField val INDEX_EXPR = type("INDEX_EXPR", ::RattleIndexExpr)
    @JvmField val TRY_EXPR = type("TRY_EXPR", ::RattleTryExpr)
    @JvmField val AWAIT_EXPR = type("AWAIT_EXPR", ::RattleAwaitExpr)
    @JvmField val UNARY_EXPR = type("UNARY_EXPR", ::RattleUnaryExpr)
    @JvmField val BORROW_EXPR = type("BORROW_EXPR", ::RattleBorrowExpr)
    @JvmField val BINARY_EXPR = type("BINARY_EXPR", ::RattleBinaryExpr)
    @JvmField val RANGE_EXPR = type("RANGE_EXPR", ::RattleRangeExpr)
    @JvmField val CAST_EXPR = type("CAST_EXPR", ::RattleCastExpr)
    @JvmField val STRUCT_LITERAL = type("STRUCT_LITERAL", ::RattleStructLiteral)
    @JvmField val STRUCT_LITERAL_FIELD = type("STRUCT_LITERAL_FIELD", ::RattleStructLiteralField)
    @JvmField val TUPLE_EXPR = type("TUPLE_EXPR", ::RattleTupleExpr)
    @JvmField val PAREN_EXPR = type("PAREN_EXPR", ::RattleParenExpr)
    @JvmField val ARRAY_EXPR = type("ARRAY_EXPR", ::RattleArrayExpr)
    @JvmField val CLOSURE_EXPR = type("CLOSURE_EXPR", ::RattleClosureExpr)
    @JvmField val MACRO_EXPR = type("MACRO_EXPR", ::RattleMacroExpr)
    @JvmField val LET_EXPR = type("LET_EXPR", ::RattleLetExpr)
    @JvmField val RETURN_EXPR = type("RETURN_EXPR", ::RattleReturnExpr)
    @JvmField val BREAK_EXPR = type("BREAK_EXPR", ::RattleBreakExpr)
    @JvmField val CONTINUE_EXPR = type("CONTINUE_EXPR", ::RattleContinueExpr)
    @JvmField val BLOCK_EXPR = type("BLOCK_EXPR", ::RattleBlockExpr)
    @JvmField val DO_FINALLY_EXPR = type("DO_FINALLY_EXPR", ::RattleDoFinallyExpr)
    @JvmField val IF_EXPR = type("IF_EXPR", ::RattleIfExpr)
    @JvmField val ELSE_BRANCH = type("ELSE_BRANCH", ::RattleElseBranch)
    @JvmField val MATCH_EXPR = type("MATCH_EXPR", ::RattleMatchExpr)
    @JvmField val MATCH_ARM_LIST = type("MATCH_ARM_LIST", ::RattleMatchArmList)
    @JvmField val MATCH_ARM = type("MATCH_ARM", ::RattleMatchArm)
    @JvmField val MATCH_ARM_GUARD = type("MATCH_ARM_GUARD", ::RattleMatchArmGuard)
    @JvmField val LOOP_EXPR = type("LOOP_EXPR", ::RattleLoopExpr)
    @JvmField val WHILE_EXPR = type("WHILE_EXPR", ::RattleWhileExpr)
    @JvmField val FOR_EXPR = type("FOR_EXPR", ::RattleForExpr)
    @JvmField val LABEL_DECL = type("LABEL_DECL", ::RattleLabelDecl)
    @JvmField val LABEL = type("LABEL", ::RattleLabel)

    /** The nodes whose PSI is a [RattleTypeRef]. */
    val TYPES: TokenSet = TokenSet.create(
        PATH_TYPE, REF_TYPE, PTR_TYPE, SLICE_TYPE, ARRAY_TYPE, TUPLE_TYPE, PAREN_TYPE, FN_PTR_TYPE, DYN_TYPE,
        IMPL_TYPE, NEVER_TYPE, INFER_TYPE, MACRO_TYPE,
    )

    /** The nodes whose PSI is a [RattlePat]. */
    val PATTERNS: TokenSet = TokenSet.create(
        PAT_BINDING, PAT_WILD, PAT_REST, PAT_LITERAL, PAT_RANGE, PAT_REF, PAT_TUPLE, PAT_PAREN, PAT_SLICE, PAT_OR,
        PAT_PATH, PAT_TUPLE_STRUCT, PAT_STRUCT, PAT_MACRO,
    )

    /** The nodes whose PSI is a [RattleExpr]. */
    val EXPRESSIONS: TokenSet = TokenSet.create(
        LIT_EXPR, PATH_EXPR, UNDERSCORE_EXPR, CALL_EXPR, METHOD_CALL_EXPR, FIELD_EXPR, INDEX_EXPR, TRY_EXPR,
        AWAIT_EXPR, UNARY_EXPR, BORROW_EXPR, BINARY_EXPR, RANGE_EXPR, CAST_EXPR, STRUCT_LITERAL, TUPLE_EXPR,
        PAREN_EXPR, ARRAY_EXPR, CLOSURE_EXPR, MACRO_EXPR, LET_EXPR, RETURN_EXPR, BREAK_EXPR, CONTINUE_EXPR,
        BLOCK_EXPR, DO_FINALLY_EXPR, IF_EXPR, MATCH_EXPR, LOOP_EXPR, WHILE_EXPR, FOR_EXPR,
    )

    /** The nodes whose PSI is a [RattleItem]. */
    val ITEMS: TokenSet = TokenSet.create(
        FN_ITEM, STRUCT_ITEM, ENUM_ITEM, TRAIT_ITEM, IMPL_ITEM, MOD_ITEM, USE_ITEM, TYPE_ALIAS_ITEM, CONST_ITEM,
        STATIC_ITEM, GHOST_ITEM, GHOST_USE_ITEM, EXTERN_BLOCK, EXTERN_CRATE_ITEM, MACRO_DEF, MACRO_ITEM,
    )

    /** The nodes that declare a name which code outside their item can use: the items, the fields, the variants. */
    val DECLARATIONS: TokenSet = TokenSet.orSet(ITEMS, TokenSet.create(FIELD_DECL, ENUM_VARIANT))

    fun createElement(node: ASTNode): PsiElement =
        (node.elementType as? RattleElementType)?.factory?.invoke(node) ?: ASTWrapperPsiElement(node)
}
