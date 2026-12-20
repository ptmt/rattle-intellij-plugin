package com.anthropic.rattle.ide.rattle.types.psi

import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.rattle.types.RattleTypeInference
import com.anthropic.rattle.ide.rattle.types.Ty
import com.anthropic.rattle.ide.rattle.types.testing.MINI_CORE
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiPolyVariantReference
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/**
 * Tests of inference on real syntax. The code of a test is a binary crate that depends on a miniature `core`,
 * and says what it expects under the code that it is about:
 *
 * ```
 * let v = Vec::new();
 *   //^ Vec<u8>
 * v.push(1u8);
 * //^ => Vec<T, A>::push
 * ```
 *
 * `//^ type` is the type of the expression or of the binding above the caret, and `//^ => target` is what
 * the method, the field or the path above the caret resolves to, through the reference of the IDE; a
 * target that the reference only guesses is marked `(a guess)`. On a line of its own code, the same is said
 * after the expression: `first(&point)/*: u64*/` is the type of the smallest expression or binding that ends
 * there, and `point.area/*=> Area::area*/()` is what the name that ends there resolves to.
 */
abstract class RattleInferenceTestCase : BasePlatformTestCase() {
    /** The miniature library: the headers of [MINI_CORE], which are those of the real one, as a crate named `core`. */
    protected fun addLibrary(withMacros: Boolean = true) {
        myFixture.addFileToProject("library/core/BUILD.bazel", "rattle_library(name = \"core\", uses_core = False)")
        val text = if (withMacros) MINI_CORE + MACROS + PRELUDE.replace("// macros", MACRO_EXPORTS) else MINI_CORE + PRELUDE
        val library = myFixture.addFileToProject("library/core/src/lib.rt", text)
        val errors = PsiTreeUtil.findChildrenOfType(library, PsiErrorElement::class.java)
        assertTrue("the library does not parse: " + errors.take(3).map { it.errorDescription + " at " + it.textOffset }, errors.isEmpty())
    }

    /** Makes the code the root of a binary crate beside the library, and checks every marker in it. */
    protected fun check(code: String, withLibrary: Boolean = true, dialect: String? = null, withMacros: Boolean = true): PsiFile {
        if (withLibrary) addLibrary(withMacros)
        myFixture.addFileToProject("app/BUILD.bazel", "rattle_binary(name = \"app\")")
        val text = (if (dialect != null) "#![dialect($dialect)]\n" else "") + code.trimIndent()
        val file = myFixture.addFileToProject("app/src/main.rt", text)
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        checkMarkers(file)
        return file
    }

    protected fun checkMarkers(file: PsiFile) {
        val text = file.text
        val failures = ArrayList<String>()
        var lineStart = 0
        var previousStart = 0
        var count = 0
        for (line in text.split('\n')) {
            val marker = MARKER.find(line)
            if (marker != null) {
                count++
                val offset = previousStart + marker.groups[1]!!.range.first
                val expected = marker.groupValues[2].trim()
                val actual = describeAt(file, offset, expected.startsWith("=>"))
                if (actual != expected) failures.add("line ${text.substring(0, lineStart).count { it == '\n' }}: expected `$expected`, found `$actual`")
            } else {
                previousStart = lineStart
            }
            lineStart += line.length + 1
        }
        for (marker in INLINE.findAll(text)) {
            count++
            var offset = marker.range.first - 1
            while (offset > 0 && text[offset].isWhitespace()) offset--
            val isResolution = marker.groupValues[1] == "=>"
            val expected = (if (isResolution) "=> " else "") + marker.groupValues[2].trim()
            val actual = describeAt(file, offset, isResolution, smallest = true)
            if (actual != expected) failures.add("line ${text.substring(0, offset).count { it == '\n' }}: expected `$expected`, found `$actual`")
        }
        assertTrue("no markers in the code", count > 0)
        assertTrue(failures.joinToString("\n", prefix = "\n"), failures.isEmpty())
    }

    private fun describeAt(file: PsiFile, offset: Int, isResolution: Boolean, smallest: Boolean = false): String {
        val leaf = file.findElementAt(offset) ?: return "nothing at the caret"
        if (isResolution) return "=> " + resolutionAt(leaf)
        var element: PsiElement? = leaf
        while (element != null && element !is RattleExpr && element !is RattlePatBinding && element !is RattleSelfParam) element = element.parent
        // A path is an expression of its own name; `a.b` at `b` is the whole access, which is what ends there.
        val end = if (element is RattlePatBinding) element.nameIdentifier?.textRange?.endOffset else element?.textRange?.endOffset
        if (smallest && end != leaf.textRange.endOffset) return "no expression ends at the marker"
        return when (element) {
            is RattlePatBinding, is RattleSelfParam -> render(RattleTypeInference.inferenceOf(element)?.typeOfBinding(element), element)
            is RattleExpr -> render(RattleTypeInference.inferenceOf(element)?.typeOf(element), element)
            else -> "no expression at the caret"
        }
    }

    protected fun render(ty: Ty?, place: PsiElement): String = if (ty == null) "nothing" else RattleTypeInference.render(ty, place)

    private fun resolutionAt(leaf: PsiElement): String {
        // A name among the arguments of a macro call is a token with a reference of its own.
        val reference = leaf.containingFile.findReferenceAt(leaf.textRange.startOffset) as? PsiPolyVariantReference ?: return "no reference"
        val targets = reference.multiResolve(false).mapNotNull { it.element }
        if (targets.isEmpty()) return "unresolved"
        return targets.joinToString(" | ") { describe(it) } + if (reference.isReferenceTo(targets.first())) "" else " (a guess)"
    }

    /** `Type::name` for a member of an impl, `<Type as Trait>::name` for one of a trait's impl, `Trait::name`, `Type.field`. */
    protected fun describe(element: PsiElement): String {
        val name = (element as? RattleNamedElement)?.name ?: (element as? RattleTupleField)?.index?.toString() ?: element.text.take(20)
        if (element is RattleFieldDecl || element is RattleTupleField) {
            val owner = PsiTreeUtil.getParentOfType(element, RattleStructItem::class.java, RattleEnumVariant::class.java)
            return "${(owner as? RattleNamedElement)?.name}.$name"
        }
        if (element is RattleEnumVariant) return "${element.enumItem?.name}::$name"
        return when (val holder = PsiTreeUtil.getParentOfType(element, RattleImplItem::class.java, RattleTraitItem::class.java)) {
            is RattleImplItem -> {
                val type = holder.typeRef?.text
                (holder.traitRef?.text?.let { "<$type as $it>" } ?: type) + "::" + name
            }
            is RattleTraitItem -> "${holder.name}::$name"
            else -> name
        }
    }

    /**
     * The expressions of the bodies of [file] whose type is not known in full, as `function: text: type`.
     * A test of code that the compiler accepts expects none, or names those that it knows are beyond it.
     */
    protected fun unknowns(file: PsiFile): List<String> {
        val found = ArrayList<String>()
        for (function in PsiTreeUtil.findChildrenOfType(file, RattleFnItem::class.java)) {
            val body = function.block ?: continue
            val result = RattleTypeInference.inferenceOf(body) ?: continue
            for (expr in PsiTreeUtil.findChildrenOfType(body, RattleExpr::class.java)) {
                if (RattleInferenceCache.ownerOf(expr) != function) continue
                val rendered = render(result.typeOf(expr), expr)
                if (rendered == "nothing" || rendered.contains("{unknown}")) found.add("${function.name}: ${expr.text.take(60)}: $rendered")
            }
        }
        return found
    }

    protected fun assertAllKnown(file: PsiFile, vararg except: String) {
        val left = unknowns(file).filter { line -> except.none { line.startsWith(it) } }
        assertTrue(left.joinToString("\n", prefix = "types that are not known:\n"), left.isEmpty())
    }

    protected fun <T : PsiElement> find(file: PsiFile, type: Class<T>, predicate: (T) -> Boolean): T =
        PsiTreeUtil.findChildrenOfType(file, type).first(predicate)

    private companion object {
        /**
         * The prelude of the miniature: what `library/core/src/prelude.rt` exports of the items that the
         * miniature has, and `Box`, `String`, `ToString` and `Vec`, which the prelude of `std` adds. Any
         * other name of the library has to be imported, as in real code.
         */
        const val PRELUDE = """
#[lang = "prelude"]
pub mod prelude {
    pub use crate::Clone;
    pub use crate::{Eq, Ord, PartialEq, PartialOrd};
    pub use crate::{AsRef, AsSlice, AsStr, From, Into, TryFrom};
    pub use crate::Default;
    pub use crate::Future;
    pub use crate::IntoFuture;
    pub use crate::{FromIterator, IntoIterator, Iterator};
    pub use crate::{Copy, Send, Sync, Unconditional, Unpin};
    pub use crate::{Drop, Fn, FnMut, FnOnce};
    pub use crate::Option::{self, None, Some};
    pub use crate::Result::{self, Err, Ok};
    pub use crate::{Box, String, ToString, Vec};
    // macros
}
"""

        const val MACRO_EXPORTS = "pub use crate::{assert, assert_eq, matches, panic, println, vec};"

        /**
         * The macros of the library that the tests call, as `library/core/src/macros.rt` and
         * `library/std/src/{macros,vec}.rt` define them, and what their expansions name: `abort`, the
         * printer that `builtin # print_nl` writes calls of, and the function behind `vec![a, b]`.
         */
        const val MACROS = """
pub fn abort() -> !;

#[macro_export]
macro_rules! check_format {
    () => { () };
    (${'$'}template:expr ${'$'}(, ${'$'}argument:expr)* ${'$'}(,)?) => { builtin # check_format };
}

#[macro_export]
macro_rules! panic {
    (${'$'}(${'$'}message:tt)*) => {{
        ${'$'}crate::check_format!(${'$'}(${'$'}message)*);
        ${'$'}crate::abort()
    }};
}

#[macro_export]
macro_rules! assert {
    (${'$'}condition:expr ${'$'}(, ${'$'}(${'$'}message:tt)*)?) => {
        if ${'$'}condition {} else { ${'$'}crate::panic!(${'$'}(${'$'}(${'$'}message)*)?) }
    };
}

#[macro_export]
macro_rules! assert_eq {
    (${'$'}left:expr, ${'$'}right:expr ${'$'}(, ${'$'}(${'$'}message:tt)*)?) => { ${'$'}crate::assert!(${'$'}left == ${'$'}right ${'$'}(, ${'$'}(${'$'}message)*)?) };
}

#[macro_export]
macro_rules! matches {
    (${'$'}value:expr, ${'$'}pattern:pat ${'$'}(if ${'$'}guard:expr)? ${'$'}(,)?) => {
        match ${'$'}value {
            ${'$'}pattern ${'$'}(if ${'$'}guard)? => true,
            _ => false,
        }
    };
}

pub mod printing {
    pub struct Printer { column: usize }
    impl Printer {
        pub fn print(&mut self);
        pub fn display<T>(&mut self, value: &T, after: &str) -> &mut Printer;
        pub fn debug<T>(&mut self, value: &T, after: &str) -> &mut Printer;
    }
    pub mod output {
        pub use crate::Option;
        pub struct Arguments;
        impl Arguments {
            pub fn begin<'a>(room: &'a mut Option<super::Printer>, start: &str) -> &'a mut super::Printer;
        }
    }
}

#[macro_export]
macro_rules! to_output_nl {
    (${'$'}template:expr ${'$'}(, ${'$'}argument:expr)* ${'$'}(,)?) => { builtin # print_nl ${'$'}crate::printing::output };
}

#[macro_export]
macro_rules! println {
    (${'$'}(${'$'}input:tt)*) => {{ ${'$'}crate::to_output_nl!(${'$'}(${'$'}input)*); }};
}

pub fn from_array<T, const N: usize>(array: [T; N]) -> Vec<T>;

#[macro_export]
macro_rules! vec {
    () => { ${'$'}crate::Vec::new() };
    (${'$'}(${'$'}element:expr),+ ${'$'}(,)?) => { ${'$'}crate::from_array([${'$'}(${'$'}element),+]) };
}
"""

        val MARKER = Regex("""^\s*//(\^)(.*)$""")
        val INLINE = Regex("""/\*(:|=>)(.*?)\*/""")
    }
}
