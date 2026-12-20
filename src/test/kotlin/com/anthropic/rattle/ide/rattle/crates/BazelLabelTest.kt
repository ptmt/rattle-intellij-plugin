package com.anthropic.rattle.ide.rattle.crates

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BazelLabelTest {
    private fun parse(text: String, currentPackage: String = "current/package"): String? =
        BazelLabel.parse(text, currentPackage)?.let { "${it.repository}|${it.packagePath}|${it.name}" }

    @Test
    fun `a label with a package and a name`() {
        assertEquals("null|compiler/lemmas/goals|goal_lemmas", parse("//compiler/lemmas/goals:goal_lemmas"))
        assertEquals("null|bazel/harness|plain.rt", parse("//bazel/harness:plain.rt"))
        assertEquals("null|pkg|sub/file.bzl", parse("//pkg:sub/file.bzl"))
    }

    @Test
    fun `a label with no name means the last directory of its package`() {
        assertEquals("null|library/std|std", parse("//library/std"))
        assertEquals("null|std|std", parse("//std"))
    }

    @Test
    fun `a label with no package is in the package of its file`() {
        assertEquals("null|current/package|below", parse(":below"))
        assertEquals("null|current/package|below.tests", parse("below.tests"))
        assertEquals("null|current/package|src/lib.rt", parse("src/lib.rt"))
        assertEquals("null||top", parse(":top", currentPackage = ""))
    }

    @Test
    fun `a label at the top of the repository`() {
        assertEquals("null||program", parse("//:program"))
    }

    @Test
    fun `a label of another repository`() {
        assertEquals("rattle|library/std|std", parse("@rattle//library/std"))
        assertEquals("rattle|bazel|rules.bzl", parse("@rattle//bazel:rules.bzl"))
        assertEquals("rattle||rattle", parse("@rattle"))
        assertEquals("|pkg|pkg", parse("@//pkg"))
        assertEquals("rattle+|library/core|core", parse("@@rattle+//library/core"))
        assertEquals("platforms||incompatible", parse("@platforms//:incompatible"))
    }

    @Test
    fun `what is no label of one target`() {
        assertNull(parse(""))
        assertNull(parse("//"))
        assertNull(parse("//pkg:"))
        assertNull(parse(":"))
        assertNull(parse("//pkg/..."))
        assertNull(parse("//pkg:all"))
        assertNull(parse("@repo/no/slashes"))
    }

    @Test
    fun `a label prints as Bazel writes it`() {
        assertEquals("//library/std:std", BazelLabel.parse("//library/std", "")!!.toString())
        assertEquals("@rattle//library/std:std", BazelLabel.parse("@rattle//library/std", "")!!.toString())
        assertEquals("//a:b", BazelLabel.parse(":b", "a")!!.toString())
    }

    @Test
    fun `a pattern matches whole names, with a star for any characters`() {
        assertTrue(BazelGlob.matchesName("*.rt", "main.rt"))
        assertTrue(BazelGlob.matchesName("bazel-*", "bazel-bin"))
        assertTrue(BazelGlob.matchesName("a*b*c", "a__b__c"))
        assertTrue(BazelGlob.matchesName("*", ""))
        assertTrue(BazelGlob.matchesName("stage*", "stage"))
        assertFalse(BazelGlob.matchesName("*.rt", "main.rs"))
        assertFalse(BazelGlob.matchesName("main", "main.rt"))
        assertFalse(BazelGlob.matchesName("a*b", "a__c"))
    }

    @Test
    fun `two stars match any number of directories`() {
        assertTrue(BazelGlob.matches("src/**", "src/a/b/c.rt"))
        assertTrue(BazelGlob.matches("src/**/*.rt", "src/lib.rt"))
        assertTrue(BazelGlob.matches("src/**/*.rt", "src/a/b/lib.rt"))
        assertTrue(BazelGlob.matches("**/*.antt", "proofs/Impls.antt"))
        assertFalse(BazelGlob.matches("src/*.rt", "src/a/lib.rt"))
        assertFalse(BazelGlob.matches("src/**/*.rt", "specs/lib.rt"))
        assertFalse(BazelGlob.matches("build/stage*", "build"))
    }
}
