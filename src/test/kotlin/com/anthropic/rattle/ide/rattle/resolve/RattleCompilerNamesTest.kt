package com.anthropic.rattle.ide.rattle.resolve

import com.anthropic.rattle.ide.rattle.psi.RattleImplItem
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile

/**
 * Cases of the compiler's own tests of names, as fixtures. They come from `rattle/compiler/resolve/tests/src`
 * (`errors.rt`, `bodies.rt`, `headers.rt`, `interfaces.rt`, `forms.rt`, `edits.rt`, `collisions.rt`,
 * `saved_paths.rt`), from `rattle/tests/language` (`global_paths`, `items`, `local_items`, `lexical`, `forms`,
 * `named_impls`, `patterns`, `macros`, `errors/macros.rt`) and from `rattle/tests/errors` (`modules`, `bindings`,
 * `dialect`, `patterns.rt`). Each case names its source, by a path from `rattle/`. A case that says "rule" comes
 * from a comment of the compiler's source that no test of it shows alone.
 *
 * A fixture keeps the names and the shape of its source, and leaves out what is not about names. Where two items
 * of one name would lie in one file, a module of the source has a file of its own here, so that the answers differ.
 *
 * What the compiler reports is written here as the plugin answers it:
 * - `UnknownName` ("nothing named .. is in scope") is `unresolved`;
 * - `Private` is the item: privacy does not stop a path or a named import, and only a glob leaves out the names
 *   that its module cannot see;
 * - `AmbiguousName` of two globs and `DuplicateName` of two items are both targets;
 * - `ExpectedValue` is `unresolved`: the name is no value;
 * - a member of a type, which the compiler finds with the types, is `type-relative`.
 *
 * No macro of a fixture has a `$`, since no case needs what a macro writes: only which `macro_rules!` a call means.
 */
class RattleCompilerNamesTest : RattleNamesTestCase() {
    /** What a lone name of a pattern stands for: the constant, or `binding` for a new name. */
    private fun constant(file: PsiFile, name: String, nth: Int = 0): String =
        names.constantNamedBy(binding(file, name, nth))?.let { describe(it) } ?: "binding"

    /** The traits whose methods can be called at [place]. */
    private fun traits(place: PsiElement): List<String> = names.traitsInScope(place).map { describe(it) }

    /** The named impls that the module of [place] takes in place of the default ones. */
    private fun namedImpls(place: PsiElement): List<String> = names.importedNamedImpls(place).map { describe(it) }

    /** The impls that the path names, each as `impl Trait for Type`: several impls may share a name. */
    private fun impls(file: PsiFile, text: String, nth: Int = 0): List<String> {
        val resolution = names.resolvePath(path(file, text, nth))
        val targets = (resolution as? RattlePathResolution.Resolved)?.targets ?: return listOf(describe(resolution))
        return targets.map { (it as? RattleImplItem)?.targetDisplayName ?: describe(it) }
    }

    /** The line, from 1, where [text] stands in [file] for the time number [nth]. */
    private fun lineOf(file: PsiFile, text: String, nth: Int = 0): Int {
        var offset = -1
        repeat(nth + 1) { offset = file.text.indexOf(text, offset + 1) }
        check(offset >= 0) { "no `$text` number $nth in ${file.name}" }
        return StringUtil.offsetToLineNumber(file.text, offset) + 1
    }

    /** As [resolve], with the line of each target after a colon: two items of one name in one file differ only by it. */
    private fun resolveAtLine(file: PsiFile, text: String, nth: Int = 0): String {
        val resolution = names.resolvePath(path(file, text, nth))
        val targets = (resolution as? RattlePathResolution.Resolved)?.targets ?: return describe(resolution)
        return targets.joinToString(" | ") { "${describe(it)}:${StringUtil.offsetToLineNumber(it.containingFile.text, it.textOffset) + 1}" }
    }

    // ---- compiler/resolve/tests/src/errors.rt ---------------------------------------------------------------------

    /** `compiler/resolve/tests/src/errors.rt`, `names`: `fn f(x: S) {}` is `UnknownName`. */
    fun testANameThatNothingDeclaresIsUnresolved() {
        val lib = file("src/lib.rt", "fn f(x: S) {}")
        assertEquals("unresolved", resolve(lib, "S"))
    }

    /** `compiler/resolve/tests/src/errors.rt`, `names`: `struct S; enum S {}` is `DuplicateName`. */
    fun testTwoItemsOfOneNameAreBothTheAnswer() {
        val lib = file(
            "src/lib.rt",
            """
            struct S;
            enum S {}
            type T = S;
            """,
        )
        assertEquals("struct S@src/lib.rt | enum S@src/lib.rt", resolve(lib, "S"))
    }

    /**
     * `compiler/resolve/tests/src/errors.rt`, `names`: `mod m { struct S; } use m::S;` and
     * `mod m { pub(crate) struct S; } pub use m::S;` are `Private`.
     */
    fun testAPathToAPrivateItemStillNamesIt() {
        val lib = file(
            "src/lib.rt",
            """
            mod m { struct S; }
            use m::S;
            mod n { pub(crate) struct P; }
            pub use n::P;
            fn f(s: S, p: P) {}
            """,
        )
        assertEquals("struct S@src/lib.rt", resolve(lib, "m::S"))
        assertEquals("struct S@src/lib.rt", resolve(lib, "S"))
        assertEquals("struct P@src/lib.rt", resolve(lib, "n::P"))
        assertEquals("struct P@src/lib.rt", resolve(lib, "P"))
    }

    /**
     * `compiler/resolve/tests/src/errors.rt`, `names`: `mod m { pub(crate) struct S; } pub use m::S;` is `Private`,
     * since the name that an import gives is "no more than that of the one that it imports"
     * (`compiler/resolve/src/names/imports.rt`, `accept`). So a glob of another crate does not get it.
     */
    fun testAReexportIsSeenNoFurtherThanItsItem() {
        toolchain()
        library(
            "a", "a",
            root = """
            mod m {
                pub(crate) struct S;
                pub struct Open;
            }
            pub use m::S;
            pub use m::Open;
            """,
        )
        val b = library(
            "b", "b", deps = listOf("//a"),
            root = """
            use a::*;
            fn f(s: S, open: Open) {}
            """,
        )
        assertEquals("unresolved", resolve(b, "S"))
        assertEquals("struct Open@a/src/lib.rt", resolve(b, "Open"))
    }

    /** `compiler/resolve/tests/src/errors.rt`, `names`: `use a as b; use b as a;` is `UnknownName`. */
    fun testImportsThatNameEachOtherNameNothing() {
        val lib = file(
            "src/lib.rt",
            """
            use a as b;
            use b as a;
            """,
        )
        assertEquals("unresolved", resolve(lib, "a"))
        assertEquals("unresolved", resolve(lib, "b"))
    }

    /**
     * `compiler/resolve/tests/src/errors.rt`, `names`:
     * `mod a { pub struct S; } mod b { pub struct S; } use a::*; use b::*; type T = S;` is `AmbiguousName`.
     */
    fun testTwoGlobsThatBringDifferentItemsGiveBoth() {
        file("src/a.rt", "pub struct S;")
        file("src/b.rt", "pub struct S;")
        val lib = file(
            "src/lib.rt",
            """
            mod a;
            mod b;
            use a::*;
            use b::*;
            type T = S;
            """,
        )
        assertEquals("struct S@src/a.rt | struct S@src/b.rt", resolve(lib, "S"))
    }

    /** Rule: `compiler/resolve/src/names/globs.rt`, `joined`: two globs that bring one item under a name agree. */
    fun testTwoGlobsThatBringTheSameItemGiveItOnce() {
        val lib = file(
            "src/lib.rt",
            """
            mod a { pub struct S; }
            mod b { pub use super::a::S; }
            use a::*;
            use b::*;
            type T = S;
            """,
        )
        assertEquals("struct S@src/lib.rt", resolve(lib, "S"))
    }

    /**
     * `compiler/resolve/tests/src/errors.rt`, `cycles`: `mod m { pub mod n { pub fn m() {} } } use m::n; use n::m;`
     * is accepted. The import gives `m` a second meaning, as a value.
     */
    fun testAnImportedFunctionAndAModuleShareAName() {
        val lib = file(
            "src/lib.rt",
            """
            mod m { pub mod n { pub fn m() {} } }
            use m::n;
            use n::m;
            fn f() {
                m();
                m::n::m();
            }
            """,
        )
        assertEquals("module m@src/lib.rt", resolve(lib, "m"))
        assertEquals("module n@src/lib.rt", resolve(lib, "m::n"))
        assertEquals("function m@src/lib.rt", resolve(lib, "n::m"))
        assertEquals("function m@src/lib.rt", resolve(lib, "m", 1))
        assertEquals("function m@src/lib.rt", resolve(lib, "m::n::m"))
    }

    /**
     * `compiler/resolve/tests/src/errors.rt`, `imports`:
     * `struct S; enum E { A } trait T {} use {E::A as Eq, S as Hash, T as Clone};` is accepted, over a `core` whose
     * prelude has `Clone`.
     */
    fun testABracedGroupOfAliases() {
        toolchain(
            core = """
            #[lang = "prelude"]
            pub mod prelude { pub use crate::Clone; }
            pub trait Clone {}
            """,
        )
        val lib = library(
            "app", "app",
            root = """
            struct S;
            enum E { A }
            trait T {}
            use {E::A as Eq, S as Hash, T as Clone};
            fn f<X: Clone>(x: Hash) -> E { Eq }
            mod inner { fn g<X: Clone>() {} }
            """,
        )
        assertEquals("variant A@app/src/lib.rt", resolve(lib, "E::A"))
        assertEquals("variant A@app/src/lib.rt", resolve(lib, "Eq"))
        assertEquals("struct S@app/src/lib.rt", resolve(lib, "Hash"))
        // a name of the module comes before the prelude's, and only in that module
        assertEquals("trait T@app/src/lib.rt", resolve(lib, "Clone"))
        assertEquals("trait Clone@library/core/src/lib.rt", resolve(lib, "Clone", 1))
    }

    /**
     * `compiler/resolve/tests/src/errors.rt`, `imports`: `trait T {} use T::*;` is `ExpectedModule` ("expected a
     * module or an enum"). So the glob brings no member of the trait.
     */
    fun testAGlobOfATraitBringsNothing() {
        val lib = file(
            "src/lib.rt",
            """
            trait T { fn m(); }
            use T::*;
            fn f() {
                m();
            }
            """,
        )
        assertEquals("trait T@src/lib.rt", resolve(lib, "T"))
        assertEquals("unresolved", resolve(lib, "m"))
    }

    /**
     * `compiler/resolve/tests/src/errors.rt`, `imports`:
     * `mod m { pub enum E { A } pub trait T {} } use m::{E::{self, *}, T::{self}};` is accepted.
     */
    fun testAGroupWithSelfAndAGlobInside() {
        val lib = file(
            "src/lib.rt",
            """
            mod m { pub enum E { A } pub trait T {} }
            use m::{E::{self, *}, T::{self}};
            fn f<X: T>(e: E) -> E { A }
            """,
        )
        assertEquals("enum E@src/lib.rt", resolve(lib, "self"))
        assertEquals("trait T@src/lib.rt", resolve(lib, "self", 1))
        assertEquals("enum E@src/lib.rt", resolve(lib, "E", 1))
        assertEquals("trait T@src/lib.rt", resolve(lib, "T", 1))
        assertEquals("variant A@src/lib.rt", resolve(lib, "A"))
    }

    /**
     * `compiler/resolve/tests/src/errors.rt`, `a_variant_is_as_visible_as_its_enum`:
     * `mod m { enum E { A } pub use self::E::*; } use m::A;` is `Private`.
     */
    fun testAVariantIsAsVisibleAsItsEnum() {
        val lib = file(
            "src/lib.rt",
            """
            mod m { enum E { A } pub use self::E::*; }
            use m::A;
            """,
        )
        assertEquals("variant A@src/lib.rt", resolve(lib, "m::A"))
        assertEquals("enum E@src/lib.rt", resolve(lib, "self::E"))
    }

    /**
     * The same case of `errors.rt`, `a_variant_is_as_visible_as_its_enum`, for a glob: the `pub use` of `m` makes
     * `A` no more visible than the private enum, so a module beside `m` gets nothing from `m::*`.
     */
    fun testAGlobLeavesOutTheVariantsOfAnEnumThatItCannotSee() {
        val lib = file(
            "src/lib.rt",
            """
            mod m { enum E { A } pub use self::E::*; }
            mod other {
                use super::m::*;
                fn f() {
                    let _ = A;
                }
            }
            """,
        )
        assertEquals("unresolved", resolve(lib, "A"))
    }

    /**
     * `compiler/resolve/tests/src/errors.rt`, `only_a_function_has_the_path_of_main`:
     * `struct main {} const main: u8 = 3;` has no error: a struct with braces is no value.
     */
    fun testAStructWithBracesAndAConstantShareAName() {
        val lib = file(
            "src/lib.rt",
            """
            struct main {}
            const main: u8 = 3;
            fn f(x: main) -> u8 { main }
            """,
        )
        assertEquals("struct main@src/lib.rt", resolve(lib, "main"))
        assertEquals("const main@src/lib.rt", resolve(lib, "main", 1))
    }

    /** `compiler/resolve/tests/src/errors.rt`, `cyclic_constants`: `const A: u8 = B + B; const B: u8 = C; const C: u8 = 1;` is accepted. */
    fun testItemsAreSeenBeforeTheyAreWritten() {
        val lib = file(
            "src/lib.rt",
            """
            const A: u8 = B + B;
            const B: u8 = C;
            const C: u8 = 1;
            """,
        )
        assertEquals("const B@src/lib.rt", resolve(lib, "B"))
        assertEquals("const C@src/lib.rt", resolve(lib, "C"))
    }

    /**
     * `compiler/resolve/tests/src/errors.rt`, `cyclic_constants`: `struct S; impl S { const K: u8 = Self::K; }`, and
     * `compiler/resolve/tests/src/headers.rt`, `an_impls_bound_names_self`: `impl<X> S<X> where Self: T {}`.
     */
    fun testSelfInAnImpl() {
        val lib = file(
            "src/lib.rt",
            """
            trait T {}
            struct S<X>(X);
            impl<X> S<X> where Self: T {
                const K: u8 = Self::K;
            }
            """,
        )
        assertEquals("Self", resolve(lib, "Self"))
        assertEquals("type-relative", resolve(lib, "Self::K"))
        assertEquals("struct S@src/lib.rt", resolve(lib, "S<X>"))
        assertEquals("type parameter X@src/lib.rt", resolve(lib, "X", 1))
        assertEquals("trait T@src/lib.rt", resolve(lib, "T"))
    }

    // ---- tests/errors/modules, tests/errors/bindings, collisions.rt -----------------------------------------------

    /** `tests/errors/modules/names.rt`: "nothing named `absent` is in scope", "the name `twice` is already taken". */
    fun testANameThatACrateDoesNotHave() {
        toolchain()
        val lib = library(
            "app", "app",
            root = """
            use core::absent;

            fn twice() {}
            fn twice() {}

            fn caller() {
                twice();
            }
            """,
        )
        assertEquals("unresolved", resolve(lib, "core::absent"))
        assertEquals("file library/core/src/lib.rt", resolve(lib, "core"))
        assertEquals("function twice@app/src/lib.rt | function twice@app/src/lib.rt", resolve(lib, "twice"))
    }

    /** `tests/errors/bindings/unimported.rt`: "nothing named `Circle` is in scope", and the same for `Hidden`. */
    fun testAnItemOfAModuleIsNotInScopeWithoutAnImport() {
        val lib = file(
            "src/lib.rt",
            """
            mod shapes {
                pub struct Circle;

                struct Hidden;
            }

            fn names() {
                let _ = Circle;
                let _ = Hidden;
            }
            """,
        )
        assertEquals("unresolved", resolve(lib, "Circle"))
        assertEquals("unresolved", resolve(lib, "Hidden"))
    }

    /**
     * `tests/errors/modules/visible_outside.rt`: "`pub(in path)` hides an item from what is outside that module";
     * `outer::inner::within()` at the root is "`within` is private". The two modules with globs show what a glob
     * brings of it (`compiler/resolve/src/names/globs.rt`: "A glob brings each name that its module can see").
     */
    fun testAnItemThatIsSeenInAModuleAroundIt() {
        val lib = file(
            "src/lib.rt",
            """
            mod outer {
                pub mod inner {
                    pub(in crate::outer) fn within() {}
                }

                mod beside {
                    use super::inner::*;

                    fn inside() {
                        within();
                    }
                }
            }

            mod other {
                use crate::outer::inner::*;

                fn beyond() {
                    within();
                }
            }

            fn outside() {
                outer::inner::within();
            }
            """,
        )
        assertEquals("function within@src/lib.rt", resolve(lib, "outer::inner::within"))
        assertEquals("module outer@src/lib.rt", resolve(lib, "crate::outer"))
        assertEquals("function within@src/lib.rt", resolve(lib, "within"))
        assertEquals("unresolved", resolve(lib, "within", 1))

        val within = (names.resolvePath(path(lib, "outer::inner::within")) as RattlePathResolution.Resolved).single!!
        assertTrue(names.isVisible(within, path(lib, "within")))
        assertFalse(names.isVisible(within, path(lib, "within", 1)))
        assertFalse(names.isVisible(within, path(lib, "outer::inner::within")))
    }

    /**
     * `compiler/resolve/tests/src/collisions.rt`, `a_dependency_keeps_its_ids`: `use z2ccyqyTS3MsZ::f;` is
     * `UnknownName` beside the library of that file, whose root shows the `S` of a private module.
     */
    fun testACrateThatTheBuildDoesNotGive() {
        toolchain()
        library(
            "base", "base",
            root = """
            pub mod a {}
            pub fn f() {}
            mod private { pub struct S; }
            pub use private::S;
            """,
        )
        val app = library(
            "app", "app", deps = listOf("//base"),
            root = """
            use absent::f;
            use base::{S, f as g};
            """,
        )
        assertEquals("unresolved", resolve(app, "absent::f"))
        assertEquals("unresolved", resolve(app, "absent"))
        assertEquals("struct S@base/src/lib.rt", resolve(app, "S"))
        assertEquals("function f@base/src/lib.rt", resolve(app, "f"))
    }

    // ---- headers.rt, forms.rt, saved_paths.rt ---------------------------------------------------------------------

    /**
     * `compiler/resolve/tests/src/headers.rt`, `imports_may_go_through_each_other`: the type of `f` is
     * `fn<Unit, Array<S, Number(3)>, S>`.
     */
    fun testImportsMayGoThroughEachOther() {
        val lib = file(
            "src/lib.rt",
            """
            use b::T;
            mod b { pub use super::a::{self, S as T}; }
            pub mod a { pub struct S; }
            const N: usize = 3;
            fn f(x: [T; N], y: b::a::S) {}
            """,
        )
        assertEquals("struct S@src/lib.rt", resolve(lib, "b::T"))
        assertEquals("struct S@src/lib.rt", resolve(lib, "T"))
        assertEquals("const N@src/lib.rt", resolve(lib, "N"))
        assertEquals("module a@src/lib.rt", resolve(lib, "self"))
        assertEquals("module a@src/lib.rt", resolve(lib, "b::a"))
        assertEquals("struct S@src/lib.rt", resolve(lib, "b::a::S"))
    }

    /**
     * `compiler/resolve/tests/src/forms.rt`, `a_parameter_hides_a_name_with_no_size`:
     * `use std::*; fn f<str, Path>(x: Rc<str, Path>, y: &Path) {}` has the type `fn<Unit, Rc<str, Path>, Shared<'0, Path>>`
     * of its parameters. The function `g` is `the_first_argument_picks_a_form` of that file, where the names are `std`'s.
     */
    fun testATypeParameterHidesAPrimitiveAndWhatAGlobBrings() {
        toolchain(
            std = """
            pub struct Rc<T, A = u8>(T, A);
            pub enum Path {}
            """,
        )
        val lib = library(
            "app", "app", deps = listOf("//library/std"),
            root = """
            use std::*;
            fn f<str, Path>(x: Rc<str, Path>, y: &Path) {}
            fn g(x: Rc<str>, y: &Path) {}
            """,
        )
        assertEquals("struct Rc@library/std/src/lib.rt", resolve(lib, "Rc<str, Path>"))
        assertEquals("type parameter str@app/src/lib.rt", resolve(lib, "str"))
        assertEquals("type parameter Path@app/src/lib.rt", resolve(lib, "Path"))
        assertEquals("type parameter Path@app/src/lib.rt", resolve(lib, "Path", 1))
        assertEquals("primitive str", resolve(lib, "str", 1))
        assertEquals("enum Path@library/std/src/lib.rt", resolve(lib, "Path", 2))
    }

    /**
     * `compiler/resolve/tests/src/saved_paths.rt`, `a_name_is_found_at_the_deepest_path` and
     * `only_columns_copy_the_paths_above_a_hidden_module`: `Egg` by its own path through modules of one name, and
     * by the `pub use` of the root.
     */
    fun testANameAtADeepPathAndItsReexport() {
        toolchain()
        library(
            "nest", "nest",
            root = """
            pub use crate::ledge::n::n::Egg;
            pub mod ledge { pub mod n { pub mod n { pub struct Egg; } } }
            """,
        )
        val user = library("user", "user", deps = listOf("//nest"), root = "pub fn hatch(egg: &nest::Egg, same: &nest::ledge::n::n::Egg) {}")
        assertEquals("struct Egg@nest/src/lib.rt", resolve(user, "nest::Egg"))
        assertEquals("struct Egg@nest/src/lib.rt", resolve(user, "nest::ledge::n::n::Egg"))
        assertEquals("module n@nest/src/lib.rt", resolve(user, "nest::ledge::n::n"))
    }

    // ---- bodies.rt ------------------------------------------------------------------------------------------------

    /**
     * `compiler/resolve/tests/src/bodies.rt`: the paths of `constructors`, `an_inherent_member_comes_before_a_traits`
     * and `a_trait_has_to_be_in_scope_or_a_bound`, in the body of `f` over the items of that file.
     */
    fun testPathsInABody() {
        file(
            "src/other.rt",
            """
            pub trait Far { fn n(); }
            pub trait Sub: Far {}
            impl<T> Far for super::S<T> { fn n() {} }
            pub struct P;
            impl P { fn private() {} }
            """,
        )
        val lib = file(
            "src/lib.rt",
            """
            fn f<T: other::Sub>() {
                let _ = E::B;
                let _ = E::A::<u8>;
                let _ = Alias::B;
                let _ = S {};
                let _ = f {};
                let _ = f;
                let _ = S::<u16>::m;
                let _ = S::<bool>::m;
                let _ = other::P::private;
                let _ = S::n;
                let _ = u8::n;
                let _ = T::n;
                let _ = <S<u8> as other::Far>::n;
                let _ = bool::n;
                let _ = missing::n;
                let _ = Unit;
                let _ = E;
            }
            struct f {}

            enum E<T> { A, B(T) }
            type Alias = E<u8>;
            type Unit = other::P;
            struct S<T> { x: T }
            impl S<u8> { fn m() {} }
            impl S<u16> { fn m() {} }

            trait Near { fn m(); fn n(); }
            impl<T> Near for S<T> { fn m() {} fn n() {} }
            impl Near for u8 { fn m() {} fn n() {} }
            mod other;
            """,
        )
        // `constructors`
        assertEquals("variant B@src/lib.rt", resolve(lib, "E::B"))
        assertEquals("variant A@src/lib.rt", resolve(lib, "E::A::<u8>"))
        assertEquals("enum E@src/lib.rt", resolve(lib, "E"))
        // the compiler names the variant through the alias ("variant 1"); here that is for the types to tell
        assertEquals("type-relative", resolve(lib, "Alias::B"))
        assertEquals("struct S@src/lib.rt", resolve(lib, "S"))
        // a struct with braces and a function share the name `f`
        assertEquals("struct f@src/lib.rt", resolve(lib, "f"))
        assertEquals("function f@src/lib.rt", resolve(lib, "f", 1))
        // `ExpectedValue`: an alias of a unit struct and an enum are no values
        assertEquals("unresolved", resolve(lib, "Unit"))
        assertEquals("unresolved", resolve(lib, "E", 2))

        // `an_inherent_member_comes_before_a_traits`; the last one is `Private` for the compiler
        assertEquals("type-relative", resolve(lib, "S::<u16>::m"))
        assertEquals("type-relative", resolve(lib, "S::<bool>::m"))
        assertEquals("type-relative", resolve(lib, "other::P::private"))
        assertEquals("struct P@src/other.rt", resolve(lib, "other::P"))

        // `a_trait_has_to_be_in_scope_or_a_bound`
        assertEquals("type-relative", resolve(lib, "S::n"))
        assertEquals("type-relative", resolve(lib, "u8::n"))
        assertEquals("type-relative", resolve(lib, "T::n"))
        assertEquals("type parameter T@src/lib.rt", resolve(lib, "T"))
        assertEquals("function n@src/other.rt", resolve(lib, "<S<u8> as other::Far>::n"))
        assertEquals("trait Far@src/other.rt", resolve(lib, "other::Far"))
        assertEquals("trait Sub@src/other.rt", resolve(lib, "other::Sub"))
        // `UnknownMember`: only the types tell that `bool` has no `n`
        assertEquals("type-relative", resolve(lib, "bool::n"))
        assertEquals("unresolved", resolve(lib, "missing::n"))
    }

    /**
     * `compiler/resolve/tests/src/bodies.rt`, `one_of_many_globs_brings_a_trait`: `u8::m` is found in `m7`, and no
     * longer when `m7` has a `struct T` of its own, which hides the trait that the glob brings.
     */
    fun testOneOfManyGlobsBringsATrait() {
        val lib = file(
            "src/lib.rt",
            """
            mod t { pub trait T { fn m() {} } impl T for u8 {} }
            pub use t::*;
            mod m7 {
                use super::*;
                fn f7() {
                    let _ = u8::m;
                }
            }
            mod hidden {
                use super::*;
                struct T;
                fn f7() {
                    let _ = u8::m;
                }
            }
            """,
        )
        assertEquals("type-relative", resolve(lib, "u8::m"))
        assertEquals(listOf("trait T@src/lib.rt"), traits(path(lib, "u8::m")))
        assertEquals(emptyList<String>(), traits(path(lib, "u8::m", 1)))
    }

    // ---- interfaces.rt --------------------------------------------------------------------------------------------

    /**
     * `compiler/resolve/tests/src/interfaces.rt`, `serves_as_its_interface`: the crate `b` is accepted over the
     * library `a`. The parameter `x: a::X` is added: the root of `a` shows `X` of a private module.
     */
    fun testAGlobOfAGlobOfAnotherCrate() {
        toolchain()
        val a = library(
            "a", "a",
            root = """
            pub mod m {
                pub mod inner {
                    pub struct S;
                    impl S { pub fn f(&self) {} }
                }
                pub use inner::*;
            }
            pub trait T { fn g(&self) {} }
            impl T for m::S {}
            pub mod p { pub use crate::T as _; }
            mod hidden { pub mod deep { pub struct X; } }
            pub use hidden::deep::X;
            """,
        )
        val b = library(
            "b", "b", deps = listOf("//a"),
            root = """
            use a::p::*;
            use a::m::*;
            impl a::T for U {}
            pub struct U;
            pub fn h(s: S, x: a::X) {}
            """,
        )
        assertEquals("struct S@a/src/lib.rt", resolve(a, "m::S"))
        assertEquals("struct S@a/src/lib.rt", resolve(b, "S"))
        assertEquals("trait T@a/src/lib.rt", resolve(b, "a::T"))
        assertEquals("struct X@a/src/lib.rt", resolve(b, "a::X"))
        // `use .. as _` gives the trait no name, and a glob still brings it
        assertEquals(listOf("trait T@a/src/lib.rt"), traits(path(b, "S")))
    }

    /** `compiler/resolve/tests/src/interfaces.rt`, `a_forged_item_reads_as_another_of_its_sort`: `use a::{f, g};` is accepted. */
    fun testAGroupImportFromAnotherCrate() {
        toolchain()
        library("a", "a", root = "pub fn f() {}\npub fn g() {}")
        val b = library(
            "b", "b", deps = listOf("//a"),
            root = """
            use a::{f, g};
            fn h() {
                f();
                g();
            }
            """,
        )
        assertEquals("function f@a/src/lib.rt", resolve(b, "f"))
        assertEquals("function f@a/src/lib.rt", resolve(b, "f", 1))
        assertEquals("function g@a/src/lib.rt", resolve(b, "g", 1))
    }

    /**
     * `compiler/resolve/tests/src/interfaces.rt`, `an_impl_is_known_when_its_type_and_trait_come_apart` and
     * `only_what_is_reached_is_copied`: `b` is `pub use a::S;`, `c` is `pub use a::T;`, and the crate above them is
     * not given `a`.
     */
    fun testAReexportNamesTheItemOfTheCrateBelow() {
        toolchain()
        library("a", "a", root = "pub struct S;\npub trait T {}\nimpl T for S {}\nimpl T for u8 {}")
        library("b", "b", deps = listOf("//a"), root = "pub use a::S;")
        library("c", "c", deps = listOf("//a"), root = "pub use a::T;")
        val app = library("app", "app", deps = listOf("//b", "//c"), root = "fn f<X: c::T>(s: b::S) {}")
        assertEquals("struct S@a/src/lib.rt", resolve(app, "b::S"))
        assertEquals("trait T@a/src/lib.rt", resolve(app, "c::T"))
    }

    /**
     * `compiler/resolve/tests/src/interfaces.rt`, `a_named_impl_brings_its_hidden_impls`:
     * `fn f(x: <c::N as c::L>::I<'static>) {}` is accepted, where `c` passes on the trait of `a` and the named impl
     * of `b`.
     */
    fun testANamedImplThatTwoCratesPassOn() {
        toolchain()
        library("a", "a", root = "pub trait L { type I<'x>; }")
        library(
            "b", "b", deps = listOf("//a"),
            root = """
            pub use a::L;
            pub impl L for u8 as N { type I<'x> = u8; }
            """,
        )
        library("c", "c", deps = listOf("//b"), root = "pub use b::{L, N};")
        val app = library("app", "app", deps = listOf("//c"), root = "fn f(x: <c::N as c::L>::I<'static>) {}")
        assertEquals("impl N@b/src/lib.rt", resolve(app, "c::N"))
        assertEquals("trait L@a/src/lib.rt", resolve(app, "c::L"))
        // a member of the trait that the path names
        assertEquals("type I@a/src/lib.rt", resolve(app, "<c::N as c::L>::I<'static>"))
    }

    /**
     * `compiler/resolve/tests/src/interfaces.rt`, `an_interface_stops_at_a_given_module_or_macro`:
     * `use b::build; fn f(saw: b::tools::Saw, rake: b::shed::Rake, own: b::Own) {}` is accepted over `a` and `b`,
     * without `c`.
     */
    fun testAModuleAndAMacroThatACratePassesOn() {
        toolchain()
        library(
            "a", "a",
            root = """
            pub mod tools { pub struct Saw; }
            pub struct Plank;
            #[macro_export]
            macro_rules! build { () => { 1 }; }
            """,
        )
        library("c", "c", root = "pub mod shed { pub struct Rake; }")
        library(
            "b", "b", deps = listOf("//a", "//c"),
            root = """
            pub use a::{build, tools};
            pub use c::shed;
            pub struct Own;
            """,
        )
        val app = library(
            "app", "app", deps = listOf("//a", "//b"),
            root = """
            use b::build;
            fn f(saw: b::tools::Saw, rake: b::shed::Rake, own: b::Own) {}
            """,
        )
        assertEquals("macro build@a/src/lib.rt", resolve(app, "b::build"))
        assertEquals("module tools@a/src/lib.rt", resolve(app, "b::tools"))
        assertEquals("struct Saw@a/src/lib.rt", resolve(app, "b::tools::Saw"))
        assertEquals("struct Rake@c/src/lib.rt", resolve(app, "b::shed::Rake"))
        assertEquals("struct Own@b/src/lib.rt", resolve(app, "b::Own"))
    }

    /**
     * `compiler/resolve/tests/src/interfaces.rt`, `a_crate_of_macros_alone_loads_from_its_file`: `use a::unit;` is
     * accepted and `use a::other;` is not.
     */
    fun testAMacroOfAnotherCrateIsImportedByItsPath() {
        toolchain()
        library(
            "a", "a",
            root = """
            #[macro_export]
            macro_rules! unit { () => { struct Unit; } }
            """,
        )
        val b = library(
            "b", "b", deps = listOf("//a"),
            root = """
            use a::unit;
            use a::other;
            """,
        )
        assertEquals("macro unit@a/src/lib.rt", resolve(b, "a::unit"))
        assertEquals("unresolved", resolve(b, "a::other"))
    }

    // ---- tests/language/global_paths, items -----------------------------------------------------------------------

    /**
     * `tests/language/global_paths/src/main.rt`: "A path that starts with `::` starts at a dependency, even if a
     * module has that name."
     */
    fun testAPathThatStartsWithColonsStartsAtACrate() {
        toolchain(core = CORE)
        val main = binary(
            "app", "app",
            root = """
            use ::core::mem::size_of;

            mod core {
                pub mod mem {
                    pub fn size_of<T>() -> usize {
                        8
                    }
                }
            }

            struct Wrapper(::core::option::Option<u8>);

            fn twice<T: ::core::marker::Copy>(value: T) -> (T, T) {
                (value, value)
            }

            fn main() -> u8 {
                let sizes = core::mem::size_of::<u8>() + size_of::<u32>();
                match twice(Wrapper(Some(1))).0.0 {
                    ::core::option::Option::Some(one) => sizes as u8 + one,
                    ::core::option::Option::None => 0,
                }
            }
            """,
        )
        assertEquals("function size_of@library/core/src/lib.rt", resolve(main, "::core::mem::size_of"))
        assertEquals("file library/core/src/lib.rt", resolve(main, "::core"))
        assertEquals("function size_of@library/core/src/lib.rt", resolve(main, "size_of::<u32>"))
        // without the colons the module of the crate comes first
        assertEquals("function size_of@app/src/main.rt", resolve(main, "core::mem::size_of::<u8>"))
        assertEquals("module core@app/src/main.rt", resolve(main, "core"))
        assertEquals("enum Option@library/core/src/lib.rt", resolve(main, "::core::option::Option"))
        assertEquals("trait Copy@library/core/src/lib.rt", resolve(main, "::core::marker::Copy"))
        assertEquals("variant Some@library/core/src/lib.rt", resolve(main, "::core::option::Option::Some"))
        assertEquals("variant None@library/core/src/lib.rt", resolve(main, "::core::option::Option::None"))
        assertEquals("variant Some@library/core/src/lib.rt", resolve(main, "Some"))
        assertEquals("struct Wrapper@app/src/main.rt", resolve(main, "Wrapper"))
    }

    /**
     * `tests/language/items/src/main.rt`: an impl in a child module ("A child module sees the private field"), an
     * impl in a module that imports the type, and a const parameter in a body. Also `errors.rt`, `impls`:
     * `struct S; impl S { fn f() {} } mod m { impl super::S { fn f() {} } }`.
     */
    fun testImplsInOtherModulesThanTheirType() {
        val main = file(
            "src/main.rt",
            """
            mod counter {
                pub struct Counter(usize);

                impl Counter {
                    pub fn get(self) -> usize {
                        self.0
                    }
                }

                mod making {
                    impl super::Counter {
                        pub fn new(start: usize) -> Self {
                            Self(start)
                        }
                    }
                }
            }

            mod adding {
                use crate::counter::Counter;

                impl Counter {
                    pub fn plus<T, const N: usize>(self, _: T) -> Counter {
                        Counter::new(self.get() + N)
                    }
                }
            }

            const STEP: usize = 10;

            fn main() -> usize {
                counter::Counter::new(STEP).get()
            }
            """,
        )
        assertEquals("struct Counter@src/main.rt", resolve(main, "super::Counter"))
        assertEquals("module counter@src/main.rt", resolve(main, "super"))
        assertEquals("Self", resolve(main, "Self"))
        assertEquals("parameter start@src/main.rt", resolve(main, "start"))
        assertEquals("struct Counter@src/main.rt", resolve(main, "crate::counter::Counter"))
        assertEquals("file src/main.rt", resolve(main, "crate"))
        assertEquals("struct Counter@src/main.rt", resolve(main, "Counter", 1))
        assertEquals("type-relative", resolve(main, "Counter::new"))
        assertEquals("const parameter N@src/main.rt", resolve(main, "N"))
        assertEquals("type-relative", resolve(main, "counter::Counter::new"))
        assertEquals("const STEP@src/main.rt", resolve(main, "STEP"))
    }

    /**
     * `tests/language/items/src/main.rt`: `enum Use { Copy } use Use::*;`, and `Copy` as a value in `main`. The
     * bound `T: Copy` of another module is still the prelude's trait.
     */
    fun testAGlobOfAnEnum() {
        toolchain(core = CORE)
        val main = binary(
            "app", "app",
            root = """
            mod adding {
                pub fn plus<T: Copy>(value: T) -> T {
                    value
                }
            }

            enum Use {
                Copy,
            }

            use Use::*;

            fn main() {
                let last = Copy;
            }
            """,
        )
        assertEquals("trait Copy@library/core/src/lib.rt", resolve(main, "Copy"))
        assertEquals("variant Copy@app/src/main.rt", resolve(main, "Copy", 1))
    }

    // ---- tests/language/local_items -------------------------------------------------------------------------------

    /**
     * `tests/language/local_items/src/main.rt`, `imports_end_with_their_block`: in the block the glob's `sides` is
     * meant and `corners` can be called, `self::sides` is the root's, and after the block `sides` is the root's.
     */
    fun testAnImportOfABlockEndsWithItsBlock() {
        val shapes = file(
            "src/shapes.rt",
            """
            pub fn sides() -> u8 {
                4
            }

            pub trait Corners {
                fn corners(&self) -> u8;
            }

            impl Corners for u8 {
                fn corners(&self) -> u8 {
                    const NONE: u8 = 0;
                    if *self < 3 { NONE } else { *self }
                }
            }
            """,
        )
        val main = file(
            "src/main.rt",
            """
            mod shapes;

            fn sides() -> u8 {
                3
            }

            fn imports_end_with_their_block() -> bool {
                let inner = {
                    use shapes::*;
                    sides().corners() == 4 && self::sides() == 3
                };
                inner && sides() == 3
            }
            """,
        )
        assertEquals("function sides@src/shapes.rt", resolve(main, "sides"))
        assertEquals("function sides@src/main.rt", resolve(main, "self::sides"))
        assertEquals("function sides@src/main.rt", resolve(main, "sides", 1))
        assertEquals(listOf("trait Corners@src/shapes.rt"), traits(path(main, "sides")))
        assertEquals(emptyList<String>(), traits(path(main, "sides", 1)))
        assertEquals("variable inner@src/main.rt", resolve(main, "inner"))
        // an item in the body of a method
        assertEquals("const NONE@src/shapes.rt", resolve(shapes, "NONE"))
    }

    /**
     * `tests/language/local_items/src/main.rt`, `items_hide_only_outer_variables`: `first == 1`, so `count()` is
     * the function of the block and not the parameter; `count == 2` is the `let` before it.
     */
    fun testAnItemOfABlockHidesOnlyOuterVariables() {
        val main = file(
            "src/main.rt",
            """
            fn items_hide_only_outer_variables(count: u8) -> bool {
                let outer = count;
                {
                    let first = count();
                    let count = 2u8;

                    fn count() -> u8 {
                        1
                    }

                    outer == 7 && first == 1 && count == 2
                }
            }
            """,
        )
        assertEquals("parameter count@src/main.rt", resolve(main, "count"))
        assertEquals("function count@src/main.rt", resolve(main, "count", 1))
        assertEquals("variable count@src/main.rt", resolve(main, "count", 2))
        assertEquals("variable outer@src/main.rt", resolve(main, "outer"))
        assertEquals("variable first@src/main.rt", resolve(main, "first"))
    }

    /**
     * `tests/language/local_items/src/main.rt`, `items_see_the_blocks_around_them`: an enum, an import of its
     * variants and an impl in a body; a function in a method of that impl uses the import, and the arms `Red` and
     * `Green` are the variants.
     */
    fun testItemsSeeTheBlocksAroundThem() {
        val main = file(
            "src/main.rt",
            """
            fn items_see_the_blocks_around_them() -> bool {
                enum Light {
                    Red,
                    Green,
                }

                use Light::{Green, Red};

                impl Light {
                    fn next(self) -> Light {
                        fn other(is_red: bool) -> Light {
                            if is_red { Green } else { Red }
                        }

                        match self {
                            Red => other(true),
                            Green => other(false),
                        }
                    }
                }

                match Red.next() {
                    Red => false,
                    Green => true,
                }
            }
            """,
        )
        assertEquals("enum Light@src/main.rt", resolve(main, "Light"))
        assertEquals("enum Light@src/main.rt", resolve(main, "Light", 3))
        assertEquals("variant Green@src/main.rt", resolve(main, "Green"))
        assertEquals("variant Green@src/main.rt", resolve(main, "Green", 1))
        assertEquals("variant Red@src/main.rt", resolve(main, "Red", 1))
        assertEquals("variant Red@src/main.rt", resolve(main, "Red", 2))
        assertEquals("function other@src/main.rt", resolve(main, "other"))
        assertEquals("parameter is_red@src/main.rt", resolve(main, "is_red"))
        assertEquals("variant Red@src/main.rt", constant(main, "Red"))
        assertEquals("variant Green@src/main.rt", constant(main, "Green"))
        assertEquals("variant Red@src/main.rt", constant(main, "Red", 1))
        assertEquals("variant Green@src/main.rt", constant(main, "Green", 1))
    }

    /** `tests/language/local_items/src/main.rt`, `blocks_can_share_a_name`: each `SIZE` is the constant of its own block. */
    fun testBlocksCanShareAName() {
        val main = file(
            "src/main.rt",
            """
            fn blocks_can_share_a_name(is_small: bool) -> u8 {
                if is_small {
                    const SIZE: u8 = 1;
                    SIZE
                } else {
                    const SIZE: u8 = 2;
                    SIZE
                }
            }
            """,
        )
        assertEquals("const SIZE@src/main.rt:${lineOf(main, "const SIZE: u8 = 1;")}", resolveAtLine(main, "SIZE"))
        assertEquals("const SIZE@src/main.rt:${lineOf(main, "const SIZE: u8 = 2;")}", resolveAtLine(main, "SIZE", 1))
    }

    /**
     * `tests/language/local_items/errors/bodies.rt`, `captures` and `after_its_block`: "nothing named `x` is in
     * scope", "nothing named `A` is in scope".
     */
    fun testAnItemOfABodyDoesNotSeeTheVariablesAroundIt() {
        val lib = file(
            "src/lib.rt",
            """
            fn captures(x: u8) {
                fn inner() -> u8 {
                    x
                }
            }

            fn after_its_block() -> u8 {
                {
                    const A: u8 = 1;
                }
                A
            }
            """,
        )
        assertEquals("unresolved", resolve(lib, "x"))
        assertEquals("unresolved", resolve(lib, "A"))
    }

    /**
     * `tests/language/local_items/errors/bodies.rt`, `hidden_by_a_pattern`: the functions `before`, `imports_it`
     * and `out_of_scope` have no error, so their `count` is the function of the module. (`Option` is declared in
     * the fixture, which has no library.)
     */
    fun testAPatternHidesAFunctionOnlyWhereItBinds() {
        val lib = file(
            "src/lib.rt",
            """
            enum Option<T> { None, Some(T) }
            use Option::Some;

            fn count() -> u8 {
                1
            }

            fn hidden_by_a_pattern(given: Option<u8>) {
                fn before() -> u8 {
                    count()
                }

                if let Some(count) = given {
                    fn imports_it() -> u8 {
                        use crate::count;
                        count()
                    }
                } else {
                    fn out_of_scope() -> u8 {
                        count()
                    }
                }
            }
            """,
        )
        assertEquals("function count@src/lib.rt", resolve(lib, "count"))
        assertEquals("function count@src/lib.rt", resolve(lib, "crate::count"))
        assertEquals("function count@src/lib.rt", resolve(lib, "count", 1))
        assertEquals("function count@src/lib.rt", resolve(lib, "count", 2))
        assertEquals("parameter given@src/lib.rt", resolve(lib, "given"))
    }

    /**
     * `tests/language/local_items/errors/bodies.rt`, `hidden_by_a_parameter` and `in_scope` of
     * `hidden_by_a_pattern`: "an item in a body can't use the variables around it". The variable hides the
     * function of the module also for the item, which cannot use the variable
     * (`compiler/resolve/src/collect/blocks.rt`: "An item can't use the variables around it, or the functions
     * that they hide"). The compiler names nothing there, so the answer is not the function.
     */
    fun testAnItemOfABodyDoesNotGetWhatAVariableHides() {
        val lib = file(
            "src/lib.rt",
            """
            enum Option<T> { None, Some(T) }
            use Option::Some;

            fn count() -> u8 {
                1
            }

            fn hidden_by_a_parameter(count: u8) {
                fn inner() -> u8 {
                    count()
                }
            }

            fn hidden_by_a_pattern(given: Option<u8>) {
                if let Some(count) = given {
                    fn in_scope() -> fn() -> u8 {
                        count
                    }
                }
            }
            """,
        )
        assertEquals("unresolved", resolve(lib, "count"))
        assertEquals("unresolved", resolve(lib, "count", 1))
    }

    /**
     * `tests/language/local_items/errors/headers.rt`: "an item in a body can't use the generic parameters around
     * it", for `T` and for `N`, though the module has a struct `T` and a constant `N`: the parameters hide them
     * (`compiler/resolve/src/names/lookup.rt`, `unless_parameter`).
     */
    fun testAnItemOfABodyDoesNotSeeTheGenericParametersAroundIt() {
        val lib = file(
            "src/lib.rt",
            """
            struct T;

            const N: usize = 1;

            fn f<T, const N: usize>() {
                type Alias = T;

                type Array = [u8; N];
            }
            """,
        )
        assertEquals("unresolved", resolve(lib, "T"))
        assertEquals("unresolved", resolve(lib, "N"))
    }

    // ---- tests/language/lexical, forms, macros/c ------------------------------------------------------------------

    /** `tests/language/lexical/raw_files`: "A module's file has its name with no `r#`." */
    fun testTheFileOfAModuleWithARawName() {
        file(
            "src/type.rt",
            """
            pub fn size() -> u8 {
                4
            }
            """,
        )
        val main = file(
            "src/main.rt",
            """
            mod r#type;

            fn main() {
                let _ = r#type::size();
            }
            """,
        )
        assertEquals("function size@src/type.rt", resolve(main, "r#type::size"))
        assertEquals("module type@src/main.rt", resolve(main, "r#type"))
    }

    /** `tests/language/lexical/raw_names/main.rt`: "A keyword after `r#` is a name." */
    fun testNamesThatAreKeywords() {
        val main = file(
            "src/main.rt",
            """
            mod r#mod {
                pub const r#const: u8 = 3;

                pub fn r#fn(r#in: u8) -> u8 {
                    let r#let = r#in / 2;
                    r#let
                }
            }

            fn main() {
                let r#loop = 4;
                let _ = r#mod::r#fn(r#mod::r#const) + r#loop;
            }
            """,
        )
        assertEquals("function fn@src/main.rt", resolve(main, "r#mod::r#fn"))
        assertEquals("const const@src/main.rt", resolve(main, "r#mod::r#const"))
        assertEquals("module mod@src/main.rt", resolve(main, "r#mod"))
        assertEquals("parameter in@src/main.rt", resolve(main, "r#in"))
        assertEquals("variable let@src/main.rt", resolve(main, "r#let"))
        assertEquals("variable loop@src/main.rt", resolve(main, "r#loop"))
    }

    /**
     * `tests/language/forms/plain/main.rt`: an alias of a primitive type imported from `std::primitive`, an
     * `extern crate .. as ..` in the block of a constant, and a module `u16` beside the type `u16`.
     */
    fun testAnAliasOfAPrimitiveAnExternCrateInABlockAndAModuleU16() {
        toolchain(
            core = """
            pub mod primitive {
                mod named {
                    pub type U8 = u8;
                    pub type U16 = u16;
                }

                pub use named::{U8 as u8, U16 as u16};
            }

            #[macro_export]
            macro_rules! matches {
                (1, 1) => { true };
            }
            """,
            std = "pub use core::primitive;",
        )
        val main = binary(
            "app", "app", deps = listOf("//library/std"),
            root = """
            use std::primitive::u8 as Byte;

            const MATCHES: bool = {
                extern crate core as library;
                library::matches!(1, 1)
            };

            mod u16 {
                pub fn widest() -> core::primitive::u16 {
                    core::primitive::u16::MAX
                }
            }

            fn main() {
                let _ = (Byte::MAX, u16::widest(), u64::MAX);
            }
            """,
        )
        assertEquals("type U8@library/core/src/lib.rt", resolve(main, "std::primitive::u8"))
        assertEquals("type-relative", resolve(main, "Byte::MAX"))
        assertEquals("file library/core/src/lib.rt", resolve(main, "library"))
        assertEquals("macro matches@library/core/src/lib.rt", resolve(main, "library::matches"))
        assertEquals("type U16@library/core/src/lib.rt", resolve(main, "core::primitive::u16"))
        assertEquals("type-relative", resolve(main, "core::primitive::u16::MAX"))
        assertEquals("module u16@app/src/main.rt", resolve(main, "u16"))
        assertEquals("function widest@app/src/main.rt", resolve(main, "u16::widest"))
        assertEquals("primitive u64", resolve(main, "u64"))
        assertEquals("type-relative", resolve(main, "u64::MAX"))
        assertEquals("primitive bool", resolve(main, "bool"))
    }

    /**
     * Rule: `compiler/resolve/src/body/value.rt`: "A module may have a primitive type's name, and hides only the
     * members that it has", and `compiler/resolve/src/scope/path.rt`, `leading`: a module is no type, so the
     * primitive type is meant. The module is that of `tests/language/forms/plain/main.rt`.
     */
    fun testAModuleHidesOnlyTheMembersThatItHas() {
        val lib = file(
            "src/lib.rt",
            """
            mod u16 {
                pub fn widest() -> u8 {
                    0
                }
            }

            fn f(x: u16) -> u8 {
                let _ = u16::MAX;
                u16::widest()
            }
            """,
        )
        assertEquals("primitive u16", resolve(lib, "u16"))
        assertEquals("type-relative", resolve(lib, "u16::MAX"))
        assertEquals("function widest@src/lib.rt", resolve(lib, "u16::widest"))
    }

    /**
     * `tests/language/macros/c/src/main.rt`: `use b::Tree::{Leaf, Node};` of variants with braces, and a module
     * `a` in a crate that "depends on `b` alone", though `b` depends on a crate `a`.
     */
    fun testVariantsOfAnotherCratesEnumAndAModuleNamedAsACrate() {
        toolchain()
        library(
            "a", "a",
            root = """
            pub fn unit() -> u8 {
                1
            }
            """,
        )
        library(
            "b", "b", deps = listOf("//a"),
            root = """
            pub enum Tree<T> {
                Leaf { total: T },
                Node { left: Box<Tree<T>>, right: Box<Tree<T>> },
            }
            """,
        )
        val main = binary(
            "c", "c", deps = listOf("//b"),
            root = """
            use b::Tree::{Leaf, Node};

            mod a {
                pub fn unit() -> u8 {
                    100
                }
            }

            fn main() -> u8 {
                let total: u8 = 4;
                let tree = Node {
                    left: Box::new(Leaf { total }),
                    right: Box::new(Leaf { total: 5 }),
                };
                a::unit()
            }
            """,
        )
        assertEquals("variant Leaf@b/src/lib.rt", resolve(main, "Leaf"))
        assertEquals("variant Node@b/src/lib.rt", resolve(main, "Node", 1))
        assertEquals("variant Leaf@b/src/lib.rt", resolve(main, "Leaf", 1))
        assertEquals("function unit@c/src/main.rt", resolve(main, "a::unit"))
    }

    // ---- named impls ----------------------------------------------------------------------------------------------

    /**
     * `tests/language/named_impls/src/main.rt`, `written`: `ByY::cmp`, `<ByY as PartialOrd>::lt`, `is_less::<ByY>`
     * and `is_less::<Reversed<Point>>`. Two impls share the name `ByY`. (The traits are declared in the fixture,
     * which has no library.)
     */
    fun testANamedImplIsANameOfItsModule() {
        file(
            "src/cmp.rt",
            """
            pub trait PartialOrd {
                fn partial_cmp(&self, other: &Self) -> bool;

                fn lt(&self, other: &Self) -> bool {
                    true
                }
            }

            pub trait Ord: PartialOrd {
                fn cmp(&self, other: &Self) -> bool;
            }
            """,
        )
        val main = file(
            "src/main.rt",
            """
            mod cmp;

            use cmp::{Ord, PartialOrd};

            struct Point {
                x: u8,
                y: u8,
            }

            impl PartialOrd for Point as ByY {
                fn partial_cmp(&self, other: &Point) -> bool {
                    Self::cmp(self, other)
                }
            }

            impl Ord for Point as ByY {
                fn cmp(&self, other: &Point) -> bool {
                    self.y < other.y
                }
            }

            impl<T: PartialOrd> PartialOrd for T as Reversed {
                fn partial_cmp(&self, other: &T) -> bool {
                    other.partial_cmp(self)
                }
            }

            fn is_less<T: Ord>(a: T, b: T) -> bool {
                a.lt(&b)
            }

            fn written(left: Point, low: Point) -> bool {
                ByY::cmp(&left, &low) && <ByY as PartialOrd>::lt(&low, &left) && is_less::<ByY>(low, left)
                    && is_less::<Reversed<Point>>(low, left)
            }
            """,
        )
        assertEquals(listOf("impl PartialOrd for Point", "impl Ord for Point"), impls(main, "ByY"))
        assertEquals(listOf("impl PartialOrd for Point", "impl Ord for Point"), impls(main, "ByY", 2))
        // a member of the impls of that name: the `cmp` of the second one
        assertEquals("function cmp@src/main.rt", resolve(main, "ByY::cmp"))
        // a member of the trait that the path names
        assertEquals("function lt@src/cmp.rt", resolve(main, "<ByY as PartialOrd>::lt"))
        assertEquals("type-relative", resolve(main, "Self::cmp"))
        assertEquals("function is_less@src/main.rt", resolve(main, "is_less::<ByY>"))
        assertEquals(listOf("impl PartialOrd for T"), impls(main, "Reversed<Point>"))
    }

    /**
     * `tests/language/named_impls/src/main.rt`, `layouts`: `Long::Wide` and `Short::BITS` are the members of the
     * impl of that name ("`u8` has no default, and each name gives `Widened` another layout").
     */
    fun testTheMembersOfANamedImpl() {
        val main = file(
            "src/main.rt",
            """
            trait Widen {
                type Wide;
                const BITS: u8;
            }

            impl Widen for u8 as Short {
                type Wide = u16;
                const BITS: u8 = 16;
            }

            impl Widen for u8 as Long {
                type Wide = u64;
                const BITS: u8 = 64;
            }

            fn layouts() -> bool {
                let long: Long::Wide = 1;
                Short::BITS == 16
            }
            """,
        )
        assertEquals("impl Long@src/main.rt", resolve(main, "Long"))
        assertEquals("type Wide@src/main.rt:${lineOf(main, "type Wide = u64;")}", resolveAtLine(main, "Long::Wide"))
        assertEquals("impl Short@src/main.rt", resolve(main, "Short"))
        assertEquals("const BITS@src/main.rt:${lineOf(main, "const BITS: u8 = 16;")}", resolveAtLine(main, "Short::BITS"))
    }

    /**
     * `tests/language/named_impls/src/main.rt`, `mod imported` (where `LOW < LEFT` runs `ByY`) and `mod by_glob`
     * (where `LEFT < LOW` runs the default, and `is_less::<ByY>` still names the impl), with
     * `tests/programs/orders/README.md`: "Only a private `use` overrides, and a declaration, a glob or a `pub use`
     * doesn't."
     */
    fun testOnlyAPrivateImportOfANamedImplOverridesTheDefault() {
        val main = file(
            "src/main.rt",
            """
            trait Ord {
                fn cmp(&self, other: &Self) -> bool;
            }

            struct Point {
                x: u8,
                y: u8,
            }

            impl Ord for Point {
                fn cmp(&self, other: &Point) -> bool {
                    self.x < other.x
                }
            }

            impl Ord for Point as ByY {
                fn cmp(&self, other: &Point) -> bool {
                    self.y < other.y
                }
            }

            fn is_less<T: Ord>(a: T, b: T) -> bool {
                a.cmp(&b)
            }

            mod imported {
                use super::{ByY, Point, is_less};

                pub fn run(low: Point, left: Point) -> bool {
                    is_less(low, left)
                }
            }

            mod by_glob {
                use super::*;

                pub fn run(low: Point, left: Point) -> bool {
                    is_less::<ByY>(low, left)
                }
            }

            mod passed_on {
                pub use super::ByY;
            }
            """,
        )
        assertEquals("impl ByY@src/main.rt", resolve(main, "ByY"))
        assertEquals(listOf("impl ByY@src/main.rt"), namedImpls(path(main, "is_less", 1)))
        // a glob brings the name, and overrides nothing
        assertEquals("impl ByY@src/main.rt", resolve(main, "ByY", 1))
        assertEquals(emptyList<String>(), namedImpls(path(main, "is_less::<ByY>")))
        // nor does a `pub use`, or the declaration in its own module
        assertEquals("impl ByY@src/main.rt", resolve(main, "super::ByY"))
        assertEquals(emptyList<String>(), namedImpls(path(main, "super::ByY")))
        assertEquals(emptyList<String>(), namedImpls(path(main, "Ord")))
    }

    /**
     * `compiler/resolve/tests/src/edits.rt`, `importing_a_named_impl_touches_the_whole_module`:
     * `mod loud { pub impl super::Show for u8 as Loud {} }` touches only `show`, and with `use loud::Loud;` every
     * function of the module.
     */
    fun testANamedImplOfAnotherModuleIsImported() {
        val lib = file(
            "src/lib.rt",
            """
            trait Show {}
            mod loud { pub impl super::Show for u8 as Loud {} }
            use loud::Loud;
            fn show<T: Show>(value: T) {}
            """,
        )
        assertEquals("impl Loud@src/lib.rt", resolve(lib, "loud::Loud"))
        assertEquals("trait Show@src/lib.rt", resolve(lib, "super::Show"))
        assertEquals(listOf("impl Loud@src/lib.rt"), namedImpls(path(lib, "Show")))
        assertEquals(emptyList<String>(), namedImpls(path(lib, "super::Show")))
    }

    // ---- names in patterns ----------------------------------------------------------------------------------------

    /**
     * `tests/language/patterns/src/main.rt`, `sum` and `command` (`EXIT | "quit"`),
     * `tests/language/patterns/complete_constants/main.rs`, `radius` (`&SPECK`), and `tests/errors/patterns.rt`,
     * `written_equality` (`if let ONE = *value`): a name that is a constant is compared with, and any other name
     * is a new variable.
     */
    fun testANameInAPatternThatIsAConstant() {
        val lib = file(
            "src/lib.rt",
            """
            const fn sum(numbers: &[u8]) -> u8 {
                match numbers {
                    [] => 0,
                    [first, rest @ ..] => *first + sum(rest),
                }
            }

            const EXIT: &str = "exit";

            fn command(name: &str, argument: &[u8]) -> u8 {
                match (name, argument) {
                    (EXIT | "quit", b"") => 1,
                    _ => 0,
                }
            }

            enum Shape {
                Point,
                Circle(u8),
            }

            const DOT: Shape = Shape::Point;

            const SPECK: Shape = DOT;

            fn radius(shape: &Shape) -> u8 {
                match shape {
                    &SPECK => 0,
                    Shape::Circle(radius) => *radius,
                }
            }

            const ONE: u8 = 1;

            fn written_equality(value: &u8) {
                if let ONE = *value {}
            }
            """,
        )
        assertEquals("const EXIT@src/lib.rt", constant(lib, "EXIT"))
        assertEquals("const SPECK@src/lib.rt", constant(lib, "SPECK"))
        assertEquals("const ONE@src/lib.rt", constant(lib, "ONE"))
        assertEquals("binding", constant(lib, "first"))
        assertEquals("binding", constant(lib, "rest"))
        assertEquals("binding", constant(lib, "radius"))
        assertEquals("variable first@src/lib.rt", resolve(lib, "first"))
        assertEquals("variable rest@src/lib.rt", resolve(lib, "rest"))
        assertEquals("variable radius@src/lib.rt", resolve(lib, "radius"))
        assertEquals("variant Circle@src/lib.rt", resolve(lib, "Shape::Circle"))
        assertEquals("variant Point@src/lib.rt", resolve(lib, "Shape::Point"))
        assertEquals("const DOT@src/lib.rt", resolve(lib, "DOT"))
    }

    /**
     * `tests/language/patterns/src/main.rt`, `fill_gap`: in `[Some(low), ref mut gap @ None, Some(high), ..]` the
     * name `None` is the prelude's variant, and `gap`, `low` and `high` are variables.
     */
    fun testNoneInAPatternIsThePreludesVariant() {
        toolchain(core = CORE)
        val lib = library(
            "app", "app",
            root = """
            fn fill_gap(cells: &mut [Option<u8>]) {
                match *cells {
                    [Some(low), ref mut gap @ None, Some(high), ..] if low < high => *gap = Some(low + 1),
                    _ => {}
                }
            }
            """,
        )
        assertEquals("variant None@library/core/src/lib.rt", constant(lib, "None"))
        assertEquals("binding", constant(lib, "gap"))
        assertEquals("binding", constant(lib, "low"))
        assertEquals("binding", constant(lib, "high"))
        assertEquals("variant Some@library/core/src/lib.rt", resolve(lib, "Some"))
        assertEquals("enum Option@library/core/src/lib.rt", resolve(lib, "Option<u8>"))
        assertEquals("variable low@app/src/lib.rt", resolve(lib, "low"))
        assertEquals("variable high@app/src/lib.rt", resolve(lib, "high"))
        assertEquals("variable gap@app/src/lib.rt", resolve(lib, "gap"))
    }

    // ---- which macro a name means ---------------------------------------------------------------------------------

    /** `tests/language/macros/b/src/lib.rt`: `use a::scale;` in a module, and the call `scale!(..)` there. */
    fun testAMacroImportedFromAnotherCrate() {
        toolchain()
        library(
            "a", "a",
            root = """
            #[macro_export]
            macro_rules! scale {
                () => { pub struct Kitchen; };
            }
            """,
        )
        val b = library(
            "b", "b", deps = listOf("//a"),
            root = """
            pub mod kitchen {
                use a::scale;

                scale!();
            }
            """,
        )
        assertEquals("macro scale@a/src/lib.rt", resolve(b, "a::scale"))
        assertEquals("macro scale@a/src/lib.rt", resolve(b, "scale"))
    }

    /**
     * `tests/language/errors/macros.rt`: `claims!()` in `a_macro_writes_no_contract` is expanded (the error is
     * about what it writes), and `macro_rules! claims` comes after that function. Unlike in Rust, a macro is seen
     * before its definition: `compiler/resolve/src/names/rules.rt`: "Order matters only if several macros of one
     * name are in scope".
     */
    fun testAMacroIsSeenBeforeItsDefinition() {
        val lib = file(
            "src/lib.rt",
            """
            fn a_macro_writes_no_contract() {
                claims!();
            }

            macro_rules! claims {
                () => { 1 };
            }
            """,
        )
        assertEquals("macro claims@src/lib.rt", resolve(lib, "claims"))
    }

    /**
     * `tests/language/macros/modules/src/main.rs` and `chosen.rs`: `one!()` of the root is the macro of
     * `#[macro_use] mod chosen;`, and `first!` in `chosen.rs` is the macro of the root. The module `unmarked` shows
     * the rule of `compiler/resolve/src/names/rules.rt`: "A macro is in scope in its module and in those inside
     * it. `#[macro_use]` on a module widens that to its parent."
     */
    fun testMacroUseOnAModuleShowsItsMacrosToTheParent() {
        val chosen = file(
            "src/chosen.rt",
            """
            macro_rules! one {
                () => { 1 };
            }

            first! {}
            """,
        )
        file(
            "src/unmarked.rt",
            """
            macro_rules! two {
                () => { 2 };
            }
            """,
        )
        val main = file(
            "src/main.rt",
            """
            macro_rules! first {
                () => {};
            }

            #[macro_use]
            mod chosen;
            mod unmarked;

            fn main() -> u8 {
                one!() + two!()
            }
            """,
        )
        assertEquals("macro one@src/chosen.rt", resolve(main, "one"))
        assertEquals("unresolved", resolve(main, "two"))
        assertEquals("macro first@src/main.rt", resolve(chosen, "first"))
    }

    /**
     * `tests/language/macros/modules/src/main.rs` and `newer.rs`: "A call after the module gets that file's
     * macro": `BEFORE == 1 && AFTER == 2`, where `newer.rs` starts with `#![macro_use]`.
     */
    fun testACallAfterAModuleGetsTheMacroOfItsFile() {
        file(
            "src/newer.rt",
            """
            #![macro_use]

            macro_rules! version {
                () => { 2 };
            }
            """,
        )
        val main = file(
            "src/main.rt",
            """
            macro_rules! version {
                () => { 1 };
            }

            const BEFORE: u8 = version!();
            mod newer;
            const AFTER: u8 = version!();
            """,
        )
        assertEquals("macro version@src/main.rt", resolve(main, "version"))
        assertEquals("macro version@src/newer.rt", resolve(main, "version", 1))
    }

    /**
     * `tests/language/macros/modules/src`: `chosen::below::TWO`, `declared::THREE` and `outer::inner::SIX`, where
     * `inner` is declared in the braces of `outer` and its file is `outer/inner.rs`. The `mod` items stand here
     * without the macros that write them there.
     */
    fun testTheFilesOfModulesLieByTheirNamesFromTheRoot() {
        file("src/chosen.rt", "pub mod below;")
        file("src/chosen/below.rt", "pub const TWO: u8 = 2;")
        file("src/declared.rt", "pub const THREE: u8 = 3;")
        file("src/outer/inner.rt", "pub const SIX: u8 = 6;")
        val main = file(
            "src/main.rt",
            """
            mod chosen;
            mod declared;

            mod outer {
                pub mod inner;
            }

            fn main() -> u8 {
                chosen::below::TWO + declared::THREE + outer::inner::SIX
            }
            """,
        )
        assertEquals("const TWO@src/chosen/below.rt", resolve(main, "chosen::below::TWO"))
        assertEquals("module below@src/chosen.rt", resolve(main, "chosen::below"))
        assertEquals("const THREE@src/declared.rt", resolve(main, "declared::THREE"))
        assertEquals("const SIX@src/outer/inner.rt", resolve(main, "outer::inner::SIX"))
        assertEquals("module inner@src/main.rt", resolve(main, "outer::inner"))
    }

    /**
     * `tests/errors/dialect/macro_imports.rs`: "An import takes the latest `macro_rules!`, and not what an earlier
     * import or a glob brought": `flags::other!()` is a `bool`, the macro of `flags`. "But it doesn't take one that
     * comes after it": `later::other!()` is a `u8`, the macro of `numbers`, which the glob of `later` brings.
     */
    fun testAnImportTakesTheMacroOfItsModuleUnlessThatComesAfterIt() {
        file(
            "src/numbers.rt",
            """
            macro_rules! other {
                () => { 0u8 };
            }
            pub(crate) use other;
            """,
        )
        file(
            "src/flags.rt",
            """
            use super::numbers::*;

            macro_rules! other {
                () => { true };
            }
            pub(crate) use other;
            """,
        )
        file(
            "src/later.rt",
            """
            pub(crate) use super::numbers::*;
            pub(crate) use other;

            macro_rules! other {
                () => { true };
            }
            """,
        )
        val lib = file(
            "src/lib.rt",
            """
            mod numbers;
            mod flags;
            mod later;

            fn accepted() -> bool {
                flags::other!()
            }

            fn also_accepted() -> u8 {
                later::other!()
            }
            """,
        )
        assertEquals("macro other@src/flags.rt", resolve(lib, "flags::other"))
        assertEquals("macro other@src/numbers.rt", resolve(lib, "later::other"))
    }

    /**
     * `tests/errors/dialect/macro_imports.rs`: `self::value!()` is a `u8` and `latest!()` is a `bool`: each
     * `pub(crate) use value` takes the `macro_rules! value` that is the last one before it.
     */
    fun testAnImportTakesTheLatestMacroBeforeIt() {
        val lib = file(
            "src/lib.rt",
            """
            macro_rules! value {
                () => { 0u8 };
            }
            pub(crate) use value;

            macro_rules! value {
                () => { true };
            }
            pub(crate) use value as latest;

            fn accepted() -> (u8, bool) {
                (self::value!(), latest!())
            }
            """,
        )
        assertEquals("macro value@src/lib.rt:${lineOf(lib, "macro_rules! value")}", resolveAtLine(lib, "self::value"))
        assertEquals("macro value@src/lib.rt:${lineOf(lib, "macro_rules! value", 1)}", resolveAtLine(lib, "latest"))
    }

    /**
     * `tests/errors/modules/hidden_macro.rt`, `mod later`: after `#[macro_export] macro_rules! matches` of the
     * root, `matches!()` in a module with `use super::*;` is accepted, and means that macro and not the prelude's.
     * (The call of `mod earlier`, before the definition, "could mean more than one thing".)
     */
    fun testAnExportedMacroComesBeforeThePreludesAfterItsDefinition() {
        toolchain(
            core = """
            #[lang = "prelude"]
            pub mod prelude { pub use crate::matches; }

            #[macro_export]
            macro_rules! matches {
                () => { true };
            }
            """,
        )
        val lib = library(
            "app", "app",
            root = """
            #[macro_export]
            macro_rules! matches {
                () => { false };
            }

            mod later {
                use super::*;

                fn accepted() -> bool {
                    matches!()
                }
            }
            """,
        )
        assertEquals("macro matches@app/src/lib.rt", resolve(lib, "matches"))
    }

    /**
     * `tests/errors/dialect/macros.rt`: `#[macro_export] macro_rules! discarder` in the module `ported`, the call
     * `discarder!(accepted);` there, and `crate::discarder!(refused);` at the root: an exported macro is a name of
     * the root.
     */
    fun testAnExportedMacroIsANameOfTheRoot() {
        val ported = file(
            "src/ported.rt",
            """
            #[macro_export]
            macro_rules! discarder {
                () => {};
            }

            discarder!();
            """,
        )
        val lib = file(
            "src/lib.rt",
            """
            mod ported;

            crate::discarder!();
            """,
        )
        assertEquals("macro discarder@src/ported.rt", resolve(ported, "discarder"))
        assertEquals("macro discarder@src/ported.rt", resolve(lib, "crate::discarder"))
    }

    private companion object {
        /** A small `core`: a prelude with `Copy`, `Option` and its variants, and the modules that the cases name. */
        const val CORE = """
            #[lang = "prelude"]
            pub mod prelude {
                pub use crate::marker::Copy;
                pub use crate::option::Option::{self, None, Some};
            }
            pub mod marker { pub trait Copy {} }
            pub mod mem { pub fn size_of<T>() -> usize { 0 } }
            pub mod option { pub enum Option<T> { None, Some(T) } }
        """
    }
}
