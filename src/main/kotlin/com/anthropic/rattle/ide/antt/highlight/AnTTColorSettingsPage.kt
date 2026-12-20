package com.anthropic.rattle.ide.antt.highlight

import com.anthropic.rattle.ide.RattleBundle
import com.anthropic.rattle.ide.RattleIcons
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.fileTypes.SyntaxHighlighter
import com.intellij.openapi.options.colors.AttributesDescriptor
import com.intellij.openapi.options.colors.ColorDescriptor
import com.intellij.openapi.options.colors.ColorSettingsPage
import javax.swing.Icon

class AnTTColorSettingsPage : ColorSettingsPage {
    override fun getIcon(): Icon = RattleIcons.ANTT_FILE

    override fun getHighlighter(): SyntaxHighlighter = AnTTSyntaxHighlighter()

    override fun getDemoText(): String = """
        -- Specification of bounded transfers.
        {- Nested {- block -} comment -}
        from Prim.Native.Nat use ℕ, ◌≤◌
        from std.List use List, [], ◌++◌
        from std.Path use refl, ◌≡◌

        abbrev pub <decl>Bounded</decl> : List ℕ → Type 0
        Bounded xs = length xs ≤ 4096

        pub <decl>proof_step</decl> {𝓁} : (x : ℕ) → x ≡ x
        proof_step = λ x. ?goal
    """.trimIndent()

    override fun getAdditionalHighlightingTagToDescriptorMap(): Map<String, TextAttributesKey> = mapOf(
        "decl" to AnTTHighlightKeys.DECL_NAME,
    )

    override fun getAttributeDescriptors(): Array<AttributesDescriptor> = DESCRIPTORS

    override fun getColorDescriptors(): Array<ColorDescriptor> = ColorDescriptor.EMPTY_ARRAY

    override fun getDisplayName(): String = RattleBundle.message("color.antt.displayName")

    companion object {
        private val DESCRIPTORS = arrayOf(
            AttributesDescriptor(RattleBundle.message("color.antt.keyword"), AnTTHighlightKeys.KEYWORD),
            AttributesDescriptor(RattleBundle.message("color.antt.constant"), AnTTHighlightKeys.CONSTANT),
            AttributesDescriptor(RattleBundle.message("color.antt.identifier"), AnTTHighlightKeys.IDENTIFIER),
            AttributesDescriptor(RattleBundle.message("color.antt.escapedName"), AnTTHighlightKeys.ESCAPED_NAME),
            AttributesDescriptor(RattleBundle.message("color.antt.type"), AnTTHighlightKeys.TYPE),
            AttributesDescriptor(RattleBundle.message("color.antt.declName"), AnTTHighlightKeys.DECL_NAME),
            AttributesDescriptor(RattleBundle.message("color.antt.hole"), AnTTHighlightKeys.HOLE),
            AttributesDescriptor(RattleBundle.message("color.antt.string"), AnTTHighlightKeys.STRING),
            AttributesDescriptor(RattleBundle.message("color.antt.number"), AnTTHighlightKeys.NUMBER),
            AttributesDescriptor(RattleBundle.message("color.antt.lineComment"), AnTTHighlightKeys.LINE_COMMENT),
            AttributesDescriptor(RattleBundle.message("color.antt.blockComment"), AnTTHighlightKeys.BLOCK_COMMENT),
            AttributesDescriptor(RattleBundle.message("color.antt.operator"), AnTTHighlightKeys.OPERATOR),
            AttributesDescriptor(RattleBundle.message("color.antt.braces"), AnTTHighlightKeys.BRACES),
            AttributesDescriptor(RattleBundle.message("color.antt.brackets"), AnTTHighlightKeys.BRACKETS),
            AttributesDescriptor(RattleBundle.message("color.antt.parentheses"), AnTTHighlightKeys.PARENTHESES),
            AttributesDescriptor(RattleBundle.message("color.antt.punctuation"), AnTTHighlightKeys.PUNCTUATION),
            AttributesDescriptor(RattleBundle.message("color.antt.badCharacter"), AnTTHighlightKeys.BAD_CHARACTER),
        )
    }
}
