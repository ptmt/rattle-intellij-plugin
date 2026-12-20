package com.anthropic.rattle.ide.rattle

import com.anthropic.rattle.ide.rattle.psi.*
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiPolyVariantReference
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RattleResolveTest : BasePlatformTestCase() {

    fun testQualifiedPathResolvesToTheMemberOfItsQualifier() {
        val shapes = myFixture.addFileToProject(
            "shapes.rt",
            """
            pub struct Circle;
            pub struct Square;
            pub enum Kind { Round, Flat }

            impl Circle {
                pub fn new() -> Circle { Circle }
            }
            impl<T: Clone> Maker<T> for Square {
                pub fn new() -> Square { Square }
                pub const SIDES: u32 = 4;
            }
            impl Kind {
                pub fn new() -> Kind { Kind::Round }
            }
            pub struct Holder<T>(T);
            impl<T> Holder<T> {
                pub fn new() -> Holder<T> { Holder(0) }
            }
            """.trimIndent(),
        )
        val user = myFixture.configureByText(
            "user.rt",
            """
            fn build() {
                let c = Circle::new();
                let s = Square::new();
                let k = Kind::new();
                let r = Kind::Flat;
                let n = Square::SIDES;
                let h = Holder::<(Circle, Vec<Kind>)>::new();
            }
            """.trimIndent(),
        )

        fun newOf(type: String) = impls(shapes).first { it.targetName == type }.itemList!!.namedItems.first { it.name == "new" }

        assertEquals(listOf(newOf("Circle")), targets(user, "Circle::new"))
        assertEquals(listOf(newOf("Square")), targets(user, "Square::new"))
        assertEquals(listOf(newOf("Kind")), targets(user, "Kind::new"))
        assertEquals(listOf("Flat"), targets(user, "Kind::Flat").map { (it as RattleEnumVariant).name })
        assertEquals(listOf("SIDES"), targets(user, "Square::SIDES").map { (it as RattleConstItem).name })

        // type arguments in the middle of a path do not hide its qualifier
        val afterTypeArguments = PsiTreeUtil.findChildrenOfType(user, RattlePath::class.java)
            .last { it.referenceName == "new" && it.qualifier?.typeArgumentList != null }
        assertEquals(listOf(newOf("Holder")), resolveAll(afterTypeArguments))

        // Each `new` has its own usages now
        for (type in listOf("Circle", "Square", "Kind", "Holder")) {
            assertEquals(type, 1, myFixture.findUsages(newOf(type)).size)
        }

        assertEquals(
            listOf("impl Circle", "impl Maker for Square", "impl Kind", "impl Holder"),
            impls(shapes).map { it.targetDisplayName },
        )
    }

    fun testSelfMembersResolveInsideTheEnclosingType() {
        val file = myFixture.configureByText(
            "counter.rt",
            """
            pub struct Counter { count: u32 }

            pub trait Tally {
                fn total(&self) -> u32;
                fn doubled(&self) -> u32 { self.total() * 2 }
            }

            impl Counter {
                const LIMIT: u32 = 10;
                pub fn bump(&mut self) -> u32 { self.count + Self::LIMIT + self.clamp() }
                fn clamp(&self) -> u32 { 0 }
            }

            impl Tally for Counter {
                fn total(&self) -> u32 { self.doubled() }
            }

            fn clamp(count: u32) -> u32 { count.clamp() }
            """.trimIndent(),
        )
        val counterImpl = impls(file).first { it.traitRef == null }
        val trait = PsiTreeUtil.findChildOfType(file, RattleTraitItem::class.java)!!
        val struct = PsiTreeUtil.findChildOfType(file, RattleStructItem::class.java)!!
        val freeClamp = PsiTreeUtil.findChildrenOfType(file, RattleFnItem::class.java).first { it.parent is RattleFile }

        fun member(holder: RattleItemList?, name: String) = holder!!.namedItems.first { it.name == name }
        val bump = member(counterImpl.itemList, "bump")
        assertEquals(listOf(struct.fields.single()), targetsIn(bump, "count"))
        assertEquals(listOf(member(counterImpl.itemList, "LIMIT")), targetsIn(bump, "Self::LIMIT"))
        // the method of the type, not the free function of the same name
        assertEquals(listOf(member(counterImpl.itemList, "clamp")), targetsIn(bump, "clamp"))

        // a default method of the trait, reached from an `impl` of it and from the trait itself
        val total = impls(file).first { it.traitRef != null }.itemList!!.namedItems.single()
        assertEquals(listOf(member(trait.itemList, "doubled")), targetsIn(total, "doubled"))
        val doubled = member(trait.itemList, "doubled")
        assertEquals(listOf(member(trait.itemList, "total")), targetsIn(doubled, "total"))

        // `count` is the parameter. No `impl u32` declares `clamp`, so it can only come from a trait, and the
        // method of `Counter` and the free function are not candidates.
        val paramRef = PsiTreeUtil.findChildrenOfType(freeClamp, RattlePath::class.java).first { it.text == "count" }
        assertTrue((paramRef.reference!!.resolve() as RattlePatBinding).isParameter)
        assertEquals(emptyList<PsiElement>(), targetsIn(freeClamp, "clamp"))
    }

    fun testUseGroupsAndModuleFiles() {
        myFixture.addFileToProject("src/marker.rt", "pub trait Owns {}\npub struct Phantom;")
        myFixture.addFileToProject("src/decoy.rt", "pub struct Phantom;\npub struct Contents;")
        myFixture.addFileToProject("src/definition.rt", "mod contents;\npub struct Definition;")
        myFixture.addFileToProject("src/definition/contents.rt", "pub struct Contents;")
        val lib = myFixture.addFileToProject(
            "src/lib.rt",
            """
            mod marker;
            mod definition;
            mod decoy;

            use crate::marker::{Owns, Phantom};
            use definition::contents::Contents;
            use definition::{Definition, contents::{Contents}};
            """.trimIndent(),
        )

        fun fileOf(element: PsiElement) = element.containingFile.virtualFile.path.substringAfterLast("/src/")

        // the names in the braces are references, and they are members of the module before the braces
        assertEquals(listOf("marker.rt"), targets(lib, "Phantom").map(::fileOf))
        assertEquals(listOf("marker.rt"), targets(lib, "Owns").map(::fileOf))
        assertEquals(listOf("definition.rt"), targets(lib, "Definition").map(::fileOf))

        // `mod contents;` of `definition.rt` is `definition/contents.rt`, so the decoy is not a candidate
        val paths = PsiTreeUtil.findChildrenOfType(lib, RattlePath::class.java)
        val full = paths.first { it.text == "definition::contents::Contents" }
        assertEquals(
            listOf("lib.rt", "definition.rt", "definition/contents.rt"),
            segments(full).map { fileOf(it.reference!!.resolve()!!) },
        )
        val nested = paths.last { it.text == "Contents" }
        assertEquals(listOf("definition/contents.rt"), resolveAll(nested).map(::fileOf))

        // `marker` before `::{` names the module
        val prefix = paths.first { it.text == "crate::marker" }
        assertTrue(prefix.reference!!.resolve() is RattleModItem)
    }

    fun testRenameRewritesTheDeclarationAndItsUsagesInOtherFiles() {
        val lib = myFixture.addFileToProject(
            "lib.rt",
            """
            pub struct Buffer;
            impl Buffer {
                pub fn new() -> Buffer { Buffer }
            }
            pub struct Other;
            impl Other {
                pub fn new() -> Other { Other }
            }
            """.trimIndent(),
        )
        myFixture.configureByText(
            "user.rt",
            """
            use lib::{Buffer, Other};
            fn build(new: u8) -> Buffer {
                let other = Other::new();
                Buffer::ne<caret>w()
            }
            """.trimIndent(),
        )

        myFixture.renameElementAtCaret("create")

        // only the `new` of `Buffer`: not the one of `Other`, and not the parameter of the same name
        myFixture.checkResult(
            """
            use lib::{Buffer, Other};
            fn build(new: u8) -> Buffer {
                let other = Other::new();
                Buffer::create()
            }
            """.trimIndent(),
        )
        assertEquals(
            """
            pub struct Buffer;
            impl Buffer {
                pub fn create() -> Buffer { Buffer }
            }
            pub struct Other;
            impl Other {
                pub fn new() -> Other { Other }
            }
            """.trimIndent(),
            lib.text,
        )

        // a type is renamed where it is a qualifier and inside the braces of a `use` as well
        val buffer = PsiTreeUtil.findChildOfType(lib, RattleStructItem::class.java)!!
        myFixture.renameElement(buffer, "Chunk")
        myFixture.checkResult(
            """
            use lib::{Chunk, Other};
            fn build(new: u8) -> Chunk {
                let other = Other::new();
                Chunk::create()
            }
            """.trimIndent(),
        )
        assertTrue(lib.text, lib.text.startsWith("pub struct Chunk;\nimpl Chunk {\n    pub fn create() -> Chunk { Chunk }"))
    }

    fun testCompletionOffersTheItemsOfOtherFilesThatMatchWhatIsTyped() {
        myFixture.addFileToProject("lib.rt", "pub fn helper_function() {}\npub const helper_limit: u8 = 1;\npub fn unrelated() {}")
        myFixture.configureByText("user.rt", "fn run() { help<caret> }")

        val lookups = myFixture.completeBasic().map { it.lookupString }
        assertTrue("$lookups", lookups.containsAll(listOf("helper_function", "helper_limit")))
        assertFalse("$lookups", "unrelated" in lookups)
    }

    fun testImportsDecideBetweenItemsOfTheSameName() {
        myFixture.addFileToProject("src/first.rt", "pub struct Config;\npub fn load() -> Config { Config }")
        myFixture.addFileToProject("src/second.rt", "pub struct Config;\npub fn load() -> Config { Config }\npub struct Extra;")
        myFixture.addFileToProject("src/outer/inner.rt", "use super::super::second::Config;\nfn take(config: Config) {}")
        myFixture.addFileToProject("src/outer.rt", "mod inner;")
        val lib = myFixture.addFileToProject(
            "src/lib.rt",
            """
            mod first;
            mod second;
            mod outer;
            use first::Config;
            use crate::second::{Config as Other, load as load_second};
            use second::*;

            fn run(config: Config, other: Other, extra: Extra) {
                load_second();
                self::first::load();
                fn nested() {
                    use crate::second::Config;
                    let inner: Config = Config;
                }
            }
            """.trimIndent(),
        )
        val run = PsiTreeUtil.findChildrenOfType(lib, RattleFnItem::class.java).first { it.name == "run" }
        fun fileOfType(parameter: String): String {
            val type = run.valueParams.first { (it.pat as RattlePatBinding).name == parameter }
                .let { (it.typeRef as RattlePathType).path!! }
            return resolveAll(type).single().containingFile.name
        }

        // an import by name wins over an import by `*`, and both over the other struct of the same name
        assertEquals("first.rt", fileOfType("config"))
        assertEquals("second.rt", fileOfType("other"))
        assertEquals("second.rt", fileOfType("extra"))
        assertEquals("second.rt", targetsIn(run, "load_second").single().containingFile.name)
        assertEquals("first.rt", targetsIn(run, "self::first::load").single().containingFile.name)

        // a `use` in a block is seen in that block only
        val nested = PsiTreeUtil.findChildrenOfType(run, RattleFnItem::class.java).first { it.name == "nested" }
        val inner = PsiTreeUtil.findChildrenOfType(nested, RattleLetStmt::class.java).single()
        assertEquals("second.rt", targetsIn(inner, "Config").single().containingFile.name)

        // `super::super` goes two modules up
        val innerFile = myFixture.psiManager.findFile(myFixture.findFileInTempDir("src/outer/inner.rt"))!!
        val taken = PsiTreeUtil.findChildOfType(innerFile, RattleValueParam::class.java)!!
        assertEquals("second.rt", targetsIn(taken, "Config").single().containingFile.name)
    }

    fun testLibrariesAreFoundByTheNameOfTheirBuildRuleAndThePreludeIsSeenEverywhere() {
        myFixture.addFileToProject("std/src/lib.rt", "pub mod prelude;\npub mod option;")
        myFixture.addFileToProject("std/src/prelude.rt", "pub use crate::option::Maybe::{self, Just, Nothing};")
        myFixture.addFileToProject("std/src/option.rt", "pub enum Maybe<T> { Just(T), Nothing }")
        myFixture.addFileToProject("stores/disk/BUILD.bazel", "rattle_library(\n    name = \"disk_store\",\n)\n")
        myFixture.addFileToProject("stores/disk/src/lib.rt", "pub struct Store;\nimpl Store { pub fn open() -> Store { Store } }")
        myFixture.addFileToProject("stores/memory/src/lib.rt", "pub struct Store;")
        val app = myFixture.addFileToProject(
            "app/src/main.rt",
            """
            use disk_store::Store;
            fn main() -> Maybe<Store> {
                let kept = memory::Store;
                Just(Store::open())
            }
            """.trimIndent(),
        )

        // `disk_store` is the name in the BUILD file; `memory` is the name of a directory with no BUILD file
        val imported = PsiTreeUtil.findChildrenOfType(app, RattlePath::class.java).first { it.text == "disk_store::Store" }
        assertEquals("/src/stores/disk/src/lib.rt", (imported.qualifier!!.reference!!.resolve() as RattleFile).virtualFile.path)
        assertTrue(imported.reference!!.isReferenceTo(imported.reference!!.resolve()!!))
        assertEquals("/src/stores/disk/src/lib.rt", targets(app, "Store::open").single().containingFile.virtualFile.path)
        assertEquals("/src/stores/memory/src/lib.rt", targets(app, "memory::Store").single().containingFile.virtualFile.path)
        // nothing imports `Maybe` and `Just`: they come from the prelude of `std`
        assertTrue(targets(app, "Maybe").single() is RattleEnumItem)
        assertEquals("Just", (targets(app, "Just").single() as RattleEnumVariant).name)
    }

    fun testMethodsAndFieldsAreFoundThroughTheTypeOfTheReceiver() {
        val file = myFixture.configureByText(
            "types.rt",
            """
            pub enum Maybe<T> { Just(T), Nothing }
            pub struct List<T> { items: T }
            impl<T> List<T> {
                pub fn new() -> Self { List { items: make() } }
                pub fn first(&self) -> Maybe<T> { Maybe::Nothing }
                pub fn len(&self) -> usize { 0 }
            }
            pub struct Handle<T> { inner: T }
            impl<T> Deref for Handle<T> {
                type Target = T;
            }
            pub trait Shape {
                fn area(&self) -> usize;
                fn len(&self) -> usize { 1 }
            }
            pub struct Buffer { bytes: List<u8>, size: usize }
            impl Buffer {
                pub fn new() -> Buffer { Buffer { bytes: List::new(), size: 0 } }
                pub fn len(&self) -> usize { self.bytes.len() }
                pub fn pair(&self) -> (Buffer, List<Buffer>) { (Buffer::new(), List::new()) }
            }
            impl usize {
                pub fn min(self, other: usize) -> usize { self }
            }

            #[derive(Clone, Shape)]
            pub struct Derived;
            pub trait Named { fn name(&self) -> usize; }
            impl<T: Shape> Named for T { fn name(&self) -> usize { 0 } }
            fn derived(it: Derived) -> usize { it.area() + it.name() }

            fn calls<S: Shape>(shape: S, held: Handle<Buffer>, all: &List<Buffer>, maybe: Maybe<Buffer>, raw: &[Buffer]) -> usize {
                let buffer = Buffer::new();
                let (left, right) = (Buffer::new(), all);
                let (first, rest) = buffer.pair();
                let by_type: List<Buffer> = make();
                let closure = |each: &Buffer| each.len();
                if let Maybe::Just(found) = all.first() {
                    return found.len();
                }
                for item in all {
                    item.len();
                }
                match maybe {
                    Maybe::Just(inner) => inner.len(),
                    whole => whole.len(),
                }
                shape.len() + held.len() + held.size + buffer.bytes.len() + left.len() + right.len()
                    + first.len() + rest.len() + by_type.len() + buffer.len().min(1usize.min(2)) + unknown().len()
            }
            """.trimIndent(),
        )
        val calls = PsiTreeUtil.findChildrenOfType(file, RattleFnItem::class.java).first { it.name == "calls" }
        fun owner(method: PsiElement): String {
            val holder = PsiTreeUtil.getParentOfType(method, RattleImplItem::class.java, RattleTraitItem::class.java)
            return (holder as? RattleImplItem)?.targetName ?: (holder as RattleTraitItem).name!!
        }

        /** The types whose `name` the call `receiver.name` means, for every such call in `calls`. */
        fun ownersOf(receiver: String, name: String = "len"): List<String> =
            PsiTreeUtil.findChildrenOfType(calls, RattleMethodCallExpr::class.java)
                .filter { it.methodName == name && it.receiver?.text.orEmpty().endsWith(receiver) }
                .map { call -> resolveAll(call).joinToString("|") { owner(it) } }

        assertEquals(listOf("Buffer"), ownersOf("each"))       // the written type of a closure parameter
        assertEquals(listOf("Buffer"), ownersOf("found"))      // `T` of `Maybe<T>`, taken out by a pattern
        assertEquals(listOf("Buffer"), ownersOf("item"))       // what a `for` loop gives
        assertEquals(listOf("Buffer"), ownersOf("inner"))      // the variant of the value that is matched
        // `Maybe` has no `len`. The one of the trait is offered, but nothing says that `Maybe` is a `Shape`.
        assertEquals(listOf("Shape"), ownersOf("whole"))
        val ofWhole = PsiTreeUtil.findChildrenOfType(calls, RattleMethodCallExpr::class.java)
            .first { it.methodName == "len" && it.receiver?.text == "whole" }
        assertFalse(ofWhole.reference!!.isReferenceTo(resolveAll(ofWhole).single()))
        assertEquals(listOf("Shape"), ownersOf("shape"))       // the bound of a type parameter
        assertEquals(listOf("Buffer"), ownersOf("held"))       // through `type Target` of `Deref`
        assertEquals(listOf("List"), ownersOf("bytes"))        // the type of a field
        assertEquals(listOf("Buffer"), ownersOf("left"))       // a part of a tuple that is written out
        assertEquals(listOf("List"), ownersOf("right"))
        assertEquals(listOf("Buffer"), ownersOf("first"))      // a part of a tuple that a method returns
        assertEquals(listOf("List"), ownersOf("rest"))
        assertEquals(listOf("List"), ownersOf("by_type"))      // the written type of a `let`
        assertEquals(listOf("usize"), ownersOf(")", "min").take(1)) // the return type of `len`
        assertEquals(listOf("usize"), ownersOf("1usize", "min"))    // a literal with a suffix

        // a derive gives the methods of its trait, and `impl<T> Named for T` gives `name` to every type
        val derived = PsiTreeUtil.findChildrenOfType(file, RattleFnItem::class.java).first { it.name == "derived" }
        for (name in listOf("area", "name")) {
            val call = PsiTreeUtil.findChildrenOfType(derived, RattleMethodCallExpr::class.java).first { it.methodName == name }
            assertTrue(name, call.reference!!.isReferenceTo(resolveAll(call).first()))
        }

        // a field through `Deref`
        val size = PsiTreeUtil.findChildrenOfType(calls, RattleFieldExpr::class.java).first { it.fieldName == "size" }
        assertEquals("Buffer", (resolveAll(size).single() as RattleFieldDecl).owner?.let { (it as RattleStructItem).name })
    }

    fun testAGuessByNameIsOfferedButIsNotCountedAsAUsage() {
        val file = myFixture.configureByText(
            "guess.rt",
            """
            struct Buffer;
            impl Buffer {
                fn len(&self) -> usize { 0 }
                fn flush(&self) {}
            }
            struct Queue;
            impl Queue {
                fn len(&self) -> usize { 0 }
            }
            fn run() {
                let unknown = make();
                unknown.len();
                unknown.flush();
            }
            """.trimIndent(),
        )
        val methods = PsiTreeUtil.findChildrenOfType(file, RattleFnItem::class.java).filter { it.parent?.parent is RattleImplItem }
        val len = PsiTreeUtil.findChildrenOfType(file, RattleMethodCallExpr::class.java).first { it.methodName == "len" }
        val flush = PsiTreeUtil.findChildrenOfType(file, RattleMethodCallExpr::class.java).first { it.methodName == "flush" }

        // the type of `unknown` is not known: both `len` are offered, and neither gets a usage
        assertEquals(methods.filter { it.name == "len" }, resolveAll(len))
        assertTrue(methods.filter { it.name == "len" }.none { len.reference!!.isReferenceTo(it) })
        // a single method has the name `flush`, so the call is its usage
        assertTrue(flush.reference!!.isReferenceTo(methods.single { it.name == "flush" }))
    }

    fun testCompletionOffersTheLocalsThatAreInScope() {
        myFixture.configureByText(
            "locals.rt",
            """
            fn other(hidden_parameter: u8) {}
            fn run<Element>(first_parameter: u8) {
                let (left_part, right_part) = split();
                if let Some(inner_value) = find() {
                    <caret>
                }
                let later_value = 1;
            }
            """.trimIndent(),
        )

        val lookups = myFixture.completeBasic().map { it.lookupString }
        assertTrue("$lookups", lookups.containsAll(listOf("first_parameter", "left_part", "right_part", "inner_value", "Element")))
        // declared after the caret, and in another function
        assertFalse("$lookups", "later_value" in lookups)
        assertFalse("$lookups", "hidden_parameter" in lookups)
    }

    fun testPointerTypesTypeArgumentsOfCallsAndPatternsOfMatchesAreRead() {
        // the macro is expanded, so the crate has to have it: the library's `matches!`
        myFixture.addFileToProject(
            "src/lib.rt",
            """
            macro_rules! matches {
                (${'$'}value:expr, ${'$'}pattern:pat ${'$'}(if ${'$'}guard:expr)? ${'$'}(,)?) => {
                    match ${'$'}value { ${'$'}pattern ${'$'}(if ${'$'}guard)? => true, _ => false }
                };
            }
            mod store;
            mod user;
            """.trimIndent(),
        )
        myFixture.addFileToProject("src/store.rt", "pub struct Buffer;\nimpl Buffer { pub fn new() -> Buffer { Buffer } }")
        val file = myFixture.addFileToProject(
            "src/user.rt",
            """
            use crate::store::Buffer as B;

            fn null<T>() -> *const T { 0 as *const T }
            fn size_of<T>() -> usize { 0 }
            fn sized() -> usize { size_of::<u8>() }
            fn borrowed(place: u8) -> *const u8 { &raw const place }
            fn is_big(kind: Kind) -> bool { matches!(kind, Kind::Sized(inner) if inner.is_big()) }
            fn build() -> B { B::new() }
            """.trimIndent(),
        )
        val functions = PsiTreeUtil.findChildrenOfType(file, RattleFnItem::class.java).toList()

        // `const` of `*const T` does not start a constant that swallows what follows it
        assertEquals(listOf("null", "size_of", "sized", "borrowed", "is_big", "build"), functions.map { it.name })
        assertTrue(functions.all { it.parent == file })
        // `::<u8>` gives type arguments; it does not make `size_of` a module
        assertEquals(listOf(functions[1]), targetsIn(functions[2], "size_of"))
        // `raw` of `&raw const` is not a name, and `place` after it is the parameter
        assertEquals(listOf("u8", "u8", "place"), PsiTreeUtil.findChildrenOfType(functions[3], RattlePath::class.java).map { it.text })
        assertTrue((targetsIn(functions[3].lastChild, "place").single() as RattlePatBinding).isParameter)
        assertTrue(PsiTreeUtil.findChildOfType(functions[3], RattleBorrowExpr::class.java)!!.isRaw)
        // the pattern of `matches!` binds `inner` for its guard
        assertTrue(targetsIn(functions[4], "inner").single() is RattlePatBinding)
        // a name that an import gives leads to what is imported
        assertEquals(listOf("store.rt", "store.rt"), listOf("B", "B::new").map { targetsIn(functions[5], it).single().containingFile.name })
    }

    private fun impls(file: PsiFile): List<RattleImplItem> =
        PsiTreeUtil.findChildrenOfType(file, RattleImplItem::class.java).toList()

    /** What the last segment of the first path with this text refers to. */
    private fun targets(file: PsiFile, pathText: String): List<PsiElement> = targetsIn(file, pathText)

    /** The first path with this text in [scope], or else the first method call or field access of that name. */
    private fun targetsIn(scope: PsiElement, pathText: String): List<PsiElement> {
        val path = PsiTreeUtil.findChildrenOfType(scope, RattlePath::class.java)
            .firstOrNull { it.text == pathText || names(it) == pathText }
        if (path != null) return resolveAll(path)
        val member = PsiTreeUtil.findChildrenOfType(scope, RattleExpr::class.java).firstOrNull {
            (it as? RattleMethodCallExpr)?.methodName == pathText || (it as? RattleFieldExpr)?.fieldName == pathText
        }
        if (member != null) return resolveAll(member)
        // the arguments of a macro call are tokens: the last one with this text, which is a use of the name
        val token = PsiTreeUtil.findChildrenOfType(scope, RattleTokenTree::class.java).flatMap { tree -> tree.children.toList() + generateSequence(tree.firstChild) { it.nextSibling } }
            .last { it.firstChild == null && it.text == pathText }
        val reference = token.containingFile.findReferenceAt(token.textRange.startOffset) as PsiPolyVariantReference
        return reference.multiResolve(false).mapNotNull { it.element }
    }

    private fun resolveAll(element: PsiElement): List<PsiElement> =
        (element.reference as PsiPolyVariantReference).multiResolve(false).mapNotNull { it.element }

    /** The names of a path without its generic arguments: `Maybe` for `Maybe<Store>`. */
    private fun names(path: RattlePath): String = segments(path).joinToString("::") { it.referenceName.orEmpty() }

    /** The segments of a path from the first to the last: `a`, `a::b`, `a::b::c`. */
    private fun segments(path: RattlePath): List<RattlePath> = generateSequence(path) { it.qualifier }.toList().asReversed()
}
