package com.anthropic.rattle.ide.rattle.crates

import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile

/**
 * A Bazel repository in the project: a directory with a `MODULE.bazel`, a `REPO.bazel` or a `WORKSPACE` file, whose
 * `//package` labels are paths from it. BUILD files with no such directory above them are in an [isImplicit] one at
 * the top of the project, so that a test or a folder with no module file still has labels.
 */
internal class BazelWorkspace(val root: VirtualFile, val isImplicit: Boolean) {
    /** `module(name = ...)` of MODULE.bazel, or `workspace(name = ...)` of WORKSPACE. */
    var moduleName: String? = null

    /** The name that code writes after `@`, by the name of the module: `bazel_dep(name = ..., repo_name = ...)`. */
    val dependencies: MutableMap<String, String> = HashMap()

    /** Where a module is on the disk, from this root: `local_path_override(module_name = ..., path = ...)`. */
    val localPaths: MutableMap<String, String> = HashMap()

    /** The directories that hold no package: `ignore_directories([...])` of REPO.bazel and the lines of `.bazelignore`. */
    val ignored: MutableList<List<String>> = ArrayList()

    /** The packages that were read, by their path. A path with no BUILD file has null. */
    val packages: MutableMap<String, BazelPackage?> = HashMap()

    /** Whether this is the repository of the Rattle toolchain: the one that `Label("//library/core")` of its rules means. */
    val isRattleHome: Boolean by lazy {
        moduleName == RATTLE_MODULE || root.findFileByRelativePath("bazel/rules.bzl")?.isDirectory == false
    }

    /** The path of [file] from the root, with no slash at either end; null when it is not below the root. */
    fun pathOf(file: VirtualFile): String? = VfsUtilCore.getRelativePath(file, root, '/')

    /** Whether Bazel leaves the directory at [path] out of this repository. */
    fun ignores(path: String): Boolean {
        if (ignored.isEmpty() || path.isEmpty()) return false
        val segments = path.split('/')
        return ignored.any { pattern -> (1..segments.size).any { BazelGlob.matches(pattern, 0, segments.subList(0, it), 0) } }
    }

    override fun toString(): String = moduleName ?: root.path

    companion object {
        const val RATTLE_MODULE = "rattle"
    }
}

/** The repositories of a project, and what `@name` means in each. */
internal class BazelWorkspaces(private val sources: StarlarkSources) {
    private val byRoot = LinkedHashMap<VirtualFile, BazelWorkspace>()

    val all: Collection<BazelWorkspace> get() = byRoot.values

    fun register(root: VirtualFile, isImplicit: Boolean = false): BazelWorkspace =
        byRoot[root] ?: BazelWorkspace(root, isImplicit).also {
            byRoot[root] = it
            read(it)
        }

    /** The repository that [file] is in: the nearest registered root at or above it. */
    fun of(file: VirtualFile): BazelWorkspace? {
        var directory: VirtualFile? = if (file.isDirectory) file else file.parent
        while (directory != null) {
            byRoot[directory]?.let { return it }
            directory = directory.parent
        }
        return null
    }

    /**
     * What `@name` means in a file of [from]: the repository itself by its own name, a module that a
     * `local_path_override` places on the disk, or else a repository of the project whose module has that name.
     * Null for a repository that the project does not hold, like one that Bazel downloads.
     */
    fun repository(from: BazelWorkspace, name: String): BazelWorkspace? {
        // `@@rattle+` and `@@rattle~1.0` are canonical names of the module `rattle`; `@@` and `@` are the main repository
        val plain = name.substringBefore('+').substringBefore('~')
        if (plain.isEmpty() || plain == "_main" || plain == from.moduleName) return from
        val module = from.dependencies[plain] ?: plain
        if (module == from.moduleName) return from
        from.localPaths[module]?.let { path ->
            from.root.findFileByRelativePath(path)?.takeIf { it.isDirectory }?.let { return register(it) }
        }
        return byRoot.values.firstOrNull { it.moduleName == module }
    }

    /** The repository that the labels of the Rattle rules are in, for a BUILD file of [from] that does not say where its rules come from. */
    fun rattleHome(from: BazelWorkspace): BazelWorkspace =
        if (from.isRattleHome) from else byRoot.values.firstOrNull { it.isRattleHome } ?: repository(from, BazelWorkspace.RATTLE_MODULE) ?: from

    private fun read(workspace: BazelWorkspace) {
        val root = workspace.root
        for (name in MODULE_FILES) {
            val file = root.findChild(name) ?: continue
            for ((function, arguments) in directives(file)) {
                fun text(parameter: String): String? = arguments.named[parameter] as? String
                when (function) {
                    "module", "workspace" -> if (workspace.moduleName == null) workspace.moduleName = text("name")
                    "bazel_dep" -> text("name")?.let { workspace.dependencies[text("repo_name") ?: it] = it }
                    "local_path_override" -> text("module_name")?.let { module -> text("path")?.let { workspace.localPaths[module] = it } }
                    "local_repository", "new_local_repository" -> text("name")?.let { name -> text("path")?.let { workspace.localPaths[name] = it } }
                    "ignore_directories" -> for (pattern in (arguments.positional.firstOrNull() as? List<*>).orEmpty()) {
                        (pattern as? String)?.let(::segments)?.let { workspace.ignored += it }
                    }
                }
            }
        }
        root.findChild(".bazelignore")?.let { file ->
            for (line in sources.lines(file)) {
                val path = line.trim()
                if (path.isNotEmpty() && !path.startsWith("#")) workspace.ignored += segments(path)
            }
        }
    }

    private fun segments(path: String): List<String> = path.split('/').filter { it.isNotEmpty() && it != "." }

    /** The calls at the top of a module file, each with the name of its function. */
    private fun directives(file: VirtualFile): List<Pair<String, StarlarkArguments>> {
        val parsed = sources.parse(file) ?: return emptyList()
        val calls = ArrayList<Pair<String, StarlarkArguments>>()
        fun recorder(name: String): StarlarkCallable = StarlarkCallable { arguments, _ ->
            calls += name to arguments
            // `local_repository = use_repo_rule("...", "local_repository")`
            val rule = if (name == "use_repo_rule") arguments.positional.getOrNull(1) as? String else null
            if (rule != null) recorder(rule) else StarlarkUnknown
        }
        StarlarkInterpreter().run(parsed, object : StarlarkModule() {
            override fun undefined(name: String): Any = recorder(name)
        })
        return calls
    }

    companion object {
        /** The files that make a directory the root of a repository. */
        val MARKERS = listOf("MODULE.bazel", "REPO.bazel", "WORKSPACE.bazel", "WORKSPACE")
        private val MODULE_FILES = listOf("MODULE.bazel", "WORKSPACE.bazel", "WORKSPACE", "REPO.bazel")

        fun isRoot(directory: VirtualFile): Boolean = MARKERS.any { directory.findChild(it)?.isDirectory == false }
    }
}
