package com.anthropic.rattle.ide.rattle.crates

import com.intellij.openapi.progress.ProcessCanceledException

internal object StarlarkNone {
    override fun toString(): String = "None"
}

/** A value that the reader could not work out: the result of a rule's own code, of a missing file, of a mistake. */
internal object StarlarkUnknown {
    override fun toString(): String = "<unknown>"
}

internal class StarlarkTuple(val items: List<Any>) {
    override fun equals(other: Any?): Boolean = other is StarlarkTuple && other.items == items
    override fun hashCode(): Int = items.hashCode()
    override fun toString(): String = items.joinToString(", ", "(", ")")
}

/**
 * What `select({...})` may give: the value of each branch, the default first. A `select` of lists is read as one
 * list with the items of every branch instead, so that a crate keeps all the dependencies that it can have.
 */
internal class StarlarkSelect(val options: List<Any>)

/** [isIncomplete] tells that a `*args` or `**kwargs` of the call was unknown, so more may have been passed. */
internal class StarlarkArguments(val positional: List<Any>, val named: Map<String, Any>, val isIncomplete: Boolean = false)

internal fun interface StarlarkCallable {
    fun call(arguments: StarlarkArguments, interpreter: StarlarkInterpreter): Any
}

/** A value with fields, like `native` or a `Label`. A field that it lacks is null. */
internal interface StarlarkObject {
    fun attribute(name: String): Any?
}

/** A value that is told the name of the global that it is assigned to, as a `rule(...)` is. */
internal interface StarlarkExported {
    fun exportedAs(name: String)
}

/** A value that `str()` and `%s` can print. */
internal interface StarlarkPrintable {
    fun print(): String
}

/** The globals of one file, and what the file's surroundings give it. [context] is for the one who runs the file. */
internal open class StarlarkModule(val context: Any? = null) {
    val globals: MutableMap<String, Any> = LinkedHashMap()

    /** The value that `load(label, symbol)` brings. */
    open fun load(label: String, symbol: String): Any = StarlarkUnknown

    /** A name that the surroundings define, like `glob`; null when they do not. */
    open fun predeclared(name: String): Any? = null

    /** The value of a name that nothing defines. */
    open fun undefined(name: String): Any = StarlarkUnknown
}

internal class StarlarkScope(val module: StarlarkModule, val parent: StarlarkScope?, variables: MutableMap<String, Any>? = null) {
    val variables: MutableMap<String, Any> = variables ?: HashMap()

    fun find(name: String): Any? {
        var scope: StarlarkScope? = this
        while (scope != null) {
            scope.variables[name]?.let { return it }
            scope = scope.parent
        }
        return null
    }
}

internal class StarlarkFunction(
    val name: String,
    val parameters: List<Parameter>,
    val body: List<StarlarkStatement>,
    val closure: StarlarkScope,
) : StarlarkCallable {
    /** [default] is null for a parameter that has none. */
    class Parameter(val name: String, val default: Any?, val stars: Int)

    override fun call(arguments: StarlarkArguments, interpreter: StarlarkInterpreter): Any = interpreter.callFunction(this, arguments)
}

/**
 * Runs the statements of a [StarlarkFile], to learn which rules a BUILD file declares and with which attributes.
 *
 * Values are Kotlin's own where they can be: String, Long, Double, Boolean, MutableList (a list) and MutableMap
 * (a dict), with [StarlarkTuple] and [StarlarkNone] for the rest. What the reader cannot work out is
 * [StarlarkUnknown], which every operation passes on instead of failing: a BUILD file that uses something unusual
 * still gives the rules that do not depend on it. Where a condition is unknown, an `if` runs both its branches and a
 * comprehension keeps the item, so that the file declares all that it may declare.
 *
 * [steps] bounds the work on one file, since a loop of a .bzl file may be long, or longer than it is in Bazel when
 * the reader takes a wrong turn.
 */
internal class StarlarkInterpreter(private var steps: Long = DEFAULT_STEPS) {
    /** Thrown when the work is more than the reader is willing to do. What the file declared until then is kept. */
    class LimitExceeded : RuntimeException("too many steps", null, false, false)

    private class Return(val value: Any) : RuntimeException(null, null, false, false)
    private class Break : RuntimeException(null, null, false, false)
    private class Continue : RuntimeException(null, null, false, false)

    private val breakSignal = Break()
    private val continueSignal = Continue()
    private var depth = 0
    private val running = ArrayList<StarlarkModule>()

    /** The module of the code that runs now: that of the function, not that of its caller. */
    val module: StarlarkModule? get() = running.lastOrNull()

    /** Runs the statements of [file] in [module]. Returns false when it gave up on the file before its end. */
    fun run(file: StarlarkFile, module: StarlarkModule): Boolean {
        val scope = StarlarkScope(module, null, module.globals)
        running += module
        try {
            for (statement in file.statements) {
                try {
                    execute(statement, scope)
                } catch (_: Return) {
                } catch (_: Break) {
                } catch (_: Continue) {
                } catch (_: LimitExceeded) {
                    return false
                } catch (e: ProcessCanceledException) {
                    throw e
                } catch (_: RuntimeException) {
                    // a mistake of the reader in one statement does not cost the file its other rules
                } catch (_: StackOverflowError) {
                    return false
                }
            }
            return true
        } finally {
            running.removeAt(running.lastIndex)
        }
    }

    fun call(callee: Any, arguments: StarlarkArguments): Any =
        if (callee is StarlarkCallable) callee.call(arguments, this) else StarlarkUnknown

    private fun step() {
        if (--steps < 0) throw LimitExceeded()
    }

    // ---- statements ----

    private fun executeAll(statements: List<StarlarkStatement>, scope: StarlarkScope) {
        for (statement in statements) execute(statement, scope)
    }

    private fun execute(statement: StarlarkStatement, scope: StarlarkScope) {
        step()
        when (statement) {
            is StarlarkExpressionStatement -> evaluate(statement.expression, scope)
            is StarlarkAssignment -> assignment(statement, scope)
            is StarlarkLoad -> for ((local, exported) in statement.symbols) {
                scope.variables[local] = scope.module.load(statement.module, exported)
            }
            is StarlarkDef -> scope.variables[statement.name] = function(statement.name, statement.parameters, statement.body, scope)
            is StarlarkIf -> {
                // A branch whose condition is unknown may run, and so may those after it.
                for ((condition, body) in statement.branches) {
                    val holds = truth(evaluate(condition, scope))
                    if (holds != false) executeAll(body, scope)
                    if (holds == true) return
                }
                statement.otherwise?.let { executeAll(it, scope) }
            }
            is StarlarkFor -> for (item in items(evaluate(statement.iterable, scope))) {
                step()
                assign(statement.variables, item, scope)
                try {
                    executeAll(statement.body, scope)
                } catch (_: Break) {
                    break
                } catch (_: Continue) {
                }
            }
            is StarlarkReturn -> throw Return(statement.value?.let { evaluate(it, scope) } ?: StarlarkNone)
            is StarlarkFlow -> when (statement.keyword) {
                "break" -> throw breakSignal
                "continue" -> throw continueSignal
            }
        }
    }

    private fun assignment(statement: StarlarkAssignment, scope: StarlarkScope) {
        val value = evaluate(statement.value, scope)
        if (statement.operator == "=") {
            assign(statement.target, value, scope)
            return
        }
        val current = evaluate(statement.target, scope)
        val operator = statement.operator.dropLast(1)
        // `+=` and `|=` change a list and a dict in place, as Starlark's do
        if (operator == "+" && isList(current) && value is List<*>) {
            asMutableList(current).addAll(asList(value))
        } else if (operator == "|" && current is MutableMap<*, *> && value is Map<*, *>) {
            asMutableMap(current).putAll(asMap(value))
        } else {
            assign(statement.target, binary(operator, current, value), scope)
        }
    }

    private fun assign(target: StarlarkExpression, value: Any, scope: StarlarkScope) {
        when (target) {
            is StarlarkName -> {
                scope.variables[target.name] = value
                if (scope.parent == null && value is StarlarkExported) value.exportedAs(target.name)
            }
            is StarlarkTupleExpression -> destructure(target.items, value, scope)
            is StarlarkListExpression -> destructure(target.items, value, scope)
            is StarlarkIndex -> {
                val container = evaluate(target.target, scope)
                val key = evaluate(target.index, scope)
                if (container is MutableMap<*, *> && isHashable(key)) {
                    asMutableMap(container)[key] = value
                } else if (isList(container) && key is Long) {
                    val list = asMutableList(container)
                    val index = if (key < 0) key + list.size else key
                    if (index in list.indices) list[index.toInt()] = value
                }
            }
            else -> {}
        }
    }

    private fun destructure(targets: List<StarlarkExpression>, value: Any, scope: StarlarkScope) {
        val items = when (value) {
            is StarlarkTuple -> value.items
            is List<*> -> asList(value)
            else -> null
        }
        for ((index, target) in targets.withIndex()) assign(target, items?.getOrNull(index) ?: StarlarkUnknown, scope)
    }

    // ---- functions ----

    private fun function(name: String, parameters: List<StarlarkParameter>, body: List<StarlarkStatement>, scope: StarlarkScope) =
        StarlarkFunction(name, parameters.map { StarlarkFunction.Parameter(it.name, it.default?.let { default -> evaluate(default, scope) }, it.stars) }, body, scope)

    fun callFunction(function: StarlarkFunction, arguments: StarlarkArguments): Any {
        if (depth >= MAX_DEPTH) return StarlarkUnknown
        val scope = StarlarkScope(function.closure.module, function.closure)
        val named = LinkedHashMap(arguments.named)
        var nextPositional = 0
        var afterStar = false
        for (parameter in function.parameters) {
            scope.variables[parameter.name] = when (parameter.stars) {
                1 -> {
                    afterStar = true
                    StarlarkTuple(arguments.positional.drop(nextPositional)).also { nextPositional = arguments.positional.size }
                }
                2 -> LinkedHashMap<Any, Any>(named)
                else -> when {
                    !afterStar && nextPositional < arguments.positional.size -> arguments.positional[nextPositional++]
                    named.containsKey(parameter.name) -> named.remove(parameter.name)!!
                    // a default that the body changes must not change for the next call
                    else -> when (val default = parameter.default) {
                        null -> StarlarkUnknown
                        is MutableMap<*, *> -> LinkedHashMap(asMap(default))
                        is List<*> -> ArrayList(asList(default))
                        else -> default
                    }
                }
            }
        }
        depth++
        running += function.closure.module
        try {
            executeAll(function.body, scope)
            return StarlarkNone
        } catch (returned: Return) {
            return returned.value
        } catch (_: Break) {
            return StarlarkNone
        } catch (_: Continue) {
            return StarlarkNone
        } finally {
            running.removeAt(running.lastIndex)
            depth--
        }
    }

    // ---- expressions ----

    fun evaluate(expression: StarlarkExpression, scope: StarlarkScope): Any {
        step()
        return when (expression) {
            is StarlarkLiteral -> expression.value
            is StarlarkName -> scope.find(expression.name)
                ?: UNIVERSE[expression.name]
                ?: scope.module.predeclared(expression.name)
                ?: scope.module.undefined(expression.name)
            is StarlarkListExpression -> expression.items.mapTo(ArrayList(expression.items.size)) { evaluate(it, scope) }
            is StarlarkTupleExpression -> StarlarkTuple(expression.items.map { evaluate(it, scope) })
            is StarlarkDictExpression -> LinkedHashMap<Any, Any>().also { dict ->
                for ((key, value) in expression.entries) {
                    val k = evaluate(key, scope)
                    val v = evaluate(value, scope)
                    if (isHashable(k)) dict[k] = v
                }
            }
            is StarlarkComprehension -> comprehension(expression, scope)
            is StarlarkCall -> {
                val callee = evaluate(expression.function, scope)
                call(callee, arguments(expression.arguments, scope))
            }
            is StarlarkAttribute -> attribute(evaluate(expression.target, scope), expression.name)
            is StarlarkIndex -> index(evaluate(expression.target, scope), evaluate(expression.index, scope))
            is StarlarkSlice -> slice(
                evaluate(expression.target, scope),
                expression.lower?.let { evaluate(it, scope) },
                expression.upper?.let { evaluate(it, scope) },
                expression.step?.let { evaluate(it, scope) },
            )
            is StarlarkUnary -> unary(expression.operator, evaluate(expression.operand, scope))
            is StarlarkBinary -> when (expression.operator) {
                "and" -> {
                    val left = evaluate(expression.left, scope)
                    when (truth(left)) {
                        true -> evaluate(expression.right, scope)
                        false -> left
                        null -> StarlarkUnknown
                    }
                }
                "or" -> {
                    val left = evaluate(expression.left, scope)
                    when (truth(left)) {
                        true -> left
                        false -> evaluate(expression.right, scope)
                        null -> StarlarkUnknown
                    }
                }
                else -> binary(expression.operator, evaluate(expression.left, scope), evaluate(expression.right, scope))
            }
            is StarlarkConditional -> when (truth(evaluate(expression.condition, scope))) {
                true -> evaluate(expression.then, scope)
                false -> evaluate(expression.otherwise, scope)
                null -> eitherOf(evaluate(expression.then, scope), evaluate(expression.otherwise, scope))
            }
            is StarlarkLambda -> function("lambda", expression.parameters, listOf(StarlarkReturn(expression.body)), scope)
        }
    }

    /** The value of `a if condition else b` when the condition is unknown: all the items, for two lists. */
    private fun eitherOf(then: Any, otherwise: Any): Any = when {
        then == otherwise -> then
        isList(then) && isList(otherwise) -> LinkedHashSet<Any>(asList(then)).apply { addAll(asList(otherwise)) }.toCollection(ArrayList())
        else -> StarlarkUnknown
    }

    private fun arguments(arguments: List<StarlarkArgument>, scope: StarlarkScope): StarlarkArguments {
        val positional = ArrayList<Any>()
        val named = LinkedHashMap<String, Any>()
        var incomplete = false
        for (argument in arguments) {
            val value = evaluate(argument.value, scope)
            when (argument.stars) {
                0 -> if (argument.name != null) named[argument.name] = value else positional += value
                1 -> when (value) {
                    is StarlarkTuple -> positional.addAll(value.items)
                    is List<*> -> positional.addAll(asList(value))
                    else -> incomplete = true
                }
                else -> if (value is Map<*, *>) {
                    for ((key, item) in value) if (key is String && item != null) named[key] = item
                } else {
                    incomplete = true
                }
            }
        }
        return StarlarkArguments(positional, named, incomplete)
    }

    private fun comprehension(expression: StarlarkComprehension, scope: StarlarkScope): Any {
        val inner = StarlarkScope(scope.module, scope)
        val list = ArrayList<Any>()
        val dict = LinkedHashMap<Any, Any>()
        fun run(index: Int) {
            if (index == expression.clauses.size) {
                if (expression.key == null) {
                    list += evaluate(expression.value, inner)
                } else {
                    val key = evaluate(expression.key, inner)
                    val value = evaluate(expression.value, inner)
                    if (isHashable(key)) dict[key] = value
                }
                return
            }
            val clause = expression.clauses[index]
            if (clause.variables == null) {
                // an item whose condition is unknown is kept: the list then has all that it may have
                if (truth(evaluate(clause.expression, inner)) != false) run(index + 1)
            } else {
                for (item in items(evaluate(clause.expression, inner))) {
                    step()
                    assign(clause.variables, item, inner)
                    run(index + 1)
                }
            }
        }
        run(0)
        return if (expression.key == null) list else dict
    }

    /** What a `for` goes over. A copy, since the body may change the list. */
    private fun items(value: Any): List<Any> = when (value) {
        is StarlarkTuple -> value.items
        is List<*> -> ArrayList(asList(value))
        is Map<*, *> -> value.keys.filterNotNull()
        else -> emptyList()
    }

    private fun attribute(target: Any, name: String): Any = when {
        target is String -> StarlarkCallable { arguments, _ -> stringMethod(target, name, arguments) }
        target is StarlarkTuple -> StarlarkUnknown
        target is MutableMap<*, *> -> StarlarkCallable { arguments, _ -> dictMethod(asMutableMap(target), name, arguments) }
        isList(target) -> StarlarkCallable { arguments, _ -> listMethod(asMutableList(target), name, arguments) }
        target is StarlarkObject -> target.attribute(name) ?: StarlarkUnknown
        else -> StarlarkUnknown
    }

    private fun index(target: Any, index: Any): Any = when {
        target is Map<*, *> -> target[index] ?: StarlarkUnknown
        index !is Long -> StarlarkUnknown
        target is String -> target.getOrNull(at(index, target.length))?.toString() ?: StarlarkUnknown
        target is StarlarkTuple -> target.items.getOrNull(at(index, target.items.size)) ?: StarlarkUnknown
        target is List<*> -> target.getOrNull(at(index, target.size)) ?: StarlarkUnknown
        else -> StarlarkUnknown
    }

    private fun at(index: Long, size: Int): Int = (if (index < 0) index + size else index).coerceIn(-1, Int.MAX_VALUE.toLong()).toInt()

    private fun slice(target: Any, lower: Any?, upper: Any?, step: Any?): Any {
        if (listOf(lower, upper, step).any { it != null && it != StarlarkNone && it !is Long }) return StarlarkUnknown
        val size = when (target) {
            is String -> target.length
            is StarlarkTuple -> target.items.size
            is List<*> -> target.size
            else -> return StarlarkUnknown
        }
        // a bound that is left out or None is null here
        val stride = step as? Long ?: 1
        val from = lower as? Long
        val to = upper as? Long
        if (stride == 0L) return StarlarkUnknown
        val indices = ArrayList<Int>()
        if (stride > 0) {
            var i = clamp(from, size, 0, 0, size)
            val end = clamp(to, size, size, 0, size)
            while (i < end) {
                indices += i
                i = (i + stride).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            }
        } else {
            var i = clamp(from, size, size - 1, -1, size - 1)
            val end = clamp(to, size, -1, -1, size - 1)
            while (i > end) {
                indices += i
                i = (i + stride).coerceAtLeast(-1).toInt()
            }
        }
        return when (target) {
            is String -> buildString { for (i in indices) append(target[i]) }
            is StarlarkTuple -> StarlarkTuple(indices.map { target.items[it] })
            else -> indices.mapTo(ArrayList()) { (target as List<*>)[it]!! }
        }
    }

    private fun clamp(bound: Long?, size: Int, default: Int, low: Int, high: Int): Int {
        if (bound == null) return default
        val index = if (bound < 0) bound + size else bound
        return index.coerceIn(low.toLong(), high.toLong()).toInt()
    }

    private fun unary(operator: String, operand: Any): Any = when (operator) {
        "not" -> truth(operand)?.not() ?: StarlarkUnknown
        "-" -> when (operand) {
            is Long -> -operand
            is Double -> -operand
            else -> StarlarkUnknown
        }
        "+" -> if (operand is Long || operand is Double) operand else StarlarkUnknown
        "~" -> if (operand is Long) operand.inv() else StarlarkUnknown
        else -> StarlarkUnknown
    }

    private fun binary(operator: String, left: Any, right: Any): Any = when (operator) {
        "==" -> if (isUncertain(left) || isUncertain(right)) StarlarkUnknown else left == right
        "!=" -> if (isUncertain(left) || isUncertain(right)) StarlarkUnknown else left != right
        "<" -> compare(left, right)?.let { it < 0 } ?: StarlarkUnknown
        "<=" -> compare(left, right)?.let { it <= 0 } ?: StarlarkUnknown
        ">" -> compare(left, right)?.let { it > 0 } ?: StarlarkUnknown
        ">=" -> compare(left, right)?.let { it >= 0 } ?: StarlarkUnknown
        "in" -> contains(right, left) ?: StarlarkUnknown
        "not in" -> contains(right, left)?.not() ?: StarlarkUnknown
        "+" -> when {
            left is Long && right is Long -> left + right
            left is String && right is String -> left + right
            left is StarlarkTuple && right is StarlarkTuple -> StarlarkTuple(left.items + right.items)
            // `KNOWN + unknown` keeps what is known: a crate with some of its dependencies is better than none
            isList(left) && isList(right) -> ArrayList(asList(left)).apply { addAll(asList(right)) }
            isList(left) && isUncertain(right) -> ArrayList(asList(left))
            isUncertain(left) && isList(right) -> ArrayList(asList(right))
            left is Number && right is Number -> left.toDouble() + right.toDouble()
            else -> StarlarkUnknown
        }
        "-" -> when {
            left is Long && right is Long -> left - right
            left is Number && right is Number -> left.toDouble() - right.toDouble()
            else -> StarlarkUnknown
        }
        "*" -> when {
            left is Long && right is Long -> left * right
            left is String && right is Long -> repeat(left.length, right)?.let { left.repeat(it) } ?: StarlarkUnknown
            left is Long && right is String -> repeat(right.length, left)?.let { right.repeat(it) } ?: StarlarkUnknown
            isList(left) && right is Long -> repeat((left as List<*>).size, right)?.let { times ->
                ArrayList<Any>().apply { repeat(times) { addAll(asList(left)) } }
            } ?: StarlarkUnknown
            left is Number && right is Number -> left.toDouble() * right.toDouble()
            else -> StarlarkUnknown
        }
        "/" -> if (left is Number && right is Number && right.toDouble() != 0.0) left.toDouble() / right.toDouble() else StarlarkUnknown
        "//" -> if (left is Long && right is Long && right != 0L) Math.floorDiv(left, right) else StarlarkUnknown
        "%" -> when {
            left is Long && right is Long && right != 0L -> Math.floorMod(left, right)
            left is String -> format(left, right)
            else -> StarlarkUnknown
        }
        "|" -> when {
            left is Long && right is Long -> left or right
            left is Map<*, *> && right is Map<*, *> -> LinkedHashMap<Any, Any>(asMap(left)).apply { putAll(asMap(right)) }
            else -> StarlarkUnknown
        }
        "&" -> if (left is Long && right is Long) left and right else StarlarkUnknown
        "^" -> if (left is Long && right is Long) left xor right else StarlarkUnknown
        "<<" -> if (left is Long && right is Long && right in 0..62) left shl right.toInt() else StarlarkUnknown
        ">>" -> if (left is Long && right is Long && right in 0..63) left shr right.toInt() else StarlarkUnknown
        else -> StarlarkUnknown
    }

    /** How many times a sequence of [size] can be repeated, or null when that would be too large to be meant. */
    private fun repeat(size: Int, times: Long): Int? =
        if (times <= 0) 0 else if (size.toLong() * times > MAX_SIZE) null else times.toInt()

    private fun compare(left: Any, right: Any): Int? = when {
        left is Long && right is Long -> left.compareTo(right)
        left is Number && right is Number -> left.toDouble().compareTo(right.toDouble())
        left is String && right is String -> left.compareTo(right)
        left is Boolean && right is Boolean -> left.compareTo(right)
        left is StarlarkTuple && right is StarlarkTuple -> compareAll(left.items, right.items)
        isList(left) && isList(right) -> compareAll(asList(left), asList(right))
        else -> null
    }

    private fun compareAll(left: List<Any>, right: List<Any>): Int? {
        for (index in 0 until minOf(left.size, right.size)) {
            val order = compare(left[index], right[index]) ?: return null
            if (order != 0) return order
        }
        return left.size.compareTo(right.size)
    }

    private fun contains(container: Any, item: Any): Boolean? = when {
        isUncertain(item) -> null
        container is String -> (item as? String)?.let { container.contains(it) }
        container is StarlarkTuple -> if (container.items.any(::isUncertain)) null else item in container.items
        container is Map<*, *> -> container.containsKey(item)
        container is List<*> -> if (container.any { it == null || isUncertain(it) } && item !in container) null else item in container
        else -> null
    }

    /** `"%s and %d" % (a, b)` */
    private fun format(format: String, argument: Any): Any {
        val arguments = if (argument is StarlarkTuple) argument.items else listOf(argument)
        var next = 0
        val result = StringBuilder()
        var i = 0
        while (i < format.length) {
            val c = format[i]
            if (c != '%' || i + 1 >= format.length) {
                result.append(c)
                i++
                continue
            }
            val conversion = format[i + 1]
            i += 2
            if (conversion == '%') {
                result.append('%')
                continue
            }
            val value = arguments.getOrNull(next++) ?: return StarlarkUnknown
            when (conversion) {
                's' -> result.append(text(value) ?: return StarlarkUnknown)
                'r' -> result.append(repr(value) ?: return StarlarkUnknown)
                'd', 'i' -> result.append((value as? Long) ?: return StarlarkUnknown)
                'x' -> result.append(((value as? Long) ?: return StarlarkUnknown).toString(16))
                'X' -> result.append(((value as? Long) ?: return StarlarkUnknown).toString(16).uppercase())
                'o' -> result.append(((value as? Long) ?: return StarlarkUnknown).toString(8))
                else -> return StarlarkUnknown
            }
        }
        return result.toString()
    }

    // ---- methods ----

    private fun stringMethod(self: String, name: String, arguments: StarlarkArguments): Any {
        val first = arguments.positional.getOrNull(0)
        val second = arguments.positional.getOrNull(1)
        if (arguments.positional.any(::isUncertain) || arguments.named.values.any(::isUncertain)) return StarlarkUnknown
        return when (name) {
            "format" -> formatBraces(self, arguments)
            "join" -> {
                val parts = (first as? StarlarkTuple)?.items ?: (first as? List<*>) ?: return StarlarkUnknown
                if (parts.all { it is String }) parts.joinToString(self) else StarlarkUnknown
            }
            "split", "rsplit" -> {
                val limit = ((second ?: arguments.named["maxsplit"]) as? Long)?.toInt() ?: -1
                when (val separator = first ?: arguments.named["sep"]) {
                    null, StarlarkNone -> self.trim().split(WHITESPACE).filter { it.isNotEmpty() }.toCollection(ArrayList<Any>())
                    is String -> when {
                        separator.isEmpty() -> StarlarkUnknown
                        limit < 0 -> self.split(separator).toCollection(ArrayList<Any>())
                        name == "split" -> self.split(separator, limit = limit + 1).toCollection(ArrayList<Any>())
                        else -> splitFromEnd(self, separator, limit)
                    }
                    else -> StarlarkUnknown
                }
            }
            "splitlines" -> self.lines().let { if (it.lastOrNull() == "") it.dropLast(1) else it }.toCollection(ArrayList<Any>())
            "partition" -> (first as? String)?.takeIf { it.isNotEmpty() }?.let { separator ->
                val at = self.indexOf(separator)
                if (at < 0) StarlarkTuple(listOf(self, "", "")) else StarlarkTuple(listOf(self.substring(0, at), separator, self.substring(at + separator.length)))
            } ?: StarlarkUnknown
            "rpartition" -> (first as? String)?.takeIf { it.isNotEmpty() }?.let { separator ->
                val at = self.lastIndexOf(separator)
                if (at < 0) StarlarkTuple(listOf("", "", self)) else StarlarkTuple(listOf(self.substring(0, at), separator, self.substring(at + separator.length)))
            } ?: StarlarkUnknown
            "replace" -> if (first is String && second is String) {
                val count = (arguments.positional.getOrNull(2) as? Long)?.toInt() ?: -1
                if (count < 0) self.replace(first, second) else replaceSome(self, first, second, count)
            } else {
                StarlarkUnknown
            }
            "startswith" -> affixes(first)?.any { self.startsWith(it) } ?: StarlarkUnknown
            "endswith" -> affixes(first)?.any { self.endsWith(it) } ?: StarlarkUnknown
            "removeprefix" -> (first as? String)?.let { self.removePrefix(it) } ?: StarlarkUnknown
            "removesuffix" -> (first as? String)?.let { self.removeSuffix(it) } ?: StarlarkUnknown
            "strip" -> strip(self, first, start = true, end = true)
            "lstrip" -> strip(self, first, start = true, end = false)
            "rstrip" -> strip(self, first, start = false, end = true)
            "upper" -> self.uppercase()
            "lower" -> self.lowercase()
            "capitalize" -> self.lowercase().replaceFirstChar { it.uppercase() }
            "title" -> buildString {
                var startOfWord = true
                for (c in self) {
                    append(if (startOfWord) c.uppercaseChar() else c.lowercaseChar())
                    startOfWord = !c.isLetter()
                }
            }
            "find" -> (first as? String)?.let { self.indexOf(it).toLong() } ?: StarlarkUnknown
            "rfind" -> (first as? String)?.let { self.lastIndexOf(it).toLong() } ?: StarlarkUnknown
            "index" -> (first as? String)?.let { self.indexOf(it) }?.takeIf { it >= 0 }?.toLong() ?: StarlarkUnknown
            "rindex" -> (first as? String)?.let { self.lastIndexOf(it) }?.takeIf { it >= 0 }?.toLong() ?: StarlarkUnknown
            "count" -> (first as? String)?.takeIf { it.isNotEmpty() }?.let { part ->
                var count = 0L
                var from = self.indexOf(part)
                while (from >= 0) {
                    count++
                    from = self.indexOf(part, from + part.length)
                }
                count
            } ?: StarlarkUnknown
            "isdigit" -> self.isNotEmpty() && self.all { it.isDigit() }
            "isalpha" -> self.isNotEmpty() && self.all { it.isLetter() }
            "isalnum" -> self.isNotEmpty() && self.all { it.isLetterOrDigit() }
            "isspace" -> self.isNotEmpty() && self.all { it.isWhitespace() }
            "islower" -> self.any { it.isLetter() } && self == self.lowercase()
            "isupper" -> self.any { it.isLetter() } && self == self.uppercase()
            "elems" -> self.mapTo(ArrayList<Any>()) { it.toString() }
            else -> StarlarkUnknown
        }
    }

    private fun affixes(value: Any?): List<String>? = when (value) {
        is String -> listOf(value)
        is StarlarkTuple -> value.items.map { it as? String ?: return null }
        else -> null
    }

    private fun strip(self: String, characters: Any?, start: Boolean, end: Boolean): Any {
        val strips: (Char) -> Boolean = when (characters) {
            null, StarlarkNone -> { c -> c.isWhitespace() }
            is String -> { c -> c in characters }
            else -> return StarlarkUnknown
        }
        var from = 0
        var to = self.length
        if (start) while (from < to && strips(self[from])) from++
        if (end) while (to > from && strips(self[to - 1])) to--
        return self.substring(from, to)
    }

    private fun splitFromEnd(self: String, separator: String, limit: Int): Any {
        val parts = ArrayList<Any>()
        var end = self.length
        while (parts.size < limit) {
            val at = self.lastIndexOf(separator, end - separator.length)
            if (at < 0 || end - separator.length < 0) break
            parts += self.substring(at + separator.length, end)
            end = at
        }
        parts += self.substring(0, end)
        parts.reverse()
        return parts
    }

    private fun replaceSome(self: String, old: String, new: String, count: Int): String {
        if (old.isEmpty()) return self
        val result = StringBuilder()
        var from = 0
        var done = 0
        while (done < count) {
            val at = self.indexOf(old, from)
            if (at < 0) break
            result.append(self, from, at).append(new)
            from = at + old.length
            done++
        }
        return result.append(self, from, self.length).toString()
    }

    /** `"{} and {name} and {0}".format(...)` */
    private fun formatBraces(format: String, arguments: StarlarkArguments): Any {
        val result = StringBuilder()
        var next = 0
        var i = 0
        while (i < format.length) {
            val c = format[i]
            if ((c == '{' || c == '}') && i + 1 < format.length && format[i + 1] == c) {
                result.append(c)
                i += 2
                continue
            }
            if (c != '{') {
                result.append(c)
                i++
                continue
            }
            val end = format.indexOf('}', i)
            if (end < 0) return StarlarkUnknown
            val field = format.substring(i + 1, end).substringBefore('!').substringBefore(':')
            val value = when {
                field.isEmpty() -> arguments.positional.getOrNull(next++)
                field.all { it.isDigit() } -> arguments.positional.getOrNull(field.toIntOrNull() ?: -1)
                else -> arguments.named[field]
            } ?: return StarlarkUnknown
            result.append(text(value) ?: return StarlarkUnknown)
            i = end + 1
        }
        return result.toString()
    }

    private fun listMethod(self: MutableList<Any>, name: String, arguments: StarlarkArguments): Any {
        val first = arguments.positional.getOrNull(0)
        return when (name) {
            "append" -> {
                if (first != null && self.size < MAX_SIZE) self += first
                StarlarkNone
            }
            "extend" -> {
                if (self.size < MAX_SIZE) self.addAll(items(first ?: StarlarkNone))
                StarlarkNone
            }
            "insert" -> {
                val value = arguments.positional.getOrNull(1)
                if (first is Long && value != null && self.size < MAX_SIZE) {
                    self.add((if (first < 0) first + self.size else first).coerceIn(0, self.size.toLong()).toInt(), value)
                }
                StarlarkNone
            }
            "pop" -> {
                val index = at((first as? Long) ?: -1, self.size)
                if (index in self.indices) self.removeAt(index) else StarlarkUnknown
            }
            "remove" -> {
                if (first != null) self.remove(first)
                StarlarkNone
            }
            "index" -> first?.let { self.indexOf(it) }?.takeIf { it >= 0 }?.toLong() ?: StarlarkUnknown
            "clear" -> {
                self.clear()
                StarlarkNone
            }
            else -> StarlarkUnknown
        }
    }

    private fun dictMethod(self: MutableMap<Any, Any>, name: String, arguments: StarlarkArguments): Any {
        val key = arguments.positional.getOrNull(0)
        val default = arguments.positional.getOrNull(1) ?: arguments.named["default"]
        return when (name) {
            "get" -> if (key == null || isUncertain(key)) StarlarkUnknown else self[key] ?: default ?: StarlarkNone
            "items" -> self.entries.mapTo(ArrayList<Any>()) { StarlarkTuple(listOf(it.key, it.value)) }
            "keys" -> ArrayList(self.keys)
            "values" -> ArrayList(self.values)
            "pop" -> if (key == null || isUncertain(key)) StarlarkUnknown else self.remove(key) ?: default ?: StarlarkUnknown
            "popitem" -> self.entries.lastOrNull()?.let { entry ->
                StarlarkTuple(listOf(entry.key, entry.value)).also { self.remove(entry.key) }
            } ?: StarlarkUnknown
            "setdefault" -> when {
                key == null || !isHashable(key) -> StarlarkUnknown
                else -> self.getOrPut(key) { default ?: StarlarkNone }
            }
            "update" -> {
                when (key) {
                    is Map<*, *> -> self.putAll(asMap(key))
                    is List<*> -> for (pair in key) {
                        val items = (pair as? StarlarkTuple)?.items ?: (pair as? List<*>)
                        val k = items?.getOrNull(0)
                        val v = items?.getOrNull(1)
                        if (k != null && v != null && isHashable(k)) self[k] = v
                    }
                    else -> {}
                }
                self.putAll(arguments.named)
                StarlarkNone
            }
            "clear" -> {
                self.clear()
                StarlarkNone
            }
            else -> StarlarkUnknown
        }
    }

    companion object {
        const val DEFAULT_STEPS = 2_000_000L
        private const val MAX_DEPTH = 40

        /** No list or string that a BUILD file means is longer than this. */
        private const val MAX_SIZE = 1_000_000
        private val WHITESPACE = Regex("\\s+")

        /** Null when the value is unknown. */
        fun truth(value: Any): Boolean? = when (value) {
            is Boolean -> value
            StarlarkNone -> false
            is Long -> value != 0L
            is Double -> value != 0.0
            is String -> value.isNotEmpty()
            is StarlarkTuple -> value.items.isNotEmpty()
            is List<*> -> value.isNotEmpty()
            is Map<*, *> -> value.isNotEmpty()
            StarlarkUnknown -> null
            is StarlarkSelect -> null
            else -> true
        }

        private fun isUncertain(value: Any?): Boolean = value === StarlarkUnknown || value is StarlarkSelect

        private fun isList(value: Any?): Boolean = value is MutableList<*>

        private fun isHashable(value: Any): Boolean = !isUncertain(value) && value !is List<*> && value !is Map<*, *>

        @Suppress("UNCHECKED_CAST")
        private fun asMutableList(value: Any): MutableList<Any> = value as MutableList<Any>

        @Suppress("UNCHECKED_CAST")
        private fun asMutableMap(value: Any): MutableMap<Any, Any> = value as MutableMap<Any, Any>

        @Suppress("UNCHECKED_CAST")
        private fun asList(value: Any): List<Any> = value as List<Any>

        @Suppress("UNCHECKED_CAST")
        private fun asMap(value: Any): Map<Any, Any> = value as Map<Any, Any>

        /** What `str(value)` gives, or null when a part of the value is unknown. */
        fun text(value: Any): String? = if (value is String) value else repr(value)

        fun repr(value: Any): String? = when (value) {
            is String -> buildString {
                append('"')
                for (c in value) {
                    when (c) {
                        '"' -> append("\\\"")
                        '\\' -> append("\\\\")
                        '\n' -> append("\\n")
                        '\t' -> append("\\t")
                        else -> append(c)
                    }
                }
                append('"')
            }
            is Long -> value.toString()
            is Double -> value.toString()
            is Boolean -> if (value) "True" else "False"
            StarlarkNone -> "None"
            is StarlarkTuple -> value.items.map { repr(it) ?: return null }.let { parts ->
                if (parts.size == 1) "(${parts[0]},)" else parts.joinToString(", ", "(", ")")
            }
            is List<*> -> value.map { repr(it ?: return null) ?: return null }.joinToString(", ", "[", "]")
            is Map<*, *> -> value.entries.map { (k, v) -> "${repr(k ?: return null) ?: return null}: ${repr(v ?: return null) ?: return null}" }
                .joinToString(", ", "{", "}")
            is StarlarkPrintable -> value.print()
            else -> null
        }

        private fun builtin(body: (StarlarkArguments) -> Any): StarlarkCallable = StarlarkCallable { arguments, _ -> body(arguments) }

        private fun sequence(value: Any?): List<Any>? = when (value) {
            is StarlarkTuple -> value.items
            is List<*> -> asList(value)
            is Map<*, *> -> value.keys.filterNotNull()
            else -> null
        }

        private fun sorted(items: List<Any>, reverse: Boolean): Any {
            if (items.any(::isUncertain)) return StarlarkUnknown
            val result = ArrayList(items)
            try {
                result.sortWith { a, b -> compareForSort(a, b) }
            } catch (_: IllegalArgumentException) {
                return StarlarkUnknown
            }
            if (reverse) result.reverse()
            return result
        }

        private fun compareForSort(a: Any, b: Any): Int = when {
            a is Long && b is Long -> a.compareTo(b)
            a is String && b is String -> a.compareTo(b)
            a is Boolean && b is Boolean -> a.compareTo(b)
            a is StarlarkTuple && b is StarlarkTuple -> {
                var order = 0
                for (index in 0 until minOf(a.items.size, b.items.size)) {
                    order = compareForSort(a.items[index], b.items[index])
                    if (order != 0) break
                }
                if (order != 0) order else a.items.size.compareTo(b.items.size)
            }
            else -> throw IllegalArgumentException()
        }

        /** The functions that every Starlark file has. */
        private val UNIVERSE: Map<String, Any> = mapOf(
            "len" to builtin { arguments ->
                when (val value = arguments.positional.firstOrNull()) {
                    is String -> value.length.toLong()
                    is StarlarkTuple -> value.items.size.toLong()
                    is List<*> -> value.size.toLong()
                    is Map<*, *> -> value.size.toLong()
                    else -> StarlarkUnknown
                }
            },
            "str" to builtin { arguments -> arguments.positional.firstOrNull()?.let(::text) ?: StarlarkUnknown },
            "repr" to builtin { arguments -> arguments.positional.firstOrNull()?.let(::repr) ?: StarlarkUnknown },
            "int" to builtin { arguments ->
                when (val value = arguments.positional.firstOrNull()) {
                    is Long -> value
                    is Boolean -> if (value) 1L else 0L
                    is Double -> value.toLong()
                    is String -> value.trim().toLongOrNull(((arguments.positional.getOrNull(1) ?: arguments.named["base"]) as? Long)?.toInt()?.takeIf { it in 2..36 } ?: 10)
                        ?: StarlarkUnknown
                    else -> StarlarkUnknown
                }
            },
            "bool" to builtin { arguments -> arguments.positional.firstOrNull()?.let(::truth) ?: (if (arguments.positional.isEmpty()) false else StarlarkUnknown) },
            "list" to builtin { arguments ->
                if (arguments.positional.isEmpty()) ArrayList<Any>() else sequence(arguments.positional[0])?.let { ArrayList(it) } ?: StarlarkUnknown
            },
            "tuple" to builtin { arguments ->
                if (arguments.positional.isEmpty()) StarlarkTuple(emptyList()) else sequence(arguments.positional[0])?.let { StarlarkTuple(ArrayList(it)) } ?: StarlarkUnknown
            },
            "dict" to builtin { arguments ->
                val result = LinkedHashMap<Any, Any>()
                when (val first = arguments.positional.firstOrNull()) {
                    null -> {}
                    is Map<*, *> -> result.putAll(asMap(first))
                    else -> for (pair in sequence(first) ?: return@builtin StarlarkUnknown) {
                        val items = sequence(pair) ?: return@builtin StarlarkUnknown
                        if (items.size == 2 && isHashable(items[0])) result[items[0]] = items[1]
                    }
                }
                result.putAll(arguments.named)
                result
            },
            "range" to builtin { arguments ->
                val bounds = arguments.positional.map { it as? Long ?: return@builtin StarlarkUnknown }
                val (start, stop, step) = when (bounds.size) {
                    1 -> Triple(0L, bounds[0], 1L)
                    2 -> Triple(bounds[0], bounds[1], 1L)
                    3 -> Triple(bounds[0], bounds[1], bounds[2])
                    else -> return@builtin StarlarkUnknown
                }
                if (step == 0L) return@builtin StarlarkUnknown
                val result = ArrayList<Any>()
                var value = start
                while (if (step > 0) value < stop else value > stop) {
                    if (result.size >= MAX_SIZE) return@builtin StarlarkUnknown
                    result += value
                    value += step
                }
                result
            },
            "sorted" to builtin { arguments ->
                sequence(arguments.positional.firstOrNull())?.let { sorted(it, arguments.named["reverse"] == true) } ?: StarlarkUnknown
            },
            "reversed" to builtin { arguments -> sequence(arguments.positional.firstOrNull())?.let { ArrayList(it.asReversed()) } ?: StarlarkUnknown },
            "enumerate" to builtin { arguments ->
                val start = ((arguments.positional.getOrNull(1) ?: arguments.named["start"]) as? Long) ?: 0L
                sequence(arguments.positional.firstOrNull())?.mapIndexedTo(ArrayList<Any>()) { index, item -> StarlarkTuple(listOf(start + index, item)) }
                    ?: StarlarkUnknown
            },
            "zip" to builtin { arguments ->
                val lists = arguments.positional.map { sequence(it) ?: return@builtin StarlarkUnknown }
                val size = lists.minOfOrNull { it.size } ?: 0
                (0 until size).mapTo(ArrayList<Any>()) { index -> StarlarkTuple(lists.map { it[index] }) }
            },
            "any" to builtin { arguments ->
                val truths = sequence(arguments.positional.firstOrNull())?.map(::truth) ?: return@builtin StarlarkUnknown
                if (truths.any { it == true }) true else if (truths.any { it == null }) StarlarkUnknown else false
            },
            "all" to builtin { arguments ->
                val truths = sequence(arguments.positional.firstOrNull())?.map(::truth) ?: return@builtin StarlarkUnknown
                if (truths.any { it == false }) false else if (truths.any { it == null }) StarlarkUnknown else true
            },
            "min" to builtin { arguments -> extreme(arguments, first = true) },
            "max" to builtin { arguments -> extreme(arguments, first = false) },
            "abs" to builtin { arguments ->
                when (val value = arguments.positional.firstOrNull()) {
                    is Long -> Math.abs(value)
                    is Double -> Math.abs(value)
                    else -> StarlarkUnknown
                }
            },
            "type" to builtin { arguments ->
                when (arguments.positional.firstOrNull()) {
                    is String -> "string"
                    is Long -> "int"
                    is Double -> "float"
                    is Boolean -> "bool"
                    StarlarkNone -> "NoneType"
                    is StarlarkTuple -> "tuple"
                    is List<*> -> "list"
                    is Map<*, *> -> "dict"
                    is StarlarkFunction -> "function"
                    else -> StarlarkUnknown
                }
            },
            "hasattr" to builtin { arguments ->
                val target = arguments.positional.getOrNull(0)
                val name = arguments.positional.getOrNull(1) as? String
                if (target is StarlarkObject && name != null) target.attribute(name) != null else StarlarkUnknown
            },
            "getattr" to builtin { arguments ->
                val target = arguments.positional.getOrNull(0)
                val name = arguments.positional.getOrNull(1) as? String
                val default = arguments.positional.getOrNull(2)
                if (target is StarlarkObject && name != null) target.attribute(name) ?: default ?: StarlarkUnknown else StarlarkUnknown
            },
            // A failure in Bazel may be a wrong turn of the reader, so the file goes on.
            "fail" to builtin { StarlarkNone },
            "print" to builtin { StarlarkNone },
        )

        private fun extreme(arguments: StarlarkArguments, first: Boolean): Any {
            val items = if (arguments.positional.size == 1) sequence(arguments.positional[0]) else arguments.positional
            val ordered = sorted(items ?: return StarlarkUnknown, reverse = false) as? List<*> ?: return StarlarkUnknown
            return (if (first) ordered.firstOrNull() else ordered.lastOrNull()) ?: StarlarkUnknown
        }
    }
}
