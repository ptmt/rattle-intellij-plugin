package com.anthropic.rattle.ide.rattle.resolve

import com.anthropic.rattle.ide.rattle.crates.RattleCrate
import com.anthropic.rattle.ide.rattle.crates.RattleCrateGraph
import com.anthropic.rattle.ide.rattle.psi.RattleFile
import com.anthropic.rattle.ide.rattle.psi.RattleNamedElement
import com.anthropic.rattle.ide.rattle.psi.RattlePath
import com.anthropic.rattle.ide.rattle.psi.RattlePatBinding
import com.anthropic.rattle.ide.rattle.resolve.defmap.RattleDefMap
import com.anthropic.rattle.ide.rattle.resolve.defmap.RattleDefMaps
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/**
 * The base of the tests of name resolution: files and crates of a fixture, and what a path of them resolves to,
 * written as a line of text.
 *
 * A target is written as its kind, its name and its file: `struct Point@geometry/src/lib.rt`; a root file as
 * `file geometry/src/lib.rt`. Several targets are joined with ` | `. The other answers are `primitive u8`,
 * `Self`, `type-relative` and `unresolved`.
 */
abstract class RattleNamesTestCase : BasePlatformTestCase() {
    protected val names: RattleNameResolutionImpl get() = RattleNameResolutionImpl.getInstance(project)
    protected val defMaps: RattleDefMaps get() = RattleDefMaps.getInstance(project)

    protected fun file(path: String, text: String = ""): PsiFile = myFixture.addFileToProject(path, text.trimIndent())

    /**
     * What a project needs of Rattle's own repository: the module, the file of the rules, and the library's crates
     * `core`, `alloc` and `std` with these root files.
     */
    protected fun toolchain(core: String = "", alloc: String = "", std: String = "") {
        file("MODULE.bazel", "module(name = \"rattle\")")
        file("bazel/BUILD.bazel")
        file(
            "bazel/rules.bzl",
            """
            def rattle_library(name, deps = [], uses_core = True, test_deps = [], **kwargs):
                _library(name = name, **kwargs)

            def rattle_binary(name, deps = [], test_deps = [], **kwargs):
                _binary(name = name, **kwargs)

            def rattle_test(name, crate, **kwargs):
                _crate_test(name = name, crate = crate)
            """,
        )
        file("bazel/harness/BUILD.bazel", "exports_files([\"plain.rt\", \"protocol.rt\", \"with_io.rt\"])")
        file("bazel/harness/plain.rt", "mod protocol;")
        file("bazel/harness/with_io.rt", "mod protocol;")
        file("bazel/harness/protocol.rt")
        file("library/core/BUILD.bazel", "load(\"//bazel:rules.bzl\", \"rattle_library\")\nrattle_library(name = \"core\", uses_core = False)")
        file("library/core/src/lib.rt", core)
        file("library/alloc/BUILD.bazel", "load(\"//bazel:rules.bzl\", \"rattle_library\")\nrattle_library(name = \"alloc\")")
        file("library/alloc/src/lib.rt", alloc)
        file("library/std/BUILD.bazel", "load(\"//bazel:rules.bzl\", \"rattle_library\")\nrattle_library(name = \"std\", deps = [\"//library/alloc\"])")
        file("library/std/src/lib.rt", std)
    }

    /** A library in the directory [directory] with these dependencies (labels), and its root `src/lib.rt`. */
    protected fun library(directory: String, name: String, deps: List<String> = emptyList(), root: String = ""): PsiFile {
        val labels = deps.joinToString(", ") { "\"$it\"" }
        file("$directory/BUILD.bazel", "load(\"//bazel:rules.bzl\", \"rattle_library\")\nrattle_library(name = \"$name\", deps = [$labels])")
        return file("$directory/src/lib.rt", root)
    }

    /** A binary in the directory [directory] with these dependencies (labels), and its root `src/main.rt`. */
    protected fun binary(directory: String, name: String, deps: List<String> = emptyList(), root: String = ""): PsiFile {
        val labels = deps.joinToString(", ") { "\"$it\"" }
        file("$directory/BUILD.bazel", "load(\"//bazel:rules.bzl\", \"rattle_binary\")\nrattle_binary(name = \"$name\", deps = [$labels])")
        return file("$directory/src/main.rt", root)
    }

    protected fun crate(name: String): RattleCrate = RattleCrateGraph.getInstance(project).cratesNamed(name).single()

    protected fun defMap(name: String): RattleDefMap = defMaps.defMapOf(crate(name))!!

    /** The paths of [file] with this text, in the order of the text; generic arguments do not count: `Vec` finds `Vec<T>`. */
    protected fun paths(file: PsiFile, text: String): List<RattlePath> =
        PsiTreeUtil.findChildrenOfType(file, RattlePath::class.java).filter { it.text == text || namesOf(it) == text }

    /** `a::b::C` for `a::b::C<T>` */
    protected fun namesOf(path: RattlePath): String {
        val segments = generateSequence(path) { it.qualifier }.toList().asReversed()
        return (if (segments.first().hasColonColon) "::" else "") + segments.joinToString("::") { it.referenceName.orEmpty() }
    }

    protected fun path(file: PsiFile, text: String, nth: Int = 0): RattlePath =
        paths(file, text).getOrNull(nth) ?: error("no path `$text` number $nth in ${file.name}")

    /** What the last name of the path number [nth] with this text resolves to. */
    protected fun resolve(file: PsiFile, text: String, nth: Int = 0): String = describe(names.resolvePath(path(file, text, nth)))

    protected fun describe(resolution: RattlePathResolution): String = when (resolution) {
        is RattlePathResolution.Resolved -> resolution.targets.joinToString(" | ", transform = ::describe)
        is RattlePathResolution.Primitive -> "primitive ${resolution.name}"
        is RattlePathResolution.SelfType -> "Self"
        RattlePathResolution.TypeRelative -> "type-relative"
        RattlePathResolution.Unresolved -> "unresolved"
    }

    protected fun describe(element: PsiElement): String {
        val file = element.containingFile.virtualFile?.path?.removePrefix("/src/") ?: element.containingFile.name
        return when (element) {
            is RattleFile -> "file $file"
            is RattleNamedElement -> "${element.kindLabel()} ${element.name}@$file"
            else -> "$element@$file"
        }
    }

    /** The binding of a pattern with this name, number [nth] of them. */
    protected fun binding(file: PsiFile, name: String, nth: Int = 0): RattlePatBinding =
        PsiTreeUtil.findChildrenOfType(file, RattlePatBinding::class.java).filter { it.name == name }[nth]
}
