package com.anthropic.rattle.ide.rattle.highlight

import com.anthropic.rattle.ide.RattleBundle
import com.anthropic.rattle.ide.RattleIcons
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.fileTypes.SyntaxHighlighter
import com.intellij.openapi.options.colors.AttributesDescriptor
import com.intellij.openapi.options.colors.ColorDescriptor
import com.intellij.openapi.options.colors.ColorSettingsPage
import javax.swing.Icon

class RattleColorSettingsPage : ColorSettingsPage {
    override fun getIcon(): Icon = RattleIcons.RATTLE_FILE

    override fun getHighlighter(): SyntaxHighlighter = RattleSyntaxHighlighter()

    override fun getDemoText(): String = """
        //! Verified ring buffer module.
        <attr>#![never_panics]</attr>

        ghost { from Rattle.demo.specs use Bounded };

        use std::io::{self, <type>Errno</type>};

        const LIMIT: <prim>usize</prim> = 4096;

        /// Adds two bounded bytes without overflow.
        <attr>#[inline]</attr>
        pub fn <fn>add_bounded</fn><'a>(left: <prim>u8</prim>, right: <prim>u8</prim>) -> <type>Result</type><<prim>u8</prim>, <type>Errno</type>>
            requires { left + right < 256 }
            <ckw>always</ckw> io { specs.Own specs.Copying io.log }
            ensures { result ≡ Ok (left + right) }
        {
            <macro>prove!</macro> { left + right < 256 };
            let sum = left + right;
            Ok(sum)
        }
    """.trimIndent()

    override fun getAdditionalHighlightingTagToDescriptorMap(): Map<String, TextAttributesKey> = mapOf(
        "attr" to RattleHighlightKeys.ATTRIBUTE,
        "type" to RattleHighlightKeys.TYPE,
        "prim" to RattleHighlightKeys.PRIMITIVE_TYPE,
        "fn" to RattleHighlightKeys.FUNCTION_DECL,
        "macro" to RattleHighlightKeys.MACRO,
        "ckw" to RattleHighlightKeys.CONTRACT_KEYWORD,
    )

    override fun getAttributeDescriptors(): Array<AttributesDescriptor> = DESCRIPTORS

    override fun getColorDescriptors(): Array<ColorDescriptor> = ColorDescriptor.EMPTY_ARRAY

    override fun getDisplayName(): String = RattleBundle.message("color.rattle.displayName")

    companion object {
        private val DESCRIPTORS = arrayOf(
            AttributesDescriptor(RattleBundle.message("color.rattle.keyword"), RattleHighlightKeys.KEYWORD),
            AttributesDescriptor(RattleBundle.message("color.rattle.contractKeyword"), RattleHighlightKeys.CONTRACT_KEYWORD),
            AttributesDescriptor(RattleBundle.message("color.rattle.identifier"), RattleHighlightKeys.IDENTIFIER),
            AttributesDescriptor(RattleBundle.message("color.rattle.type"), RattleHighlightKeys.TYPE),
            AttributesDescriptor(RattleBundle.message("color.rattle.primitiveType"), RattleHighlightKeys.PRIMITIVE_TYPE),
            AttributesDescriptor(RattleBundle.message("color.rattle.functionDecl"), RattleHighlightKeys.FUNCTION_DECL),
            AttributesDescriptor(RattleBundle.message("color.rattle.macro"), RattleHighlightKeys.MACRO),
            AttributesDescriptor(RattleBundle.message("color.rattle.attribute"), RattleHighlightKeys.ATTRIBUTE),
            AttributesDescriptor(RattleBundle.message("color.rattle.lifetime"), RattleHighlightKeys.LIFETIME),
            AttributesDescriptor(RattleBundle.message("color.rattle.string"), RattleHighlightKeys.STRING),
            AttributesDescriptor(RattleBundle.message("color.rattle.number"), RattleHighlightKeys.NUMBER),
            AttributesDescriptor(RattleBundle.message("color.rattle.lineComment"), RattleHighlightKeys.LINE_COMMENT),
            AttributesDescriptor(RattleBundle.message("color.rattle.blockComment"), RattleHighlightKeys.BLOCK_COMMENT),
            AttributesDescriptor(RattleBundle.message("color.rattle.docComment"), RattleHighlightKeys.DOC_COMMENT),
            AttributesDescriptor(RattleBundle.message("color.rattle.operator"), RattleHighlightKeys.OPERATOR),
            AttributesDescriptor(RattleBundle.message("color.rattle.braces"), RattleHighlightKeys.BRACES),
            AttributesDescriptor(RattleBundle.message("color.rattle.brackets"), RattleHighlightKeys.BRACKETS),
            AttributesDescriptor(RattleBundle.message("color.rattle.parentheses"), RattleHighlightKeys.PARENTHESES),
            AttributesDescriptor(RattleBundle.message("color.rattle.punctuation"), RattleHighlightKeys.PUNCTUATION),
            AttributesDescriptor(RattleBundle.message("color.rattle.badCharacter"), RattleHighlightKeys.BAD_CHARACTER),
        )
    }
}
