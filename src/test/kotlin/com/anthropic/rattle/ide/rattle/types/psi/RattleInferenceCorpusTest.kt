package com.anthropic.rattle.ide.rattle.types.psi

import com.anthropic.rattle.ide.rattle.crates.RattleCrateGraph
import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.rattle.resolve.RattlePathResolution
import com.anthropic.rattle.ide.rattle.types.LangItem
import com.anthropic.rattle.ide.rattle.types.RattleTypeInference
import com.anthropic.rattle.ide.rattle.types.TraitDef
import com.anthropic.rattle.ide.rattle.types.Ty
import com.anthropic.rattle.ide.rattle.types.any
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.io.File

/**
 * Infers the bodies of real Rattle code and says how much of it gets a type: the library's crates and a few
 * small ones are copied into the project as crates, and every function of the small ones and a sample of
 * the library's is inferred.
 *
 * It runs only when the environment variable `RATTLE_CORPUS` names a checkout of Rattle:
 * `RATTLE_CORPUS=/path/to/rattle ./gradlew --no-build-cache cleanTest test --tests '*RattleInferenceCorpusTest'`.
 * `RATTLE_CORPUS_CRATES` names the other crates, as directories from the root of the repository with commas
 * between them (a directory of crates, as `compiler`, gives all of them); `RATTLE_CORPUS_SAMPLE` is `n` to
 * infer every `n`th function of the library (1 for all); `RATTLE_CORPUS_INFERENCE_REPORT` names a file to
 * write the numbers to; and `RATTLE_CORPUS_FUNCTION` is the end of the name of a function as the report
 * writes it (`result.rt: inspect_err`), whose expressions are then listed with their types.
 *
 * It fails if an inference throws or takes absurdly long, if the walk passes an expression by, and, in the
 * run with no setting, if a share falls under its floor.
 */
class RattleInferenceCorpusTest : BasePlatformTestCase() {
    private class Timed(val name: String, val nanos: Long, val expressions: Int)

    fun testBodiesOfRealCratesAreInferred() {
        val given = System.getenv("RATTLE_CORPUS")?.takeIf { it.isNotBlank() }?.let(::File)
        if (given == null || !given.isDirectory) {
            println("RATTLE_CORPUS is not set: no body of the corpus is inferred")
            return
        }
        // The checkout holds the repository of the language in `rattle/`.
        val root = File(given, "rattle").takeIf { File(it, "library/core").isDirectory } ?: given
        val chosen = System.getenv("RATTLE_CORPUS_CRATES")?.takeIf { it.isNotBlank() }?.split(',')?.map { it.trim() }
        val small = chosen ?: SMALL_CRATES
        val sample = System.getenv("RATTLE_CORPUS_SAMPLE")?.toIntOrNull()?.coerceAtLeast(1)
        val step = sample ?: 4
        val isDefaultRun = chosen == null && sample == null
        val shown = System.getenv("RATTLE_CORPUS_FUNCTION")?.takeIf { it.isNotBlank() }

        for (path in listOf("MODULE.bazel", "bazel", "tests/defs.bzl", "tests/BUILD.bazel")) copy(root, path) { it.name == "BUILD.bazel" || it.extension == "bzl" || it.extension == "rt" || it.name == "MODULE.bazel" }
        val copied = ArrayList<VirtualFile>()
        for (crate in listOf(LIBRARY) + small) copy(root, crate, copied) { it.name == "BUILD.bazel" || it.extension == "rt" }

        val graph = RattleCrateGraph.getInstance(project)
        val names = rattleNameResolution(project)
        val psiManager = PsiManager.getInstance(project)
        val report = StringBuilder()
        report.appendLine("Rattle inference corpus: ${copied.size} files, ${graph.crates.size} crates")

        // What the first inference in a project pays once: the def maps of the library with the impls that
        // its macros write, and the index of those impls by trait.
        val std = graph.crates.firstOrNull { it.name == "std" && it.isStandardLibrary }
        if (std != null) {
            var start = System.nanoTime()
            val impls = (listOf(std) + std.transitiveDependencies).sumOf { names.implsOf(it).size }
            val defMaps = System.nanoTime() - start
            start = System.nanoTime()
            val view = RattlePsiDatabase.getInstance(project).viewFor(psiManager.findFile(std.rootFile!!)!!)
            val copies = view.langItem(LangItem.COPY)?.let { view.implsOfTrait(it as TraitDef, null).size }
            val index = System.nanoTime() - start
            report.appendLine("  first use: def maps of std and what it depends on, with $impls impls as PSI: ${defMaps / 1_000_000} ms; impl index by trait ($copies impls of Copy): ${index / 1_000_000} ms")
        }

        var functions = 0
        var written = 0
        var expressions = 0L
        var known = 0L
        var whole = 0L
        var inExpansions = 0L
        var methodCalls = 0L
        var methodsResolved = 0L
        var fieldAccesses = 0L
        var fieldsResolved = 0L
        var typePaths = 0L
        var typePathsResolved = 0L
        var macroCalls = 0L
        var outsideCrates = 0
        val unexpanded = HashMap<String, Int>()
        val timings = ArrayList<Timed>()
        val reasons = HashMap<String, Int>()
        val details = HashMap<String, Int>()
        val examples = HashMap<String, String>()
        val failures = ArrayList<String>()
        var unreached = 0L
        var seen = 0

        // What the first function of a crate pays once, apart from the time of its body: the def maps of the
        // crate and of what it depends on, their impls as PSI, and the index of those impls.
        val warmed = HashSet<Any>()
        val firstUse = ArrayList<Timed>()
        fun warmUp(place: PsiElement) {
            val crate = names.crateOf(place) ?: return
            if (!warmed.add(crate)) return
            val start = System.nanoTime()
            val view = RattlePsiDatabase.getInstance(project).viewFor(place)
            val impls = view.langItem(LangItem.COPY)?.let { view.implsOfTrait(it as TraitDef, null).size } ?: 0
            firstUse += Timed(crate.name, System.nanoTime() - start, impls)
        }

        fun inferBody(function: RattleFnItem, name: String) {
            val body = function.block ?: return
            warmUp(body)
            val start = System.nanoTime()
            val result = try {
                RattleTypeInference.inferenceOf(body)
            } catch (e: Throwable) {
                failures += "$name: ${e.javaClass.simpleName}: ${e.message?.take(200)}\n      " +
                    e.stackTrace.filter { it.className.contains("rattle") }.take(6).joinToString("\n      ")
                null
            } ?: return
            val nanos = System.nanoTime() - start
            functions++
            val types = result.expressions()
            if (shown != null && name.endsWith(shown)) {
                report.appendLine("  the expressions of $name:")
                for ((expr, ty) in types.entries.sortedBy { it.key.textOffset }) {
                    report.appendLine("    ${expr.text.replace('\n', ' ').take(70)}: ${RattleTypeInference.render(ty, body)}")
                }
            }
            timings += Timed(name, nanos, types.size)
            for ((expr, ty) in types) {
                expressions++
                if (ty !is Ty.Unknown) known++
                if (!ty.any { it is Ty.Unknown }) whole++
                if (expr.containingFile !== body.containingFile) inExpansions++
                when (expr) {
                    is RattleMethodCallExpr -> {
                        methodCalls++
                        if (result.methodTarget(expr)?.declaration != null || result.isPinMethod(expr)) methodsResolved++
                    }
                    is RattleFieldExpr -> {
                        fieldAccesses++
                        // An element of a tuple has no declaration: its type says that it was found.
                        if (result.fieldTarget(expr) != null || ty !is Ty.Unknown) fieldsResolved++
                    }
                    is RattlePathExpr -> expr.path?.let { path ->
                        if (names.resolvePath(path) == RattlePathResolution.TypeRelative) {
                            typePaths++
                            if (result.pathTargets(path).isNotEmpty()) typePathsResolved++
                            else examples.putIfAbsent("type path", "$name: ${path.text.take(60)}")
                        }
                    }
                    is RattleMacroExpr -> expr.macroCall?.let { call ->
                        macroCalls++
                        if (!call.isProve && names.expansionOf(call) == null) unexpanded.merge(call.macroName ?: "?", 1, Int::plus)
                    }
                }
                if (ty is Ty.Unknown) reasonOf(expr as RattleExpr, result, names)?.let { (reason, detail) ->
                    reasons.merge(reason, 1, Int::plus)
                    details.merge("$reason: $detail", 1, Int::plus)
                    examples.putIfAbsent("$reason: $detail", "$name: ${expr.text.replace('\n', ' ').take(70)}")
                }
            }
            // An expression of the body that the walk passed by has no entry at all.
            for (expr in PsiTreeUtil.findChildrenOfType(body, RattleExpr::class.java)) {
                if (expr !in types && RattleInferenceCache.ownerOf(expr) == function) {
                    unreached++
                    examples.putIfAbsent("unreached", "$name: ${expr.javaClass.simpleName} ${expr.text.replace('\n', ' ').take(70)}")
                }
            }
            // The IDE keeps a result with its body; this run would keep those of every body at once.
            RattleInferenceCache.forget(function)
        }

        val loopStart = System.nanoTime()
        for (virtualFile in copied) {
            if (virtualFile.extension != "rt") continue
            val file = psiManager.findFile(virtualFile) as? RattleFile ?: continue
            val isLibrary = virtualFile.path.contains("/$LIBRARY/")
            if (names.crateOf(file) == null) outsideCrates++
            for (function in PsiTreeUtil.findChildrenOfType(file, RattleFnItem::class.java)) {
                if (function.block == null || (isLibrary && seen++ % step != 0)) continue
                inferBody(function, "${virtualFile.path.substringAfter("/src/")}: ${function.name}")
            }
        }
        // The functions that item macros and derives write: they are in no file, and are found through their impls.
        for (crate in graph.crates) {
            val rootPath = crate.rootFile?.path ?: continue
            if (copied.none { it.path == rootPath }) continue
            for (impl in names.implsOf(crate)) {
                if (impl.containingFile.isPhysical) continue
                for (member in names.membersOf(impl)) {
                    if (member !is RattleFnItem || member.block == null || (crate.isStandardLibrary && seen++ % step != 0)) continue
                    written++
                    inferBody(member, "${crate.name}: written by a macro: ${impl.targetDisplayName}::${member.name}")
                }
            }
        }
        val loopNanos = System.nanoTime() - loopStart

        fun share(part: Long, all: Long) = if (all == 0L) "-" else "%.2f%%".format(part * 100.0 / all)
        report.appendLine("  functions inferred: $functions, $written of them written by macros (every ${step}th of the library, all of ${small.size} other crates or directories); files outside every crate: $outsideCrates")
        report.appendLine("  expressions: $expressions, with a type: ${share(known, expressions)}, with nothing unknown in it: ${share(whole, expressions)}, inside macro expansions: ${share(inExpansions, expressions)}")
        report.appendLine("  expressions that the walk did not reach: $unreached${examples["unreached"]?.let { ", the first: $it" } ?: ""}")
        report.appendLine("  method calls: $methodCalls, resolved: ${share(methodsResolved, methodCalls)}")
        report.appendLine("  field accesses: $fieldAccesses, resolved: ${share(fieldsResolved, fieldAccesses)}")
        report.appendLine("  paths through a type: $typePaths, resolved: ${share(typePathsResolved, typePaths)}${examples["type path"]?.let { ", the first that is not: $it" } ?: ""}")
        report.appendLine("  macro calls in bodies: $macroCalls, not expanded: ${unexpanded.values.sum()} ${unexpanded.entries.sortedByDescending { it.value }.take(12).joinToString { "${it.key}! ${it.value}" }}")
        if (timings.isNotEmpty()) {
            val sorted = timings.sortedBy { it.nanos }
            fun millis(nanos: Long) = "%.2f ms".format(nanos / 1e6)
            report.appendLine(
                "  time per function: mean ${millis(timings.sumOf { it.nanos } / timings.size)}, median ${millis(sorted[sorted.size / 2].nanos)}, " +
                    "95th ${millis(sorted[(sorted.size * 95L / 100).toInt().coerceAtMost(sorted.size - 1)].nanos)}, 99th ${millis(sorted[(sorted.size * 99L / 100).toInt().coerceAtMost(sorted.size - 1)].nanos)}, " +
                    "all of them ${"%.1f s".format(timings.sumOf { it.nanos } / 1e9)} of ${"%.1f s".format(loopNanos / 1e9)}",
            )
            for (slow in sorted.takeLast(5).reversed()) report.appendLine("    ${millis(slow.nanos)}  ${slow.name} (${slow.expressions} expressions)")
            val slowest = firstUse.sortedByDescending { it.nanos }
            report.appendLine(
                "  first use of a crate, before its first body (def maps, impls as PSI, impl index): ${firstUse.size} crates, ${"%.1f s".format(firstUse.sumOf { it.nanos } / 1e9)} in all; " +
                    "the slowest: ${slowest.take(4).joinToString { "${it.name} ${millis(it.nanos)}" }}",
            )
        }
        report.appendLine("  where an unknown type starts (${reasons.values.sum()} places, ${share(reasons.values.sum().toLong(), expressions)} of the expressions):")
        for ((reason, count) in reasons.entries.sortedByDescending { it.value }) report.appendLine("  %7d  %s".format(count, reason))
        report.appendLine("  the most frequent of them:")
        for ((detail, count) in details.entries.sortedByDescending { it.value }.take(45)) {
            report.appendLine("  %7d  %s".format(count, detail))
            report.appendLine("             ${examples[detail]}")
        }
        for (failure in failures.take(20)) report.appendLine("  FAILED $failure")
        println(report)
        System.getenv("RATTLE_CORPUS_INFERENCE_REPORT")?.takeIf { it.isNotBlank() }?.let { File(it).writeText(report.toString()) }

        assertTrue("${failures.size} bodies failed, the first: ${failures.firstOrNull()}", failures.isEmpty())
        val slowest = timings.maxByOrNull { it.nanos }
        assertTrue("${slowest?.name} took ${slowest?.nanos?.div(1_000_000)} ms", slowest == null || slowest.nanos < TOO_LONG_NANOS)
        assertEquals("expressions that the walk did not reach", 0L, unreached)
        if (isDefaultRun) {
            // What the inference reaches on this sample: a change that lowers a share has broken something.
            fun floor(what: String, part: Long, all: Long, least: Double) =
                assertTrue("$what: ${share(part, all)} is under $least%", all > 0 && part * 100.0 / all >= least)
            floor("expressions with a type", known, expressions, MIN_TYPED)
            floor("method calls resolved", methodsResolved, methodCalls, MIN_METHODS)
            floor("field accesses resolved", fieldsResolved, fieldAccesses, MIN_FIELDS)
            floor("paths through a type resolved", typePathsResolved, typePaths, MIN_TYPE_PATHS)
        }
    }

    /**
     * Why an expression has no type, if the reason is its own: its parts have types, so the unknown starts
     * here. Gives the kind of the reason, and what tells one such place from another.
     */
    private fun reasonOf(expr: RattleExpr, result: RattleInferenceResult, names: com.anthropic.rattle.ide.rattle.resolve.RattleNameResolution): Pair<String, String>? {
        fun typeOf(part: RattleExpr?): Ty? = part?.let(result::typeOf)
        fun head(ty: Ty?): String = when (ty) {
            null -> "nothing"
            is Ty.Adt -> result.database.name(ty.def)
            is Ty.Ref -> "&" + head(ty.pointee)
            is Ty.Param -> "a type parameter"
            is Ty.Projection -> "an associated type"
            is Ty.Opaque -> "impl Trait"
            is Ty.Dyn -> "dyn"
            is Ty.Int, is Ty.Float -> "a number"
            else -> ty.javaClass.simpleName
        }
        fun isOpen(ty: Ty?): Boolean {
            var inner = ty
            while (inner is Ty.Ref) inner = inner.pointee
            return inner == null || inner is Ty.Unknown
        }
        return when (expr) {
            is RattleMacroExpr -> "macro" to (expr.macroCall?.macroName ?: "?") + "!"
            is RattleMethodCallExpr -> {
                val receiver = typeOf(expr.receiver)
                if (isOpen(receiver)) null else "method not found" to "${head(receiver)}.${expr.methodName}"
            }
            is RattleFieldExpr -> {
                val receiver = typeOf(expr.receiver)
                if (isOpen(receiver)) null else "field not found" to "${head(receiver)}.${expr.fieldName}"
            }
            is RattlePathExpr -> {
                val path = expr.path ?: return null
                when (val resolved = names.resolvePath(path)) {
                    RattlePathResolution.Unresolved -> "path not resolved" to (if (path.qualifier == null && path.typeQualifier == null) "a single name" else "a qualified name")
                    RattlePathResolution.TypeRelative -> "member of a type not found" to path.text.take(40).substringBefore('<')
                    is RattlePathResolution.Resolved -> {
                        val target = resolved.targets.firstOrNull()
                        // A variable has the type of what it was given: the unknown started there.
                        if (target is RattlePatBinding || target is RattleSelfParam) null
                        else "path with no type" to (target?.javaClass?.simpleName ?: "no target")
                    }
                    else -> "path with no type" to resolved.javaClass.simpleName
                }
            }
            is RattleCallExpr -> {
                val callee = typeOf(expr.callee)
                if (callee == null || callee is Ty.Unknown) null else "call of what is not callable" to head(callee)
            }
            is RattleIndexExpr -> {
                val base = typeOf(expr.base)
                if (base == null || base is Ty.Unknown) null else "index not found" to head(base)
            }
            is RattleTryExpr -> if (typeOf(expr.expr).let { it == null || it is Ty.Unknown }) null else "`?` not understood" to head(typeOf(expr.expr))
            is RattleAwaitExpr -> if (typeOf(expr.expr).let { it == null || it is Ty.Unknown }) null else "`await` not understood" to head(typeOf(expr.expr))
            is RattleUnaryExpr -> if (typeOf(expr.expr).let { it == null || it is Ty.Unknown }) null else "unary operator not found" to head(typeOf(expr.expr))
            is RattleBinaryExpr -> {
                val left = typeOf(expr.left)
                val right = typeOf(expr.right)
                if (left == null || left is Ty.Unknown || right == null || right is Ty.Unknown) null
                else "binary operator not found" to "${head(left)} ${expr.operatorType} ${head(right)}"
            }
            is RattleStructLiteral -> "struct of a literal not found" to (expr.path?.text?.take(30) ?: "?")
            // What only passes on the type of a part, or what waits for a type that never came.
            is RattleParenExpr, is RattleBlockExpr, is RattleIfExpr, is RattleMatchExpr, is RattleLoopExpr, is RattleBorrowExpr -> null
            is RattleClosureExpr, is RattleLitExpr, is RattleRangeExpr, is RattleArrayExpr, is RattleTupleExpr -> null
            else -> "other" to expr.javaClass.simpleName
        }
    }

    private fun copy(root: File, path: String, into: MutableList<VirtualFile>? = null, wanted: (File) -> Boolean) {
        val source = File(root, path)
        val files = if (source.isDirectory) source.walkTopDown().onEnter { !it.name.startsWith("bazel-") && !it.name.startsWith(".") && !isLinkedFrom(it) }.filter { it.isFile } else sequenceOf(source)
        for (file in files.filter(wanted).sortedBy { it.path }) {
            val created = myFixture.tempDirFixture.createFile(file.relativeTo(root).path, file.readText())
            into?.add(created)
        }
    }

    /**
     * `library/third_party` holds the files that some sources of the library are links to. A link is copied
     * as the text that it leads to, at its own place, so the directory itself would only add files that no
     * crate has.
     */
    private fun isLinkedFrom(directory: File): Boolean = directory.name == "third_party" && directory.parentFile?.name == LIBRARY

    private companion object {
        /** Every crate of the library: `core`, `alloc`, `std` and what they are built on. */
        const val LIBRARY = "library"

        // The floors of the default run, just under what it reaches.
        const val MIN_TYPED = 99.8
        const val MIN_METHODS = 99.6
        const val MIN_FIELDS = 99.9
        const val MIN_TYPE_PATHS = 99.0
        val SMALL_CRATES = listOf(
            "tests/language/inference", "tests/language/operators", "tests/language/derefs", "tests/language/patterns",
            "tests/language/named_impls", "tests/language/families", "tests/language/comparisons", "tests/language/binders",
            "tests/language/rival_impls", "tests/language/supertrait_routes", "tests/language/held_impls",
            "tests/language/cyclic_impls", "tests/language/futures", "tests/language/forms", "tests/language/pins",
            "tests/language/wide", "compiler/base", "compiler/limits", "compiler/pool", "compiler/lemmas",
        )
        const val TOO_LONG_NANOS = 30_000_000_000L
    }
}
