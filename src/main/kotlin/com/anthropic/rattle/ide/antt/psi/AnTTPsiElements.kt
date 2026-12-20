package com.anthropic.rattle.ide.antt.psi

import com.anthropic.rattle.ide.antt.AnTTLanguage
import com.anthropic.rattle.ide.antt.lexer.AnTTTokenTypes
import com.anthropic.rattle.ide.antt.navigation.AnTTReference
import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.icons.AllIcons
import com.intellij.lang.ASTNode
import com.intellij.navigation.ItemPresentation
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.PsiReference
import com.intellij.psi.util.PsiTreeUtil
import javax.swing.Icon

interface AnTTNamedElement : PsiNameIdentifierOwner {
    fun presentationIcon(): Icon
    fun kindLabel(): String
}

abstract class AnTTNamedElementImpl(node: ASTNode) : ASTWrapperPsiElement(node), AnTTNamedElement {
    override fun getNameIdentifier(): PsiElement? {
        var child = firstChild
        while (child != null) {
            val tt = child.node.elementType
            if (tt == AnTTTokenTypes.IDENTIFIER || tt == AnTTTokenTypes.TYPE_IDENT ||
                tt == AnTTTokenTypes.ESCAPED_NAME
            ) {
                return child
            }
            child = child.nextSibling
        }
        return null
    }

    override fun getName(): String? = nameIdentifier?.text

    override fun setName(name: String): PsiElement {
        val id = nameIdentifier ?: return this
        val dummyFile = PsiFileFactory.getInstance(project)
            .createFileFromText("dummy.antt", AnTTLanguage, "axiom $name : Type 0")
        val newId = PsiTreeUtil.findChildOfType(dummyFile, AnTTAxiomDecl::class.java)?.nameIdentifier
        if (newId != null) {
            id.replace(newId)
        }
        return this
    }

    override fun getTextOffset(): Int = nameIdentifier?.textOffset ?: super.getTextOffset()

    override fun getPresentation(): ItemPresentation = object : ItemPresentation {
        override fun getPresentableText(): String = name ?: "<anonymous>"
        override fun getLocationString(): String? = containingFile?.name
        override fun getIcon(unused: Boolean): Icon = presentationIcon()
    }
}

class AnTTImportDecl(node: ASTNode) : ASTWrapperPsiElement(node)

class AnTTModDecl(node: ASTNode) : AnTTNamedElementImpl(node) {
    override fun presentationIcon(): Icon = AllIcons.Nodes.Package
    override fun kindLabel(): String = "module"
}

class AnTTDataDecl(node: ASTNode) : AnTTNamedElementImpl(node) {
    override fun presentationIcon(): Icon = AllIcons.Nodes.Enum
    override fun kindLabel(): String = "data"
}

class AnTTRecordDecl(node: ASTNode) : AnTTNamedElementImpl(node) {
    override fun presentationIcon(): Icon = AllIcons.Nodes.Class
    override fun kindLabel(): String = "record"
}

class AnTTAbbrevDecl(node: ASTNode) : AnTTNamedElementImpl(node) {
    override fun presentationIcon(): Icon = AllIcons.Nodes.Function
    override fun kindLabel(): String = "abbrev"
}

class AnTTAxiomDecl(node: ASTNode) : AnTTNamedElementImpl(node) {
    override fun presentationIcon(): Icon = AllIcons.Nodes.AbstractMethod
    override fun kindLabel(): String = "axiom"
}

class AnTTRulesetDecl(node: ASTNode) : AnTTNamedElementImpl(node) {
    override fun presentationIcon(): Icon = AllIcons.Nodes.Property
    override fun kindLabel(): String = "ruleset"
}

class AnTTDefDecl(node: ASTNode) : AnTTNamedElementImpl(node) {
    override fun presentationIcon(): Icon = AllIcons.Nodes.Method
    override fun kindLabel(): String = "definition"
}

class AnTTHoleExpr(node: ASTNode) : ASTWrapperPsiElement(node)

class AnTTBlock(node: ASTNode) : ASTWrapperPsiElement(node)

class AnTTIdentRef(node: ASTNode) : ASTWrapperPsiElement(node) {
    fun referenceName(): String = text

    override fun getReference(): PsiReference = AnTTReference(this, TextRange(0, textLength))
}
