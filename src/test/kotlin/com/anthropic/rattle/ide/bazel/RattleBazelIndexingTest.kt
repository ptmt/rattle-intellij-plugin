package com.anthropic.rattle.ide.bazel

import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.jetbrains.bazel.workspace.indexing.IndexableContentContributor
import java.nio.file.Files
import java.nio.file.Path

class RattleBazelIndexingTest : BasePlatformTestCase() {
    fun testContributorIsRegisteredWithTheBazelPlugin() {
        assertTrue(IndexableContentContributor.ep.extensionList.any { it is RattleBazelIndexableContentContributor })
    }

    fun testFindsTheTopmostDirectoriesWithSources() {
        val root = FileUtil.createTempDirectory("rattle-workspace", null).toPath()
        file(root, "MODULE.bazel")
        file(root, "docs/guide.md")
        file(root, "examples/chunks/BUILD.bazel")
        file(root, "examples/chunks/src/lib.rt")
        file(root, "examples/chunks/src/nested/more.rt")
        file(root, "examples/rounding/src/round.rt")
        file(root, "logic/proofs/sum.antt")
        file(root, ".cache/stale.rt")
        Files.createSymbolicLink(root.resolve("bazel-bin"), root.resolve("examples"))

        val roots = RattleSourceRoots.find(root).map { root.relativize(it).toString() }

        assertEquals(listOf("examples/chunks/src", "examples/rounding/src", "logic/proofs"), roots.sorted())
    }

    fun testWorkspaceRootWithSourcesIsTheOnlyRoot() {
        val root = FileUtil.createTempDirectory("rattle-workspace", null).toPath()
        file(root, "main.rt")
        file(root, "lib/util.rt")

        assertEquals(listOf(root), RattleSourceRoots.find(root))
    }

    private fun file(root: Path, relativePath: String) {
        val path = root.resolve(relativePath)
        Files.createDirectories(path.parent)
        Files.writeString(path, "")
    }
}
