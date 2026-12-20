package com.anthropic.rattle.ide.rattle.resolve

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.anthropic.rattle.ide.rattle.psi.*
import com.intellij.openapi.util.Key
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.CachedValue
import com.intellij.psi.util.PsiModificationTracker

/**
 * Receives the declarations that are seen at a place, the nearest first. A declaration is a
 * [RattleNamedElement] (a binding, `self`, a generic parameter, a label, an item of a block) or the
 * [RattleUseTree] of an import in a block, under the name that it brings. Returns false to stop the walk.
 */
fun interface RattleScopeProcessor {
    fun process(name: String, declaration: PsiElement): Boolean
}

/**
 * The lexical scopes of Rattle: what the text around a place declares for it, up to the module that holds it.
 * The items of the module itself, its imports and what lies beyond them are not lexical; `RattleResolver` goes on
 * from there.
 *
 * The rules:
 * - a `let` binds after its statement: its own value, its type and its `else` block do not see its names;
 * - `if let` and `while let` bind in the block, and in the conditions after them in an `&&` chain;
 * - a match arm binds in its guard and its value, a `for` in its block, a closure in its value;
 * - a function binds its parameters and `self` in its clauses and its body;
 * - the generic parameters of an item are seen in all of it, also in the items of an `impl` or a `trait`;
 * - the items and imports of a block are seen in all of the block, before and after their place;
 * - an item in a block sees the items of the blocks around it, but not their locals, labels or generic parameters;
 * - a label is seen in its loop or block, up to the closure, `async` block or function around the place.
 *
 * A name that a pattern takes from a constant ([RattlePatBinding.isConstantLike]) is not a declaration.
 *
 * Macros (`compiler/typeck/src/checker.rt`, `spells` and `is_captured`; `Origin` of `compiler/syntax/src/tokens.rt`):
 * - a walk that leaves the text of an expansion goes on in the code around the call;
 * - a `let` and an item that a macro call among statements expands to are seen as if they stood in its place;
 * - a variable or a label is seen only by a name of the same origin: "a name that a macro wrote differs from
 *   its caller's by its mark". What a macro copied from its arguments is the caller's; what its rules wrote is
 *   its own, and each use of the macro has its own. A macro that is defined in a body also sees, from its rules,
 *   the variables and labels that are declared before its definition;
 * - items, generic parameters and `self` have no such mark: a macro and its caller name them alike.
 */
object RattleScopes {
    /**
     * The name under which a `use path::*` of a block is offered, after the items and the other imports of the
     * block: what it brings is not listed, the one who looks for a name asks the module that it opens.
     */
    const val GLOB = "*"

    /** Walks the scopes around [place]. Returns false if [processor] stopped the walk. */
    fun processDeclarations(place: PsiElement, processor: RattleScopeProcessor): Boolean = processDeclarations(place, false, true, processor)

    /**
     * The same walk; with [itemsOnly] it offers only the items and the imports of the blocks around [place], and
     * no binding, parameter, generic parameter or label.
     */
    fun processDeclarations(place: PsiElement, itemsOnly: Boolean, processor: RattleScopeProcessor): Boolean =
        processDeclarations(place, itemsOnly, true, processor)

    /**
     * The same walk; without [throughMacros] the macro calls that stand among the statements of the blocks are
     * not expanded, so what they declare is not offered. The search for the macro of a call asks for that: a
     * call cannot wait for the expansions of the calls around it.
     */
    internal fun processDeclarations(place: PsiElement, itemsOnly: Boolean, throughMacros: Boolean, processor: RattleScopeProcessor): Boolean =
        processDeclarations(place, itemsOnly, throughMacros, false, null, processor)

    /**
     * The same walk; with [pastItems] the variables and the generic parameters outside an item of a block are
     * offered to the code of that item too. It cannot use them, but they hide what lies beyond them. With
     * [name], only the items and the imports of blocks that have this name are offered, and the globs: a block
     * keeps its items by name, so that a search for one name does not read every statement of a long body.
     */
    internal fun processDeclarations(
        place: PsiElement,
        itemsOnly: Boolean,
        throughMacros: Boolean,
        pastItems: Boolean,
        name: String?,
        processor: RattleScopeProcessor,
    ): Boolean {
        var child = place
        var seesLocals = !itemsOnly
        var seesLabels = !itemsOnly
        var seesGenerics = !itemsOnly
        val hygiene = if (itemsOnly) null else Hygiene.of(place)
        while (true) {
            val scope = child.parent ?: return true
            if (scope is PsiFile) {
                // out of the text of an expansion, into the code around the call
                child = (scope as? RattleFile)?.expansionContext ?: return true
                continue
            }
            if ((scope.parent as? RattleFile)?.expansionWrapper === scope) {
                // the item that gives the text of an expansion its place is no part of the program
                child = scope
                continue
            }
            when (scope) {
                is RattleBlock -> {
                    if (seesLocals) {
                        var statement = child.prevSibling
                        while (statement != null) {
                            when (statement) {
                                is RattleLetStmt -> if (!offerBindings(statement.pat, processor, hygiene)) return false
                                is RattleExprStmt -> if (throughMacros && !offerLetsOfMacro(statement, processor, hygiene, 0)) return false
                            }
                            statement = statement.prevSibling
                        }
                    }
                    if (!offerItems(scope, processor, throughMacros, name)) return false
                    if (child is RattleItem) {
                        seesLabels = false
                        if (!pastItems) {
                            seesLocals = false
                            seesGenerics = false
                        }
                    }
                }
                is RattleBinaryExpr -> {
                    // `let Some(x) = a && x > 0`: the right side of `&&` sees what the left side binds
                    if (seesLocals && scope.operatorType == RattleTokenTypes.AND_AND && child != scope.left &&
                        !offerLetChain(scope.left, processor, hygiene)
                    ) {
                        return false
                    }
                }
                is RattleIfExpr -> {
                    if (seesLocals && child is RattleBlock && !offerLetChain(scope.condition, processor, hygiene)) return false
                }
                is RattleWhileExpr -> {
                    if (seesLocals && child is RattleBlock && !offerLetChain(scope.condition, processor, hygiene)) return false
                    if (seesLabels && !offerLabel(scope, child, processor, hygiene)) return false
                }
                is RattleMatchArm -> {
                    if (seesLocals && child != scope.pat && child !is RattleAttribute) {
                        if (child is RattleExpr && !offerLetChain(scope.guard?.expr, processor, hygiene)) return false
                        if (!offerBindings(scope.pat, processor, hygiene)) return false
                    }
                }
                is RattleForExpr -> {
                    if (seesLocals && child is RattleBlock && !offerBindings(scope.pat, processor, hygiene)) return false
                    if (seesLabels && !offerLabel(scope, child, processor, hygiene)) return false
                }
                is RattleLoopExpr -> if (seesLabels && !offerLabel(scope, child, processor, hygiene)) return false
                is RattleBlockExpr -> {
                    if (seesLabels && !offerLabel(scope, child, processor, hygiene)) return false
                    // `break` cannot leave an `async` block
                    if (scope.isAsync) seesLabels = false
                }
                is RattleClosureExpr -> {
                    if (seesLocals && child !is RattleValueParamList && child !is RattleAttribute) {
                        for (param in scope.valueParams) if (!offerBindings(param.pat, processor, hygiene)) return false
                    }
                    seesLabels = false
                }
                is RattleFnItem -> {
                    if (seesLocals && (child is RattleBlock || child is RattleContractClause)) {
                        for (param in scope.valueParams) if (!offerBindings(param.pat, processor, hygiene)) return false
                        val self = scope.selfParam
                        if (self != null && !processor.process("self", self)) return false
                    }
                    if (seesGenerics && !offerGenerics(scope, processor)) return false
                    if (!pastItems) seesLocals = false
                    seesLabels = false
                }
                is RattleGenericDeclaration -> if (seesGenerics && !offerGenerics(scope, processor)) return false
                // `for<'a> Fn(&'a T)`: the lifetimes are seen in what follows the `for<..>`
                is RattleTypeBound -> if (!offerForLifetimes(scope.forLifetimes, child, processor)) return false
                is RattleFnPtrType -> if (!offerForLifetimes(scope.forLifetimes, child, processor)) return false
                is RattleWherePred -> if (!offerForLifetimes(scope.forLifetimes, child, processor)) return false
                // a module starts afresh: it sees nothing of the code around it
                is RattleModItem -> return true
            }
            child = scope
        }
    }

    /** The innermost item of a block that [place] is in, or null: an item, an `impl` or a module that a body declares. */
    internal fun localItemAround(place: PsiElement): PsiElement? {
        var current: PsiElement? = place.parent
        while (current != null) {
            if (current is PsiFile) {
                current = (current as? RattleFile)?.expansionContext
                continue
            }
            if (current is RattleItem && current.parent is RattleBlock && (current.containingFile as? RattleFile)?.expansionWrapper !== current) return current
            current = current.parent
        }
        return null
    }

    /** Whether [element] is inside [ancestor], also through the macro calls that stand between them. */
    internal fun isAround(ancestor: PsiElement, element: PsiElement): Boolean {
        var current: PsiElement? = element
        while (current != null) {
            if (current === ancestor) return true
            current = if (current is PsiFile) (current as? RattleFile)?.expansionContext else current.parent
        }
        return false
    }

    /**
     * The nearest declaration called [name] at [place] that [accepts] lets through, or null. A declaration that is
     * not accepted does not hide the ones behind it: a local `x` does not hide a type `x`.
     */
    fun resolve(place: PsiElement, name: String, accepts: (PsiElement) -> Boolean = { true }): PsiElement? {
        var found: PsiElement? = null
        processDeclarations(place) { declared, declaration ->
            if (declared == name && accepts(declaration)) {
                found = declaration
                false
            } else {
                true
            }
        }
        return found
    }

    /** Everything that is seen at [place], the nearest first; of two declarations with one name, the nearer one. */
    fun visibleDeclarations(place: PsiElement): List<PsiElement> {
        val byName = LinkedHashMap<String, PsiElement>()
        processDeclarations(place) { name, declaration ->
            if (name != GLOB) byName.putIfAbsent(name, declaration)
            true
        }
        return byName.values.toList()
    }

    /** The bindings, `self` and the generic parameters among [visibleDeclarations]: what only code inside sees. */
    fun visibleLocals(place: PsiElement): List<RattleNamedElement> =
        visibleDeclarations(place).filterIsInstance<RattleLocalElementImpl>().filter { it !is RattleLabelDecl && it !is RattleLifetimeParam }

    /**
     * The constant, static, unit struct or unit variant that the name of [binding] stands for, or null when the
     * name is a new binding: see [RattleNameResolution.constantNamedBy].
     */
    fun constantNamedBy(binding: RattlePatBinding): RattleNamedElement? =
        RattleNameResolutionImpl.getInstance(binding.project).constantNamedBy(binding) as? RattleNamedElement

    // ---- what each scope declares ---------------------------------------------------------------------------------

    private fun offerBindings(pat: RattlePat?, processor: RattleScopeProcessor, hygiene: Hygiene?): Boolean {
        if (pat == null) return true
        // in `A(x) | B(x)` each alternative binds `x`; the first one is the declaration
        for (binding in bindingsOf(pat)) {
            if (binding.isConstantLike) continue
            val name = binding.name ?: continue
            if (hygiene != null && !hygiene.sees(binding)) continue
            if (!processor.process(name, binding)) return false
        }
        return true
    }

    /**
     * The names that the `let`s bind which a macro call among statements expands to, the last first: they are
     * seen by the statements after the call, as far as they are of the origin of the name that is looked for.
     */
    private fun offerLetsOfMacro(statement: RattleExprStmt, processor: RattleScopeProcessor, hygiene: Hygiene?, depth: Int): Boolean {
        val call = (statement.expr as? RattleMacroExpr)?.macroCall ?: return true
        if (depth > MAX_MACRO_DEPTH) return true
        val names = RattleNameResolutionImpl.getInstance(statement.project)
        if (!names.mayDeclare(call)) return true
        val statements = names.expansionOf(call)?.statements ?: return true
        // the names of an expansion never reach a place that asks nothing of origins from outside it
        val inside = hygiene ?: Hygiene.SOURCE
        for (index in statements.indices.reversed()) {
            when (val inner = statements[index]) {
                is RattleLetStmt -> if (!offerBindings(inner.pat, processor, inside)) return false
                is RattleExprStmt -> if (!offerLetsOfMacro(inner, processor, inside, depth + 1)) return false
            }
        }
        return true
    }

    /** The names that the `let`s of a condition bind: those of `let A(a) = x && let B(b) = a`, the last first. */
    private fun offerLetChain(condition: RattleExpr?, processor: RattleScopeProcessor, hygiene: Hygiene?): Boolean {
        var expr = condition
        while (expr != null) {
            when (expr) {
                is RattleLetExpr -> return offerBindings(expr.pat, processor, hygiene)
                is RattleBinaryExpr -> {
                    if (expr.operatorType != RattleTokenTypes.AND_AND) return true
                    val right = expr.right
                    if (right is RattleLetExpr && !offerBindings(right.pat, processor, hygiene)) return false
                    expr = expr.left
                }
                else -> return true
            }
        }
        return true
    }

    private fun offerLabel(labeled: RattleLabeledExpr, child: PsiElement, processor: RattleScopeProcessor, hygiene: Hygiene?): Boolean {
        val label = labeled.labelDecl ?: return true
        if (child == label) return true
        val name = label.name ?: return true
        if (hygiene != null && !hygiene.sees(label)) return true
        return processor.process(name, label)
    }

    private fun offerGenerics(declaration: RattleGenericDeclaration, processor: RattleScopeProcessor): Boolean {
        val params = declaration.typeParamList?.allParams ?: return true
        for (param in params) {
            val name = param.name ?: continue
            if (!processor.process(name, param)) return false
        }
        return true
    }

    private fun offerForLifetimes(binder: RattleForLifetimes?, child: PsiElement, processor: RattleScopeProcessor): Boolean {
        if (binder == null || child == binder) return true
        for (param in binder.lifetimeParams) {
            val name = param.name ?: continue
            if (!processor.process(name, param)) return false
        }
        return true
    }

    /** What a block declares besides its `let`s, in the order in which it is offered: its items and imports, then its globs. */
    private class BlockItems(val declared: List<Pair<String, PsiElement>>) {
        val byName: Map<String, List<PsiElement>> by lazy(LazyThreadSafetyMode.PUBLICATION) { declared.groupBy({ it.first }, { it.second }) }
    }

    private val ITEMS: Key<CachedValue<BlockItems>> = Key.create("rattle.scopes.items")
    private val ITEMS_THROUGH_MACROS: Key<CachedValue<BlockItems>> = Key.create("rattle.scopes.items.expanded")
    private val NO_ITEMS = BlockItems(emptyList())

    /**
     * The items and imports of a block; they are seen in all of it. With [throughMacros], so are those that a
     * macro call among its statements expands to: the compiler expands such a call before it reads the block.
     */
    private fun offerItems(block: RattleBlock, processor: RattleScopeProcessor, throughMacros: Boolean, name: String?): Boolean {
        val items = itemsOf(block, throughMacros)
        if (name == null) {
            for ((declared, declaration) in items.declared) if (!processor.process(declared, declaration)) return false
            return true
        }
        val byName = items.byName
        byName[name]?.let { named -> for (declaration in named) if (!processor.process(name, declaration)) return false }
        byName[GLOB]?.let { globs -> for (glob in globs) if (!processor.process(GLOB, glob)) return false }
        return true
    }

    private fun itemsOf(block: RattleBlock, throughMacros: Boolean): BlockItems {
        val dependencies = { arrayOf<Any>(PsiModificationTracker.MODIFICATION_COUNT) }
        return RattleCycles.cached(block, if (throughMacros) ITEMS_THROUGH_MACROS else ITEMS, NO_ITEMS, dependencies) {
            val declared = ArrayList<Pair<String, PsiElement>>()
            val collector = RattleScopeProcessor { name, declaration ->
                declared += name to declaration
                true
            }
            var child = block.firstChild
            while (child != null) {
                if (child is RattleExprStmt) {
                    if (throughMacros) offerItemsOfMacro(child, collector, 0)
                } else {
                    offerItem(child, collector)
                }
                child = child.nextSibling
            }
            // "A name of the module hides what a glob brings": the globs of the block come after its own names
            child = block.firstChild
            while (child != null) {
                if (child is RattleUseItem) offerGlobs(child.useTree, collector)
                child = child.nextSibling
            }
            if (declared.isEmpty()) NO_ITEMS else BlockItems(declared)
        }
    }

    private fun offerGlobs(tree: RattleUseTree?, processor: RattleScopeProcessor): Boolean {
        if (tree == null) return true
        val group = tree.useGroup
        if (group != null) {
            for (inner in group.useTrees) if (!offerGlobs(inner, processor)) return false
            return true
        }
        return !tree.isStar || processor.process(GLOB, tree)
    }

    private fun offerItem(child: PsiElement, processor: RattleScopeProcessor): Boolean {
        when (child) {
            is RattleUseItem -> if (!offerImports(child.useTree, processor)) return false
            is RattleExternBlock -> for (member in child.members) {
                val name = (member as? RattleNamedElement)?.name ?: continue
                if (!processor.process(name, member)) return false
            }
            is RattleNamedElement -> if (child is RattleItem) {
                val name = child.name
                if (name != null && !processor.process(name, child)) return false
            }
        }
        return true
    }

    private fun offerItemsOfMacro(statement: RattleExprStmt, processor: RattleScopeProcessor, depth: Int): Boolean {
        val call = (statement.expr as? RattleMacroExpr)?.macroCall ?: return true
        if (depth > MAX_MACRO_DEPTH) return true
        val names = RattleNameResolutionImpl.getInstance(statement.project)
        if (!names.mayDeclare(call)) return true
        val statements = names.expansionOf(call)?.statements ?: return true
        for (inner in statements) {
            if (inner is RattleExprStmt) {
                if (!offerItemsOfMacro(inner, processor, depth + 1)) return false
            } else if (!offerItem(inner, processor)) {
                return false
            }
        }
        return true
    }

    private fun offerImports(tree: RattleUseTree?, processor: RattleScopeProcessor): Boolean {
        if (tree == null) return true
        val group = tree.useGroup
        if (group != null) {
            for (inner in group.useTrees) if (!offerImports(inner, processor)) return false
            return true
        }
        val name = tree.importedName ?: return true
        return processor.process(name, tree)
    }

    private const val MAX_MACRO_DEPTH = 16

    /**
     * Which variables and labels a name sees, by where the two were written. The origin of a name is null for
     * the text of a file, and for a name that the rules of a macro wrote it is the expansion that has it: each
     * use of a macro is an origin of its own. A name that an expansion copied from its arguments has the origin
     * that it has there.
     */
    private class Hygiene(private val origin: ExpansionInfo?) {
        fun sees(declaration: RattleNamedElement): Boolean {
            val file = declaration.containingFile
            if (origin == null && ExpansionInfo.of(file) == null) return true
            val declared = originOf(declaration.nameIdentifier ?: declaration)
            if (declared === origin) return true
            // "Whether a macro in this body wrote `used`, and sees `declared` from where it is defined."
            val macro = origin?.localMacro ?: return false
            return file == macro.containingFile && declaration.textRange.startOffset < macro.textRange.startOffset &&
                declared === originOf(macro.nameIdentifier ?: macro)
        }

        companion object {
            /** The hygiene of a name of the text of a file. */
            val SOURCE = Hygiene(null)

            /** The hygiene of the name that [place] is; null for a place that is no name, which sees everything. */
            fun of(place: PsiElement): Hygiene? {
                val name = when (place) {
                    is RattlePath -> place.referenceNameElement
                    is RattleLabel -> place.referenceNameElement
                    else -> null
                } ?: return null
                if (ExpansionInfo.of(name.containingFile) == null) return SOURCE
                return Hygiene(originOf(name))
            }

            fun originOf(name: PsiElement): ExpansionInfo? {
                var element = name
                while (true) {
                    val info = ExpansionInfo.of(element.containingFile) ?: return null
                    val copied = info.sourceRangeOf(element) ?: return info
                    element = info.context.containingFile?.findElementAt(copied.startOffset) ?: return info
                }
            }
        }
    }
}
