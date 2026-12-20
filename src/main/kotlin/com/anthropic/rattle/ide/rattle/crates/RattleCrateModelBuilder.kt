package com.anthropic.rattle.ide.rattle.crates

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.vfs.VFileProperty
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileVisitor

/**
 * Makes a [RattleCrateModel] of the directories [roots] and all below them.
 *
 * It reads virtual files and nothing else of the IDE: no project, no index and no PSI. So it runs on the files of a
 * test, on a checkout that no project has open, and while the indexes are being built.
 *
 * The files are found by one walk over [roots], which collects the BUILD files, the roots of Bazel repositories and
 * the `lib.rt` and `main.rt` files. A walk and not `FilenameIndex`, because the index is not there in dumb mode and
 * a crate is needed to build the indexes of the stages above; one walk also sees the three kinds of files in one
 * state. It does not follow symbolic links, so Bazel's `bazel-bin` and `bazel-out` stay out, and it does not enter
 * directories whose name starts with a dot or that [skip] rejects.
 */
internal class RattleCrateModelBuilder(
    private val roots: List<VirtualFile>,
    private val sources: StarlarkSources = StarlarkSources(),
    private val skip: (VirtualFile) -> Boolean = { false },
) {
    private val model = RattleCrateModel()
    private val workspaces = BazelWorkspaces(sources)
    private val reader = BazelPackageReader(workspaces, sources)

    private class Root(val file: VirtualFile?, val path: String)
    private class Declared(val crate: RattleCrate, val rules: List<BazelCrateRule>, val pkg: BazelPackage)
    private class Missing(val reference: BazelLabelReference, val reason: String, val isTestOnly: Boolean, val isImplicit: Boolean)

    private sealed class Resolved {
        class Crates(val crates: List<RattleCrate>) : Resolved()
        class Failure(val reason: String) : Resolved()
    }

    /** The crates of each package by the names of their targets. */
    private val targets = HashMap<BazelPackage, MutableMap<String, RattleCrate>>()
    private val toLink = ArrayDeque<Declared>()
    private val missing = LinkedHashMap<RattleCrate, MutableList<Missing>>()
    private val dependencies = HashMap<RattleCrate, LinkedHashMap<RattleCrate, RattleCrate.Dependency>>()

    fun build(): RattleCrateModel {
        sources.prune()
        val buildDirectories = ArrayList<VirtualFile>()
        val rootFiles = ArrayList<VirtualFile>()
        for (root in roots) {
            if (!root.isValid || !root.isDirectory) continue
            model.roots += root
            registerAbove(root)
            walk(root, buildDirectories, rootFiles)
        }
        // the order of a directory's children is not fixed, and the first crate of a file must not change between runs
        buildDirectories.sortBy { it.path }
        rootFiles.sortBy { it.path }

        for (directory in buildDirectories) {
            ProgressManager.checkCanceled()
            val workspace = workspaces.of(directory)
                ?: workspaces.register(roots.first { VfsUtilCore.isAncestor(it, directory, false) }, isImplicit = true)
            workspace.pathOf(directory)?.let { packageAt(workspace, it) }
        }
        // a label may lead to a package outside the roots, whose crates are then linked too
        while (toLink.isNotEmpty()) {
            ProgressManager.checkCanceled()
            link(toLink.removeFirst())
        }
        for (file in rootFiles) {
            if (model.declaredCratesOf(file).isEmpty() && !model.isLinkedFromCrate(file)) {
                val crate = model.detected(file, isStandalone = false)
                model.allCrates += crate
                model.byRoot.getOrPut(file) { ArrayList(1) } += crate
            }
        }
        guessMissing()
        // by the path of the BUILD file or of the detected root; the crates of one package stay as they are declared
        model.allCrates.sortBy { (it.origin as? RattleCrate.Origin.Bazel)?.buildFile?.path ?: it.rootPath }
        model.readWorkspaceRoots += workspaces.all.filter { !it.isImplicit }.map { it.root }
        return model
    }

    /** A project may be a part of a repository: then the root of the repository is above the project's. */
    private fun registerAbove(root: VirtualFile) {
        var directory: VirtualFile? = root
        while (directory != null) {
            if (BazelWorkspaces.isRoot(directory)) {
                workspaces.register(directory)
                return
            }
            directory = directory.parent
        }
    }

    private fun walk(root: VirtualFile, buildDirectories: MutableList<VirtualFile>, rootFiles: MutableList<VirtualFile>) {
        VfsUtilCore.visitChildrenRecursively(root, object : VirtualFileVisitor<Unit>(NO_FOLLOW_SYMLINKS) {
            override fun visitFile(file: VirtualFile): Boolean {
                if (!file.isDirectory) {
                    if (file.name in RattleCrateModel.ROOT_NAMES) rootFiles += file
                    if (file.`is`(VFileProperty.SYMLINK) && (file.extension == "rt" || file.extension == "rs")) {
                        file.canonicalFile?.takeIf { it != file }?.let { model.links.getOrPut(it) { ArrayList(1) } += file }
                    }
                    return true
                }
                ProgressManager.checkCanceled()
                if (file != root && (file.name.startsWith(".") || file.`is`(VFileProperty.SYMLINK) || skip(file))) return false
                if (BazelWorkspaces.isRoot(file)) workspaces.register(file)
                if (BazelGlob.isPackage(file)) buildDirectories += file
                return true
            }
        })
    }

    // ---- packages ----

    /** The package at [path] of [workspace], read when a label or the walk first asks for it. */
    private fun packageAt(workspace: BazelWorkspace, path: String): BazelPackage? {
        if (workspace.packages.containsKey(path)) return workspace.packages[path]
        val directory = (if (path.isEmpty()) workspace.root else workspace.root.findFileByRelativePath(path))?.takeIf { it.isDirectory }
        val buildFile = directory?.let(BazelGlob::buildFile)
        // a directory of another repository, or one that this repository ignores, holds no package of it
        val pkg = if (directory == null || buildFile == null || workspace.ignores(path) || workspaces.of(directory) !== workspace) {
            null
        } else {
            reader.read(workspace, path, directory, buildFile)
        }
        workspace.packages[path] = pkg
        if (pkg != null) declare(pkg)
        return pkg
    }

    /** Makes the crates of a package. Rules of one package with one crate name and one root are one crate: `app` and `app.o3`. */
    private fun declare(pkg: BazelPackage) {
        model.packageDirectories += pkg.directory
        model.readBuildFiles += pkg.buildFile
        if (!pkg.isComplete) model.abandonedBuildFiles += pkg.buildFile
        val byTarget = HashMap<String, RattleCrate>()
        targets[pkg] = byTarget
        val groups = LinkedHashMap<Triple<String, RattleCrate.Kind, Any>, MutableList<Pair<BazelCrateRule, Root>>>()
        for (rule in pkg.crateRules) {
            val root = rootOf(rule, pkg)
            groups.getOrPut(Triple(rule.crateName, rule.kind, root.file ?: root.path)) { ArrayList(1) } += rule to root
        }
        for (group in groups.values) {
            val (rule, root) = group.firstOrNull { it.first.name == it.first.crateName } ?: group.first()
            val rules = group.map { it.first }
            val crate = RattleCrate(
                rule.crateName, rule.kind,
                RattleCrate.Origin.Bazel("//${pkg.path}:${rule.name}", pkg.buildFile, pkg.workspace.root, pkg.path, rules.map { it.name }.distinct(), rule.macro),
                root.file, root.path, model, rule,
                // proofs.bzl `is_library`: the package is `library/NAME` in the repository of the rules
                isStandardLibrary = pkg.path == "library/${rule.crateName}" && (pkg.workspace.isRattleHome || pkg.workspace.isImplicit),
            )
            model.allCrates += crate
            for (each in rules) byTarget.putIfAbsent(each.name, crate)
            root.file?.let { model.byRoot.getOrPut(it) { ArrayList(1) } += crate }
            if (rules.any { it.sources == null }) model.byPackage.getOrPut(pkg.directory) { ArrayList(1) } += crate
            for (reference in rules.flatMap { it.sources.orEmpty() }) {
                for (file in sourceFiles(reference, pkg, 0)) {
                    val crates = model.bySource.getOrPut(file) { ArrayList(1) }
                    if (crate !in crates) crates += crate
                }
            }
            toLink += Declared(crate, rules, pkg)
        }
    }

    /**
     * The root of a rule. rules.bzl `_root`: the `root` attribute, or else the one of `src/lib.rs` and `src/lib.rt`
     * (`src/main` for a binary) that exists, or `src/lib.rt`. With both files Bazel fails; here the `.rt` wins.
     */
    private fun rootOf(rule: BazelCrateRule, pkg: BazelPackage): Root {
        if (rule.hasRoot) {
            val reference = rule.root ?: return Root(null, "//${pkg.path}:${rule.name} (root)")
            return fileOf(reference, pkg.workspace)?.let { Root(it, it.path) } ?: Root(null, reference.label.toString())
        }
        val stem = rule.defaultRootStem
        for (extension in listOf("rt", "rs")) {
            pkg.directory.findFileByRelativePath("$stem.$extension")?.takeIf { !it.isDirectory }?.let { return Root(it, it.path) }
        }
        // Bazel would not build a package whose `lib.rt` is beside the BUILD file. The plugin has always taken such
        // a file as the root of the library that the BUILD file names, and still does.
        pkg.directory.findChild(stem.substringAfterLast('/') + ".rt")?.takeIf { !it.isDirectory }?.let { return Root(it, it.path) }
        return Root(null, "${pkg.directory.path}/$stem.rt")
    }

    private fun workspaceOf(reference: BazelLabelReference, from: BazelWorkspace): BazelWorkspace? {
        val base = reference.base ?: workspaces.rattleHome(from)
        return reference.label.repository?.let { workspaces.repository(base, it) ?: return null } ?: base
    }

    private fun fileOf(reference: BazelLabelReference, from: BazelWorkspace): VirtualFile? {
        val workspace = workspaceOf(reference, from) ?: return null
        val path = reference.label.packagePath
        val directory = if (path.isEmpty()) workspace.root else workspace.root.findFileByRelativePath(path)
        return directory?.findFileByRelativePath(reference.label.name)?.takeIf { !it.isDirectory }
    }

    /** The files that an item of `srcs` stands for: a file, or the files of a `filegroup`. What a rule generates is not in the tree. */
    private fun sourceFiles(reference: BazelLabelReference, pkg: BazelPackage, depth: Int): List<VirtualFile> {
        fileOf(reference, pkg.workspace)?.let { return listOf(it) }
        if (depth >= MAX_FORWARDS) return emptyList()
        val workspace = workspaceOf(reference, pkg.workspace) ?: return emptyList()
        val owner = if (workspace === pkg.workspace && reference.label.packagePath == pkg.path) pkg else packageAt(workspace, reference.label.packagePath)
        val target = owner?.targets?.get(reference.label.name)?.takeIf { it.kind == "filegroup" } ?: return emptyList()
        return labelsOf(target.attributes["srcs"], owner.workspace, owner.path).flatMap { sourceFiles(it, owner, depth + 1) }
    }

    // ---- dependencies ----

    private fun link(declared: Declared) {
        val crate = declared.crate
        val found = dependencies.getOrPut(crate) { LinkedHashMap() }
        fun add(reference: BazelLabelReference, isTestOnly: Boolean, isImplicit: Boolean) {
            when (val resolved = resolve(reference, declared.pkg, 0)) {
                is Resolved.Crates -> add(crate, resolved.crates, reference.label.toString(), isTestOnly, isImplicit, isGuessed = false)
                is Resolved.Failure -> missing.getOrPut(crate) { ArrayList(1) } += Missing(reference, resolved.reason, isTestOnly, isImplicit)
            }
        }
        // rules.bzl `_defaults` puts `core` first; `_with_tests` puts `test_deps` after `deps`
        for (rule in declared.rules) {
            for (reference in rule.implicitDependencies) add(reference, isTestOnly = false, isImplicit = true)
            for (reference in rule.dependencies) add(reference, isTestOnly = false, isImplicit = false)
        }
        for (rule in declared.rules) {
            for (reference in rule.testDependencies) add(reference, isTestOnly = true, isImplicit = false)
        }
        crate.declaredDependencies = found.values.toList()
    }

    private fun add(crate: RattleCrate, crates: List<RattleCrate>, label: String, isTestOnly: Boolean, isImplicit: Boolean, isGuessed: Boolean) {
        val target = crates.first()
        if (target === crate) return
        val found = dependencies.getOrPut(crate) { LinkedHashMap() }
        val earlier = found[target]
        found[target] = if (earlier == null) {
            RattleCrate.Dependency(target.name, target, crates.drop(1), label, isTestOnly, isImplicit, isGuessed)
        } else {
            // listed twice: it is only for tests, or only implicit, when both say so
            RattleCrate.Dependency(
                target.name, target, earlier.alternatives, earlier.label,
                earlier.isTestOnly && isTestOnly, earlier.isImplicit && isImplicit, earlier.isGuessed && isGuessed,
            )
        }
    }

    /**
     * The crates that a label of `deps` means. A crate is found by the name of any of its rules; NAME.tests and
     * NAME.crate are targets that rules.bzl makes of the same crate (`_with_tests`, and `rattle_binary` with
     * `cc_deps`). An `alias` leads to its `actual`, with the default branch of a `select` first.
     */
    private fun resolve(reference: BazelLabelReference, from: BazelPackage, depth: Int): Resolved {
        val label = reference.label
        val workspace = workspaceOf(reference, from.workspace) ?: return Resolved.Failure("the project has no repository `@${label.repository}`")
        val pkg = packageAt(workspace, label.packagePath) ?: return Resolved.Failure("no package //${label.packagePath}")
        val crates = targets[pkg].orEmpty()
        crates[label.name]?.let { return Resolved.Crates(listOf(it)) }
        for (suffix in TWIN_SUFFIXES) {
            if (label.name.endsWith(suffix)) crates[label.name.removeSuffix(suffix)]?.let { return Resolved.Crates(listOf(it)) }
        }
        val target = pkg.targets[label.name] ?: return Resolved.Failure("no target `${label.name}` in //${pkg.path}")
        val forwarded = when (target.kind) {
            "alias" -> target.attributes["actual"]
            // `rattle_join` of rules.bzl passes on the CrateInfo of its `crate`
            "rattle_join" -> target.attributes["crate"]
            else -> null
        } ?: return Resolved.Failure("`${label.name}` is a `${target.kind}` and no crate")
        if (depth >= MAX_FORWARDS) return Resolved.Failure("too many aliases")
        val forwardedTo = labelsOf(forwarded, pkg.workspace, pkg.path)
            .flatMap { (resolve(it, pkg, depth + 1) as? Resolved.Crates)?.crates.orEmpty() }.distinct()
        return if (forwardedTo.isEmpty()) Resolved.Failure("`${label.name}` leads to no crate") else Resolved.Crates(forwardedTo)
    }

    /**
     * A label that leads nowhere, as one into a repository that the project does not hold, is tried by its name:
     * the nearest library called so. The crate then still finds `std` when Bazel has it elsewhere.
     */
    private fun guessMissing() {
        for ((crate, labels) in missing) {
            val unresolved = ArrayList<RattleCrate.UnresolvedDependency>()
            for (each in labels) {
                val found = model.nearestLibraries(each.reference.label.name.substringBefore('.'), crate)
                if (found.isEmpty()) {
                    unresolved += RattleCrate.UnresolvedDependency(each.reference.label.toString(), each.reason, each.isTestOnly, each.isImplicit)
                } else {
                    add(crate, found, each.reference.label.toString(), each.isTestOnly, each.isImplicit, isGuessed = true)
                }
            }
            crate.declaredDependencies = dependencies[crate]?.values?.toList().orEmpty()
            crate.declaredUnresolved = unresolved
        }
    }

    private companion object {
        const val MAX_FORWARDS = 8
        val TWIN_SUFFIXES = listOf(".tests", ".crate")
    }
}
