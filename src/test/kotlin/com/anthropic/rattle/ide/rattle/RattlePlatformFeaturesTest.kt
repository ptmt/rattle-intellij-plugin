package com.anthropic.rattle.ide.rattle

import com.anthropic.rattle.ide.antt.AnTTLanguage
import com.anthropic.rattle.ide.rattle.editor.RattleFoldingBuilder
import com.anthropic.rattle.ide.rattle.navigation.RattleGotoSymbolContributor
import com.anthropic.rattle.ide.rattle.navigation.RattleStructureViewFactory
import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.run.RattleRunLineMarkerContributor
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RattlePlatformFeaturesTest : BasePlatformTestCase() {

    fun testParsesRealRattleProgramWithContractsAndGhost() {
        val file = myFixture.configureByText(
            "main.rt",
            """
            #![never_panics]

            ghost { from Rattle.cat.specs use Behind, Copying };

            use std::io::{self, Errno};

            const OUTPUT: u32 = 1;

            struct Buffer {
                len: usize,
            }

            enum Outcome {
                Done,
                Failed(u8),
            }

            fn write_all(mut bytes: &[u8]) -> Result<(), Errno>
                requires io { specs.Behind io.old bytes.now × (length bytes.now ≤ 4096) }
                always io { specs.Own specs.Copying io.log }
                ensures io { elim result [ Ok _ ↦ specs.Behind io.new [] | Err _ ↦ specs.HasFailed io.new ] }
            {
                prove! { length bytes.now ≤ 4096 };
                let count = OUTPUT;
                Ok(())
            }

            #[test]
            fn test_copy() {
                write_all(&[]);
            }

            fn main() -> u8 {
                0
            }
            """.trimIndent(),
        ) as RattleFile

        val fns = PsiTreeUtil.findChildrenOfType(file, RattleFnItem::class.java).toList()
        assertEquals(listOf("write_all", "test_copy", "main"), fns.map { it.name })

        val writeAll = fns[0]
        assertEquals(3, writeAll.contractClauses.size)
        assertEquals(listOf("requires", "always", "ensures"), writeAll.contractClauses.map { it.clauseKind })
        assertEquals(listOf("io", "io", "io"), writeAll.contractClauses.map { it.labelIdentifier?.text })
        assertTrue(fns[1].isTest)

        val structs = PsiTreeUtil.findChildrenOfType(file, RattleStructItem::class.java).toList()
        assertEquals(listOf("Buffer"), structs.map { it.name })

        val enums = PsiTreeUtil.findChildrenOfType(file, RattleEnumItem::class.java).toList()
        assertEquals(listOf("Outcome"), enums.map { it.name })
        assertEquals(listOf("Done", "Failed"), enums[0].variants.map { it.name })

        val ghosts = PsiTreeUtil.findChildrenOfType(file, RattleGhostUseItem::class.java).toList()
        assertEquals(1, ghosts.size)

        val macros = PsiTreeUtil.findChildrenOfType(file, RattleMacroCall::class.java).toList()
        assertEquals(listOf("prove"), macros.map { it.macroName })

        // Verify highlighting reports zero errors
        val highlights = myFixture.doHighlighting(HighlightSeverity.ERROR)
        assertTrue("Expected no error highlights, got: $highlights", highlights.isEmpty())
    }

    fun testAnTTLanguageInjectionInContracts() {
        val file = myFixture.configureByText(
            "inject.rt",
            """
            ghost { from Rattle.specs use Behind };

            fn check(x: u8) -> u8
                requires { x ≤ 100 }
                ensures { result ≡ x }
            {
                prove! { x ≤ 100 };
                x
            }
            """.trimIndent(),
        )
        val bodies = PsiTreeUtil.findChildrenOfType(file, RattleContractBody::class.java).toList()
        assertEquals(4, bodies.size)

        val injectionManager = InjectedLanguageManager.getInstance(project)
        for (body in bodies) {
            val offsetInside = body.textRange.startOffset + 2
            val injected = injectionManager.findInjectedElementAt(file, offsetInside)
            assertNotNull("Expected AnTT injection inside ${body.text}", injected)
            assertEquals(AnTTLanguage, injected!!.language)
        }
    }

    fun testReferenceResolutionAcrossFilesAndLocalScope() {
        myFixture.addFileToProject(
            "helper.rt",
            """
            pub const MAX_BYTES: usize = 4096;
            pub fn helper_fn(v: usize) -> usize { v }
            """.trimIndent(),
        )
        myFixture.configureByText(
            "caller.rt",
            """
            fn local_target() {}
            fn run(param_x: usize) -> usize {
                let local_v = param_x;
                local_target();
                helper_<caret>fn(local_v + MAX_BYTES)
            }
            """.trimIndent(),
        )

        val resolvedCrossFile = myFixture.getReferenceAtCaretPositionWithAssertion().resolve()
        assertTrue("Expected cross-file RattleFnItem, got $resolvedCrossFile", resolvedCrossFile is RattleFnItem)
        assertEquals("helper_fn", (resolvedCrossFile as RattleFnItem).name)

        // Check local parameter & let resolution
        val file = myFixture.file as RattleFile
        val refs = PsiTreeUtil.findChildrenOfType(file, RattlePath::class.java)
        val paramRef = refs.first { it.referenceName == "param_x" }
        assertTrue((paramRef.reference?.resolve() as RattlePatBinding).isParameter)

        val localRef = refs.first { it.referenceName == "local_v" }
        assertFalse((localRef.reference?.resolve() as RattlePatBinding).isParameter)

        val constRef = refs.first { it.referenceName == "MAX_BYTES" }
        assertTrue(constRef.reference?.resolve() is RattleConstItem)
    }

    fun testItemsKeepTheirPlaceAroundGhostItemsClausesAndForeignBlocks() {
        val file = myFixture.configureByText(
            "forms.rt",
            """
            pub struct Verdict<level l> logic l {
                kept: Vec<Name>,
                pub ghost was_checked: { ∥ (WasChecked {l}) kept ∥₁ },
            }

            pub trait Model {
                ghost Value: { Type 0 } = { λ _. ⊤ };
                ghost compose: { specs.algebra.Composition };
                final fn pin(self) -> Self;
            }

            impl Model for Verdict {
                ghost { from Rattle.specs use Shape };
                ghost Value = { specs.layout.Shape };

                #[total]
                fn encode(&self, out: &mut Encoder)
                    ghost model: { specs.Model }
                    requires* known { specs.value_at model }
                    panics_only_if { ¬ fits }
                    total_if { ⊤ }
                    spec { λ run. run }
                {
                    out.push(0);
                }

                pub safe fn table() -> Option<[u32; 16]> { None }
            }

            unsafe extern "C" {
                safe fn name_length(index: usize) -> usize;
            }

            macro_rules! ladder {
                (${'$'}a:ident) => { fn inside_a_macro() {} };
            }

            asm fn same(x: u8) -> u8
                ensures { result ≡ x }
                for "x86-64-v3" { specs.copy }
            {
                x
            }

            fn count_if<level l>(is_wanted: bool)
                logic l
                canceled { ⊤ }
            {}

            fn last() {}
            """.trimIndent(),
        ) as RattleFile

        // What the file itself holds: nothing leaks out of a block, and nothing is swallowed by one. The function
        // in the rules of the macro is not among them: the rules are tokens, not items.
        assertEquals(
            listOf("Verdict", "Model", "name_length", "ladder", "same", "count_if", "last"),
            PsiTreeUtil.findChildrenOfType(file, RattleNamedElement::class.java)
                .filter { it !is RattleLocalElementImpl && it !is RattleFieldDecl && methodOwner(it) == null }
                .mapNotNull { it.name },
        )
        assertEquals(listOf("Verdict", "Model", null, null, "ladder", "same", "count_if", "last"), file.items.map { (it as? RattleNamedElement)?.name })
        val impl = PsiTreeUtil.findChildOfType(file, RattleImplItem::class.java)!!
        assertEquals(listOf("encode", "table"), PsiTreeUtil.findChildrenOfType(impl, RattleFnItem::class.java).map { it.name })
        assertEquals(listOf("Value"), PsiTreeUtil.findChildrenOfType(impl, RattleGhostItem::class.java).map { it.name })
        assertEquals(1, PsiTreeUtil.findChildrenOfType(impl, RattleGhostUseItem::class.java).size)

        val trait = PsiTreeUtil.findChildOfType(file, RattleTraitItem::class.java)!!
        assertEquals(listOf("pin"), PsiTreeUtil.findChildrenOfType(trait, RattleFnItem::class.java).map { it.name })

        val struct = PsiTreeUtil.findChildOfType(file, RattleStructItem::class.java)!!
        assertEquals(
            listOf("kept", "was_checked"),
            PsiTreeUtil.findChildrenOfType(struct, RattleFieldDecl::class.java).map { it.name },
        )

        val encode = PsiTreeUtil.findChildrenOfType(impl, RattleFnItem::class.java).first()
        assertEquals(
            listOf("ghost", "requires", "panics_only_if", "total_if", "spec"),
            encode.contractClauses.map { it.clauseKind },
        )
        assertEquals(listOf("model", "known", null, null, null), encode.contractClauses.map { it.labelIdentifier?.text })

        // an `asm fn` names its machine code in a clause, and has a body like any other function
        val same = PsiTreeUtil.findChildrenOfType(file, RattleFnItem::class.java).first { it.name == "same" }
        assertTrue(same.isAsm)
        assertEquals(listOf("ensures", "for"), same.contractClauses.map { it.clauseKind })
        assertEquals("\"x86-64-v3\"", same.contractClauses[1].targetElement?.text)
        assertNotNull(same.block)

        val countIf = PsiTreeUtil.findChildrenOfType(file, RattleFnItem::class.java).first { it.name == "count_if" }
        // `logic l` gives the level of the function, as it does for a type: it stands with the `where` clause
        assertEquals(listOf("canceled"), countIf.contractClauses.map { it.clauseKind })
        assertEquals("l", countIf.whereClause?.logicPred?.levelName)
        assertEquals("l", struct.whereClause?.logicPred?.levelName)
        assertEquals(listOf("l"), struct.typeParamList?.levelParams?.map { it.name })

        val highlights = myFixture.doHighlighting(HighlightSeverity.ERROR)
        assertTrue("Expected no error highlights, got: $highlights", highlights.isEmpty())
    }

    private fun methodOwner(element: com.intellij.psi.PsiElement): com.intellij.psi.PsiElement? =
        PsiTreeUtil.getParentOfType(element, RattleImplItem::class.java, RattleTraitItem::class.java)

    fun testEveryPathSegmentIsAReferenceAndFindUsagesCountsThem() {
        myFixture.addFileToProject(
            "shapes.rt",
            """
            pub enum Shape {
                Circle(Radius),
                Square,
            }
            pub struct Radius(u32);
            pub fn area<S: Into<Vec<Shape>>>(shapes: S) -> u32 { 0 }
            """.trimIndent(),
        )
        val file = myFixture.configureByText(
            "draw.rt",
            """
            fn draw(scale: u32) -> Shape {
                let total = scale;
                Shape::Square
            }
            fn scale(factor: u32) -> u32 { factor }
            """.trimIndent(),
        ) as RattleFile

        val shapes = myFixture.findFileInTempDir("shapes.rt").let { psiManager.findFile(it) } as RattleFile
        val shape = PsiTreeUtil.findChildOfType(shapes, RattleEnumItem::class.java)!!
        val radius = PsiTreeUtil.findChildOfType(shapes, RattleStructItem::class.java)!!
        val area = PsiTreeUtil.findChildOfType(shapes, RattleFnItem::class.java)!!
        assertEquals("the nested `>>>` must not swallow the rest of the function", "area", area.name)

        // `Shape::Square`: the qualifier resolves to the enum, the last segment to the variant
        val path = PsiTreeUtil.findChildrenOfType(file, RattlePath::class.java).first { it.text == "Shape::Square" }
        assertEquals(shape, path.qualifier!!.reference!!.resolve())
        assertEquals(shape.variants[1], path.reference!!.resolve())

        // return type + qualifier in draw.rt, generic bound in shapes.rt
        assertEquals(3, myFixture.findUsages(shape).size)
        // variant payload
        assertEquals(1, myFixture.findUsages(radius).size)
        // the parameter `scale` of draw() shadows the function `scale`, so `let total = scale` is not its usage
        val scale = PsiTreeUtil.findChildrenOfType(file, RattleFnItem::class.java).first { it.name == "scale" }
        assertEquals(0, myFixture.findUsages(scale).size)
    }

    fun testGotoSymbolFindsItemsOfOtherFilesThroughTheIndex() {
        myFixture.addFileToProject(
            "a.rt",
            """
            pub struct Alpha { len: usize }
            impl Alpha {
                pub fn make(seed: usize) -> Alpha { let local = seed; Alpha { len: local } }
            }
            """.trimIndent(),
        )
        myFixture.addFileToProject("b.rt", "pub enum Beta { First, Second }")

        val contributor = RattleGotoSymbolContributor()
        val scope = GlobalSearchScope.projectScope(project)
        val names = mutableListOf<String>()
        contributor.processNames({ names.add(it); true }, scope, null)
        assertTrue("got $names", names.containsAll(listOf("Alpha", "make", "Beta", "First", "Second")))

        fun symbols(name: String): List<com.intellij.navigation.NavigationItem> {
            val items = mutableListOf<com.intellij.navigation.NavigationItem>()
            contributor.processElementsWithName(
                name,
                { items.add(it); true },
                com.intellij.util.indexing.FindSymbolParameters.simple(project, false),
            )
            return items
        }
        assertEquals(listOf("Beta"), symbols("Beta").map { it.name })
        assertTrue(symbols("Beta").single() is RattleEnumItem)
        // a field is a symbol; parameters and locals are seen only inside their function
        assertTrue(symbols("len").single() is RattleFieldDecl)
        for (name in listOf("seed", "local")) {
            assertEquals(name, emptyList<String>(), symbols(name).map { it.name })
        }
    }

    fun testBodiesOfMatchesAndStructLiteralsFold() {
        myFixture.configureByText(
            "folds.rt",
            """
            fn pick(kind: Kind) -> Point {
                match kind {
                    Kind::Zero => Point {
                        x: 0,
                        y: 0,
                    },
                    other => other.point(),
                }
            }
            """.trimIndent(),
        )
        val document = myFixture.editor.document
        val folded = com.intellij.lang.folding.LanguageFolding.buildFoldingDescriptors(
            com.intellij.lang.folding.LanguageFolding.INSTANCE.forLanguage(RattleLanguage)!!,
            myFixture.file,
            document,
            false,
        ).map { document.getLineNumber(it.range.startOffset) + 1 to document.getLineNumber(it.range.endOffset) + 1 }

        // the body of the function, the arms of the match, the fields of the literal: first and last line of each
        assertEquals(listOf(1 to 9, 2 to 8, 3 to 6), folded.sortedBy { it.first })
    }

    fun testTheEditorLexesAgainWhatAnEditChangesTheMeaningOf() {
        // the lexer looks back at the `.` before a number, so typing one has to split the float after it
        myFixture.configureByText("edit.rt", "fn f() { pair <caret>0.1; a > b; }")
        fun shown(): List<String> {
            val iterator = (myFixture.editor as com.intellij.openapi.editor.ex.EditorEx).highlighter.createIterator(0)
            val tokens = ArrayList<String>()
            while (!iterator.atEnd()) {
                tokens += "${iterator.tokenType}:${myFixture.editor.document.text.substring(iterator.start, iterator.end)}"
                iterator.advance()
            }
            return tokens
        }
        fun lexed(): List<String> {
            val text = myFixture.editor.document.text
            val lexer = com.anthropic.rattle.ide.rattle.lexer.RattleLexer()
            lexer.start(text)
            val tokens = ArrayList<String>()
            while (lexer.tokenType != null) {
                tokens += "${lexer.tokenType}:${text.substring(lexer.tokenStart, lexer.tokenEnd)}"
                lexer.advance()
            }
            return tokens
        }
        assertTrue("RattleTokenType.NUMBER:0.1" in lexed())
        assertEquals(lexed(), shown())
        myFixture.type(".")
        assertTrue(lexed().containsAll(listOf("RattleTokenType.NUMBER:0", "RattleTokenType.NUMBER:1")))
        assertEquals(lexed(), shown())
        myFixture.type("\b")
        assertTrue("RattleTokenType.NUMBER:0.1" in lexed())
        assertEquals(lexed(), shown())
        // `>` typed after `>`: two tokens for the lexer, one operator for the parser
        myFixture.editor.caretModel.moveToOffset(myFixture.editor.document.text.indexOf("> b") + 1)
        myFixture.type(">")
        assertEquals(lexed(), shown())
        com.intellij.psi.PsiDocumentManager.getInstance(project).commitAllDocuments()
        val shift = PsiTreeUtil.findChildrenOfType(myFixture.file, RattleBinaryExpr::class.java).last()
        assertEquals(com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes.SHR, shift.operatorType)
    }

    fun testStructureViewGotoSymbolFoldingCompletionAndGutter() {
        val file = myFixture.configureByText(
            "app.rt",
            """
            /* multi-line
               comment */
            struct Account {
                balance: u64,
            }

            fn main() -> u8
                ensures {
                    result ≡ 0
                }
            {
                req<caret>
            }
            """.trimIndent(),
        ) as RattleFile

        // Completion: unique prefix `req` auto-inserts `requires`
        val lookups = myFixture.completeBasic()
        if (lookups == null) {
            assertTrue("Expected auto-inserted 'requires'", myFixture.editor.document.text.contains("requires"))
        } else {
            val strings = lookups.map { it.lookupString }
            assertTrue("Expected 'requires' in completions: $strings", "requires" in strings)
        }

        // Structure view
        val builder = RattleStructureViewFactory().getStructureViewBuilder(file) as com.intellij.ide.structureView.TreeBasedStructureViewBuilder
        val model = builder.createStructureViewModel(myFixture.editor)
        val rootChildren = model.root.children.map { it.presentation.presentableText }
        assertEquals(listOf("Account", "main"), rootChildren)

        // Go to symbol
        val names = mutableListOf<String>()
        RattleGotoSymbolContributor().processNames({ names.add(it); true }, GlobalSearchScope.projectScope(project), null)
        assertTrue("Account" in names)
        assertTrue("main" in names)

        // Folding
        val folds = RattleFoldingBuilder().buildFoldRegions(file, myFixture.editor.document, false)
        assertTrue("Expected >= 3 fold regions (block comment, contract body, fn body), got ${folds.size}", folds.size >= 3)

        // Gutter line marker on main()
        val mainFn = PsiTreeUtil.findChildrenOfType(file, RattleFnItem::class.java).first { it.name == "main" }
        val info = RattleRunLineMarkerContributor().getInfo(mainFn.nameIdentifier!!)
        assertNotNull("Expected Run gutter marker on fn main()", info)
    }
}
