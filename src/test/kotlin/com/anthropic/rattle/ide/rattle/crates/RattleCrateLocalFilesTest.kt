package com.anthropic.rattle.ide.rattle.crates

import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Files
import java.nio.file.Path

/** What only files on the disk can show: symbolic links, and a project that is a part of its repository. */
class RattleCrateLocalFilesTest : BasePlatformTestCase() {
    private lateinit var root: Path

    override fun setUp() {
        super.setUp()
        root = FileUtil.createTempDirectory("rattle-crates", null).toPath().toRealPath()
    }

    private fun write(path: String, text: String = "") {
        val file = root.resolve(path)
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
    }

    private fun link(path: String, target: String) {
        val file = root.resolve(path)
        Files.createDirectories(file.parent)
        Files.createSymbolicLink(file, root.resolve(target))
    }

    private fun virtual(path: String): VirtualFile = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root.resolve(path)) ?: error("no file $path")

    private fun build(vararg directories: String): RattleCrateModel {
        VfsUtil.markDirtyAndRefresh(false, true, true, virtual(""))
        return RattleCrateModelBuilder(directories.map(::virtual)).build()
    }

    private fun toolchain() {
        write("MODULE.bazel", "module(name = \"rattle\")")
        write("library/core/BUILD.bazel", "rattle_library(name = \"core\", uses_core = False)")
        write("library/core/src/lib.rt")
        write("library/std/BUILD.bazel", "rattle_library(name = \"std\")")
        write("library/std/src/lib.rt")
    }

    fun testAProjectThatIsAPartOfItsRepository() {
        toolchain()
        write("compiler/base/BUILD.bazel", "rattle_library(name = \"base\")")
        write("compiler/base/src/lib.rt")
        write("compiler/syntax/BUILD.bazel", "rattle_library(name = \"syntax\", deps = [\"//compiler/base\", \"//library/std\"])")
        write("compiler/syntax/src/lib.rt")
        write("tools/unrelated/BUILD.bazel", "rattle_library(name = \"unrelated\")")
        write("tools/unrelated/src/lib.rt")

        // the project is `compiler/`; the module file is above it
        val model = build("compiler")
        val syntax = model.cratesNamed("syntax").single()
        val origin = syntax.origin as RattleCrate.Origin.Bazel
        assertEquals("//compiler/syntax:syntax", origin.label)
        assertEquals(virtual(""), origin.workspaceRoot)
        // the labels lead out of the project, to packages that are then read too
        assertEquals(listOf("core", "base", "std"), syntax.dependencies.map { it.name })
        assertEquals(virtual("library/std/src/lib.rt"), syntax.dependency("std")!!.rootFile)
        assertSame(syntax.dependency("std"), model.crateOf(virtual("library/std/src/lib.rt")))
        assertTrue(syntax.dependencies.none { it.isGuessed })
        // what no label leads to stays out
        assertEquals(listOf("base", "syntax", "core", "std"), model.crates.map { it.name })
        assertEquals(listOf(virtual("")), model.workspaceRoots)
    }

    fun testASourceThatIsALinkToAFileKeptElsewhere() {
        toolchain()
        write("lib/BUILD.bazel", "rattle_library(name = \"lib\")")
        write("lib/src/lib.rt", "mod option;")
        write("third_party/origin/lib/src/option.rt", "pub enum Option<T> { None, Some(T) }")
        link("lib/src/option.rt", "third_party/origin/lib/src/option.rt")
        write("app/BUILD.bazel", "rattle_binary(name = \"app\")")
        write("third_party/origin/app/src/main.rt", "fn main() {}")
        write("third_party/origin/app/src/helper.rt")
        link("app/src/main.rt", "third_party/origin/app/src/main.rt")
        // Bazel's links to its output, which would show every crate once more
        link("bazel-bin", "lib")
        link("bazel-rattle", ".")

        val model = build("")
        val lib = model.cratesNamed("lib").single()
        val app = model.cratesNamed("app").single()
        // the link is the module, and the file that it leads to is in the same crate
        assertEquals(listOf(lib), model.cratesOf(virtual("lib/src/option.rt")))
        assertEquals(listOf(lib), model.cratesOf(virtual("third_party/origin/lib/src/option.rt")))
        assertEquals(virtual("app/src/main.rt"), app.rootFile)
        assertEquals(listOf(app), model.cratesOf(virtual("third_party/origin/app/src/main.rt")))
        // the `main.rt` that the link leads to is no crate of its own, and what is beside it is in the crate above
        assertEquals(listOf("app", "lib", "core", "std"), model.crates.map { it.name })
        assertEquals(listOf(app), model.cratesOf(virtual("third_party/origin/app/src/helper.rt")))
    }
}
