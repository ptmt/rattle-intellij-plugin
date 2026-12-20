package com.anthropic.rattle.ide.rattle.resolve.defmap

import com.anthropic.rattle.ide.rattle.lexer.RattleLexer
import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes as T
import com.anthropic.rattle.ide.rattle.parser.RattleParserDefinition
import com.anthropic.rattle.ide.rattle.parser.RattleParsing
import com.anthropic.rattle.ide.rattle.parser.items
import com.anthropic.rattle.ide.rattle.psi.RattleElementTypes as E
import com.anthropic.rattle.ide.rattle.psi.unescapedName
import com.intellij.lang.LighterASTNode
import com.intellij.lang.PsiBuilderFactory
import com.intellij.openapi.util.Ref
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import com.intellij.util.diff.FlyweightCapableTreeStructure

/**
 * Reads a [RattleItemTree] from a text. The text is parsed with the parser of the plugin, and only the light
 * tree of the builder is walked: no PSI and no AST is made, and nothing of the parse is kept.
 */
object RattleItemTreeBuilder {
    fun build(text: CharSequence): RattleItemTree {
        val builder = PsiBuilderFactory.getInstance().createBuilder(RattleParserDefinition(), RattleLexer(), text)
        val root = builder.mark()
        val parsing = RattleParsing(builder)
        parsing.items(null)
        root.done(E.FILE)
        return Reader(text, builder.lightTree, parsing.errorCount).read()
    }

    private class Token(val type: IElementType, val text: String)

    private class Reader(private val text: CharSequence, private val tree: FlyweightCapableTreeStructure<LighterASTNode>, private val errors: Int) {
        /** The bodies of the functions, in order: they are no part of the structure of the file. */
        private val bodies = ArrayList<LighterASTNode>()

        /** Where the arguments of each macro call among the items start, in the order of the text. */
        private val callOffsets = ArrayList<Int>()

        fun read(): RattleItemTree {
            val root = tree.root
            val children = children(root)
            val items = items(children)
            val inner = attrs(children.filter { it.tokenType === E.ATTRIBUTE && isInner(it) })
            return RattleItemTree(items, inner, structureHash(), callOffsets.toIntArray(), errors)
        }

        // ---- the light tree ---------------------------------------------------------------------------------------

        private fun children(node: LighterASTNode): List<LighterASTNode> {
            val ref = Ref<Array<LighterASTNode>>()
            val count = tree.getChildren(node, ref)
            if (count == 0) return emptyList()
            val array = ref.get()
            val list = ArrayList<LighterASTNode>(count)
            for (index in 0 until count) {
                val child = array[index]
                val type = child.tokenType
                if (type !== TokenType.WHITE_SPACE && !T.COMMENTS.contains(type)) list += child
            }
            // the nodes are kept past this call, so they are not given back to the builder's pool
            return list
        }

        private fun text(node: LighterASTNode): String = text.subSequence(node.startOffset, node.endOffset).toString()

        private fun child(children: List<LighterASTNode>, type: IElementType): LighterASTNode? = children.firstOrNull { it.tokenType === type }

        /** The first identifier among [children] after the token [after], or the first one when it is null. */
        private fun nameAfter(children: List<LighterASTNode>, after: IElementType?): String? {
            var seen = after == null
            for (node in children) {
                val type = node.tokenType
                if (!seen) {
                    seen = type === after
                } else if (type === T.IDENTIFIER) {
                    return unescapedName(text(node))
                } else if (type !== T.KW_MUT) {
                    return null
                }
            }
            return null
        }

        // ---- items ------------------------------------------------------------------------------------------------

        private fun items(holderChildren: List<LighterASTNode>): List<TreeItem> {
            val items = ArrayList<TreeItem>()
            for (node in holderChildren) if (E.ITEMS.contains(node.tokenType)) items += item(node)
            return items
        }

        private fun item(node: LighterASTNode): TreeItem {
            val children = children(node)
            val attrs = attrs(children.filter { it.tokenType === E.ATTRIBUTE })
            val visibility = child(children, E.VISIBILITY)?.let(::visibility) ?: TreeVisibility.PRIVATE
            return when (node.tokenType) {
                E.FN_ITEM -> {
                    child(children, E.BLOCK)?.let { bodies += it }
                    TreeFunction(nameAfter(children, T.KW_FN), visibility, attrs, children.any { it.tokenType === E.CONTRACT_CLAUSE })
                }
                E.CONST_ITEM -> TreeConst(nameAfter(children, T.KW_CONST), visibility, attrs)
                E.STATIC_ITEM -> TreeStatic(nameAfter(children, T.KW_STATIC), visibility, attrs)
                E.STRUCT_ITEM -> {
                    val tuple = child(children, E.TUPLE_FIELDS)
                    val shape = when {
                        tuple != null -> FieldsShape.TUPLE
                        child(children, E.BLOCK_FIELDS) != null -> FieldsShape.BLOCK
                        else -> FieldsShape.UNIT
                    }
                    val fieldVisibilities = tuple?.let { fields ->
                        children(fields).filter { it.tokenType === E.TUPLE_FIELD }
                            .map { field -> child(children(field), E.VISIBILITY)?.let(::visibility) ?: TreeVisibility.PRIVATE }
                            .distinct()
                    } ?: emptyList()
                    TreeStruct(nameAfter(children, T.KW_STRUCT), visibility, attrs, shape, fieldVisibilities, derivedText(node, attrs))
                }
                E.ENUM_ITEM -> {
                    val variants = child(children, E.ENUM_BODY)?.let { body ->
                        children(body).filter { it.tokenType === E.ENUM_VARIANT }.mapNotNull(::variant)
                    } ?: emptyList()
                    TreeEnum(nameAfter(children, T.KW_ENUM), visibility, attrs, variants, derivedText(node, attrs))
                }
                E.TRAIT_ITEM -> {
                    val members = child(children, E.ITEM_LIST)?.let(::children) ?: emptyList()
                    val names = ArrayList<String>()
                    var hasMacros = false
                    for (member in members) {
                        val keyword = when (member.tokenType) {
                            E.FN_ITEM -> T.KW_FN
                            E.TYPE_ALIAS_ITEM -> T.KW_TYPE
                            E.CONST_ITEM -> T.KW_CONST
                            E.GHOST_ITEM -> T.KW_GHOST
                            E.MACRO_ITEM -> {
                                hasMacros = true
                                continue
                            }
                            else -> continue
                        }
                        val memberChildren = children(member)
                        if (keyword === T.KW_FN) child(memberChildren, E.BLOCK)?.let { bodies += it }
                        nameAfter(memberChildren, keyword)?.let { names += it }
                    }
                    TreeTrait(nameAfter(children, T.KW_TRAIT), visibility, attrs, names, hasMacros)
                }
                E.TYPE_ALIAS_ITEM -> TreeTypeAlias(nameAfter(children, T.KW_TYPE), visibility, attrs)
                E.IMPL_ITEM -> {
                    child(children, E.ITEM_LIST)?.let { list ->
                        for (member in children(list)) {
                            if (member.tokenType === E.FN_ITEM) child(children(member), E.BLOCK)?.let { bodies += it }
                        }
                    }
                    TreeImpl(nameAfter(children, T.KW_AS), visibility, attrs, child(children, T.BANG) != null)
                }
                E.MOD_ITEM -> {
                    val list = child(children, E.ITEM_LIST)
                    if (list == null) {
                        TreeMod(nameAfter(children, T.KW_MOD), visibility, attrs, null, TreeAttrs.NONE)
                    } else {
                        val inside = children(list)
                        val inner = attrs(inside.filter { it.tokenType === E.ATTRIBUTE && isInner(it) })
                        TreeMod(nameAfter(children, T.KW_MOD), visibility, attrs, items(inside), inner)
                    }
                }
                E.USE_ITEM -> {
                    val imports = ArrayList<TreeImport>()
                    child(children, E.USE_TREE)?.let { useTree(it, emptyList(), false, imports) }
                    TreeUse(visibility, attrs, imports)
                }
                E.EXTERN_CRATE_ITEM -> externCrate(children, visibility, attrs)
                E.EXTERN_BLOCK -> TreeExternBlock(attrs, child(children, E.ITEM_LIST)?.let { items(children(it)) } ?: emptyList())
                E.MACRO_DEF -> {
                    val rules = child(children, E.TOKEN_TREE)
                    // `macro_rules ! name { .. }`: the name is the identifier after the `!`
                    TreeMacroDef(nameAfter(children, T.BANG), attrs, rules?.let(::text) ?: "{}")
                }
                E.MACRO_ITEM -> macroCall(children, attrs)
                else -> TreeOther(attrs)
            }
        }

        private fun derivedText(node: LighterASTNode, attrs: TreeAttrs): String? = if (attrs.derives.isEmpty()) null else text(node)

        private fun variant(node: LighterASTNode): TreeVariant? {
            val children = children(node)
            val name = child(children, T.IDENTIFIER)?.let { unescapedName(text(it)) } ?: return null
            val shape = when {
                child(children, E.TUPLE_FIELDS) != null -> FieldsShape.TUPLE
                child(children, E.BLOCK_FIELDS) != null -> FieldsShape.BLOCK
                else -> FieldsShape.UNIT
            }
            return TreeVariant(name, shape, attrs(children.filter { it.tokenType === E.ATTRIBUTE }).cfgs)
        }

        private fun externCrate(children: List<LighterASTNode>, visibility: TreeVisibility, attrs: TreeAttrs): TreeExternCrate {
            var crateName: String? = null
            var alias: String? = null
            var afterCrate = false
            var afterAs = false
            for (node in children) {
                val type = node.tokenType
                when {
                    type === T.KW_CRATE && !afterCrate -> afterCrate = true
                    type === T.KW_AS -> afterAs = true
                    afterAs && (type === T.IDENTIFIER || type === T.KW_UNDERSCORE) -> alias = unescapedName(text(node))
                    afterCrate && !afterAs && crateName == null && (type === T.IDENTIFIER || type === T.KW_SELF) -> crateName = unescapedName(text(node))
                }
            }
            return TreeExternCrate(crateName, alias, visibility, attrs)
        }

        private fun macroCall(children: List<LighterASTNode>, attrs: TreeAttrs): TreeItem {
            val call = child(children, E.MACRO_CALL) ?: return TreeOther(attrs)
            val parts = children(call)
            val path = child(parts, E.PATH)?.let(::path) ?: return TreeOther(attrs)
            val arguments = child(parts, E.TOKEN_TREE) ?: return TreeOther(attrs)
            val written = text(arguments)
            if (written.isEmpty()) return TreeOther(attrs)
            val isClosed = written.length >= 2 && written.last() == closerOf(written[0])
            val content = if (isClosed) written.substring(1, written.length - 1) else written.substring(1)
            callOffsets += arguments.startOffset + 1
            return TreeMacroCall(path, attrs, content, written[0])
        }

        private fun closerOf(open: Char): Char = when (open) {
            '(' -> ')'
            '[' -> ']'
            else -> '}'
        }

        // ---- paths, visibilities, imports -------------------------------------------------------------------------

        /** The names of a path; null when it has a `<T as Trait>` before it or no name. */
        private fun path(node: LighterASTNode): TreePath? {
            val segments = ArrayList<String>(3)
            var isAbsolute = false
            var current = node
            while (true) {
                val children = children(current)
                if (children.isEmpty() || child(children, E.TYPE_QUALIFIER) != null) return null
                var name: String? = null
                var qualifier: LighterASTNode? = null
                for (part in children) {
                    val type = part.tokenType
                    if (type === E.PATH) qualifier = part else if (NAMES.contains(type)) name = unescapedName(text(part))
                }
                if (name == null) return null
                segments += name
                if (qualifier == null) {
                    isAbsolute = children[0].tokenType === T.COLON_COLON
                    break
                }
                current = qualifier
            }
            segments.reverse()
            return TreePath(segments, isAbsolute)
        }

        private fun visibility(node: LighterASTNode): TreeVisibility {
            val children = children(node)
            val path = child(children, E.PATH)?.let(::path) ?: return TreeVisibility.PUBLIC
            if (child(children, T.KW_IN) == null && path.segments.size == 1) {
                when (path.segments[0]) {
                    "crate" -> return TreeVisibility.CRATE
                    "super" -> return TreeVisibility.SUPER
                    "self" -> return TreeVisibility.SELF
                }
            }
            return TreeVisibility(TreeVisibility.Kind.IN, path.segments)
        }

        /** Flattens `a::{b, c::*}` to its names and globs, as `Collector::collect_import` does. */
        private fun useTree(node: LighterASTNode, prefix: List<String>, prefixIsAbsolute: Boolean, out: MutableList<TreeImport>) {
            val children = children(node)
            val own = child(children, E.PATH)?.let(::path)
            val segments = if (own == null) prefix else prefix + own.segments
            // `::{a, b}` and `::*` start at the crates, as `::a` does
            val isAbsolute = if (prefix.isEmpty()) {
                own?.isAbsolute ?: (children.firstOrNull()?.tokenType === T.COLON_COLON)
            } else {
                prefixIsAbsolute
            }
            val group = child(children, E.USE_GROUP)
            when {
                group != null -> for (inner in children(group)) {
                    if (inner.tokenType === E.USE_TREE) useTree(inner, segments, isAbsolute, out)
                }
                child(children, T.STAR) != null -> if (segments.isNotEmpty()) out += TreeImport(TreePath(segments, isAbsolute), true, null, false)
                own != null -> {
                    val alias = child(children, E.USE_ALIAS)?.let { aliasNode ->
                        val parts = children(aliasNode)
                        child(parts, T.IDENTIFIER)?.let { unescapedName(text(it)) } ?: "_"
                    }
                    // `a::{self}` brings `a`
                    val isSelf = prefix.isNotEmpty() && own.segments.size == 1 && own.segments[0] == "self"
                    val path = if (isSelf) TreePath(prefix, isAbsolute) else TreePath(segments, isAbsolute)
                    out += TreeImport(path, false, alias, isSelf)
                }
            }
        }

        // ---- attributes -------------------------------------------------------------------------------------------

        private fun isInner(attribute: LighterASTNode): Boolean = child(children(attribute), T.BANG) != null

        private fun attrs(attributes: List<LighterASTNode>): TreeAttrs {
            if (attributes.isEmpty()) return TreeAttrs.NONE
            var cfgs: MutableList<String>? = null
            var macroUse: List<String>? = null
            var isMacroExport = false
            var path: String? = null
            var lang: String? = null
            var derives: MutableList<TreePath>? = null
            var macroDerive: List<String>? = null
            var isTest = false
            var dialect: String? = null
            var any = false
            for (attribute in attributes) {
                val children = children(attribute)
                val name = child(children, E.PATH)?.let(::path)?.takeIf { it.segments.size == 1 && !it.isAbsolute }?.segments?.get(0) ?: continue
                val arguments = child(children, E.TOKEN_TREE)
                when (name) {
                    "cfg" -> if (arguments != null) {
                        val tokens = tokens(arguments)
                        (cfgs ?: ArrayList<String>(1).also { cfgs = it }) += tokens.joinToString(" ") { it.text }
                    }
                    "macro_use" -> macroUse = arguments?.let { tree -> tokens(tree).filter { it.type === T.IDENTIFIER }.map { it.text } } ?: emptyList()
                    "macro_export" -> isMacroExport = true
                    "path" -> path = stringValue(children)
                    "lang" -> lang = stringValue(children)
                    "derive" -> if (arguments != null) (derives ?: ArrayList<TreePath>(2).also { derives = it }) += paths(tokens(arguments))
                    "macro_derive" -> macroDerive = arguments?.let(::helperAttributes) ?: emptyList()
                    "test" -> isTest = true
                    "dialect" -> dialect = arguments?.let { tree -> tokens(tree).singleOrNull()?.text }
                    else -> continue
                }
                any = true
            }
            if (!any) return TreeAttrs.NONE
            return TreeAttrs(cfgs ?: emptyList(), macroUse, isMacroExport, path, lang, derives ?: emptyList(), macroDerive, isTest, dialect)
        }

        /** `x` of `= "x"`: a plain string with no escapes, as the compiler takes a `#[path]`. */
        private fun stringValue(attributeChildren: List<LighterASTNode>): String? {
            val literal = child(attributeChildren, E.LIT_EXPR) ?: return null
            val token = children(literal).singleOrNull()?.takeIf { it.tokenType === T.STRING } ?: return null
            val written = text(token)
            if (written.length < 2 || written[0] != '"' || written.last() != '"') return null
            return written.substring(1, written.length - 1)
        }

        /** The tokens of a group and of the groups in it, in order, without its own brackets. */
        private fun tokens(tree: LighterASTNode): List<Token> {
            val result = ArrayList<Token>()
            val children = children(tree)
            val last = children.size - (if (isClosed(children)) 1 else 0)
            for (index in 1 until last) addTokens(children[index], result)
            return result
        }

        private fun isClosed(treeChildren: List<LighterASTNode>): Boolean {
            if (treeChildren.size < 2) return false
            val open = treeChildren[0].tokenType ?: return false
            return treeChildren.last().tokenType === RattleParsing.closerOf(open)
        }

        private fun addTokens(node: LighterASTNode, result: MutableList<Token>) {
            if (node.tokenType === E.TOKEN_TREE) {
                for (inner in children(node)) addTokens(inner, result)
            } else {
                result += Token(node.tokenType, text(node))
            }
        }

        /** The arguments that are plain paths: `A` and `b::C` of `A, b::C`. */
        private fun paths(tokens: List<Token>): List<TreePath> {
            val result = ArrayList<TreePath>()
            val segments = ArrayList<String>()
            var isPath = true
            var isAbsolute = false
            var isFirst = true
            fun flush() {
                if (isPath && segments.isNotEmpty()) result += TreePath(segments.toList(), isAbsolute)
                segments.clear()
                isPath = true
                isAbsolute = false
                isFirst = true
            }
            for (token in tokens) {
                when {
                    token.type === T.COMMA -> {
                        flush()
                        continue
                    }
                    NAMES.contains(token.type) -> segments += unescapedName(token.text)
                    token.type === T.COLON_COLON -> if (isFirst) isAbsolute = true
                    else -> isPath = false
                }
                isFirst = false
            }
            flush()
            return result
        }

        /** `a` and `b` of `(attributes(a, b))`. */
        private fun helperAttributes(arguments: LighterASTNode): List<String> {
            val children = children(arguments)
            for ((index, node) in children.withIndex()) {
                if (node.tokenType === T.IDENTIFIER && text(node) == "attributes") {
                    val names = children.getOrNull(index + 1)?.takeIf { it.tokenType === E.TOKEN_TREE } ?: return emptyList()
                    return tokens(names).filter { it.type === T.IDENTIFIER }.map { it.text }
                }
            }
            return emptyList()
        }

        // ---- the hash of the structure ----------------------------------------------------------------------------

        /** FNV-1a over the text without the bodies of the functions. */
        private fun structureHash(): Long {
            var hash = -0x340d631b7bdddcdbL
            var position = 0
            bodies.sortBy { it.startOffset }
            for (body in bodies) {
                val start = body.startOffset
                if (start < position) continue
                hash = hash(hash, position, start)
                // the braces stay, so that a body that comes or goes is a change
                hash = (hash xor 0x7b) * 0x100000001b3L
                position = body.endOffset
            }
            return hash(hash, position, text.length)
        }

        private fun hash(seed: Long, from: Int, to: Int): Long {
            var hash = seed
            for (index in from until to) hash = (hash xor text[index].code.toLong()) * 0x100000001b3L
            return hash
        }
    }

    private val NAMES = com.intellij.psi.tree.TokenSet.create(T.IDENTIFIER, T.KW_SELF, T.KW_SELF_TYPE, T.KW_SUPER, T.KW_CRATE)
}
