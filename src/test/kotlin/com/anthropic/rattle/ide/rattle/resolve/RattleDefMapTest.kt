package com.anthropic.rattle.ide.rattle.resolve

import com.anthropic.rattle.ide.rattle.psi.RattleFnItem
import com.anthropic.rattle.ide.rattle.psi.RattleImplItem
import com.anthropic.rattle.ide.rattle.psi.RattleModItem
import com.anthropic.rattle.ide.rattle.psi.RattleStructItem
import com.anthropic.rattle.ide.rattle.resolve.defmap.RattleItemTreeBuilder
import com.anthropic.rattle.ide.rattle.resolve.defmap.RattleItemTrees
import com.anthropic.rattle.ide.rattle.resolve.defmap.TreeEnum
import com.anthropic.rattle.ide.rattle.resolve.defmap.TreeFunction
import com.anthropic.rattle.ide.rattle.resolve.defmap.TreeMacroCall
import com.anthropic.rattle.ide.rattle.resolve.defmap.TreeMacroDef
import com.anthropic.rattle.ide.rattle.resolve.defmap.TreeMod
import com.anthropic.rattle.ide.rattle.resolve.defmap.TreeStruct
import com.anthropic.rattle.ide.rattle.resolve.defmap.TreeUse
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.util.PsiTreeUtil

/** The def maps of crates: modules, imports, globs, preludes and visibility, without macros. */
class RattleDefMapTest : RattleNamesTestCase() {

    // ---- item trees -----------------------------------------------------------------------------------------------

    fun testAnItemTreeHasTheItemsOfAFileAndNothingOfTheirBodies() {
        val text = """
            #![macro_use]
            #[derive(Clone, fmt::Debug)]
            pub(crate) struct Point(pub u8, u8);
            pub enum Kind { Plain, Pair(u8, u8), Named { a: u8 } }
            #[macro_export]
            macro_rules! make { () => { 1 } }
            mod inner {
                pub(in crate::inner) fn hidden() { let x = 1; }
                make! { fn written() {} }
            }
            use a::{self, b::{C as D, *}, e as _};
            fn main() requires { true } { body(); }
        """.trimIndent()
        val tree = RattleItemTreeBuilder.build(text)

        assertEquals(listOf("macro_use"), listOfNotNull(tree.innerAttrs.macroUse?.let { "macro_use" }))
        val point = tree.items[0] as TreeStruct
        assertEquals("Point", point.name)
        assertEquals(listOf("Clone", "fmt::Debug"), point.attrs.derives.map { it.toString() })
        assertTrue(point.text!!.startsWith("#[derive(Clone, fmt::Debug)]"))
        assertEquals(listOf("Plain", "Pair", "Named"), (tree.items[1] as TreeEnum).variants.map { it.name })
        val macro = tree.items[2] as TreeMacroDef
        assertTrue(macro.attrs.isMacroExport)
        assertEquals("{ () => { 1 } }", macro.rulesText)
        val inner = tree.items[3] as TreeMod
        val innerItems = inner.items!!
        assertEquals(listOf("crate", "inner"), innerItems[0].visibility.path)
        val call = innerItems[1] as TreeMacroCall
        assertEquals(" fn written() {} ", call.argumentsText)
        assertEquals(text.indexOf(" fn written"), tree.argumentsOffset(call))
        assertEquals(
            listOf("a (self)", "a::b::C as D", "a::b::*", "a::e as _"),
            (tree.items[4] as TreeUse).imports.map { import ->
                import.path.toString() + (if (import.isGlob) "::*" else "") + (if (import.isSelf) " (self)" else "") + (import.alias?.let { " as $it" } ?: "")
            },
        )
        assertTrue((tree.items[5] as TreeFunction).hasClauses)

        // a change inside a body gives an equal tree with the same hash; a change of a signature another hash
        val otherBody = RattleItemTreeBuilder.build(text.replace("body();", "other(); more();").replace("let x = 1;", ""))
        assertEquals(tree, otherBody)
        assertEquals(tree.structureHash, otherBody.structureHash)
        val otherSignature = RattleItemTreeBuilder.build(text.replace("fn hidden()", "fn hidden(a: u8)"))
        assertEquals(tree, otherSignature)
        assertTrue(tree.structureHash != otherSignature.structureHash)
        assertFalse(tree == RattleItemTreeBuilder.build(text.replace("fn hidden()", "fn shown()")))
        // the value of a constant or a static is structure too: only the body of a function is not
        val constant = RattleItemTreeBuilder.build("const LIMIT: u8 = 1;\nstatic TABLE: [u8; 2] = [1, 2];")
        assertEquals(constant, RattleItemTreeBuilder.build("const LIMIT: u8 = 2;\nstatic TABLE: [u8; 2] = [1, 2];"))
        assertTrue(constant.structureHash != RattleItemTreeBuilder.build("const LIMIT: u8 = 2;\nstatic TABLE: [u8; 2] = [1, 2];").structureHash)
        assertTrue(constant.structureHash != RattleItemTreeBuilder.build("const LIMIT: u8 = 1;\nstatic TABLE: [u8; 2] = [1, 3];").structureHash)
    }

    // ---- modules --------------------------------------------------------------------------------------------------

    fun testTheFileOfAModuleIsFoundByTheNamesFromTheRoot() {
        // compiler/driver/src/modules.rt: "The module `a::b` is in `a/b.rt` ... beside the root"
        val root = file(
            "tool/app.rt",
            """
            mod a;
            mod outer { pub mod inner; }
            mod missing;
            fn main() { a::b::deep(); outer::inner::made(); a::top(); missing::thing(); }
            """,
        )
        file("tool/a.rt", "pub mod b;\npub fn top() {}")
        file("tool/a/b.rt", "pub fn deep() {}")
        file("tool/outer/inner.rt", "pub fn made() {}")
        // not the file of `mod a;` of a root that is not `lib.rt`: Rust would look here
        file("tool/app/a.rt", "pub fn top() {}")
        file("tool/BUILD.bazel", "load(\"//bazel:rules.bzl\", \"rattle_binary\")\nrattle_binary(name = \"app\", root = \"app.rt\", srcs = glob([\"**/*.rt\"]))")
        toolchain()

        assertEquals("function deep@tool/a/b.rt", resolve(root, "a::b::deep"))
        assertEquals("module b@tool/a.rt", resolve(root, "a::b"))
        assertEquals("function made@tool/outer/inner.rt", resolve(root, "outer::inner::made"))
        assertEquals("function top@tool/a.rt", resolve(root, "a::top"))
        assertEquals("module missing@tool/app.rt", resolve(root, "missing"))
        assertEquals("unresolved", resolve(root, "missing::thing"))
    }

    fun testSelfSuperCrateAndAbsolutePaths() {
        toolchain()
        library("shapes", "shapes", root = "pub struct Circle;")
        val lib = library(
            "geometry", "geometry", deps = listOf("//shapes"),
            root = """
            pub mod plane {
                pub mod point {
                    pub struct Point;
                    fn a(x: self::Point, y: super::Line, z: crate::plane::Line, w: super::super::Top, v: ::shapes::Circle, u: shapes::Circle) {}
                }
                pub struct Line;
            }
            pub struct Top;
            """,
        )

        assertEquals("struct Point@geometry/src/lib.rt", resolve(lib, "self::Point"))
        assertEquals("module point@geometry/src/lib.rt", resolve(lib, "self"))
        assertEquals("struct Line@geometry/src/lib.rt", resolve(lib, "super::Line"))
        assertEquals("module plane@geometry/src/lib.rt", resolve(lib, "super"))
        assertEquals("file geometry/src/lib.rt", resolve(lib, "crate"))
        assertEquals("struct Line@geometry/src/lib.rt", resolve(lib, "crate::plane::Line"))
        assertEquals("file geometry/src/lib.rt", resolve(lib, "super::super"))
        assertEquals("struct Top@geometry/src/lib.rt", resolve(lib, "super::super::Top"))
        assertEquals("file shapes/src/lib.rt", resolve(lib, "::shapes"))
        assertEquals("struct Circle@shapes/src/lib.rt", resolve(lib, "::shapes::Circle"))
        assertEquals("struct Circle@shapes/src/lib.rt", resolve(lib, "shapes::Circle"))
    }

    fun testACrateIsNamedOnlyByTheCratesThatDependOnItDirectly() {
        toolchain()
        library("base", "base", root = "pub struct Id;")
        library("middle", "middle", deps = listOf("//base"), root = "pub use base::Id;\npub struct Own;")
        val app = binary("app", "app", deps = listOf("//middle"), root = "fn main(a: middle::Id, b: base::Id, c: middle::Own) {}")

        // a re-export leads to the item of a crate that `app` cannot name itself
        assertEquals("struct Id@base/src/lib.rt", resolve(app, "middle::Id"))
        assertEquals("unresolved", resolve(app, "base"))
        assertEquals("struct Own@middle/src/lib.rt", resolve(app, "middle::Own"))
    }

    // ---- imports and globs ----------------------------------------------------------------------------------------

    fun testImportsGoThroughOtherImportsUntilNoneMakesProgress() {
        val lib = file(
            "src/lib.rt",
            """
            use third::Thing;
            use second as third;
            use first::inner as second;
            mod first { pub mod inner { pub struct Thing; } }
            fn f(t: Thing) {}
            """,
        )
        assertEquals("struct Thing@src/lib.rt", resolve(lib, "Thing"))
        assertEquals("module inner@src/lib.rt", resolve(lib, "second"))
        assertEquals("module inner@src/lib.rt", resolve(lib, "third"))
    }

    fun testANameOfTheModuleHidesWhatAGlobBringsAndTwoGlobsGiveBoth() {
        val lib = file(
            "src/lib.rt",
            """
            mod a { pub struct Shared; pub struct OnlyA; pub struct Both; }
            mod b { pub struct Shared; pub struct Both; }
            mod user {
                use crate::a::*;
                use crate::b::*;
                use crate::b::Shared;
                fn f(x: Shared, y: OnlyA, z: Both) {}
            }
            """,
        )
        val structs = PsiTreeUtil.findChildrenOfType(lib, RattleStructItem::class.java).toList()
        // the explicit import wins over both globs
        assertEquals(listOf(structs[3]), (names.resolvePath(path(lib, "Shared")) as RattlePathResolution.Resolved).targets)
        assertEquals("struct OnlyA@src/lib.rt", resolve(lib, "OnlyA"))
        // the compiler reports `AmbiguousName`; both are the answer here
        assertEquals(listOf(structs[2], structs[4]), (names.resolvePath(path(lib, "Both")) as RattlePathResolution.Resolved).targets)
    }

    fun testAGlobBringsWhatItsModuleCanSeeAndMakesItNoMoreVisibleThanItself() {
        // compiler/resolve/src/names/globs.rt
        val lib = file(
            "src/lib.rt",
            """
            mod deep {
                pub mod source {
                    pub struct Open;
                    pub(crate) struct ForCrate;
                    pub(super) struct ForDeep;
                    pub(in crate::deep) struct AlsoForDeep;
                    struct Private;
                }
                pub mod sibling {
                    use super::source::*;
                    fn f(a: Open, b: ForCrate, c: ForDeep, d: AlsoForDeep, e: Private) {}
                }
                // a private glob: the names stay in this module
                use self::source::*;
            }
            mod relay {
                pub use crate::deep::source::*;
            }
            mod outside {
                use crate::deep::source::*;
                fn g(a: Open, b: ForCrate, c: ForDeep, e: Private) {}
            }
            mod through {
                use crate::relay::*;
                use crate::deep::*;
                fn h(a: Open, b: ForCrate, c: ForDeep, m: source::Open) {}
            }
            """,
        )
        fun inFunction(name: String, type: String): String {
            val function = PsiTreeUtil.findChildrenOfType(lib, RattleFnItem::class.java).first { it.name == name }
            val path = PsiTreeUtil.findChildrenOfType(function, com.anthropic.rattle.ide.rattle.psi.RattlePath::class.java).first { it.text == type }
            return describe(names.resolvePath(path)).substringBefore('@')
        }
        assertEquals("struct Open", inFunction("f", "Open"))
        assertEquals("struct ForCrate", inFunction("f", "ForCrate"))
        assertEquals("struct ForDeep", inFunction("f", "ForDeep"))
        assertEquals("struct AlsoForDeep", inFunction("f", "AlsoForDeep"))
        assertEquals("unresolved", inFunction("f", "Private"))

        assertEquals("struct Open", inFunction("g", "Open"))
        assertEquals("struct ForCrate", inFunction("g", "ForCrate"))
        assertEquals("unresolved", inFunction("g", "ForDeep"))
        assertEquals("unresolved", inFunction("g", "Private"))

        // `relay` re-exports what it can see: `ForCrate` too, but not `ForDeep`, which it cannot see itself
        assertEquals("struct Open", inFunction("h", "Open"))
        assertEquals("struct ForCrate", inFunction("h", "ForCrate"))
        assertEquals("unresolved", inFunction("h", "ForDeep"))
        // the private glob of `deep` passes nothing on, but its own module `source` is public
        assertEquals("struct Open", inFunction("h", "source::Open"))
    }

    fun testGlobsThatFormACycleBringTheNamesOfEachOther() {
        val lib = file(
            "src/lib.rt",
            """
            mod a { pub use crate::b::*; pub struct InA; fn f(x: InB) {} }
            mod b { pub use crate::a::*; pub struct InB; fn g(x: InA) {} }
            fn h(x: a::InB, y: b::InA) {}
            """,
        )
        assertEquals("struct InB@src/lib.rt", resolve(lib, "InB"))
        assertEquals("struct InA@src/lib.rt", resolve(lib, "InA"))
        assertEquals("struct InB@src/lib.rt", resolve(lib, "a::InB"))
        assertEquals("struct InA@src/lib.rt", resolve(lib, "b::InA"))
    }

    fun testUseTreesWithGroupsSelfAliasesAndUnderscore() {
        val lib = file(
            "src/lib.rt",
            """
            mod shapes {
                pub mod circle { pub struct Circle; pub fn area() {} }
                pub trait Draw { fn draw(&self); }
                pub trait Hidden { fn hide(&self); }
                pub fn circle() {}
            }
            use shapes::{self, circle::{self, Circle as Round, area}, Draw as _};
            fn f(a: Round, b: circle::Circle, c: shapes::circle::Circle) { area(); circle(); }
            """,
        )
        assertEquals("struct Circle@src/lib.rt", resolve(lib, "Round"))
        assertEquals("struct Circle@src/lib.rt", resolve(lib, "circle::Circle"))
        assertEquals("function area@src/lib.rt", resolve(lib, "area", 1))
        // `circle::{self}` brings the module only: the function `circle` of `shapes` is no name of the root
        assertEquals("unresolved", resolve(lib, "circle", 2))
        // the names in the braces are references: `self` to the module before the braces
        assertEquals("module circle@src/lib.rt", resolve(lib, "self", 1))
        assertEquals("module shapes@src/lib.rt", resolve(lib, "self", 0))
        // the module and the function of one name are both what `use shapes::circle` would bring
        val both = file("src/both.rt", "use crate::shapes::circle;")
        assertEquals("module circle@src/lib.rt | function circle@src/lib.rt", resolve(both, "crate::shapes::circle"))

        // `Draw as _` gives no name, but its methods can be called
        val function = PsiTreeUtil.findChildrenOfType(lib, RattleFnItem::class.java).last()
        assertEquals(listOf("Draw"), names.traitsInScope(function.block!!).map { it.name })
        assertEquals(listOf("Draw"), names.traitsInScope(function.block!!, "draw").map { it.name })
        assertEquals(emptyList<String>(), names.traitsInScope(function.block!!, "hide").map { it.name })
    }

    fun testVariantsAreMembersOfTheirEnum() {
        val lib = file(
            "src/lib.rt",
            """
            pub enum Kind { Plain, Pair(u8, u8), Named { a: u8 } }
            mod user {
                use crate::Kind::{self, Plain};
                use crate::Kind::*;
                fn f(k: Kind) -> Kind {
                    let a = Plain;
                    let b = Pair(1, 2);
                    let c = Named { a: 1 };
                    let d = Kind::Pair(1, 2);
                    Kind::new()
                }
            }
            """,
        )
        assertEquals("variant Plain@src/lib.rt", resolve(lib, "Plain", 1))
        assertEquals("variant Pair@src/lib.rt", resolve(lib, "Pair"))
        assertEquals("variant Named@src/lib.rt", resolve(lib, "Named"))
        assertEquals("variant Pair@src/lib.rt", resolve(lib, "Kind::Pair"))
        assertEquals("enum Kind@src/lib.rt", resolve(lib, "Kind"))
        // not a variant: a member of the type
        assertEquals("type-relative", resolve(lib, "Kind::new"))
    }

    fun testExternCrateGivesACrateAnotherName() {
        toolchain()
        library("shapes", "shapes", root = "pub struct Circle;")
        val lib = library(
            "geometry", "geometry", deps = listOf("//shapes"),
            root = """
            extern crate shapes as forms;
            extern crate self as me;
            pub struct Own;
            mod inner {
                fn f(a: forms::Circle, b: ::forms::Circle, c: me::Own, d: crate::forms::Circle) {}
            }
            """,
        )
        // the name of an `extern crate` of the root is a name of every module, as a crate's is
        assertEquals("struct Circle@shapes/src/lib.rt", resolve(lib, "forms::Circle"))
        assertEquals("struct Circle@shapes/src/lib.rt", resolve(lib, "::forms::Circle"))
        assertEquals("struct Own@geometry/src/lib.rt", resolve(lib, "me::Own"))
        assertEquals("struct Circle@shapes/src/lib.rt", resolve(lib, "crate::forms::Circle"))
    }

    // ---- preludes -------------------------------------------------------------------------------------------------

    fun testThePreludesAreSeenWhereTheCrateDependsOnTheirLibrary() {
        toolchain(
            core = """
            #[lang = "prelude"]
            pub mod prelude {
                pub use crate::option::Option::{self, None, Some};
                use crate::option::Hidden;
            }
            pub mod option {
                pub enum Option<T> { None, Some(T) }
                pub struct Hidden;
            }
            """,
            std = """
            pub mod prelude {
                pub use crate::vec::Vec;
                pub use crate::vec;
                pub mod unconfined { pub use crate::io::print; }
            }
            pub mod vec { pub struct Vec; }
            pub mod io { pub fn print() {} }
            """,
        )
        val withStd = binary("app", "app", deps = listOf("//library/std"), root = "fn main(a: Option<Vec>, b: vec::Vec) { print(); let x = None; }")
        val withoutStd = library("lean", "lean", root = "fn f(a: Option<Vec>, b: Hidden) {}")
        val unconfined = binary("loose", "loose", deps = listOf("//library/std"), root = "#![dialect(Rust)]\nfn main() { print(); }")
        val confined = binary("claims", "claims", deps = listOf("//library/std"), root = "#![dialect(Rust)]\nfn main() ensures { true } { print(); }")

        assertEquals("enum Option@library/core/src/lib.rt", resolve(withStd, "Option"))
        assertEquals("struct Vec@library/std/src/lib.rt", resolve(withStd, "Vec"))
        // "Importing the macro `vec` brings the module `vec` too": a module of `std::prelude` is no name of the prelude
        assertEquals("unresolved", resolve(withStd, "vec"))
        assertEquals("variant None@library/core/src/lib.rt", resolve(withStd, "None"))
        // `std::prelude::unconfined` only where the root is in the Rust dialect and `main` claims nothing
        assertEquals("unresolved", resolve(withStd, "print"))
        assertEquals("function print@library/std/src/lib.rt", resolve(unconfined, "print"))
        assertEquals("unresolved", resolve(confined, "print"))

        assertEquals("enum Option@library/core/src/lib.rt", resolve(withoutStd, "Option"))
        assertEquals("unresolved", resolve(withoutStd, "Vec"))
        // only the public names of `core`'s prelude
        assertEquals("unresolved", resolve(withoutStd, "Hidden"))
    }

    // ---- kinds of names -------------------------------------------------------------------------------------------

    fun testNamedImplsExternBlocksConstantsAndPrimitives() {
        val lib = file(
            "src/lib.rt",
            """
            pub struct Point;
            pub mod orders {
                use crate::Point;
                pub impl Ord for Point as ByX { fn cmp(&self) -> u8 { 0 } }
                impl Ord for Point as Hidden {}
            }
            mod user {
                use crate::orders::ByX;
                pub use crate::orders::Hidden;
                fn f(a: u8, b: ByX) -> usize { ByX::cmp(); 0 }
            }
            unsafe extern "C" {
                fn write(fd: i32) -> isize;
                static ERRNO: i32;
            }
            pub const LIMIT: u8 = 1;
            pub struct u16;
            pub struct Unit;
            pub struct Pair(u8, u8);
            pub struct Record { a: u8 }
            fn g(x: u16) { write(1); ERRNO; LIMIT; Unit; Pair(1, 2); Record { a: 1 }; Record; }
            """,
        )
        assertEquals("impl ByX@src/lib.rt", resolve(lib, "ByX", 0))
        assertEquals("function cmp@src/lib.rt", resolve(lib, "ByX::cmp"))
        assertEquals("primitive u8", resolve(lib, "u8"))
        assertEquals("primitive usize", resolve(lib, "usize"))
        // an item hides a primitive type of its name
        assertEquals("struct u16@src/lib.rt", resolve(lib, "u16"))
        assertEquals("function write@src/lib.rt", resolve(lib, "write"))
        assertEquals("static ERRNO@src/lib.rt", resolve(lib, "ERRNO"))
        assertEquals("const LIMIT@src/lib.rt", resolve(lib, "LIMIT"))
        assertEquals("struct Unit@src/lib.rt", resolve(lib, "Unit"))
        assertEquals("struct Pair@src/lib.rt", resolve(lib, "Pair"))
        assertEquals("struct Record@src/lib.rt", resolve(lib, "Record", 0))
        // a struct with braces is no value
        assertEquals("unresolved", resolve(lib, "Record", 1))

        // the private import of a named impl is what the module takes in place of the default one; a `pub use` passes the name on
        val user = PsiTreeUtil.findChildrenOfType(lib, RattleModItem::class.java).first { it.name == "user" }
        assertEquals(listOf("ByX"), names.importedNamedImpls(user.itemList!!.items.last()).map { it.name })
    }

    fun testTheScopesOfABodyComeBeforeTheModule() {
        val lib = file(
            "src/lib.rt",
            """
            pub struct Outer;
            pub fn helper() {}
            mod shapes { pub struct Circle; }
            fn f<T, const N: usize>(value: T, items: [u8; N]) -> Array<N> {
                use shapes::Circle;
                struct Outer;
                fn helper() { let x: Outer = Outer; let y: T; }
                let value: Outer = Outer;
                let c: Circle = Circle;
                helper();
                value
            }
            """,
        )
        val structs = PsiTreeUtil.findChildrenOfType(lib, RattleStructItem::class.java).toList()
        fun targets(text: String, nth: Int) = (names.resolvePath(path(lib, text, nth)) as RattlePathResolution.Resolved).targets
        // the struct of the block, for the function inside it too
        assertEquals(listOf(structs[2]), targets("Outer", 0))
        assertEquals(listOf(structs[2]), targets("Outer", 2))
        // an item of a block does not see the generic parameters of the function around it
        assertEquals("unresolved", resolve(lib, "T", 1))
        assertEquals("type parameter T@src/lib.rt", resolve(lib, "T", 0))
        // a constant among type arguments is written as a type
        assertEquals("const parameter N@src/lib.rt", resolve(lib, "N", 1))
        assertEquals("struct Circle@src/lib.rt", resolve(lib, "Circle", 0))
        assertEquals("struct Circle@src/lib.rt", resolve(lib, "Circle", 1))
        assertEquals("function helper@src/lib.rt", resolve(lib, "helper"))
        assertEquals(PsiTreeUtil.findChildrenOfType(lib, RattleFnItem::class.java).first { it.name == "helper" && it.parent !is com.intellij.psi.PsiFile }, targets("helper", 0).single())
        assertEquals("variable value@src/lib.rt", resolve(lib, "value"))
    }

    fun testANameInAPatternIsAConstantOrABinding() {
        toolchain(
            core = """
            #[lang = "prelude"]
            pub mod prelude { pub use crate::option::Option::{self, None, Some}; }
            pub mod option { pub enum Option<T> { None, Some(T) } }
            """,
        )
        val lib = library(
            "app", "app",
            root = """
            pub const LIMIT: u8 = 1;
            pub struct Unit;
            pub struct Pair(u8);
            pub enum Kind { Plain, Other(u8) }
            mod user {
                use crate::{Kind::*, LIMIT, Unit, Pair};
                fn f(x: Option<u8>, k: crate::Kind, n: u8) {
                    match x { None => {}, other => {} }
                    match k { Plain => {}, Other => {} }
                    match n { LIMIT => {}, limit => {} }
                    let Unit = Unit;
                    let Pair = 1;
                    const LOCAL: u8 = 2;
                    match n { LOCAL => {}, _ => {} }
                }
            }
            """,
        )
        fun constant(name: String, nth: Int = 0) = names.constantNamedBy(binding(lib, name, nth))?.let(::describe)
        assertEquals("variant None@library/core/src/lib.rt", constant("None"))
        assertNull(constant("other"))
        assertEquals("variant Plain@app/src/lib.rt", constant("Plain"))
        // a variant with fields is no constant: the name is a new binding
        assertNull(constant("Other"))
        assertEquals("const LIMIT@app/src/lib.rt", constant("LIMIT"))
        assertNull(constant("limit"))
        assertEquals("struct Unit@app/src/lib.rt", constant("Unit"))
        assertNull(constant("Pair"))
        assertEquals("const LOCAL@app/src/lib.rt", constant("LOCAL"))
        // a parameter is always a binding
        assertNull(constant("x"))
    }

    fun testVisibilityOfDeclarations() {
        val lib = file(
            "src/lib.rt",
            """
            pub mod a {
                pub struct Open { pub shown: u8, hidden: u8 }
                struct Private;
                pub(crate) struct ForCrate;
                pub(super) fn for_parent() {}
                pub mod inner { pub(in crate::a) struct ForA; fn here() {} }
                impl Open { pub fn method(&self) {} fn secret(&self) {} }
                fn in_a() {}
            }
            fn at_root() {}
            """,
        )
        fun named(name: String) = PsiTreeUtil.findChildrenOfType(lib, com.anthropic.rattle.ide.rattle.psi.RattleNamedElement::class.java).first { it.name == name }
        val root = named("at_root")
        val inA = named("in_a")
        val inInner = named("here")
        assertTrue(names.isVisible(named("Open"), root))
        assertTrue(names.isVisible(named("shown"), root))
        assertFalse(names.isVisible(named("hidden"), root))
        assertTrue(names.isVisible(named("hidden"), inA))
        assertTrue(names.isVisible(named("hidden"), inInner))
        assertFalse(names.isVisible(named("Private"), root))
        assertTrue(names.isVisible(named("ForCrate"), root))
        assertTrue(names.isVisible(named("for_parent"), root))
        assertFalse(names.isVisible(named("ForA"), root))
        assertTrue(names.isVisible(named("ForA"), inA))
        assertTrue(names.isVisible(named("method"), root))
        assertFalse(names.isVisible(named("secret"), root))
    }

    fun testATraitOfAPreludeIsHiddenByTheSameNameOfAnEarlierOne() {
        toolchain(
            core = """
            #[lang = "prelude"]
            pub mod prelude { pub use crate::option::{Expect, Unwrap}; }
            pub mod option {
                pub trait Expect { fn expect(self); }
                pub trait Unwrap { fn unwrap(self); }
            }
            """,
            std = """
            pub mod prelude {
                pub mod unconfined { pub use crate::rt::Expect; }
            }
            pub mod rt { pub trait Expect { fn expect(self); } }
            """,
        )
        val app = binary("app", "app", deps = listOf("//library/std"), root = "#![dialect(Rust)]\nfn main() { let x = 1; }")
        val inScope = names.traitsInScope(binding(app, "x")).map(::describe)
        // `std::prelude::unconfined` comes first in the Rust dialect, so its `Expect` is the one in scope
        assertEquals(listOf("trait Expect@library/std/src/lib.rt", "trait Unwrap@library/core/src/lib.rt"), inScope)
    }

    fun testImplsAndLangItemsOfACrate() {
        toolchain(
            core = """
            #[lang = "sized"]
            pub trait Sized {}
            #[lang = "prelude"]
            pub mod prelude {}
            pub struct Unit;
            impl Sized for Unit {}
            mod inner { impl super::Unit { fn new() {} } }
            fn body() { impl Unit {} }
            pub trait Clone {}
            #[lang = "clone_for_copy"]
            impl<T: Sized> Clone for T {}
            """,
        )
        val app = library("app", "app", root = "pub struct Mine;\nimpl Mine {}")

        assertEquals(listOf("impl Sized for Unit", "impl Unit", "impl Clone for T"), names.implsOf(crate("core")).map { it.targetDisplayName })
        // an impl with no name is a lang item too
        assertEquals("impl Clone for T", (names.langItem("clone_for_copy", crate("app")) as RattleImplItem).targetDisplayName)
        assertEquals(listOf("impl Mine"), names.implsOf(crate("app")).map { it.targetDisplayName })
        assertEquals("trait Sized@library/core/src/lib.rt", describe(names.langItem("sized", crate("app"))!!))
        assertEquals("module prelude@library/core/src/lib.rt", describe(names.langItem("prelude", null)!!))
        assertNull(names.langItem("unknown", crate("app")))
        assertEquals("app", names.crateOf(app.firstChild)!!.name)
        assertEquals(listOf<RattleImplItem>(), names.implsOf(crate("alloc")).toList())
    }

    fun testAPathGivenAsTextIsResolvedFromThePlaceOfAnItem() {
        val lib = file(
            "src/lib.rt",
            """
            mod slices { pub struct VecSlice; pub trait Form {} }
            use slices::Form;
            #[slice_form(slices::VecSlice)]
            pub struct Vec<T> { item: T }
            impl Form for Vec<u8> {}
            """,
        )
        val vec = PsiTreeUtil.findChildrenOfType(lib, RattleStructItem::class.java).first { it.name == "Vec" }
        assertEquals("struct VecSlice@src/lib.rt", describe(names.resolvePathText("slices::VecSlice", vec)))
        assertEquals("struct VecSlice@src/lib.rt", describe(names.resolvePathText("crate::slices::VecSlice", vec)))
        assertEquals("trait Form@src/lib.rt", describe(names.resolvePathText("Form", vec)))
        assertEquals("type parameter T@src/lib.rt", describe(names.resolvePathText("T", vec)))
        assertEquals("primitive u8", describe(names.resolvePathText("u8", vec)))
        assertEquals("type-relative", describe(names.resolvePathText("Vec::Item", vec)))
        assertEquals("Self", describe(names.resolvePathText("Self", PsiTreeUtil.findChildOfType(lib, RattleImplItem::class.java)!!)))
        assertEquals("unresolved", describe(names.resolvePathText("slices::Missing", vec)))
        assertEquals("unresolved", describe(names.resolvePathText("Vec<u8>", vec)))
    }

    fun testNamesThatNeedThemselvesAreUnresolvedAndDisturbNoCachedValueAroundThem() {
        val lib = file(
            "src/lib.rt",
            """
            pub struct Real;
            fn f() {
                use first::Thing as second;
                use second::Thing as first;
                let a: first = Real;
                let b: Real = Real;
            }
            """,
        )
        // a caller that keeps a value of its own, as the inference of types does, asks for the names in the middle of it
        val kept = com.intellij.psi.util.CachedValuesManager.getCachedValue(lib) {
            val answers = listOf(resolve(lib, "first", 1), resolve(lib, "second", 0), resolve(lib, "Real", 1))
            com.intellij.psi.util.CachedValueProvider.Result.create(answers, com.intellij.psi.util.PsiModificationTracker.MODIFICATION_COUNT)
        }
        assertEquals(listOf("unresolved", "unresolved", "struct Real@src/lib.rt"), kept)
        assertEquals("unresolved", resolve(lib, "first", 0))
    }

    fun testCompletionOffersWhatTheScopesHold() {
        toolchain(core = "#[lang = \"prelude\"]\npub mod prelude { pub use crate::Marker; }\npub struct Marker;")
        library("shapes", "shapes", root = "pub struct Circle;\npub mod kinds { pub enum Kind { Round, Flat } pub fn make() {} fn hidden() {} }")
        library("unrelated", "unrelated", root = "pub struct Elsewhere;")
        val lib = library(
            "geometry", "geometry", deps = listOf("//shapes"),
            root = """
            use shapes::kinds::{self, Kind};
            pub fn own() {}
            fn f(parameter: u8) { first; kinds::second; Kind::third }
            """,
        )
        fun complete(marker: String): List<String> {
            myFixture.configureFromExistingVirtualFile(lib.virtualFile)
            val document = myFixture.editor.document
            val start = document.text.indexOf(marker)
            WriteCommandAction.runWriteCommandAction(project) { document.deleteString(start, start + marker.length) }
            PsiDocumentManager.getInstance(project).commitDocument(document)
            myFixture.editor.caretModel.moveToOffset(start)
            myFixture.completeBasic()
            val found = myFixture.lookupElementStrings ?: emptyList()
            WriteCommandAction.runWriteCommandAction(project) { document.insertString(start, marker) }
            PsiDocumentManager.getInstance(project).commitDocument(document)
            com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().saveDocument(document)
            return found
        }
        val plain = complete("first")
        assertTrue("$plain", plain.containsAll(listOf("parameter", "own", "f", "kinds", "Kind", "Marker", "shapes", "core")))
        // a crate that this one does not depend on, and an item that is not imported
        assertFalse("$plain", "unrelated" in plain || "Circle" in plain || "Elsewhere" in plain)
        // after `::`, the members that the place can see
        assertEquals(listOf("Kind", "make"), complete("second").sorted())
        assertEquals(listOf("Flat", "Round"), complete("third").sorted())
    }

    // ---- files that no crate reaches, and the Rust dialect --------------------------------------------------------

    fun testAFileThatNoModReachesIsAModuleOfItsOwn() {
        toolchain(core = "#[lang = \"prelude\"]\npub mod prelude { pub use crate::Marker; }\npub struct Marker;")
        library("shapes", "shapes", root = "pub struct Circle;")
        library("geometry", "geometry", deps = listOf("//shapes"), root = "pub struct Top;\nmod reached;")
        file("geometry/src/reached.rt", "pub struct Reached;")
        val stray = file(
            "geometry/src/stray.rt",
            """
            mod helper { pub struct Helper; }
            use shapes::Circle;
            struct Own;
            fn f(a: Own, b: Circle, c: Marker, d: crate::Top, e: helper::Helper, g: crate::reached::Reached, h: Reached) {}
            """,
        )
        assertEquals("struct Own@geometry/src/stray.rt", resolve(stray, "Own"))
        assertEquals("struct Circle@shapes/src/lib.rt", resolve(stray, "Circle"))
        assertEquals("struct Marker@library/core/src/lib.rt", resolve(stray, "Marker"))
        // `crate` is the root of the crate that has the file among its sources
        assertEquals("struct Top@geometry/src/lib.rt", resolve(stray, "crate::Top"))
        assertEquals("struct Helper@geometry/src/stray.rt", resolve(stray, "helper::Helper"))
        assertEquals("struct Reached@geometry/src/reached.rt", resolve(stray, "crate::reached::Reached"))
        assertEquals("unresolved", resolve(stray, "Reached"))
        assertEquals("geometry", names.crateOf(stray.firstChild)!!.name)
    }

    fun testAModuleInARustFileIsThereButItsItemsAreNotKnown() {
        val lib = file("src/lib.rt", "mod old;\nmod new;\nfn f(a: old::Thing, b: new::Thing) {}")
        file("src/old.rs", "pub struct Thing;")
        file("src/new.rt", "pub struct Thing;")
        assertEquals("module old@src/lib.rt", resolve(lib, "old"))
        assertEquals("unresolved", resolve(lib, "old::Thing"))
        assertEquals("struct Thing@src/new.rt", resolve(lib, "new::Thing"))
    }

    // ---- invalidation ---------------------------------------------------------------------------------------------

    fun testANewFileRebuildsOnlyTheDefMapsThatItChanges() {
        toolchain(core = "#[lang = \"prelude\"]\npub mod prelude {}\npub struct Core;")
        library("base", "base", root = "pub struct Id;")
        library("extra", "extra", root = "pub struct More;")
        val lib = library("app", "app", deps = listOf("//base"), root = "mod later;\nfn f(a: base::Id, b: later::Thing, c: extra::More) {}")
        assertEquals("unresolved", resolve(lib, "later::Thing"))
        assertEquals("unresolved", resolve(lib, "extra::More"))
        val coreMap = defMap("core")
        val baseMap = defMap("base")
        val appMap = defMap("app")
        defMap("extra")
        val built = defMaps.buildCount.get()

        // a file that no `mod` names: the crates are read again, and every def map is found to be as it was
        file("base/src/unused.rt", "pub struct Unused;")
        assertSame(coreMap, defMap("core"))
        assertSame(baseMap, defMap("base"))
        assertSame(appMap, defMap("app"))
        assertEquals(built, defMaps.buildCount.get())

        // the file of a module that had none: the def map of that crate alone
        file("app/src/later.rt", "pub struct Thing;")
        assertNotSame(appMap, defMap("app"))
        assertSame(coreMap, defMap("core"))
        assertSame(baseMap, defMap("base"))
        assertEquals(built + 1, defMaps.buildCount.get())
        assertEquals("struct Thing@app/src/later.rt", resolve(lib, "later::Thing"))
        assertEquals("unresolved", resolve(lib, "extra::More"))

        // a dependency that the BUILD file gets: a name that the def map asked for, and that meant no crate, means one now
        val build = psiManager.findFile(myFixture.findFileInTempDir("app/BUILD.bazel"))!!
        val document = PsiDocumentManager.getInstance(project).getDocument(build)!!
        WriteCommandAction.runWriteCommandAction(project) {
            document.setText(document.text.replace("\"//base\"", "\"//base\", \"//extra\""))
            PsiDocumentManager.getInstance(project).commitDocument(document)
            com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().saveDocument(document)
        }
        assertEquals("struct More@extra/src/lib.rt", resolve(lib, "extra::More"))
        assertSame(coreMap, defMap("core"))
        assertSame(baseMap, defMap("base"))
        assertEquals(built + 2, defMaps.buildCount.get())
    }

    fun testAnEditOfABodyRebuildsNothingAndAnEditOfAnItemOnlyWhatDependsOnIt() {
        toolchain(core = "#[lang = \"prelude\"]\npub mod prelude {}\npub struct Core;")
        library("base", "base", root = "pub struct Id;\npub fn make() -> Id { Id }")
        val lib = library("app", "app", deps = listOf("//base"), root = "use base::Id;\nfn f(a: Id) -> u8 { 1 }")
        library("other", "other", root = "pub struct Other;")
        val trees = RattleItemTrees.getInstance(project)

        assertEquals("struct Id@base/src/lib.rt", resolve(lib, "Id"))
        defMap("other")
        val built = defMaps.buildCount.get()
        val structure = names.structureTracker.modificationCount
        val appMap = defMap("app")
        val baseMap = defMap("base")
        val coreMap = defMap("core")

        fun edit(file: com.intellij.psi.PsiFile, old: String, new: String) {
            val document = PsiDocumentManager.getInstance(project).getDocument(file)!!
            WriteCommandAction.runWriteCommandAction(project) {
                val start = document.text.indexOf(old)
                document.replaceString(start, start + old.length, new)
                PsiDocumentManager.getInstance(project).commitDocument(document)
            }
        }

        // inside a body: the structure is the same, and so is every def map
        edit(lib, "{ 1 }", "{ let x = 2; x }")
        assertEquals(structure, names.structureTracker.modificationCount)
        assertSame(appMap, defMap("app"))
        assertEquals(built, defMaps.buildCount.get())
        assertEquals("struct Id@base/src/lib.rt", resolve(lib, "Id"))

        // a signature: the structure changes, the names do not, so no def map is built again
        edit(lib, "fn f(a: Id)", "fn f(a: Id, b: Id)")
        assertTrue(names.structureTracker.modificationCount > structure)
        assertSame(appMap, defMap("app"))
        assertEquals(built, defMaps.buildCount.get())

        // an item of `base`: its def map and that of `app`, which depends on it, and no other
        val baseFile = psiManager.findFile(crate("base").rootFile!!)!!
        edit(baseFile, "pub struct Id;", "pub struct Id;\npub struct Added;")
        assertNotSame(baseMap, defMap("base"))
        assertNotSame(appMap, defMap("app"))
        assertSame(coreMap, defMap("core"))
        defMap("other")
        assertEquals(built + 2, defMaps.buildCount.get())
        assertTrue(trees.readCount > 0)

        // a new file is a new module
        val before = defMap("app")
        file("app/src/added.rt", "pub struct InAdded;")
        edit(lib, "use base::Id;", "use base::Id;\nmod added;\nfn g(a: added::InAdded) {}")
        assertNotSame(before, defMap("app"))
        assertEquals("struct InAdded@app/src/added.rt", resolve(psiManager.findFile(crate("app").rootFile!!)!!, "added::InAdded"))
    }
}
