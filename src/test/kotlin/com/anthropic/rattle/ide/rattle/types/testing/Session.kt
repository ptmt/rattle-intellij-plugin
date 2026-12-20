package com.anthropic.rattle.ide.rattle.types.testing

import com.anthropic.rattle.ide.rattle.types.Access
import com.anthropic.rattle.ide.rattle.types.DefId
import com.anthropic.rattle.ide.rattle.types.GenericDef
import com.anthropic.rattle.ide.rattle.types.ImplDef
import com.anthropic.rattle.ide.rattle.types.Predicate
import com.anthropic.rattle.ide.rattle.types.TraitDef
import com.anthropic.rattle.ide.rattle.types.TraitRef
import com.anthropic.rattle.ide.rattle.types.Ty
import com.anthropic.rattle.ide.rattle.types.infer.InferenceContext
import com.anthropic.rattle.ide.rattle.types.infer.LookupScope
import com.anthropic.rattle.ide.rattle.types.lookup.AssocItemResult
import com.anthropic.rattle.ide.rattle.types.lookup.BinaryOp
import com.anthropic.rattle.ide.rattle.types.lookup.MethodCallee
import com.anthropic.rattle.ide.rattle.types.lookup.MethodLookupResult
import com.anthropic.rattle.ide.rattle.types.lookup.UnaryOp
import com.anthropic.rattle.ide.rattle.types.solve.Certainty
import com.anthropic.rattle.ide.rattle.types.solve.ImplSource
import com.anthropic.rattle.ide.rattle.types.solve.ParamEnv
import com.anthropic.rattle.ide.rattle.types.solve.SelectResult

/**
 * One inference over a [TestProgram], with types and goals written as text.
 *
 * [inItem] names the function, struct or trait whose generic parameters and bounds are in scope, as they are
 * in its body. In a type, `_` is a fresh inference variable and `?name` is one that the test names, so that it
 * can ask for it later: a name that starts with `int` or `float` is the variable of a literal.
 */
internal class Session(
    val program: TestProgram,
    inItem: String? = null,
    private val checked: Boolean = false,
    /** The traits whose methods are in scope, or null for all of them. */
    private val traitsInScope: Set<String>? = null,
    /** The named impls that the module imports. */
    imports: List<String> = emptyList(),
) : VarSource {
    private val item = inItem?.let(program::item)
    private val scope = Scope(item?.let(program::scopeOf), null).also { it.vars = this }
    private val named = HashMap<String, Ty>()

    private val lookupScope = object : LookupScope {
        override fun traitsWithMember(name: String): Collection<TraitDef> =
            traitsInScope().filter { name in program.traitMembers(it as TTrait) }

        override fun traitsInScope(): Collection<TraitDef> =
            program.allTraits().filter { traitsInScope == null || it.name in traitsInScope }

        override fun isVisible(member: DefId): Boolean = true
        override val checkedOperations: Boolean get() = checked
    }

    val cx = InferenceContext(
        program,
        (item as? GenericDef)?.let { ParamEnv.of(program, it, imports.map<String, ImplDef>(program::namedImpl)) }
            ?: ParamEnv.EMPTY.withImports(imports.map<String, ImplDef>(program::namedImpl)),
        lookupScope,
    )

    override fun fresh(name: String?): Ty = when {
        name == null -> cx.newVar()
        else -> named.getOrPut(name) {
            when {
                name.startsWith("int") -> cx.newIntVar()
                name.startsWith("float") -> cx.newFloatVar()
                else -> cx.newVar()
            }
        }
    }

    // ---- types --------------------------------------------------------------------------------------------

    fun ty(text: String): Ty = program.lower(DeclParser(text).type(), scope)

    fun show(ty: Ty): String = program.printer.render(cx.resolve(ty))

    /** The type as it is at the end of inference, with defaults for numbers. */
    fun final(ty: Ty): String = program.printer.render(cx.resolveCompletely(ty))

    fun show(text: String): String = show(ty(text))

    fun unify(a: String, b: String): Boolean = cx.unify(ty(a), ty(b))

    /** The type with its associated types replaced, once the goals that this raises are solved. */
    fun normalize(text: String): String = cx.normalize(ty(text)).let { cx.solve(); show(it) }

    // ---- goals --------------------------------------------------------------------------------------------

    /** `Type: Trait<Args>` as a trait reference. */
    fun traitRef(text: String): TraitRef {
        val (subject, bound) = DeclParser(text).goal()
        val self = program.lower(subject, scope)
        return program.lowerBound(bound, self, scope).traitRef(self)
    }

    /** Every predicate of `Type: Trait<Args, Name = Ty>`. */
    fun predicates(text: String): List<Predicate> {
        val (subject, bound) = DeclParser(text).goal()
        val self = program.lower(subject, scope)
        return program.predicatesOf(self, program.lowerBound(bound, self, scope))
    }

    /** Whether the goal holds: every predicate of it, with what they lead to. */
    fun holds(text: String): Certainty {
        var result = Certainty.YES
        for (predicate in predicates(text)) {
            when (cx.solver.evaluate(predicate)) {
                Certainty.NO -> return Certainty.NO
                Certainty.MAYBE -> result = Certainty.MAYBE
                Certainty.YES -> {}
            }
        }
        return result
    }

    /** What shows the bound: `impl Clone for Vec<T>`, `bound T: Clone`, `builtin`, `ambiguous`, `none`. */
    fun source(text: String): String = when (val selected = cx.table.probe { cx.solver.select(Predicate.Trait(traitRef(text))) }) {
        is SelectResult.Selected -> describe(selected.source)
        SelectResult.Ambiguous -> "ambiguous"
        SelectResult.Failed -> "none"
    }

    fun describe(source: ImplSource): String = when (source) {
        is ImplSource.Impl -> {
            val data = program.implData(source.impl)
            val header = data.traitRef?.let { program.printer.render(it) }?.let {
                val (self, trait) = it.split(": ", limit = 2)
                "impl $trait for $self"
            } ?: "impl ${program.printer.render(data.selfTy)}"
            if (data.name != null) "$header as ${data.name}" else header
        }
        is ImplSource.Assumed -> "bound ${program.printer.render(source.traitRef)}"
        is ImplSource.Builtin -> "builtin"
        ImplSource.Error -> "error"
    }

    fun require(text: String) {
        predicates(text).forEach { cx.require(it) }
    }

    fun deduce(text: String): Boolean = cx.solver.deduce(traitRef(text))

    fun solve() = cx.solve()
    fun finish() = cx.finish()

    /** The goals that are still pending and those that failed, as text. */
    fun pending(): List<String> = cx.fulfillment.pendingObligations.map { program.printer.render(cx.table.resolve(it.predicate)) }
    fun errors(): List<String> = cx.fulfillment.errors.map { program.printer.render(cx.table.resolve(it.predicate)) }

    // ---- members ------------------------------------------------------------------------------------------

    /** `receiver.name::<turbofish>()`: which method, and its signature at this call, after solving. */
    fun method(receiver: String, name: String, vararg turbofish: String): String = method(ty(receiver), name, *turbofish)

    fun method(receiver: Ty, name: String, vararg turbofish: String): String =
        when (val found = cx.methods.lookup(receiver, name)) {
            is MethodLookupResult.Found -> {
                val callee = cx.methods.instantiate(found.pick, turbofish.map(::ty))
                cx.solve()
                describe(callee)
            }
            is MethodLookupResult.Ambiguous -> "ambiguous: " + found.candidates.joinToString { program.describe(it) }
            is MethodLookupResult.Pinned -> "pin " + found.method.name.lowercase() + found.params.joinToString(prefix = "(", postfix = ")") { show(it) } + " -> " + show(found.ret)
            MethodLookupResult.NotFound -> "not found"
            MethodLookupResult.Unknown -> "unknown receiver"
        }

    private fun describe(callee: MethodCallee): String =
        program.describe(callee.pick.method) + callee.params.joinToString(prefix = "(", postfix = ")") { show(it) } + " -> " + show(callee.ret)

    /** The impl's method that a call of a trait's method runs, as `<Type as Trait>::name`. */
    fun implMethod(goal: String, name: String): String =
        cx.solver.implMethod(traitRef(goal), name)?.let { program.describe(it) } ?: "none"

    /**
     * A chain of method calls from a value of the type [start], as `x.iter().map(f).collect()` would be
     * walked. Each call is `name(args)` or `name::<Types>(args)`, where an argument is the type of the value
     * that is passed: `|_| -> usize` is a closure, which takes its parameters from what the method expects.
     * Returns the type of the whole chain at the end of inference.
     */
    fun chain(start: String, vararg calls: String): String {
        var current = ty(start)
        for (call in calls) {
            val name = call.substringBefore('(').substringBefore("::<")
            val turbofish = call.substringBefore('(').substringAfter("::<", "").removeSuffix(">")
            val arguments = splitTopLevel(call.substringAfter('(').removeSuffix(")"))
            val found = cx.methods.lookup(current, name) as? MethodLookupResult.Found
                ?: return "`$name` on ${show(current)}: ${method(current, name)}"
            val callee = cx.methods.instantiate(found.pick, if (turbofish.isEmpty()) emptyList() else splitTopLevel(turbofish).map(::ty))
            pass(arguments, callee.params.drop(1))
            cx.solve()
            current = callee.ret
        }
        cx.finish()
        return final(current)
    }

    private fun pass(arguments: List<String>, params: List<Ty>) {
        for ((index, argument) in arguments.withIndex()) {
            val expected = params.getOrNull(index) ?: continue
            val given = ty(argument)
            if (given is Ty.Closure) {
                cx.solve()
                cx.calls.closureSignature(expected)?.let { wanted ->
                    wanted.params.forEachIndexed { i, param -> given.params.getOrNull(i)?.let { cx.unify(it, param) } }
                    cx.unify(given.ret, wanted.ret)
                }
            }
            cx.coercion.coerce(given, expected) ?: error("mismatched argument: ${show(given)} for ${show(expected)}")
        }
    }

    private fun splitTopLevel(text: String): List<String> {
        val parts = ArrayList<String>()
        var depth = 0
        var bars = 0
        var start = 0
        for ((i, c) in text.withIndex()) {
            when (c) {
                '(', '[', '<' -> depth++
                ')', ']' -> depth--
                '>' -> if (i == 0 || text[i - 1] != '-') depth--
                '|' -> bars++
                ',' -> if (depth == 0 && bars % 2 == 0) {
                    parts.add(text.substring(start, i).trim())
                    start = i + 1
                }
            }
        }
        text.substring(start).trim().takeIf { it.isNotEmpty() }?.let(parts::add)
        return parts
    }

    /** `callee(args)`: the result's type, after the arguments are passed and the goals solved. */
    fun call(callee: Ty, vararg arguments: String): String {
        val signature = cx.calls.callee(callee, arguments.size) ?: return "not callable"
        pass(arguments.asList(), signature.params)
        cx.solve()
        return show(signature.ret)
    }

    /**
     * `function(args)` where a value of type [expected] is wanted, or null for any. The expected type
     * decides a parameter that the result shares before any argument does, so that the arguments can be
     * coerced (`calls.rt`).
     */
    fun callFn(name: String, expected: String?, vararg arguments: String): String {
        val function = if ("::" in name || name[0].isUpperCase()) constructor(name) else fnItem(name)
        val signature = cx.calls.callee(function, arguments.size) ?: return "not callable"
        if (expected != null) cx.unify(signature.ret, ty(expected))
        pass(arguments.asList(), signature.params)
        cx.finish()
        return final(signature.ret)
    }

    /** A tuple struct's name, or `Enum::Variant`, as a function. */
    fun constructor(name: String): Ty =
        cx.members.instantiateFn(program.variant(name.substringBefore("::"), name.substringAfter("::")))

    /** The type of a free function's name as a value. */
    fun fnItem(name: String, vararg explicit: String): Ty = cx.members.instantiateFn(program.fn(name), explicit = explicit.map(::ty))

    /** `receiver.name`: the field's type. */
    fun field(receiver: String, name: String): String = cx.members.field(ty(receiver), name)?.let { show(it.ty) } ?: "no field"

    /** `Type::name`: what it names. */
    fun assocItem(type: String, name: String): String = when (val found = cx.members.assocItem(ty(type), name)) {
        is AssocItemResult.Found -> (found.pick.def as? TFn)?.let { program.describe(it) } ?: "${found.pick.owner}::${found.pick.def}"
        is AssocItemResult.Ambiguous -> "ambiguous: " + found.candidates.joinToString { (it.def as? TFn)?.let(program::describe) ?: it.def.toString() }
        AssocItemResult.NotFound -> "not found"
    }

    // ---- operators ----------------------------------------------------------------------------------------

    private fun op(text: String): BinaryOp = BinaryOp.entries.first { it.text == text }

    /** `left op right`: the result's type, and `via Trait::method` if the operator is overloaded. */
    fun binary(left: String, op: String, right: String): String {
        val call = cx.operators.binary(op(op), ty(left), ty(right))
        cx.solve()
        return show(call.ty) + (call.method?.let { " via ${program.describe(it)}" } ?: "")
    }

    fun assign(place: String, op: String, value: String): String {
        val call = cx.operators.assign(op(op.removeSuffix("=")), ty(place), ty(value))
        cx.solve()
        return show(call.ty) + (call.method?.let { " via ${program.describe(it)}" } ?: "")
    }

    fun unary(op: String, operand: String): String {
        val call = cx.operators.unary(if (op == "-") UnaryOp.NEG else UnaryOp.NOT, ty(operand))
        cx.solve()
        return show(call.ty) + (call.method?.let { " via ${program.describe(it)}" } ?: "")
    }

    /** `*operand`: the place's type, with `(unsized)` for a slice, text or a `dyn`. */
    fun deref(operand: String): String =
        cx.operators.deref(ty(operand))?.let { show(it.ty) + if (it.isUnsized) " (unsized)" else "" } ?: "can't dereference"

    fun index(base: String, index: String): String {
        val place = cx.operators.index(ty(base), ty(index)) ?: return "can't index"
        cx.solve()
        return show(place.ty) + if (place.isUnsized) " (unsized)" else ""
    }

    /** `&base[index]` or `&mut base[index]`. */
    fun borrowIndex(base: String, index: String, access: Access = Access.SHARED): String {
        val place = cx.operators.index(ty(base), ty(index)) ?: return "can't index"
        cx.solve()
        return cx.operators.borrow(place.ty, place.isUnsized, access)?.let(::show) ?: "can't lend"
    }

    fun question(operand: String, returned: String?): String {
        val result = cx.operators.question(ty(operand), returned?.let(::ty)) ?: return "can't try"
        cx.solve()
        return show(result)
    }

    fun forItem(iterable: String): String = cx.operators.forItem(ty(iterable)).let { cx.solve(); show(it) }

    fun awaitOutput(future: String): String = cx.operators.awaitOutput(ty(future)).let { cx.solve(); show(it) }

    /** What a value of type [from] becomes in a place of type [to]: the kind of coercion, or `mismatch`. */
    fun coerce(from: String, to: String): String = cx.coercion.coerce(ty(from), ty(to))?.name ?: "mismatch"
}
