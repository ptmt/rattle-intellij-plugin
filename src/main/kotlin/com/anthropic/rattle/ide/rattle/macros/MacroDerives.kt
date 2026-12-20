package com.anthropic.rattle.ide.rattle.macros

import com.anthropic.rattle.ide.rattle.lexer.RattleLexer
import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.anthropic.rattle.ide.rattle.macros.MacroTokenKind as K

/** A `struct` or an `enum`, as far as its tokens tell: what a derive needs to write an impl for it. */
internal class ItemShape private constructor(
    val tokens: MacroTokens,
    val isEnum: Boolean,
    /** The index of its name. */
    val name: Int,
    val generics: List<Generic>,
    /** The trees between the generic parameters and the last tree: a tuple's fields, `where` and its predicates. */
    private val headerFirst: Int,
    /** The index of the last tree: the fields, the variants or a `;`. */
    val body: Int,
) {
    /**
     * A generic parameter: the tokens from [first] up to [after], without a default. [closing] is the `>` or
     * the `>>` of a `>=` or a `>>=` that ends its bounds and starts its default, as in `T: Into<u8>= u8`.
     */
    class Generic(val first: Int, val after: Int, val name: Int, val isType: Boolean, val closing: String)

    class Field(
        /** The index of its name, or -1 in a tuple. */
        val name: Int,
        /** Its type's tokens. */
        val typeFirst: Int,
        val typeAfter: Int,
    )

    class Variant(
        val name: Int,
        /** The index of the bracket of its fields, or -1 if it has none. */
        val fieldsOpen: Int,
    )

    /** The index of a tuple struct's `(`, or -1. */
    val tupleOpen: Int get() = if (!isEnum && tokens.isA(headerFirst, K.OPEN_PAREN)) headerFirst else -1

    /** The bracket of a struct's fields, or -1 for one with none. */
    val fieldsOpen: Int
        get() = when {
            isEnum -> -1
            tokens.isA(body, K.OPEN_BRACE) -> body
            else -> tupleOpen
        }

    /** The predicates that follow the type's `where`, as the tokens from the first index up to the second. */
    fun predicates(): Pair<Int, Int>? {
        var index = headerFirst
        while (index < body) {
            if (tokens.isA(index, K.WHERE)) return if (index + 1 < body) (index + 1) to body else null
            index = tokens.after(index)
        }
        return null
    }

    fun variants(): List<Variant> {
        if (!isEnum || !tokens.isA(body, K.OPEN_BRACE)) return emptyList()
        val variants = ArrayList<Variant>()
        forEachEntry(body) { first, _ ->
            val name = pastAttributes(first)
            val next = name + 1
            val hasFields = tokens.isA(next, K.OPEN_PAREN) || tokens.isA(next, K.OPEN_BRACE)
            variants.add(Variant(name, if (hasFields) next else -1))
        }
        return variants
    }

    /** The fields in the brackets that open at this index. Ghost fields aren't among them. */
    fun fields(open: Int): List<Field> {
        val fields = ArrayList<Field>()
        if (open < 0) return fields
        val isNamed = tokens.isA(open, K.OPEN_BRACE)
        forEachEntry(open) { first, after ->
            var index = pastVisibility(pastAttributes(first))
            if (tokens.isA(index, K.GHOST)) return@forEachEntry
            if (tokens.spells(index, "pin") && tokens.isA(index + 1, K.IDENTIFIER)) index++
            if (isNamed) {
                if (index + 1 < after && tokens.isA(index + 1, K.COLON)) fields.add(Field(index, index + 2, after))
            } else if (index < after) {
                fields.add(Field(-1, index, after))
            }
        }
        return fields
    }

    /** Calls `action` for each part between the commas of the brackets that open at `open`. */
    inline fun forEachEntry(open: Int, action: (first: Int, after: Int) -> Unit) {
        val close = tokens.after(open) - 1
        var first = open + 1
        while (first < close) {
            var after = first
            var angles = 0
            // A comma between `<` and `>` is one of a type's arguments.
            while (after < close && !(angles <= 0 && tokens.isA(after, K.COMMA))) {
                when (tokens.kind(after)) {
                    K.LT -> angles++
                    K.SHL -> angles += 2
                    K.GT -> angles--
                    K.SHR -> angles -= 2
                    else -> {}
                }
                after = tokens.after(after)
            }
            if (after > first) action(first, after)
            first = after + 1
        }
    }

    fun pastAttributes(from: Int): Int {
        var index = from
        while (tokens.isA(index, K.POUND) && tokens.isA(index + 1, K.OPEN_BRACKET)) index = tokens.after(index + 1)
        return index
    }

    fun pastVisibility(from: Int): Int {
        if (!tokens.isA(from, K.PUB)) return from
        val open = from + 1
        if (!tokens.isA(open, K.OPEN_PAREN)) return open
        val inside = tokens.kind(open + 1)
        val isRestriction = inside == K.IN ||
            ((inside == K.CRATE || inside == K.SELF_VALUE || inside == K.SUPER) && tokens.isA(open + 2, K.CLOSE_PAREN))
        return if (isRestriction) tokens.after(open) else open
    }

    /**
     * The types `T::Item` in the fields, where `T` is a parameter: a derive asks its trait of those too
     * (`expand/src/derive/projections.rt`). It goes by spelling, so `<T as Iterator>::Item` isn't one. One
     * under a `for<..>` is found like any other, though the compiler asks the trait at all its lifetimes.
     */
    fun projections(): List<Pair<Int, Int>> {
        if (generics.isEmpty()) return emptyList()
        val names = generics.map { tokens.spelling(it.name).toString() }.toSet()
        val session = ReferenceFragmentParser().open(tokens)
        val found = ArrayList<Pair<Int, Int>>()
        val groups = if (isEnum) variants().map { it.fieldsOpen } else listOf(fieldsOpen)
        for (open in groups) {
            for (field in fields(open)) {
                var index = field.typeFirst
                while (index < field.typeAfter) {
                    val isProjection = tokens.isA(index, K.IDENTIFIER) && tokens.isA(index + 1, K.COLON_COLON) &&
                        tokens.isA(index + 2, K.IDENTIFIER) && tokens.spelling(index).toString() in names &&
                        !tokens.isA(index - 1, K.COLON_COLON)
                    if (isProjection) {
                        val end = session.fragmentEndAt(FragmentKind.TY, index, tokens.start(index))
                        if (end > tokens.start(index)) {
                            val after = tokens.indexAt(end)
                            found.add(index to after)
                            index = after
                            continue
                        }
                    }
                    // A type's brackets are looked into, as a tuple's or an array's.
                    index++
                }
            }
        }
        return found
    }

    companion object {
        /** The type that starts at `first` and ends before `after`, or `null` if those tokens are no `struct` or `enum`. */
        fun of(tokens: MacroTokens, first: Int, after: Int): ItemShape? {
            var index = first
            while (tokens.isA(index, K.FRAGMENT_OPEN)) index++
            while (tokens.isA(index, K.POUND)) {
                index++
                if (!tokens.isA(index, K.OPEN_BRACKET)) return null
                index = tokens.after(index)
            }
            if (tokens.isA(index, K.PUB)) {
                index++
                if (tokens.isA(index, K.OPEN_PAREN)) index = tokens.after(index)
            }
            val isEnum = tokens.isA(index, K.ENUM)
            if (!isEnum && !tokens.isA(index, K.STRUCT)) return null
            val name = index + 1
            if (!tokens.isA(name, K.IDENTIFIER)) return null
            index = name + 1

            val generics = ArrayList<Generic>()
            if (tokens.isA(index, K.LT)) {
                index = generics(tokens, index, generics) ?: return null
            }
            // The last tree is the fields, the variants or a semicolon.
            var body = index
            var end = after
            while (end > index && tokens.isA(end - 1, K.FRAGMENT_CLOSE)) end--
            if (body >= end) return null
            while (tokens.after(body) < end) body = tokens.after(body)
            return ItemShape(tokens, isEnum, name, generics, index, body)
        }

        /** Reads `<'a, T: Bound = Default, const N: usize>` and gives the index after its `>`. */
        private fun generics(tokens: MacroTokens, open: Int, found: MutableList<Generic>): Int? {
            var index = open + 1
            var first = index
            var defaultAt = -1
            var closing = ""
            var depth = 1
            while (true) {
                val kind = tokens.kind(index)
                if (kind == K.END || (kind.isCloser && kind != K.FRAGMENT_CLOSE)) return null
                val closes = when (kind) {
                    K.GT, K.GE -> 1
                    K.SHR, K.SHR_EQ -> 2
                    else -> 0
                }
                val isEnd = closes >= depth
                if (isEnd || (depth == 1 && kind == K.COMMA)) {
                    val after = if (defaultAt >= 0) defaultAt else index
                    // a `>>` that ends the list closes a list of the last parameter first, as in `<T: Bound<K>>`
                    val owed = if (isEnd && depth > 1 && defaultAt < 0) ">".repeat(depth - 1) else closing
                    if (after > first) found.add(generic(tokens, first, after, owed))
                    if (isEnd) return index + 1
                    first = index + 1
                    defaultAt = -1
                    closing = ""
                } else if (depth == 1 && kind == K.EQ && defaultAt < 0) {
                    defaultAt = index
                }
                when (kind) {
                    K.LT -> depth++
                    K.SHL -> depth += 2
                    else -> depth -= closes
                }
                // A `>=` or a `>>=` that closes a list starts a default.
                if (depth == 1 && (kind == K.GE || kind == K.SHR_EQ) && defaultAt < 0) {
                    defaultAt = index
                    closing = if (kind == K.GE) ">" else ">>"
                }
                index = tokens.after(index)
            }
        }

        private fun generic(tokens: MacroTokens, first: Int, after: Int, closing: String): Generic {
            val start = tokens.kind(first)
            return when {
                start == K.LIFETIME -> Generic(first, after, first, false, closing)
                start == K.CONST -> Generic(first, after, first + 1, false, closing)
                // `level m`
                start == K.IDENTIFIER && first + 1 < after && tokens.isA(first + 1, K.IDENTIFIER) ->
                    Generic(first, after, first + 1, false, closing)
                else -> Generic(first, after, first, start == K.IDENTIFIER, closing)
            }
        }
    }
}

/** What a derive sees of a type (`compiler/syntax/expand/src/derive.rt`). See [MacroExpander.expandDerive]. */
internal object DeriveInput {
    private class Edit(val start: Int, val end: Int, val replacement: String)

    /** The type's text as the derive takes it, or `null` if that is the text as it is. */
    fun of(item: CharSequence, keepsDocs: Boolean): RewrittenText? {
        val tokens = MacroLexer.lex(item, findAntt = true)
        val edits = ArrayList<Edit>()
        var hasGhostField = false

        var index = 0
        var isLeading = true
        while (index < tokens.size) {
            val kind = tokens.kind(index)
            if (kind == K.POUND && (tokens.isA(index + 1, K.OPEN_BRACKET) ||
                    (tokens.isA(index + 1, K.BANG) && tokens.isA(index + 2, K.OPEN_BRACKET)))
            ) {
                val open = if (tokens.isA(index + 1, K.BANG)) index + 2 else index + 1
                val after = tokens.after(open)
                val name = tokens.spelling(open + 1).toString()
                val second = tokens.spelling(open + 2).toString()
                val third = tokens.spelling(open + 3).toString()
                val isDoc = name == "doc" && tokens.isA(open + 2, K.EQ) && tokens.isA(open + 3, K.QUOTED)
                val isErased = (isLeading && name == "derive") || (isInert(name, second, third) && !(keepsDocs && isDoc)) ||
                    name == "cfg" || name == "cfg_attr"
                if (isErased) edits.add(Edit(tokens.start(index), tokens.end(after - 1), ""))
                index = after
                continue
            }
            isLeading = false
            if (kind == K.OPEN_BRACE && !tokens.opensAntt(index)) hasGhostField = addGhostFields(tokens, index, edits) || hasGhostField
            index++
        }

        // A comment inside the type is an attribute to the derive, unless a ghost field keeps the text apart.
        if (keepsDocs && !hasGhostField && DocComments.mayHaveAny(item) && tokens.size > 0) {
            val lexer = RattleLexer()
            lexer.start(item, tokens.start(0), item.length, 0)
            while (lexer.tokenType != null) {
                if (RattleTokenTypes.COMMENTS.contains(lexer.tokenType)) {
                    val attribute = DocComments.attributeFor(item.subSequence(lexer.tokenStart, lexer.tokenEnd))
                    if (attribute != null) edits.add(Edit(lexer.tokenStart, lexer.tokenEnd, attribute))
                }
                lexer.advance()
            }
        }
        if (edits.isEmpty()) return null

        edits.sortBy { it.start }
        val rewritten = RewrittenText.Builder(item)
        var copied = 0
        for (edit in edits) {
            // An edit inside one that is made already has nothing left to change.
            if (edit.start < copied) continue
            rewritten.copy(copied, edit.start)
            rewritten.insert(edit.replacement)
            copied = edit.end
        }
        rewritten.copy(copied, item.length)
        return rewritten.build()
    }

    /** Whether an attribute doesn't change what a program does (`role_of` in `erase/attribute.rt`). */
    private fun isInert(name: String, next: String, third: String): Boolean {
        if (next == "::") return name == "clippy" || name == "diagnostic" || third == "skip"
        return name in INERT
    }

    private val INERT = setOf(
        "allow", "automatically_derived", "deny", "deprecated", "expect", "forbid", "warn", "doc", "recursion_limit",
        "type_length_limit",
    )

    /** Leaves out each `ghost name: { .. }` among the fields in these braces, with the comma after it. */
    private fun addGhostFields(tokens: MacroTokens, open: Int, edits: MutableList<Edit>): Boolean {
        val close = tokens.after(open) - 1
        var found = false
        var first = open + 1
        while (first < close) {
            var after = first
            while (after < close && !tokens.isA(after, K.COMMA)) after = tokens.after(after)
            var index = first
            while (tokens.isA(index, K.POUND) && tokens.isA(index + 1, K.OPEN_BRACKET)) index = tokens.after(index + 1)
            if (tokens.isA(index, K.PUB)) {
                index++
                if (tokens.isA(index, K.OPEN_PAREN)) index = tokens.after(index)
            }
            if (index < after && tokens.isA(index, K.GHOST) && tokens.isA(index + 2, K.COLON)) {
                val end = if (after < close) tokens.end(after) else tokens.end(after - 1)
                edits.add(Edit(tokens.start(first), end, ""))
                found = true
            }
            first = after + 1
        }
        return found
    }
}

/**
 * `#[derive(Debug)]`, which is the library's macro `Debug` with the body `builtin # derive_debug MODULE`
 * (`compiler/syntax/expand/src/built_in/debug.rt`). It writes
 *
 * ```text
 * impl<T: Bound> MODULE::Debug for Name<T,> where T: MODULE::Debug, T::Item: MODULE::Debug, {
 *     fn fmt(&self, __formatter: &mut MODULE::Formatter<'_>) -> MODULE::Result { match self { .. } }
 * }
 * ```
 *
 * with the type's own parameters and predicates, and an arm for the struct or for each variant. The compiler
 * also marks the impl `#[derived]` if the macro is the library's, which this leaves out.
 */
internal object DebugDerive {
    fun write(call: MacroCall, rule: MacroRule, item: FragmentValue) {
        val tokens = item.tokens
        val shape = ItemShape.of(tokens, item.first, item.after) ?: fail(ExpansionError.NO_RULE_MATCHES, item.start)
        val arms = StringBuilder()
        if (shape.isEnum) {
            for (variant in shape.variants()) {
                arms.append(arm(shape, "Self::${tokens.spelling(variant.name)}", variant.name, variant.fieldsOpen))
            }
        } else {
            arms.append(arm(shape, "Self", shape.name, shape.fieldsOpen))
        }

        BuiltinDerives.header(call.out, shape, bounded = true) { BuiltinMacros.quote(call, rule, "$::Debug") }
        val subject = if (arms.isEmpty()) "*self" else "self"
        BuiltinMacros.quote(
            call, rule,
            " { fn fmt(&self, __formatter: &mut $::Formatter<'_>) -> $::Result { match $subject { $arms } } }",
        )
    }

    /** Each arm returns by itself. Each call is the first argument of the next. */
    private fun arm(shape: ItemShape, path: String, nameToken: Int, fieldsOpen: Int): String {
        val tokens = shape.tokens
        val name = StringLiterals.quote(tokens.spelling(nameToken).toString().removePrefix("r#"))
        val alone = "return __formatter.write_str($name)"
        if (fieldsOpen < 0) return "$path {} => $alone, "
        val isNamed = tokens.isA(fieldsOpen, K.OPEN_BRACE)
        val open = if (isNamed) " { " else "("
        val close = if (isNamed) "}" else ")"
        val patterns = StringBuilder()
        val calls = StringBuilder()
        val rest = StringBuilder()
        for ((index, field) in shape.fields(fieldsOpen).withIndex()) {
            val fieldName = if (field.name >= 0) tokens.spelling(field.name).toString() else ""
            if (rest.isEmpty()) {
                rest.append("$::derived::first(__formatter, $name")
            } else {
                calls.append("$::derived::next(")
                rest.append(", __formatter")
            }
            patterns.append(if (isNamed) "$fieldName: __field_$index, " else "__field_$index, ")
            rest.append(", ${StringLiterals.quote(fieldName.removePrefix("r#"))}, __field_$index)")
        }
        if (rest.isEmpty()) return "$path$open$close => $alone, "
        return "$path$open$patterns$close => return $::derived::last($calls$rest, __formatter, $isNamed), "
    }
}

/**
 * The impls that the compiler adds itself for `#[derive(..)]` and `#[derive_where(..)]`, as text: `Clone`,
 * `Copy`, `Default`, `Drop`, `Eq`, `Hash`, `Ord`, `PartialEq` and `PartialOrd` are no macros, whatever is in
 * scope (`is_built_in` in `compiler/resolve/src/macros.rt`). The compiler makes these impls of types and
 * never of text, so the text here is the IDE's own:
 *
 * ```text
 * impl<'a, T: Bound, const N: usize> Trait for Name<'a, T, N> where T: Trait, T::Item: Trait, U: Own { .. }
 * ```
 *
 * The header is what `compiler/resolve/src/steps/derive.rt` asks for. The impl has the type's parameters
 * with their own bounds and without their defaults, and the type's own `where` predicates. A `derive` also
 * asks the trait of each type parameter and of each `T::Item` in a field, where `T` is a parameter
 * (`derive_by_parameters`). A `derive_where`, and a `Default` for an enum, ask nothing more.
 *
 * The body has the methods that the trait leaves without a body, with bodies that only parse. The members
 * that the trait defines itself are not repeated.
 */
object BuiltinDerives {
    /** The names that the compiler derives itself. Any other name in a `#[derive(..)]` is a macro's. */
    val NAMES: Set<String> = setOf("Clone", "Copy", "Default", "Drop", "Eq", "Hash", "Ord", "PartialEq", "PartialOrd")

    class Options(
        /**
         * How the impl names the trait. A derive's bare name means the library's trait even if that isn't in
         * scope, so the caller should give a path that resolves to it. The default is the name alone.
         */
        val traitPath: String? = null,
        /** `false` for a `#[derive_where(Trait)]`, which asks nothing of the type's parameters. */
        val isBounded: Boolean = true,
        /** Whether the impl has the trait's methods, or only `{ }`. */
        val hasMethods: Boolean = true,
        /** How a method names `Ordering`, `Option` and `Hasher`: the path of the library's `core`. */
        val corePath: String = "::core",
    ) {
        companion object {
            val DEFAULT: Options = Options()
        }
    }

    /** Whether the last name of a derive's path is one that the compiler derives itself. */
    fun isBuiltin(traitName: String): Boolean = traitName.substringAfterLast("::").trim() in NAMES

    /**
     * The impl with where its parts are from: the type's name, its parameters and its predicates map to
     * [itemText] as a call's arguments do. It is `null` for a trait that isn't built in and for a text that
     * is no `struct` or `enum`.
     */
    fun expand(traitName: String, itemText: CharSequence, options: Options = Options.DEFAULT): ExpansionResult.Expanded? {
        val trait = traitName.substringAfterLast("::").trim()
        if (trait !in NAMES) return null
        return write(trait, options.traitPath ?: trait, itemText, options)
    }

    /**
     * The same for a trait of any name, with no methods. A derive's path that names no macro and none of
     * [NAMES] is a trait's, which the compiler derives if it is one of the library's loose traits, such as
     * `rust::LooseEq` (`is_derivable` in `compiler/resolve/src/steps/derived.rt`). Whether a path is such a
     * trait is for the caller to resolve.
     */
    fun expandFor(traitPath: String, itemText: CharSequence, isBounded: Boolean = true): ExpansionResult.Expanded? =
        write("", traitPath, itemText, Options(traitPath, isBounded, hasMethods = false))

    private fun write(trait: String, path: String, itemText: CharSequence, options: Options): ExpansionResult.Expanded? {
        val tokens = try {
            MacroLexer.lex(itemText, findAntt = true)
        } catch (failure: ExpansionFailure) {
            return null
        }
        val shape = ItemShape.of(tokens, 0, tokens.size) ?: return null
        val out = ExpansionOutput(itemText, null)
        // A `Default` for an enum is its marked variant, whatever its parameters are.
        val isBounded = options.isBounded && !(trait == "Default" && shape.isEnum)
        header(out, shape, isBounded) { out.made(K.IDENTIFIER, path, true) }
        val methods = if (options.hasMethods) methods(trait, options.corePath) else ""
        out.setJoint(false)
        out.made(K.OPEN_BRACE, "{", methods.isEmpty())
        if (methods.isNotEmpty()) {
            val body = MacroLexer.lex(methods)
            for (index in 0 until body.size) out.made(body.kind(index), body.spelling(index).toString(), body.isJoint(index))
            out.setJoint(false)
        }
        out.made(K.CLOSE_BRACE, "}", true)
        return out.render(ExpansionPosition.ITEMS)
    }

    private fun methods(trait: String, core: String): String = when (trait) {
        "Clone" -> "fn clone(&self) -> Self { loop {} }"
        "Default" -> "fn default() -> Self { loop {} }"
        "Drop" -> "fn drop(&mut self) {}"
        "PartialEq" -> "fn eq(&self, other: &Self) -> bool { loop {} }"
        "PartialOrd" -> "fn partial_cmp(&self, other: &Self) -> $core::option::Option<$core::cmp::Ordering> { loop {} }"
        "Ord" -> "fn cmp(&self, other: &Self) -> $core::cmp::Ordering { loop {} }"
        "Hash" -> "fn hash<H: $core::hash::Hasher>(&self, state: &mut H) {}"
        else -> ""
    }

    /**
     * Writes `impl<parameters> Trait for Name<arguments> where bounds predicates`. The tokens of the type are
     * copies of the arguments, and `trait` writes the trait's path each time that it is needed.
     */
    internal fun header(out: ExpansionOutput, shape: ItemShape, bounded: Boolean, trait: () -> Unit) {
        val tokens = shape.tokens
        fun copy(first: Int, after: Int) {
            for (index in first until after) {
                val kind = tokens.kind(index)
                if (kind == K.FRAGMENT_OPEN || kind == K.FRAGMENT_CLOSE) continue
                out.token(kind, ExpansionOutput.CALL, tokens.start(index), tokens.end(index), tokens.isJoint(index))
            }
            out.setJoint(true)
        }
        fun made(kind: K, text: String, joint: Boolean) = out.made(kind, text, joint)

        made(K.IMPL, "impl", shape.generics.isNotEmpty())
        if (shape.generics.isNotEmpty()) {
            made(K.LT, "<", true)
            for ((position, generic) in shape.generics.withIndex()) {
                if (position > 0) made(K.COMMA, ",", false)
                copy(generic.first, generic.after)
                if (generic.closing.isNotEmpty()) made(if (generic.closing == ">") K.GT else K.SHR, generic.closing, true)
            }
            made(K.GT, ">", false)
        }
        trait()
        out.setJoint(false)
        made(K.FOR, "for", false)
        copy(shape.name, shape.name + 1)
        if (shape.generics.isNotEmpty()) {
            made(K.LT, "<", true)
            for ((position, generic) in shape.generics.withIndex()) {
                if (position > 0) made(K.COMMA, ",", false)
                copy(generic.name, generic.name + 1)
            }
            made(K.GT, ">", true)
        }

        val subjects = ArrayList<Pair<Int, Int>>()
        if (bounded) {
            for (generic in shape.generics) if (generic.isType) subjects.add(generic.name to generic.name + 1)
            subjects.addAll(shape.projections())
        }
        val predicates = shape.predicates()
        if (subjects.isEmpty() && predicates == null) return
        out.setJoint(false)
        made(K.WHERE, "where", false)
        for ((first, after) in subjects) {
            copy(first, after)
            made(K.COLON, ":", false)
            trait()
            out.setJoint(true)
            made(K.COMMA, ",", false)
        }
        if (predicates != null) copy(predicates.first, predicates.second)
    }
}
