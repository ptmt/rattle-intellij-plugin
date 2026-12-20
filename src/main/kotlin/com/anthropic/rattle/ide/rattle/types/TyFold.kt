package com.anthropic.rattle.ide.rattle.types

/**
 * Rewrites a type from the leaves up.
 *
 * Override [fold] for the types of interest and call [superFold] for the rest. A fold that changes nothing
 * returns the very same object, so that a pass over a type that has nothing to replace allocates nothing.
 */
abstract class TyFolder {
    abstract fun fold(ty: Ty): Ty
}

/** The same list if no element changed. */
fun foldList(types: List<Ty>, folder: TyFolder): List<Ty> {
    var result: ArrayList<Ty>? = null
    for (i in types.indices) {
        val old = types[i]
        val new = folder.fold(old)
        if (result != null) {
            result.add(new)
        } else if (new !== old) {
            result = ArrayList(types.size)
            for (j in 0 until i) result.add(types[j])
            result.add(new)
        }
    }
    return result ?: types
}

/** This type with [folder] applied to each of its direct parts. */
fun Ty.superFold(folder: TyFolder): Ty = when (this) {
    is Ty.Unknown, is Ty.Never, is Ty.Bool, is Ty.Char, is Ty.Int, is Ty.Float, is Ty.Param, is Ty.ConstValue,
    is Ty.Infer -> this
    is Ty.Tuple -> foldList(elements, folder).let { if (it === elements) this else Ty.Tuple(it) }
    is Ty.Adt -> foldList(args, folder).let { if (it === args) this else Ty.Adt(def, it) }
    is Ty.Ref -> folder.fold(pointee).let { if (it === pointee) this else Ty.Ref(access, it) }
    is Ty.RawPtr -> folder.fold(pointee).let { if (it === pointee) this else Ty.RawPtr(isMutable, it) }
    is Ty.Array -> {
        val element = folder.fold(element)
        val len = folder.fold(len)
        if (element === this.element && len === this.len) this else Ty.Array(element, len)
    }
    is Ty.FnPtr -> {
        val params = foldList(params, folder)
        val ret = folder.fold(ret)
        if (params === this.params && ret === this.ret) this else Ty.FnPtr(params, ret, isUnsafe)
    }
    is Ty.FnDef -> foldList(args, folder).let { if (it === args) this else Ty.FnDef(def, it) }
    is Ty.Closure -> {
        val params = foldList(params, folder)
        val ret = folder.fold(ret)
        if (params === this.params && ret === this.ret) this else Ty.Closure(def, params, ret)
    }
    is Ty.AsyncBlock -> folder.fold(output).let { if (it === output) this else Ty.AsyncBlock(def, it) }
    is Ty.Projection -> foldList(args, folder).let { if (it === args) this else Ty.Projection(assoc, it) }
    is Ty.Opaque -> foldList(args, folder).let { if (it === args) this else Ty.Opaque(def, it) }
    is Ty.Dyn -> {
        var changed = false
        val bounds = bounds.map { old -> old.fold(folder).also { if (it !== old) changed = true } }
        if (changed) Ty.Dyn(bounds) else this
    }
}

fun TraitBound.fold(folder: TyFolder): TraitBound {
    val args = foldList(args, folder)
    var changed = args !== this.args
    val bindings = bindings.map { old ->
        val ownArgs = foldList(old.args, folder)
        val ty = folder.fold(old.ty)
        if (ownArgs === old.args && ty === old.ty) old else AssocBinding(old.assoc, ownArgs, ty).also { changed = true }
    }
    return if (changed) TraitBound(trait, args, bindings) else this
}

fun TraitRef.fold(folder: TyFolder): TraitRef {
    val args = foldList(args, folder)
    return if (args === this.args) this else TraitRef(trait, args)
}

fun Predicate.fold(folder: TyFolder): Predicate = when (this) {
    is Predicate.Trait -> traitRef.fold(folder).let { if (it === traitRef) this else Predicate.Trait(it) }
    is Predicate.Projection -> {
        val projection = projection.superFold(folder) as Ty.Projection
        val ty = folder.fold(ty)
        if (projection === this.projection && ty === this.ty) this else Predicate.Projection(projection, ty)
    }
}

/** Calls [visit] on this type and then on each part of it, outermost first, until one call returns true. */
fun Ty.any(visit: (Ty) -> Boolean): Boolean {
    if (visit(this)) return true
    return when (this) {
        is Ty.Unknown, is Ty.Never, is Ty.Bool, is Ty.Char, is Ty.Int, is Ty.Float, is Ty.Param, is Ty.ConstValue,
        is Ty.Infer -> false
        is Ty.Tuple -> elements.anyTy(visit)
        is Ty.Adt -> args.anyTy(visit)
        is Ty.Ref -> pointee.any(visit)
        is Ty.RawPtr -> pointee.any(visit)
        is Ty.Array -> element.any(visit) || len.any(visit)
        is Ty.FnPtr -> params.anyTy(visit) || ret.any(visit)
        is Ty.FnDef -> args.anyTy(visit)
        is Ty.Closure -> params.anyTy(visit) || ret.any(visit)
        is Ty.AsyncBlock -> output.any(visit)
        is Ty.Projection -> args.anyTy(visit)
        is Ty.Opaque -> args.anyTy(visit)
        is Ty.Dyn -> bounds.any { bound ->
            bound.args.anyTy(visit) || bound.bindings.any { it.args.anyTy(visit) || it.ty.any(visit) }
        }
    }
}

private fun List<Ty>.anyTy(visit: (Ty) -> Boolean): Boolean {
    for (i in indices) if (this[i].any(visit)) return true
    return false
}

/** How deeply the type nests. A walk stops at [limit], so the answer is exact only below it. */
fun Ty.depth(limit: Int = Int.MAX_VALUE): Int {
    if (limit <= 0) return 0
    var deepest = 0
    fun enter(part: Ty) {
        val depth = part.depth(limit - 1)
        if (depth > deepest) deepest = depth
    }
    when (this) {
        is Ty.Unknown, is Ty.Never, is Ty.Bool, is Ty.Char, is Ty.Int, is Ty.Float, is Ty.Param, is Ty.ConstValue,
        is Ty.Infer -> return 1
        is Ty.Tuple -> elements.forEach(::enter)
        is Ty.Adt -> args.forEach(::enter)
        is Ty.Ref -> enter(pointee)
        is Ty.RawPtr -> enter(pointee)
        is Ty.Array -> enter(element)
        is Ty.FnPtr -> { params.forEach(::enter); enter(ret) }
        is Ty.FnDef -> args.forEach(::enter)
        is Ty.Closure -> { params.forEach(::enter); enter(ret) }
        is Ty.AsyncBlock -> enter(output)
        is Ty.Projection -> args.forEach(::enter)
        is Ty.Opaque -> args.forEach(::enter)
        is Ty.Dyn -> bounds.forEach { bound -> bound.args.forEach(::enter); bound.bindings.forEach { enter(it.ty) } }
    }
    return deepest + 1
}
