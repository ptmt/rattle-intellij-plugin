package com.anthropic.rattle.ide.rattle.navigation

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.rattle.resolve.RattleNameResolutionImpl
import com.anthropic.rattle.ide.rattle.resolve.Resolution
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiPolyVariantReference
import com.intellij.psi.PsiReference
import com.intellij.psi.impl.source.resolve.reference.impl.PsiMultiReference

/**
 * The references of the names among the tokens of a group. The arguments of a macro call and of an attribute are
 * not parsed, so a name in them is a token and no path; what it means is found where the call puts it.
 */
internal object RattleTokenReferences {
    private val NO_REFERENCES = PsiReference.EMPTY_ARRAY

    /** A reference for each identifier that stands directly in [tree]; the groups inside it have their own. */
    fun of(tree: RattleTokenTree): Array<PsiReference> {
        var outermost = tree
        while (true) outermost = outermost.parent as? RattleTokenTree ?: break
        return when (val owner = outermost.parent) {
            is RattleMacroCall -> identifiers(tree).map { RattleMacroArgumentReference(tree, it, owner) }.toTypedArray()
            is RattleAttribute -> if (owner.name == "derive" && tree === outermost) {
                identifiers(tree).map { RattleDeriveReference(tree, it, owner) }.toTypedArray()
            } else {
                NO_REFERENCES
            }
            else -> NO_REFERENCES
        }
    }

    private fun identifiers(tree: RattleTokenTree): List<PsiElement> {
        val found = ArrayList<PsiElement>()
        var child = tree.firstChild
        while (child != null) {
            if (child.node.elementType == RattleTokenTypes.IDENTIFIER) found += child
            child = child.nextSibling
        }
        return found
    }
}

/**
 * A name among the arguments of a macro call. It means what the elements mean that the macro made of it: the
 * call is expanded, the copies of the token in the expansion are found, and each is resolved as the code that it
 * is there. A token that the macro drops, or one of a call that does not expand, means nothing.
 *
 * A copy that declares something (the `x` of a `let x` that the macro writes around its argument, the name of a
 * function that it writes) is that declaration.
 */
class RattleMacroArgumentReference(tree: RattleTokenTree, private val token: PsiElement, private val call: RattleMacroCall) :
    RattleReferenceBase<RattleTokenTree>(tree, token.textRangeInParent, true) {

    override fun resolution(): Resolution {
        val expansion = RattleNameResolutionImpl.getInstance(element.project).expansionOf(call) ?: return Resolution.NONE
        val targets = LinkedHashSet<PsiElement>()
        var exact = true
        for (copy in expansion.expandedElementsAt(token.textRange.startOffset)) {
            val declared = copy.parent as? RattleNamedElement
            if (declared != null && declared.nameIdentifier == copy && declared.reference == null) {
                targets += declared
                continue
            }
            for (reference in referencesAt(copy)) {
                if (reference is RattleReferenceBase<*>) {
                    val resolution = reference.resolution()
                    targets += resolution.targets
                    exact = exact && resolution.isReliable
                } else if (reference is PsiPolyVariantReference) {
                    reference.multiResolve(false).mapNotNullTo(targets) { it.element }
                }
            }
        }
        return if (targets.isEmpty()) Resolution.NONE else Resolution(targets.toList(), exact)
    }

    private fun referencesAt(copy: PsiElement): List<PsiReference> {
        val reference = copy.containingFile.findReferenceAt(copy.textRange.startOffset) ?: return emptyList()
        return if (reference is PsiMultiReference) reference.references.toList() else listOf(reference)
    }

    override fun handleElementRename(newElementName: String): PsiElement {
        RattlePsiFactory(element.project).createIdentifier(newElementName)?.let { token.replace(it) }
        return element
    }
}

/**
 * A name of a path in `#[derive(..)]`. The last name of a path is the macro with `derive()` rules that writes
 * the impl, or the trait that the compiler derives itself; the names before it are modules.
 */
class RattleDeriveReference(tree: RattleTokenTree, private val token: PsiElement, private val attribute: RattleAttribute) :
    RattleReferenceBase<RattleTokenTree>(tree, token.textRangeInParent, true) {

    override fun resolution(): Resolution {
        // the names of the path up to this one, and whether it is the last
        val segments = ArrayList<String>()
        var isAbsolute = false
        var before = token.prevSibling
        var afterSeparator = false
        while (before != null) {
            val type = before.node.elementType
            when {
                type == RattleTokenTypes.COLON_COLON -> afterSeparator = true
                type == RattleTokenTypes.IDENTIFIER || type == RattleTokenTypes.KW_CRATE || type == RattleTokenTypes.KW_SUPER || type == RattleTokenTypes.KW_SELF -> {
                    if (!afterSeparator) break
                    segments += unescapedName(before.text)
                    afterSeparator = false
                }
                type == com.intellij.psi.TokenType.WHITE_SPACE || type in RattleTokenTypes.COMMENTS -> {}
                else -> break
            }
            before = before.prevSibling
        }
        if (afterSeparator) isAbsolute = true
        segments.reverse()
        segments += unescapedName(token.text)
        var after = token.nextSibling
        while (after != null && (after.node.elementType == com.intellij.psi.TokenType.WHITE_SPACE || after.node.elementType in RattleTokenTypes.COMMENTS)) after = after.nextSibling
        val isLast = after?.node?.elementType != RattleTokenTypes.COLON_COLON
        val place = attribute.owner ?: attribute
        val targets = RattleNameResolutionImpl.getInstance(element.project).resolveNames(place, segments, isAbsolute, isLast)
        return if (targets.isEmpty()) Resolution.NONE else Resolution(targets, true)
    }

    override fun handleElementRename(newElementName: String): PsiElement {
        RattlePsiFactory(element.project).createIdentifier(newElementName)?.let { token.replace(it) }
        return element
    }
}
