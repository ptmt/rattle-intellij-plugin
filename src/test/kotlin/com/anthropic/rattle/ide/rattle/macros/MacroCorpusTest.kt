package com.anthropic.rattle.ide.rattle.macros

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.TreeMap
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText

/**
 * Runs the engine over real Rattle code and prints how far it gets. It is skipped unless the environment
 * variable `RATTLE_CORPUS` names a checkout, since no such code is in this repository:
 *
 * ```text
 * RATTLE_CORPUS=/path/to/rattle ./gradlew --no-build-cache cleanTest test \
 *     --tests 'com.anthropic.rattle.ide.rattle.macros.MacroCorpusTest'
 * ```
 *
 * The report goes to the test's output and to `build/macro-corpus-report.txt`, or to the file that
 * `RATTLE_CORPUS_REPORT` names. It asserts nothing about the
 * numbers: they say what to fix next, in the engine or in [ReferenceFragmentParser].
 *
 * A call's macro is looked up crudely, by its last name: the latest `macro_rules!` of that name before the
 * call in the same file, else any in the same file, else one in the same crate (the folder above `src`),
 * else one that a crate of `library/` exports. Real name resolution is the integration's job.
 */
class MacroCorpusTest {
    private class Definition(val name: String, val file: String, val offset: Int, val isExported: Boolean, val macro: MacroDefinition)

    private class Source(val path: String, val text: String, val sites: List<MacroCallSite>) {
        val crate: String = if (path.contains("/src/")) path.substringBeforeLast("/src/") else path.substringBeforeLast('/')
    }

    private class Tally {
        val counts = TreeMap<String, Int>()
        val samples = HashMap<String, MutableList<String>>()

        fun add(key: String, sample: String? = null) {
            counts.merge(key, 1, Int::plus)
            if (sample != null) {
                val list = samples.getOrPut(key) { ArrayList() }
                if (list.size < SAMPLES) list.add(sample)
            }
        }

        fun top(limit: Int): List<Pair<String, Int>> = counts.entries.sortedByDescending { it.value }.take(limit).map { it.key to it.value }
    }

    @Test
    fun `expands the macros of a real codebase`() {
        val root = System.getenv("RATTLE_CORPUS")
        assumeTrue("RATTLE_CORPUS is not set", !root.isNullOrBlank())
        val report = StringBuilder()
        fun line(text: String = "") {
            report.append(text).append('\n')
        }

        // 1. Every file, and every definition in it.
        val sources = ArrayList<Source>()
        val unreadable = Tally()
        val seen = HashSet<Path>()
        var lexNanos = 0L
        Files.walk(Paths.get(root)).use { paths ->
            for (path in paths) {
                if (path.extension != "rt" || !path.isRegularFile()) continue
                // The library has some files twice, through links.
                if (!seen.add(path.toRealPath())) continue
                val relative = Paths.get(root).relativize(path).toString()
                val text = path.readText()
                val start = System.nanoTime()
                try {
                    sources.add(Source(relative, text, MacroCalls.find(MacroLexer.lex(text, findAntt = true))))
                } catch (failure: ExpansionFailure) {
                    unreadable.add(failure.error.name, "$relative:${lineOf(text, failure.offset)}")
                }
                lexNanos += System.nanoTime() - start
            }
        }
        line("files: ${sources.size} read, ${unreadable.counts.values.sum()} with brackets that the token reader can't match")
        for ((kind, samples) in unreadable.samples) for (sample in samples) line("    $kind  $sample")
        line("token reading: ${lexNanos / 1_000_000} ms")

        val byFile = HashMap<String, MutableList<Definition>>()
        val byCrate = HashMap<String, MutableMap<String, Definition>>()
        val exported = HashMap<String, Definition>()
        val malformed = Tally()
        var parsed = 0
        var excluded = 0
        var builtins = 0
        var deriveMacros = 0
        for (source in sources) {
            for (site in source.sites) {
                if (!site.isDefinition) continue
                if (isExcluded(source.path)) {
                    excluded++
                    continue
                }
                val rules = source.text.subSequence(site.rulesStart, site.end)
                when (val result = MacroDefinition.parse(rules)) {
                    is MacroDefinition.ParseResult.Malformed -> malformed.add(
                        result.error.name, "${source.path}:${lineOf(source.text, site.rulesStart + maxOf(result.offset, 0))} ${site.definedName}",
                    )
                    is MacroDefinition.ParseResult.Parsed -> {
                        parsed++
                        if (result.definition.isBuiltin) builtins++
                        if (result.definition.hasDeriveRules) deriveMacros++
                        val isExported = isExported(source.text, site.pathStart)
                        val definition = Definition(site.definedName!!, source.path, site.pathStart, isExported, result.definition)
                        byFile.getOrPut(source.path) { ArrayList() }.add(definition)
                        byCrate.getOrPut(source.crate) { HashMap() }.putIfAbsent(definition.name, definition)
                        if (isExported && source.path.contains("/library/")) {
                            val known = exported[definition.name]
                            if (known == null || libraryRank(source.path) < libraryRank(known.file)) exported[definition.name] = definition
                        }
                    }
                }
            }
        }
        line()
        line("definitions: $parsed parsed, ${malformed.counts.values.sum()} failed, $excluded left out under ${EXCLUDED.joinToString()}")
        line("    of those parsed: $builtins built in, $deriveMacros with `derive()` rules")
        for ((kind, count) in malformed.counts) {
            line("    $kind: $count")
            for (sample in malformed.samples[kind].orEmpty()) line("        $sample")
        }

        // 2. Every call whose macro the crude lookup finds.
        val expander = MacroExpander()
        val outcomes = Tally()
        val failing = HashMap<String, Tally>()
        val unknown = Tally()
        var tried = 0
        var expanded = 0
        var recovered = 0
        var unbalanced = 0
        var expandNanos = 0L
        var slowest = 0L
        var slowestCall = ""
        var argumentChars = 0L
        var expansionChars = 0L
        val nested = Tally()
        val nestedFailing = HashMap<String, Tally>()
        var fullNanos = 0L
        var fullChars = 0L
        var fullFailed = 0
        var fullUnbalanced = 0
        var leftCalls = 0
        val left = Tally()
        var unreadExpansions = 0
        val unreadNames = Tally()
        for (source in sources) {
            if (isExcluded(source.path)) continue
            for (site in source.sites) {
                if (site.isDefinition) continue
                val name = site.path.substringAfterLast("::")
                val definition = find(name, source, site.pathStart, byFile, byCrate, exported)
                if (definition == null || !definition.macro.hasCallRules) {
                    unknown.add(name)
                    continue
                }
                tried++
                val arguments = source.text.subSequence(site.argumentsStart, site.argumentsEnd)
                argumentChars += arguments.length
                // A call that has to give a literal at once finds its macro as crudely as any other.
                val context = ExpansionContext(
                    hooks = object : ExpansionHooks {
                        override fun resolveMacro(path: String): MacroDefinition? =
                            find(path.substringAfterLast("::"), source, site.pathStart, byFile, byCrate, exported)?.macro
                    },
                )
                val start = System.nanoTime()
                val result = expander.expand(definition.macro, arguments, context)
                val took = System.nanoTime() - start
                expandNanos += took
                if (took > slowest) {
                    slowest = took
                    slowestCall = "${source.path}:${lineOf(source.text, site.pathStart)} $name! (${arguments.length} characters)"
                }
                when (result) {
                    is ExpansionResult.Expanded -> {
                        expanded++
                        expansionChars += result.text.length
                        if (result.recovered != null) recovered++
                        try {
                            MacroLexer.lex(result.text, findAntt = true)
                        } catch (failure: ExpansionFailure) {
                            unbalanced++
                            outcomes.add("UNBALANCED_EXPANSION", "${source.path}:${lineOf(source.text, site.pathStart)} $name!")
                        }
                    }
                    is ExpansionResult.Failed -> {
                        val at = if (result.callOffset >= 0) site.argumentsStart + result.callOffset else site.pathStart
                        outcomes.add(
                            result.error.name,
                            "${source.path}:${lineOf(source.text, at)} $name!  ${snippet(source.text, at)}",
                        )
                        failing.getOrPut(result.error.name) { Tally() }.add(name)
                        continue
                    }
                }

                // The same call with every call that it writes, and those in turn.
                val fullStart = System.nanoTime()
                val full = expander.expandFully(
                    definition.macro, arguments, context,
                    onFailure = { path, failure ->
                        val inner = path.substringAfterLast("::")
                        nested.add(failure.error.name, "${source.path}:${lineOf(source.text, site.pathStart)} $name! -> $inner!")
                        nestedFailing.getOrPut(failure.error.name) { Tally() }.add(inner)
                    },
                ) { path ->
                    find(path.substringAfterLast("::"), source, site.pathStart, byFile, byCrate, exported)?.let { ResolvedMacro(it.macro) }
                }
                fullNanos += System.nanoTime() - fullStart
                when (full) {
                    is ExpansionResult.Failed -> {
                        fullFailed++
                        nested.add("whole: ${full.error.name}", "${source.path}:${lineOf(source.text, site.pathStart)} $name!")
                    }
                    is ExpansionResult.Expanded -> {
                        fullChars += full.text.length
                        try {
                            val tokens = MacroLexer.lex(full.text, findAntt = true)
                            for (call in MacroCalls.find(tokens)) {
                                if (call.isDefinition) continue
                                leftCalls++
                                left.add(call.path.substringAfterLast("::"))
                            }
                            val unread = unreadAt(tokens, site)
                            if (unread >= 0) {
                                unreadExpansions++
                                nested.add(
                                    "not read by the fallback grammar",
                                    "${source.path}:${lineOf(source.text, site.pathStart)} $name!  ...${snippet(full.text, maxOf(0, unread - 25))}",
                                )
                                unreadNames.add(name)
                            }
                        } catch (failure: ExpansionFailure) {
                            fullUnbalanced++
                            nested.add("UNBALANCED_EXPANSION", "${source.path}:${lineOf(source.text, site.pathStart)} $name!")
                        }
                    }
                }
            }
        }
        line()
        line("calls: $tried tried, $expanded expanded, ${tried - expanded} failed, ${unknown.counts.values.sum()} with no macro found")
        line("    expanded with an error that the IDE passes over: $recovered")
        line("    expansions whose brackets don't match: $unbalanced")
        line("    time: ${expandNanos / 1_000_000} ms for $argumentChars characters of arguments and $expansionChars of expansion")
        line("    slowest: ${slowest / 1_000_000} ms, $slowestCall")
        for ((kind, count) in outcomes.counts) {
            line("    $kind: $count")
            failing[kind]?.let { names -> line("        most often: " + names.top(12).joinToString { "${it.first} ${it.second}" }) }
            for (sample in outcomes.samples[kind].orEmpty()) line("        $sample")
        }
        line("    no macro found, most often: " + unknown.top(25).joinToString { "${it.first} ${it.second}" })

        line()
        line("the same calls with the calls that they write: $fullFailed failed as a whole, $fullUnbalanced with brackets that don't match")
        line("    time: ${fullNanos / 1_000_000} ms for $fullChars characters of expansion")
        line("    calls left in the expansions: $leftCalls, most often: " + left.top(25).joinToString { "${it.first} ${it.second}" })
        line("    expansions that the fallback grammar doesn't read to their end: $unreadExpansions, most often: " +
            unreadNames.top(25).joinToString { "${it.first} ${it.second}" })
        for ((kind, count) in nested.counts) {
            line("    $kind: $count")
            nestedFailing[kind]?.let { names -> line("        most often: " + names.top(12).joinToString { "${it.first} ${it.second}" }) }
            for (sample in nested.samples[kind].orEmpty()) line("        $sample")
        }

        // 3. Every derive.
        val derives = Tally()
        val failingDerives = Tally()
        var deriveNanos = 0L
        for (source in sources) {
            if (isExcluded(source.path) || !source.text.contains("#[derive")) continue
            val tokens = MacroLexer.lex(source.text, findAntt = true)
            val session = ReferenceFragmentParser().open(tokens)
            // A type in a macro's rules is no type yet.
            val definitions = source.sites.filter { it.isDefinition }
            var index = 0
            while (index < tokens.size) {
                val inRules = definitions.firstOrNull { tokens.start(index) >= it.pathStart && tokens.start(index) < it.end }
                if (inRules != null) {
                    index = tokens.indexAt(inRules.end)
                    continue
                }
                val isDerive = tokens.isA(index, MacroTokenKind.POUND) && tokens.isA(index + 1, MacroTokenKind.OPEN_BRACKET) &&
                    tokens.spells(index + 2, "derive") && tokens.isA(index + 3, MacroTokenKind.OPEN_PAREN)
                if (!isDerive) {
                    index++
                    continue
                }
                val end = session.fragmentEndAt(FragmentKind.ITEM, index, tokens.start(index))
                val names = source.text.subSequence(tokens.end(index + 3), tokens.start(tokens.after(index + 3) - 1))
                    .split(',').map { it.trim() }.filter { it.isNotEmpty() }
                index = tokens.after(index + 1)
                if (end < 0) {
                    derives.add("item not read", "${source.path}:${lineOf(source.text, tokens.start(index))}")
                    continue
                }
                val item = source.text.subSequence(tokens.start(index - 1).let { source.text.lastIndexOf("#[derive", it) }, end)
                val start = System.nanoTime()
                for (name in names) {
                    if (BuiltinDerives.isBuiltin(name)) {
                        val impl = BuiltinDerives.expand(name, item)
                        derives.add(if (impl == null) "built in, no impl" else "built in, impl written", if (impl == null) "${source.path} $name" else null)
                        continue
                    }
                    val definition = find(name.substringAfterLast("::"), source, tokens.start(index), byFile, byCrate, exported)
                    if (definition == null || !definition.macro.hasDeriveRules) {
                        derives.add("macro not found: $name")
                        continue
                    }
                    when (val result = expander.expandDerive(definition.macro, item)) {
                        is ExpansionResult.Expanded -> derives.add("macro, expanded")
                        is ExpansionResult.Failed -> {
                            derives.add("macro, failed: ${result.error}", "${source.path}:${lineOf(source.text, tokens.start(index))} $name")
                            failingDerives.add(name)
                        }
                    }
                }
                deriveNanos += System.nanoTime() - start
            }
        }
        line()
        line("derives: ${derives.counts.values.sum()} in ${deriveNanos / 1_000_000} ms")
        for ((kind, count) in derives.counts) {
            line("    $kind: $count")
            for (sample in derives.samples[kind].orEmpty()) line("        $sample")
        }
        if (failingDerives.counts.isNotEmpty()) line("    failing most often: " + failingDerives.top(10).joinToString { "${it.first} ${it.second}" })

        println(report)
        File(System.getenv("RATTLE_CORPUS_REPORT") ?: "build/macro-corpus-report.txt").writeText(report.toString())
    }

    private fun find(
        name: String,
        source: Source,
        offset: Int,
        byFile: Map<String, List<Definition>>,
        byCrate: Map<String, Map<String, Definition>>,
        exported: Map<String, Definition>,
    ): Definition? {
        val inFile = byFile[source.path].orEmpty().filter { it.name == name }
        inFile.lastOrNull { it.offset < offset }?.let { return it }
        inFile.firstOrNull()?.let { return it }
        byCrate[source.crate]?.get(name)?.let { return it }
        return exported[name]
    }

    /** With `RATTLE_CORPUS_ALL` set, nothing is left out: that shows what the programs that are written to fail do. */
    private fun isExcluded(path: String): Boolean = System.getenv("RATTLE_CORPUS_ALL").isNullOrBlank() && EXCLUDED.any { path.contains(it) }

    /**
     * Reads an expansion with [ReferenceFragmentParser] as what its call has to be: one expression, or
     * statements and items. It gives the offset at which that stops before the end, or -1. This is a coarse
     * test of the expansion's text, since that grammar looks into no brackets.
     */
    private fun unreadAt(tokens: MacroTokens, site: MacroCallSite): Int {
        if (tokens.size == 0) return -1
        val session = ReferenceFragmentParser().open(tokens)
        val before = site.before
        val after = site.after
        val startsStatement = before == null || before == MacroTokenKind.SEMICOLON || before == MacroTokenKind.OPEN_BRACE ||
            before == MacroTokenKind.CLOSE_BRACE || before == MacroTokenKind.CLOSE_BRACKET
        val endsStatement = after == null || after == MacroTokenKind.SEMICOLON || after == MacroTokenKind.CLOSE_BRACE ||
            site.delimiter == Delimiter.BRACE
        if (!(startsStatement && endsStatement)) {
            val end = session.fragmentEndAt(FragmentKind.EXPR, 0, tokens.start(0))
            if (end == tokens.end(tokens.size - 1)) return -1
            // A call may also be a pattern or a type.
            for (kind in listOf(FragmentKind.PAT, FragmentKind.TY)) {
                if (session.fragmentEndAt(kind, 0, tokens.start(0)) == tokens.end(tokens.size - 1)) return -1
            }
            return maxOf(end, 0)
        }
        var index = 0
        while (index < tokens.size) {
            if (tokens.isA(index, MacroTokenKind.SEMICOLON)) {
                index++
                continue
            }
            // An inner attribute, or an attribute before a statement.
            if (tokens.isA(index, MacroTokenKind.POUND)) {
                val open = if (tokens.isA(index + 1, MacroTokenKind.BANG)) index + 2 else index + 1
                if (tokens.isA(open, MacroTokenKind.OPEN_BRACKET)) {
                    val isItem = session.fragmentEndAt(FragmentKind.ITEM, index, tokens.start(index))
                    index = if (isItem > 0) tokens.indexAt(isItem) else tokens.after(open)
                    continue
                }
            }
            val end = session.fragmentEndAt(FragmentKind.STMT, index, tokens.start(index))
            if (end <= tokens.start(index)) return tokens.start(index)
            val next = tokens.indexAt(end)
            if (next <= index) return tokens.start(index)
            index = next
        }
        return -1
    }

    /** `std` lends its macros before the crates below it do. */
    private fun libraryRank(path: String): Int = when {
        path.contains("/rust/std/") || path.contains("/library/std/") -> 0
        path.contains("/rust/core/") || path.contains("/library/core/") -> 1
        path.contains("/library/alloc/") -> 2
        else -> 3
    }

    /** Whether a `#[macro_export]` stands before the definition, with only attributes and comments between. */
    private fun isExported(text: String, offset: Int): Boolean {
        val attribute = text.lastIndexOf("#[macro_export", offset)
        if (attribute < 0) return false
        val between = text.substring(attribute, offset)
        return !between.contains('}') && !between.contains(';')
    }

    private fun lineOf(text: String, offset: Int): Int {
        var line = 1
        for (index in 0 until minOf(maxOf(offset, 0), text.length)) if (text[index] == '\n') line++
        return line
    }

    private fun snippet(text: String, offset: Int): String {
        val start = maxOf(0, minOf(offset, text.length))
        return text.substring(start, minOf(text.length, start + 70)).replace('\n', ' ')
    }

    private companion object {
        const val SAMPLES = 12

        /**
         * The programs under these are written to fail, many of them in their macros: each has a `.stderr`
         * with the errors that the compiler has to report for it.
         */
        val EXCLUDED = listOf("/tests/errors/", "/tests/language/errors/")
    }
}
