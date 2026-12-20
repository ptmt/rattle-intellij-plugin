package com.anthropic.rattle.ide.rattle.crates

import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.DumbModeTestUtils
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** When the crates are read again, and when they are kept. */
class RattleCrateGraphInvalidationTest : BasePlatformTestCase() {
    private val graph: RattleCrateGraph get() = RattleCrateGraph.getInstance(project)

    private fun file(path: String, text: String = ""): VirtualFile = myFixture.addFileToProject(path, text.trimIndent()).virtualFile

    private fun save(file: VirtualFile, text: String) = runWriteAction { VfsUtil.saveText(file, text) }

    private fun names(): List<String> = graph.crates.map { it.name }

    /** Runs [change] and tells whether the crates were read again after it. */
    private fun readsAgain(change: () -> Unit): Boolean {
        val model = graph.model
        val count = graph.modificationTracker.modificationCount
        assertSame("the model is kept while nothing changes", model, graph.model)
        change()
        val changed = graph.model !== model
        assertEquals("the tracker tells of a new model", changed, graph.modificationTracker.modificationCount != count)
        return changed
    }

    fun testABuildFileThatChangesIsReadAgain() {
        val build = file("lib/BUILD.bazel", "rattle_library(name = \"first\")")
        file("lib/src/lib.rt")
        file("other/BUILD.bazel", "rattle_library(name = \"other\")")
        file("other/src/lib.rt")
        assertEquals(listOf("first", "other"), names())
        val other = graph.cratesNamed("other").single()

        assertTrue(readsAgain { save(build, "rattle_library(name = \"second\", deps = [\"//other\"])") })
        assertEquals(listOf("second", "other"), names())
        assertEquals(listOf("other"), graph.cratesNamed("second").single().dependencies.map { it.name })
        // a crate of the model before is another object, with the same id
        assertNotSame(other, graph.cratesNamed("other").single())
        assertEquals(other.id, graph.cratesNamed("other").single().id)
    }

    fun testASourceFileThatChangesKeepsTheModel() {
        file("lib/BUILD.bazel", "rattle_library(name = \"lib\")")
        val source = file("lib/src/lib.rt", "pub fn before() {}")
        val module = file("lib/src/part.rt")

        assertFalse(readsAgain { save(source, "pub fn after() {}\npub mod part;") })
        assertFalse(readsAgain { save(module, "pub struct Part;") })
        assertFalse(readsAgain {
            val document = FileDocumentManager.getInstance().getDocument(source)!!
            WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "// typed\n") }
        })
        assertFalse(readsAgain { FileDocumentManager.getInstance().saveAllDocuments() })
    }

    fun testABuildFileCountsWhileItIsTyped() {
        val build = file("lib/BUILD.bazel", "rattle_library(name = \"saved\")")
        file("lib/src/lib.rt")
        assertEquals(listOf("saved"), names())

        val document = FileDocumentManager.getInstance().getDocument(build)!!
        assertTrue(readsAgain { WriteCommandAction.runWriteCommandAction(project) { document.setText("rattle_library(name = \"typed\")") } })
        assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(document))
        assertEquals(listOf("typed"), names())
        // half a rule is no reason to lose the crate
        assertTrue(readsAgain { WriteCommandAction.runWriteCommandAction(project) { document.setText("rattle_library(name = \"typed\", deps = [") } })
        assertEquals(listOf("typed"), names())
    }

    fun testFilesThatComeAndGoAreSeen() {
        file("lib/BUILD.bazel", "rattle_library(name = \"lib\")")
        file("lib/src/lib.rt")
        assertEquals(listOf("lib"), names())

        // a new root file with no rule
        assertTrue(readsAgain { file("plain/src/lib.rt") })
        assertEquals(listOf("lib", "plain"), names())
        // a rule for it
        lateinit var build: VirtualFile
        assertTrue(readsAgain { build = file("plain/BUILD.bazel", "rattle_library(name = \"ruled\")") })
        assertEquals(listOf("lib", "ruled"), names())
        // the root that the rule needs
        assertTrue(readsAgain { file("app/BUILD.bazel", "rattle_binary(name = \"app\")") })
        assertNull(graph.cratesNamed("app").single().rootFile)
        assertTrue(readsAgain { file("app/src/main.rt") })
        assertEquals("/src/app/src/main.rt", graph.cratesNamed("app").single().rootFile?.path)
        // the rule goes
        assertTrue(readsAgain { runWriteAction { build.delete(this) } })
        assertEquals(listOf("app", "lib", "plain"), names().sorted())
        // a directory is renamed
        assertTrue(readsAgain { runWriteAction { myFixture.findFileInTempDir("plain").rename(this, "renamed") } })
        assertEquals(listOf("app", "lib", "renamed"), names().sorted())
        // a root file is moved into the sources of a binary, where it is no root
        assertTrue(readsAgain {
            runWriteAction { myFixture.findFileInTempDir("renamed/src/lib.rt").move(this, myFixture.findFileInTempDir("app/src")) }
        })
        assertEquals(listOf("app", "lib"), names().sorted())
        assertEquals(listOf("app"), graph.cratesOf(myFixture.findFileInTempDir("app/src/lib.rt")).map { it.name })
        // a source that a `glob` of a BUILD file may take
        assertTrue(readsAgain { file("app/src/module.rt") })
    }

    fun testAFileThatIsNoSourceKeepsTheModel() {
        file("lib/BUILD.bazel", "rattle_library(name = \"lib\")")
        file("lib/src/lib.rt")
        file("lib/notes/first.md")

        assertFalse(readsAgain { file("lib/notes/second.md", "text") })
        assertFalse(readsAgain { file("lib/src/data.json", "{}") })
        assertFalse(readsAgain { save(myFixture.findFileInTempDir("lib/notes/first.md"), "changed") })
        assertFalse(readsAgain { runWriteAction { myFixture.findFileInTempDir("lib/notes/second.md").delete(this) } })
        // an empty directory holds nothing yet; the files that come into it are seen when they come
        assertFalse(readsAgain { runWriteAction { myFixture.findFileInTempDir("lib").createChildDirectory(this, "empty") } })
        // what is under a directory with a dot is not looked at
        assertFalse(readsAgain { file("lib/.cache/copy/BUILD.bazel", "rattle_library(name = \"copy\")") })
        assertEquals(listOf("lib"), names())
    }

    fun testALoadedFileAndAModuleFileCount() {
        file("MODULE.bazel", "module(name = \"mine\")")
        file("util/BUILD.bazel", "rattle_library(name = \"util\")")
        file("util/src/lib.rt")
        val defs = file("defs.bzl", "def wrapped(name):\n    rattle_binary(name = name)\n")
        file("BUILD.bazel")
        file("app/BUILD.bazel", "load(\"//:defs.bzl\", \"wrapped\")\nwrapped(name = \"app\")")
        file("app/src/main.rt")
        assertEquals(emptyList<String>(), graph.cratesNamed("app").single().dependencies.map { it.name })

        assertTrue(readsAgain { save(defs, "def wrapped(name):\n    rattle_binary(name = name, deps = [\"@theirs//util\"])\n") })
        // no repository is called `theirs`, so the label is only a name
        assertEquals(listOf("@theirs//util:util" to true), graph.cratesNamed("app").single().dependencies.map { it.label to it.isGuessed })
        // the module file says what `@theirs` is
        assertTrue(readsAgain { save(myFixture.findFileInTempDir("MODULE.bazel"), "module(name = \"theirs\")") })
        assertEquals(listOf("@theirs//util:util" to false), graph.cratesNamed("app").single().dependencies.map { it.label to it.isGuessed })
        assertTrue(readsAgain { file("REPO.bazel", "ignore_directories([\"util\"])") })
        assertEquals(RattleCrate.Origin.Detected, graph.cratesNamed("util").single().origin)
    }

    fun testTheCratesAreThereInDumbMode() {
        file("lib/BUILD.bazel", "rattle_library(name = \"lib\")")
        val root = file("lib/src/lib.rt")
        DumbModeTestUtils.runInDumbModeSynchronously(project) {
            assertEquals(listOf("lib"), names())
            assertEquals("lib", graph.crateOf(root)?.name)
            assertTrue(readsAgain { file("more/BUILD.bazel", "rattle_library(name = \"more\")") })
            assertEquals(listOf("lib", "more"), names())
        }
    }

    fun testOnlyTheFileThatChangedIsParsedAgain() {
        val first = file("first/BUILD.bazel", "load(\"//:defs.bzl\", \"wrapped\")\nwrapped(name = \"first\")")
        file("second/BUILD.bazel", "load(\"//:defs.bzl\", \"wrapped\")\nwrapped(name = \"second\")")
        file("defs.bzl", "def wrapped(name):\n    rattle_library(name = name)\n")
        file("BUILD.bazel")
        val root = myFixture.findFileInTempDir(".")
        val sources = StarlarkSources()

        assertEquals(listOf("first", "second"), RattleCrateModelBuilder(listOf(root), sources).build().crates.map { it.name })
        assertEquals(4, sources.parseCount.get())
        RattleCrateModelBuilder(listOf(root), sources).build()
        assertEquals(4, sources.parseCount.get())
        save(first, "load(\"//:defs.bzl\", \"wrapped\")\nwrapped(name = \"renamed\")")
        assertEquals(listOf("renamed", "second"), RattleCrateModelBuilder(listOf(root), sources).build().crates.map { it.name })
        assertEquals(5, sources.parseCount.get())
    }
}
