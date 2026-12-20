package com.anthropic.rattle.ide.rattle.resolve

import com.anthropic.rattle.ide.rattle.psi.*
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiPolyVariantReference
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.PsiTreeUtil

/** Macros in name resolution: which macro a call means, what it expands to, and what the names around it mean then. */
class RattleMacroNamesTest : RattleNamesTestCase() {
    private fun calls(file: PsiFile, name: String): List<RattleMacroCall> =
        PsiTreeUtil.findChildrenOfType(file, RattleMacroCall::class.java).filter { it.macroName == name }

    private fun call(file: PsiFile, name: String, nth: Int = 0): RattleMacroCall = calls(file, name)[nth]

    /** The text that the call number [nth] of the macro [name] expands to, with one space for each run of spaces. */
    private fun expansionText(file: PsiFile, name: String, nth: Int = 0): String? {
        val expansion = names.expansionOf(call(file, name, nth)) as? RattleMacroExpansionImpl ?: return null
        val info = expansion.info
        return info.file.text.substring(info.prefixLength, info.prefixLength + info.textLength).replace(Regex("\\s+"), " ").trim()
    }

    /** What the token number [nth] with this text among the arguments of the macro calls of [file] refers to. */
    private fun tokenTargets(file: PsiFile, text: String, nth: Int = 0): List<PsiElement> {
        val token = tokens(file, text)[nth]
        val reference = file.findReferenceAt(token.textRange.startOffset) as? PsiPolyVariantReference ?: return emptyList()
        return reference.multiResolve(false).mapNotNull { it.element }
    }

    private fun tokens(file: PsiFile, text: String): List<PsiElement> =
        PsiTreeUtil.findChildrenOfType(file, RattleTokenTree::class.java)
            .filter { it.parent !is RattleTokenTree && it.parent is RattleMacroCall }
            .flatMap { tree -> PsiTreeUtil.collectElements(tree) { it.firstChild == null && it.text == text }.toList() }

    // ---- which macro a name means -------------------------------------------------------------------------------

    fun testAMacroIsSeenInItsModuleAndInTheModulesInsideItWhateverTheOrder() {
        // compiler/resolve/src/names/rules.rt: "Order matters only if several macros of one name are in scope"
        val lib = file(
            "src/lib.rt",
            """
            fn before() -> u8 { one!() }
            macro_rules! one { () => { 1 } }
            mod inner {
                fn inside() -> u8 { one!() + hidden!() }
                mod deeper { fn f() -> u8 { one!() } }
                macro_rules! hidden { () => { 2 } }
            }
            fn outside() -> u8 { hidden!() }
            #[macro_use]
            mod opened {
                macro_rules! lent { () => { 3 } }
                #[macro_use]
                mod more { macro_rules! far { () => { 4 } } }
            }
            fn after() -> u8 { lent!() + far!() }
            """,
        )
        assertEquals("macro one@src/lib.rt", resolve(lib, "one", 0))
        assertEquals("macro one@src/lib.rt", resolve(lib, "one", 1))
        assertEquals("macro one@src/lib.rt", resolve(lib, "one", 2))
        assertEquals("macro hidden@src/lib.rt", resolve(lib, "hidden", 0))
        // a macro of a module is not seen outside it
        assertEquals("unresolved", resolve(lib, "hidden", 1))
        // `#[macro_use]` widens that to the parent, and again from there
        assertEquals("macro lent@src/lib.rt", resolve(lib, "lent"))
        assertEquals("macro far@src/lib.rt", resolve(lib, "far"))
    }

    fun testOfSeveralMacrosOfOneNameACallMeansTheLastOneBeforeIt() {
        toolchain(
            core = """
            #[lang = "prelude"]
            pub mod prelude { pub use crate::{answer, line}; }
            #[macro_export]
            macro_rules! answer { () => { 0 } }
            #[macro_export]
            macro_rules! line { () => { 0 } }
            """,
        )
        val lib = library(
            "app", "app",
            root = """
            fn first() -> u8 { answer!() }
            macro_rules! answer { () => { 1 } }
            fn second() -> u8 { answer!() }
            macro_rules! answer { () => { 2 } }
            fn third() -> u8 { answer!() }
            fn early() -> u32 { line!() }
            macro_rules! line { () => { 7 } }
            fn late() -> u32 { line!() }
            """,
        )
        val definitions = PsiTreeUtil.findChildrenOfType(lib, RattleMacroDef::class.java).toList()
        fun macroOf(name: String, nth: Int): PsiElement = (names.resolvePath(path(lib, name, nth)) as RattlePathResolution.Resolved).single!!
        // before both definitions: the prelude's, since several are in scope and none comes before the call
        assertEquals("macro answer@library/core/src/lib.rt", resolve(lib, "answer", 0))
        assertEquals(definitions[0], macroOf("answer", 1))
        assertEquals(definitions[1], macroOf("answer", 2))
        // "Programs expect these in the prelude, so a call before a definition doesn't mean that one."
        assertEquals("macro line@library/core/src/lib.rt", resolve(lib, "line", 0))
        assertEquals(definitions[2], macroOf("line", 1))
    }

    fun testMacrosByPathAndThroughCrates() {
        toolchain(
            core = """
            #[lang = "prelude"]
            pub mod prelude { pub use crate::panic; }
            #[macro_export]
            macro_rules! panic { () => { loop {} } }
            """,
        )
        library(
            "tools", "tools",
            root = """
            #[macro_export]
            macro_rules! exported { () => { ${'$'}crate::helper() } }
            macro_rules! private { () => { 1 } }
            pub mod names { pub(crate) use private; pub use crate::exported as renamed; }
            pub fn helper() -> u8 { 1 }
            """,
        )
        library("lender", "lender", root = "#[macro_export]\nmacro_rules! lent { () => { 5 } }\n#[macro_export]\nmacro_rules! other { () => { 6 } }")
        val app = library(
            "app", "app", deps = listOf("//tools", "//lender"),
            root = """
            #[macro_use(lent)]
            extern crate lender;
            use tools::exported;
            mod inner {
                fn f() -> u8 {
                    tools::exported!() + exported!() + crate::local!() + tools::names::renamed!() + lent!() + other!() + lender::other!();
                    panic!()
                }
            }
            #[macro_export]
            macro_rules! local { () => { 2 } }
            """,
        )
        assertEquals("macro exported@tools/src/lib.rt", resolve(app, "tools::exported", 1))
        // `use tools::exported;` of the root is not a name of `inner`
        assertEquals("unresolved", resolve(app, "exported"))
        assertEquals("macro local@app/src/lib.rt", resolve(app, "crate::local"))
        assertEquals("macro exported@tools/src/lib.rt", resolve(app, "tools::names::renamed"))
        // `#[macro_use(lent)] extern crate` lends that macro to every module, and no other
        assertEquals("macro lent@lender/src/lib.rt", resolve(app, "lent"))
        assertEquals("unresolved", resolve(app, "other"))
        assertEquals("macro other@lender/src/lib.rt", resolve(app, "lender::other"))
        assertEquals("macro panic@library/core/src/lib.rt", resolve(app, "panic"))

        // `$crate` of a macro of another crate is that crate's root, where the call cannot name it otherwise
        val expansion = names.expansionOf(call(app, "exported", 0))!!
        val helper = PsiTreeUtil.findChildrenOfType(expansion.file, RattlePath::class.java).first { it.referenceName == "helper" }
        assertEquals("function helper@tools/src/lib.rt", describe(names.resolvePath(helper)))
    }

    // ---- what the def map makes of calls among items ----------------------------------------------------------------

    fun testItemsModulesImportsAndMacrosThatAMacroWrites() {
        val lib = file(
            "src/lib.rt",
            """
            macro_rules! declare {
                (${'$'}name:ident, ${'$'}module:ident) => {
                    pub struct ${'$'}name;
                    impl ${'$'}name { pub fn new() -> ${'$'}name { ${'$'}name } }
                    pub mod ${'$'}module {
                        pub use super::${'$'}name as Alias;
                        pub fn made() -> Alias { Alias }
                        macro_rules! again { (${'$'}inner:ident) => { pub const ${'$'}inner: u8 = 1; } }
                        again!(LIMIT);
                    }
                    declare!(@more ${'$'}name);
                };
                (@more ${'$'}name:ident) => { pub fn more() -> ${'$'}name { ${'$'}name } };
            }
            declare!(Point, points);
            fn user(p: Point, a: points::Alias) -> u8 { points::made(); more(); points::LIMIT }
            """,
        )
        assertEquals("struct Point@expansion.rt", resolve(lib, "Point"))
        assertEquals("struct Point@expansion.rt", resolve(lib, "points::Alias"))
        assertEquals("function made@expansion.rt", resolve(lib, "points::made"))
        assertEquals("function more@expansion.rt", resolve(lib, "more"))
        assertEquals("const LIMIT@expansion.rt", resolve(lib, "points::LIMIT"))

        // the impl that the macro wrote is an impl of the crate, as PSI of the expansion
        val defMap = names.defMapOf(lib)!!
        val crate = names.crateOf(lib.firstChild)!!
        val impls = names.implsOf(crate)
        assertEquals(listOf("impl Point"), impls.map { it.targetDisplayName })
        assertEquals(call(lib, "declare"), impls.single().containingFile.context)
        assertEquals(3, defMap.expansions.size)
        assertEquals(emptyList<String>(), defMap.failedExpansions.map { it.path })

        // the place to go to is the token of the call that became the name, or the call
        val point = (names.resolvePath(path(lib, "Point")) as RattlePathResolution.Resolved).single!!
        assertEquals("Point", point.navigationElement.text)
        assertEquals(lib, point.navigationElement.containingFile)
        assertEquals(lib.text.indexOf("Point, points"), point.navigationElement.textRange.startOffset)
        val more = (names.resolvePath(path(lib, "more")) as RattlePathResolution.Resolved).single!!
        assertEquals(call(lib, "declare"), more.navigationElement)

        // the same elements come back, and they are at the places that the def map has
        assertSame(point, (names.resolvePath(path(lib, "Point")) as RattlePathResolution.Resolved).single)
        assertSame(names.expansionOf(call(lib, "declare")), names.expansionOf(call(lib, "declare")))
        assertEquals(listOf("Point", null, "points", null), names.expansionOf(call(lib, "declare"))!!.items.map { (it as? RattleNamedElement)?.name })
    }

    fun testDerives() {
        toolchain(
            core = """
            #[lang = "prelude"]
            pub mod prelude { pub use crate::clone::Clone; pub use crate::fmt::Debug; }
            pub mod clone { #[lang = "clone"] pub trait Clone { fn clone(&self) -> Self; } }
            pub mod fmt {
                pub trait Debug { fn fmt(&self) -> u8; }
                pub use crate::Debug;
                #[macro_derive(attributes(skip))]
                #[macro_export]
                macro_rules! Debug {
                    derive() (${'$'}(#[${'$'}meta:meta])* ${'$'}vis:vis struct ${'$'}name:ident ${'$'}(${'$'}rest:tt)*) => {
                        impl ${'$'}crate::fmt::Debug for ${'$'}name { fn fmt(&self) -> u8 { 0 } }
                    };
                }
            }
            #[lang = "loose_eq"]
            pub trait LooseEq {}
            pub trait Plain {}
            """,
        )
        val lib = library(
            "app", "app",
            root = """
            use core::{LooseEq, Plain};
            #[derive(Clone, Debug, LooseEq, Plain)]
            pub struct Point<T> { #[skip] x: T }
            """,
        )
        val impls = names.implsOf(crate("app")).toList()
        // the built-in derive, the macro's, and the trait that is a lang item; `Plain` is no macro and cannot be derived
        assertEquals(listOf("impl Clone for Point", "impl Debug for Point", "impl LooseEq for Point"), impls.map { it.targetDisplayName })
        assertTrue(impls.all { it.containingFile.context is RattleStructItem })
        // the impl names the library's trait, whatever is in scope where the type stands
        assertEquals("trait Clone@library/core/src/lib.rt", describe(names.resolvePath(impls[0].traitRef!!)))
        assertEquals("trait Debug@library/core/src/lib.rt", describe(names.resolvePath(impls[1].traitRef!!)))
        assertEquals("struct Point@app/src/lib.rt", describe(names.resolvePath((impls[0].typeRef as RattlePathType).path!!)))
        // the type parameter of the impl that the derive wrote
        val bound = PsiTreeUtil.findChildrenOfType(impls[0], RattlePath::class.java).first { it.text == "T" }
        assertEquals("type parameter T@expansion.rt", describe(names.resolvePath(bound)))

        // the names in `#[derive(..)]` are references: to the trait, and to the macro that writes the impl
        fun derived(name: String): List<String> {
            val offset = lib.text.indexOf(name, lib.text.indexOf("#[derive"))
            val reference = lib.findReferenceAt(offset) as PsiPolyVariantReference
            return reference.multiResolve(false).map { describe(it.element!!) }
        }
        assertEquals(listOf("trait Clone@library/core/src/lib.rt"), derived("Clone"))
        assertEquals(listOf("trait Debug@library/core/src/lib.rt", "macro Debug@library/core/src/lib.rt"), derived("Debug"))
        assertEquals(listOf("trait Plain@library/core/src/lib.rt"), derived("Plain"))
    }

    fun testTheMembersOfAnImplAndOfATraitWithMacroCallsAmongThem() {
        val lib = file(
            "src/lib.rt",
            """
            macro_rules! getter { (${'$'}name:ident) => { fn ${'$'}name(&self) -> u8 { 0 } pair!(${'$'}name); }; }
            macro_rules! pair { (${'$'}name:ident) => { const LIMIT: u8 = 1; }; }
            pub struct Point;
            impl Point {
                fn first(&self) {}
                getter!(x);
                fn last(&self) {}
            }
            pub trait Shape { getter!(area); }
            fn f() -> u8 { Shape::area; Shape::LIMIT }
            """,
        )
        val impl = PsiTreeUtil.findChildOfType(lib, RattleImplItem::class.java)!!
        assertEquals(listOf("first", "x", "LIMIT", "last"), names.membersOf(impl).map { (it as RattleNamedElement).name })
        val trait = PsiTreeUtil.findChildOfType(lib, RattleTraitItem::class.java)!!
        assertEquals(listOf("area", "LIMIT"), names.membersOf(trait).map { (it as RattleNamedElement).name })
        // a member that a macro wrote is found by a path through the trait
        assertEquals("function area@expansion.rt", resolve(lib, "Shape::area"))
        assertEquals("const LIMIT@expansion.rt", resolve(lib, "Shape::LIMIT"))
        // the trait is in scope for a method that only the macro declares
        assertEquals(listOf("Shape"), names.traitsInScope(lib.lastChild, "area").map { it.name })
    }

    // ---- the PSI of expansions --------------------------------------------------------------------------------------

    fun testACallExpandsToWhatItsPlaceNeeds() {
        val lib = file(
            "src/lib.rt",
            """
            macro_rules! twice { (${'$'}e:expr) => { ${'$'}e + ${'$'}e }; }
            macro_rules! bind { (${'$'}name:ident, ${'$'}value:expr) => { let ${'$'}name = ${'$'}value; let hidden = 1; fn made() -> u8 { 2 } ${'$'}name }; }
            macro_rules! unit { () => { () }; }
            macro_rules! some { (${'$'}p:pat) => { Some(${'$'}p) }; }
            fn f(a: u8, o: Option<u8>) -> unit!() {
                let x = twice!(a);
                if let some!(inner) = o { inner; }
                bind!(y, a);
                y + made();
                prove! { True };
                hidden;
            }
            """,
        )
        val twice = names.expansionOf(call(lib, "twice"))!!
        assertEquals("a + a", twice.expr!!.text)
        assertTrue(twice.expr is RattleBinaryExpr)
        assertEquals(emptyList<RattleStmt>(), twice.statements)
        assertEquals(call(lib, "twice"), twice.file.context)
        assertEquals("macro twice@src/lib.rt", describe(twice.definition!!))

        val unit = names.expansionOf(call(lib, "unit"))!!
        assertTrue(unit.typeRef is RattleTupleType)
        val some = names.expansionOf(call(lib, "some"))!!
        assertEquals("Some(inner)", some.pat!!.text)

        val bind = names.expansionOf(call(lib, "bind"))!!
        assertEquals(listOf("let y = a;", "let hidden = 1;", "fn made() -> u8 { 2 }"), bind.statements.map { it.text.replace(Regex("\\s+"), " ") })
        assertEquals("y", bind.expr!!.text)

        // between the arguments and the expansion
        val argument = lib.text.indexOf("a);", lib.text.indexOf("twice!(a)"))
        val copies = twice.expandedElementsAt(argument)
        assertEquals(listOf("a", "a"), copies.map { it.text })
        assertEquals(TextRange(argument, argument + 1), twice.sourceRangeOf(copies[1]))
        // what the macro wrote itself was copied from nowhere
        assertNull(bind.sourceRangeOf(PsiTreeUtil.findChildrenOfType(bind.file, RattlePatBinding::class.java).first { it.name == "hidden" }))
        assertNull(names.expansionOf(PsiTreeUtil.findChildrenOfType(lib, RattleMacroCall::class.java).first { it.isProve }))
    }

    fun testScopesGoThroughExpansionsAsFarAsTheOriginOfANameAllows() {
        val lib = file(
            "src/lib.rt",
            """
            macro_rules! bind { (${'$'}name:ident, ${'$'}value:expr) => { let ${'$'}name = ${'$'}value; let hidden = 1; fn made() -> u8 { 2 } }; }
            macro_rules! uses { (${'$'}e:expr) => { { let local = 1; ${'$'}e + local + outer } }; }
            fn f(a: u8, local: u8, outer: u8) -> u8 {
                bind!(y, a);
                y + made();
                hidden;
                uses!(a + local);
                macro_rules! here { () => { a + later }; }
                let later = 1;
                here!()
            }
            """,
        )
        // a `let` whose name the caller gave is the caller's; one that the macro named is not seen outside it
        assertEquals("variable y@expansion.rt", resolve(lib, "y"))
        assertEquals("function made@expansion.rt", resolve(lib, "made"))
        assertEquals("unresolved", resolve(lib, "hidden"))

        // inside the expansion: the caller's `local` for what the caller wrote, the macro's own for what it wrote
        val uses = names.expansionOf(call(lib, "uses"))!!
        val paths = PsiTreeUtil.findChildrenOfType(uses.file, RattlePath::class.java).toList()
        fun inExpansion(text: String, nth: Int): String = describe(names.resolvePath(paths.filter { it.text == text }[nth]))
        assertEquals("parameter a@src/lib.rt", inExpansion("a", 0))
        assertEquals("parameter local@src/lib.rt", inExpansion("local", 0))
        assertEquals("variable local@expansion.rt", inExpansion("local", 1))
        // a name that the macro wrote does not see the variables of the caller
        assertEquals("unresolved", inExpansion("outer", 0))

        // a macro of a body sees, from its rules, the variables that are declared before it, and no later one
        val here = names.expansionOf(call(lib, "here"))!!
        val written = PsiTreeUtil.findChildrenOfType(here.file, RattlePath::class.java).toList()
        assertEquals("parameter a@src/lib.rt", describe(names.resolvePath(written.first { it.text == "a" })))
        assertEquals("unresolved", describe(names.resolvePath(written.first { it.text == "later" })))
    }

    // ---- names among the arguments of a call ------------------------------------------------------------------------

    fun testANameAmongTheArgumentsOfACallIsAReference() {
        val lib = file(
            "src/lib.rt",
            """
            macro_rules! check { (${'$'}value:expr, ${'$'}pattern:pat ${'$'}(if ${'$'}guard:expr)?) => { match ${'$'}value { ${'$'}pattern ${'$'}(if ${'$'}guard)? => true, _ => false } }; }
            macro_rules! drop_all { (${'$'}(${'$'}e:expr),*) => { () }; }
            pub enum Kind { Sized(u8), Other }
            pub fn limit() -> u8 { 3 }
            fn f(kind: Kind, count: u8) -> bool {
                drop_all!(count, limit());
                check!(kind, Kind::Sized(inner) if inner > limit() + count)
            }
            """,
        )
        val function = PsiTreeUtil.findChildrenOfType(lib, RattleFnItem::class.java).first { it.name == "limit" }
        assertEquals(listOf(function), tokenTargets(lib, "limit", 1))
        assertEquals("parameter count@src/lib.rt", tokenTargets(lib, "count", 1).joinToString { describe(it) })
        assertEquals("parameter kind@src/lib.rt", tokenTargets(lib, "kind").joinToString { describe(it) })
        assertEquals("variant Sized@src/lib.rt", tokenTargets(lib, "Sized").joinToString { describe(it) })
        assertEquals("enum Kind@src/lib.rt", tokenTargets(lib, "Kind").joinToString { describe(it) })
        // the binding of the pattern is declared among the arguments: its use leads to it, and from there to its token
        val binding = tokenTargets(lib, "inner", 1).single()
        assertTrue(binding is RattlePatBinding)
        assertEquals(tokens(lib, "inner")[0], binding.navigationElement)
        // a token that the macro drops means nothing
        assertEquals(emptyList<PsiElement>(), tokenTargets(lib, "limit", 0))

        // Find Usages of a declaration finds its uses among the arguments of calls
        val usages = ReferencesSearch.search(function).findAll().map { it.element.text.substring(it.rangeInElement.startOffset, it.rangeInElement.endOffset) to (it.element is RattleTokenTree) }
        assertEquals(listOf("limit" to true), usages)
        val count = PsiTreeUtil.findChildrenOfType(lib, RattlePatBinding::class.java).first { it.name == "count" }
        assertEquals(1, ReferencesSearch.search(count).findAll().size)
    }

    fun testRenameOfADeclarationRenamesItsUsesAmongTheArgumentsOfCalls() {
        myFixture.configureByText(
            "main.rt",
            """
            macro_rules! twice { (${'$'}e:expr) => { ${'$'}e + ${'$'}e }; }
            fn limit() -> u8 { 3 }
            fn f(count: u8) -> u8 {
                let total = twice!(count + limit());
                twice!(total) + lim<caret>it()
            }
            """.trimIndent(),
        )
        myFixture.renameElementAtCaret("bound")
        val total = PsiTreeUtil.findChildrenOfType(myFixture.file, RattlePatBinding::class.java).first { it.name == "total" }
        myFixture.renameElement(total, "sum")
        myFixture.checkResult(
            """
            macro_rules! twice { (${'$'}e:expr) => { ${'$'}e + ${'$'}e }; }
            fn bound() -> u8 { 3 }
            fn f(count: u8) -> u8 {
                let sum = twice!(count + bound());
                twice!(sum) + bound()
            }
            """.trimIndent(),
        )
    }

    fun testNestedCallsAndFragments() {
        val lib = file(
            "src/lib.rt",
            """
            macro_rules! show { (${'$'}method:ident: ${'$'}(${'$'}value:expr),*) => { list!([${'$'}(${'$'}value.${'$'}method()),*]) }; }
            macro_rules! list { (${'$'}e:expr) => { ${'$'}e }; }
            fn ranges() { show!(len: 1..2, ..); }
            macro_rules! outer { (${'$'}e:expr) => { inner!(${'$'}e) }; }
            macro_rules! inner { (${'$'}e:expr) => { [${'$'}e] }; (${'$'}a:tt + ${'$'}b:tt) => { wrong }; }
            macro_rules! items { () => { middle!(); }; }
            macro_rules! middle { () => { pub fn written() -> u8 { 1 } }; }
            items!();
            fn f() -> u8 { outer!(1 + 2); written() }
            """,
        )
        // a range with no ends that a macro passes on stays one expression before a `.`
        val shown = names.expansionOf(call(lib, "show"))!!
        assertEquals("list!([(1..2).len(), (..).len()])", shown.file.text.substringAfter("{\n").substringBeforeLast("\n}").replace(Regex("\\s+"), " ").replace(" ;", ";").trim().removeSuffix(";"))
        assertNotNull(names.expansionOf(PsiTreeUtil.findChildOfType(shown.file, RattleMacroCall::class.java)!!))
        // the expression that `outer` passes on is one token tree for `inner`, as the compiler has it
        val outer = names.expansionOf(call(lib, "outer"))!!
        val nested = PsiTreeUtil.findChildOfType(outer.file, RattleMacroCall::class.java)!!
        assertEquals("[1 + 2]", (names.expansionOf(nested) as RattleMacroExpansionImpl).let { it.info.file.text.substring(it.info.prefixLength, it.info.prefixLength + it.info.textLength) }.replace(Regex("\\s+"), " "))
        // a token of the outermost call is found in the expansion of the call inside
        assertEquals("function written@expansion.rt", resolve(lib, "written"))
        val written = (names.resolvePath(path(lib, "written")) as RattlePathResolution.Resolved).single!!
        // an item two calls deep: its file is the expansion of the inner call, whose call is in the outer expansion
        val middle = written.containingFile.context as RattleMacroCall
        assertEquals("middle", middle.macroName)
        assertEquals(call(lib, "items") as PsiElement, middle.containingFile.context)
        assertEquals(call(lib, "items"), written.navigationElement)
        assertEquals("macro items expands", "middle!();", expansionText(lib, "items"))
    }
}
