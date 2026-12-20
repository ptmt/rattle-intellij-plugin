package com.anthropic.rattle.ide.rattle.resolve.defmap

/**
 * The three kinds of names that an import can bring: `Namespace` of `compiler/resolve/src/names/binding.rt`.
 * The compiler's fourth, `Rules`, is the textual scope of `macro_rules!`; it is kept apart, see [MacroRulesScope].
 */
enum class Namespace { TYPES, VALUES, MACROS }

/** A visibility as it is written: `syntax::Visibility` of the compiler. What it means is for the collector to say. */
data class TreeVisibility(val kind: Kind, val path: List<String> = emptyList()) {
    enum class Kind { PRIVATE, PUBLIC, CRATE, SUPER, SELF, IN }

    companion object {
        val PRIVATE = TreeVisibility(Kind.PRIVATE)
        val PUBLIC = TreeVisibility(Kind.PUBLIC)
        val CRATE = TreeVisibility(Kind.CRATE)
        val SUPER = TreeVisibility(Kind.SUPER)
        val SELF = TreeVisibility(Kind.SELF)
    }
}

/** A path of plain names: `a::b`, `::a::b`, `crate::a`, `super::super::a`, `self::a`, `$crate::a` in an expansion. */
data class TreePath(val segments: List<String>, val isAbsolute: Boolean = false) {
    override fun toString(): String = (if (isAbsolute) "::" else "") + segments.joinToString("::")
}

/** The attributes of an item that name resolution reads. */
data class TreeAttrs(
    /** What stands in the parentheses of each `#[cfg(..)]`, with one space between its tokens. */
    val cfgs: List<String> = emptyList(),
    /** Null without `#[macro_use]`; empty for `#[macro_use]`; the names of `#[macro_use(a, b)]`. */
    val macroUse: List<String>? = null,
    val isMacroExport: Boolean = false,
    /** `x` of `#[path = "x"]`. */
    val path: String? = null,
    /** `x` of `#[lang = "x"]`. */
    val lang: String? = null,
    /** The paths of every `#[derive(..)]`, in order. */
    val derives: List<TreePath> = emptyList(),
    /** `a` and `b` of `#[macro_derive(attributes(a, b))]`; null without the attribute. */
    val macroDeriveAttributes: List<String>? = null,
    val isTest: Boolean = false,
    /** `Rust` of the inner `#![dialect(Rust)]`. */
    val dialect: String? = null,
) {
    companion object {
        val NONE = TreeAttrs()
    }
}

/** How the fields of a struct or a variant are written. */
enum class FieldsShape { UNIT, TUPLE, BLOCK }

/**
 * One item of a file or of a macro expansion, as far as names go. Every node that the PSI has as a
 * [com.anthropic.rattle.ide.rattle.psi.RattleItem] has one, so that the position of an item in its list is the
 * position of its PSI among the items of its holder.
 */
sealed class TreeItem {
    abstract val attrs: TreeAttrs
    open val visibility: TreeVisibility get() = TreeVisibility.PRIVATE
    open val name: String? get() = null
}

/** `fn name`: a value of its module (`ItemKind::Function` of the compiler's syntax). */
data class TreeFunction(
    override val name: String?,
    override val visibility: TreeVisibility,
    override val attrs: TreeAttrs,
    /** Whether it has `requires`, `ensures` or another clause: `main` with one is never unconfined. */
    val hasClauses: Boolean,
) : TreeItem()

/** `const NAME`: a value; `const _` has no name. */
data class TreeConst(override val name: String?, override val visibility: TreeVisibility, override val attrs: TreeAttrs) : TreeItem()

/** `static NAME`: a value. */
data class TreeStatic(override val name: String?, override val visibility: TreeVisibility, override val attrs: TreeAttrs) : TreeItem()

/** `struct Name`: a type, and for a unit or a tuple struct a value too, its constructor. */
data class TreeStruct(
    override val name: String?,
    override val visibility: TreeVisibility,
    override val attrs: TreeAttrs,
    val shape: FieldsShape,
    /** The distinct visibilities of the fields of a tuple struct: its constructor is no more visible than they. */
    val fieldVisibilities: List<TreeVisibility>,
    /** The text of the item, kept only when it has a `#[derive(..)]`, for the derive to read. */
    val text: String?,
) : TreeItem()

/** A variant of an enum: a name of the enum, as a type always and as a value unless it has braces. */
data class TreeVariant(val name: String, val shape: FieldsShape, val cfgs: List<String>)

/** `enum Name`: a type, whose variants are its members. */
data class TreeEnum(
    override val name: String?,
    override val visibility: TreeVisibility,
    override val attrs: TreeAttrs,
    val variants: List<TreeVariant>,
    /** See [TreeStruct.text]. */
    val text: String?,
) : TreeItem()

/** `trait Name`: a type name; its members are read from the PSI, their names are kept to tell which trait may have a method. */
data class TreeTrait(
    override val name: String?,
    override val visibility: TreeVisibility,
    override val attrs: TreeAttrs,
    /** The names of its functions, types, constants and ghost members. */
    val memberNames: List<String>,
    /** Whether a macro call stands among its members, which may write more of them. */
    val hasMacroMembers: Boolean,
) : TreeItem()

/** `type Name = ..`: a type. */
data class TreeTypeAlias(override val name: String?, override val visibility: TreeVisibility, override val attrs: TreeAttrs) : TreeItem()

/** `impl Trait for Type as Name`. Only [name] is a name of the module; the rest is read from the PSI. */
data class TreeImpl(
    override val name: String?,
    override val visibility: TreeVisibility,
    override val attrs: TreeAttrs,
    val isNegative: Boolean,
) : TreeItem()

/** `mod name;` or `mod name { .. }`. */
data class TreeMod(
    override val name: String?,
    override val visibility: TreeVisibility,
    override val attrs: TreeAttrs,
    /** The items of `mod name { .. }`; null for `mod name;`. */
    val items: List<TreeItem>?,
    /** The inner attributes of `mod name { #![..] }`. */
    val innerAttrs: TreeAttrs,
) : TreeItem()

/** One name or one `*` of a `use`: `Import` of `compiler/resolve/src/names/imports.rt`. */
data class TreeImport(
    val path: TreePath,
    val isGlob: Boolean,
    /** The name after `as`, `_` for `as _`, or null. */
    val alias: String?,
    /** `a::{self}`: the path is `a`, and only the module or type is brought, not a value of that name. */
    val isSelf: Boolean,
) {
    /** The name that it binds; null for a glob and for `as _`. */
    val boundName: String? get() = when {
        isGlob -> null
        alias != null -> alias.takeIf { it != "_" }
        else -> path.segments.lastOrNull()
    }
}

/** `use ..;` with its names and globs, flattened. */
data class TreeUse(override val visibility: TreeVisibility, override val attrs: TreeAttrs, val imports: List<TreeImport>) : TreeItem()

/** `extern crate name as alias;` */
data class TreeExternCrate(
    /** The crate, or `self`. */
    val crateName: String?,
    /** The name after `as`, `_` for `as _`, or null. */
    val alias: String?,
    override val visibility: TreeVisibility,
    override val attrs: TreeAttrs,
) : TreeItem() {
    override val name: String? get() = alias ?: crateName
}

/** `extern "C" { .. }`: its items are names of the module around it. */
data class TreeExternBlock(override val attrs: TreeAttrs, val items: List<TreeItem>) : TreeItem()

/** `macro_rules! name { .. }` */
data class TreeMacroDef(
    override val name: String?,
    override val attrs: TreeAttrs,
    /** The rules with their brackets. */
    val rulesText: String,
) : TreeItem()

/** `path!(..)` where an item stands. */
data class TreeMacroCall(
    val path: TreePath,
    override val attrs: TreeAttrs,
    /** What stands between the brackets. */
    val argumentsText: String,
    /** `(`, `[` or `{`. */
    val delimiter: Char,
) : TreeItem()

/** An item that declares no name of a module: `ghost { .. };`, a ghost member, `prove! { }`, a call with no arguments. */
data class TreeOther(override val attrs: TreeAttrs) : TreeItem()

/**
 * What a file or a macro expansion declares, with no PSI and no syntax tree behind it: the collector's input
 * (`Collector::collect` of `compiler/resolve/src/collect.rt` reads the same from the compiler's syntax).
 *
 * Two trees are equal when name resolution sees no difference between their texts; [structureHash] also tells
 * a change of a signature, a field or a member, and only a change inside the body of a function leaves it alone.
 */
class RattleItemTree(
    val items: List<TreeItem>,
    /** The inner attributes `#![..]` at the top. */
    val innerAttrs: TreeAttrs,
    /** A hash of the text outside the bodies of functions. */
    val structureHash: Long,
    /** Where the arguments of each macro call among the items start in the text, in the order of the text. */
    private val callOffsets: IntArray = IntArray(0),
    /** How many syntax errors the parser found in the text. */
    val syntaxErrors: Int = 0,
) {
    private val callNumbers: java.util.IdentityHashMap<TreeMacroCall, Int> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val numbers = java.util.IdentityHashMap<TreeMacroCall, Int>()
        fun number(list: List<TreeItem>) {
            for (item in list) {
                when (item) {
                    is TreeMacroCall -> numbers[item] = numbers.size
                    is TreeMod -> item.items?.let(::number)
                    is TreeExternBlock -> number(item.items)
                    else -> {}
                }
            }
        }
        number(items)
        numbers
    }

    /**
     * Where the arguments of [call], one of the calls of this tree, start in the text that the tree was read from,
     * or -1. It is of use only for the text of an expansion, which never changes; the text of a file does.
     */
    fun argumentsOffset(call: TreeMacroCall): Int = callNumbers[call]?.let { callOffsets.getOrNull(it) } ?: -1

    override fun equals(other: Any?): Boolean =
        other === this || (other is RattleItemTree && other.innerAttrs == innerAttrs && other.items == items)

    /** This tree with the lists of [other], which is equal to it: a later comparison of the two is then quick. */
    internal fun withItemsOf(other: RattleItemTree): RattleItemTree =
        RattleItemTree(other.items, other.innerAttrs, structureHash, callOffsets, syntaxErrors)

    override fun hashCode(): Int = items.hashCode() * 31 + innerAttrs.hashCode()

    /** The item at an index path: `[2, 0]` is the first item in the braces of the third item. */
    fun itemAt(path: IntArray): TreeItem? {
        var list: List<TreeItem> = items
        var item: TreeItem? = null
        for (index in path) {
            item = list.getOrNull(index) ?: return null
            list = when (item) {
                is TreeMod -> item.items ?: emptyList()
                is TreeExternBlock -> item.items
                else -> emptyList()
            }
        }
        return item
    }

    companion object {
        val EMPTY = RattleItemTree(emptyList(), TreeAttrs.NONE, 0)
    }
}
