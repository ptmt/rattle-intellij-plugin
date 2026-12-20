package com.anthropic.rattle.ide.rattle.types.psi

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.rattle.resolve.RattlePathResolution
import com.anthropic.rattle.ide.rattle.types.*
import com.anthropic.rattle.ide.rattle.types.infer.InferenceContext
import com.anthropic.rattle.ide.rattle.types.lookup.AssocItemPick
import com.anthropic.rattle.ide.rattle.types.lookup.AssocItemResult
import com.anthropic.rattle.ide.rattle.types.lookup.BinaryOp
import com.anthropic.rattle.ide.rattle.types.lookup.MethodCallee
import com.anthropic.rattle.ide.rattle.types.lookup.MethodLookupResult
import com.anthropic.rattle.ide.rattle.types.lookup.UnaryOp
import com.anthropic.rattle.ide.rattle.types.solve.ParamEnv
import com.intellij.lang.ASTNode
import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IElementType

/**
 * Infers the types of one body: a function's, the value of a constant or a static, or an expression that
 * stands where a constant is wanted (an array's length, a const argument, a discriminant).
 *
 * It walks the expressions in the order of the text and pushes the expected type down, as the compiler's
 * checker does (the directory `compiler/typeck/src/checker`):
 *
 * - A value that flows into a place whose type is known is coerced: an argument, an assignment, a `let` with
 *   a type, a returned value, a field of a struct literal, the tail of a block.
 * - The expected type of a call decides a type parameter that the result has, before any argument does, so
 *   that the arguments can be coerced to it (`calls.rt`).
 * - A closure among the arguments is checked after the other arguments, which may give its parameters their
 *   types, and takes its signature from the `Fn` bound that waits for it (`closures.rt`).
 * - The branches of an `if` or a `match` and the values of the `break`s of a loop are joined
 *   (`control/joins.rt`). A branch of type `!` gives way to the others, a `loop` with no `break` is a `!`,
 *   and so is a block with no tail in which a statement is one.
 * - A pattern goes through references without a `&` and then binds by reference (`patterns.rt`), see [bind].
 * - `*vec` and `base[1..3]` are unsized places, of the type of the most that they can lend. Such a place can
 *   be borrowed, indexed, matched, compared or be a receiver.
 *
 * Nothing here reports an error. What it cannot tell is [Ty.Unknown], which fits everything.
 */
internal class RattleBodyWalker(private val db: RattlePsiDatabase, private val owner: PsiElement) {
    private val names = db.names
    private val view = db.viewFor(owner).withLocalImpls(localImpls(owner))
    private val envDef = db.genericOwner(owner)?.let(db::defOf)

    private val scope = RattleLookupScope(view, owner)

    private val cx = InferenceContext(
        view,
        ParamEnv.of(view, envDef?.let { view.generics(it).predicates } ?: emptyList(), names.importedNamedImpls(owner).map(::ImplPsiDef)),
        scope,
    ).also { it.solver.checkCanceled = { ProgressManager.checkCanceled() } }

    private val lowering = RattleTypeLowering(db, view, { cx.newVar() }) { base, name, own -> cx.members.assocType(base, name, own) }

    private val exprTypes = HashMap<PsiElement, Ty>()
    private val patTypes = HashMap<PsiElement, Ty>()
    private val locals = HashMap<PsiElement, Ty>()
    private val methodCallees = HashMap<RattleMethodCallExpr, MethodCallee>()
    private val pinMethods = HashSet<RattleMethodCallExpr>()
    private val fields = HashMap<PsiElement, PsiElement>()
    private val paths = HashMap<RattlePath, List<PsiElement>>()
    private val traitPaths = HashMap<RattlePath, Pair<TraitRef, String>>()
    private val unsizedPlaces = HashSet<PsiElement>()

    /** A function, a closure or an `async` block: what `return` and `?` leave. */
    private class Frame(val returnTy: Ty)

    /** A loop or a labeled block: what `break` leaves, with the join of the values that leave it. */
    private class Breakable(val element: PsiElement, val label: RattleLabelDecl?, val isLoop: Boolean, val expected: Ty?) {
        var joined: Ty? = null
    }

    private var frames = ArrayList<Frame>()
    private var breakables = ArrayList<Breakable>()
    private var depth = 0

    // ---- entry --------------------------------------------------------------------------------------------

    fun run(): RattleInferenceResult {
        when (owner) {
            is RattleFnItem -> function(owner)
            is RattleConstItem -> owner.expr?.let { value(it, lowering.lower(owner.typeRef)) }
            is RattleStaticItem -> owner.expr?.let { value(it, lowering.lower(owner.typeRef)) }
            is RattleExpr -> value(owner, constantType(owner))
        }
        cx.finish()
        return result()
    }

    private fun value(expr: RattleExpr, ty: Ty) {
        frames.add(Frame(ty))
        inferCoerced(expr, ty)
    }

    /** What an expression that stands for a constant has to be: a `usize`, or what its const parameter says. */
    private fun constantType(expr: RattleExpr): Ty = when (val holder = expr.parent) {
        is RattleConstParam -> view.constParamType(ConstParamPsiDef(holder))
        is RattleEnumVariant -> cx.newIntVar()
        is RattleConstArg -> cx.newVar()
        else -> Ty.USIZE
    }

    private fun function(fn: RattleFnItem) {
        val sig = view.fnSignature(FnPsiDef(fn))
        var next = 0
        fn.selfParam?.let { locals[it] = sig.params.getOrElse(next++) { Ty.Unknown } }
        for (param in fn.valueParams) bind(param.pat, Subject(cx.normalize(sig.params.getOrElse(next++) { Ty.Unknown })))
        // The body gives the real type where the signature says `impl Trait`, and an `async fn`'s gives its output.
        val declared = fn.retType?.let { lowering.lower(it.typeRef) } ?: Ty.Unit
        val returned = if (declared.any { it is Ty.Opaque }) cx.newVar() else cx.normalize(declared)
        frames.add(Frame(returned))
        fn.block?.let { block ->
            val ty = inferBlock(block, returned)
            cx.coercion.coerce(ty, returned, block)
        }
    }

    private fun result(): RattleInferenceResult {
        val calls = HashMap<RattleMethodCallExpr, RattleMethodTarget>()
        for ((call, callee) in methodCallees) {
            val picked = callee.pick.method.psi
            val name = call.methodName
            // A method of `impl Trait for str` is found as the impl's own: its trait declares it.
            val ofTrait = (callee.pick.owner as? ItemOwner.Impl)?.let { view.implData(it.def).run { unsizedTrait ?: traitRef?.trait } }
                ?.let { trait -> name?.let { view.traitData(trait).methods[it]?.psi } }
            val declaration = ofTrait ?: picked
            val implementation = if (ofTrait != null) picked else callee.traitRef?.let { traitRef ->
                name?.let { cx.solver.implMethod(cx.table.resolve(traitRef), it)?.psi }
            }?.takeIf { it !== declaration }
            calls[call] = RattleMethodTarget(declaration, implementation)
        }
        for ((path, wanted) in traitPaths) {
            val implementation = RattleTypePaths.implMember(cx, cx.table.resolve(wanted.first), wanted.second) ?: continue
            val known = paths[path].orEmpty()
            if (known.none { it === implementation }) paths[path] = listOf(implementation) + known
        }
        return RattleInferenceResult(
            owner,
            view,
            exprTypes.mapValues { cx.resolveCompletely(it.value) },
            patTypes.mapValues { cx.resolveCompletely(it.value) },
            locals.mapValues { cx.resolveCompletely(it.value) },
            calls,
            pinMethods,
            fields,
            paths,
        )
    }

    // ---- expressions --------------------------------------------------------------------------------------

    private fun infer(expr: RattleExpr?, expected: Ty?): Ty {
        expr ?: return Ty.Unknown
        ProgressManager.checkCanceled()
        if (depth > MAX_DEPTH) return Ty.Unknown
        depth++
        try {
            val ty = inferKind(expr, expected)
            exprTypes[expr] = ty
            return ty
        } finally {
            depth--
        }
    }

    /** Infers the expression and coerces it. Gives the type of the place that the value is now in, or its own if it does not fit. */
    private fun inferCoerced(expr: RattleExpr?, expected: Ty): Ty {
        expr ?: return expected
        val ty = infer(expr, expected)
        return if (cx.coercion.coerce(ty, expected, expr) != null) expected else ty
    }

    private fun inferExpecting(expr: RattleExpr?, expected: Ty?): Ty = if (expected != null) inferCoerced(expr, expected) else infer(expr, null)

    /** The type as far as it is known now, after solving what can be solved if it is still open. */
    private fun known(ty: Ty): Ty {
        val resolved = cx.shallowResolve(ty)
        if (resolved !is Ty.Infer) return resolved
        cx.solve()
        return cx.shallowResolve(resolved)
    }

    /**
     * The type as far as it is known now, for a place where its shape decides what is looked up: the
     * receiver of a method or a field, what a pattern is matched against, the operand of `*` or `?`. A goal
     * that waits may say what a variable inside the type is, as the `Output` of `slice.get(index)` once the
     * index has its type, so what can be solved is solved first.
     */
    private fun settled(ty: Ty): Ty {
        val resolved = known(ty)
        if (!cx.table.hasUnbound(resolved)) return resolved
        cx.solve()
        return cx.shallowResolve(resolved)
    }

    private fun inferKind(expr: RattleExpr, expected: Ty?): Ty = when (expr) {
        is RattleLitExpr -> literal(expr, expected)
        is RattlePathExpr -> expr.path?.let { pathValue(it) } ?: Ty.Unknown
        is RattleUnderscoreExpr -> cx.newVar()
        is RattleParenExpr -> infer(expr.expr, expected).also { if (isUnsized(expr.expr)) unsizedPlaces.add(expr) }
        is RattleTupleExpr -> {
            val wanted = (expected?.let(cx::shallowResolve) as? Ty.Tuple)?.elements
            Ty.Tuple(expr.exprs.mapIndexed { index, element -> inferExpecting(element, wanted?.getOrNull(index)) })
        }
        is RattleArrayExpr -> array(expr, expected)
        is RattleBlockExpr -> blockExpr(expr, expected)
        is RattleIfExpr -> ifExpr(expr, expected)
        is RattleMatchExpr -> match(expr, expected)
        is RattleLoopExpr -> {
            val loop = Breakable(expr, expr.labelDecl, true, expected)
            within(loop) { inferBlock(expr.block, null) }
            loop.joined ?: Ty.Never
        }
        is RattleWhileExpr -> {
            inferCoerced(expr.condition, Ty.Bool)
            within(Breakable(expr, expr.labelDecl, true, null)) { inferBlock(expr.block, null) }
            Ty.Unit
        }
        is RattleForExpr -> {
            val iterable = settled(infer(expr.iterable, null))
            bind(expr.pat, Subject(forItem(iterable, expr)))
            within(Breakable(expr, expr.labelDecl, true, null)) { inferBlock(expr.block, null) }
            Ty.Unit
        }
        is RattleCallExpr -> {
            val callee = known(infer(expr.callee, null))
            val signature = cx.calls.callee(callee, expr.args.size, expr)
            if (signature == null) {
                expr.args.forEach { infer(it, null) }
                Ty.Unknown
            } else {
                arguments(signature.params, signature.ret, expr.args, expected)
            }
        }
        is RattleMethodCallExpr -> methodCall(expr, expected)
        is RattleFieldExpr -> {
            val receiver = settled(infer(expr.receiver, null))
            val picked = expr.fieldName?.let { cx.members.field(receiver, it) }
            picked?.field?.psi?.let { fields[expr] = it }
            picked?.ty ?: Ty.Unknown
        }
        is RattleIndexExpr -> {
            val base = settled(infer(expr.base, null))
            val index = infer(expr.index, null)
            val place = cx.operators.index(base, index, expr)
            if (place?.isUnsized == true) unsizedPlaces.add(expr)
            place?.ty ?: Ty.Unknown
        }
        is RattleTryExpr -> cx.operators.question(settled(infer(expr.expr, null)), frames.lastOrNull()?.returnTy, expr) ?: Ty.Unknown
        is RattleAwaitExpr -> cx.operators.awaitOutput(known(infer(expr.expr, null)), expr)
        is RattleUnaryExpr -> unary(expr, expected)
        is RattleBorrowExpr -> borrow(expr, expected)
        is RattleBinaryExpr -> binary(expr)
        is RattleRangeExpr -> {
            val bound = cx.operators.rangeBound(expr.start != null, expr.end != null, expr.isInclusive, expected)
            expr.start?.let { inferCoerced(it, bound) }
            expr.end?.let { inferCoerced(it, bound) }
            cx.operators.range(expr.start != null, expr.end != null, expr.isInclusive, bound) ?: Ty.Unknown
        }
        is RattleCastExpr -> {
            val to = lowering.lower(expr.typeRef)
            // A literal takes the type that it is cast to.
            infer(expr.expr, if (isLiteral(expr.expr)) cx.operators.castOperandHint(to) else if (isClosure(expr.expr)) to else null)
            to
        }
        is RattleStructLiteral -> structLiteral(expr, expected)
        is RattleClosureExpr -> closure(expr, expected)
        is RattleMacroExpr -> macro(expr, expected)
        is RattleLetExpr -> {
            val scrutinee = infer(expr.expr, null)
            bind(expr.pat, Subject(scrutinee, isUnsized = isUnsized(expr.expr)))
            Ty.Bool
        }
        is RattleReturnExpr -> {
            val returned = frames.lastOrNull()?.returnTy
            if (returned != null) {
                if (expr.expr != null) inferCoerced(expr.expr, returned) else cx.coercion.coerce(Ty.Unit, returned, expr)
            } else {
                infer(expr.expr, null)
            }
            Ty.Never
        }
        is RattleBreakExpr -> {
            val label = expr.label?.reference?.resolve()
            val target = if (expr.label != null) breakables.lastOrNull { it.label != null && it.label === label }
            else breakables.lastOrNull { it.isLoop }
            val value = if (expr.expr != null) inferExpecting(expr.expr, target?.expected) else Ty.Unit
            if (target != null) target.joined = cx.coercion.join(target.joined, value, expr) ?: target.joined
            Ty.Never
        }
        is RattleContinueExpr -> Ty.Never
        is RattleDoFinallyExpr -> inferBlock(expr.block, expected).also { inferBlock(expr.finallyBlock, null) }
        else -> Ty.Unknown
    }

    private fun isUnsized(expr: PsiElement?): Boolean = expr != null && unsizedPlaces.contains(expr)

    private inline fun within(breakable: Breakable, body: () -> Unit) {
        breakables.add(breakable)
        try {
            body()
        } finally {
            breakables.removeAt(breakables.size - 1)
        }
    }

    /**
     * Whether a cast's type reaches a literal: through a unary operator or a block, but not into a branch
     * (`cast_part` in `compiler/typeck/src/checker/operators.rt`).
     */
    private fun isLiteral(expr: RattleExpr?): Boolean = when (expr) {
        is RattleLitExpr -> true
        is RattleParenExpr -> isLiteral(expr.expr)
        is RattleUnaryExpr -> !expr.isDeref && isLiteral(expr.expr)
        is RattleBlockExpr -> !expr.isAsync && expr.labelDecl == null && isLiteral(expr.block?.tailExpr)
        else -> false
    }

    private fun literal(expr: RattleLitExpr, expected: Ty?): Ty {
        val wanted = expected?.let(cx::shallowResolve)
        val suffix = expr.suffix
        return when (expr.kind) {
            RattleLiteralKind.BOOL -> Ty.Bool
            RattleLiteralKind.CHAR -> Ty.Char
            RattleLiteralKind.BYTE -> Ty.U8
            RattleLiteralKind.STRING -> view.langAdt(LangItem.REF_STR, emptyList())
            RattleLiteralKind.C_STRING -> view.langAdt(LangItem.REF_CSTR, emptyList())
            // A byte string borrows a static array.
            RattleLiteralKind.BYTE_STRING -> Ty.ref(Ty.Array(Ty.U8, byteStringLength(expr.text)?.let { Ty.ConstValue(it) } ?: Ty.Unknown))
            RattleLiteralKind.INTEGER -> when {
                suffix != null -> IntKind.named(suffix)?.let { Ty.Int(it) } ?: FloatKind.named(suffix)?.let { Ty.Float(it) } ?: Ty.Unknown
                wanted is Ty.Int || wanted is Ty.Float -> wanted
                else -> cx.intLiteral(null)
            }
            RattleLiteralKind.FLOAT -> when {
                suffix != null -> FloatKind.named(suffix)?.let { Ty.Float(it) } ?: Ty.Unknown
                wanted is Ty.Float -> wanted
                else -> cx.floatLiteral(null, wanted)
            }
        }
    }

    /** How many bytes `b"text"` or `br#"text"#` has, with each escape as the one byte that it stands for. */
    private fun byteStringLength(literal: String): Long? {
        val text = literal.removePrefix("b")
        if (text.startsWith("r")) {
            val hashes = text.drop(1).takeWhile { it == '#' }.length
            val start = hashes + 2
            val end = text.length - 1 - hashes
            return if (end >= start) text.substring(start, end).toByteArray().size.toLong() else null
        }
        if (text.length < 2 || !text.startsWith('"') || !text.endsWith('"')) return null
        val end = text.length - 1
        var index = 1
        var count = 0L
        while (index < end) {
            if (text[index] != '\\' || index + 1 >= end) {
                count++
                index++
                continue
            }
            when (text[index + 1]) {
                'x' -> index += 4
                // A `\` at the end of a line skips the white space that follows.
                '\n' -> {
                    index += 2
                    while (index < end && text[index].isWhitespace()) index++
                    continue
                }
                else -> index += 2
            }
            count++
        }
        return count
    }

    private fun array(expr: RattleArrayExpr, expected: Ty?): Ty {
        val wanted = expected?.let(cx::shallowResolve)
        val element = (wanted as? Ty.Array)?.element ?: wanted?.let { cx.asSlice(it)?.second }
        if (expr.isRepeat) {
            val value = inferExpecting(expr.repeatValue, element)
            inferCoerced(expr.repeatCount, Ty.USIZE)
            return Ty.Array(value, lowering.lowerConst(expr.repeatCount))
        }
        // The elements are joined as the branches of a `match` are: a later one may weaken the type of them all.
        var joined: Ty? = element
        for (item in expr.exprs) {
            val ty = inferExpecting(item, joined)
            joined = cx.coercion.join(joined, ty, item) ?: joined
        }
        return Ty.Array(joined ?: cx.newVar(), Ty.ConstValue(expr.exprs.size.toLong()))
    }

    // ---- paths --------------------------------------------------------------------------------------------

    private fun pathValue(path: RattlePath): Ty = when (val resolved = names.resolvePath(path)) {
        // A trait may declare a ghost of the name of a method (`ghost cmp` beside `fn cmp`): code names the method.
        is RattlePathResolution.Resolved ->
            (resolved.targets.firstOrNull { it !is RattleGhostItem } ?: resolved.targets.firstOrNull())?.let { target(path, it) } ?: Ty.Unknown
        RattlePathResolution.TypeRelative -> typeRelative(path)
        // `Self` as a value is the constructor of the impl's struct.
        is RattlePathResolution.SelfType -> (cx.shallowResolve(lowering.selfType(resolved.owner)) as? Ty.Adt)?.let { self ->
            (self.def.psi as? RattleStructItem)?.let { constructor(self, VariantPsiDef(it)) }
        } ?: Ty.Unknown
        else -> Ty.Unknown
    }

    private fun target(path: RattlePath, target: PsiElement): Ty = when (target) {
        is RattlePatBinding -> locals[target] ?: names.constantNamedBy(target)?.let { target(path, it) } ?: Ty.Unknown
        is RattleSelfParam -> locals[target] ?: Ty.Unknown
        is RattleFnItem -> function(path, target)
        is RattleConstItem -> {
            val self = path.basePath.typeQualifier?.typeRef?.let(lowering::lower)
            cx.members.constType(ConstPsiDef(target), self, path)
        }
        is RattleStaticItem -> cx.normalize(view.staticType(StaticPsiDef(target)))
        is RattleConstParam -> view.constParamType(ConstParamPsiDef(target))
        is RattleStructItem -> constructor(instantiate(AdtPsiDef(target), lowering.writtenArgs(path.typeArgumentList), path), VariantPsiDef(target))
        is RattleEnumVariant -> {
            val enum = target.enumItem
            val written = lowering.writtenArgs(path.qualifier?.typeArgumentList) + lowering.writtenArgs(path.typeArgumentList)
            if (enum == null) Ty.Unknown else constructor(instantiate(AdtPsiDef(enum), written, path), VariantPsiDef(target))
        }
        else -> Ty.Unknown
    }

    /** A struct or an enum at the written arguments, with a variable for each that is left out and a goal for each bound. */
    private fun instantiate(adt: AdtDef, written: List<Ty>, cause: PsiElement): Ty.Adt {
        val count = view.generics(adt).params.size
        val args = List(count) { written.getOrNull(it) ?: cx.newVar() }
        cx.requireBounds(adt, args, cause)
        return Ty.Adt(adt, args)
    }

    /** The value that a constructor's name is: the struct or the enum for a unit one, and a function for a tuple one. */
    private fun constructor(adt: Ty.Adt, variant: VariantDef): Ty {
        val data = view.adtData(adt.def).variant(variant)
        return if (data?.shape == VariantShape.TUPLE) Ty.FnDef(variant, adt.args) else adt
    }

    private fun function(path: RattlePath, fn: RattleFnItem): Ty {
        val def = FnPsiDef(fn)
        val itemOwner = view.fnSignature(def).owner
        val qualifier = path.basePath.typeQualifier
        val self = qualifier?.typeRef?.let(lowering::lower)
        val ty = cx.members.instantiateFn(def, itemOwner, self, lowering.writtenArgs(path.typeArgumentList), path)
        if (itemOwner is ItemOwner.Trait) {
            val arity = view.generics(itemOwner.def).params.size
            val traitRef = TraitRef(itemOwner.def, ty.args.take(arity))
            // `<T as Trait<A>>::name` says the trait's arguments.
            qualifier?.traitRef?.let { written -> lowering.lowerTraitPath(written, traitRef.selfTy) }?.bound?.args
                ?.let { cx.table.unify(it, traitRef.args.drop(1)) }
            fn.name?.let { traitPaths[path] = traitRef to it }
        }
        return ty
    }

    /** `Type::name`: a variant through an alias or `Self`, or a member that only the type tells. */
    private fun typeRelative(path: RattlePath): Ty {
        val name = path.referenceName ?: return Ty.Unknown
        val base = baseOf(path) ?: return Ty.Unknown
        val known = known(base)
        scope.place = path
        variantOf(known, name)?.let { variant ->
            paths[path] = listOfNotNull(variant.psi)
            return constructor(known as Ty.Adt, variant)
        }
        // `ByX::cmp` names the member of the impls with that name, and so does `Self::` inside one of them.
        val named = namedImplsOf(path.qualifier)
        var found = if (named.isEmpty()) cx.members.assocItem(known, name)
        else cx.members.namedImplItem(named, name)?.let { AssocItemResult.Found(it) }
            ?: if (path.qualifier?.let(names::resolvePath) is RattlePathResolution.SelfType) cx.members.assocItem(known, name) else AssocItemResult.NotFound
        // Impls for several types of one head may each have the name, as `MaybeNan<f32>` and `MaybeNan<f64>`
        // have `new`: in a call, the arguments tell which is meant.
        if (found is AssocItemResult.Ambiguous) {
            val call = (path.parent as? RattlePathExpr)?.parent as? RattleCallExpr
            if (call != null && call.callee === path.parent) byArguments(found.candidates, known, call)?.let { found = AssocItemResult.Found(it) }
        }
        return when (val found = found) {
            is AssocItemResult.Found -> {
                val pick = found.pick
                paths[path] = listOfNotNull(pick.def.psi)
                when (val def = pick.def) {
                    is FnDef -> {
                        val ty = cx.members.instantiateFn(def, pick.owner, base, lowering.writtenArgs(path.typeArgumentList), path)
                        val trait = (pick.owner as? ItemOwner.Trait)?.def
                        if (trait != null) traitPaths[path] = TraitRef(trait, ty.args.take(view.generics(trait).params.size)) to name
                        ty
                    }
                    is ConstDef -> {
                        // A constant of a trait is the impl's where the impl is known, as a method is.
                        (pick.owner as? ItemOwner.Trait)?.def?.let { traitPaths[path] = cx.solver.traitRefWithFreshArgs(it, known) to name }
                        cx.members.constType(def, base, path)
                    }
                    else -> Ty.Unknown
                }
            }
            is AssocItemResult.Ambiguous -> {
                paths[path] = found.candidates.mapNotNull { it.def.psi }
                Ty.Unknown
            }
            AssocItemResult.NotFound -> Ty.Unknown
        }
    }

    /**
     * The one function among [candidates], which are of impls for types with the head of [base], whose
     * parameters the arguments of [call] fit. The arguments are looked at as they are written, with nothing
     * expected of them; a closure fits any parameter.
     */
    private fun byArguments(candidates: List<AssocItemPick>, base: Ty, call: RattleCallExpr): AssocItemPick? {
        if (candidates.any { it.def !is FnDef || it.owner !is ItemOwner.Impl }) return null
        val args = call.args.map { if (isClosure(it)) null else cx.resolve(infer(it, null)) }
        val fitting = candidates.filter { pick ->
            val sig = view.fnSignature(pick.def as FnDef)
            if (sig.hasSelf || sig.params.size != args.size) return@filter false
            cx.table.probe {
                val generics = view.generics(pick.def)
                val subst = Substitution(generics.params, cx.table.freshArgs(generics))
                val self = view.implData((pick.owner as ItemOwner.Impl).def).selfTy
                cx.table.unify(subst.apply(self), base) &&
                    args.indices.all { index -> args[index]?.let { cx.table.unify(it, cx.normalize(subst.apply(sig.params[index]))) } ?: true }
            }
        }
        return fitting.singleOrNull()
    }

    /** The impls that a path names, as `ByX` after `impl Ord for Point as ByX`, or `Self` inside such an impl. */
    private fun namedImplsOf(qualifier: RattlePath?): List<ImplDef> = when (val resolved = qualifier?.let(names::resolvePath)) {
        is RattlePathResolution.Resolved -> resolved.targets.filterIsInstance<RattleImplItem>().map(::ImplPsiDef)
        is RattlePathResolution.SelfType -> {
            val owner = (resolved.owner as? RattleImplItem)?.takeIf { it.nameIdentifier != null }
            val implName = owner?.name
            if (owner == null || implName == null) emptyList()
            else {
                val siblings = owner.parent?.children.orEmpty().filterIsInstance<RattleImplItem>().filter { it.name == implName }
                (siblings.ifEmpty { listOf(owner) }).map(::ImplPsiDef)
            }
        }
        else -> emptyList()
    }

    /** The type before the last `::` of a path, with a variable for each argument that is not written. */
    private fun baseOf(path: RattlePath): Ty? =
        path.qualifier?.let { lowering.lowerPath(it, useDefaults = false) } ?: path.typeQualifier?.typeRef?.let(lowering::lower)

    private fun variantOf(ty: Ty, name: String): VariantDef? {
        val adt = ty as? Ty.Adt ?: return null
        val data = view.adtData(adt.def)
        return if (data.isStruct) null else data.variants.firstOrNull { it.name == name }?.def
    }

    /**
     * The struct or the variant that the path of a struct literal or of a pattern names, at fresh arguments:
     * a struct, an alias of one or `Self`, a variant, or a variant through a type.
     */
    private fun constructorOf(path: RattlePath?): Pair<Ty.Adt, VariantData>? {
        path ?: return null
        val resolved = names.resolvePath(path)
        val variantElement = (resolved as? RattlePathResolution.Resolved)?.targets?.firstOrNull() as? RattleEnumVariant
        if (variantElement != null) {
            val enum = variantElement.enumItem ?: return null
            val written = lowering.writtenArgs(path.qualifier?.typeArgumentList) + lowering.writtenArgs(path.typeArgumentList)
            val adt = instantiate(AdtPsiDef(enum), written, path)
            return view.adtData(adt.def).variant(VariantPsiDef(variantElement))?.let { adt to it }
        }
        if (resolved == RattlePathResolution.TypeRelative) {
            val base = baseOf(path)?.let(::known) as? Ty.Adt ?: return null
            val variant = path.referenceName?.let { variantOf(base, it) } ?: return null
            paths[path] = listOfNotNull(variant.psi)
            return view.adtData(base.def).variant(variant)?.let { base to it }
        }
        val adt = known(lowering.lowerPath(path)) as? Ty.Adt ?: return null
        cx.requireBounds(adt.def, adt.args, path)
        val data = view.adtData(adt.def)
        return if (data.isStruct) data.variants.firstOrNull()?.let { adt to it } else null
    }

    // ---- calls --------------------------------------------------------------------------------------------

    /**
     * Checks the arguments of a call against its parameters and gives its result. The expected type decides
     * what it can of the result first, and closures wait for the other arguments.
     */
    private fun arguments(params: List<Ty>, ret: Ty, args: List<RattleExpr>, expected: Ty?): Ty {
        if (expected != null) {
            anticipate(ret, expected)
            passToParameters(params, ret, expected)
        }
        val closures = ArrayList<Pair<RattleExpr, Ty?>>(0)
        for ((index, arg) in args.withIndex()) {
            val param = params.getOrNull(index)
            if (isClosure(arg)) closures.add(arg to param) else inferExpecting(arg, param)
        }
        for ((arg, param) in closures) inferExpecting(arg, param)
        return ret
    }

    /**
     * Learns from the expected type early, so that the operands can be coerced: a result with the head of
     * what is expected takes its arguments, since no coercion changes a type's arguments and keeps its head,
     * except for a reference's (`anticipate` in `compiler/typeck/src/checker/calls.rt`).
     */
    private fun anticipate(found: Ty, expected: Ty) {
        val result = cx.shallowResolve(cx.normalize(found))
        val wanted = cx.shallowResolve(cx.normalize(expected))
        val sameHead = when (result) {
            is Ty.Adt -> wanted is Ty.Adt && wanted.def == result.def
            is Ty.Tuple -> wanted is Ty.Tuple && wanted.elements.size == result.elements.size
            is Ty.Array -> wanted is Ty.Array
            else -> false
        }
        if (sameHead && cx.table.canUnify(result, wanted)) cx.unify(result, wanted)
    }

    /**
     * The expected type decides a parameter that the result shares, before any argument does: every unknown
     * of the result has to be in a parameter's type too. The receiver is not among [params], so the expected
     * type does not decide what only the receiver has (`pass_to_parameters` in the same file).
     */
    private fun passToParameters(params: List<Ty>, ret: Ty, expected: Ty) {
        val wanted = cx.shallowResolve(cx.normalize(expected))
        if (wanted is Ty.Infer || wanted is Ty.Unknown) return
        val result = cx.resolve(cx.normalize(ret))
        if (!result.hasInfer) return
        val inParams = params.map(cx::resolve)
        val undecided = result.any { part -> part is Ty.Infer && inParams.none { param -> param.any { it == part } } }
        if (!undecided && cx.table.canUnify(result, wanted)) cx.unify(result, wanted)
    }

    private fun isClosure(expr: RattleExpr?): Boolean = when (expr) {
        is RattleClosureExpr -> true
        is RattleParenExpr -> isClosure(expr.expr)
        else -> false
    }

    private fun methodCall(call: RattleMethodCallExpr, expected: Ty?): Ty {
        val receiver = settled(infer(call.receiver, null))
        scope.place = call
        val name = call.methodName
        val found = if (name == null) MethodLookupResult.NotFound else cx.methods.lookup(receiver, name)
        return when (found) {
            is MethodLookupResult.Found -> {
                val callee = cx.methods.instantiate(found.pick, lowering.writtenArgs(call.typeArgumentList), call)
                methodCallees[call] = callee
                arguments(callee.params.drop(1), callee.ret, call.args, expected)
            }
            is MethodLookupResult.Pinned -> {
                pinMethods.add(call)
                arguments(found.params.drop(1), found.ret, call.args, expected)
            }
            else -> {
                call.args.forEach { infer(it, null) }
                Ty.Unknown
            }
        }
    }

    private fun closure(closure: RattleClosureExpr, expected: Ty?): Ty {
        // The bound that waits for the closure says what it takes, once what is known has been solved.
        cx.solve()
        val wanted = cx.calls.closureSignature(expected)
        val params = closure.valueParams.mapIndexed { index, param ->
            param.typeRef?.let(lowering::lower) ?: wanted?.params?.getOrNull(index) ?: cx.newVar()
        }
        val ret = closure.retType?.let { lowering.lower(it.typeRef) } ?: wanted?.ret ?: cx.newVar()
        closure.valueParams.forEachIndexed { index, param -> bind(param.pat, Subject(params[index])) }
        val def = ClosurePsiDef(closure)
        // An `async` closure is a closure that returns an `async` block, which takes the arguments.
        val output = if (closure.isAsync) cx.newVar() else ret
        inFrame(Frame(output)) { inferCoerced(closure.body, output) }
        if (closure.isAsync) cx.unify(ret, Ty.AsyncBlock(def, output))
        return Ty.Closure(def, params, ret)
    }

    private inline fun inFrame(frame: Frame, body: () -> Unit) {
        // A `break` cannot leave a closure or an `async` block.
        val outer = breakables
        breakables = ArrayList()
        frames.add(frame)
        try {
            body()
        } finally {
            frames.removeAt(frames.size - 1)
            breakables = outer
        }
    }

    // ---- control ------------------------------------------------------------------------------------------

    private fun blockExpr(expr: RattleBlockExpr, expected: Ty?): Ty {
        if (expr.isAsync) {
            val output = cx.newVar()
            inFrame(Frame(output)) { cx.coercion.coerce(inferBlock(expr.block, output), output, expr) }
            return Ty.AsyncBlock(ClosurePsiDef(expr), output)
        }
        val label = expr.labelDecl ?: return inferBlock(expr.block, expected)
        val block = Breakable(expr, label, false, expected)
        var tail: Ty = Ty.Unit
        within(block) { tail = inferBlock(expr.block, expected) }
        return cx.coercion.join(block.joined, tail, expr) ?: tail
    }

    /** The statements in order, and then the tail. A block with no tail is `()`, or `!` if a statement is one. */
    private fun inferBlock(block: RattleBlock?, expected: Ty?): Ty {
        block ?: return Ty.Unknown
        val tail = block.tailExpr
        var diverges = false
        for (statement in block.statements) {
            when (statement) {
                is RattleLetStmt -> let(statement)
                is RattleExprStmt -> {
                    val expr = statement.expr ?: continue
                    if (expr === tail) continue
                    if (cx.shallowResolve(infer(expr, null)) is Ty.Never) diverges = true
                }
            }
        }
        if (tail != null) return inferExpecting(tail, expected)
        return if (diverges) Ty.Never else Ty.Unit
    }

    private fun let(statement: RattleLetStmt) {
        val declared = statement.typeRef?.let(lowering::lower)
        val initializer = statement.initializer
        val ty = when {
            declared != null -> declared.also { initializer?.let { value -> inferCoerced(value, it) } }
            initializer != null -> infer(initializer, null)
            else -> cx.newVar()
        }
        statement.elseBlock?.let { inferBlock(it, null) }
        bind(statement.pat, Subject(ty, isUnsized = isUnsized(initializer)))
    }

    private fun ifExpr(expr: RattleIfExpr, expected: Ty?): Ty {
        inferCoerced(expr.condition, Ty.Bool)
        val then = inferBlock(expr.thenBlock, expected)
        val otherwise = expr.elseBranch
        if (otherwise == null) {
            // With no `else`, the value is `()`.
            cx.coercion.coerce(then, Ty.Unit, expr)
            return Ty.Unit
        }
        val other = otherwise.ifExpr?.let { infer(it, expected) } ?: inferBlock(otherwise.block, expected)
        return cx.coercion.join(then, other, expr) ?: then
    }

    private fun match(expr: RattleMatchExpr, expected: Ty?): Ty {
        val scrutinee = infer(expr.scrutinee, null)
        val isUnsized = isUnsized(expr.scrutinee)
        var joined: Ty? = null
        for (arm in expr.arms) {
            bind(arm.pat, Subject(scrutinee, isUnsized = isUnsized))
            arm.guard?.expr?.let { inferCoerced(it, Ty.Bool) }
            val ty = inferExpecting(arm.expr, expected)
            joined = cx.coercion.join(joined, ty, arm) ?: joined
        }
        // A `match` with no arms is of a type that has no values.
        return joined ?: Ty.Never
    }

    /**
     * What a `for` loop gives its pattern. With no `IntoIterator` in sight, which is to say with no library,
     * the first type argument of what is iterated stands in: there is nothing else to go by.
     */
    private fun forItem(iterable: Ty, cause: PsiElement): Ty {
        val item = cx.operators.forItem(iterable, cause)
        if (cx.shallowResolve(item) !is Ty.Unknown || view.hasLibrary) return item
        var ty = cx.shallowResolve(iterable)
        while (ty is Ty.Ref) ty = cx.shallowResolve(ty.pointee)
        return (ty as? Ty.Adt)?.args?.firstOrNull { it !is Ty.ConstValue } ?: Ty.Unknown
    }

    // ---- operators ----------------------------------------------------------------------------------------

    private fun unary(expr: RattleUnaryExpr, expected: Ty?): Ty {
        if (expr.isDeref) {
            val place = cx.operators.deref(settled(infer(expr.expr, null))) ?: return Ty.Unknown
            if (place.isUnsized) unsizedPlaces.add(expr)
            return place.ty
        }
        val isNegation = expr.operatorType == RattleTokenTypes.MINUS
        // A literal after `-` is a number of the expected type.
        val operand = infer(expr.expr, if (isNegation && isLiteral(expr.expr)) expected else null)
        return cx.operators.unary(if (isNegation) UnaryOp.NEG else UnaryOp.NOT, operand, expr).ty
    }

    private fun borrow(expr: RattleBorrowExpr, expected: Ty?): Ty {
        val wanted = expected?.let(cx::shallowResolve)
        // What `&value` should point to: an array for a slice that is expected of an array's literal.
        val hint = when {
            wanted is Ty.Ref -> wanted.pointee
            expr.expr is RattleArrayExpr -> wanted?.let { cx.asSlice(it)?.second }?.let { Ty.Array(it, cx.newVar()) }
            // A `dyn Fn` behind the pointer that is expected says what a closure takes.
            isClosure(expr.expr) -> wanted
            else -> null
        }
        val place = infer(expr.expr, hint)
        if (expr.isRaw) return Ty.RawPtr(expr.isMut, place)
        if (expr.isPinned && !expr.isMut) return view.langAdt(LangItem.PIN_REF, listOf(Ty.ref(place)))
        val access = if (expr.isPinned) Access.PINNED else if (expr.isMut) Access.UNIQUE else Access.SHARED
        return cx.operators.borrow(place, isUnsized(expr.expr), access) ?: Ty.Unknown
    }

    private fun binary(expr: RattleBinaryExpr): Ty {
        val type = expr.operatorType
        if (expr.isAssignment) {
            val place = infer(expr.left, null)
            inferCoerced(expr.right, place)
            return Ty.Unit
        }
        if (expr.isLazy) {
            inferCoerced(expr.left, Ty.Bool)
            inferCoerced(expr.right, Ty.Bool)
            return Ty.Bool
        }
        val op = operatorOf(type) ?: run {
            infer(expr.left, null)
            infer(expr.right, null)
            return Ty.Unknown
        }
        val left = known(infer(expr.left, null))
        val isCompound = expr.isCompoundAssignment
        val wanted = cx.operators.rightOperandExpectation(op, left, isCompound)
        // The only impl of an overloaded operator says what the right operand is coerced to (`right_operand`
        // in `compiler/typeck/src/checker/operators.rt`).
        val right = if (wanted != null && cx.operators.isOverloadedOperand(left)) inferCoerced(expr.right, wanted) else infer(expr.right, wanted)
        return if (isCompound) cx.operators.assign(op, left, right, expr).ty else cx.operators.binary(op, left, right, expr).ty
    }

    private fun operatorOf(type: IElementType?): BinaryOp? = when (type) {
        RattleTokenTypes.PLUS, RattleTokenTypes.PLUS_EQ -> BinaryOp.ADD
        RattleTokenTypes.MINUS, RattleTokenTypes.MINUS_EQ -> BinaryOp.SUB
        RattleTokenTypes.STAR, RattleTokenTypes.STAR_EQ -> BinaryOp.MUL
        RattleTokenTypes.SLASH, RattleTokenTypes.SLASH_EQ -> BinaryOp.DIV
        RattleTokenTypes.PERCENT, RattleTokenTypes.PERCENT_EQ -> BinaryOp.REM
        RattleTokenTypes.AND, RattleTokenTypes.AND_EQ -> BinaryOp.BIT_AND
        RattleTokenTypes.OR, RattleTokenTypes.OR_EQ -> BinaryOp.BIT_OR
        RattleTokenTypes.CARET, RattleTokenTypes.CARET_EQ -> BinaryOp.BIT_XOR
        RattleTokenTypes.SHL, RattleTokenTypes.SHL_EQ -> BinaryOp.SHL
        RattleTokenTypes.SHR, RattleTokenTypes.SHR_EQ -> BinaryOp.SHR
        RattleTokenTypes.EQ_EQ -> BinaryOp.EQ
        RattleTokenTypes.NE -> BinaryOp.NE
        RattleTokenTypes.LT -> BinaryOp.LT
        RattleTokenTypes.LE -> BinaryOp.LE
        RattleTokenTypes.GT -> BinaryOp.GT
        RattleTokenTypes.GE -> BinaryOp.GE
        else -> null
    }

    // ---- structs and macros -------------------------------------------------------------------------------

    private fun structLiteral(literal: RattleStructLiteral, expected: Ty?): Ty {
        val (adt, variant) = constructorOf(literal.path) ?: run {
            literal.fields.forEach { infer(it.expr, null) }
            infer(literal.base, null)
            return Ty.Unknown
        }
        if (expected != null && cx.table.canUnify(adt, cx.normalize(expected))) cx.unify(adt, expected)
        for (field in literal.fields) {
            val declared = field.fieldName?.let(variant::field)
            if (declared == null) {
                infer(field.expr, null)
                continue
            }
            declared.def.psi?.let { fields[field] = it }
            val ty = cx.members.variantFieldType(adt, variant.def, declared.name) ?: Ty.Unknown
            inferCoerced(field.expr, ty)
        }
        literal.base?.let { inferCoerced(it, adt) }
        return adt
    }

    private fun macro(expr: RattleMacroExpr, expected: Ty?): Ty {
        val call = expr.macroCall ?: return Ty.Unknown
        // `prove! { term }` is ghost code, and its value is `()`.
        if (call.isProve) return Ty.Unit
        val expansion = names.expansionOf(call)
        if (expansion != null) {
            for (statement in expansion.statements) {
                when (statement) {
                    is RattleLetStmt -> let(statement)
                    is RattleExprStmt -> if (statement.expr !== expansion.expr) infer(statement.expr, null)
                }
            }
            return expansion.expr?.let { inferExpecting(it, expected) } ?: Ty.Unit
        }
        return when (call.macroName) {
            in UNIT_MACROS -> Ty.Unit
            in NEVER_MACROS -> Ty.Never
            in BOOL_MACROS -> Ty.Bool
            in TEXT_MACROS -> view.langAdt(LangItem.REF_STR, emptyList())
            "line", "column" -> Ty.Int(IntKind.U32)
            "format" -> libraryStruct(call, "String", "std::string::String", "alloc::string::String")
            "vec" -> libraryStruct(call, "Vec", "std::vec::Vec", "alloc::vec::Vec")
            else -> Ty.Unknown
        }
    }

    /**
     * A struct of the library for a macro whose type is evident, where the macro itself is not expanded: what
     * the first of [paths] that names a struct means at the call, as `Vec` of the prelude or `std::vec::Vec`.
     * It is at the defaults of its parameters, with a variable for each that has none, as the element of a `Vec`.
     */
    private fun libraryStruct(place: PsiElement, vararg paths: String): Ty {
        val struct = paths.firstNotNullOfOrNull { path ->
            (names.resolvePathText(path, place) as? RattlePathResolution.Resolved)?.targets?.firstOrNull { it is RattleStructItem }
        } ?: return Ty.Unknown
        val def = AdtPsiDef(struct)
        val generics = view.generics(def)
        return Ty.Adt(def, generics.params.map { generics.defaults[it] ?: cx.newVar() })
    }

    /**
     * The impls that the body of [owner] and the bodies around it declare: an impl in a block is an impl
     * like any other, but name resolution lists only those of modules.
     */
    private fun localImpls(owner: PsiElement): List<RattleImplItem> {
        var outermost: PsiElement? = (owner as? RattleFnItem)?.block
        var current: PsiElement? = owner
        while (current != null) {
            if (current is RattleBlock) outermost = current
            current = if (current is PsiFile) current.context else current.parent
        }
        val root = outermost?.node ?: return emptyList()
        var found: ArrayList<RattleImplItem>? = null
        val pending = ArrayDeque<ASTNode>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            var child = pending.removeLast().firstChildNode
            while (child != null) {
                if (child.firstChildNode != null) {
                    if (child.elementType == RattleElementTypes.IMPL_ITEM) {
                        (child.psi as? RattleImplItem)?.let { impl -> (found ?: ArrayList<RattleImplItem>().also { found = it }).add(impl) }
                    }
                    pending.add(child)
                }
                child = child.treeNext
            }
        }
        return found ?: emptyList()
    }

    // ---- patterns -----------------------------------------------------------------------------------------

    /**
     * What a pattern is matched against (`Subject` in `compiler/typeck/src/checker/patterns.rt`): a type, and
     * how a plain name binds once the pattern has gone through a reference without writing `&`.
     */
    private class Subject(val ty: Ty, val by: Access? = null, val isSharedPin: Boolean = false, val isUnsized: Boolean = false) {
        fun part(ty: Ty) = Subject(ty, by, isSharedPin, false)

        /** For a pattern that goes through a reference without a `&`: shared stays shared. */
        fun through(access: Access) = Subject(ty, if (by == Access.SHARED) Access.SHARED else access, false, isUnsized)
    }

    /**
     * Checks a pattern against a subject and gives its bindings their types.
     *
     * A name binds the subject itself, or a reference to it once the pattern has gone through one; `ref`,
     * `ref mut` and `ref pin mut` bind a reference outright, `ref pin const` the library's `PinRef`, and `mut`
     * binds by value. Every other pattern but `_`, `&pat`, `a | b` and a text literal first looks through
     * the references of its subject. A field of a pinned subject is pinned only if it is marked `pin`.
     */
    private fun bind(pat: RattlePat?, subject: Subject) {
        pat ?: return
        ProgressManager.checkCanceled()
        patTypes[pat] = subject.ty
        when (pat) {
            is RattlePatParen -> bind(pat.pat, subject)
            is RattlePatWild, is RattlePatRest -> {}
            is RattlePatOr -> {
                // A name that each alternative binds is one variable, so its bindings have one type.
                val first = HashMap<String, Ty>()
                for (alternative in pat.pats) {
                    bind(alternative, subject)
                    for (binding in bindingsOf(alternative)) {
                        val name = binding.name ?: continue
                        val ty = locals[binding] ?: continue
                        first.putIfAbsent(name, ty)?.let { cx.unify(it, ty) }
                    }
                }
            }
            is RattlePatMacro -> pat.macroCall?.let { names.expansionOf(it)?.pat }?.let { bind(it, subject) }
            is RattlePatBinding -> binding(pat, subject)
            is RattlePatRef -> {
                val access = if (pat.isMut) Access.UNIQUE else Access.SHARED
                val slice = cx.asSlice(known(subject.ty))
                if (slice != null && slice.first == access) {
                    bind(pat.pat, Subject(subject.ty, null, false, true))
                } else {
                    val pointee = cx.newVar()
                    cx.unify(Ty.Ref(access, pointee), subject.ty)
                    bind(pat.pat, Subject(pointee))
                }
            }
            is RattlePatLiteral -> {
                val literal = pat.literal ?: return
                // A string is a reference already, so it goes through no other.
                val target = if (literal.kind == RattleLiteralKind.STRING) subject else behind(subject, canWait = true)
                cx.unify(infer(literal, target.ty), target.ty)
            }
            is RattlePatRange -> {
                val target = behind(subject, canWait = true)
                bind(pat.start, target)
                bind(pat.end, target)
            }
            is RattlePatPath -> {
                val target = behind(subject, canWait = false)
                pat.path?.let { cx.unify(constantValue(it), target.ty) }
            }
            is RattlePatTuple -> tuple(pat, behind(subject, canWait = false))
            is RattlePatTupleStruct -> {
                val target = behind(subject, canWait = false)
                val (adt, variant) = constructorOf(pat.path) ?: return pat.pats.forEach { bind(it, Subject(Ty.Unknown)) }
                cx.unify(adt, target.ty)
                positional(pat.pats, variant.fields.size) { index ->
                    variant.fields.getOrNull(index)?.let { field(target, adt, variant, it) } ?: Subject(Ty.Unknown)
                }
            }
            is RattlePatStruct -> {
                val target = behind(subject, canWait = false)
                val found = constructorOf(pat.path)
                found?.let { cx.unify(it.first, target.ty) }
                for (written in pat.fields) {
                    val declared = found?.second?.let { variant -> written.fieldName?.let(variant::field) }
                    declared?.def?.psi?.let { fields[written] = it }
                    bind(written.pat, if (declared != null) field(target, found.first, found.second, declared) else Subject(Ty.Unknown))
                }
            }
            is RattlePatSlice -> slice(pat, behind(subject, canWait = false))
            else -> {}
        }
    }

    /** The value of a path in a pattern: a constant, a unit struct or a unit variant. */
    private fun constantValue(path: RattlePath): Ty {
        val ty = pathValue(path)
        // A tuple constructor's name alone matches nothing.
        return if (cx.shallowResolve(ty) is Ty.FnDef) Ty.Unknown else ty
    }

    /** Looks through the references of a subject. A literal waits for a type that is not known yet. */
    private fun behind(subject: Subject, canWait: Boolean): Subject {
        var current = subject
        while (true) {
            var ty = cx.shallowResolve(current.ty)
            if (ty is Ty.Infer) {
                if (canWait) return current
                // Any other pattern looks at the value, so what it is has to be known by now.
                ty = known(ty)
            }
            if (ty is Ty.Ref) {
                current = current.through(ty.access).part(ty.pointee)
                continue
            }
            val pinned = cx.asSharedPin(ty) ?: return current
            current = Subject(pinned, Access.SHARED, true, false)
        }
    }

    private fun binding(pat: RattlePatBinding, subject: Subject) {
        val constant = names.constantNamedBy(pat)
        if (constant != null) {
            // The name of a constant or a unit variant compares, and binds nothing.
            val target = behind(subject, canWait = false)
            cx.unify(constantType(constant), target.ty)
            return
        }
        val slice = if (subject.isUnsized) cx.asSlice(known(subject.ty)) else null
        val mode = when {
            pat.isRef -> if (pat.isPinned && pat.isMut) Access.PINNED else if (pat.isMut) Access.UNIQUE else Access.SHARED
            pat.isMut || pat.isPinned -> null
            else -> subject.by
        }
        val ty = when {
            // For the elements of a slice, `ref all` is `[ref all @ ..]`: the slice itself.
            slice != null -> if (mode == Access.SHARED) cx.wide(LangItem.REF_SLICE, slice.second) ?: subject.ty else subject.ty
            mode == null -> subject.ty
            subject.isSharedPin || (pat.isRef && pat.isPinned && !pat.isMut) -> view.langAdt(LangItem.PIN_REF, listOf(Ty.ref(subject.ty)))
            else -> Ty.Ref(mode, subject.ty)
        }
        locals[pat] = ty
        pat.subPat?.let { bind(it, subject) }
    }

    private fun constantType(constant: PsiElement): Ty = when (constant) {
        is RattleConstItem -> cx.members.constType(ConstPsiDef(constant), null, constant)
        is RattleStaticItem -> view.staticType(StaticPsiDef(constant))
        is RattleStructItem -> instantiate(AdtPsiDef(constant), emptyList(), constant)
        is RattleEnumVariant -> constant.enumItem?.let { instantiate(AdtPsiDef(it), emptyList(), constant) } ?: Ty.Unknown
        else -> Ty.Unknown
    }

    /** A field is pinned only if it is marked `pin`; any other field of a pinned subject is borrowed uniquely. */
    private fun field(subject: Subject, adt: Ty.Adt, variant: VariantData, declared: FieldData): Subject {
        val ty = cx.members.variantFieldType(adt, variant.def, declared.name) ?: Ty.Unknown
        val element = declared.def.psi
        val isPinned = (element as? RattleFieldDecl)?.isPinned ?: (element as? RattleTupleField)?.isPinned ?: false
        return when {
            isPinned || subject.by == null -> subject.part(ty)
            subject.by == Access.PINNED -> subject.through(Access.UNIQUE).part(ty)
            // A field that is not marked is behind a plain reference, also where the subject is `&pin const`.
            else -> subject.through(subject.by).part(ty)
        }
    }

    private fun tuple(pat: RattlePatTuple, subject: Subject) {
        var ty = known(subject.ty)
        val written = pat.pats
        if (ty !is Ty.Tuple) {
            if (written.any { it is RattlePatRest }) return written.forEach { bind(it, Subject(Ty.Unknown)) }
            val fresh = Ty.Tuple(written.map { cx.newVar() })
            cx.unify(fresh, ty)
            ty = fresh
        }
        val elements = ty.elements
        positional(written, elements.size) { index -> elements.getOrNull(index)?.let(subject::part) ?: Subject(Ty.Unknown) }
    }

    /** Binds the patterns of a tuple or a tuple struct by position. One `..` stands for any number of the fields. */
    private inline fun positional(written: List<RattlePat>, count: Int, subjectAt: (Int) -> Subject) {
        val rest = written.indexOfFirst { it is RattlePatRest }
        for ((index, part) in written.withIndex()) {
            when {
                rest < 0 || index < rest -> bind(part, subjectAt(index))
                index == rest -> {}
                else -> bind(part, subjectAt(count - (written.size - index)))
            }
        }
    }

    /**
     * The elements of a slice or an array (`patterns/slices.rt`). No type is unsized, so a slice's are matched
     * against the `&[T]` or the `&mut [T]` itself: each element binds by that kind of reference, and
     * `rest @ ..` is a slice of the same kind. An array's elements bind as its subject does.
     */
    private fun slice(pat: RattlePatSlice, subject: Subject) {
        val ty = known(subject.ty)
        val slice = cx.asSlice(ty)
        val array = ty as? Ty.Array
        val whole = when {
            slice != null -> if (subject.isUnsized) subject else subject.through(slice.first)
            else -> subject
        }
        val element = slice?.second ?: array?.element ?: Ty.Unknown
        for (part in pat.pats) {
            val inner = (part as? RattlePatBinding)?.subPat
            when {
                part is RattlePatRest -> {}
                part is RattlePatBinding && inner is RattlePatRest -> {
                    patTypes[part] = ty
                    val rest = when {
                        slice != null -> if ((if (part.isRef && part.isMut) Access.UNIQUE else if (part.isRef) Access.SHARED else whole.by) == Access.UNIQUE) {
                            cx.wide(LangItem.MUT_SLICE, element)
                        } else {
                            cx.wide(LangItem.REF_SLICE, element)
                        }
                        // The length of what is left of an array is not computed.
                        else -> Ty.Array(element, Ty.Unknown).let { rest -> whole.by?.let { Ty.Ref(it, rest) } ?: rest }
                    }
                    locals[part] = rest ?: Ty.Unknown
                }
                else -> bind(part, whole.part(element))
            }
        }
    }

    private companion object {
        const val MAX_DEPTH = 400

        /** The library's macros whose type is evident from their name, for when no expansion is to be had. */
        val UNIT_MACROS = setOf(
            "println", "print", "eprintln", "eprint", "assert", "assert_eq", "assert_ne", "debug_assert",
            "debug_assert_eq", "debug_assert_ne",
        )
        val NEVER_MACROS = setOf("panic", "todo", "unreachable", "unimplemented")
        val BOOL_MACROS = setOf("matches", "cfg")
        val TEXT_MACROS = setOf("stringify", "concat", "file", "module_path", "env", "include_str")
    }
}
