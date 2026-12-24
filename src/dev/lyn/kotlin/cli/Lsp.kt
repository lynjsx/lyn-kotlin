package dev.lyn.kotlin.cli

import dev.lyn.LynConfig
import dev.lyn.LynErrors.CompileError
import dev.lyn.LynProject
import dev.lyn.json.LynJson
import dev.lyn.kotlin.compiler.Front
import dev.lyn.kotlin.compiler.Index
import dev.lyn.kotlin.compiler.Known
import dev.lyn.kotlin.compiler.KotlinCompiler
import dev.lyn.kotlin.compiler.Source
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * `lynk lsp`: errors while typing, completion, hover, going to a definition and the outline of a file, for every
 * editor that speaks the Language Server Protocol. The errors are the ones of `lynk check`, with the open files as they
 * are in the editor. Names and types come from the last state of the project that compiled.
 */
class Lsp(private val input: InputStream, private val output: OutputStream) {
    private val open = LinkedHashMap<Path, String>()
    private val checks = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "lynk-lsp-check").apply { isDaemon = true } }
    private val waiting = HashMap<Path, ScheduledFuture<*>>()
    private val indexes = HashMap<Path, Index>() // by the project's folder
    private val told = HashMap<Path, Set<String>>() // the files with errors at last
    private var over = false

    /** Answers until the editor says exit; the exit status. */
    fun run(): Int {
        while (true) {
            val body = try { read() ?: return 1 } catch (e: java.io.IOException) { return 1 }
            val m = try { LynJson.parse(body) as? Map<*, *> } catch (e: Exception) { null } ?: continue
            val id = m["id"]
            val method = m["method"] as? String ?: continue
            if (method == "exit") return if (over) 0 else 1
            val params = m["params"] as? Map<*, *> ?: emptyMap<String, Any?>()
            try {
                val result = answer(method, params, id != null)
                if (id != null) send(mapOf("id" to id, "result" to result))
            } catch (e: Unknown) {
                if (id != null) send(mapOf("id" to id, "error" to mapOf("code" to -32601, "message" to "lynk lsp doesn't know $method")))
            } catch (e: Exception) {
                if (id != null) send(mapOf("id" to id, "error" to mapOf("code" to -32603, "message" to (e.message ?: e.toString()))))
            }
        }
    }

    private class Unknown : RuntimeException()

    private fun answer(method: String, p: Map<*, *>, asked: Boolean): Any? {
        when (method) {
            "initialize" -> return mapOf("serverInfo" to mapOf("name" to "lynk", "version" to LynConfig.VERSION), "capabilities" to mapOf(
                "textDocumentSync" to mapOf("openClose" to true, "change" to 1, "save" to true),
                "completionProvider" to mapOf("triggerCharacters" to listOf(".", "<", "@", " ")),
                "hoverProvider" to true, "definitionProvider" to true, "documentSymbolProvider" to true,
            ))
            "shutdown" -> { over = true; return null }
            "textDocument/didOpen" -> { val d = p["textDocument"] as Map<*, *>; path(d)?.let { changed(it, d["text"] as String) } }
            "textDocument/didChange" -> path(p["textDocument"] as Map<*, *>)?.let { f -> ((p["contentChanges"] as List<*>).lastOrNull() as? Map<*, *>)?.get("text")?.let { changed(f, it as String) } }
            "textDocument/didSave" -> path(p["textDocument"] as Map<*, *>)?.let { later(it, 0) }
            "textDocument/didClose" -> path(p["textDocument"] as Map<*, *>)?.let { synchronized(open) { open.remove(it) }; later(it, 0) }
            "textDocument/hover" -> return at(p)?.let { (file, _, pos) -> known(file, pos)?.let { mapOf("contents" to mapOf("kind" to "markdown", "value" to "```kotlin\n${it.text}\n```")) } ?: help(file, pos) }
            "textDocument/definition" -> return at(p)?.let { (file, _, pos) -> known(file, pos)?.takeIf { it.file != null && it.at >= 0 }?.let(::location) }
            "textDocument/documentSymbol" -> return at(p)?.let { (file, text, _) -> symbols(file, text) } ?: emptyList<Any>()
            "textDocument/completion" -> return at(p)?.let { (file, text, pos) -> complete(file, text, pos) } ?: emptyList<Any>()
            else -> if (asked) throw Unknown()
        }
        return null
    }

    // ----- errors

    private fun changed(file: Path, text: String) {
        synchronized(open) { open[file] = text }
        later(file, 250)
    }

    private fun later(file: Path, ms: Long) = synchronized(waiting) {
        val root = root(file)
        waiting.remove(root)?.cancel(false)
        waiting[root] = checks.schedule({ try { check(root, file) } catch (e: Throwable) { System.err.println("lynk lsp: $e") } }, ms, TimeUnit.MILLISECONDS)
    }

    private fun check(root: Path, file: Path) {
        val now = synchronized(open) { LinkedHashMap(open) }
        val own = Files.isRegularFile(root.resolve("lyn.json"))
        val config = if (own) try { LynConfig.load(root) } catch (e: Exception) { return } else null
        val sources = LinkedHashMap<Path, String>()
        if (config != null) for (d in config.sourceDirs()) if (Files.isDirectory(d)) Files.walk(d).use { s -> s.filter { it.toString().endsWith(".lynk") || it.toString().endsWith(".lkot") }.forEach { val f = it.toAbsolutePath().normalize(); sources[f] = now[f] ?: Files.readString(f) } }
        for ((f, t) in now) if (if (config != null) config.sourceDirs().any { f.startsWith(it.toAbsolutePath().normalize()) } else f == file) sources[f] = t
        if (sources.isEmpty()) return
        val index = Index()
        val errors = KotlinCompiler().check(config, sources, if (config != null) LynProject.helperFiles(config) else emptyList(), index)
        if (index.files.isNotEmpty()) synchronized(indexes) { indexes[root] = index }
        val by = errors.groupBy { Path.of(it.file.ifEmpty { file.toString() }).toAbsolutePath().normalize().toString() }
        val files = by.keys + told[root].orEmpty() + now.keys.filter { it in sources }.map { it.toString() }
        told[root] = by.keys
        for (f in files) send(mapOf("method" to "textDocument/publishDiagnostics", "params" to mapOf("uri" to Path.of(f).toUri().toString(), "diagnostics" to by[f].orEmpty().map { problem(it, sources[Path.of(f)]) })))
    }

    private fun problem(e: CompileError, text: String?): Map<String, Any?> {
        val line = text?.lines()?.getOrNull(e.line - 1).orEmpty()
        val from = (e.col - 1).coerceIn(0, line.length)
        val word = Regex("\\w+").find(line, from)?.takeIf { it.range.first == from }?.value?.length ?: 1
        return mapOf("range" to mapOf("start" to spot(e.line - 1, from), "end" to spot(e.line - 1, from + word)), "severity" to 1, "source" to "lynk", "message" to e.rawMessage)
    }

    // ----- what is there

    private fun index(file: Path): Index? = synchronized(indexes) { indexes[root(file)] }

    private fun known(file: Path, pos: Int): Known? {
        val text = text(file) ?: return null
        val word = wordAt(text, pos) ?: return null
        val all = index(file)?.files?.get(file.toString()) ?: return null
        // The text may have changed since: the same name that is nearest
        return all.filter { it.name == word.value }.minByOrNull { Math.abs(it.from - word.range.first) * 2 + if (it.declared) 1 else 0 }
    }

    private fun wordAt(text: String, pos: Int): MatchResult? {
        var a = pos.coerceIn(0, text.length)
        while (a > 0 && text[a - 1].isJavaIdentifierPart()) a--
        return Regex("[A-Za-z_]\\w*").find(text, a)?.takeIf { it.range.first == a && pos <= it.range.last + 1 }
    }

    private fun help(file: Path, pos: Int): Any? {
        val text = text(file) ?: return null
        val w = wordAt(text, pos) ?: return null
        val name = if (w.range.first > 0 && text[w.range.first - 1] == '@') "@" + w.value else w.value
        return HELP[name]?.let { mapOf("contents" to mapOf("kind" to "markdown", "value" to it)) }
    }

    private fun location(k: Known): Any? {
        val f = Path.of(k.file!!)
        val t = text(f) ?: return null
        val s = Source(t, "")
        val from = spot(s.line(k.at) - 1, s.col(k.at) - 1)
        return mapOf("uri" to f.toUri().toString(), "range" to mapOf("start" to from, "end" to mapOf("line" to from["line"], "character" to from["character"]!! + k.name.length)))
    }

    private fun symbols(file: Path, text: String): List<Any> {
        val u = try { Front(text, file.toString(), "ui").run() } catch (e: CompileError) { return emptyList() }
        return u.functions.map { f ->
            val from = spot(u.source.line(f.pos) - 1, u.source.col(f.pos) - 1)
            val range = mapOf("start" to from, "end" to mapOf("line" to from["line"], "character" to from["character"]!! + f.name.length))
            mapOf("name" to f.name, "kind" to if (f.component) 5 else 12, "detail" to f.annotations.joinToString(" ") { "@" + it.name }, "range" to range, "selectionRange" to range)
        }
    }

    // ----- completion

    private fun complete(file: Path, text: String, pos: Int): List<Any> {
        var a = pos
        while (a > 0 && text[a - 1].isJavaIdentifierPart()) a--
        val before = text.getOrNull(a - 1)
        val index = index(file)
        if (before == '@') return ANNOTATIONS.map { item(it, 14, HELP["@$it"]) }
        if (before == '<') return TAGS.map { item(it, 25, null) } + index?.top.orEmpty().filter { it.key[0].isUpperCase() && it.value.first.startsWith("fun ") }.map { item(it.key, 7, it.value.first) }
        if (before == '.') {
            val type = chain(text, a - 1, file, index)
            OBJECTS[type]?.let { return it.map { (n, d) -> item(n, 2, d) } }
            return index?.members?.get(type).orEmpty().map { item(it.name, if (it.function) 2 else 5, it.text) }
        }
        val tag = Regex("<([A-Za-z][\\w.]*)(?:\\s+[\\w:-]+(?:=(?:\"[^\"]*\"|\\{[^<>]*\\}))?)*\\s+$").find(text.substring(maxOf(0, a - 600), a))
        if (tag != null) {
            val own = index?.top?.get(tag.groupValues[1])?.first
            if (own != null) return Regex("(\\w+): ([^,=)]+(?:\\([^)]*\\)[^,=)]*)?)").findAll(own.substringAfter('(').substringBeforeLast(')')).map { item(it.groupValues[1], 10, it.value) }.toList() + item("key", 10, "Tells the items of a list apart")
            return (ATTRIBUTES + EVENTS).map { item(it, 10, null) }
        }
        val here = index?.files?.get(file.toString()).orEmpty().filter { it.declared }.distinctBy { it.name }.map { item(it.name, 6, it.text) }
        val app = index?.top.orEmpty().filter { (n, _) -> here.none { (it as Map<*, *>)["label"] == n } }.map { (n, v) -> item(n, if (v.first.startsWith("class")) 7 else 3, v.first) }
        return here + app + WORDS.map { item(it, 3, HELP[it]) } + OBJECTS.keys.map { item(it, 7, null) } + KEYWORDS.map { item(it, 14, null) }
    }

    /** The type of what stands in front of the dot: names, calls and brackets, from left to right. */
    private fun chain(text: String, dot: Int, file: Path, index: Index?): String {
        val parts = ArrayList<String>()
        var i = dot
        while (true) {
            if (text.getOrNull(i - 1) == '?') i--
            while (i > 0 && (text[i - 1] == ')' || text[i - 1] == '}' || text[i - 1] == ']')) {
                var depth = 0
                while (i > 0) { i--; if (text[i] in ")}]") depth++ else if (text[i] in "({[" && --depth == 0) break }
                while (i > 0 && text[i - 1] == ' ') i--
            }
            val end = i
            while (i > 0 && text[i - 1].isJavaIdentifierPart()) i--
            if (i == end) return if (parts.isEmpty() && text.getOrNull(end - 1) == '"') "kotlin.String" else ""
            parts.add(0, text.substring(i, end))
            if (text.getOrNull(i - 1) == '.') i-- else break
        }
        if (parts.size == 1 && parts[0] in OBJECTS) return parts[0]
        val first = index?.files?.get(file.toString()).orEmpty().filter { it.name == parts[0] && it.type != "" }.minByOrNull { Math.abs(it.from - i) }
        var type = first?.type ?: return ""
        for (p in parts.drop(1)) type = index?.members?.get(type)?.firstOrNull { it.name == p }?.type?.ifEmpty { null } ?: return ""
        return type
    }

    private fun item(label: String, kind: Int, detail: String?): Map<String, Any?> = buildMap { put("label", label); put("kind", kind); if (detail != null) put("detail", detail) }

    // ----- places and messages

    private fun spot(line: Int, col: Int) = mapOf("line" to line, "character" to col)

    private fun path(document: Map<*, *>): Path? {
        val uri = document["uri"] as? String ?: return null
        return if (uri.startsWith("file:")) Path.of(URI(uri)).toAbsolutePath().normalize() else null
    }

    private fun text(file: Path): String? = synchronized(open) { open[file] } ?: if (Files.isRegularFile(file)) Files.readString(file) else null

    private fun at(p: Map<*, *>): Triple<Path, String, Int>? {
        val file = path(p["textDocument"] as Map<*, *>) ?: return null
        val t = text(file) ?: return null
        val where = p["position"] as? Map<*, *> ?: return Triple(file, t, 0)
        return Triple(file, t, Source(t, "").offset((where["line"] as Number).toInt() + 1, (where["character"] as Number).toInt() + 1))
    }

    /** The project of a file: the nearest folder above it with a lyn.json, or its own. */
    private fun root(file: Path): Path {
        var d = file.parent
        while (d != null) { if (Files.isRegularFile(d.resolve("lyn.json"))) return d; d = d.parent }
        return file.parent
    }

    private fun read(): String? {
        var length = -1
        while (true) {
            val line = StringBuilder()
            while (true) { val c = input.read(); if (c < 0) return null; if (c == '\n'.code) break; if (c != '\r'.code) line.append(c.toChar()); if (line.length > 8192) return null }
            if (line.isEmpty()) { if (length >= 0) break else continue }
            if (line.startsWith("Content-Length:", ignoreCase = true)) length = line.substring(15).trim().toIntOrNull()?.takeIf { it in 0..100_000_000 } ?: return null
        }
        return String(input.readNBytes(length), Charsets.UTF_8)
    }

    private fun send(m: Map<String, Any?>) = synchronized(output) {
        val b = LynJson.stringify(mapOf("jsonrpc" to "2.0") + m).toByteArray()
        output.write("Content-Length: ${b.size}\r\n\r\n".toByteArray())
        output.write(b)
        output.flush()
    }

    companion object {
        private val HELP = mapOf(
            "state" to "`var count by state(0)`: a value that the page follows. It changes in handlers only.",
            "context" to "`var cart by context(\"cart\", listOf<Item>())`: state that components share by its name.",
            "live" to "`val orders by live(\"orders\", listOrders())`: loaded anew when the server calls `liveNotify(\"orders\")`.",
            "isAllowed" to "`isAllowed(\"tasks.delete\")`: whether the visitor has a permission.",
            "validate" to "`validate(data, mapOf(\"email\" to \"required|email\"))`: a problem is a 422 that names the field.",
            "fail" to "`fail(404, \"No such task\")`: refuses the request.",
            "fieldErrors" to "`fieldErrors(e)`: in a handler's catch, the problem of each field.",
            "rawHtml" to "`rawHtml(html)`: text that is HTML already. Never for what somebody else wrote.",
            "liveNotify" to "`liveNotify(\"orders\")`: tells every page that follows the channel.",
            "@Page" to "`@Page(\"/tasks/{id}\")`: the address of a page. A file in ui/pages has the address of its place without one.",
            "@Route" to "`@Route(\"/api/items\", methods = [\"POST\"])`: an endpoint that answers with JSON.",
            "@Rpc" to "`@Rpc`: the browser may call this function. Who may is said by `@Public`, `@Auth` or `@Permission`.",
            "@Public" to "`@Public`: everybody may.", "@Auth" to "`@Auth` or `@Auth(\"admin\")`: only for those who are signed in and have the ability.",
            "@Permission" to "`@Permission(\"tasks.delete\")`: only with this permission.", "@RateLimit" to "`@RateLimit(10, per = 60)`: at most so many requests of one address.",
            "@Shared" to "`@Shared`: the browser may run this function too. Everybody can read its code there.",
            "@Middleware" to "`@Middleware(\"audit\")`: runs middleware that `app.middleware()` registered.",
            "@Admin" to "`@Admin(group = \"Shop\", type = Admin.TABLE, title = \"Orders\")`: a panel of Lyn Admin.",
            "@Service" to "`@Service(\"billing\")`: runs in the process of this service when the app is split.",
        )
        private val ANNOTATIONS = HELP.keys.filter { it[0] == '@' }.map { it.substring(1) }
        private val WORDS = HELP.keys.filter { it[0] != '@' } + listOf("listOf", "mapOf", "setOf", "emptyList", "maxOf", "minOf")
        private val KEYWORDS = "fun val var return if else when for in is null true false data class try catch import private object".split(' ')
        private val TAGS = ("a article aside b button caption code dd details div dl dt em fieldset figure footer form h1 h2 h3 h4 header hr i img input label legend li main nav ol option p pre " +
            "section select small span strong summary svg table tbody td textarea tfoot th thead time tr ul video").split(' ')
        private val ATTRIBUTES = "class id style title href src alt type name value checked disabled placeholder required min max step rows colspan role tabindex permission key target rel for autocomplete aria-label data-reload".split(' ')
        private val EVENTS = "onClick onInput onChange onSubmit onKeyDown onKeyUp onFocus onBlur onScroll onDragStart onDragOver onDrop onDragEnd onMouseEnter onMouseLeave".split(' ')
        private fun methods(c: Class<*>) = c.declaredMethods.filter { java.lang.reflect.Modifier.isPublic(it.modifiers) && !it.name.contains('$') }
            .groupBy { it.name }.map { (n, all) -> n to all.maxBy { it.parameterCount }.let { m -> "$n(${m.parameters.joinToString(", ") { it.name + ": " + it.type.simpleName.replaceFirstChar(Char::uppercaseChar) }})" } }.sortedBy { it.first }
        private val OBJECTS: Map<String, List<Pair<String, String>>> = mapOf(
            "Browser" to methods(dev.lyn.kotlin.Browser::class.java), "Db" to methods(dev.lyn.kotlin.Db::class.java),
            "Page" to methods(dev.lyn.kotlin.Page.Companion::class.java), "Auth" to methods(dev.lyn.kotlin.Auth.Companion::class.java),
        )
    }
}
