package com.anthropic.rattle.ide.rattle.crates

import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** How crates are found: from the rules of BUILD files, and without them. */
class RattleCrateGraphTest : BasePlatformTestCase() {
    private val graph: RattleCrateGraph get() = RattleCrateGraph.getInstance(project)

    private fun file(path: String, text: String = ""): VirtualFile = myFixture.addFileToProject(path, text.trimIndent()).virtualFile

    private fun crate(name: String): RattleCrate = graph.cratesNamed(name).single()

    private fun path(crate: RattleCrate?): String? = crate?.rootFile?.path

    private fun bazel(crate: RattleCrate): RattleCrate.Origin.Bazel = crate.origin as RattleCrate.Origin.Bazel

    /** The names of the dependencies, each with what is special about it. */
    private fun dependencies(crate: RattleCrate): List<String> = crate.dependencies.map {
        it.name + (if (it.isImplicit) " (implicit)" else "") + (if (it.isTestOnly) " (tests)" else "") + (if (it.isGuessed) " (guessed)" else "")
    }

    /**
     * What a project needs of Rattle's own repository, under [prefix]: the module, the file of the rules, the
     * library's crates and the harness of the tests.
     */
    private fun toolchain(prefix: String = "") {
        file("${prefix}MODULE.bazel", "module(name = \"rattle\")")
        file("${prefix}bazel/BUILD.bazel")
        file(
            "${prefix}bazel/rules.bzl",
            """
            def rattle_library(name, deps = [], uses_core = True, test_deps = [], **kwargs):
                _library(name = name, **kwargs)

            def rattle_binary(name, deps = [], test_deps = [], **kwargs):
                _binary(name = name, **kwargs)

            def rattle_test(name, crate, **kwargs):
                _crate_test(name = name, crate = crate)
            """,
        )
        file("${prefix}bazel/harness/BUILD.bazel", "exports_files([\"plain.rt\", \"protocol.rt\", \"with_io.rt\"])")
        file("${prefix}bazel/harness/plain.rt", "mod protocol;")
        file("${prefix}bazel/harness/with_io.rt", "mod protocol;")
        file("${prefix}bazel/harness/protocol.rt")
        file("${prefix}library/core/BUILD.bazel", "load(\"//bazel:rules.bzl\", \"rattle_library\")\nrattle_library(name = \"core\", uses_core = False)")
        file("${prefix}library/core/src/lib.rt")
        file("${prefix}library/alloc/BUILD.bazel", "load(\"//bazel:rules.bzl\", \"rattle_library\")\nrattle_library(name = \"alloc\")")
        file("${prefix}library/alloc/src/lib.rt")
        file("${prefix}library/std/BUILD.bazel", "load(\"//bazel:rules.bzl\", \"rattle_library\")\nrattle_library(name = \"std\", deps = [\"//library/alloc\"])")
        file("${prefix}library/std/src/lib.rt")
    }

    // ---- rules ----

    fun testALibraryAndABinaryHaveTheRootsThatTheRulesGiveThem() {
        toolchain()
        file(
            "tools/format/BUILD.bazel",
            """
            load("//bazel:rules.bzl", "rattle_binary")

            rattle_binary(
                name = "rattle_format",
                deps = ["//compiler/syntax", "//library/std"],
            )
            """,
        )
        val main = file("tools/format/src/main.rt")
        val build = file("compiler/syntax/BUILD.bazel", "load(\"//bazel:rules.bzl\", \"rattle_library\")\n\nrattle_library(name = \"syntax\")")
        val lib = file("compiler/syntax/src/lib.rt")

        val format = crate("rattle_format")
        assertEquals(RattleCrate.Kind.BINARY, format.kind)
        assertEquals(main, format.rootFile)
        assertEquals("//tools/format:rattle_format", bazel(format).label)
        assertEquals("rattle_binary", bazel(format).rule)
        assertEquals(listOf("core (implicit)", "syntax", "std"), dependencies(format))

        val syntax = crate("syntax")
        assertEquals(RattleCrate.Kind.LIBRARY, syntax.kind)
        assertEquals(lib, syntax.rootFile)
        assertEquals(build, bazel(syntax).buildFile)
        assertEquals("compiler/syntax", bazel(syntax).packagePath)
        assertEquals(myFixture.findFileInTempDir("."), bazel(syntax).workspaceRoot)
        assertSame(syntax, format.dependency("syntax"))
        assertEquals(listOf(myFixture.findFileInTempDir(".")), graph.model.workspaceRoots)
    }

    fun testOnlyDirectDependenciesCanBeNamed() {
        toolchain()
        file("app/BUILD.bazel", "rattle_binary(name = \"app\", deps = [\"//library/std\"])")
        file("app/src/main.rt")

        val app = crate("app")
        // `std` depends on `alloc`, which the binary does not list
        assertSame(crate("std"), app.dependency("std"))
        assertSame(crate("core"), app.dependency("core"))
        assertNull(app.dependency("alloc"))
        assertNull(app.dependency("app"))
        assertEquals(setOf("core", "std"), app.nameableCrates.keys)
        assertEquals(setOf(crate("core"), crate("std"), crate("alloc")), app.transitiveDependencies)
    }

    fun testALibraryMayDoWithoutCoreAndABinaryMayNot() {
        toolchain()
        file("bare/BUILD.bazel", "rattle_library(name = \"bare\", uses_core = False)")
        file("bare/src/lib.rt")
        file("usual/BUILD.bazel", "rattle_library(name = \"usual\")")
        file("usual/src/lib.rt")
        file("program/BUILD.bazel", "rattle_binary(name = \"program\", uses_core = False)")
        file("program/src/main.rt")
        // the rules take their arguments by position too: name, deps, cc_deps, rust_deps, uses_core
        file("positional/BUILD.bazel", "rattle_library(\"positional\", [\"//usual\"], None, None, False)")
        file("positional/src/lib.rt")

        assertEquals(emptyList<String>(), dependencies(crate("bare")))
        assertEquals(listOf("core (implicit)"), dependencies(crate("usual")))
        assertEquals(listOf("core (implicit)"), dependencies(crate("program")))
        assertEquals(listOf("usual"), dependencies(crate("positional")))
        assertEquals(emptyList<String>(), dependencies(crate("core")))
    }

    fun testTheDependenciesOfTestsAreKeptApart() {
        toolchain()
        file(
            "checked/BUILD.bazel",
            """
            rattle_library(
                name = "checked",
                test_deps = ["//halves", "//library/std"],
                deps = ["//library/std"],
            )
            """,
        )
        file("checked/src/lib.rt")
        file("halves/BUILD.bazel", "rattle_library(name = \"halves\")")
        file("halves/src/lib.rt")

        val checked = crate("checked")
        assertEquals(listOf("core (implicit)", "std", "halves (tests)"), dependencies(checked))
        assertTrue(checked.findDependency("halves")!!.isTestOnly)
        assertFalse(checked.findDependency("std")!!.isTestOnly)
        assertEquals(setOf(checked), crate("halves").dependents)
    }

    fun testACrateIsNamedByItsTargetUpToTheFirstDot() {
        toolchain()
        file(
            "app/BUILD.bazel",
            """
            rattle_binary(name = "app", deps = [":parts.fast"])
            rattle_binary(name = "app.o3", o3 = True, whole_program = True, deps = [":parts.fast", "//library/std"])
            rattle_library(name = "parts.fast", root = "parts.rt", srcs = ["parts.rt"])
            rattle_library(name = "user", root = "user.rt", srcs = ["user.rt"], deps = [":parts.fast", ":app.o3"])
            """,
        )
        val main = file("app/src/main.rt")
        file("app/parts.rt")
        file("app/user.rt")

        val app = crate("app")
        assertEquals(listOf("app", "app.o3"), bazel(app).targets)
        assertEquals("//app:app", bazel(app).label)
        assertEquals(main, app.rootFile)
        // the rules of one crate may list different crates; it has them all
        assertEquals(listOf("core (implicit)", "parts", "std"), dependencies(app))
        val parts = crate("parts")
        assertEquals("//app:parts.fast", bazel(parts).label)
        assertSame(parts, app.dependency("parts"))
        assertEquals(listOf("core (implicit)", "parts", "app"), dependencies(crate("user")))
        assertEquals(1, graph.crates.count { it.name == "app" })
    }

    fun testTheTwinTargetsOfACrateLeadToIt() {
        toolchain()
        file("lib/BUILD.bazel", "rattle_library(name = \"lib\")")
        file("lib/src/lib.rt")
        file("hosted/BUILD.bazel", "rattle_binary(name = \"hosted\", cc_deps = [])")
        file("hosted/src/main.rt")
        file("user/BUILD.bazel", "rattle_library(name = \"user\", deps = [\"//lib:lib.tests\", \"//hosted:hosted.crate\"])")
        file("user/src/lib.rt")

        assertEquals(listOf("core (implicit)", "lib", "hosted"), dependencies(crate("user")))
        assertEquals(emptyList<RattleCrate.UnresolvedDependency>(), crate("user").unresolvedDependencies)
    }

    fun testLabelsOfEveryForm() {
        toolchain()
        file(
            "a/BUILD.bazel",
            """
            rattle_library(
                name = "a",
                deps = [
                    "//b",
                    "//c:other",
                    ":sibling",
                    "local",
                    "//:top",
                    "@rattle//d",
                    "@//e",
                    "@rattle//f:named",
                    "@@rattle+//g",
                    Label("//h"),
                ],
            )
            rattle_library(name = "sibling", root = "sibling.rt")
            rattle_library(name = "local", root = "local.rt")
            """,
        )
        file("a/src/lib.rt")
        file("a/sibling.rt")
        file("a/local.rt")
        file("BUILD.bazel", "rattle_library(name = \"top\")")
        file("src/lib.rt")
        for ((directory, name) in listOf("b" to "b", "c" to "other", "d" to "d", "e" to "e", "f" to "named", "g" to "g", "h" to "h")) {
            file("$directory/BUILD.bazel", "rattle_library(name = \"$name\")")
            file("$directory/src/lib.rt")
        }

        val a = crate("a")
        assertEquals(listOf("core (implicit)", "b", "other", "sibling", "local", "top", "d", "e", "named", "g", "h"), dependencies(a))
        assertEquals(emptyList<RattleCrate.UnresolvedDependency>(), a.unresolvedDependencies)
        assertEquals("/src/c/src/lib.rt", path(a.dependency("other")))
        assertEquals("/src/src/lib.rt", path(a.dependency("top")))
        assertEquals("//:top", bazel(crate("top")).label)
        assertEquals("//c:other", a.findDependency("other")!!.label)
    }

    fun testALabelThatLeadsNowhereIsReported() {
        toolchain()
        file(
            "a/BUILD.bazel",
            """
            filegroup(name = "files", srcs = ["src/lib.rt"])
            rattle_library(
                name = "a",
                deps = ["//missing/package", ":no_such_target", ":files", "@elsewhere//thing"],
            )
            """,
        )
        file("a/src/lib.rt")

        val a = crate("a")
        assertEquals(listOf("core (implicit)"), dependencies(a))
        assertEquals(
            listOf(
                "//missing/package:package (no package //missing/package)",
                "//a:no_such_target (no target `no_such_target` in //a)",
                "//a:files (`files` is a `filegroup` and no crate)",
                "@elsewhere//thing:thing (the project has no repository `@elsewhere`)",
            ),
            a.unresolvedDependencies.map { it.toString() },
        )
    }

    fun testCratesOfOneNameAreToldApartByTheLabel() {
        toolchain()
        val left = file("left/util/src/lib.rt")
        file("left/util/BUILD.bazel", "rattle_library(name = \"util\")")
        val right = file("right/util/src/lib.rt")
        file("right/util/BUILD.bazel", "rattle_library(name = \"util\")")
        file("left/app/BUILD.bazel", "rattle_binary(name = \"app\", deps = [\"//right/util\"])")
        file("left/app/src/main.rt")
        file("right/app/BUILD.bazel", "rattle_binary(name = \"app\", deps = [\"//left/util\"])")
        file("right/app/src/main.rt")

        assertEquals(listOf(left, right), graph.cratesNamed("util").map { it.rootFile })
        // the label decides, not the nearest directory
        val apps = graph.cratesNamed("app")
        assertEquals(listOf("//left/app:app", "//right/app:app"), apps.map { bazel(it).label })
        assertEquals(right, apps[0].dependency("util")!!.rootFile)
        assertEquals(left, apps[1].dependency("util")!!.rootFile)
    }

    fun testTheRootAndTheSourcesMayBeNamed() {
        toolchain()
        file(
            "sample/BUILD.bazel",
            """
            rattle_library(
                name = "library",
                srcs = [
                    "base.rt",
                    "library.rt",
                ],
                root = "library.rt",
            )

            rattle_binary(
                name = "app",
                srcs = ["app.rt", "base.rt"],
                root = "app.rt",
                deps = [":library"],
            )
            """,
        )
        val library = file("sample/library.rt")
        val base = file("sample/base.rt")
        val app = file("sample/app.rt")
        val stray = file("sample/stray.rt")

        assertEquals(library, crate("library").rootFile)
        assertEquals(app, crate("app").rootFile)
        assertEquals(listOf(crate("library")), graph.cratesOf(library))
        assertEquals(listOf(crate("app")), graph.cratesOf(app))
        // a file that both rules list is among the sources of both, the library first
        assertEquals(listOf(crate("library"), crate("app")), graph.cratesOf(base))
        assertSame(crate("library"), graph.crateOf(base))
        assertTrue(crate("app").mayContain(base))
        assertFalse(crate("app").mayContain(library))
        // a file that no rule lists is a crate of its own
        assertTrue(graph.crateOf(stray)!!.isStandaloneFile)
    }

    fun testALibraryAndABinaryOfOnePackageShareItsSources() {
        toolchain()
        file(
            "tool/BUILD.bazel",
            """
            rattle_library(name = "tool")
            rattle_binary(name = "tool_main", deps = [":tool"])
            """,
        )
        val lib = file("tool/src/lib.rt")
        val main = file("tool/src/main.rt")
        val module = file("tool/src/parse/tokens.rt")
        val outside = file("tool/tests/data.rt")
        val nested = file("tool/src/inner/src/lib.rt")
        file("tool/src/inner/BUILD.bazel", "rattle_library(name = \"inner\")")

        val tool = crate("tool")
        val toolMain = crate("tool_main")
        assertEquals(lib, tool.rootFile)
        assertEquals(main, toolMain.rootFile)
        // a root is first of all the root of its own crate; any other file may be a module of either
        assertEquals(listOf(tool, toolMain), graph.cratesOf(lib))
        assertEquals(listOf(toolMain, tool), graph.cratesOf(main))
        assertEquals(listOf(tool, toolMain), graph.cratesOf(module))
        assertSame(tool, graph.crateOf(module))
        // `src/` ends where another package begins, and what is beside `src/` is in no crate of the package
        assertEquals(listOf(crate("inner")), graph.cratesOf(nested))
        assertTrue(graph.crateOf(outside)!!.isStandaloneFile)
    }

    fun testRootsInTheRustDialect() {
        toolchain()
        file("old/BUILD.bazel", "rattle_library(name = \"old\", deps = [\"//library/std\"], crate_edition = \"2021\", crate_features = [\"fast\"], debug_assertions = False)")
        val lib = file("old/src/lib.rs")
        file("named/BUILD.bazel", "rattle_binary(name = \"named\", srcs = [\"wide.rs\"], root = \"wide.rs\")")
        val wide = file("named/wide.rs")
        file("both/BUILD.bazel", "rattle_library(name = \"both\", deps = [\"//library/std\"])")
        file("both/src/lib.rs")
        val bothRt = file("both/src/lib.rt")

        val old = crate("old")
        assertEquals(lib, old.rootFile)
        assertTrue(old.isRustRoot)
        assertEquals("2021", old.edition)
        assertEquals(listOf("fast"), old.features)
        assertFalse(old.debugAssertions)
        // below a `.rs` root that has `std`, `core` and `alloc` are names for `std`
        assertSame(crate("std"), old.dependency("core"))
        assertSame(crate("std"), old.dependency("alloc"))
        assertEquals(setOf("core", "std", "alloc"), old.nameableCrates.keys)
        assertEquals(listOf("core (implicit)", "std"), dependencies(old))

        val named = crate("named")
        assertEquals(wide, named.rootFile)
        assertTrue(named.isRustRoot)
        // with no `std` the names keep their meaning
        assertSame(crate("core"), named.dependency("core"))
        assertNull(named.dependency("alloc"))

        // Bazel refuses a package with both files; the reader takes the `.rt`
        val both = crate("both")
        assertEquals(bothRt, both.rootFile)
        assertFalse(both.isRustRoot)
        assertSame(crate("core"), both.dependency("core"))
        assertTrue(both.debugAssertions)
        assertNull(both.edition)
    }

    fun testATestBuildsTwoHarnesses() {
        toolchain()
        file(
            "checked/BUILD.bazel",
            """
            load("//bazel:rules.bzl", "rattle_library", "rattle_test")

            rattle_library(name = "checked")

            rattle_test(
                name = "checked.unit_test",
                crate = ":checked",
            )
            """,
        )
        file("checked/src/lib.rt")

        val harness = crate("checked_unit_test_harness")
        val ioHarness = crate("checked_unit_test_io_harness")
        assertEquals(RattleCrate.Kind.BINARY, harness.kind)
        assertTrue(harness.isTestHarness)
        assertEquals("rattle_test", bazel(harness).rule)
        assertEquals("/src/bazel/harness/plain.rt", path(harness))
        assertEquals("/src/bazel/harness/with_io.rt", path(ioHarness))
        assertEquals(listOf("std (implicit)", "core (implicit)", "checked"), dependencies(harness))
        assertFalse(crate("checked").isTestHarness)
        // the files of the harness are sources of every harness
        val protocol = myFixture.findFileInTempDir("bazel/harness/protocol.rt")
        assertEquals(listOf(harness, ioHarness), graph.cratesOf(protocol))
        assertEquals(listOf(harness), graph.cratesOf(harness.rootFile!!))
        assertEquals(3, graph.crates.count { bazel(it).packagePath == "checked" })
    }

    fun testWrapperMacrosDeclareWhatTheyDeclareInBazel() {
        toolchain()
        file("tests/BUILD.bazel")
        file(
            "tests/defs.bzl",
            """
            load("//bazel:rules.bzl", "rattle_binary")

            PANICKED = 132

            def _theorem_test_impl(ctx):
                proof = ctx.attr.crate[ProofInfo]
                return [DefaultInfo(files = depset([proof.theorem]))]

            _theorem_test = rule(
                implementation = _theorem_test_impl,
                attrs = {"crate": attr.label(providers = [ProofInfo])},
                test = True,
            )

            def theorem_test(name, tags = [], **kwargs):
                _theorem_test(name = name, tags = tags, **kwargs)

            _run_test = rule(implementation = _theorem_test_impl, attrs = {"program": attr.label()}, test = True)

            def program_test(name, status = 0, interpret = True, **kwargs):
                rattle_binary(name = name, **({"fallback": False} | kwargs))
                kwargs.pop("fuel", None)
                programs = [name]
                if not kwargs.get("o3") and not kwargs.get("baseline"):
                    rattle_binary(name = name + ".baseline", **(kwargs | {"baseline": True}))
                    programs.append(name + ".baseline")
                for program in programs:
                    _run_test(name = program + "_test", program = program, status = status)
            """,
        )
        file("typeck/BUILD.bazel")
        file(
            "typeck/defs.bzl",
            """
            def _program_test_impl(ctx):
                return []

            program_test = rule(implementation = _program_test_impl, attrs = {"program": attr.label()}, test = True)
            """,
        )
        file(
            "main/BUILD.bazel",
            """
            load("//bazel:rules.bzl", "rattle_library")
            load("//tests:defs.bzl", "PANICKED", "program_test", "theorem_test")

            rattle_library(name = "proved")

            theorem_test(name = "proved_test", crate = ":proved")

            program_test(
                name = "never",
                srcs = ["never.rt"],
                root = "never.rt",
                status = PANICKED,
                deps = [":proved"],
            )

            program_test(name = "fast", srcs = ["fast.rt"], root = "fast.rt", o3 = True)
            """,
        )
        file("main/src/lib.rt")
        val never = file("main/never.rt")
        file("main/fast.rt")
        file(
            "cases/BUILD.bazel",
            """
            load("//typeck:defs.bzl", "program_test")
            load("@rules_elsewhere//:defs.bzl", "their_binary")

            program_test(name = "cases_test", program = "//main:never")
            their_binary(name = "theirs")
            """,
        )

        assertEquals(listOf("proved", "never", "fast"), graph.crates.filter { bazel(it).packagePath == "main" }.map { it.name })
        val neverCrate = crate("never")
        assertEquals(RattleCrate.Kind.BINARY, neverCrate.kind)
        assertEquals(listOf("never", "never.baseline"), bazel(neverCrate).targets)
        assertEquals("rattle_binary", bazel(neverCrate).rule)
        assertEquals(never, neverCrate.rootFile)
        assertEquals(listOf("core (implicit)", "proved"), dependencies(neverCrate))
        assertEquals(listOf("fast"), bazel(crate("fast")).targets)
        // a rule of the same name from another file, and a macro of a file that the project lacks, declare no crate
        assertEquals(emptyList<RattleCrate>(), graph.crates.filter { bazel(it).packagePath == "cases" })
        assertEquals(emptyList<RattleCrate>(), graph.cratesNamed("proved_test"))
    }

    fun testComprehensionsAndGlobsDeclareCrates() {
        toolchain()
        file(
            "panics/BUILD.bazel",
            """
            [
                rattle_binary(
                    name = src.removesuffix(".rt"),
                    srcs = [src],
                    root = src,
                )
                for src in glob(["*.rt"], exclude = ["skipped.rt"])
            ]

            [
                [
                    rattle_library(name = mode + "_library", root = "lib/%s.rt" % mode, srcs = glob(["lib/**"])),
                    rattle_binary(name = "%s_%s" % (mode, "binary"), root = "lib/main.rt", deps = [mode + "_library"]),
                ]
                for mode, proved in [
                    ("proved", True),
                    ("unproved", False),
                ]
            ]
            """,
        )
        val bounds = file("panics/bounds.rt")
        file("panics/overflow.rt")
        file("panics/skipped.rt")
        file("panics/notes.txt")
        val proved = file("panics/lib/proved.rt")
        file("panics/lib/unproved.rt")
        val shared = file("panics/lib/deep/shared.rt")
        file("panics/lib/main.rt")

        val names = graph.crates.filter { bazel(it).packagePath == "panics" }.map { it.name }
        assertEquals(listOf("bounds", "overflow", "proved_library", "proved_binary", "unproved_library", "unproved_binary"), names)
        assertEquals(bounds, crate("bounds").rootFile)
        assertEquals(proved, crate("proved_library").rootFile)
        assertSame(crate("unproved_library"), crate("unproved_binary").dependency("unproved_library"))
        // the `glob` gives both libraries all the files of `lib/`
        assertEquals(listOf(crate("proved_library"), crate("unproved_library")), graph.cratesOf(shared))
    }

    fun testASelectGivesEveryBranchAndAnAliasLeadsToItsCrates() {
        toolchain()
        file(
            "tracer/BUILD.bazel",
            """
            config_setting(name = "is_wide", flag_values = {":kernel": "avx512"})

            alias(
                name = "machine",
                actual = select({
                    ":is_wide": "//tracer/avx512/machine",
                    "//conditions:default": "//tracer/avx2/machine",
                }),
            )

            alias(name = "kernel_alias", actual = ":machine")

            rattle_binary(
                name = "tracer",
                deps = [":kernel_alias"] + select({
                    ":is_wide": ["//tracer/wide"],
                    "//conditions:default": [],
                }),
            )
            """,
        )
        file("tracer/src/main.rt")
        for (directory in listOf("avx2/machine", "avx512/machine")) {
            file("tracer/$directory/BUILD.bazel", "rattle_library(name = \"machine\")")
            file("tracer/$directory/src/lib.rt")
        }
        file("tracer/wide/BUILD.bazel", "rattle_library(name = \"wide\")")
        file("tracer/wide/src/lib.rt")

        val tracer = crate("tracer")
        assertEquals(listOf("core (implicit)", "machine", "wide"), dependencies(tracer))
        // the branch of a build with no flags comes first
        val machine = tracer.findDependency("machine")!!
        assertEquals("/src/tracer/avx2/machine/src/lib.rt", path(machine.crate))
        assertEquals(listOf("/src/tracer/avx512/machine/src/lib.rt"), machine.alternatives.map { path(it) })
        assertTrue(tracer in machine.alternatives.single().dependents)
    }

    fun testARootThatARuleGeneratesIsNotInTheTree() {
        toolchain()
        file(
            "hash/BUILD.bazel",
            """
            genrule(
                name = "source",
                srcs = ["//cli:source_hash"],
                outs = ["src/lib.rt"],
                cmd = "quote < $< > $@",
            )

            rattle_library(
                name = "compiler_source",
                srcs = ["source"],
                root = "source",
            )
            """,
        )
        file("user/BUILD.bazel", "rattle_library(name = \"user\", deps = [\"//hash:compiler_source\"])")
        file("user/src/lib.rt")

        val generated = crate("compiler_source")
        assertNull(generated.rootFile)
        assertEquals("//hash:source", generated.rootPath)
        // it is still the crate that the name means
        assertSame(generated, crate("user").dependency("compiler_source"))
    }

    fun testAFilegroupOfSourcesIsFollowed() {
        toolchain()
        file("shared/BUILD.bazel", "filegroup(name = \"helpers\", srcs = [\"helpers.rt\", \"more/extra.rt\"])")
        val helpers = file("shared/helpers.rt")
        val extra = file("shared/more/extra.rt")
        file("app/BUILD.bazel", "rattle_binary(name = \"app\", root = \"main.rt\", srcs = [\"main.rt\", \"//shared:helpers\"])")
        file("app/main.rt")

        assertEquals(listOf(crate("app")), graph.cratesOf(helpers))
        assertEquals(listOf(crate("app")), graph.cratesOf(extra))
    }

    fun testWhatBazelIgnoresHoldsNoPackage() {
        toolchain()
        file("REPO.bazel", "ignore_directories([\"build/stage*\", \"tests/outside\"])")
        file(".bazelignore", "# copies\nvendor/copy\n")
        file("kept/BUILD.bazel", "rattle_library(name = \"kept\")")
        file("kept/src/lib.rt")
        for (directory in listOf("build/stage1/kept", "tests/outside", "vendor/copy/deep")) {
            file("$directory/BUILD.bazel", "rattle_library(name = \"kept\")")
            file("$directory/src/lib.rt")
        }

        // the crates of the ignored directories are found as those of any folder with a `lib.rt`: by the directory
        assertEquals(listOf("//kept:kept"), graph.crates.filter { it.name == "kept" && it.origin is RattleCrate.Origin.Bazel }.map { bazel(it).label })
        assertEquals(
            listOf("/src/build/stage1/kept/src/lib.rt", "/src/tests/outside/src/lib.rt", "/src/vendor/copy/deep/src/lib.rt"),
            graph.crates.filter { it.origin == RattleCrate.Origin.Detected }.map { it.rootPath },
        )
    }

    fun testABuildFileNamedBuildAndAWorkspaceFile() {
        file("WORKSPACE", "workspace(name = \"old\")")
        file("lib/BUILD", "rattle_library(name = \"named\", deps = [\"@old//other:other_bazel\"])")
        val lib = file("lib/src/lib.rt")
        file("other/BUILD", "rattle_library(name = \"other\")")
        file("other/src/lib.rt")
        // with both files in a directory Bazel reads BUILD.bazel
        file("other/BUILD.bazel", "rattle_library(name = \"other_bazel\")")

        assertEquals(lib, crate("named").rootFile)
        assertEquals(emptyList<RattleCrate>(), graph.cratesNamed("other"))
        assertSame(crate("other_bazel"), crate("named").dependency("other_bazel"))
    }

    fun testAGlobStopsWhereAnotherPackageBegins() {
        toolchain()
        file(
            "cases/BUILD.bazel",
            """
            [
                rattle_binary(
                    name = path.removeprefix("src/").removesuffix(".rt").replace("/", "_"),
                    srcs = [path],
                    root = path,
                )
                for path in glob(["src/**/*.rt"])
            ]
            """,
        )
        file("cases/src/first.rt")
        file("cases/src/deep/down/second.rt")
        file("cases/src/deep/notes.txt")
        file("cases/src/other/BUILD.bazel")
        file("cases/src/other/third.rt")

        assertEquals(listOf("deep_down_second", "first"), graph.crates.filter { bazel(it).packagePath == "cases" }.map { it.name })
    }

    fun testWithNoModuleFileTheLabelsStartAtTheTopOfTheProject() {
        file("library/core/BUILD.bazel", "rattle_library(name = \"core\", uses_core = False)")
        file("library/core/src/lib.rt")
        file("app/BUILD.bazel", "rattle_binary(name = \"app\", deps = [\"//util\", \"//deep/down:named\"])")
        file("app/src/main.rt")
        file("util/BUILD.bazel", "rattle_library(name = \"util\")")
        file("util/src/lib.rt")
        file("deep/down/BUILD.bazel", "rattle_library(name = \"named\")")
        file("deep/down/src/lib.rt")

        val app = crate("app")
        assertEquals(listOf("core (implicit)", "util", "named"), dependencies(app))
        assertEquals("//app:app", bazel(app).label)
        assertEquals(myFixture.findFileInTempDir("."), bazel(app).workspaceRoot)
        assertEquals(emptyList<VirtualFile>(), graph.model.workspaceRoots)
        assertTrue(crate("core").isStandardLibrary)
        assertSame(crate("core"), graph.libraryCrate("core"))
    }

    // ---- several repositories ----

    fun testAModuleOfItsOwnThatDependsOnRattle() {
        toolchain("rattle/")
        file("rattle/REPO.bazel", "ignore_directories([\"tests/outside\"])")
        file(
            "rattle/tests/outside/MODULE.bazel",
            """
            bazel_dep(name = "rattle")
            local_path_override(
                module_name = "rattle",
                path = "../..",
            )
            """,
        )
        file(
            "rattle/tests/outside/BUILD.bazel",
            """
            load("@rattle//bazel:rules.bzl", "rattle_binary")

            rattle_binary(
                name = "program",
                deps = ["@rattle//library/std"],
            )
            """,
        )
        val main = file("rattle/tests/outside/src/main.rt")

        val program = crate("program")
        assertEquals(main, program.rootFile)
        assertEquals("//:program", bazel(program).label)
        assertEquals(myFixture.findFileInTempDir("rattle/tests/outside"), bazel(program).workspaceRoot)
        assertEquals(listOf("core (implicit)", "std"), dependencies(program))
        assertEquals("/src/rattle/library/std/src/lib.rt", path(program.dependency("std")))
        assertEquals("/src/rattle/library/core/src/lib.rt", path(program.dependency("core")))
        assertFalse(program.dependencies.any { it.isGuessed })
        assertEquals(listOf("/src/rattle", "/src/rattle/tests/outside"), graph.model.workspaceRoots.map { it.path })
        assertEquals("//library/std:std", bazel(crate("std")).label)
    }

    fun testARepositoryIsFoundByTheNameOfItsModule() {
        toolchain("vendor/rattle/")
        file("mine/MODULE.bazel", "module(name = \"mine\")\nbazel_dep(name = \"rattle\", repo_name = \"rt\")")
        file(
            "mine/app/BUILD.bazel",
            """
            load("@rt//bazel:rules.bzl", "rattle_binary", "rattle_library")

            rattle_binary(name = "app", deps = ["@rt//library/std", "@mine//util", "//util:util"])
            """,
        )
        file("mine/app/src/main.rt")
        file("mine/util/BUILD.bazel", "load(\"@rt//bazel:rules.bzl\", \"rattle_library\")\nrattle_library(name = \"util\")")
        file("mine/util/src/lib.rt")

        val app = crate("app")
        assertEquals(listOf("core (implicit)", "std", "util"), dependencies(app))
        assertEquals("/src/vendor/rattle/library/core/src/lib.rt", path(app.dependency("core")))
        assertEquals("/src/mine/util/src/lib.rt", path(app.dependency("util")))
        assertEquals(emptyList<RattleCrate.UnresolvedDependency>(), app.unresolvedDependencies)
    }

    fun testARepositoryThatTheProjectLacksIsGuessedByName() {
        file("MODULE.bazel", "module(name = \"mine\")\nbazel_dep(name = \"rattle\")")
        file(
            "app/BUILD.bazel",
            """
            load("@rattle//bazel:rules.bzl", "rattle_binary")

            rattle_binary(name = "app", deps = ["@rattle//library/std", "@rattle//library/alloc"])
            """,
        )
        file("app/src/main.rt")
        // a copy of `std` in a plain folder
        val std = file("copies/std/src/lib.rt")

        val app = crate("app")
        assertEquals(listOf("std (guessed)"), dependencies(app))
        assertEquals(std, app.dependency("std")!!.rootFile)
        assertEquals(
            listOf("//library/core:core (no package //library/core)", "@rattle//library/alloc:alloc (the project has no repository `@rattle`)"),
            app.unresolvedDependencies.map { it.toString() },
        )
        assertTrue(app.unresolvedDependencies[0].isImplicit)
    }

    // ---- without rules ----

    fun testWithoutRulesARootFileMakesACrateNamedAfterItsDirectory() {
        val lib = file("stores/memory/src/lib.rt")
        val module = file("stores/memory/src/table/rows.rt")
        val main = file("app/main.rt")
        val helper = file("app/helper.rt")
        val alone = file("scratch/notes.rt")
        val text = file("scratch/readme.md")

        val memory = crate("memory")
        assertEquals(RattleCrate.Kind.LIBRARY, memory.kind)
        assertEquals(RattleCrate.Origin.Detected, memory.origin)
        assertEquals(lib, memory.rootFile)
        assertFalse(memory.isStandaloneFile)
        assertSame(memory, graph.crateOf(module))
        assertSame(memory, graph.crateOf(lib))

        val app = crate("app")
        assertEquals(RattleCrate.Kind.BINARY, app.kind)
        assertEquals(main, app.rootFile)
        assertSame(app, graph.crateOf(helper))

        // a file with no root above it is a crate of its own, which is not listed
        val notes = graph.crateOf(alone)!!
        assertEquals("notes", notes.name)
        assertTrue(notes.isStandaloneFile)
        assertEquals(alone, notes.rootFile)
        assertSame(notes, graph.crateOf(alone))
        assertEquals(listOf(app, memory), graph.crates.toList())
        assertNull(graph.crateOf(text))
        assertEquals(emptyList<RattleCrate>(), graph.cratesOf(text.parent))
    }

    fun testALibraryAndABinaryInOneFolderWithoutRules() {
        val lib = file("tool/src/lib.rt")
        val main = file("tool/src/main.rt")
        val module = file("tool/src/parse.rt")

        val crates = graph.cratesNamed("tool")
        assertEquals(listOf(RattleCrate.Kind.LIBRARY, RattleCrate.Kind.BINARY), crates.map { it.kind })
        assertEquals(listOf(lib, main), crates.map { it.rootFile })
        // `lib.rt` is looked for first, as it always was
        assertEquals(crates, graph.cratesOf(module))
        assertEquals(listOf(crates[1]), graph.cratesOf(main))
    }

    fun testACrateWithNoRuleMayNameAnyLibraryAndTheNearestOfSeveral() {
        file("std/src/lib.rt")
        file("stores/disk/BUILD.bazel", "rattle_library(\n    name = \"disk_store\",\n)\n")
        val disk = file("stores/disk/src/lib.rt")
        val memory = file("stores/memory/src/lib.rt")
        val app = file("app/src/main.rt")
        val near = file("app/vendor/util/src/lib.rt")
        val far = file("other/util/src/lib.rt")
        file("other/app/src/main.rt")
        file("tools/cli/src/main.rt")

        val crate = graph.crateOf(app)!!
        assertEquals("app", crate.name)
        // `disk_store` is the name in the BUILD file; `memory` is the name of a directory with no BUILD file
        assertEquals(disk, crate.dependency("disk_store")!!.rootFile)
        assertEquals(memory, crate.dependency("memory")!!.rootFile)
        assertEquals("/src/std/src/lib.rt", path(crate.dependency("std")))
        assertNull(crate.dependency("disk"))
        // a binary is no library, so no crate can name it
        assertNull(crate.dependency("cli"))
        assertTrue(crate.findDependency("memory")!!.isGuessed)
        // of two libraries of one name, the one with more directories in common
        assertEquals(near, crate.dependency("util")!!.rootFile)
        assertEquals(far, graph.crateOf(myFixture.findFileInTempDir("other/app/src/main.rt"))!!.dependency("util")!!.rootFile)
        // from where neither is nearer, both are possible
        val elsewhere = graph.crateOf(myFixture.findFileInTempDir("tools/cli/src/main.rt"))!!.findDependency("util")!!
        assertEquals(listOf(near, far), (listOf(elsewhere.crate) + elsewhere.alternatives).map { it.rootFile })

        assertEquals(setOf("std", "disk_store", "memory", "util"), crate.nameableCrates.keys)
        assertTrue(crate in graph.cratesNamed("memory").single().dependents)
        // the library of the rule has what its rule gives it, and no more
        assertEquals(emptyList<String>(), graph.cratesNamed("disk_store").single().dependencies.map { it.name })
    }

    fun testARootBesideItsBuildFileIsStillTheLibraryOfTheRule() {
        file("dep/BUILD.bazel", "rattle_library(name = \"renamed\")")
        val lib = file("dep/lib.rt")
        val module = file("dep/part.rt")

        val renamed = crate("renamed")
        assertEquals(lib, renamed.rootFile)
        assertEquals(listOf(renamed), graph.crates.toList())
        assertSame(renamed, graph.crateOf(module))
    }

    // ---- the graph ----

    fun testDependentsFollowTheRules() {
        toolchain()
        file("base/BUILD.bazel", "rattle_library(name = \"base\")")
        file("base/src/lib.rt")
        file("syntax/BUILD.bazel", "rattle_library(name = \"syntax\", deps = [\"//base\"])")
        file("syntax/src/lib.rt")
        file("cli/BUILD.bazel", "rattle_binary(name = \"cli\", deps = [\"//syntax\"])")
        file("cli/src/main.rt")
        file("loose/src/main.rt")

        val base = crate("base")
        val syntax = crate("syntax")
        val cli = crate("cli")
        val loose = crate("loose")
        assertEquals(setOf(syntax, loose), base.dependents)
        assertEquals(setOf(syntax, cli, loose), base.transitiveDependents)
        assertEquals(setOf(crate("core"), base), syntax.transitiveDependencies)
        assertEquals(setOf(syntax, base, crate("core")), cli.transitiveDependencies)
        assertEquals(emptySet<RattleCrate>(), cli.dependents)
        // the crate with no rule may name every library
        assertTrue(loose.transitiveDependencies.containsAll(listOf(base, syntax, crate("std"))))
        assertFalse(cli in loose.transitiveDependencies)
    }

    fun testTheCratesOfTheStandardLibrary() {
        toolchain("rattle/")
        file("rattle/library/tests/BUILD.bazel", "rattle_library(name = \"helpers\")")
        file("rattle/library/tests/src/lib.rt")
        file("rattle/elsewhere/std/BUILD.bazel", "rattle_library(name = \"std\")")
        file("rattle/elsewhere/std/src/lib.rt")
        val user = file("rattle/tools/user.rt")

        assertEquals(listOf("alloc", "core", "std"), graph.libraryCrates().map { it.name })
        assertEquals("/src/rattle/library/std/src/lib.rt", path(graph.libraryCrate("std")))
        assertEquals("/src/rattle/library/core/src/lib.rt", path(graph.libraryCrate("core", user)))
        assertNull(graph.libraryCrate("helpers"))
        assertFalse(graph.cratesNamed("helpers").single().isStandardLibrary)
        assertEquals(listOf(true, false), graph.cratesNamed("std").map { it.isStandardLibrary }.sortedDescending())
    }

    fun testACopyOfTheLibraryInAFolderIsFoundByItsName() {
        file("first/std/src/lib.rt")
        file("first/core/src/lib.rt")
        file("second/std/src/lib.rt")
        val user = file("second/app/main.rt")

        assertEquals(listOf("core", "std", "std"), graph.libraryCrates().map { it.name })
        assertEquals("/src/second/std/src/lib.rt", path(graph.libraryCrate("std", user)))
        assertEquals("/src/first/core/src/lib.rt", path(graph.libraryCrate("core", user)))
    }

    fun testTheIdOfACrateTellsItInALaterModel() {
        toolchain()
        file("lib/BUILD.bazel", "rattle_library(name = \"lib\")")
        file("lib/src/lib.rt")
        file("plain/src/lib.rt")

        assertEquals("bazel:/src//lib:lib", crate("lib").id)
        assertEquals("detected:/src/plain/src/lib.rt", crate("plain").id)
        assertEquals("lib (//lib:lib)", crate("lib").toString())
    }
}
