package com.anthropic.rattle.ide.rattle.psi

import com.anthropic.rattle.ide.rattle.RattleLanguage
import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.util.PsiTreeUtil

/**
 * A text parsed as one kind of thing. The text stands in [file] after [prefixLength] characters that give it its
 * place (`type T = ` before a type, for one), so an offset in the text is `offset + prefixLength` in the file.
 * [element] is the node of the text, or null when the text is not one thing of that kind or has a syntax error
 * (the statements and items of a text are given with their errors).
 */
class RattleParsedFragment<T : PsiElement>(val file: RattleFile, val element: T?, val prefixLength: Int)

/** Makes Rattle PSI from text: the pieces that edits put into a tree, and whole texts that macros expand to. */
class RattlePsiFactory(private val project: Project) {
    fun createFile(text: CharSequence): RattleFile =
        PsiFileFactory.getInstance(project).createFileFromText("dummy.rt", RattleLanguage, text, false, false) as RattleFile

    /** An identifier token with the text [name], or null when [name] is not one identifier (a keyword, `a b`). */
    fun createIdentifier(name: String): PsiElement? =
        PsiTreeUtil.findChildOfType(createFile("fn $name() {}"), RattleFnItem::class.java)?.nameIdentifier
            ?.takeIf { it.text == name }

    /** A lifetime token with the text [name], which starts with a quote: `'a`. */
    fun createLifetime(name: String): PsiElement? =
        PsiTreeUtil.findChildOfType(createFile("fn f<$name>() {}"), RattleLifetimeParam::class.java)?.nameIdentifier
            ?.takeIf { it.text == name }

    /** The node of `{ term }`, braces included. */
    fun createContractBody(textWithBraces: String): RattleContractBody? =
        PsiTreeUtil.findChildOfType(createFile("ghost $textWithBraces;"), RattleContractBody::class.java)

    /** A `let` statement: `let [mut ]name[: Type] = expr;`. */
    fun createLetStmt(name: String, exprText: String, mutable: Boolean = false, typeText: String? = null): RattleLetStmt? {
        val mutPart = if (mutable) "mut " else ""
        val typePart = if (typeText.isNullOrBlank()) "" else ": $typeText"
        val file = createFile("fn f() { let $mutPart$name$typePart = $exprText; }")
        if (PsiTreeUtil.findChildOfType(file, PsiErrorElement::class.java) != null) return null
        return PsiTreeUtil.findChildOfType(file, RattleLetStmt::class.java)
    }

    /** A statement parsed inside a function block (e.g. `let x = foo();` or `foo();`). */
    fun createStmt(text: String): RattleStmt? {
        val file = createFile("fn f() {\n$text\n}")
        if (PsiTreeUtil.findChildOfType(file, PsiErrorElement::class.java) != null) return null
        return file.childOfType<RattleFnItem>()?.block?.statements?.singleOrNull()
    }

    /** One expression, or null if [text] has syntax errors or is not a single expression. */
    fun createExpr(text: String): RattleExpr? = parseExpression(text).element

    /** A block expression `{ ... }`. */
    fun createBlockExpr(text: String): RattleBlockExpr? = createExpr(text) as? RattleBlockExpr

    /** An argument list `(a, b)`. */
    fun createArgList(argsText: String): RattleArgList? {
        val file = createFile("fn f() { g($argsText); }")
        if (PsiTreeUtil.findChildOfType(file, PsiErrorElement::class.java) != null) return null
        return PsiTreeUtil.findChildOfType(file, RattleArgList::class.java)
    }

    /** A function parameter list `(self, a: A, b: B)`. */
    fun createValueParamList(paramsText: String): RattleValueParamList? {
        val file = createFile("fn f($paramsText) {}")
        if (PsiTreeUtil.findChildOfType(file, PsiErrorElement::class.java) != null) return null
        return file.childOfType<RattleFnItem>()?.valueParamList
    }

    /** A return type clause `-> Type`. */
    fun createRetType(typeText: String): RattleRetType? {
        val file = createFile("fn f() -> $typeText {}")
        if (PsiTreeUtil.findChildOfType(file, PsiErrorElement::class.java) != null) return null
        return file.childOfType<RattleFnItem>()?.retType
    }

    /** A visibility modifier (`pub`, `pub(crate)`, `pub(super)`). */
    fun createVisibility(text: String): RattleVisibility? {
        val file = createFile("$text fn f() {}")
        if (PsiTreeUtil.findChildOfType(file, PsiErrorElement::class.java) != null) return null
        return file.childOfType<RattleFnItem>()?.visibility
    }

    /** A function item parsed from [text]. */
    fun createFnItem(text: String): RattleFnItem? {
        val file = createFile(text)
        if (PsiTreeUtil.findChildOfType(file, PsiErrorElement::class.java) != null) return null
        return file.childOfType()
    }

    /** A whitespace PSI element with exact [text] (e.g. a newline with indentation or a single space). */
    fun createWhiteSpace(text: String): PsiWhiteSpace =
        com.intellij.psi.PsiParserFacade.getInstance(project).createWhiteSpaceFromText(text) as PsiWhiteSpace

    /**
     * Writes a shorthand in full, with [fieldName] as the field: `origin` becomes `source: origin`. [value] is the
     * binding of a shorthand in a pattern, or the path expression of one in a literal.
     */
    fun insertFieldName(value: PsiElement, fieldName: String) {
        val field = PsiTreeUtil.findChildOfType(createFile("fn f() { let S { $fieldName: x } = s; }"), RattlePatField::class.java)
            ?: return
        val name = field.fieldNameElement ?: return
        val colon = field.token(RattleTokenTypes.COLON) ?: return
        val space = colon.nextSibling?.takeIf { it is PsiWhiteSpace } ?: colon
        value.parent.addRangeBefore(name, space, value)
    }

    // ---- texts that macros expand to ----------------------------------------------------------------------------

    /** [text] as the items of a file. */
    fun parseItems(text: CharSequence): RattleParsedFragment<RattleFile> {
        val file = createFile(text)
        return RattleParsedFragment(file, file, 0)
    }

    /** [text] as the statements of a block; the element is that block. */
    fun parseStatements(text: CharSequence): RattleParsedFragment<RattleBlock> {
        val prefix = "fn f() {\n"
        val file = createFile("$prefix$text\n}")
        return RattleParsedFragment(file, file.childOfType<RattleFnItem>()?.block, prefix.length)
    }

    /** [text] as one expression. */
    fun parseExpression(text: CharSequence): RattleParsedFragment<RattleExpr> {
        val prefix = "const _: () = "
        val file = createFile("$prefix$text\n;")
        val expr = file.childOfType<RattleConstItem>()?.expr
        return RattleParsedFragment(file, expr?.takeIf { coversText(it, prefix.length, text) }, prefix.length)
    }

    /** [text] as one type. */
    fun parseType(text: CharSequence): RattleParsedFragment<RattleTypeRef> {
        val prefix = "type T = "
        val file = createFile("$prefix$text\n;")
        val type = file.childOfType<RattleTypeAliasItem>()?.typeRef
        return RattleParsedFragment(file, type?.takeIf { coversText(it, prefix.length, text) }, prefix.length)
    }

    /** [text] as one pattern, with `|` alternatives at its top. */
    fun parsePattern(text: CharSequence): RattleParsedFragment<RattlePat> {
        val prefix = "fn f() { let "
        val file = createFile("$prefix$text\n; }")
        val pat = PsiTreeUtil.findChildOfType(file, RattleLetStmt::class.java)?.pat
        return RattleParsedFragment(file, pat?.takeIf { coversText(it, prefix.length, text) }, prefix.length)
    }

    /** True when [element] is the whole of [text], spaces and comments around it aside. */
    private fun coversText(element: PsiElement, prefixLength: Int, text: CharSequence): Boolean {
        val range = element.textRange
        if (range.startOffset < prefixLength || range.endOffset > prefixLength + text.length) return false
        val file = element.containingFile as RattleFile
        // the text around it is valid, so an error anywhere is an error of the text
        if (PsiTreeUtil.findChildOfType(file, PsiErrorElement::class.java) != null) return false
        return isTrivia(file, prefixLength, range.startOffset) && isTrivia(file, range.endOffset, prefixLength + text.length)
    }

    private fun isTrivia(file: RattleFile, from: Int, to: Int): Boolean {
        var offset = from
        while (offset < to) {
            val leaf = file.findElementAt(offset) ?: return false
            val type = leaf.node.elementType
            if (type != com.intellij.psi.TokenType.WHITE_SPACE && type !in RattleTokenTypes.COMMENTS) return false
            offset = leaf.textRange.endOffset
        }
        return true
    }
}
