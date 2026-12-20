package com.anthropic.rattle.ide.rattle.crates

import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileVisitor
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.io.File
import java.nio.file.FileVisitOption
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * Reads the crates of a real checkout of Rattle. It runs only when the environment variable `RATTLE_CORPUS` has the
 * path of the checkout:
 *
 *     RATTLE_CORPUS=/path/to/rattle ./gradlew --no-build-cache cleanTest test --tests '*RattleCrateCorpusTest'
 *
 * The checkout is read in place, as local files; nothing is copied into the test's project. What was found is in the
 * test's standard output (`build/test-results/test/TEST-*RattleCrateCorpusTest.xml`), on the lines that start with
 * `[corpus]`. With `RATTLE_CORPUS_DUMP=FILE` every crate is also written to FILE, one on a line, and the source
 * files of every crate to FILE.files.
 */
class RattleCrateCorpusTest : BasePlatformTestCase() {
    private fun checkout(): VirtualFile? {
        val path = System.getenv("RATTLE_CORPUS")
        if (path.isNullOrBlank()) {
            println("RATTLE_CORPUS is not set: the corpus test is skipped")
            return null
        }
        VfsRootAccess.allowRootAccess(testRootDisposable, path)
        return LocalFileSystem.getInstance().refreshAndFindFileByPath(path) ?: error("no directory $path")
    }

    private fun bazel(crate: RattleCrate): RattleCrate.Origin.Bazel = crate.origin as RattleCrate.Origin.Bazel

    private fun sourceFiles(root: VirtualFile): List<VirtualFile> {
        val files = ArrayList<VirtualFile>()
        VfsUtilCore.visitChildrenRecursively(root, object : VirtualFileVisitor<Unit>(NO_FOLLOW_SYMLINKS) {
            override fun visitFile(file: VirtualFile): Boolean {
                if (file.isDirectory) return !file.name.startsWith(".")
                if (file.extension == "rt" || file.extension == "rs") files += file
                return true
            }
        })
        return files
    }

    fun testTheCratesOfARealCheckout() {
        val root = checkout() ?: return
        val path = root.path

        val sources = StarlarkSources()
        var started = System.nanoTime()
        val model = RattleCrateModelBuilder(listOf(root), sources).build()
        val firstMillis = (System.nanoTime() - started) / 1_000_000
        val parsedFirst = sources.parseCount.get()

        started = System.nanoTime()
        RattleCrateModelBuilder(listOf(root), sources).build()
        val againMillis = (System.nanoTime() - started) / 1_000_000
        val parsedAgain = sources.parseCount.get() - parsedFirst

        started = System.nanoTime()
        RattleCrateModelBuilder(listOf(root), StarlarkSources()).build()
        val unparsedMillis = (System.nanoTime() - started) / 1_000_000

        val crates = model.crates
        val ofRules = crates.filter { it.origin is RattleCrate.Origin.Bazel }
        val detected = crates.filter { it.origin == RattleCrate.Origin.Detected }
        val report = StringBuilder()
        fun line(text: String) {
            report.append("[corpus] ").append(text).append('\n')
        }

        line("checkout: $path")
        line("repositories: ${model.workspaceRoots.joinToString { it.path.removePrefix(path) + "/" }}")
        line("BUILD files read: ${model.buildFiles.size}, of which ${model.incompleteBuildFiles.size} only in part")
        line("time: $firstMillis ms the first time ($parsedFirst files parsed), $againMillis ms again with the parsed files kept ($parsedAgain parsed), $unparsedMillis ms again with none kept")
        line("crates: ${crates.size} (${ofRules.size} of rules, ${detected.size} detected)")
        for (kind in RattleCrate.Kind.entries) {
            val ofKind = ofRules.filter { it.kind == kind }
            line("  of rules, $kind: ${ofKind.size}" + if (kind == RattleCrate.Kind.BINARY) " (${ofKind.count { it.isTestHarness }} of them test harnesses)" else "")
        }
        for ((rule, declared) in ofRules.groupBy { bazel(it).rule }.toSortedMap()) line("  declared by $rule: ${declared.size}")
        line("  detected, LIBRARY: ${detected.count { it.kind == RattleCrate.Kind.LIBRARY }}, BINARY: ${detected.count { it.kind == RattleCrate.Kind.BINARY }}")
        line("  targets of the crates of rules: ${ofRules.sumOf { bazel(it).targets.size }} (${ofRules.count { bazel(it).targets.size > 1 }} crates have more than one, as NAME and NAME.baseline)")
        line("standard library: ${model.libraryCrates.joinToString { it.toString() }}")

        val rootless = ofRules.filter { it.rootFile == null }
        line("crates of rules whose root file is missing: ${rootless.size}")
        for (crate in rootless) line("  $crate: ${crate.rootPath}")
        val rust = ofRules.filter { it.isRustRoot }
        line(".rs roots: ${rust.size} (${rust.count { it.kind == RattleCrate.Kind.LIBRARY }} libraries, ${rust.count { it.kind == RattleCrate.Kind.BINARY }} binaries)")
        val sharedRoots = ofRules.filter { it.rootFile != null && !it.isTestHarness }.groupBy { it.rootFile!! }.filter { it.value.size > 1 }
        line("root files of more than one crate, harnesses aside: ${sharedRoots.size} (of ${sharedRoots.values.sumOf { it.size }} crates)")
        for ((file, sharing) in sharedRoots) line("  ${file.path.removePrefix(path)}: ${sharing.joinToString { it.name }}")

        val dependencies = ofRules.flatMap { it.dependencies }
        val guessed = ofRules.flatMap { crate -> crate.dependencies.filter { it.isGuessed }.map { "$crate: ${it.label} -> ${it.crate}" } }
        val unresolved = ofRules.flatMap { crate -> crate.unresolvedDependencies.map { "$crate: $it" } }
        line("dependency labels: ${dependencies.size + unresolved.size}")
        line("  resolved by their label: ${dependencies.count { !it.isGuessed }} (${dependencies.count { it.isImplicit }} implicit, ${dependencies.count { it.isTestOnly }} for tests only, ${dependencies.count { it.alternatives.isNotEmpty() }} through a select)")
        line("  found by name only: ${guessed.size}")
        guessed.forEach { line("    $it") }
        line("  unresolved: ${unresolved.size}")
        unresolved.forEach { line("    $it") }

        started = System.nanoTime()
        val reach = listOf("core", "std", "syntax").mapNotNull { name -> ofRules.firstOrNull { it.name == name && it.kind == RattleCrate.Kind.LIBRARY } }
            .joinToString { "$it has ${it.dependents.size} dependents and ${it.transitiveDependents.size} through others, and depends on ${it.transitiveDependencies.size} crates" }
        line("reach, found in ${(System.nanoTime() - started) / 1_000_000} ms: $reach")

        val duplicates = crates.groupBy { it.name }.filter { it.value.size > 1 }
        line("crate names of more than one crate: ${duplicates.size} names, ${duplicates.values.sumOf { it.size }} crates")
        line("  the most frequent: ${duplicates.entries.sortedByDescending { it.value.size }.take(12).joinToString { "${it.key} (${it.value.size})" }}")
        val duplicateLibraries = ofRules.filter { it.kind == RattleCrate.Kind.LIBRARY }.groupBy { it.name }.filter { it.value.size > 1 }
        line("library names of more than one library of a rule: ${duplicateLibraries.size} names, ${duplicateLibraries.values.sumOf { it.size }} libraries")
        for ((name, sharing) in duplicateLibraries.entries.sortedByDescending { it.value.size }.take(8)) line("  $name: ${sharing.joinToString { bazel(it).label }}")

        // every source file, and the crates that it is in
        val files = sourceFiles(root)
        started = System.nanoTime()
        val owners = files.associateWith { model.cratesOf(it) }
        val ownersMillis = (System.nanoTime() - started) / 1_000_000
        line("source files: ${files.size}, whose crates were found in $ownersMillis ms")
        for (extension in listOf("rt", "rs")) {
            val ofExtension = owners.filterKeys { it.extension == extension }
            line(".$extension files: ${ofExtension.size}")
            line("  in crates of rules: ${ofExtension.count { (_, found) -> found.any { it.origin is RattleCrate.Origin.Bazel } }}")
            line("  in more than one crate: ${ofExtension.count { it.value.size > 1 }}")
            line("  in a detected crate: ${ofExtension.count { (_, found) -> found.isNotEmpty() && found.all { it.origin == RattleCrate.Origin.Detected && !it.isStandaloneFile } }}")
            line("  a crate of its own: ${ofExtension.count { (_, found) -> found.any { it.isStandaloneFile } }}")
            line("  in no crate: ${ofExtension.count { it.value.isEmpty() }}")
        }
        line("symbolic links among the source files: ${files.count { it.canonicalFile != it }}")
        val alone = owners.filter { (_, found) -> found.any { it.isStandaloneFile } }.keys
        line("files that are a crate of their own, by where they are:")
        for ((place, count) in alone.groupingBy { it.path.removePrefix(path).split('/').take(4).joinToString("/") }.eachCount().entries.sortedByDescending { it.value }.take(12)) {
            line("  $place: $count")
        }
        val shared = owners.filter { (file, found) -> found.count { !it.isTestHarness } > 1 && found.none { it.rootFile == file } }
        line("files that are no root and are among the sources of several crates: ${shared.size}")
        for ((file, sharing) in shared) line("  ${file.path.removePrefix(path)}: ${sharing.size} crates, ${sharing.take(3).joinToString { it.name }}")
        print(report)

        // every crate on a line, to compare with `bazel query` or with another reading of the BUILD files
        System.getenv("RATTLE_CORPUS_DUMP")?.takeIf { it.isNotBlank() }?.let { dump ->
            File(dump).writeText(crates.joinToString("\n", postfix = "\n") { crate ->
                val origin = crate.origin as? RattleCrate.Origin.Bazel
                listOf(
                    origin?.label ?: "detected",
                    crate.name,
                    crate.kind,
                    origin?.rule ?: "",
                    crate.rootFile?.path?.removePrefix(path) ?: "missing:${crate.rootPath}",
                    origin?.targets?.joinToString(",") ?: "",
                    crate.dependencies.filter { origin != null }.joinToString(",") { dependency ->
                        (dependency.crate.origin as? RattleCrate.Origin.Bazel)?.label + (if (dependency.isTestOnly) "?test" else "") + (if (dependency.isImplicit) "?implicit" else "")
                    },
                ).joinToString("\t")
            } + alone.sortedBy { it.path }.joinToString("") { "alone\t${it.path.removePrefix(path)}\n" })
            val sourcesOf = HashMap<RattleCrate, MutableList<String>>()
            for ((file, found) in owners) for (crate in found) sourcesOf.getOrPut(crate) { ArrayList() } += file.path.removePrefix(path)
            File("$dump.files").writeText(ofRules.joinToString("\n", postfix = "\n") { crate ->
                bazel(crate).label + "\t" + sourcesOf[crate].orEmpty().sorted().joinToString(",")
            })
        }

        assertTrue("the checkout has crates", ofRules.size > 100)
        assertEquals("BUILD files that took too long to run", emptyList<String>(), model.incompleteBuildFiles.map { it.path })
        assertEquals("labels that lead to no crate", emptyList<String>(), unresolved)
        assertEquals("labels that only a name resolves", emptyList<String>(), guessed)
        // a root may be missing only where a rule generates it, and then it is a label and no path
        assertEquals("roots that should be files", emptyList<String>(), rootless.filter { !it.rootPath.startsWith("//") }.map { it.toString() })
        assertEquals("Rattle source files in no crate", 0, owners.count { it.key.extension == "rt" && it.value.isEmpty() })
    }

    /**
     * Compares the crates with what Bazel itself made of the BUILD files, where the checkout has that: the Bazel
     * plugin's sync leaves a `NAME.intellij-info.txt` in `bazel-bin` for each target that it looked at, with the
     * target's kind, its `deps` and its `srcs`. Every `rattle_library` and `rattle_binary` exports a filegroup
     * NAME_files (rules.bzl `_export_files`), so those tell every call of the two macros.
     */
    fun testTheCratesAgreeWithWhatBazelMadeOfTheCheckout() {
        val root = checkout() ?: return
        val model = RattleCrateModelBuilder(listOf(root)).build()
        var compared = 0
        for (workspace in model.workspaceRoots) {
            val output = Path.of(workspace.path, "bazel-bin")
            if (!output.isDirectory()) continue
            val targets = Files.walk(output, FileVisitOption.FOLLOW_LINKS).use { paths ->
                paths.filter { it.name.endsWith(".intellij-info.txt") }.map { BazelTargetInfo.read(it.readText()) }.toList().filterNotNull()
            }
            if (targets.isEmpty()) continue
            compared++
            compare(model, workspace, targets)
        }
        if (compared == 0) println("[corpus] no output of a Bazel sync in the checkout: nothing to compare with")
    }

    private class BazelTargetInfo(val label: String, val kind: String, val dependencies: List<String>, val sources: List<String>) {
        companion object {
            private val KIND = Regex("""^kind: "([^"]*)"""", RegexOption.MULTILINE)
            private val LABEL = Regex("""^key \{\n(?:  configuration: "[^"]*"\n)?  label: "([^"]*)"""", RegexOption.MULTILINE)
            private val DEPENDENCY = Regex("""^deps \{\n  target \{\n(?:    configuration: "[^"]*"\n)?    label: "([^"]*)"""", RegexOption.MULTILINE)
            private val SOURCE = Regex("""^srcs \{\n(?:  is_external: \w+\n)?(?:  is_source: \w+\n)?  relative_path: "([^"]*)"""", RegexOption.MULTILINE)

            fun read(text: String): BazelTargetInfo? {
                val label = LABEL.find(text)?.groupValues?.get(1) ?: return null
                val kind = KIND.find(text)?.groupValues?.get(1) ?: return null
                return BazelTargetInfo(label, kind, DEPENDENCY.findAll(text).map { it.groupValues[1] }.toList(), SOURCE.findAll(text).map { it.groupValues[1] }.toList())
            }
        }
    }

    private fun compare(model: RattleCrateModel, workspace: VirtualFile, targets: List<BazelTargetInfo>) {
        val crates = model.crates.filter { it.origin is RattleCrate.Origin.Bazel && bazel(it).workspaceRoot == workspace }
        val byTarget = HashMap<String, RattleCrate>()
        for (crate in crates) for (target in bazel(crate).targets) byTarget["//${bazel(crate).packagePath}:$target"] = crate
        fun crateOf(label: String): RattleCrate? =
            byTarget[label] ?: byTarget[label.removeSuffix(".tests")] ?: byTarget[label.removeSuffix(".crate")]

        // 1. the calls of the macros
        val exported = targets.filter { it.kind == "filegroup" && it.label.endsWith("_files") }.map { it.label }.toSet()
        val expected = byTarget.keys.map { it + "_files" }.toSet()
        println("[corpus] ${workspace.path}: Bazel has ${exported.size} NAME_files, the crates have ${expected.size} targets")
        assertEquals("calls of rattle_library and rattle_binary that only Bazel has", emptyList<String>(), (exported - expected).sorted())
        assertEquals("calls of rattle_library and rattle_binary that only the reader has", emptyList<String>(), (expected - exported).sorted())

        // 2. the tests
        val tests = targets.count { it.kind == "_crate_test" }
        println("[corpus] Bazel has $tests rattle_test targets, the crates have ${crates.count { it.isTestHarness }} harnesses")
        assertEquals(2 * tests, crates.count { it.isTestHarness })

        // 3. the dependencies and the sources of the binaries; a binary with foreign code has them in its NAME.crate
        val binaries = targets.filter { it.kind == "_binary" }
        val problems = ArrayList<String>()
        val dependenciesInBazel = HashMap<RattleCrate, MutableSet<RattleCrate>>()
        for (binary in binaries) {
            val crate = crateOf(binary.label)
            if (crate == null) {
                problems += "${binary.label} is no crate"
                continue
            }
            val named = dependenciesInBazel.getOrPut(crate) { HashSet() }
            for (label in binary.dependencies) crateOf(label)?.let { named += it } ?: run { problems += "${binary.label}: its dependency $label is no crate" }
            for (source in binary.sources.filter { it.endsWith(".rt") || it.endsWith(".rs") }) {
                val file = workspace.findFileByRelativePath(source)
                if (file == null || crate !in model.cratesOf(file)) problems += "${binary.label}: its source $source is not in $crate"
            }
        }
        for ((crate, named) in dependenciesInBazel) {
            val mine = crate.dependencies.filter { !it.isTestOnly }.map { it.crate }.toSet()
            if (mine != named) problems += "$crate depends on ${named.map { it.name }.sorted()} in Bazel and on ${mine.map { it.name }.sorted()} here"
        }
        println("[corpus] Bazel has ${binaries.size} binaries of ${dependenciesInBazel.size} crates; ${problems.size} differences")
        assertEquals("differences in the dependencies and the sources of binaries", emptyList<String>(), problems)
    }
}
