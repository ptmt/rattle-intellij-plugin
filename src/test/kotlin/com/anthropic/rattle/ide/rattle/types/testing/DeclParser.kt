package com.anthropic.rattle.ide.rattle.types.testing

import com.anthropic.rattle.ide.rattle.types.Access

/**
 * A parser for the declarations that tests of the type system are written in: the headers of structs, enums,
 * traits, impls, functions, constants and aliases in Rattle's syntax, with no bodies. It is test-only, and
 * the PSI replaces it. Lifetimes, `for<..>`, `level` parameters, visibility and contracts are skipped.
 */
internal sealed class TypeAst {
    /** `A::B<X>`, `<T as Trait>::Name`, `T::Name`. */
    data class Path(val qself: TypeAst?, val qtrait: Path?, val segments: List<Segment>) : TypeAst()
    data class Ref(val access: Access, val isSharedPin: Boolean, val inner: TypeAst) : TypeAst()
    data class Ptr(val isMutable: Boolean, val inner: TypeAst) : TypeAst()
    data class Tuple(val elements: List<TypeAst>) : TypeAst()
    data class Array(val element: TypeAst, val len: TypeAst) : TypeAst()
    data class Slice(val element: TypeAst) : TypeAst()
    data class Fn(val params: List<TypeAst>, val ret: TypeAst?, val isUnsafe: Boolean) : TypeAst()
    data class Dyn(val bounds: List<Path>) : TypeAst()
    data class Impl(val bounds: List<Path>) : TypeAst()

    /** `|A, B| -> R`, which a test writes for the type of a closure. */
    data class Closure(val params: List<TypeAst>, val ret: TypeAst?) : TypeAst()
    data class Number(val value: Long) : TypeAst()

    /** `_`, or `?name` for a variable that a test names. */
    data class Infer(val name: String?) : TypeAst()
    data object Never : TypeAst()
}

internal class Segment(
    val name: String,
    val args: List<TypeAst> = emptyList(),
    val bindings: List<Binding> = emptyList(),
    /** `Fn(A, B) -> R` */
    val fnParams: List<TypeAst>? = null,
    val fnRet: TypeAst? = null,
)

internal class Binding(val name: String, val args: List<TypeAst>, val ty: TypeAst)

internal class ParamAst(val name: String, val isConst: Boolean, val bounds: List<TypeAst.Path>, val default: TypeAst?)
internal class WhereAst(val subject: TypeAst, val bounds: List<TypeAst.Path>)
internal class GenericsAst(val params: List<ParamAst>, val wheres: MutableList<WhereAst> = ArrayList())

internal class Attrs(val lang: String? = null, val forms: Map<String, String> = emptyMap(), val flags: Set<String> = emptySet())

internal sealed class ItemAst {
    abstract val attrs: Attrs
}

internal class FieldAst(val name: String, val ty: TypeAst)
internal class VariantAst(val name: String, val shape: String, val fields: List<FieldAst>)
internal class StructAst(override val attrs: Attrs, val name: String, val generics: GenericsAst, val variant: VariantAst) : ItemAst()
internal class EnumAst(override val attrs: Attrs, val name: String, val generics: GenericsAst, val variants: List<VariantAst>) : ItemAst()

internal class SelfParam(val access: Access?, val ty: TypeAst?)
internal class FnAst(
    override val attrs: Attrs,
    val name: String,
    val generics: GenericsAst,
    val self: SelfParam?,
    val params: List<TypeAst>,
    val ret: TypeAst?,
    val isAsync: Boolean,
    val isUnsafe: Boolean,
    val isConst: Boolean,
) : ItemAst()

internal class AssocTypeAst(val name: String, val generics: GenericsAst, val bounds: List<TypeAst.Path>, val value: TypeAst?)
internal class ConstAst(override val attrs: Attrs, val name: String, val ty: TypeAst, val isStatic: Boolean) : ItemAst()
/** `type Name<G>: Bounds = Value;`: a free alias, a trait's associated type or an impl's value for one. */
internal class AliasAst(
    override val attrs: Attrs,
    val name: String,
    val generics: GenericsAst,
    val bounds: List<TypeAst.Path>,
    val ty: TypeAst?,
) : ItemAst()

internal class TraitAst(
    override val attrs: Attrs,
    val name: String,
    val generics: GenericsAst,
    val supers: List<TypeAst.Path>,
    val types: List<AssocTypeAst>,
    val fns: List<FnAst>,
    val consts: List<ConstAst>,
    val isUnsafe: Boolean,
) : ItemAst()

internal class ImplAst(
    override val attrs: Attrs,
    val generics: GenericsAst,
    val trait: TypeAst.Path?,
    val isNegative: Boolean,
    val selfTy: TypeAst,
    val implName: String?,
    val types: List<AssocTypeAst>,
    val fns: List<FnAst>,
    val consts: List<ConstAst>,
) : ItemAst()

internal class DeclParser(private val text: String) {
    private val tokens = ArrayList<String>()
    private var pos = 0

    init {
        tokenize()
    }

    private fun tokenize() {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c.isWhitespace() -> i++
                text.startsWith("//", i) -> i = text.indexOf('\n', i).let { if (it < 0) text.length else it }
                c.isLetter() || c == '_' -> {
                    val start = i
                    while (i < text.length && (text[i].isLetterOrDigit() || text[i] == '_')) i++
                    tokens.add(text.substring(start, i))
                }
                c.isDigit() -> {
                    val start = i
                    while (i < text.length && (text[i].isLetterOrDigit() || text[i] == '_')) i++
                    tokens.add(text.substring(start, i))
                }
                c == '\'' -> {
                    // A lifetime. Char literals don't occur in headers.
                    val start = i++
                    while (i < text.length && (text[i].isLetterOrDigit() || text[i] == '_')) i++
                    tokens.add(text.substring(start, i))
                }
                c == '"' -> {
                    val end = text.indexOf('"', i + 1)
                    tokens.add(text.substring(i, end + 1))
                    i = end + 1
                }
                text.startsWith("::", i) || text.startsWith("->", i) || text.startsWith("=>", i) || text.startsWith("..", i) -> {
                    tokens.add(text.substring(i, i + 2))
                    i += 2
                }
                else -> {
                    tokens.add(c.toString())
                    i++
                }
            }
        }
    }

    private fun peek(offset: Int = 0): String = tokens.getOrElse(pos + offset) { "<eof>" }
    private fun at(token: String): Boolean = peek() == token
    private fun next(): String = tokens.getOrElse(pos++) { "<eof>" }
    private fun eat(token: String): Boolean = if (at(token)) { pos++; true } else false
    private fun expect(token: String) {
        if (!eat(token)) fail("expected `$token`")
    }

    private fun fail(message: String): Nothing {
        val around = tokens.subList(maxOf(0, pos - 8), minOf(tokens.size, pos + 4)).joinToString(" ")
        throw IllegalArgumentException("$message, found `${peek()}` near: $around")
    }

    private fun isLifetime(token: String): Boolean = token.length > 1 && token[0] == '\''
    private fun isIdent(token: String): Boolean = token[0].isLetter() || token[0] == '_'

    fun atEnd(): Boolean = pos >= tokens.size

    // ---- items --------------------------------------------------------------------------------------------

    fun items(): List<ItemAst> {
        val result = ArrayList<ItemAst>()
        while (!atEnd()) item()?.let(result::add)
        return result
    }

    private fun attrs(): Attrs {
        var lang: String? = null
        val forms = HashMap<String, String>()
        val flags = HashSet<String>()
        while (at("#")) {
            next()
            eat("!")
            expect("[")
            val name = next()
            when {
                eat("=") -> next().trim('"').let { if (name == "lang") lang = it }
                eat("(") -> {
                    val arg = StringBuilder()
                    var depth = 1
                    while (depth > 0) {
                        val token = next()
                        if (token == "(") depth++
                        if (token == ")") depth--
                        if (depth > 0) arg.append(token)
                    }
                    if (name.endsWith("_form")) forms[name.removeSuffix("_form")] = arg.toString().substringAfterLast("::")
                }
                else -> flags.add(name)
            }
            expect("]")
        }
        return Attrs(lang, forms, flags)
    }

    private fun visibility() {
        if (eat("pub") && at("(")) skipGroup()
    }

    /** Skips a bracketed group that starts here. */
    private fun skipGroup() {
        var depth = 0
        do {
            when (next()) {
                "(", "[", "{" -> depth++
                ")", "]", "}" -> depth--
                "<eof>" -> return
            }
        } while (depth > 0)
    }

    /** Skips to the `;` that ends the item, or over its `{ .. }` body. */
    private fun skipBodyOrSemicolon() {
        while (!atEnd()) {
            when (peek()) {
                ";" -> { next(); return }
                "{" -> { skipGroup(); return }
                "(", "[" -> skipGroup()
                else -> next()
            }
        }
    }

    private fun item(): ItemAst? {
        val attrs = attrs()
        visibility()
        var isUnsafe = false
        var isAsync = false
        var isConst = false
        while (true) {
            when {
                at("unsafe") -> { next(); isUnsafe = true }
                at("async") -> { next(); isAsync = true }
                at("final") || at("safe") || at("extern") -> next()
                at("const") && peek(1).let { it == "fn" || it == "unsafe" || it == "async" } -> { next(); isConst = true }
                else -> break
            }
        }
        return when (val keyword = next()) {
            "struct" -> struct(attrs)
            "enum" -> enum(attrs)
            "trait" -> trait(attrs, isUnsafe)
            "impl" -> impl(attrs)
            "fn" -> fn(attrs, isAsync, isUnsafe, isConst)
            "const", "static" -> const(attrs, keyword == "static")
            "type" -> {
                val name = next()
                val generics = generics()
                val bounds = if (eat(":")) bounds() else emptyList()
                whereClause(generics)
                val ty = if (eat("=")) type() else null
                whereClause(generics)
                expect(";")
                AliasAst(attrs, name, generics, bounds, ty)
            }
            "use", "ghost" -> { skipBodyOrSemicolon(); null }
            else -> fail("expected an item")
        }
    }

    private fun struct(attrs: Attrs): StructAst {
        val name = next()
        val generics = generics()
        whereClause(generics)
        val variant = variantBody(name)
        whereClause(generics)
        eat(";")
        return StructAst(attrs, name, generics, variant)
    }

    private fun variantBody(name: String): VariantAst = when {
        at("(") -> {
            next()
            val fields = ArrayList<FieldAst>()
            while (!eat(")")) {
                attrs()
                visibility()
                eat("pin")
                fields.add(FieldAst(fields.size.toString(), type()))
                eat(",")
            }
            VariantAst(name, "tuple", fields)
        }
        at("{") -> {
            next()
            val fields = ArrayList<FieldAst>()
            while (!eat("}")) {
                attrs()
                visibility()
                eat("pin")
                val field = next()
                expect(":")
                fields.add(FieldAst(field, type()))
                eat(",")
            }
            VariantAst(name, "named", fields)
        }
        else -> VariantAst(name, "unit", emptyList())
    }

    private fun enum(attrs: Attrs): EnumAst {
        val name = next()
        val generics = generics()
        whereClause(generics)
        expect("{")
        val variants = ArrayList<VariantAst>()
        while (!eat("}")) {
            attrs()
            variants.add(variantBody(next()))
            eat(",")
        }
        return EnumAst(attrs, name, generics, variants)
    }

    private fun const(attrs: Attrs, isStatic: Boolean): ConstAst {
        eat("mut")
        val name = next()
        expect(":")
        val ty = type()
        skipBodyOrSemicolon()
        return ConstAst(attrs, name, ty, isStatic)
    }

    private fun trait(attrs: Attrs, isUnsafe: Boolean): TraitAst {
        val name = next()
        val generics = generics()
        val supers = if (eat(":")) bounds() else emptyList()
        whereClause(generics)
        expect("{")
        val types = ArrayList<AssocTypeAst>()
        val fns = ArrayList<FnAst>()
        val consts = ArrayList<ConstAst>()
        members(types, fns, consts)
        return TraitAst(attrs, name, generics, supers, types, fns, consts, isUnsafe)
    }

    private fun members(types: MutableList<AssocTypeAst>, fns: MutableList<FnAst>, consts: MutableList<ConstAst>) {
        while (!eat("}")) {
            when (val member = item()) {
                is FnAst -> fns.add(member)
                is ConstAst -> consts.add(member)
                is AliasAst -> types.add(AssocTypeAst(member.name, member.generics, member.bounds, member.ty))
                null -> {}
                else -> fail("unexpected member")
            }
        }
    }

    private fun impl(attrs: Attrs): ImplAst {
        val generics = if (at("<")) generics() else GenericsAst(emptyList())
        val isNegative = eat("!")
        val first = type()
        var trait: TypeAst.Path? = null
        var selfTy = first
        if (eat("for")) {
            trait = first as? TypeAst.Path ?: fail("expected a trait")
            selfTy = type()
        }
        val implName = if (eat("as")) next() else null
        whereClause(generics)
        expect("{")
        val types = ArrayList<AssocTypeAst>()
        val fns = ArrayList<FnAst>()
        val consts = ArrayList<ConstAst>()
        members(types, fns, consts)
        return ImplAst(attrs, generics, trait, isNegative, selfTy, implName, types, fns, consts)
    }

    private fun fn(attrs: Attrs, isAsync: Boolean, isUnsafe: Boolean, isConst: Boolean): FnAst {
        val name = next()
        val generics = generics()
        expect("(")
        var self: SelfParam? = null
        val params = ArrayList<TypeAst>()
        while (!eat(")")) {
            attrs()
            val parsed = selfParam()
            if (parsed != null && params.isEmpty() && self == null) {
                self = parsed
            } else {
                eat("mut")
                eat("pin")
                // A pattern is a name or `_`.
                if (isIdent(peek()) && peek(1) == ":") { next(); next() }
                params.add(type())
            }
            eat(",")
        }
        val ret = if (eat("->")) type() else null
        whereClause(generics)
        skipBodyOrSemicolon()
        return FnAst(attrs, name, generics, self, params, ret, isAsync, isUnsafe, isConst)
    }

    private fun selfParam(): SelfParam? {
        val start = pos
        var access: Access? = null
        if (eat("&")) {
            if (isLifetime(peek())) next()
            access = when {
                eat("pin") -> { if (!eat("mut")) eat("const"); Access.PINNED }
                eat("mut") -> Access.UNIQUE
                else -> Access.SHARED
            }
        } else if (at("pin") && peek(1) == "self") {
            next()
            access = Access.OWNING_PINNED
        } else {
            eat("mut")
        }
        if (!eat("self")) {
            pos = start
            return null
        }
        val ty = if (eat(":")) type() else null
        return SelfParam(access, ty)
    }

    // ---- generics -----------------------------------------------------------------------------------------

    fun generics(): GenericsAst {
        val params = ArrayList<ParamAst>()
        if (!eat("<")) return GenericsAst(params)
        while (!eat(">")) {
            attrs()
            when {
                isLifetime(peek()) -> {
                    next()
                    if (eat(":")) while (isLifetime(peek()) || at("+")) next()
                }
                at("level") -> { next(); next() }
                at("const") -> {
                    next()
                    val name = next()
                    expect(":")
                    type()
                    val default = if (eat("=")) type() else null
                    params.add(ParamAst(name, true, emptyList(), default))
                }
                else -> {
                    val name = next()
                    val bounds = if (eat(":")) bounds() else emptyList()
                    val default = if (eat("=")) type() else null
                    params.add(ParamAst(name, false, bounds, default))
                }
            }
            eat(",")
        }
        return GenericsAst(params)
    }

    private fun whereClause(generics: GenericsAst) {
        if (at("logic")) { next(); next() }
        if (!eat("where")) return
        while (!at("{") && !at(";") && !atEnd()) {
            if (isLifetime(peek())) {
                next()
                expect(":")
                while (isLifetime(peek()) || at("+")) next()
            } else {
                if (eat("for")) skipAngles()
                val subject = type()
                expect(":")
                generics.wheres.add(WhereAst(subject, bounds()))
            }
            if (!eat(",")) break
        }
    }

    private fun skipAngles() {
        var depth = 0
        do {
            when (next()) {
                "<" -> depth++
                ">" -> depth--
            }
        } while (depth > 0)
    }

    fun bounds(): List<TypeAst.Path> {
        val result = ArrayList<TypeAst.Path>()
        while (true) {
            when {
                isLifetime(peek()) -> next()
                at("?") -> { next(); next() }
                at("use") -> { next(); skipAngles() }
                else -> {
                    if (eat("for")) skipAngles()
                    val open = eat("(")
                    result.add(path())
                    if (open) expect(")")
                }
            }
            if (!eat("+")) break
        }
        return result
    }

    // ---- types --------------------------------------------------------------------------------------------

    fun type(): TypeAst {
        when {
            eat("!") -> return TypeAst.Never
            eat("_") -> return TypeAst.Infer(null)
            eat("?") -> return TypeAst.Infer(next())
            eat("&") -> {
                if (isLifetime(peek())) next()
                return when {
                    eat("pin") -> if (eat("const")) TypeAst.Ref(Access.SHARED, true, type()) else {
                        expect("mut")
                        TypeAst.Ref(Access.PINNED, false, type())
                    }
                    eat("mut") -> TypeAst.Ref(Access.UNIQUE, false, type())
                    else -> TypeAst.Ref(Access.SHARED, false, type())
                }
            }
            eat("*") -> {
                val isMutable = eat("mut")
                if (!isMutable) expect("const")
                return TypeAst.Ptr(isMutable, type())
            }
            eat("(") -> {
                val elements = ArrayList<TypeAst>()
                var hasComma = false
                while (!eat(")")) {
                    elements.add(type())
                    if (eat(",")) hasComma = true
                }
                return if (elements.size == 1 && !hasComma) elements[0] else TypeAst.Tuple(elements)
            }
            eat("[") -> {
                val element = type()
                if (eat(";")) {
                    val len = type()
                    expect("]")
                    return TypeAst.Array(element, len)
                }
                expect("]")
                return TypeAst.Slice(element)
            }
            eat("|") -> {
                val params = ArrayList<TypeAst>()
                while (!eat("|")) {
                    params.add(type())
                    eat(",")
                }
                return TypeAst.Closure(params, if (eat("->")) type() else null)
            }
            at("unsafe") && peek(1) == "fn" -> {
                next()
                next()
                return fnType(true)
            }
            eat("fn") -> return fnType(false)
            eat("dyn") -> return TypeAst.Dyn(bounds())
            eat("impl") -> return TypeAst.Impl(bounds())
            eat("for") -> {
                skipAngles()
                return type()
            }
            peek()[0].isDigit() -> return TypeAst.Number(next().filter { it.isDigit() }.toLong())
        }
        return path()
    }

    private fun fnType(isUnsafe: Boolean): TypeAst {
        expect("(")
        val params = ArrayList<TypeAst>()
        while (!eat(")")) {
            params.add(type())
            eat(",")
        }
        return TypeAst.Fn(params, if (eat("->")) type() else null, isUnsafe)
    }

    fun path(): TypeAst.Path {
        var qself: TypeAst? = null
        var qtrait: TypeAst.Path? = null
        val segments = ArrayList<Segment>()
        if (eat("<")) {
            qself = type()
            if (eat("as")) qtrait = path()
            expect(">")
            expect("::")
        }
        while (true) {
            val name = next()
            if (!isIdent(name)) { pos--; fail("expected a name") }
            eat("::").let { if (it && !at("<")) pos-- }
            when {
                at("<") -> {
                    next()
                    val args = ArrayList<TypeAst>()
                    val bindings = ArrayList<Binding>()
                    while (!eat(">")) {
                        if (isLifetime(peek())) {
                            next()
                        } else if (isIdent(peek()) && (peek(1) == "=" || (peek(1) == "<" && isBindingAhead()))) {
                            val binding = next()
                            val own = ArrayList<TypeAst>()
                            if (eat("<")) while (!eat(">")) {
                                if (isLifetime(peek())) next() else own.add(type())
                                eat(",")
                            }
                            expect("=")
                            bindings.add(Binding(binding, own, type()))
                        } else {
                            args.add(type())
                        }
                        eat(",")
                    }
                    segments.add(Segment(name, args, bindings))
                }
                at("(") && name.startsWith("Fn") -> {
                    next()
                    val params = ArrayList<TypeAst>()
                    while (!eat(")")) {
                        params.add(type())
                        eat(",")
                    }
                    segments.add(Segment(name, fnParams = params, fnRet = if (eat("->")) type() else null))
                }
                else -> segments.add(Segment(name))
            }
            if (!(at("::") && isIdent(peek(1)))) break
            next()
        }
        return TypeAst.Path(qself, qtrait, segments)
    }

    /** Whether `Name<..>` here is followed by `=`, which makes it a binding of a generic associated type. */
    private fun isBindingAhead(): Boolean {
        var depth = 0
        var i = pos + 1
        while (i < tokens.size) {
            when (tokens[i]) {
                "<" -> depth++
                ">" -> if (--depth == 0) return tokens.getOrNull(i + 1) == "="
            }
            i++
        }
        return false
    }

    /** `A: B<C>`, as a test states a goal. */
    fun goal(): Pair<TypeAst, TypeAst.Path> {
        val subject = type()
        expect(":")
        return subject to path()
    }
}
