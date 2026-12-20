package com.anthropic.rattle.ide.antt.editor

import com.intellij.lang.Commenter

class AnTTCommenter : Commenter {
    override fun getLineCommentPrefix(): String = "--"

    override fun getBlockCommentPrefix(): String = "{-"

    override fun getBlockCommentSuffix(): String = "-}"

    override fun getCommentedBlockCommentPrefix(): String = "{-"

    override fun getCommentedBlockCommentSuffix(): String = "-}"
}
