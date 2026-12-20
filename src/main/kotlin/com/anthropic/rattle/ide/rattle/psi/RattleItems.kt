package com.anthropic.rattle.ide.rattle.psi

import com.anthropic.rattle.ide.RattleIcons
import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.intellij.icons.AllIcons
import com.intellij.lang.ASTNode
import com.intellij.navigation.ItemPresentation
import com.intellij.psi.PsiElement
import com.intellij.psi.tree.IElementType
import javax.swing.Icon

/**
 * `pub const async unsafe extern "C" fn name<T>(self, a: A) -> R where T: B requires { } { ... }`; also
 * `safe fn`, `asm fn ... for "target" { }`, `final fn`, and a declaration that ends in `;`.
 */
class RattleFnItem(node: ASTNode) : RattleNamedElementImpl(node), RattleItem, RattleGenericDeclaration, RattleContractOwner {
    override val nameKeyword: IElementType get() = RattleTokenTypes.KW_FN
    override fun presentationIcon(): Icon = AllIcons.Nodes.Function
    override fun kindLabel(): String = "function"

    val isConst: Boolean get() = hasToken(RattleTokenTypes.KW_CONST)
    val isAsync: Boolean get() = hasToken(RattleTokenTypes.KW_ASYNC)
    val isUnsafe: Boolean get() = hasToken(RattleTokenTypes.KW_UNSAFE)
    val isFinal: Boolean get() = hasToken(RattleTokenTypes.KW_FINAL)
    val isExtern: Boolean get() = hasToken(RattleTokenTypes.KW_EXTERN)

    /** `safe fn`: a foreign function that needs no `unsafe` to call. */
    val isSafe: Boolean get() = modifierWord("safe") != null

    /** `asm fn`: a clause `for "target" { }` names the machine code that does what the body says. */
    val isAsm: Boolean get() = modifierWord("asm") != null

    /** `"C"` of `extern "C" fn`, with its quotes. */
    val abiElement: PsiElement? get() = token(RattleTokenTypes.STRING)

    /** `C` of `extern "C" fn`. */
    val abi: String? get() = abiElement?.text?.trim('"')

    val valueParamList: RattleValueParamList? get() = childOfType()

    /** `self`, `&mut self`, `self: Type`; null for a function with no receiver. */
    val selfParam: RattleSelfParam? get() = valueParamList?.selfParam

    /** The parameters other than `self`. */
    val valueParams: List<RattleValueParam> get() = valueParamList?.valueParams ?: emptyList()

    val retType: RattleRetType? get() = childOfType()

    /** The body, or null for a declaration that ends in `;`. */
    val block: RattleBlock? get() = childOfType()

    /** True for a function with `#[test]`. */
    val isTest: Boolean get() = hasAttribute("test")

    /** A word before `fn` that is a keyword only there. */
    private fun modifierWord(word: String): PsiElement? {
        var child = firstChild
        while (child != null) {
            val type = child.node.elementType
            if (type == RattleTokenTypes.KW_FN) return null
            if (type == RattleTokenTypes.IDENTIFIER && child.textMatches(word)) return child
            child = child.nextSibling
        }
        return null
    }
}

/** `(self, a: A, mut b: B)` of a function, and `|a, (b, c): Pair|` of a closure. */
class RattleValueParamList(node: ASTNode) : RattleElementImpl(node) {
    val selfParam: RattleSelfParam? get() = childOfType()
    val valueParams: List<RattleValueParam> get() = childrenOfType()
}

/** `pattern: Type` in the parameters of a function, and `pattern` or `pattern: Type` in those of a closure. */
class RattleValueParam(node: ASTNode) : RattleElementImpl(node), RattleAttributeOwner {
    val pat: RattlePat? get() = childOfType()

    /** Null for a closure parameter with no type. */
    val typeRef: RattleTypeRef? get() = childOfType()

    /** True in `fn f(a: A)`, false in `|a| ...`. */
    val isFnParam: Boolean get() = parent?.parent is RattleFnItem
}

/** `self`, `mut self`, `pin self`, `&self`, `&'a mut self`, `&pin mut self`, `self: Type`. */
class RattleSelfParam(node: ASTNode) : RattleLocalElementImpl(node), RattleAttributeOwner {
    override fun presentationIcon(): Icon = AllIcons.Nodes.Parameter
    override fun kindLabel(): String = "parameter"

    override fun getNameIdentifier(): PsiElement? = token(RattleTokenTypes.KW_SELF)
    override fun getName(): String = "self"
    override fun setName(name: String): PsiElement = this

    /** True for `&self` and its like. */
    val isRef: Boolean get() = hasToken(RattleTokenTypes.AND)
    val isMut: Boolean get() = hasToken(RattleTokenTypes.KW_MUT)

    /** True for `pin self`, `&pin mut self` and `&pin const self`. */
    val isPinned: Boolean get() = word("pin") != null
    val lifetime: RattleLifetime? get() = childOfType()

    /** `Type` of `self: Type`. */
    val typeRef: RattleTypeRef? get() = childOfType()
}

/** `-> Type` */
class RattleRetType(node: ASTNode) : RattleElementImpl(node) {
    val typeRef: RattleTypeRef? get() = childOfType()
}

/** `struct Name<T> { a: A }`, `struct Name(A, B);`, `struct Name;`; `logic l` goes to the `where` clause. */
class RattleStructItem(node: ASTNode) : RattleNamedElementImpl(node), RattleItem, RattleGenericDeclaration, RattleFieldsOwner {
    override val nameKeyword: IElementType get() = RattleTokenTypes.KW_STRUCT
    override fun presentationIcon(): Icon = AllIcons.Nodes.Class
    override fun kindLabel(): String = "struct"
}

/** `{ a: A, pin b: B, ghost c: { term } }` of a struct or a variant. */
class RattleBlockFields(node: ASTNode) : RattleElementImpl(node) {
    val fields: List<RattleFieldDecl> get() = childrenOfType()
}

/** `(A, pub B)` of a struct or a variant. */
class RattleTupleFields(node: ASTNode) : RattleElementImpl(node) {
    val fields: List<RattleTupleField> get() = childrenOfType()
}

/** `pub name: Type`, `pin name: Type`, and the ghost field `ghost name: { term }`. */
class RattleFieldDecl(node: ASTNode) : RattleNamedElementImpl(node), RattleAttributeOwner {
    override fun presentationIcon(): Icon = AllIcons.Nodes.Field
    override fun kindLabel(): String = "field"

    val visibility: RattleVisibility? get() = childOfType()

    /** A field of the proof: its type is an AnTT term, see [contractBody]. */
    val isGhost: Boolean get() = hasToken(RattleTokenTypes.KW_GHOST)
    val isPinned: Boolean get() {
        val first = node.findChildByType(RattleTokenTypes.IDENTIFIER)?.psi ?: return false
        return first.textMatches("pin") && first != nameIdentifier
    }

    /** `pin` is a word, so the name is the last identifier before the `:`. */
    override fun getNameIdentifier(): PsiElement? {
        var name: PsiElement? = null
        var child = firstChild
        while (child != null) {
            val type = child.node.elementType
            if (type == RattleTokenTypes.COLON) break
            if (type == RattleTokenTypes.IDENTIFIER) name = child
            child = child.nextSibling
        }
        return name
    }

    /** Null for a ghost field. */
    val typeRef: RattleTypeRef? get() = childOfType()

    /** The type of a ghost field. */
    val contractBody: RattleContractBody? get() = childOfType()

    /** The struct or the variant of the field. */
    val owner: RattleFieldsOwner? get() = parent?.parent as? RattleFieldsOwner
}

/** `pub Type` in `struct Name(pub Type, pin Other);` */
class RattleTupleField(node: ASTNode) : RattleElementImpl(node), RattleAttributeOwner {
    val visibility: RattleVisibility? get() = childOfType()
    val isPinned: Boolean get() = word("pin") != null
    val typeRef: RattleTypeRef? get() = childOfType()

    /** `0` for the first field. */
    val index: Int get() = (parent as? RattleTupleFields)?.fields?.indexOf(this) ?: -1
}

/** `enum Name<T> { A, B(T), C { a: A }, D = 1 }` */
class RattleEnumItem(node: ASTNode) : RattleNamedElementImpl(node), RattleItem, RattleGenericDeclaration {
    override val nameKeyword: IElementType get() = RattleTokenTypes.KW_ENUM
    override fun presentationIcon(): Icon = AllIcons.Nodes.Enum
    override fun kindLabel(): String = "enum"

    val enumBody: RattleEnumBody? get() = childOfType()
    val variants: List<RattleEnumVariant> get() = enumBody?.variants ?: emptyList()
}

/** `{ A, B(T) }` of an enum. */
class RattleEnumBody(node: ASTNode) : RattleElementImpl(node) {
    val variants: List<RattleEnumVariant> get() = childrenOfType()
}

/** `Name`, `Name(A, B)`, `Name { a: A }`, `Name = 1` */
class RattleEnumVariant(node: ASTNode) : RattleNamedElementImpl(node), RattleAttributeOwner, RattleFieldsOwner {
    override fun presentationIcon(): Icon = AllIcons.Nodes.Constant
    override fun kindLabel(): String = "variant"

    /** `1` of `Name = 1`. */
    val discriminant: RattleExpr? get() = exprAfter(RattleTokenTypes.EQ)
    val enumItem: RattleEnumItem? get() = parent?.parent as? RattleEnumItem
}

/** `trait Name<T>: Super + 'a where T: B { items }` */
class RattleTraitItem(node: ASTNode) : RattleNamedElementImpl(node), RattleItem, RattleGenericDeclaration {
    override val nameKeyword: IElementType get() = RattleTokenTypes.KW_TRAIT
    override fun presentationIcon(): Icon = AllIcons.Nodes.Interface
    override fun kindLabel(): String = "trait"

    val isUnsafe: Boolean get() = hasToken(RattleTokenTypes.KW_UNSAFE)

    /** `Super + 'a` of `trait Name: Super + 'a`. */
    val superTraitBounds: RattleTypeBoundList? get() = childOfType()
    val itemList: RattleItemList? get() = childOfType()

    /** The functions, types, constants and ghost members of the trait. */
    val members: List<RattleItem> get() = itemList?.items ?: emptyList()
}

/**
 * `impl<T> Trait for Type where T: B { items }`, `impl Type { }`, the negative `impl !Trait for Type`, and the
 * named `impl Ord for Point as ByX { }`, whose name is `ByX`.
 */
class RattleImplItem(node: ASTNode) : RattleNamedElementImpl(node), RattleItem, RattleGenericDeclaration {
    companion object {
        /** The struct that the library marks as `&[T]` with `#[lang = "ref_slice"]`. */
        const val SLICE_STRUCT_NAME = "RefSlice"
        const val SLICE_LANG_ITEM = "ref_slice"
    }

    override fun presentationIcon(): Icon = AllIcons.Nodes.ClassInitializer
    override fun kindLabel(): String = "impl"

    /** `ByX` of `impl Ord for Point as ByX`; an `impl` has no name otherwise. */
    override fun getNameIdentifier(): PsiElement? {
        var child = token(RattleTokenTypes.KW_AS)?.nextSibling
        while (child != null) {
            if (child.node.elementType == RattleTokenTypes.IDENTIFIER) return child
            child = child.nextSibling
        }
        return null
    }

    val isUnsafe: Boolean get() = hasToken(RattleTokenTypes.KW_UNSAFE)

    /** True for `impl !Trait for Type`. */
    val isNegative: Boolean get() = hasToken(RattleTokenTypes.BANG)

    /** True for `impl ?Trait for Type`. */
    val isMaybe: Boolean get() = hasToken(RattleTokenTypes.QUESTION)

    /** The path of the trait in `impl Trait for Type`, or null for `impl Type`. */
    val traitRef: RattlePath? get() = childOfType()

    /** The type whose items the `impl` holds. */
    val typeRef: RattleTypeRef? get() = childOfType()
    val itemList: RattleItemList? get() = childOfType()

    /** The functions, types, constants and ghost members of the `impl`. */
    val members: List<RattleItem> get() = itemList?.items ?: emptyList()

    /**
     * `Definition` for `impl Encode for types::Definition<T>`. An `impl` for `[T]`, `&[T]` or `[T; N]` goes by the
     * name of the struct that stands for slices, so that it is found with the other methods of slices.
     */
    val targetName: String? get() {
        var type = typeRef
        while (true) {
            type = when (type) {
                is RattleRefType -> type.typeRef
                is RattleParenType -> type.typeRef
                is RattlePathType -> return type.path?.referenceName
                is RattleSliceType, is RattleArrayType -> return SLICE_STRUCT_NAME
                else -> return null
            }
        }
    }

    val targetDisplayName: String get() {
        val trait = traitRef?.referenceName
        val target = targetName ?: typeRef?.text
        return when {
            trait != null && target != null -> "impl $trait for $target"
            target != null -> "impl $target"
            trait != null -> "impl $trait"
            else -> "impl"
        }
    }

    override fun getPresentation(): ItemPresentation = object : ItemPresentation {
        override fun getPresentableText(): String = targetDisplayName
        override fun getLocationString(): String? = containingFile?.name
        override fun getIcon(unused: Boolean): Icon = presentationIcon()
    }
}

/** `{ items }` of a `mod`, an `impl`, a `trait` or an `extern` block. */
class RattleItemList(node: ASTNode) : RattleElementImpl(node), RattleItemHolder

/** `mod name;` and `mod name { items }` */
class RattleModItem(node: ASTNode) : RattleNamedElementImpl(node), RattleItem {
    override val nameKeyword: IElementType get() = RattleTokenTypes.KW_MOD
    override fun presentationIcon(): Icon = AllIcons.Nodes.Package
    override fun kindLabel(): String = "module"

    /** The items of `mod name { ... }`, or null for `mod name;`, whose items are in a file of their own. */
    val itemList: RattleItemList? get() = childOfType()

    /** True for `mod name { ... }`. */
    val isInline: Boolean get() = itemList != null

    /** `x` of `#[path = "x"] mod name;` */
    val pathAttributeValue: String? get() = findAttribute("path")?.stringValue
}

/** `use a::b::{c, d as e, f::*};` */
class RattleUseItem(node: ASTNode) : RattleElementImpl(node), RattleItem {
    val useTree: RattleUseTree? get() = childOfType()
}

/** `type Name<T> = Type;`, and in a trait or an `impl` `type Name<'a>: Bound where T: 'a = Default where ...;` */
class RattleTypeAliasItem(node: ASTNode) : RattleNamedElementImpl(node), RattleItem, RattleGenericDeclaration {
    override val nameKeyword: IElementType get() = RattleTokenTypes.KW_TYPE
    override fun presentationIcon(): Icon = AllIcons.Nodes.Type
    override fun kindLabel(): String = "type"

    /** `Bound` of the associated type `type Name: Bound;` */
    val bounds: RattleTypeBoundList? get() = childOfType()

    /** What the alias stands for, or the default of an associated type; null for `type Name;`. */
    val typeRef: RattleTypeRef? get() = childOfType()

    /** A `where` clause can stand before the `=` and after the type. */
    val whereClauses: List<RattleWhereClause> get() = childrenOfType()
}

/** `const NAME: Type = value;`, `const _: Type = value;`, and `const NAME: Type;` in a trait */
class RattleConstItem(node: ASTNode) : RattleNamedElementImpl(node), RattleItem {
    override val nameKeyword: IElementType get() = RattleTokenTypes.KW_CONST
    override fun presentationIcon(): Icon = AllIcons.Nodes.Constant
    override fun kindLabel(): String = "const"

    val typeRef: RattleTypeRef? get() = childOfType()
    val expr: RattleExpr? get() = exprAfter(RattleTokenTypes.EQ)
}

/** `static mut NAME: Type = value;`, and `safe static NAME: Type;` in an `extern` block */
class RattleStaticItem(node: ASTNode) : RattleNamedElementImpl(node), RattleItem {
    override val nameKeyword: IElementType get() = RattleTokenTypes.KW_STATIC
    override fun presentationIcon(): Icon = AllIcons.Nodes.Field
    override fun kindLabel(): String = "static"

    val isMut: Boolean get() = hasToken(RattleTokenTypes.KW_MUT)
    val typeRef: RattleTypeRef? get() = childOfType()
    val expr: RattleExpr? get() = exprAfter(RattleTokenTypes.EQ)
}

/** A ghost member: `ghost name = { value };`, `ghost name: { type };`, `ghost name: { type } = { value };` */
class RattleGhostItem(node: ASTNode) : RattleNamedElementImpl(node), RattleItem {
    override val nameKeyword: IElementType get() = RattleTokenTypes.KW_GHOST
    override fun presentationIcon(): Icon = RattleIcons.ANTT_FILE
    override fun kindLabel(): String = "ghost"

    /** `{ type }` after the `:`. */
    val typeBody: RattleContractBody? get() = childrenOfType<RattleContractBody>().firstOrNull { isBefore(it, RattleTokenTypes.EQ) }

    /** `{ value }` after the `=`. */
    val valueBody: RattleContractBody? get() = childrenOfType<RattleContractBody>().firstOrNull { !isBefore(it, RattleTokenTypes.EQ) }

    private fun isBefore(body: PsiElement, type: IElementType): Boolean {
        val mark = token(type) ?: return true
        return body.startOffsetInParent < mark.startOffsetInParent
    }
}

/** `ghost { from Rattle.specs use Shape };`: the AnTT names that the contracts around it use. */
class RattleGhostUseItem(node: ASTNode) : RattleElementImpl(node), RattleItem {
    val contractBody: RattleContractBody? get() = childOfType()

    override fun getPresentation(): ItemPresentation = object : ItemPresentation {
        override fun getPresentableText(): String = "ghost { ... }"
        override fun getLocationString(): String? = containingFile?.name
        override fun getIcon(unused: Boolean): Icon = RattleIcons.ANTT_FILE
    }
}

/** `unsafe extern "C" { items }` */
class RattleExternBlock(node: ASTNode) : RattleElementImpl(node), RattleItem {
    val isUnsafe: Boolean get() = hasToken(RattleTokenTypes.KW_UNSAFE)
    val abiElement: PsiElement? get() = token(RattleTokenTypes.STRING)
    val abi: String? get() = abiElement?.text?.trim('"')
    val itemList: RattleItemList? get() = childOfType()

    /** The functions, statics and types that the block declares; they belong to the module around it. */
    val members: List<RattleItem> get() = itemList?.items ?: emptyList()
}

/** `extern crate name;` and `extern crate name as alias;` */
class RattleExternCrateItem(node: ASTNode) : RattleNamedElementImpl(node), RattleItem {
    override fun presentationIcon(): Icon = AllIcons.Nodes.Package
    override fun kindLabel(): String = "crate"

    /** `name` of `extern crate name as alias`: an identifier or `self`. */
    val crateNameElement: PsiElement? get() {
        var child = token(RattleTokenTypes.KW_CRATE)?.nextSibling
        while (child != null) {
            if (child.node.elementType in NAME_TOKENS) return child
            child = child.nextSibling
        }
        return null
    }
    val crateName: String? get() = crateNameElement?.text

    /** `alias` of `as alias`; null for `as _` and when there is no `as`. */
    val aliasElement: PsiElement? get() {
        var child = token(RattleTokenTypes.KW_AS)?.nextSibling
        while (child != null) {
            if (child.node.elementType == RattleTokenTypes.IDENTIFIER) return child
            child = child.nextSibling
        }
        return null
    }

    /** The name that the crate gets in this module: the alias, or else its own name. */
    override fun getNameIdentifier(): PsiElement? =
        if (hasToken(RattleTokenTypes.KW_AS)) aliasElement else crateNameElement?.takeIf { it.node.elementType == RattleTokenTypes.IDENTIFIER }
}
