package com.anthropic.rattle.ide.rattle.navigation

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.rattle.resolve.RattleResolver
import com.anthropic.rattle.ide.rattle.resolve.RattleScopes
import com.anthropic.rattle.ide.rattle.resolve.Resolution
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementResolveResult
import com.intellij.psi.PsiPolyVariantReference
import com.intellij.psi.PsiReferenceBase
import com.intellij.psi.ResolveResult

/** A reference whose targets come from the resolver, with how sure it is of them. */
abstract class RattleReferenceBase<T : PsiElement>(element: T, range: TextRange, soft: Boolean = false) :
    PsiReferenceBase<T>(element, range, soft), PsiPolyVariantReference {

    internal abstract fun resolution(): Resolution

    override fun multiResolve(incompleteCode: Boolean): Array<ResolveResult> =
        resolution().targets.map(::PsiElementResolveResult).toTypedArray()

    override fun resolve(): PsiElement? = resolution().targets.firstOrNull()

    /**
     * Navigation offers every candidate, but a usage is counted only where the text tells which declaration is
     * meant, or where a single declaration has the name.
     */
    override fun isReferenceTo(target: PsiElement): Boolean {
        val resolution = resolution()
        if (!resolution.isReliable) return false
        val manager = element.manager
        return resolution.targets.any { manager.areElementsEquivalent(it, target) }
    }

    override fun getVariants(): Array<Any> = emptyArray()
}

/** The range of [name] inside [holder], which is the element of a reference or holds its name deeper down. */
internal fun rangeIn(holder: PsiElement, name: PsiElement?): TextRange =
    name?.textRange?.shiftLeft(holder.textRange.startOffset) ?: TextRange(0, holder.textLength)

/** The reference of one segment of a path: `Buffer` of `Buffer::new` in one path, `new` in the path around it. */
class RattleReference(element: RattlePath) :
    RattleReferenceBase<RattlePath>(element, rangeIn(element, element.referenceNameElement)) {

    override fun resolution(): Resolution = RattleResolver.resolve(element)

    /**
     * Renames the segment: `new` of `Buffer::new` becomes `create`, `Buffer` stays. A shorthand keeps the name
     * of its field: `Definition { origin }` becomes `Definition { origin: source }`.
     */
    override fun handleElementRename(newElementName: String): PsiElement {
        val name = element.referenceNameElement ?: return element
        if (name.node.elementType != RattleTokenTypes.IDENTIFIER) return element
        val identifier = RattlePsiFactory(element.project).createIdentifier(newElementName) ?: return element
        val value = element.parent as? RattlePathExpr
        val field = value?.parent as? RattleStructLiteralField
        if (field != null && field.isShorthand && name.text != newElementName) {
            RattlePsiFactory(element.project).insertFieldName(value, name.text)
        }
        name.replace(identifier)
        return element
    }

    companion object {
        /** The parameters, bindings and generic parameters that code at [position] can name. */
        fun findVisibleLocals(position: PsiElement): List<RattleNamedElement> = RattleResolver.localsVisibleAt(position)

        fun findNamedElements(file: RattleFile, name: String? = null): List<RattleNamedElement> =
            RattleResolver.itemsInFile(file, name)

        fun findProjectNamedElements(project: Project, name: String? = null): List<RattleNamedElement> =
            RattleResolver.itemsInProject(project, name)
    }
}

/**
 * The method of `receiver.name(...)` or the field of `receiver.name`, resolved from the inferred receiver
 * type (falling back to a by-name guess when the receiver type is unknown).
 */
class RattleMemberReference(element: PsiElement) :
    RattleReferenceBase<PsiElement>(element, rangeIn(element, memberName(element))) {

    override fun resolution(): Resolution = RattleResolver.resolveMember(element)

    override fun handleElementRename(newElementName: String): PsiElement {
        val name = memberName(element) ?: return element
        RattlePsiFactory(element.project).createIdentifier(newElementName)?.let { name.replace(it) }
        return element
    }

    private companion object {
        fun memberName(element: PsiElement): PsiElement? = when (element) {
            is RattleMethodCallExpr -> element.nameIdentifier
            is RattleFieldExpr -> element.fieldNameElement
            else -> null
        }
    }
}

/**
 * The field that a name names in a struct literal or a struct pattern: `kind` of `Frame { kind: Kind::Plain }`,
 * and `origin` of `Frame { origin }`. In the shorthand the one word is both the field and a local of the same
 * name; the local has a reference of its own, on the path or the binding inside.
 *
 * When the field of a shorthand is renamed, the local keeps its name and the word becomes `source: origin`.
 */
class RattleFieldReference(element: PsiElement) :
    RattleReferenceBase<PsiElement>(element, rangeIn(element, fieldName(element)), isShorthand(element)) {

    override fun resolution(): Resolution = RattleResolver.resolveField(element)

    override fun handleElementRename(newElementName: String): PsiElement {
        val factory = RattlePsiFactory(element.project)
        if (isShorthand(element)) {
            val value = (element as? RattleStructLiteralField)?.expr ?: (element as? RattlePatField)?.binding ?: return element
            factory.insertFieldName(value, newElementName)
        } else {
            val name = fieldName(element) ?: return element
            if (name.node.elementType == RattleTokenTypes.IDENTIFIER) factory.createIdentifier(newElementName)?.let { name.replace(it) }
        }
        return element
    }

    private companion object {
        fun fieldName(element: PsiElement): PsiElement? = when (element) {
            is RattleStructLiteralField -> element.fieldNameElement
            is RattlePatField -> element.fieldNameElement
            else -> null
        }

        fun isShorthand(element: PsiElement): Boolean = when (element) {
            is RattleStructLiteralField -> element.isShorthand
            is RattlePatField -> element.isShorthand
            else -> false
        }
    }
}

/** The constant, static, unit struct or unit variant that a lone name in a pattern stands for. */
class RattleBindingReference(element: RattlePatBinding) :
    RattleReferenceBase<RattlePatBinding>(element, rangeIn(element, element.nameIdentifier)) {

    override fun resolution(): Resolution = element.constantTarget?.let { Resolution(listOf(it), true) } ?: Resolution.NONE

    override fun handleElementRename(newElementName: String): PsiElement {
        val name = element.nameIdentifier ?: return element
        RattlePsiFactory(element.project).createIdentifier(newElementName)?.let { name.replace(it) }
        return element
    }
}

/** The loop or the block that `break 'label` and `continue 'label` name. */
class RattleLabelReference(element: RattleLabel) :
    RattleReferenceBase<RattleLabel>(element, TextRange(0, element.textLength)) {

    override fun resolution(): Resolution {
        val name = element.referenceName ?: return Resolution.NONE
        val label = RattleScopes.resolve(element, name) { it is RattleLabelDecl } ?: return Resolution.NONE
        return Resolution(listOf(label), true)
    }

    override fun handleElementRename(newElementName: String): PsiElement {
        val name = element.referenceNameElement ?: return element
        RattlePsiFactory(element.project).createLifetime(newElementName)?.let { name.replace(it) }
        return element
    }
}

/** The lifetime parameter that `'a` names. */
class RattleLifetimeReference(element: RattleLifetime) :
    RattleReferenceBase<RattleLifetime>(element, TextRange(0, element.textLength)) {

    override fun resolution(): Resolution {
        val name = element.referenceName ?: return Resolution.NONE
        val parameter = RattleScopes.resolve(element, name) { it is RattleLifetimeParam } ?: return Resolution.NONE
        return Resolution(listOf(parameter), true)
    }

    override fun handleElementRename(newElementName: String): PsiElement {
        val name = element.referenceNameElement ?: return element
        RattlePsiFactory(element.project).createLifetime(newElementName)?.let { name.replace(it) }
        return element
    }
}
