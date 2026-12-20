package com.anthropic.rattle.ide.rattle.parser

import com.anthropic.rattle.ide.rattle.lexer.RattleLexer
import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.anthropic.rattle.ide.rattle.psi.RattleElementTypes
import com.intellij.lang.ASTNode
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.lang.PsiBuilderFactory
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import com.anthropic.rattle.ide.rattle.editor.RattleFoldingBuilder
import com.anthropic.rattle.ide.rattle.navigation.RattleStructureViewFactory
import com.intellij.ide.structureView.TreeBasedStructureViewBuilder
import com.intellij.ide.util.treeView.smartTree.TreeElement
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.io.File

/**
 * Parses every `.rt` file of a checkout of Rattle and expects no syntax error. The compiler accepts these files,
 * so an error here is a gap in the grammar of the plugin.
 *
 * It runs only when the environment variable `RATTLE_CORPUS` names the checkout:
 * `RATTLE_CORPUS=/path/to/rattle ./gradlew --no-build-cache cleanTest test --tests '*RattleCorpusTest'`.
 * `RATTLE_CORPUS_FILTER` narrows it to the files whose path contains that text, and `RATTLE_CORPUS_REPORT` names a
 * file to write the numbers and the first failures to. With `RATTLE_CORPUS_ALL` set, the files that are broken on
 * purpose are parsed too, which shows what the list of exclusions has to hold.
 */
class RattleCorpusTest : BasePlatformTestCase() {
    private class Failure(val file: String, val line: Int, val message: String, val text: String)

    fun testEveryFileOfTheCorpusParsesWithoutErrors() {
        val root = System.getenv("RATTLE_CORPUS")?.takeIf { it.isNotBlank() }?.let(::File)
        if (root == null || !root.isDirectory) {
            println("RATTLE_CORPUS is not set: the corpus is not parsed")
            return
        }
        val filter = System.getenv("RATTLE_CORPUS_FILTER").orEmpty()
        val files = root.walkTopDown()
            .onEnter { directory -> !directory.name.startsWith("bazel-") && !directory.name.startsWith(".") }
            .filter { it.isFile && it.extension == "rt" }
            .filter { file -> !System.getenv("RATTLE_CORPUS_ALL").isNullOrBlank() || EXCLUDED.none { file.path.contains(it) } }
            .filter { filter.isEmpty() || it.path.contains(filter) }
            .sortedBy { it.path }
            .toList()

        val definition = RattleParserDefinition()
        val failures = ArrayList<Failure>()
        val structureBreaks = ArrayList<String>()
        var errorCount = 0
        var failedFiles = 0
        var badCharacters = 0
        var bytes = 0L
        var lines = 0L
        var parseNanos = 0L

        for (file in files) {
            val text = file.readText()
            bytes += text.length
            lines += text.count { it == '\n' }
            val start = System.nanoTime()
            val builder = PsiBuilderFactory.getInstance().createBuilder(definition, RattleLexer(), text)
            val tree = RattleParser().parse(RattleElementTypes.FILE, builder)
            parseNanos += System.nanoTime() - start

            val path = file.relativeTo(root).path
            var errorsInFile = 0
            walk(tree) { node ->
                val type = node.elementType
                if (node is PsiErrorElement) {
                    if (errorsInFile == 0) {
                        val offset = node.startOffset
                        val line = text.substring(0, offset).count { it == '\n' } + 1
                        val lineText = text.lineSequence().elementAtOrNull(line - 1).orEmpty().trim()
                        failures += Failure(path, line, node.errorDescription, lineText)
                    }
                    errorsInFile++
                } else if (type == TokenType.BAD_CHARACTER && !isInsideRawText(node)) {
                    badCharacters++
                    if (errorsInFile == 0) {
                        val line = text.substring(0, node.startOffset).count { it == '\n' } + 1
                        failures += Failure(path, line, "bad character '${node.text}'", text.lineSequence().elementAtOrNull(line - 1).orEmpty().trim())
                    }
                    errorsInFile++
                } else if (type == RattleElementTypes.ITEM_LIST || type == RattleElementTypes.BLOCK) {
                    // an unclosed body would swallow, or spill, the items after it
                    if (node.lastChildNode?.elementType != RattleTokenTypes.RBRACE) structureBreaks += "$path: ${type} without '}'"
                } else if (type in RattleElementTypes.ITEMS) {
                    val parent = node.treeParent.elementType
                    if (parent != RattleElementTypes.FILE && parent != RattleElementTypes.ITEM_LIST && parent != RattleElementTypes.BLOCK) {
                        structureBreaks += "$path: $type inside $parent"
                    }
                } else {
                    // a keyword or a sign that stands in a node of another kind was read as something else
                    val homes = HOMES[type]
                    if (homes != null && node.treeParent.elementType !in homes && !isInsideRawText(node)) {
                        val line = text.substring(0, node.startOffset).count { it == '\n' } + 1
                        structureBreaks += "$path:$line: '${node.text}' inside ${node.treeParent.elementType}"
                    }
                }
            }
            if (errorsInFile > 0) failedFiles++
            errorCount += errorsInFile
        }

        val seconds = parseNanos / 1e9
        val report = StringBuilder()
        report.appendLine("Rattle corpus: ${files.size} files, $lines lines, ${bytes / 1024} KiB")
        report.appendLine("  parse time: %.2f s (%.0f lines/ms)".format(seconds, lines / (seconds * 1000)))
        report.appendLine("  files with errors: $failedFiles, error elements: $errorCount, bad characters among them: $badCharacters")
        report.appendLine("  structure breaks: ${structureBreaks.size}")
        val byMessage = failures.groupBy { it.message }.entries.sortedByDescending { it.value.size }
        for ((message, group) in byMessage.take(40)) report.appendLine("  %5d  %s".format(group.size, message))
        for (failure in failures.take(MAX_LISTED)) {
            report.appendLine("  ${failure.file}:${failure.line}: ${failure.message}\n      ${failure.text.take(160)}")
        }
        structureBreaks.take(MAX_LISTED).forEach { report.appendLine("  $it") }
        println(report)
        // the output of a test is not shown by Gradle, so the report is also left in a file
        System.getenv("RATTLE_CORPUS_REPORT")?.takeIf { it.isNotBlank() }?.let { File(it).writeText(report.toString()) }

        assertTrue("${structureBreaks.size} structure breaks, the first: ${structureBreaks.firstOrNull()}", structureBreaks.isEmpty())
        assertTrue(
            "$failedFiles of ${files.size} files have syntax errors, the first: " +
                failures.firstOrNull()?.let { "${it.file}:${it.line}: ${it.message}" },
            failures.isEmpty(),
        )
    }

    /**
     * Opens a sample of the real files as the IDE does, and runs what reads their tree: highlighting with the AnTT
     * injection, folding, the structure view, and every reference. Nothing may throw, and the tree may hold no
     * error; what the references resolve to is not checked here.
     */
    fun testTheFeaturesOfTheIdeRunOnASampleOfRealFiles() {
        val root = System.getenv("RATTLE_CORPUS")?.takeIf { it.isNotBlank() }?.let(::File)
        if (root == null || !root.isDirectory) return
        val all = root.walkTopDown()
            .onEnter { directory -> !directory.name.startsWith("bazel-") && !directory.name.startsWith(".") }
            .filter { it.isFile && it.extension == "rt" && EXCLUDED.none { excluded -> it.path.contains(excluded) } }
            .sortedBy { it.path }
            .toList()
        val sample = all.filterIndexed { index, _ -> index % SAMPLE_STEP == 0 } + all.sortedByDescending { it.length() }.take(5)
        var references = 0
        var resolved = 0
        val start = System.nanoTime()
        for ((index, source) in sample.withIndex()) {
            val file = myFixture.configureByText("sample$index.rt", source.readText())
            assertNull("${source.path} has a syntax error", PsiTreeUtil.findChildOfType(file, PsiErrorElement::class.java))
            val problems = myFixture.doHighlighting(HighlightSeverity.ERROR)
            assertTrue("${source.path} is shown with errors: ${problems.take(3)}", problems.isEmpty())
            RattleFoldingBuilder().buildFoldRegions(file, myFixture.editor.document, false)
            val model = (RattleStructureViewFactory().getStructureViewBuilder(file) as TreeBasedStructureViewBuilder)
                .createStructureViewModel(myFixture.editor)
            fun visit(element: TreeElement) {
                element.presentation.presentableText
                element.children.forEach(::visit)
            }
            visit(model.root)
            PsiTreeUtil.processElements(file) { element ->
                for (reference in element.references) {
                    references++
                    if (reference.resolve() != null) resolved++
                }
                true
            }
        }
        println("IDE features on ${sample.size} real files: $references references, $resolved resolved inside their own file, %.1f s"
            .format((System.nanoTime() - start) / 1e9))
    }

    /** AnTT text and the arguments of macros are not Rattle code: a character that Rattle has no token for is fine there. */
    private fun isInsideRawText(node: ASTNode): Boolean {
        var parent = node.treeParent
        while (parent != null) {
            val type = parent.elementType
            if (type == RattleElementTypes.CONTRACT_BODY || type == RattleElementTypes.TOKEN_TREE) return true
            parent = parent.treeParent
        }
        return false
    }

    /** Visits every node under [root] without recursion: a long chain of operators is a deep tree. */
    private fun walk(root: ASTNode, visit: (ASTNode) -> Unit) {
        var node: ASTNode? = root
        while (node != null) {
            visit(node)
            val child = node.firstChildNode
            if (child != null) {
                node = child
                continue
            }
            while (node != null && node !== root && node.treeNext == null) node = node.treeParent
            if (node == null || node === root) return
            node = node.treeNext
        }
    }

    private companion object {
        const val MAX_LISTED = 100

        /** One file in this many is opened by the test of the IDE's features. */
        const val SAMPLE_STEP = 150

        /**
         * The files that are not valid Rattle on purpose:
         * - `tests/errors`: programs that the compiler must refuse, many of them for their syntax.
         */
        val EXCLUDED = listOf("/tests/errors/")

        private val E = RattleElementTypes
        private val T = RattleTokenTypes
        private val ITEM_NODES = E.ITEMS.types.toSet()

        /** The nodes that each keyword and sign can be a direct child of. */
        val HOMES: Map<IElementType, Set<IElementType>> = mapOf(
            T.KW_FN to setOf(E.FN_ITEM, E.FN_PTR_TYPE),
            T.KW_STRUCT to setOf(E.STRUCT_ITEM),
            T.KW_ENUM to setOf(E.ENUM_ITEM),
            T.KW_TRAIT to setOf(E.TRAIT_ITEM),
            T.KW_IMPL to setOf(E.IMPL_ITEM, E.IMPL_TYPE),
            T.KW_MOD to setOf(E.MOD_ITEM),
            T.KW_USE to setOf(E.USE_ITEM, E.TYPE_BOUND),
            T.KW_TYPE to setOf(E.TYPE_ALIAS_ITEM),
            T.KW_STATIC to setOf(E.STATIC_ITEM),
            T.KW_CONST to setOf(E.CONST_ITEM, E.FN_ITEM, E.PTR_TYPE, E.CONST_PARAM, E.BLOCK_EXPR, E.BORROW_EXPR, E.REF_TYPE, E.PAT_BINDING, E.SELF_PARAM),
            T.KW_PUB to setOf(E.VISIBILITY),
            T.KW_WHERE to setOf(E.WHERE_CLAUSE),
            T.KW_LET to setOf(E.LET_STMT, E.LET_EXPR),
            T.KW_IF to setOf(E.IF_EXPR, E.MATCH_ARM_GUARD),
            T.KW_ELSE to setOf(E.ELSE_BRANCH, E.LET_STMT),
            T.KW_MATCH to setOf(E.MATCH_EXPR),
            T.KW_FOR to setOf(E.FOR_EXPR, E.FOR_LIFETIMES, E.IMPL_ITEM, E.CONTRACT_CLAUSE),
            T.KW_WHILE to setOf(E.WHILE_EXPR),
            T.KW_LOOP to setOf(E.LOOP_EXPR),
            T.KW_RETURN to setOf(E.RETURN_EXPR),
            T.KW_BREAK to setOf(E.BREAK_EXPR),
            T.KW_CONTINUE to setOf(E.CONTINUE_EXPR),
            T.KW_AS to setOf(E.CAST_EXPR, E.USE_ALIAS, E.TYPE_QUALIFIER, E.IMPL_ITEM, E.EXTERN_CRATE_ITEM),
            T.KW_IN to setOf(E.FOR_EXPR, E.VISIBILITY),
            T.KW_MUT to setOf(E.PAT_BINDING, E.REF_TYPE, E.PTR_TYPE, E.BORROW_EXPR, E.SELF_PARAM, E.STATIC_ITEM, E.PAT_REF),
            T.KW_REF to setOf(E.PAT_BINDING),
            T.KW_MOVE to setOf(E.CLOSURE_EXPR, E.BLOCK_EXPR),
            T.KW_ASYNC to setOf(E.FN_ITEM, E.CLOSURE_EXPR, E.BLOCK_EXPR),
            T.KW_AWAIT to setOf(E.AWAIT_EXPR),
            T.KW_DYN to setOf(E.DYN_TYPE),
            T.KW_DO to setOf(E.DO_FINALLY_EXPR),
            T.KW_UNSAFE to setOf(E.FN_ITEM, E.IMPL_ITEM, E.TRAIT_ITEM, E.EXTERN_BLOCK, E.BLOCK_EXPR, E.FN_PTR_TYPE, E.ATTRIBUTE, E.STATIC_ITEM),
            T.KW_EXTERN to setOf(E.FN_ITEM, E.EXTERN_BLOCK, E.EXTERN_CRATE_ITEM, E.FN_PTR_TYPE),
            T.KW_GHOST to setOf(E.GHOST_ITEM, E.GHOST_USE_ITEM, E.FIELD_DECL, E.CONTRACT_CLAUSE),
            T.KW_REQUIRES to setOf(E.CONTRACT_CLAUSE),
            T.KW_ENSURES to setOf(E.CONTRACT_CLAUSE),
            T.KW_FINAL to ITEM_NODES,
            T.KW_CRATE to setOf(E.PATH, E.EXTERN_CRATE_ITEM),
            T.KW_SUPER to setOf(E.PATH),
            T.KW_SELF_TYPE to setOf(E.PATH),
            T.KW_SELF to setOf(E.PATH, E.SELF_PARAM, E.EXTERN_CRATE_ITEM),
            T.KW_TRUE to setOf(E.LIT_EXPR),
            T.KW_FALSE to setOf(E.LIT_EXPR),
            T.KW_UNDERSCORE to setOf(E.PAT_WILD, E.INFER_TYPE, E.UNDERSCORE_EXPR, E.CONST_ITEM, E.USE_ALIAS, E.EXTERN_CRATE_ITEM, E.FN_PTR_PARAM),
            T.KW_RESERVED to emptySet(),
            T.FAT_ARROW to setOf(E.MATCH_ARM),
            T.ARROW to setOf(E.RET_TYPE),
            T.COLON_COLON to setOf(E.PATH, E.USE_TREE, E.METHOD_CALL_EXPR),
            T.QUESTION to setOf(E.TRY_EXPR, E.TYPE_BOUND, E.IMPL_ITEM),
            T.AT to setOf(E.PAT_BINDING),
            T.POUND to setOf(E.ATTRIBUTE),
            T.DOLLAR to emptySet(),
            T.DOT to setOf(E.FIELD_EXPR, E.METHOD_CALL_EXPR, E.AWAIT_EXPR),
            T.DOT_DOT to setOf(E.RANGE_EXPR, E.PAT_RANGE, E.PAT_REST, E.STRUCT_LITERAL, E.PAT_STRUCT),
            T.DOT_DOT_EQ to setOf(E.RANGE_EXPR, E.PAT_RANGE),
            T.BANG to setOf(E.UNARY_EXPR, E.MACRO_CALL, E.NEVER_TYPE, E.ATTRIBUTE, E.IMPL_ITEM, E.MACRO_DEF),
            T.AND to setOf(E.BORROW_EXPR, E.REF_TYPE, E.PAT_REF, E.SELF_PARAM, E.BINARY_EXPR),
            T.OR to setOf(E.VALUE_PARAM_LIST, E.PAT_OR, E.BINARY_EXPR),
            T.STAR to setOf(E.UNARY_EXPR, E.PTR_TYPE, E.BINARY_EXPR, E.USE_TREE, E.CONTRACT_CLAUSE),
            T.MINUS to setOf(E.UNARY_EXPR, E.BINARY_EXPR, E.PAT_LITERAL),
            T.LT to setOf(E.BINARY_EXPR, E.TYPE_ARGUMENT_LIST, E.TYPE_PARAM_LIST, E.TYPE_QUALIFIER, E.FOR_LIFETIMES, E.TYPE_BOUND),
            T.GT to setOf(E.BINARY_EXPR, E.TYPE_ARGUMENT_LIST, E.TYPE_PARAM_LIST, E.TYPE_QUALIFIER, E.FOR_LIFETIMES, E.TYPE_BOUND),
            T.EQ to setOf(
                E.BINARY_EXPR, E.LET_STMT, E.LET_EXPR, E.CONST_ITEM, E.STATIC_ITEM, E.TYPE_ALIAS_ITEM, E.GHOST_ITEM,
                E.ENUM_VARIANT, E.TYPE_PARAM, E.CONST_PARAM, E.ASSOC_TYPE_BINDING, E.ATTRIBUTE,
            ),
            T.COLON to setOf(
                E.VALUE_PARAM, E.SELF_PARAM, E.LET_STMT, E.FIELD_DECL, E.CONST_ITEM, E.STATIC_ITEM, E.TYPE_PARAM,
                E.LIFETIME_PARAM, E.CONST_PARAM, E.WHERE_PRED, E.TRAIT_ITEM, E.TYPE_ALIAS_ITEM, E.STRUCT_LITERAL_FIELD,
                E.PAT_FIELD, E.LABEL_DECL, E.ASSOC_TYPE_BINDING, E.GHOST_ITEM, E.CONTRACT_CLAUSE, E.FN_PTR_PARAM,
            ),
            T.SEMICOLON to (ITEM_NODES + setOf(E.LET_STMT, E.EXPR_STMT, E.EMPTY_STMT, E.ARRAY_EXPR, E.ARRAY_TYPE)),
            T.IDENTIFIER to setOf(
                E.PATH, E.FN_ITEM, E.STRUCT_ITEM, E.ENUM_ITEM, E.ENUM_VARIANT, E.TRAIT_ITEM, E.IMPL_ITEM, E.MOD_ITEM,
                E.TYPE_ALIAS_ITEM, E.CONST_ITEM, E.STATIC_ITEM, E.GHOST_ITEM, E.EXTERN_CRATE_ITEM, E.MACRO_DEF,
                E.FIELD_DECL, E.TUPLE_FIELD, E.TYPE_PARAM, E.CONST_PARAM, E.LEVEL_PARAM, E.LOGIC_PRED,
                E.LEVEL_BOUND_PRED, E.PAT_BINDING, E.PAT_FIELD, E.STRUCT_LITERAL_FIELD, E.METHOD_CALL_EXPR,
                E.FIELD_EXPR, E.CONTRACT_CLAUSE, E.USE_ALIAS, E.ASSOC_TYPE_BINDING, E.FN_PTR_PARAM, E.BORROW_EXPR,
                E.REF_TYPE, E.SELF_PARAM, E.DO_FINALLY_EXPR,
            ),
            T.NUMBER to setOf(E.LIT_EXPR, E.FIELD_EXPR, E.STRUCT_LITERAL_FIELD, E.PAT_FIELD),
            T.STRING to setOf(E.LIT_EXPR, E.FN_ITEM, E.EXTERN_BLOCK, E.FN_PTR_TYPE, E.CONTRACT_CLAUSE),
            T.CHAR to setOf(E.LIT_EXPR),
            T.LIFETIME to setOf(E.LIFETIME, E.LIFETIME_PARAM, E.LABEL_DECL, E.LABEL),
            T.COMMA to setOf(
                E.VALUE_PARAM_LIST, E.TYPE_PARAM_LIST, E.TYPE_ARGUMENT_LIST, E.ARG_LIST, E.TUPLE_EXPR, E.TUPLE_TYPE,
                E.ARRAY_EXPR, E.PAT_TUPLE, E.PAT_SLICE, E.PAT_TUPLE_STRUCT, E.PAT_STRUCT, E.STRUCT_LITERAL,
                E.BLOCK_FIELDS, E.TUPLE_FIELDS, E.ENUM_BODY, E.MATCH_ARM_LIST, E.USE_GROUP, E.WHERE_CLAUSE,
                E.FN_SUGAR_ARGS, E.FN_PTR_TYPE, E.FOR_LIFETIMES, E.TYPE_BOUND,
            ),
            T.LPAREN to setOf(
                E.VALUE_PARAM_LIST, E.ARG_LIST, E.TUPLE_EXPR, E.PAREN_EXPR, E.TUPLE_TYPE, E.PAREN_TYPE, E.PAT_TUPLE,
                E.PAT_PAREN, E.PAT_TUPLE_STRUCT, E.TUPLE_FIELDS, E.FN_SUGAR_ARGS, E.FN_PTR_TYPE, E.VISIBILITY,
                E.TYPE_BOUND,
            ),
            T.LBRACKET to setOf(E.ARRAY_EXPR, E.INDEX_EXPR, E.ARRAY_TYPE, E.SLICE_TYPE, E.PAT_SLICE, E.ATTRIBUTE),
            T.PLUS to setOf(E.BINARY_EXPR, E.TYPE_BOUND_LIST),
            T.LBRACE to setOf(
                E.BLOCK, E.ITEM_LIST, E.BLOCK_FIELDS, E.ENUM_BODY, E.MATCH_ARM_LIST, E.USE_GROUP, E.STRUCT_LITERAL,
                E.PAT_STRUCT,
            ),
            T.RBRACE to setOf(
                E.BLOCK, E.ITEM_LIST, E.BLOCK_FIELDS, E.ENUM_BODY, E.MATCH_ARM_LIST, E.USE_GROUP, E.STRUCT_LITERAL,
                E.PAT_STRUCT,
            ),
        )
    }
}
