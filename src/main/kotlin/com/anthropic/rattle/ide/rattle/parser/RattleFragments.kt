package com.anthropic.rattle.ide.rattle.parser

import com.anthropic.rattle.ide.rattle.lexer.RattleLexer
import com.anthropic.rattle.ide.rattle.parser.RattleParsing.Companion.TRIVIA
import com.intellij.lang.PsiBuilder
import com.intellij.lang.PsiBuilderFactory

/**
 * Tells where a fragment of a kind ends in a text, by parsing it and throwing the tree away. A macro's matcher
 * asks this for each `$x:expr` and its like.
 */
object RattleFragments {
    /**
     * The offset after the fragment of [kind] that starts at [offset] in [text], or -1 when none starts there, it
     * has a syntax error, or [offset] is inside a token. Spaces and comments before the fragment are passed over;
     * those after it are not part of it.
     *
     * For many probes of one text use a [Session], which lexes the text once.
     */
    @JvmStatic
    fun fragmentEnd(text: CharSequence, offset: Int, kind: RattleFragmentKind): Int = Session(text).fragmentEnd(offset, kind)

    /** One text and a builder over it, for any number of probes. Not safe for use from several threads. */
    class Session(private val text: CharSequence) {
        private val builder: PsiBuilder = PsiBuilderFactory.getInstance().createBuilder(RattleParserDefinition(), RattleLexer(), text)

        /** The start of each token of the lexer, spaces and comments among them, and the end of the text. */
        private val starts: IntArray

        /** The first token; every probe rolls back to it. */
        private var origin: PsiBuilder.Marker = builder.mark()

        init {
            var count = 0
            while (builder.rawLookup(count) != null) count++
            starts = IntArray(count + 1) { builder.rawTokenTypeStart(it) }
        }

        /** See [RattleFragments.fragmentEnd]. */
        fun fragmentEnd(offset: Int, kind: RattleFragmentKind): Int {
            var index = starts.binarySearch(offset)
            if (index < 0) return -1
            // the spaces and comments before the fragment are passed here: after a rollback the builder does not
            // pass them by itself
            while (builder.rawLookup(index).let { it != null && TRIVIA.contains(it) }) index++
            builder.rawAdvanceLexer(index)
            val first = index
            val found = RattleParser.parseFragment(builder, kind)
            val end = if (!found) -1 else endOfLastToken(first, offset)
            origin.rollbackTo()
            origin = builder.mark()
            return end
        }

        /** The end of the last token that the fragment took, without the spaces and comments that follow it. */
        private fun endOfLastToken(first: Int, offset: Int): Int {
            // the builder may already stand after the spaces that follow the fragment
            val current = builder.rawTokenIndex()
            var index = current
            while (index > first && builder.rawLookup(index - 1 - current).let { it != null && TRIVIA.contains(it) }) index--
            // a fragment that took no token is empty: a visibility that is left out
            return if (index <= first) offset else starts[index]
        }
    }
}
