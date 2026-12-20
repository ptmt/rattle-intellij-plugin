package com.anthropic.rattle.ide.rattle.types

/**
 * Writes a type the way a Rattle programmer would: `Vec<Option<&str>>`, `fn(u8) -> bool`,
 * `impl Iterator<Item = u8>`, `{integer}`, `{unknown}`.
 *
 * The library structs behind `&[T]`, `&str`, `&dyn Trait`, `Box<dyn Trait>` and `Rc<[T]>` are written as that
 * sugar again, and arguments that are a parameter's default are left out. Hints and tests both read this.
 */
class TyPrinter(private val db: TypeDatabase) {
    fun render(ty: Ty): String = StringBuilder().also { type(ty, it, 0) }.toString()

    fun render(traitRef: TraitRef): String = StringBuilder().also {
        type(traitRef.selfTy, it, 0)
        it.append(": ")
        bound(traitRef.trait, traitRef.args.drop(1), emptyList(), it, 0)
    }.toString()

    fun render(predicate: Predicate): String = when (predicate) {
        is Predicate.Trait -> render(predicate.traitRef)
        is Predicate.Projection -> render(predicate.projection) + " == " + render(predicate.ty)
    }

    private fun type(ty: Ty, out: StringBuilder, depth: Int) {
        if (depth > MAX_DEPTH) {
            out.append("..")
            return
        }
        when (ty) {
            is Ty.Unknown -> out.append("{unknown}")
            is Ty.Never -> out.append('!')
            is Ty.Bool -> out.append("bool")
            is Ty.Char -> out.append("char")
            is Ty.Int -> out.append(ty.kind.text)
            is Ty.Float -> out.append(ty.kind.text)
            is Ty.ConstValue -> out.append(ty.value)
            is Ty.Infer -> out.append(
                when (ty.kind) {
                    InferKind.GENERAL -> "_"
                    InferKind.INTEGER -> "{integer}"
                    InferKind.FLOAT -> "{float}"
                }
            )
            is Ty.Param -> out.append(db.name(ty.def))
            is Ty.Tuple -> {
                out.append('(')
                list(ty.elements, out, depth)
                if (ty.elements.size == 1) out.append(',')
                out.append(')')
            }
            is Ty.Ref -> {
                out.append(prefix(ty.access))
                type(ty.pointee, out, depth + 1)
            }
            is Ty.RawPtr -> {
                out.append(if (ty.isMutable) "*mut " else "*const ")
                type(ty.pointee, out, depth + 1)
            }
            is Ty.Array -> {
                out.append('[')
                type(ty.element, out, depth + 1)
                out.append("; ")
                type(ty.len, out, depth + 1)
                out.append(']')
            }
            is Ty.FnPtr -> {
                if (ty.isUnsafe) out.append("unsafe ")
                signature("fn", ty.params, ty.ret, out, depth)
            }
            is Ty.FnDef -> {
                val sig = db.callableSignature(ty.def)
                val subst = Substitution.of(db.generics(ty.def), ty.args)
                signature("fn", subst.apply(sig.params), subst.apply(sig.ret), out, depth)
            }
            is Ty.Closure -> signature("impl Fn", ty.params, ty.ret, out, depth)
            is Ty.AsyncBlock -> {
                out.append("impl Future<Output = ")
                type(ty.output, out, depth + 1)
                out.append('>')
            }
            is Ty.Adt -> adt(ty, out, depth)
            is Ty.Projection -> projection(ty, out, depth)
            is Ty.Dyn -> dyn(ty, out, depth)
            is Ty.Opaque -> {
                val subst = Substitution.of(db.generics(ty.def), ty.args)
                val bounds = db.opaqueData(ty.def).bounds
                out.append("impl ")
                if (bounds.isEmpty()) out.append('_')
                bounds(bounds.map { subst.apply(it) }, out, depth)
            }
        }
    }

    private fun prefix(access: Access): String = when (access) {
        Access.SHARED -> "&"
        Access.UNIQUE -> "&mut "
        Access.PINNED -> "&pin mut "
        // Only a receiver is passed in these ways, and no source spells them.
        Access.OWNING -> "&own "
        Access.OWNING_PINNED -> "&pin own "
    }

    private fun list(types: List<Ty>, out: StringBuilder, depth: Int) {
        for (i in types.indices) {
            if (i > 0) out.append(", ")
            type(types[i], out, depth + 1)
        }
    }

    private fun signature(keyword: String, params: List<Ty>, ret: Ty, out: StringBuilder, depth: Int) {
        out.append(keyword).append('(')
        list(params, out, depth)
        out.append(')')
        if (!ret.isUnit) {
            out.append(" -> ")
            type(ret, out, depth + 1)
        }
    }

    private fun adt(ty: Ty.Adt, out: StringBuilder, depth: Int) {
        val first = ty.args.firstOrNull()
        when (db.langItemOf(ty.def)) {
            LangItem.REF_SLICE -> if (first != null) return slice("&", first, out, depth)
            LangItem.MUT_SLICE -> if (first != null) return slice("&mut ", first, out, depth)
            LangItem.REF_STR -> return out.append("&str").let {}
            LangItem.REF_DYN -> if (first != null) return pointee("&", first, "", out, depth)
            LangItem.MUT_DYN -> if (first != null) return pointee("&mut ", first, "", out, depth)
            LangItem.PIN_DYN -> if (first != null) return pointee("&pin mut ", first, "", out, depth)
            LangItem.BOX_DYN -> if (first != null) return pointee("Box<", first, ">", out, depth)
            LangItem.PIN_BOX_DYN -> if (first != null) return pointee("Pin<Box<", first, ">>", out, depth)
            LangItem.PIN_REF -> if (first is Ty.Ref && first.access == Access.SHARED) {
                out.append("&pin const ")
                return type(first.pointee, out, depth + 1)
            }
            else -> {}
        }

        val origin = db.formOf(ty.def)
        if (origin != null) {
            val name = db.name(origin.base)
            when (origin.kind) {
                FormKind.STR -> return out.append(name).append("<str>").let {}
                FormKind.SLICE -> if (first != null) return slice("$name<", first, out, depth, ">")
                FormKind.DYN -> if (first != null) return pointee("$name<", first, ">", out, depth)
                FormKind.TAIL, FormKind.SIZED -> {}
            }
        }

        out.append(db.name(ty.def))
        val shown = withoutDefaults(ty)
        if (shown > 0) {
            out.append('<')
            list(ty.args.subList(0, shown), out, depth)
            out.append('>')
        }
    }

    private fun slice(open: String, element: Ty, out: StringBuilder, depth: Int, close: String = "") {
        out.append(open).append('[')
        type(element, out, depth + 1)
        out.append(']').append(close)
    }

    /** A pointer to a `dyn`. Two bounds after a `&` need brackets, as in `&(dyn A + B)`. */
    private fun pointee(open: String, target: Ty, close: String, out: StringBuilder, depth: Int) {
        out.append(open)
        val needsBrackets = close.isEmpty() && target is Ty.Dyn && target.bounds.size > 1
        if (needsBrackets) out.append('(')
        if (target is Ty.Dyn) dyn(target, out, depth) else {
            out.append("dyn ")
            type(target, out, depth + 1)
        }
        if (needsBrackets) out.append(')')
        out.append(close)
    }

    /** How many arguments to write: all but the trailing ones that are their parameter's default. */
    private fun withoutDefaults(ty: Ty.Adt): Int {
        val generics = db.generics(ty.def)
        if (generics.defaults.isEmpty() || generics.params.size != ty.args.size) return ty.args.size
        val subst = Substitution(generics.params, ty.args)
        var shown = ty.args.size
        while (shown > 0) {
            val default = generics.defaults[generics.params[shown - 1]] ?: break
            if (subst.apply(default) != ty.args[shown - 1]) break
            shown--
        }
        return shown
    }

    private fun projection(ty: Ty.Projection, out: StringBuilder, depth: Int) {
        val data = db.assocTypeData(ty.assoc)
        val traitArity = db.generics(data.trait).params.size.coerceIn(1, ty.args.size.coerceAtLeast(1))
        val self = ty.args.firstOrNull() ?: Ty.Unknown
        val traitArgs = if (ty.args.size > 1) ty.args.subList(1, traitArity) else emptyList()
        if (traitArgs.isEmpty() && (self is Ty.Param || self is Ty.Projection)) {
            type(self, out, depth + 1)
        } else {
            out.append('<')
            type(self, out, depth + 1)
            out.append(" as ")
            bound(data.trait, traitArgs, emptyList(), out, depth)
            out.append('>')
        }
        out.append("::").append(data.name)
        if (ty.args.size > traitArity) {
            out.append('<')
            list(ty.args.subList(traitArity, ty.args.size), out, depth)
            out.append('>')
        }
    }

    private fun dyn(ty: Ty.Dyn, out: StringBuilder, depth: Int) {
        out.append("dyn ")
        if (ty.bounds.isEmpty()) out.append('_')
        bounds(ty.bounds, out, depth)
    }

    private fun bounds(bounds: List<TraitBound>, out: StringBuilder, depth: Int) {
        for (i in bounds.indices) {
            if (i > 0) out.append(" + ")
            bound(bounds[i].trait, bounds[i].args, bounds[i].bindings, out, depth)
        }
    }

    /** `Trait<Args, Name = Ty>`, or `Fn(A, B) -> R` for the traits that are written so. */
    private fun bound(trait: TraitDef, args: List<Ty>, bindings: List<AssocBinding>, out: StringBuilder, depth: Int) {
        val lang = db.langItemOf(trait)
        val arguments = args.singleOrNull()
        if ((lang == LangItem.FN || lang == LangItem.FN_MUT || lang == LangItem.FN_ONCE) && arguments is Ty.Tuple) {
            signature(db.name(trait), arguments.elements, bindings.singleOrNull()?.ty ?: Ty.Unit, out, depth)
            return
        }
        out.append(db.name(trait))
        if (args.isEmpty() && bindings.isEmpty()) return
        out.append('<')
        list(args, out, depth)
        for (i in bindings.indices) {
            if (i > 0 || args.isNotEmpty()) out.append(", ")
            val binding = bindings[i]
            out.append(db.name(binding.assoc))
            if (binding.args.isNotEmpty()) {
                out.append('<')
                list(binding.args, out, depth)
                out.append('>')
            }
            out.append(" = ")
            type(binding.ty, out, depth + 1)
        }
        out.append('>')
    }

    private companion object {
        const val MAX_DEPTH = 24
    }
}

/**
 * The signature of a function, or of a constructor: a tuple variant takes its fields and gives its struct or
 * enum. A variant that is not a tuple has no parameters, so that a mistaken call still has a result type.
 */
fun TypeDatabase.callableSignature(def: CallableDef): FnSig {
    if (def is FnDef) return fnSignature(def)
    val variant = def as? VariantDef ?: return FnSig(emptyList(), Ty.Unknown)
    val owner = variantOwner(variant)
    val data = adtData(owner).variant(variant)
    val fields = if (data != null && data.shape == VariantShape.TUPLE) data.fields.map { it.ty } else emptyList()
    return FnSig(fields, Ty.Adt(owner, generics(owner).identity))
}
