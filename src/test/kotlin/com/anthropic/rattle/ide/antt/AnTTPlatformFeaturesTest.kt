package com.anthropic.rattle.ide.antt

import com.anthropic.rattle.ide.antt.editor.AnTTFoldingBuilder
import com.anthropic.rattle.ide.antt.navigation.AnTTGotoSymbolContributor
import com.anthropic.rattle.ide.antt.navigation.AnTTStructureViewFactory
import com.anthropic.rattle.ide.antt.psi.*
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class AnTTPlatformFeaturesTest : BasePlatformTestCase() {

    fun testParsesRealAnTTSpecsAndProofsAndAnnotatesHoles() {
        val file = myFixture.configureByText(
            "Lib.antt",
            """
            -- What `cat` claims of its system calls.
            from Prim.Native.Nat use ℕ, ◌≤◌
            from std.List use List, []

            mod Events

            abbrev pub Lags : List ℕ → Type 0
            Lags xs = xs ≡ []

            data Status : Type 0 where
              | Ok : Status
              | Failed : Status

            axiom pub base_rule : ℕ → Type 0

            pub write_all {𝓁} : Lags []
            write_all = record {
              step1 = λ known. ?open_goal;
              step2 = {! pending !};
            }
            """.trimIndent(),
        ) as AnTTFile

        val declNames = file.namedDeclarations().map { it.name }
        assertEquals(listOf("Events", "Lags", "Status", "base_rule", "write_all"), declNames)

        val holes = PsiTreeUtil.findChildrenOfType(file, AnTTHoleExpr::class.java).map { it.text }
        assertEquals(listOf("?open_goal", "{! pending !}"), holes)

        val weakWarnings = myFixture.doHighlighting(HighlightSeverity.WEAK_WARNING)
        assertTrue(
            "Expected hole weak warnings, got: ${weakWarnings.map { it.description }}",
            weakWarnings.count { it.description?.contains("Open AnTT proof hole") == true } == 2,
        )
    }

    fun testCrossFileResolutionIncludingFromInjectedRattleContract() {
        myFixture.addFileToProject(
            "specs/Lib.antt",
            """
            abbrev pub Behind : ℕ → Type 0
            Behind n = n ≡ n
            """.trimIndent(),
        )
        val proofFile = myFixture.addFileToProject(
            "proofs/Lib.antt",
            """
            from Rattle.cat.specs use Behind
            pub proof_behind : Beh<caret>ind 0
            """.trimIndent(),
        )
        myFixture.configureFromExistingVirtualFile(proofFile.virtualFile)

        val target = myFixture.getReferenceAtCaretPositionWithAssertion().resolve()
        assertTrue("Expected AnTTAbbrevDecl, got $target", target is AnTTAbbrevDecl)
        assertEquals("Behind", (target as AnTTAbbrevDecl).name)

        // Also test resolving `Behind` from an injected AnTT contract inside a `.rt` file!
        // Because `<caret>` is inside the injected contract block, `configureByText` activates the injected AnTT editor.
        val activeFile = myFixture.configureByText(
            "main.rt",
            """
            fn copy() -> u8
                requires { Beh<caret>ind 0 }
            { 0 }
            """.trimIndent(),
        )
        assertEquals(AnTTLanguage, activeFile.language)
        val resolvedFromRt = myFixture.getReferenceAtCaretPositionWithAssertion().resolve()
        assertTrue("Expected cross-language resolution to AnTTAbbrevDecl, got $resolvedFromRt", resolvedFromRt is AnTTAbbrevDecl)
        assertEquals("Behind", (resolvedFromRt as AnTTAbbrevDecl).name)
    }

    fun testCompletionOffersTheDeclarationsOfOtherFilesThatMatchWhatIsTyped() {
        myFixture.addFileToProject(
            "specs/Shapes.antt",
            """
            abbrev pub shape_of : Type 0
            shape_of = ℕ

            axiom shape_is_closed : shape_of

            axiom unrelated : Type 0
            """.trimIndent(),
        )
        myFixture.configureByText("Proof.antt", "x = sha<caret>")

        val lookups = myFixture.completeBasic().map { it.lookupString }
        assertTrue("$lookups", lookups.containsAll(listOf("shape_of", "shape_is_closed")))
        assertFalse("$lookups", "unrelated" in lookups)
    }

    fun testStructureViewGotoSymbolFoldingAndUnicodeCompletion() {
        val file = myFixture.configureByText(
            "Proof.antt",
            """
            {- Multi-line
               AnTT comment -}
            abbrev pub Copying : Type 0
            Copying = record {
              a = 1;
              b = 2;
            }
            x = equ<caret>
            """.trimIndent(),
        ) as AnTTFile

        val lookups = myFixture.completeBasic()
        if (lookups == null) {
            assertTrue("Expected auto-inserted Unicode '≡'", myFixture.editor.document.text.contains("≡"))
        } else {
            val strings = lookups.map { it.lookupString }
            assertTrue("Expected Unicode '≡' completion for 'equ', got: $strings", "≡" in strings)
        }

        val builder = AnTTStructureViewFactory().getStructureViewBuilder(file) as com.intellij.ide.structureView.TreeBasedStructureViewBuilder
        val model = builder.createStructureViewModel(myFixture.editor)
        assertEquals(listOf("Copying"), model.root.children.map { it.presentation.presentableText })

        val names = mutableListOf<String>()
        AnTTGotoSymbolContributor().processNames({ names.add(it); true }, GlobalSearchScope.projectScope(project), null)
        assertTrue("Copying" in names)

        val folds = AnTTFoldingBuilder().buildFoldRegions(file, myFixture.editor.document, false)
        assertTrue("Expected >= 2 folds (comment + record block), got ${folds.size}", folds.size >= 2)
    }

    fun testRenameOfADeclarationRewritesItsUsagesInOtherFilesAndInContracts() {
        val specs = myFixture.addFileToProject(
            "specs/Lib.antt",
            """
            abbrev pub Behind : ℕ → Type 0
            Behind n = n ≡ n
            """.trimIndent(),
        )
        val proofs = myFixture.addFileToProject(
            "proofs/Lib.antt",
            """
            from Rattle.cat.specs use Behind
            pub proof_behind : Behind 0
            """.trimIndent(),
        )
        val code = myFixture.addFileToProject("src/main.rt", "fn wait(n: u32)\n    requires { Behind n.now }\n{}")

        myFixture.renameElement(PsiTreeUtil.findChildOfType(specs, AnTTAbbrevDecl::class.java)!!, "Lagging")

        assertEquals("abbrev pub Lagging : ℕ → Type 0\nLagging n = n ≡ n", specs.text)
        assertEquals("from Rattle.cat.specs use Lagging\npub proof_behind : Lagging 0", proofs.text)
        assertEquals("fn wait(n: u32)\n    requires { Lagging n.now }\n{}", code.text)
    }
}
