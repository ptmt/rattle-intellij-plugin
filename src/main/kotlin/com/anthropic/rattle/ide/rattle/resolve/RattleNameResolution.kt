package com.anthropic.rattle.ide.rattle.resolve

import com.anthropic.rattle.ide.rattle.crates.RattleCrate
import com.anthropic.rattle.ide.rattle.psi.RattleExpr
import com.anthropic.rattle.ide.rattle.psi.RattleFile
import com.anthropic.rattle.ide.rattle.psi.RattleImplItem
import com.anthropic.rattle.ide.rattle.psi.RattleItem
import com.anthropic.rattle.ide.rattle.psi.RattleMacroCall
import com.anthropic.rattle.ide.rattle.psi.RattlePat
import com.anthropic.rattle.ide.rattle.psi.RattlePatBinding
import com.anthropic.rattle.ide.rattle.psi.RattlePath
import com.anthropic.rattle.ide.rattle.psi.RattleStmt
import com.anthropic.rattle.ide.rattle.psi.RattleTraitItem
import com.anthropic.rattle.ide.rattle.psi.RattleTypeRef
import com.intellij.openapi.util.ModificationTracker
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement

/**
 * What name resolution answers to the rest of the plugin: to references, to completion, and to the type side
 * (the lowering of declarations to types and the inference of bodies, package `types`).
 *
 * Name resolution knows the modules of a crate, their items, imports and preludes, the lexical scopes of a body,
 * and what macro calls expand to. It does not know types: a name that is a member of a type (`Vec::new`,
 * `Self::Item`, `T::default`, a method after `.`, a field) is left to the type side, see
 * [RattlePathResolution.TypeRelative].
 *
 * Every answer may hold PSI of a macro expansion: an element of a file that is not physical, whose
 * `containingFile.context` is the macro call. Call all of it in a read action.
 */
interface RattleNameResolution {
    /**
     * What the last segment of [path] names, by names alone. The place of the path tells what is looked for
     * (a type, a value, a pattern, a trait of a bound or an impl, a macro, a module of an import or a visibility).
     */
    fun resolvePath(path: RattlePath): RattlePathResolution

    /**
     * The constant, static, unit struct or unit variant that a lone name in a pattern stands for, or null if
     * the name is a new binding. `None` in `match x { None => .. }` is such a name.
     */
    fun constantNamedBy(binding: RattlePatBinding): PsiElement?

    /**
     * The traits whose methods may be called by name at [place]: those that a scope around the place names
     * (an item, an import also `as _`, a glob, a prelude) and the trait or impl of a trait that holds the place.
     * With [memberName], an implementation may answer only the traits that declare a member of that name.
     */
    fun traitsInScope(place: PsiElement, memberName: String? = null): Collection<RattleTraitItem>

    /** Whether code at [place] may name [declaration], by the visibility of the declaration. True when unsure. */
    fun isVisible(declaration: PsiElement, place: PsiElement): Boolean

    /**
     * The crate whose module tree holds [element]. For an element of a macro expansion it is the crate of the
     * call. Null for a file that no crate reaches.
     */
    fun crateOf(element: PsiElement): RattleCrate?

    /**
     * The `impl` blocks of [crate] itself, not of its dependencies: those of its modules, and those that macro
     * calls and derives write. Impl blocks inside function bodies are not listed.
     */
    fun implsOf(crate: RattleCrate): Collection<RattleImplItem>

    /**
     * The item marked `#[lang = "name"]` (a struct, enum, trait, function, impl or module) that [crate] sees:
     * its own or one of a crate that it depends on, directly or not. With a null crate, any such item of the
     * project.
     */
    fun langItem(name: String, crate: RattleCrate?): PsiElement?

    /**
     * The members of an `impl`, a `trait` or an `extern` block: the items written in its braces and the items
     * that macro calls among them expand to, in the order of the text.
     */
    fun membersOf(owner: PsiElement): List<RattleItem>

    /**
     * The named impls (`impl Ord for Point as ByX`) that the module of [place] brings with a private `use` that
     * is not a glob. Such an impl takes the place of the default one in that module.
     */
    fun importedNamedImpls(place: PsiElement): Collection<RattleImplItem>

    /** What [call] expands to, or null if its macro is not found or the expansion fails. */
    fun expansionOf(call: RattleMacroCall): RattleMacroExpansion?

    /**
     * Changes when the declarations of the project may have changed: a `.rt` file changed anywhere but inside
     * the body of a function, or a file or a crate was added or removed. A cache of signatures, impls or module
     * scopes depends on it; a cache of what is inside one body depends on the PSI of that body as well.
     */
    val structureTracker: ModificationTracker

    /**
     * What a path that is given as text means as the name of a type or a trait, seen from the scope of [place]:
     * `VecSlice`, `crate::slices::VecSlice`. The arguments of an attribute are tokens and no path, so the path of
     * `#[slice_form(VecSlice)]`, `#[str_form(..)]` or `#[dyn_form(..)]` is asked for this way, with the item that
     * carries the attribute as [place]. A text that is no path of plain names is unresolved.
     */
    fun resolvePathText(path: String, place: PsiElement): RattlePathResolution
}

/** The answer of [RattleNameResolution.resolvePath]. */
sealed interface RattlePathResolution {
    /**
     * The declarations that the segment names: one, or several if the code is ambiguous or declares the name
     * more than once (`cfg` alternatives). A target is an item, a variant, a module (a `RattleModItem`, or the
     * root `RattleFile` of a crate), a binding or `self` parameter, a generic parameter, a macro definition, or
     * a member of a trait when the qualifier names the trait (`Iterator::next`, `<T as Iterator>::Item`).
     * An import is followed to what it brings; it is never a target.
     */
    class Resolved(val targets: List<PsiElement>) : RattlePathResolution {
        val single: PsiElement? get() = targets.singleOrNull()
    }

    /** A type that has no declaration: `u8`, `bool`, `char`, `str`, `f64` and the like. */
    class Primitive(val name: String) : RattlePathResolution

    /** `Self` as a type. [owner] is the `RattleImplItem` or `RattleTraitItem` that holds the path. */
    class SelfType(val owner: PsiElement) : RattlePathResolution

    /**
     * The segment is a member of a type, so only types can tell what it is. The qualifier is `<T>` or
     * `<T as Trait>` with a type that is not known by name, or names a struct, an enum (and the segment is not
     * one of its variants), a type alias, a type parameter, a primitive type, `Self`, or is itself type-relative.
     */
    data object TypeRelative : RattlePathResolution

    /** Nothing of that name is seen. */
    data object Unresolved : RattlePathResolution
}

/**
 * The code that a macro call expands to, as PSI. The [file] is not physical and its `context` is [call], so a
 * walk of scopes that leaves the file goes on in the code around the call. Which of the lists is filled depends
 * on where the call stands.
 */
interface RattleMacroExpansion {
    val call: RattleMacroCall

    /** The `RattleMacroDef` that was expanded, or null for a macro that is built into the compiler. */
    val definition: PsiElement?

    val file: RattleFile

    /** For a call among items: the items. Calls among them are not expanded here; ask for each. */
    val items: List<RattleItem>

    /** For a call that is a statement: the statements, items among them, without a value at the end. */
    val statements: List<RattleStmt>

    /** For a call that is an expression: the expression. For a call that is a statement: its last value, if it has one. */
    val expr: RattleExpr?

    /** For a call in the place of a type. */
    val typeRef: RattleTypeRef?

    /** For a call in the place of a pattern. */
    val pat: RattlePat?

    /**
     * The elements of the expansion that the text at [offsetInCall] (an offset in the file of the call, inside
     * the arguments) was copied to; empty if that text is not in the expansion.
     */
    fun expandedElementsAt(offsetInCall: Int): List<PsiElement>

    /** The range in the file of the call that [element] of the expansion was copied from, or null if the macro wrote it. */
    fun sourceRangeOf(element: PsiElement): TextRange?
}
