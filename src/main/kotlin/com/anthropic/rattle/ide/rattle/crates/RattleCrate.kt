package com.anthropic.rattle.ide.rattle.crates

import com.intellij.openapi.vfs.VirtualFile
import java.util.concurrent.ConcurrentHashMap

/**
 * A crate of the project: a root file, a name, and the crates that its code can name.
 *
 * A crate comes from a rule of a BUILD file ([Origin.Bazel]) or, where there is no rule, from a `lib.rt` or a
 * `main.rt`, or from a file that stands alone ([Origin.Detected]). Crates are compared by identity and belong to
 * one [RattleCrateModel]; to tell that a crate of a later model is the same one, compare [id].
 */
class RattleCrate internal constructor(
    /** What other crates write to name it. For a rule it is the target's name up to the first dot, so `app.o3` is `app`. */
    val name: String,
    val kind: Kind,
    val origin: Origin,
    /**
     * The file of the root module. Null when a rule names a root that the source tree does not have: a file that a
     * `genrule` writes, a file of a repository outside the project, or a default `src/lib.rt` that is missing.
     */
    val rootFile: VirtualFile?,
    /** The path of the root, or for a root that is not a file of the project, the label that names it. */
    val rootPath: String,
    internal val model: RattleCrateModel,
    private val rule: BazelCrateRule?,
    /**
     * Whether it is a crate of the standard library, which may declare lang items and the prelude. proofs.bzl
     * `is_library`: "Only a crate in its own folder of //library is the standard library's." A detected crate is
     * one when it has a name that the compiler keeps for the library (resolve/definitions.rt
     * `claims_to_be_library`).
     */
    val isStandardLibrary: Boolean,
    /** Whether it is a file with no `lib.rt` or `main.rt` above it, which is a crate of its own. */
    val isStandaloneFile: Boolean = false,
) {
    /**
     * A [LIBRARY] is what `rattle_library` declares, or a `lib.rt`; a [BINARY] has a `main`: a `rattle_binary`, a
     * `main.rt`, or a file that stands alone. A rule may list either kind in its `deps`; a crate with no rule can name
     * only libraries.
     */
    enum class Kind { LIBRARY, BINARY }

    sealed interface Origin {
        /**
         * [label] is `//package:target` of the rule in its repository, whose root directory is [workspaceRoot].
         * [targets] has the names of all the rules of the package that build this source: `app`, `app.o3`.
         * [rule] is the macro that declares it: `rattle_library`, `rattle_binary`, or `rattle_test` for a harness.
         */
        class Bazel(
            val label: String,
            val buildFile: VirtualFile,
            val workspaceRoot: VirtualFile,
            val packagePath: String,
            val targets: List<String>,
            val rule: String,
        ) : Origin {
            override fun toString(): String = label
        }

        /** Found with no rule: a `lib.rt`, a `main.rt`, or a file that stands alone. */
        data object Detected : Origin
    }

    /**
     * A crate that the code of this one can name.
     *
     * [name] is what the code writes: `std` in `std::vec::Vec`. [crate] is what it means; [alternatives] are the
     * other crates that it can mean: the other branches of a `select`, or for a detected crate the other libraries
     * of that name that are as near.
     */
    class Dependency internal constructor(
        val name: String,
        val crate: RattleCrate,
        val alternatives: List<RattleCrate>,
        /** The label in the BUILD file, or null for a detected crate. */
        val label: String?,
        /** From `test_deps`: only the crate's tests can name it. */
        val isTestOnly: Boolean,
        /** Added by the macro and not written in the BUILD file: `//library/core`, and `//library/std` of a harness. */
        val isImplicit: Boolean,
        /** Found by its name and not by a label: always so for a detected crate, and for a label that leads nowhere. */
        val isGuessed: Boolean,
    ) {
        override fun toString(): String = "$name -> $crate"
    }

    /** A label of `deps` or `test_deps` that leads to no crate, and that no library of the project has the name of. */
    class UnresolvedDependency internal constructor(val label: String, val reason: String, val isTestOnly: Boolean, val isImplicit: Boolean) {
        override fun toString(): String = "$label ($reason)"
    }

    /** Tells the same crate in a later model: the repository and label of a rule, or the path of a detected root. */
    val id: String
        get() = when (origin) {
            is Origin.Bazel -> "bazel:${origin.workspaceRoot.path}${origin.label}"
            Origin.Detected -> "detected:$rootPath"
        }

    /** Whether the root is a `.rs` file, which is in the Rust dialect and names `std` as `core` and `alloc` too. */
    val isRustRoot: Boolean get() = rootPath.endsWith(".rs")

    /** Whether it is one of the two programs that a `rattle_test` builds to run the tests of another crate. */
    val isTestHarness: Boolean get() = rule?.isTestHarness == true

    /** `crate_features`: the features that `cfg(feature = "...")` finds in its `.rs` files. */
    val features: List<String> get() = rule?.features.orEmpty()

    /** `crate_edition` of its `.rs` files, or null for the default. */
    val edition: String? get() = rule?.edition

    /** `crate_env`: what `env!` and `option_env!` find. */
    val environment: Map<String, String> get() = rule?.environment.orEmpty()

    /** `debug_assertions`: whether `cfg(debug_assertions)` holds in its `.rs` files. */
    val debugAssertions: Boolean get() = rule?.debugAssertions != false

    /** Where it is, to tell which of two crates is nearer to a file. */
    internal val location: String get() = rootFile?.path ?: (origin as? Origin.Bazel)?.buildFile?.path ?: rootPath

    internal var declaredDependencies: List<Dependency>? = null
    internal var declaredUnresolved: List<UnresolvedDependency> = emptyList()
    private val guessed = ConcurrentHashMap<String, List<RattleCrate>>()

    /**
     * The crates that it depends on directly.
     *
     * For a rule they are those of `deps` and `test_deps`, and what the macro adds. Only these can be named: the
     * compiler is given the interfaces of the direct dependencies alone (rules.bzl `_run_source_step`), and a name
     * is looked up among them (compiler/resolve `Names::given_crate`, `Names::dependency`).
     *
     * A detected crate has no such list, so it may name every library of the project, the nearest one of each name.
     */
    val dependencies: List<Dependency> by lazy {
        if (origin is Origin.Bazel) declaredDependencies.orEmpty() else model.guessedDependencies(this)
    }

    /** The labels of the rule that lead to no crate. They are missing from [dependencies]. */
    val unresolvedDependencies: List<UnresolvedDependency> get() = declaredUnresolved

    private val dependenciesByName: Map<String, Dependency> by lazy {
        LinkedHashMap<String, Dependency>().also { byName -> for (dependency in dependencies) byName.putIfAbsent(dependency.name, dependency) }
    }

    /**
     * What `name::...`, `::name` or `extern crate name` means in this crate, as `Names::given_crate` of the
     * compiler finds it; null when the crate cannot name it. Below a `.rs` root that depends on `std`, `core` and
     * `alloc` both mean `std` (resolve/collect/options.rt `read_libraries`).
     *
     * `core` is found in every crate of a rule but one with `uses_core = False`; `std` and `alloc` only where
     * `deps` has them. A dependency of a dependency is not found. A crate of `test_deps` is found, though only the
     * tests of the crate may name it; [findDependency] tells which it is.
     *
     * The crate's own name is not found here: `extern crate self as name` is the root's to declare.
     */
    fun dependency(name: String): RattleCrate? = findDependency(name)?.crate

    /** Like [dependency], with how the crate was found. For `core` below a `.rs` root it gives the dependency on `std`. */
    fun findDependency(name: String): Dependency? {
        if (origin !is Origin.Bazel) {
            val found = guessed.computeIfAbsent(name) { model.nearestLibraries(it, this) }
            return found.firstOrNull()?.let { Dependency(name, it, found.drop(1), null, isTestOnly = false, isImplicit = false, isGuessed = true) }
        }
        if (isRustRoot && (name == "core" || name == "alloc")) dependenciesByName["std"]?.let { return it }
        return dependenciesByName[name]
    }

    /** Every name that [dependency] finds, with its crate: what a completion after `use ` can offer. */
    val nameableCrates: Map<String, RattleCrate> by lazy {
        LinkedHashMap<String, RattleCrate>().also { names ->
            for (dependency in dependencies) names.putIfAbsent(dependency.name, dependency.crate)
            val std = names["std"]
            if (isRustRoot && std != null) {
                names["core"] = std
                names["alloc"] = std
            }
        }
    }

    /** The crates that it depends on, directly or through others, without itself. Their items can reach its code through re-exports. */
    val transitiveDependencies: Set<RattleCrate> by lazy { closure { crate -> crate.dependencies.flatMap { listOf(it.crate) + it.alternatives } } }

    /** The crates that depend on it directly: the only ones that can name it. */
    val dependents: Set<RattleCrate> get() = model.dependentsOf(this)

    /** The crates that depend on it, directly or through others, without itself: where a usage of its items can be. */
    val transitiveDependents: Set<RattleCrate> by lazy { closure { it.dependents } }

    /**
     * Whether [file] is among the sources that the crate is built from. The module tree decides whether it is a
     * module of the crate; see [RattleCrateModel.cratesOf].
     */
    fun mayContain(file: VirtualFile): Boolean = this in model.cratesOf(file)

    private fun closure(next: (RattleCrate) -> Collection<RattleCrate>): Set<RattleCrate> {
        val seen = LinkedHashSet<RattleCrate>()
        val pending = ArrayDeque(next(this))
        while (pending.isNotEmpty()) {
            val crate = pending.removeFirst()
            if (crate !== this && seen.add(crate)) pending += next(crate)
        }
        return seen
    }

    override fun toString(): String = if (origin is Origin.Bazel) "$name (${origin.label})" else "$name ($rootPath)"
}
