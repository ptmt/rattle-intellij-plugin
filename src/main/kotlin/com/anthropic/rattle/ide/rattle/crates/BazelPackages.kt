package com.anthropic.rattle.ide.rattle.crates

import com.intellij.openapi.vfs.VirtualFile

/** A target that is no crate: an `alias`, a `genrule`, a `theorem_test`. [attributes] are those of the call. */
internal class BazelTarget(val kind: String, val name: String, val attributes: Map<String, Any>)

/**
 * A crate that a BUILD file declares, with what `rattle_library`, `rattle_binary` or `rattle_test` of
 * `bazel/rules.bzl` make of their arguments. Labels are kept as written; the graph resolves them.
 */
internal class BazelCrateRule(
    val kind: RattleCrate.Kind,
    /** The name of the target, which is the crate's up to the first dot. */
    val name: String,
    /** `rattle_library`, `rattle_binary` or `rattle_test`. */
    val macro: String,
    /** The `root` attribute. Null with [hasRoot] means that the reader could not tell what the attribute names. */
    val root: BazelLabelReference?,
    val hasRoot: Boolean,
    /** The `srcs` attribute, or null for the default, which is the `src/` of the package. */
    val sources: List<BazelLabelReference>?,
    val dependencies: List<BazelLabelReference>,
    val testDependencies: List<BazelLabelReference>,
    /** What the macro adds to `deps`: `//library/core`, and `//library/std` for a test's harness. */
    val implicitDependencies: List<BazelLabelReference>,
    val features: List<String>,
    val edition: String?,
    val environment: Map<String, String>,
    val debugAssertions: Boolean,
    val isTestHarness: Boolean,
) {
    /** rules.bzl: "A crate is identified by its target's name alone"; proofs.bzl `crate_name`: `ctx.label.name.partition(".")[0]`. */
    val crateName: String get() = name.substringBefore('.')

    /** `src/lib` or `src/main`, which `_root` of rules.bzl looks for with `.rs` and `.rt` when there is no `root`. */
    val defaultRootStem: String get() = if (kind == RattleCrate.Kind.LIBRARY) "src/lib" else "src/main"
}

/** What one BUILD file declares. */
internal class BazelPackage(val workspace: BazelWorkspace, val path: String, val directory: VirtualFile, val buildFile: VirtualFile) {
    val crateRules: MutableList<BazelCrateRule> = ArrayList()
    val targets: MutableMap<String, BazelTarget> = LinkedHashMap()

    /** False when the reader gave up before the end of the file. */
    var isComplete: Boolean = true

    override fun toString(): String = "//$path"
}

/** The labels that the value of an attribute names, relative to [packagePath] of [workspace]. What is unknown is left out. */
internal fun labelsOf(value: Any?, workspace: BazelWorkspace, packagePath: String): List<BazelLabelReference> = when (value) {
    is String -> listOfNotNull(BazelLabel.parse(value, packagePath)?.let { BazelLabelReference(it, workspace) })
    is BazelLabelValue -> listOf(value.reference)
    is StarlarkSelect -> value.options.flatMap { labelsOf(it, workspace, packagePath) }
    is StarlarkTuple -> value.items.flatMap { labelsOf(it, workspace, packagePath) }
    is List<*> -> value.flatMap { labelsOf(it, workspace, packagePath) }
    else -> emptyList()
}

/**
 * Reads BUILD files: runs them, with the .bzl files that they load, and records the rules that they call.
 *
 * The three macros that make crates are not run from `bazel/rules.bzl`; the reader knows what they do (see
 * [crateRule] and [testRule]), since their file may be outside the project and since they end in rules whose
 * actions are of no use here. Any other macro is run from its .bzl file, so a wrapper like `program_test` of
 * `tests/defs.bzl` declares the crates that it declares in Bazel, and a rule of the same name from another file,
 * like the `program_test` of `compiler/typeck/tests/defs.bzl`, declares none.
 *
 * Not safe for use from several threads; one reader serves one build of the graph.
 */
internal class BazelPackageReader(private val workspaces: BazelWorkspaces, private val sources: StarlarkSources) {
    /** The file that runs: its repository, and the package that its relative labels are in. */
    private class FileContext(val workspace: BazelWorkspace, val packagePath: String)

    private val modules = HashMap<VirtualFile, StarlarkModule?>()
    private val loading = HashSet<VirtualFile>()
    private val rulesFiles = HashMap<VirtualFile, Boolean>()

    /** The package whose BUILD file runs. Null while a .bzl file is loaded, which declares nothing. */
    private var current: BazelPackage? = null

    fun read(workspace: BazelWorkspace, path: String, directory: VirtualFile, buildFile: VirtualFile): BazelPackage {
        val result = BazelPackage(workspace, path, directory, buildFile)
        val file = sources.parse(buildFile) ?: return result
        val outer = current
        current = result
        try {
            result.isComplete = StarlarkInterpreter().run(file, FileModule(FileContext(workspace, path)))
        } finally {
            current = outer
        }
        return result
    }

    private inner class FileModule(val file: FileContext) : StarlarkModule(file) {
        override fun load(label: String, symbol: String): Any = loaded(file, label, symbol)
        override fun predeclared(name: String): Any? = predeclared[name]

        // A BUILD file with no `load` still means the Rattle rules by their names.
        override fun undefined(name: String): Any = rattleRule(name, null) ?: Declarator(name)
    }

    /** A rule or a function that the reader does not know. A call with a `name` declares a target of that kind. */
    private inner class Declarator(private var kind: String?) : StarlarkCallable, StarlarkExported {
        override fun exportedAs(name: String) {
            if (kind == null) kind = name
        }

        override fun call(arguments: StarlarkArguments, interpreter: StarlarkInterpreter): Any {
            val name = arguments.named["name"] as? String ?: return StarlarkUnknown
            val pkg = current ?: return StarlarkUnknown
            pkg.targets.putIfAbsent(name, BazelTarget(kind ?: "rule", name, arguments.named))
            return StarlarkNone
        }
    }

    // ---- load ----

    private fun loaded(from: FileContext, label: String, symbol: String): Any {
        val file = BazelLabel.parse(label, from.packagePath)?.let { fileOf(BazelLabelReference(it, from.workspace)) }
        if (file != null) {
            val workspace = workspaces.of(file) ?: from.workspace
            if (isRattleRules(file)) {
                // `Label("//library/core")` of that file is in the repository that holds `bazel/rules.bzl`
                val home = file.parent?.parent?.let { top -> workspaces.all.firstOrNull { it.root == top } } ?: workspace
                return rattleRule(symbol, home) ?: Declarator(symbol)
            }
            module(workspace, file)?.globals?.get(symbol)?.let { return it }
        }
        return rattleRule(symbol, null) ?: Declarator(symbol)
    }

    /** The file that a label names, when the project has it. */
    private fun fileOf(reference: BazelLabelReference): VirtualFile? {
        val base = reference.base ?: return null
        val workspace = reference.label.repository?.let { workspaces.repository(base, it) ?: return null } ?: base
        val directory = if (reference.label.packagePath.isEmpty()) workspace.root else workspace.root.findFileByRelativePath(reference.label.packagePath)
        return directory?.findFileByRelativePath(reference.label.name)?.takeIf { !it.isDirectory }
    }

    private fun module(workspace: BazelWorkspace, file: VirtualFile): StarlarkModule? {
        if (modules.containsKey(file)) return modules[file]
        if (!loading.add(file)) return null // a file that loads itself, which Bazel rejects
        val parsed = sources.parse(file)
        val outer = current
        current = null
        try {
            val module = parsed?.let { FileModule(FileContext(workspace, packageOf(workspace, file))).also { module -> StarlarkInterpreter().run(parsed, module) } }
            modules[file] = module
            return module
        } finally {
            current = outer
            loading.remove(file)
        }
    }

    /** The path of the package that [file] is in: the nearest directory above it with a BUILD file. */
    private fun packageOf(workspace: BazelWorkspace, file: VirtualFile): String {
        var directory = file.parent
        while (directory != null && directory != workspace.root) {
            if (BazelGlob.isPackage(directory)) break
            directory = directory.parent
        }
        return directory?.let(workspace::pathOf) ?: ""
    }

    /** Whether [file] is `bazel/rules.bzl` of Rattle: a `rules.bzl` that defines the two macros. */
    private fun isRattleRules(file: VirtualFile): Boolean = file.name == "rules.bzl" && rulesFiles.getOrPut(file) {
        val defined = sources.parse(file)?.statements?.mapNotNull { (it as? StarlarkDef)?.name }.orEmpty()
        "rattle_library" in defined && "rattle_binary" in defined
    }

    // ---- the Rattle rules ----

    /** [home] is the repository of the rules, or null when the BUILD file does not tell. */
    private fun rattleRule(name: String, home: BazelWorkspace?): Any? = when (name) {
        "rattle_library" -> crateRule(RattleCrate.Kind.LIBRARY, name, LIBRARY_PARAMETERS, home)
        "rattle_binary" -> crateRule(RattleCrate.Kind.BINARY, name, BINARY_PARAMETERS, home)
        "rattle_test" -> testRule(home)
        else -> null
    }

    private fun attributes(arguments: StarlarkArguments, parameters: List<String>): Map<String, Any> {
        val all = LinkedHashMap<String, Any>()
        arguments.positional.forEachIndexed { index, value -> parameters.getOrNull(index)?.let { all[it] = value } }
        all.putAll(arguments.named)
        return all
    }

    private fun homeLabel(home: BazelWorkspace?, packagePath: String, name: String) = BazelLabelReference(BazelLabel(null, packagePath, name), home)

    /**
     * `rattle_library` and `rattle_binary` of rules.bzl:
     * - the root is the `root` attribute, or `_root("src/lib", ...)` / `_root("src/main", ...)`;
     * - `_defaults`: `deps` is `[Label("//library/core")] if uses_core` and then the `deps` of the call, `srcs` is
     *   a `glob` of all that is below `src/`, and `srcs` and `root` give way to an attribute of the call (`| kwargs`);
     * - `rattle_binary` calls `_defaults(..., True)`: a binary always has `core`;
     * - `_with_tests`: NAME.tests is the same crate with `deps + test_deps`.
     */
    private fun crateRule(kind: RattleCrate.Kind, macro: String, parameters: List<String>, home: BazelWorkspace?) = StarlarkCallable { arguments, _ ->
        val pkg = current ?: return@StarlarkCallable StarlarkNone
        val attributes = attributes(arguments, parameters)
        val name = attributes["name"] as? String ?: return@StarlarkCallable StarlarkNone
        val usesCore = kind == RattleCrate.Kind.BINARY || attributes["uses_core"] != false
        pkg.crateRules += declared(
            pkg, kind, name, macro, attributes,
            root = attributes["root"]?.let { labelsOf(it, pkg.workspace, pkg.path).firstOrNull() },
            hasRoot = attributes.containsKey("root"),
            sources = attributes["srcs"]?.let { labelsOf(it, pkg.workspace, pkg.path) },
            dependencies = labelsOf(attributes["deps"], pkg.workspace, pkg.path),
            implicitDependencies = if (usesCore) listOf(homeLabel(home, "library/core", "core")) else emptyList(),
            isTestHarness = false,
        )
        StarlarkNone
    }

    /**
     * `rattle_test(name, crate)` of rules.bzl declares two binaries, NAME_harness and NAME_io_harness (`_harness`).
     * Their roots are `plain.rt` and `with_io.rt` of `//bazel/harness` in the repository of the rules, with
     * `protocol.rt` beside them, and their `deps` are the NAME.tests of the crate and `//library/std`, with the
     * `core` of every binary.
     */
    private fun testRule(home: BazelWorkspace?) = StarlarkCallable { arguments, _ ->
        val pkg = current ?: return@StarlarkCallable StarlarkNone
        val attributes = attributes(arguments, TEST_PARAMETERS)
        val name = attributes["name"] as? String ?: return@StarlarkCallable StarlarkNone
        val tested = labelsOf(attributes["crate"], pkg.workspace, pkg.path).map {
            BazelLabelReference(it.label.copy(name = it.label.name + ".tests"), it.base)
        }
        // `_identifier`: "A foreign crate is named after its target, so that can't have a dot."
        val identifier = name.replace(".", "_")
        for ((suffix, root) in listOf("_harness" to "plain.rt", "_io_harness" to "with_io.rt")) {
            val rootLabel = homeLabel(home, "bazel/harness", root)
            pkg.crateRules += declared(
                pkg, RattleCrate.Kind.BINARY, identifier + suffix, "rattle_test", attributes,
                root = rootLabel,
                hasRoot = true,
                sources = listOf(rootLabel, homeLabel(home, "bazel/harness", "protocol.rt")),
                dependencies = tested,
                implicitDependencies = listOf(homeLabel(home, "library/std", "std"), homeLabel(home, "library/core", "core")),
                isTestHarness = true,
            )
        }
        pkg.targets.putIfAbsent(name, BazelTarget("_crate_test", name, arguments.named))
        StarlarkNone
    }

    private fun declared(
        pkg: BazelPackage,
        kind: RattleCrate.Kind,
        name: String,
        macro: String,
        attributes: Map<String, Any>,
        root: BazelLabelReference?,
        hasRoot: Boolean,
        sources: List<BazelLabelReference>?,
        dependencies: List<BazelLabelReference>,
        implicitDependencies: List<BazelLabelReference>,
        isTestHarness: Boolean,
    ) = BazelCrateRule(
        kind, name, macro, root, hasRoot, sources, dependencies,
        testDependencies = labelsOf(attributes["test_deps"], pkg.workspace, pkg.path),
        implicitDependencies = implicitDependencies,
        features = (attributes["crate_features"] as? List<*>).orEmpty().filterIsInstance<String>(),
        edition = (attributes["crate_edition"] as? String)?.takeIf { it.isNotEmpty() },
        environment = (attributes["crate_env"] as? Map<*, *>).orEmpty().entries
            .mapNotNull { (key, value) -> if (key is String && value is String) key to value else null }.toMap(),
        debugAssertions = attributes["debug_assertions"] != false,
        isTestHarness = isTestHarness,
    )

    // ---- what Bazel gives every file ----

    private fun function(body: (StarlarkArguments, StarlarkInterpreter) -> Any): StarlarkCallable = StarlarkCallable(body)

    private fun strings(value: Any?): List<String> = when (value) {
        is StarlarkTuple -> value.items.filterIsInstance<String>()
        is List<*> -> value.filterIsInstance<String>()
        else -> emptyList()
    }

    private val glob = function { arguments, _ ->
        val pkg = current ?: return@function StarlarkUnknown
        val include = strings(arguments.positional.getOrNull(0) ?: arguments.named["include"])
        val exclude = strings(arguments.positional.getOrNull(1) ?: arguments.named["exclude"])
        val excludeDirectories = (arguments.positional.getOrNull(2) ?: arguments.named["exclude_directories"]).let { it != 0L && it != false }
        ArrayList<Any>(BazelGlob.files(pkg.directory, include, exclude, excludeDirectories))
    }

    /**
     * `select({...})`. A build with no flags takes the default branch, so that one comes first. Lists are joined:
     * the crate then has the dependencies of every configuration.
     */
    private val select = function { arguments, _ ->
        val branches = arguments.positional.firstOrNull() as? Map<*, *> ?: return@function StarlarkUnknown
        val values = branches.entries.sortedBy { if (it.key == "//conditions:default") 0 else 1 }.mapNotNull { it.value }
        if (values.all { it is MutableList<*> }) {
            values.flatMapTo(LinkedHashSet<Any>()) { (it as List<*>).filterNotNull() }.toCollection(ArrayList())
        } else {
            StarlarkSelect(values)
        }
    }

    private val label = function { arguments, interpreter ->
        val text = arguments.positional.firstOrNull() as? String ?: return@function StarlarkUnknown
        // relative to the file that calls `Label`, not to the BUILD file that called its macro
        val file = interpreter.module?.context as? FileContext ?: return@function StarlarkUnknown
        BazelLabel.parse(text, file.packagePath)?.let { BazelLabelValue(BazelLabelReference(it, file.workspace)) } ?: StarlarkUnknown
    }

    private val packageRelativeLabel = function { arguments, _ ->
        val pkg = current ?: return@function StarlarkUnknown
        when (val value = arguments.positional.firstOrNull()) {
            is BazelLabelValue -> value
            is String -> BazelLabel.parse(value, pkg.path)?.let { BazelLabelValue(BazelLabelReference(it, pkg.workspace)) } ?: StarlarkUnknown
            else -> StarlarkUnknown
        }
    }

    private fun describe(pkg: BazelPackage, name: String): Any {
        pkg.targets[name]?.let { target ->
            return LinkedHashMap<Any, Any>(target.attributes).apply {
                put("name", target.name)
                put("kind", target.kind)
            }
        }
        val rule = pkg.crateRules.firstOrNull { it.name == name } ?: return StarlarkNone
        return LinkedHashMap<Any, Any>().apply {
            put("name", rule.name)
            put("kind", if (rule.kind == RattleCrate.Kind.LIBRARY) "_library" else "_binary")
        }
    }

    private val existingRule = function { arguments, _ ->
        val pkg = current ?: return@function StarlarkUnknown
        (arguments.positional.firstOrNull() as? String)?.let { describe(pkg, it) } ?: StarlarkUnknown
    }

    private val existingRules = function { _, _ ->
        val pkg = current ?: return@function StarlarkUnknown
        LinkedHashMap<Any, Any>().apply {
            for (name in pkg.targets.keys + pkg.crateRules.map { it.name }) put(name, describe(pkg, name))
        }
    }

    /** `rule(...)`: a call of its value declares a target, whose kind is the name that the value is assigned to. */
    private val rule = function { _, _ -> Declarator(null) }

    /** `macro(implementation = ...)`: a call of its value runs the implementation with the attributes. */
    private val macro = function { arguments, _ ->
        val implementation = arguments.named["implementation"] ?: return@function StarlarkUnknown
        function { inner, interpreter -> interpreter.call(implementation, inner) }
    }

    private val struct = function { arguments, _ ->
        val fields = HashMap(arguments.named)
        object : StarlarkObject {
            override fun attribute(name: String): Any? = fields[name]
        }
    }

    private val predeclared: Map<String, Any> = HashMap<String, Any>().apply {
        put("glob", glob)
        put("select", select)
        put("Label", label)
        put("rule", rule)
        put("macro", macro)
        put("struct", struct)
        put("package_relative_label", packageRelativeLabel)
        put("existing_rule", existingRule)
        put("existing_rules", existingRules)
        put("package_name", function { _, _ -> current?.path ?: StarlarkUnknown })
        put("repository_name", function { _, _ -> "@" })
        put("repo_name", function { _, _ -> "" })
        put("module_name", function { _, _ -> current?.workspace?.moduleName ?: StarlarkNone })
        put("subpackages", function { _, _ -> ArrayList<Any>() })
        val functions = HashMap(this)
        // `native.glob`, `native.filegroup`: the functions above, and any rule by its name
        put("native", object : StarlarkObject {
            override fun attribute(name: String): Any = functions[name] ?: Declarator(name)
        })
    }

    private companion object {
        /** The parameters that a call may give without their names, in the order of rules.bzl. */
        val LIBRARY_PARAMETERS = listOf("name", "deps", "cc_deps", "rust_deps", "uses_core", "test_deps", "unproved_tests")
        val BINARY_PARAMETERS = listOf(
            "name", "deps", "cc_deps", "rust_deps", "axioms", "stack_size", "table_space", "foreign_stack", "test_deps", "unproved_tests",
        )
        val TEST_PARAMETERS = listOf("name", "crate")
    }
}
