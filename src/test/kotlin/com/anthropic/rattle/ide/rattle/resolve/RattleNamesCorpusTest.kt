package com.anthropic.rattle.ide.rattle.resolve

import com.anthropic.rattle.ide.rattle.crates.RattleCrate
import com.anthropic.rattle.ide.rattle.crates.RattleCrateModel
import com.anthropic.rattle.ide.rattle.crates.RattleCrateModelBuilder
import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.rattle.resolve.defmap.RattleDefMap
import com.anthropic.rattle.ide.rattle.resolve.defmap.RattleDefMaps
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileVisitor
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/**
 * Builds the def maps of a real checkout of Rattle and resolves every path of a sample of its crates. It runs
 * only when the environment variable `RATTLE_CORPUS` has the path of the checkout:
 *
 *     RATTLE_CORPUS=/path/to/rattle ./gradlew --no-build-cache cleanTest test --tests '*RattleNamesCorpusTest'
 *
 * The checkout is read in place. What was found is in the test's standard output
 * (`build/test-results/test/TEST-*RattleNamesCorpusTest.xml`), on the lines that start with `[names]`.
 *
 * The sample is the library (`core`, `alloc`, `std`) and the crates whose label starts with one of
 * `RATTLE_CORPUS_CRATES` (comma-separated; by default some crates of the compiler, the tools, the language tests
 * and the examples), each with the crates that it depends on.
 */
class RattleNamesCorpusTest : BasePlatformTestCase() {
    private val report = StringBuilder()

    private fun line(text: String) {
        report.append("[names] ").append(text).append('\n')
    }

    private fun checkout(): VirtualFile? {
        val path = System.getenv("RATTLE_CORPUS")
        if (path.isNullOrBlank()) {
            println("RATTLE_CORPUS is not set: the corpus test is skipped")
            return null
        }
        VfsRootAccess.allowRootAccess(testRootDisposable, path)
        return LocalFileSystem.getInstance().refreshAndFindFileByPath(path) ?: error("no directory $path")
    }

    private fun sourceFiles(root: VirtualFile): List<VirtualFile> {
        val files = ArrayList<VirtualFile>()
        VfsUtilCore.visitChildrenRecursively(root, object : VirtualFileVisitor<Unit>(NO_FOLLOW_SYMLINKS) {
            override fun visitFile(file: VirtualFile): Boolean {
                if (file.isDirectory) return !file.name.startsWith(".") && !file.name.startsWith("bazel-")
                if (file.extension == "rt") files += file
                return true
            }
        })
        return files
    }

    private fun label(crate: RattleCrate): String = (crate.origin as? RattleCrate.Origin.Bazel)?.label ?: crate.rootPath

    private class Tally {
        val byResult = LinkedHashMap<String, Int>()
        fun add(result: String) {
            byResult[result] = (byResult[result] ?: 0) + 1
        }
        val total: Int get() = byResult.values.sum()
    }

    private class Unresolved(val example: String) {
        var count = 0
    }

    fun testTheNamesOfARealCheckout() {
        val root = checkout() ?: return
        val base = root.path
        val model: RattleCrateModel = RattleCrateModelBuilder(listOf(root)).build()
        val defMaps = RattleDefMaps.getInstance(project)
        val names = RattleNameResolutionImpl.getInstance(project)
        @Suppress("TestOnlyProblems")
        defMaps.crateModelOverride = model
        try {
            run(root, base, model, defMaps, names)
        } finally {
            print(report)
            @Suppress("TestOnlyProblems")
            defMaps.crateModelOverride = null
        }
    }

    private fun run(root: VirtualFile, base: String, model: RattleCrateModel, defMaps: RattleDefMaps, names: RattleNameResolutionImpl) {
        val ofRules = model.crates.filter { it.origin is RattleCrate.Origin.Bazel }
        fun library(name: String): RattleCrate = model.libraryCrate(name) ?: error("no library $name")
        val runtime = Runtime.getRuntime()
        fun usedMegabytes(): Long {
            System.gc()
            return (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
        }

        // ---- the library ----
        val memoryBefore = usedMegabytes()
        var started = System.nanoTime()
        val libraryMaps = listOf("core", "alloc", "std").map { defMaps.defMapOf(library(it))!! }
        val libraryMillis = (System.nanoTime() - started) / 1_000_000
        val memoryAfter = usedMegabytes()
        line("checkout: $base")
        line("the library: core, alloc and std built in $libraryMillis ms, ${memoryAfter - memoryBefore} MB kept")
        for (map in libraryMaps) describe(map)

        started = System.nanoTime()
        for (map in libraryMaps) check(map === defMaps.defMapOf(model.libraryCrate(map.crateName)!!))
        line("asked again: ${(System.nanoTime() - started) / 1000} us")

        // ---- the sample ----
        val prefixes = (System.getenv("RATTLE_CORPUS_CRATES")?.takeIf { it.isNotBlank() } ?: DEFAULT_SAMPLE).split(',').map { it.trim() }
        val sample = ofRules.filter { crate -> !crate.isTestHarness && prefixes.any { label(crate).startsWith(it) } }
        started = System.nanoTime()
        val sampleMaps = LinkedHashMap<RattleCrate, RattleDefMap>()
        for (crate in sample) defMaps.defMapOf(crate)?.let { sampleMaps[crate] = it }
        // the maps of the crates that the sample depends on were built on the way
        val all = LinkedHashSet<RattleDefMap>()
        fun addWithDependencies(map: RattleDefMap) {
            if (all.add(map)) map.usedDependencies.forEach(::addWithDependencies)
        }
        libraryMaps.forEach(::addWithDependencies)
        sampleMaps.values.forEach(::addWithDependencies)
        val sampleMillis = (System.nanoTime() - started) / 1_000_000
        line("the sample: ${sample.size} crates of ${ofRules.size} (labels that start with ${prefixes.joinToString(" or ")}), with their dependencies ${all.size} def maps")
        line("  built in $sampleMillis ms after the library; the sum of the builds is ${all.sumOf { it.buildNanos } / 1_000_000} ms; ${usedMegabytes() - memoryBefore} MB kept in all")
        val opaque = all.filter { it.isOpaque }
        line("  def maps of one unknown module (a `.rs` root or no root file): ${opaque.size}")
        line("  modules: ${all.sumOf { it.modules.size }}, files: ${all.sumOf { it.fileTrees.size }}, impls: ${all.sumOf { it.impls.size }}, lang items: ${all.sumOf { it.langItems.size }}")
        line("  modules whose file is a `.rs` file: ${all.sumOf { it.foreignFiles.size }}; modules whose file is missing: ${all.sumOf { it.missingFiles.size }}")
        for (map in all.filter { it.missingFiles.isNotEmpty() }.take(10)) line("    ${map.crateName}: ${map.missingFiles.take(5)}")
        line("  the slowest: " + all.sortedByDescending { it.buildNanos }.take(8).joinToString { "${it.crateName} ${it.buildNanos / 1_000_000} ms" })

        // ---- imports ----
        val imports = all.sumOf { it.importCount }
        val unresolvedImports = all.flatMap { map -> map.unresolvedImports.map { "$it (${map.crateName})" } }
        line("imports: $imports, unresolved ${unresolvedImports.size} (${percent(unresolvedImports.size, imports)})")
        val frequent = all.flatMap { it.unresolvedImports }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }
        for ((path, count) in frequent.take(40)) line("  $count  $path")

        // ---- macros in the def maps ----
        val expansions = all.flatMap { it.expansions.values }
        val failed = all.flatMap { it.failedExpansions }
        val ofCalls = expansions.count { it.source.derive < 0 }
        line("macro calls among items and derives: expanded ${expansions.size} ($ofCalls calls, ${expansions.size - ofCalls} derives), not expanded ${failed.size}")
        for ((reason, count) in failed.groupingBy { it.reason }.eachCount().entries.sortedByDescending { it.value }.take(12)) line("  $count  $reason")
        for ((path, count) in failed.groupingBy { it.path + (if (it.derive >= 0) " (derive)" else "!") }.eachCount().entries.sortedByDescending { it.value }.take(30)) {
            line("    $count  $path")
        }
        val broken = expansions.filter { it.tree.syntaxErrors > 0 }
        line("  their texts: ${expansions.sumOf { it.text.length } / 1024} KB; with a syntax error ${broken.size} (${percent(broken.size, expansions.size)}); the deepest is ${expansions.maxOfOrNull { it.depth } ?: 0} calls deep")
        for ((name, count) in broken.groupingBy { (it.macro?.name ?: "built-in derive") + (if (it.source.derive >= 0) " (derive)" else "!") }.eachCount().entries.sortedByDescending { it.value }.take(15)) {
            line("    $count  $name")
        }
        broken.firstOrNull()?.let { line("    for one: ${it.text.take(300).replace('\n', ' ')}") }
        val itemsOfExpansions = all.sumOf { map -> map.items.keys.count { it.source is com.anthropic.rattle.ide.rattle.resolve.defmap.TreeSource.Expansion } }
        val implsOfExpansions = all.sumOf { map -> map.impls.count { it.handle.source is com.anthropic.rattle.ide.rattle.resolve.defmap.TreeSource.Expansion } }
        val modulesOfExpansions = all.sumOf { map -> map.modules.count { it.declaration?.source is com.anthropic.rattle.ide.rattle.resolve.defmap.TreeSource.Expansion } }
        line("  what the expansions added: $itemsOfExpansions items with a name, $implsOfExpansions impls of ${all.sumOf { it.impls.size }}, $modulesOfExpansions modules")

        // ---- files that no `mod` reaches ----
        val files = sourceFiles(root)
        val reached = HashSet<VirtualFile>()
        for (map in all) reached += map.fileTrees.keys
        // a test of the compiler's limits writes tens of thousands of items with one macro: its def map is built,
        // its paths are not walked
        val huge = all.filter { it.expansions.size > MAX_EXPANSIONS_TO_WALK }
        val skipped = HashSet<VirtualFile>()
        for (map in huge) skipped += map.fileTrees.keys
        if (huge.isNotEmpty()) line("crates with more than $MAX_EXPANSIONS_TO_WALK expansions, whose files are not walked: ${huge.joinToString { it.crateName + " " + it.expansions.size }}")
        val sampled = LinkedHashSet(sample)
        var unreached = 0
        val unreachedExamples = ArrayList<String>()
        val filesOfSample = ArrayList<VirtualFile>()
        for (file in files) {
            val owners = model.cratesOf(file)
            if (owners.none { it in sampled || it.isStandardLibrary }) continue
            val canonical = file.canonicalFile ?: file
            if (canonical in skipped) continue
            if (canonical in reached) {
                filesOfSample += canonical
            } else {
                unreached++
                if (unreachedExamples.size < 15) unreachedExamples += file.path.removePrefix(base)
            }
        }
        line("files among the sources of the sample and the library: ${filesOfSample.size + unreached}, of which no `mod` reaches $unreached")
        for (example in unreachedExamples) line("    $example")

        // ---- every path segment ----
        started = System.nanoTime()
        val tallies = LinkedHashMap<String, Tally>()
        val unresolved = HashMap<String, Unresolved>()
        var failures = 0
        val failureExamples = ArrayList<String>()
        for ((index, file) in filesOfSample.distinct().withIndex()) {
            val psi = psiManager.findFile(file) as? RattleFile ?: continue
            for (path in PsiTreeUtil.findChildrenOfType(psi, RattlePath::class.java)) {
                val place = placeOf(path)
                val result = try {
                    when (names.resolvePath(path)) {
                        is RattlePathResolution.Resolved -> "resolved"
                        is RattlePathResolution.Primitive -> "primitive"
                        is RattlePathResolution.SelfType -> "Self"
                        RattlePathResolution.TypeRelative -> "type-relative"
                        RattlePathResolution.Unresolved -> "unresolved"
                    }
                } catch (failure: com.intellij.openapi.progress.ProcessCanceledException) {
                    throw failure
                } catch (failure: Throwable) {
                    failures++
                    if (failureExamples.size < 5) failureExamples += "${file.path.removePrefix(base)}: `${path.text.take(60)}`: $failure"
                    "failed"
                }
                tallies.getOrPut(place) { Tally() }.add(result)
                if (result == "unresolved" && place != "attribute") {
                    val key = "$place ${path.referenceName}"
                    unresolved.getOrPut(key) { Unresolved("${file.path.removePrefix(base)}:${lineOf(path)} `${path.text.take(50)}`") }.count++
                }
            }
            // the trees of the files that are done are not needed again
            if (index % 50 == 49) psiManager.dropPsiCaches()
        }
        val pathMillis = (System.nanoTime() - started) / 1_000_000
        val macroTotals = macros(filesOfSample.distinct(), base, names)
        library(model, root, names)
        val total = tallies.values.sumOf { it.total }
        line("path segments of ${filesOfSample.size} files: $total, resolved in $pathMillis ms with the parsing of the files")
        val results = listOf("resolved", "primitive", "Self", "type-relative", "unresolved", "failed")
        for ((place, tally) in tallies) {
            line("  ${place.padEnd(10)} ${tally.total.toString().padStart(8)}  " + results.filter { tally.byResult.containsKey(it) }.joinToString("  ") {
                "$it ${tally.byResult[it]} (${percent(tally.byResult[it]!!, tally.total)})"
            })
        }
        val counted = tallies.filterKeys { it != "attribute" }.values
        val unresolvedCount = counted.sumOf { it.byResult["unresolved"] ?: 0 }
        val countedTotal = counted.sumOf { it.total }
        line("  all but attributes: $countedTotal, unresolved $unresolvedCount (${percent(unresolvedCount, countedTotal)})")
        line("the most frequent unresolved names, each with one place:")
        for ((key, found) in unresolved.entries.sortedByDescending { it.value.count }.take(60)) {
            line("  ${found.count.toString().padStart(6)}  ${key.padEnd(34)} ${found.example}")
        }
        for (example in failureExamples) line("  failure: $example")

        assertEquals("paths whose resolution threw", 0, failures)
        assertTrue("the library has modules", libraryMaps.all { it.modules.size > 10 })
        // the floors: what a change must not make worse
        assertTrue("unresolved imports: ${unresolvedImports.size} of $imports", unresolvedImports.size * 1000L <= imports * MAX_UNRESOLVED_IMPORTS_PER_MILLE)
        assertTrue("unresolved path segments: $unresolvedCount of $countedTotal", unresolvedCount * 1000L <= countedTotal * MAX_UNRESOLVED_PATHS_PER_MILLE)
        assertTrue("calls not expanded by the def maps: ${failed.size} of ${expansions.size}", failed.size * 1000L <= (expansions.size + failed.size) * MAX_FAILED_CALLS_PER_MILLE)
        assertTrue("expansions of the def maps with a syntax error: ${broken.size}", broken.size * 1000L <= expansions.size * MAX_BROKEN_EXPANSIONS_PER_MILLE)
        assertTrue("macro calls of the files that expand: ${macroTotals[1]} of ${macroTotals[0]}", (macroTotals[0] - macroTotals[1]) * 1000L <= macroTotals[0] * MAX_FAILED_CALLS_PER_MILLE)
        assertTrue("their expansions with a syntax error: ${macroTotals[2]}", macroTotals[2] * 1000L <= macroTotals[1] * MAX_BROKEN_EXPANSIONS_PER_MILLE)
        PsiDocumentManager.getInstance(project).commitAllDocuments()
    }

    /**
     * Expands every macro call of the files, and the calls that the expansions have, and resolves the paths of
     * what was written: the check that the text of an expansion parses and means something.
     */
    private fun macros(files: List<VirtualFile>, base: String, names: RattleNameResolutionImpl): IntArray {
        val started = System.nanoTime()
        var calls = 0
        var named = 0
        var expanded = 0
        var nested = 0
        var nestedExpanded = 0
        var withErrors = 0
        val failures = HashMap<String, Int>()
        val failing = HashMap<String, Unresolved>()
        val erroneous = HashMap<String, Unresolved>()
        val inExpansions = Tally()
        val unresolvedInExpansions = HashMap<String, Unresolved>()
        fun visit(holder: PsiElement, file: VirtualFile, depth: Int) {
            for (call in PsiTreeUtil.findChildrenOfType(holder, RattleMacroCall::class.java)) {
                if (call.isProve) continue
                val name = call.path?.text ?: continue
                if (depth == 0) calls++ else nested++
                val place = "${file.path.removePrefix(base)}:${lineOf(sourceOf(call))} `${call.text.take(60).replace('\n', ' ')}`"
                if (depth == 0 && call.path?.let { names.resolvePath(it) } is RattlePathResolution.Resolved) named++
                val expansion = names.expansionOf(call)
                if (expansion == null) {
                    val reason = names.expansionFailure(call) ?: "unknown"
                    failures[reason] = (failures[reason] ?: 0) + 1
                    failing.getOrPut("$reason: $name!") { Unresolved(place) }.count++
                    continue
                }
                if (depth == 0) expanded++ else nestedExpanded++
                if (PsiTreeUtil.findChildOfType(expansion.file, com.intellij.psi.PsiErrorElement::class.java) != null) {
                    withErrors++
                    erroneous.getOrPut("$name!") { Unresolved(place + " -> " + expansion.file.text.take(160).replace('\n', ' ')) }.count++
                }
                for (path in PsiTreeUtil.findChildrenOfType(expansion.file, RattlePath::class.java)) {
                    if (path.parent is RattleAttribute) continue
                    val result = when (names.resolvePath(path)) {
                        is RattlePathResolution.Resolved -> "resolved"
                        is RattlePathResolution.Primitive -> "primitive"
                        is RattlePathResolution.SelfType -> "Self"
                        RattlePathResolution.TypeRelative -> "type-relative"
                        RattlePathResolution.Unresolved -> "unresolved"
                    }
                    inExpansions.add(result)
                    if (result == "unresolved") {
                        unresolvedInExpansions.getOrPut("${path.referenceName} in $name!") { Unresolved(place) }.count++
                    }
                }
                if (depth < 24) visit(expansion.file, file, depth + 1)
            }
        }
        for ((index, file) in files.withIndex()) {
            val psi = psiManager.findFile(file) as? RattleFile ?: continue
            visit(psi, file, 0)
            if (index % 50 == 49) psiManager.dropPsiCaches()
        }
        line("macro calls in the files of the sample: $calls, of which the macro is found for $named (${percent(named, calls)}) and $expanded expand (${percent(expanded, calls)}); in ${(System.nanoTime() - started) / 1_000_000} ms")
        line("  calls that the expansions have: $nested, of which $nestedExpanded expand (${percent(nestedExpanded, nested)})")
        line("  not expanded, by reason:")
        for ((reason, count) in failures.entries.sortedByDescending { it.value }) line("    $count  $reason")
        for ((key, found) in failing.entries.sortedByDescending { it.value.count }.take(25)) line("      ${found.count.toString().padStart(5)}  ${key.padEnd(60)} ${found.example}")
        line("  expansions whose text has a syntax error: $withErrors (${percent(withErrors, expanded + nestedExpanded)})")
        for ((key, found) in erroneous.entries.sortedByDescending { it.value.count }.take(20)) line("      ${found.count.toString().padStart(5)}  ${key.padEnd(24)} ${found.example}")
        line("  path segments in the expansions: ${inExpansions.total}  " + inExpansions.byResult.entries.joinToString("  ") { "${it.key} ${it.value} (${percent(it.value, inExpansions.total)})" })
        for ((key, found) in unresolvedInExpansions.entries.sortedByDescending { it.value.count }.take(30)) line("      ${found.count.toString().padStart(5)}  ${key.padEnd(44)} ${found.example}")
        return intArrayOf(calls + nested, expanded + nestedExpanded, withErrors)
    }

    /**
     * What the type side asked to see of the library once macros expand: the impls that macros and derives write,
     * as PSI, with the methods of numbers, `MaybeNan` and the atomics among them; and two names that were not
     * found before.
     */
    private fun library(model: RattleCrateModel, root: VirtualFile, names: RattleNameResolutionImpl) {
        val core = model.libraryCrate("core") ?: return
        val started = System.nanoTime()
        val impls = names.implsOf(core)
        val ofExpansions = impls.filter { (it.containingFile as RattleFile).expansionContext != null }
        line("the impls of core as PSI: ${impls.size}, of which ${ofExpansions.size} in expansions; made in ${(System.nanoTime() - started) / 1_000_000} ms")
        fun withMember(type: String, member: String): Int = impls.count { impl ->
            impl.targetName == type && names.membersOf(impl).any { (it as? RattleNamedElement)?.name == member }
        }
        val checks = listOf("u8" to "saturating_sub", "i32" to "wrapping_add", "usize" to "checked_add", "MaybeNan" to "new")
        for ((type, member) in checks) line("  impls for $type with `$member`: ${withMember(type, member)}")
        val operators = impls.count { it.targetName == "MaybeNan" && it.traitRef?.referenceName in setOf("Add", "Sub", "Mul", "Div", "Neg") }
        line("  impls of an operator for MaybeNan: $operators")
        val atomics = impls.filter { it.targetName?.startsWith("Atomic") == true }
        line("  impls for a type whose name starts with Atomic: ${atomics.size} (${atomics.mapNotNull { it.targetName }.distinct().sorted().take(12)})")
        for ((path, name) in listOf("rattle/library/core/src/ops/rem.rt" to "remainder_f64", "rattle/library/core/tests/numbers/picked_lanes/src/lib.rt" to "u8x4")) {
            val file = root.findFileByRelativePath(path)?.let { psiManager.findFile(it.canonicalFile ?: it) } as? RattleFile
            if (file == null) {
                line("  $path: no such file")
                continue
            }
            val found = PsiTreeUtil.findChildrenOfType(file, RattlePath::class.java).filter { it.referenceName == name && it.parent !is RattleUseTree }
            val answers = found.groupingBy { names.resolvePath(it).javaClass.simpleName }.eachCount()
            line("  `$name` in $path: $answers")
        }
        for ((type, member) in checks) assertTrue("an impl for $type with `$member`", withMember(type, member) > 0)
    }

    private fun sourceOf(element: PsiElement): PsiElement {
        var current = element
        while (true) current = (current.containingFile as? RattleFile)?.expansionContext ?: return current
    }

    private fun describe(map: RattleDefMap) {
        line(
            "  ${map.crateName}: ${map.buildNanos / 1_000_000} ms, ${map.modules.size} modules of ${map.fileTrees.size} files, ${map.importCount} imports " +
                "(${map.unresolvedImports.size} unresolved) in ${map.rounds} rounds, ${map.impls.size} impls, ${map.langItems.size} lang items, " +
                "${map.macroRules.byName.values.sumOf { it.size }} macros, ${map.expansions.size} expansions, ${map.failedExpansions.size} calls not expanded",
        )
    }

    /** The place of the whole path that [path] is a part of. */
    private fun placeOf(path: RattlePath): String {
        var top = path
        while (true) top = top.parent as? RattlePath ?: break
        return when (val parent = top.parent) {
            is RattlePathType -> "type"
            is RattleTypeBound, is RattleImplItem, is RattleTypeQualifier -> "trait"
            is RattlePathExpr -> "value"
            is RattleStructLiteral -> "literal"
            is RattlePatPath, is RattlePatTupleStruct, is RattlePatStruct -> "pattern"
            is RattleUseTree -> "use"
            is RattleMacroCall -> "macro"
            is RattleAttribute -> "attribute"
            is RattleVisibility -> "visibility"
            else -> parent?.javaClass?.simpleName ?: "other"
        }
    }

    private fun lineOf(element: PsiElement): Int {
        val text = element.containingFile.text
        var line = 1
        for (index in 0 until element.textRange.startOffset) if (text[index] == '\n') line++
        return line
    }

    private fun percent(part: Int, whole: Int): String = if (whole == 0) "0%" else "%.1f%%".format(part * 100.0 / whole)

    private companion object {
        const val DEFAULT_SAMPLE = "//compiler/resolve,//compiler/syntax,//compiler/types,//compiler/driver,//compiler/typeck,//tools/,//tests/language/,//examples/"

        /**
         * The floors, chosen when the numbers were stable (in the default sample 0 unresolved imports of 31,882,
         * 11 unresolved path segments of 382,032, every call expanded, no expansion with a syntax error; in the
         * whole checkout 12 imports of 81,560 and 262 path segments of 1,603,865): a change that passes them is a
         * regression.
         */
        const val MAX_EXPANSIONS_TO_WALK = 20_000
        const val MAX_UNRESOLVED_IMPORTS_PER_MILLE = 2
        const val MAX_UNRESOLVED_PATHS_PER_MILLE = 1
        const val MAX_FAILED_CALLS_PER_MILLE = 10
        const val MAX_BROKEN_EXPANSIONS_PER_MILLE = 10
    }
}
