package com.anthropic.rattle.ide.antt.psi

import com.anthropic.rattle.ide.antt.AnTTLanguage
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.IFileElementType

class AnTTElementType(debugName: String) : IElementType(debugName, AnTTLanguage) {
    override fun toString(): String = "AnTTElementType.${super.toString()}"
}

object AnTTElementTypes {
    @JvmField val FILE = IFileElementType(AnTTLanguage)

    @JvmField val IMPORT_DECL = AnTTElementType("IMPORT_DECL")
    @JvmField val MOD_DECL = AnTTElementType("MOD_DECL")
    @JvmField val DATA_DECL = AnTTElementType("DATA_DECL")
    @JvmField val RECORD_DECL = AnTTElementType("RECORD_DECL")
    @JvmField val ABBREV_DECL = AnTTElementType("ABBREV_DECL")
    @JvmField val AXIOM_DECL = AnTTElementType("AXIOM_DECL")
    @JvmField val RULESET_DECL = AnTTElementType("RULESET_DECL")
    @JvmField val DEF_DECL = AnTTElementType("DEF_DECL")

    @JvmField val HOLE_EXPR = AnTTElementType("HOLE_EXPR")
    @JvmField val BLOCK = AnTTElementType("BLOCK")
    @JvmField val IDENT_REF = AnTTElementType("IDENT_REF")
}
