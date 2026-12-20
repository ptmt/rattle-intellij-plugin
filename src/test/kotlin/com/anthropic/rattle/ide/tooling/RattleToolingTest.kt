package com.anthropic.rattle.ide.tooling

import com.anthropic.rattle.ide.format.RattleExternalFormattingService
import com.anthropic.rattle.ide.lsp.AnTTLspServerDescriptor
import com.anthropic.rattle.ide.run.RattleBazelTargetResolver
import com.anthropic.rattle.ide.run.RattleRunConfiguration
import com.anthropic.rattle.ide.run.RattleRunConfigurationType
import com.anthropic.rattle.ide.run.RattleRunMode
import com.anthropic.rattle.ide.toolchain.RattleSettings
import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.io.File
import java.nio.file.Files

class RattleToolingTest : BasePlatformTestCase() {

    fun testBazelTargetResolverFindsNearestBuildTarget() {
        val workspace = Files.createTempDirectory("rattle-ws-").toFile()
        try {
            File(workspace, "MODULE.bazel").writeText("module(name = \"demo\")\n")
            val pkgDir = File(workspace, "tests/programs/cat")
            val srcDir = File(pkgDir, "src").apply { mkdirs() }
            File(pkgDir, "BUILD.bazel").writeText(
                """
                load("//tests:defs.bzl", "program_test")
                program_test(
                    name = "cat",
                    input = "src/main.rt",
                )
                """.trimIndent(),
            )
            val mainRt = File(srcDir, "main.rt").apply { writeText("fn main() -> u8 { 0 }\n") }

            val resolved = RattleBazelTargetResolver.resolveForFile(mainRt)
            assertNotNull(resolved)
            assertEquals("//tests/programs/cat:cat", resolved!!.label)
            assertEquals("program_test", resolved.ruleKind)
            assertEquals(workspace.canonicalFile, resolved.workspaceRoot.canonicalFile)
        } finally {
            workspace.deleteRecursively()
        }
    }

    fun testRunConfigurationCommandLineForAllModes() {
        val settings = RattleSettings().apply {
            bazelPath = "/usr/local/bin/bazel"
            anttPath = "/usr/local/bin/antt"
        }
        val factory = RattleRunConfigurationType().configurationFactories.first()
        val config = RattleRunConfiguration(project, factory, "Test")

        // 1. DEV_CHECK with --only filter
        config.mode = RattleRunMode.DEV_CHECK
        config.target = "//tests/programs/cat:cat"
        config.onlyFilter = "write_all"
        config.extraArgs = ""
        val devCmd = config.buildCommandLine(settings)
        assertEquals(
            listOf("/usr/local/bin/bazel", "run", "//tests/programs/cat:cat.dev", "--", "--only", "write_all"),
            devCmd.getCommandLineList(null),
        )

        // 2. BUILD
        config.mode = RattleRunMode.BUILD
        config.onlyFilter = ""
        val buildCmd = config.buildCommandLine(settings)
        assertEquals(
            listOf("/usr/local/bin/bazel", "build", "//tests/programs/cat:cat"),
            buildCmd.getCommandLineList(null),
        )

        // 3. TEST
        config.mode = RattleRunMode.TEST
        val testCmd = config.buildCommandLine(settings)
        assertEquals(
            listOf("/usr/local/bin/bazel", "test", "//tests/programs/cat:cat"),
            testCmd.getCommandLineList(null),
        )

        // 4. ANTT_CHECK
        config.mode = RattleRunMode.ANTT_CHECK
        config.target = "/tmp/specs/Lib.antt"
        val anttCmd = config.buildCommandLine(settings)
        assertEquals(
            listOf("/usr/local/bin/antt", "check", "/tmp/specs/Lib.antt"),
            anttCmd.getCommandLineList(null),
        )
    }

    fun testFormatterPlanForAnTTAndRattle() {
        val ws = Files.createTempDirectory("rattle-fmt-ws-").toFile()
        try {
            File(ws, "MODULE.bazel").writeText("")
            val settings = RattleSettings().apply {
                anttPath = "/opt/bin/antt"
                rattleFormatPath = "/opt/bin/rattle_format"
                bazelPath = "/opt/bin/bazel"
                workspaceRoot = ws.absolutePath
            }
            val anttTemp = File(ws, "sample.antt")
            val anttPlan = RattleExternalFormattingService.buildFormatPlan(
                project = project,
                isAnTT = true,
                targetFile = anttTemp,
                settings = settings,
            )
            assertNotNull(anttPlan)
            assertTrue(anttPlan!!.readsStdout)
            assertEquals(
                listOf("/opt/bin/antt", "fmt", "--stdout", anttTemp.absolutePath),
                anttPlan.commandLine.getCommandLineList(null),
            )

            val rtTemp = File(ws, "sample.rt")
            val rtDirectPlan = RattleExternalFormattingService.buildFormatPlan(
                project = project,
                isAnTT = false,
                targetFile = rtTemp,
                settings = settings,
            )
            assertNotNull(rtDirectPlan)
            assertFalse(rtDirectPlan!!.readsStdout)
            assertEquals(
                listOf("/opt/bin/rattle_format", rtTemp.absolutePath),
                rtDirectPlan.commandLine.getCommandLineList(null),
            )

            // Fallback to bazel run //tools/format/cli:rattle_format when rattleFormatPath is empty
            settings.rattleFormatPath = ""
            val rtBazelPlan = RattleExternalFormattingService.buildFormatPlan(
                project = project,
                isAnTT = false,
                targetFile = rtTemp,
                settings = settings,
            )
            assertNotNull(rtBazelPlan)
            assertEquals(
                listOf("/opt/bin/bazel", "run", "//tools/format/cli:rattle_format", "--", rtTemp.absolutePath),
                rtBazelPlan!!.commandLine.getCommandLineList(null),
            )
        } finally {
            ws.deleteRecursively()
        }
    }

    fun testAnTTLspDescriptor() {
        val descriptor = AnTTLspServerDescriptor(project, "/opt/bin/antt")
        assertTrue(descriptor.isSupportedFile(LightVirtualFile("Lib.antt", "")))
        assertFalse(descriptor.isSupportedFile(LightVirtualFile("main.rt", "")))
        assertEquals(
            listOf("/opt/bin/antt", "lsp", "--stdio"),
            descriptor.createCommandLine().getCommandLineList(null),
        )
    }
}
