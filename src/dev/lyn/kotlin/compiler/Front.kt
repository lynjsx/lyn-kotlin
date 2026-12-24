package dev.lyn.kotlin.compiler

import dev.lyn.Admin
import dev.lyn.LynErrors.CompileError
import dev.lyn.AdminRegistry.AdminMeta
import dev.lyn.compiler.Analyzer.*
import dev.lyn.compiler.JsxAst.*
import dev.lyn.compiler.SourceFile

/** A top-level function of a file, as the source says it. */
class Declared(val name: String, val pos: Int, val component: Boolean, val annotations: List<Annotated>, val params: List<Param>, val returns: String,
               val private: Boolean, val doc: String, var body: String = "", var bodyPos: Int = -1) {
    val states = LinkedHashMap<String, Int>()
    val contexts = ArrayList<ContextVar>()
    fun has(name: String) = annotations.any { it.name == name }
}

class Annotated(val name: String, val pos: Int, val args: List<Pair<String?, String>>) {
    fun arg(name: String, at: Int = -1): String? = args.firstOrNull { it.first == name }?.second ?: if (at >= 0) args.filter { it.first == null }.getOrNull(at)?.second else null
}

/** What the first step finds in a file: the Kotlin to compile (after {@link #link}), and what is declared in it. */
class Unit1(val source: Source, val pkg: String, val packageGiven: Boolean, val functions: List<Declared>, val analysis: Analysis, val tags: Map<String, Int>,
            val imports: Map<String, String>, private val output: Output) {
    val facade: String get() {
        val base = source.file.replace('\\', '/').substringAfterLast('/').let { SourceFile.withoutExtension(it) }
        return pkg + "." + facadeName(base)
    }

    /** The finished Kotlin. components: the package of every component of the project, by its name. */
    fun link(components: Map<String, List<String>>): Generated {
        val head = StringBuilder(if (packageGiven) "" else "package " + pkg.split('.').joinToString(".") { "`$it`" } + "; ")
        for (i in AUTO_IMPORTS) head.append("import ").append(i).append("; ")
        for (tag in tags.keys) {
            if (tag in imports || functions.any { it.name == tag }) continue
            val home = components[tag] ?: continue
            if (pkg !in home) head.append("import ").append(home[0]).append('.').append(tag).append("; ")
        }
        return output.finish(head.toString())
    }

    companion object {
        val AUTO_IMPORTS = listOf("dev.lyn.*", "dev.lyn.kotlin.*", "dev.lyn.runtime.LynNode", "dev.lyn.runtime.LynContext", "dev.lyn.runtime.LiveHub", "dev.lyn.http.*", "dev.lyn.db.*",
            "dev.lyn.cache.*", "dev.lyn.queue.*", "dev.lyn.schedule.*", "dev.lyn.storage.*", "dev.lyn.mail.*", "dev.lyn.auth.*", "dev.lyn.events.*", "dev.lyn.service.*",
            "dev.lyn.env.*", "dev.lyn.LynErrors.*")

        /** Kotlin's name for the class with a file's functions: "sign-in" is Sign_inKt. */
        fun facadeName(base: String): String {
            val clean = base.map { if (it.isLetterOrDigit() || it == '_' || it == '$') it else '_' }.joinToString("")
            return (if (clean[0].isDigit()) "_$clean" else clean.replaceFirstChar { it.uppercaseChar() }) + "Kt"
        }
    }
}

/**
 * The first step: finds the markup and the state in a file and writes them as Kotlin on the same lines. What is
 * reactive and what the browser needs is decided later, with the types that Kotlin's own compiler found (Browser.kt).
 */
class Front(text: String, file: String, private val defaultPackage: String) {
    private val src = Source(text, file)
    private val lex = Lexer(src)
    private val s = text
    private val out = Output(src)
    private val functions = ArrayList<Declared>()
    private val jsx = ArrayList<JsxNode>()
    private val tags = LinkedHashMap<String, Int>()
    private val imports = LinkedHashMap<String, String>()
    private var current: Declared? = null
    private var depth = 0 // of { } in the current component

    fun run(): Unit1 {
        var i = 0
        var pkg: String? = null
        var annotations = ArrayList<Annotated>()
        var private = false
        var declStart = -1
        var copied = 0
        var headerDone = false
        fun reset() { annotations = ArrayList(); private = false; declStart = -1 }
        while (true) {
            val t = lex.next(i)
            if (t.kind == Kind.END) break
            if (!headerDone && !(t.op("@") && s.startsWith("@file:", t.pos)) && !t.id("package")) {
                out.copy(copied, t.pos); copied = t.pos
                out.markHeader(); headerDone = true
            }
            when {
                t.op("@") -> {
                    if (declStart < 0) declStart = t.pos
                    val (a, end) = annotation(t.pos)
                    if (a != null) annotations.add(a)
                    i = end
                }
                t.id("package") && pkg == null && !headerDone -> {
                    var e = t.end
                    val name = StringBuilder()
                    while (true) {
                        val p = lex.next(e)
                        if ((p.kind == Kind.ID && (name.isEmpty() || name.endsWith("."))) || p.op(".")) { name.append(p.text.trim('`')); e = p.end } else break
                    }
                    pkg = name.toString()
                    out.copy(copied, e); copied = e
                    out.add("; ", e)
                    out.markHeader(); headerDone = true
                    i = e
                    if (lex.next(e).op(";")) { i = lex.next(e).end; copied = i }
                }
                t.id("import") -> {
                    var e = t.end
                    val name = StringBuilder()
                    var alias: String? = null
                    while (true) {
                        val p = lex.next(e)
                        if (p.kind == Kind.END || (p.afterNewline) || p.op(";")) break
                        if (p.id("as")) { val a = lex.next(p.end); alias = a.text; e = a.end; break }
                        name.append(p.text.trim('`')); e = p.end
                    }
                    imports[alias ?: name.toString().substringAfterLast('.')] = name.toString()
                    i = e; reset()
                }
                t.id("private") || t.id("internal") -> { if (declStart < 0) declStart = t.pos; private = private || t.id("private"); i = t.end }
                t.kind == Kind.ID && t.text in MODIFIERS -> { if (declStart < 0) declStart = t.pos; i = t.end }
                t.id("fun") -> {
                    out.copy(copied, t.pos)
                    i = function(t, annotations, private, if (declStart < 0) t.pos else declStart)
                    copied = i; reset()
                }
                t.id("class") || t.id("interface") || t.id("object") || t.id("typealias") || t.id("val") || t.id("var") -> {
                    for (a in annotations) if (a.name in GUARDS || a.name in ENTRIES) src.fail(a.pos, "@${a.name} belongs on a function: here nothing would ever ask for it")
                    // up to the next declaration: its code may hold markup (a val of a list of nodes), so it is read like any code
                    out.copy(copied, t.end)
                    i = code(t.end) { n, _ -> n.kind == Kind.END || (n.afterNewline && (n.op("@") || (n.kind == Kind.ID && n.text in STARTS))) }
                    copied = i; reset()
                }
                t.op(";") -> i = t.end
                else -> src.fail(t.pos, "A declaration was expected here (fun, class, val, ...), not `${t.text}`")
            }
        }
        out.copy(copied, s.length)
        if (!headerDone) out.markHeader()
        val name = pkg ?: defaultPackage
        val analysis = Analysis(src.file, s, "", jsx, imports.values.map { "import $it" }, emptyList(), functions.filter { it.component }.map(::component), functions.filter { !it.component }.map(::server))
        return Unit1(src, name, pkg != null, functions, analysis, tags, imports, out)
    }

    // -----------------------------------------------------------------------------------------
    // Declarations

    private fun annotation(at: Int): Pair<Annotated?, Int> {
        var t = lex.next(at + 1)
        var name = t.text
        var end = t.end
        while (true) {
            t = lex.next(end)
            if (t.op(".") || (t.op(":") && !t.afterNewline && name in setOf("file", "get", "set", "field", "param", "property"))) { val n = lex.next(t.end); name = if (t.op(".")) n.text else n.text; end = n.end } else break
        }
        if (s.getOrNull(end) != '(') return Annotated(name, at, emptyList()) to end
        val close = lex.closing(end)
        return Annotated(name, at, arguments(end + 1, close)) to close + 1
    }

    /** The arguments between two positions: name (or null) to the value's code. */
    private fun arguments(from: Int, to: Int): List<Pair<String?, String>> {
        val list = ArrayList<Pair<String?, String>>()
        for ((a, b) in split(from, to)) {
            val first = lex.next(a)
            val eq = lex.next(first.end)
            if (first.kind == Kind.ID && eq.op("=") && eq.pos < b) list.add(first.text to s.substring(lex.skip(eq.end), b).trim())
            else list.add(null to s.substring(lex.skip(a), b).trim())
        }
        return list
    }

    /** The pieces between commas that are in no bracket (nor in the angle brackets of a type). */
    private fun split(from: Int, to: Int): List<Pair<Int, Int>> {
        val list = ArrayList<Pair<Int, Int>>()
        var start = from
        var i = from
        var angle = 0
        while (true) {
            val t = lex.next(i)
            if (t.kind == Kind.END || t.pos >= to) break
            when {
                t.op("(") || t.op("[") || t.op("{") -> { i = lex.closing(t.pos) + 1; continue }
                t.op("<") -> angle++
                t.op(">") -> if (angle > 0) angle--
                t.op(",") && angle == 0 -> { list.add(start to t.pos); start = t.end }
            }
            i = t.end
        }
        if (lex.skip(start) < to) list.add(start to to)
        return list
    }

    private fun parameters(from: Int, to: Int): List<Param> = split(from, to).map { (a, b) ->
        var t = lex.next(a)
        while (t.op("@") || t.id("vararg") || t.id("noinline") || t.id("crossinline")) t = lex.next(if (t.op("@")) annotation(t.pos).second else t.end)
        val colon = lex.next(t.end)
        if (t.kind != Kind.ID || !colon.op(":")) src.fail(t.pos, "A parameter was expected: name: Type")
        var i = colon.end
        var eq = -1
        while (true) {
            val n = lex.next(i)
            if (n.kind == Kind.END || n.pos >= b) break
            if (n.op("=")) { eq = n.pos; break }
            i = if (n.op("(") || n.op("[") || n.op("{")) lex.closing(n.pos) + 1 else n.end
        }
        Param(s.substring(colon.end, if (eq < 0) b else eq).trim(), t.text.trim('`'), if (eq < 0) null else s.substring(eq + 1, b).trim())
    }

    /** A top-level function: copies it, a component's body with its state and markup written as Kotlin. */
    private fun function(fn: Token, annotations: List<Annotated>, private: Boolean, declStart: Int): Int {
        var t = lex.next(fn.end)
        if (t.op("<")) { // type parameters
            var angle = 0
            do { if (t.op("<")) angle++ else if (t.op(">")) angle--; t = lex.next(t.end) } while (angle > 0 && t.kind != Kind.END)
        }
        var name = t
        // An extension's receiver comes before the name
        while (true) {
            val n = lex.next(name.end)
            if (n.op("(")) break
            if (n.kind == Kind.END || n.op("{") || n.op("=")) src.fail(name.pos, "fun ${name.text} needs its parameters in ( )")
            name = n
        }
        val open = lex.next(name.end)
        val close = lex.closing(open.pos)
        val params = parameters(open.end, close)
        var end = close + 1
        var returns = ""
        t = lex.next(end)
        if (t.op(":")) {
            var i = t.end
            while (true) {
                val n = lex.next(i)
                if (n.kind == Kind.END || n.op("{") || n.op("=") || n.op(";") || (n.afterNewline && n.kind == Kind.ID)) break
                i = if (n.op("(")) lex.closing(n.pos) + 1 else n.end
            }
            returns = s.substring(t.end, i).trim()
            end = i
            t = lex.next(end)
        }
        val plain = name.text.trim('`')
        val markup = t.op("=") && lex.next(t.end).let { it.op("<") || (it.op("(") && lex.next(it.end).op("<")) }
        val component = returns.removeSuffix("?") == "LynNode" || (returns == "" && markup)
        val d = Declared(plain, name.pos, component && plain[0].isUpperCase(), annotations, params, returns, private, docBefore(declStart))
        for (other in functions) if (other.name == plain && other.component && d.component) src.fail(name.pos, "Two components are called $plain in this file (the other one is in line ${src.line(other.pos)})")
        functions.add(d)
        out.copy(fn.pos, end)
        if (!d.component) {
            // Markup is fine in any function (a helper that returns a LynNode); state isn't
            if (t.op("=")) {
                out.copy(end, t.end)
                val e = code(t.end) { n, _ -> n.kind == Kind.END || (n.afterNewline && (n.op("@") || (n.kind == Kind.ID && n.text in STARTS))) }
                d.body = s.substring(t.end, e); d.bodyPos = t.end
                return e
            }
            if (!t.op("{")) return end
            out.copy(end, t.end)
            val e = code(t.end) { n, _ -> n.op("}") }
            d.body = s.substring(t.pos, e); d.bodyPos = t.pos
            out.copy(e, lex.next(e).end)
            return lex.next(e).end
        }
        current = d
        depth = 1
        val refs = jsx.size
        val e: Int
        if (t.op("=")) {
            if (!markup) src.fail(t.pos, "Write the component's code in braces: fun $plain(...): LynNode { ... return (<div>...</div>) }")
            if (returns == "") out.add(": LynNode ", end)
            out.lines(end, t.pos)
            out.add("{ val __lyn = lynScope(\"$plain\"); return ", t.pos)
            val first = lex.next(t.end)
            if (first.op("(")) {
                out.copy(t.end, first.end)
                val c = code(first.end) { n, _ -> n.op(")") }
                e = lex.next(c).end
                out.copy(c, e)
            } else {
                out.copy(t.end, first.pos)
                e = markup(first.pos)
            }
            out.add(" }", e)
        } else {
            if (!t.op("{")) src.fail(end, "The body of $plain is missing: { ... }")
            out.copy(end, t.end)
            out.add(" val __lyn = lynScope(\"$plain\"); ", t.end)
            val c = code(t.end) { n, _ -> n.op("}") }
            e = lex.next(c).end
            out.copy(c, e)
        }
        d.bodyPos = t.pos
        d.body = s.substring(t.pos, e) + (refs until jsx.size).joinToString("") { "__lyn_jsx__($it)" }
        current = null
        return e
    }

    /** The first line of the comment right before a declaration. */
    private fun docBefore(pos: Int): String {
        val before = s.substring(0, pos).trimEnd(' ', '\t')
        if (!before.endsWith("\n")) return ""
        val lines = before.dropLast(1).split('\n')
        val last = lines.lastOrNull()?.trim() ?: return ""
        if (last.startsWith("//")) {
            val block = lines.reversed().takeWhile { it.trim().startsWith("//") }.reversed()
            return block.first().trim().removePrefix("///").removePrefix("//").trim()
        }
        if (!last.endsWith("*/")) return ""
        val from = before.lastIndexOf("/*")
        if (from < 0) return ""
        return before.substring(from).removePrefix("/**").removePrefix("/*").removeSuffix("*/").replace("*/", "").lines().map { it.trim().removePrefix("*").trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("@") } ?: ""
    }

    private fun component(d: Declared): CompDef {
        for (a in d.annotations) when (a.name) {
            "Rpc" -> src.fail(a.pos, "@Rpc is for functions the browser calls; ${d.name} is a component")
            "Service" -> src.fail(a.pos, "@Service is for functions; ${d.name} is a component")
            "Admin" -> src.fail(a.pos, "@Admin has no effect on the component ${d.name}: it lists functions in the Admin Console. To protect a page, use @Auth or @Permission")
        }
        val g = guards(d)
        val page = d.annotations.firstOrNull { it.name == "Page" }
        val route = d.annotations.firstOrNull { it.name == "Route" }
        if (page != null && route != null) src.fail(route.pos, "@Page and @Route say the same on a component: keep one")
        val r = (page ?: route)?.let { RouteAnn(path(it), listOf("GET")) }
        val c = CompDef(d.name, d.params, d.body, emptyList(), src.line(d.pos), r, g.auth, g.rate, g.permissions)
        c.bodyLine = src.line(d.bodyPos)
        c.middleware = g.middleware
        for (st in d.states.keys) c.stateVars.add(StateVar(st, ""))
        c.contextVars.addAll(d.contexts)
        return c
    }

    private fun server(d: Declared): FnDef {
        d.annotations.firstOrNull { it.name == "Page" }?.let { src.fail(it.pos, "@Page is for components: a function that returns LynNode and whose name begins with a capital letter") }
        val g = guards(d)
        val route = d.annotations.firstOrNull { it.name == "Route" }?.let { a ->
            RouteAnn(path(a), texts(a.arg("methods", 1), a.pos).ifEmpty { listOf("GET") }.map { it.uppercase() })
        }
        val rpc = d.annotations.firstOrNull { it.name == "Rpc" }
        val admin = d.annotations.firstOrNull { it.name == "Admin" }?.let(::admin)
        val service = d.annotations.firstOrNull { it.name == "Service" }?.let { text(it.arg("name", 0), it.pos) }
        if (rpc != null && route != null) src.fail(rpc.pos, "A function has an address of its own (@Route) or is called by the browser (@Rpc), not both")
        if (rpc != null && d.private) src.fail(rpc.pos, "${d.name}() is private, so the browser can't call it: take @Rpc or private away")
        if (rpc != null && !d.has("Public") && g.auth == null && g.permissions.none { it.enforce() }) {
            src.fail(rpc.pos, "Say who may call ${d.name}() from the browser: @Public (everybody), @Auth (who is signed in), @Auth(\"admin\") or @Permission(\"...\")")
        }
        if (d.has("Public") && (g.auth != null || g.permissions.any { it.enforce() })) {
            src.fail(d.annotations.first { it.name == "Public" }.pos, "@Public lets everybody in, and the other annotation doesn't: keep one")
        }
        val f = FnDef(d.returns.ifEmpty { "Unit" }, d.name, d.params, d.body, src.line(d.pos), route, g.auth, g.rate, g.permissions, admin, d.doc)
        f.bodyLine = src.line(maxOf(0, d.bodyPos))
        f.middleware = g.middleware
        f.service = service
        // Only what asks to be reached is: a function without one of these is the server's own
        f.isPrivate = d.private || (rpc == null && route == null && admin == null && service == null)
        return f
    }

    private class Guards(val auth: AuthAnn?, val rate: RateLimitAnn?, val permissions: List<PermissionAnn>, val middleware: List<String>)

    private fun guards(d: Declared): Guards {
        var auth: AuthAnn? = null
        var rate: RateLimitAnn? = null
        val permissions = ArrayList<PermissionAnn>()
        val middleware = ArrayList<String>()
        for (a in d.annotations) when (a.name) {
            "Auth" -> {
                if (auth != null) src.fail(a.pos, "@Auth is given twice, and only one would count: use @Permission for more")
                auth = AuthAnn(a.arg("ability", 0)?.let { text(it, a.pos) } ?: "")
            }
            "RateLimit" -> {
                if (rate != null) src.fail(a.pos, "@RateLimit is given twice, and only one would count")
                val max = number(a.arg("max", 0), a, "max") ?: src.fail(a.pos, "@RateLimit needs max: @RateLimit(max = 10, per = 60)")
                val per = number(a.arg("per", 1), a, "per") ?: 60
                if (max <= 0 || per <= 0) src.fail(a.pos, "@RateLimit's max and per must be at least 1")
                rate = RateLimitAnn(max, per)
            }
            "Permission" -> permissions.add(PermissionAnn(text(a.arg("value", 0), a.pos).ifBlank { src.fail(a.pos, "@Permission needs a name: @Permission(\"tasks.delete\")") },
                a.arg("label")?.let { text(it, a.pos) } ?: "", a.arg("group")?.let { text(it, a.pos) } ?: "", a.arg("description")?.let { text(it, a.pos) } ?: "",
                a.arg("fallback")?.let { text(it, a.pos) } ?: "", when (a.arg("enforce")) { null, "true" -> true; "false" -> false; else -> src.fail(a.pos, "enforce is true or false") }))
            "Middleware" -> {
                val names = a.args.flatMap { texts(it.second, a.pos) }
                if (names.isEmpty()) src.fail(a.pos, "@Middleware needs the name of one: @Middleware(\"audit\")")
                middleware.addAll(names)
            }
        }
        return Guards(auth, rate, permissions, middleware)
    }

    private fun path(a: Annotated): String {
        val p = text(a.arg("path", 0) ?: a.arg("value"), a.pos)
        if (!p.startsWith("/")) src.fail(a.pos, "@${a.name} needs an address that begins with /, such as @${a.name}(\"/tasks\")")
        return p
    }

    private fun number(code: String?, a: Annotated, name: String): Int? = code?.let { it.replace("_", "").toIntOrNull() ?: src.fail(a.pos, "@${a.name}: $name is a whole number written out, not `$it`") }

    /** The text of a string literal. The guards are read before the code is compiled, so they can't be computed. */
    private fun text(code: String?, pos: Int): String {
        val c = code?.trim() ?: ""
        CONSTANTS[c]?.let { return it }
        if (c.length < 2 || c[0] != '"' || c.startsWith("\"\"\"") || lexEnd(c) != c.length || Regex("\\$[A-Za-z_{]").containsMatchIn(c)) src.fail(pos, "A text in quotes was expected here" + if (c.isEmpty()) "" else ", not `$c`")
        return unescape(c.substring(1, c.length - 1))
    }

    private fun lexEnd(c: String) = Lexer(Source(c, src.file)).string(0)

    private fun texts(code: String?, pos: Int): List<String> {
        val c = code?.trim() ?: return emptyList()
        if (c.startsWith("[") || c.startsWith("arrayOf(")) {
            val l = Lexer(Source(c, src.file))
            val list = ArrayList<String>()
            var i = c.indexOfFirst { it == '[' || it == '(' } + 1
            while (true) {
                val t = l.next(i)
                if (t.op("]") || t.op(")") || t.kind == Kind.END) break
                if (!t.op(",")) list.add(text(t.text, pos))
                i = t.end
            }
            return list
        }
        return listOf(text(c, pos))
    }

    private fun admin(a: Annotated): AdminMeta {
        fun str(n: String) = a.arg(n)?.let { text(it, a.pos) } ?: ""
        fun flag(n: String): Boolean? = when (val v = a.arg(n)) { null, "\"\"" -> null; "true", "\"true\"" -> true; "false", "\"false\"" -> false; else -> src.fail(a.pos, "@Admin: $n is true or false, not `$v`") }
        val known = setOf("group", "type", "title", "description", "icon", "order", "groupOrder", "ability", "fields", "columns", "confirm", "danger", "autoLoad", "submitLabel", "hidden")
        for ((n, _) in a.args) if (n == null || n !in known) src.fail(a.pos, "@Admin takes named options such as title = \"...\"" + if (n != null) "; it has no option `$n`" else "")
        val fields = LinkedHashMap<String, Map<String, Any?>>()
        a.arg("fields")?.let { code ->
            val f = Front(code, src.file, "")
            var i = 1
            while (true) {
                val t = f.lex.next(i)
                if (t.kind == Kind.END || t.op("]")) break
                if (t.op(",")) { i = t.end; continue }
                var e = t.end
                while (f.s.getOrNull(e) != '(' && e < code.length) e++
                val close = f.lex.closing(e)
                val field = LinkedHashMap<String, Any?>()
                for ((n, v) in f.arguments(e + 1, close)) {
                    if (n == null) src.fail(a.pos, "Admin.Field takes named options: Admin.Field(name = \"email\", label = \"E-mail\")")
                    field[if (n == "defaultValue") "default" else n] = when (n) { "options" -> texts(v, a.pos); "rows" -> v.toIntOrNull() ?: 3; "required" -> text(v, a.pos).takeIf { it.isNotEmpty() }?.let { it == "true" }; else -> text(v, a.pos) }
                }
                val name = field.remove("name") as? String ?: src.fail(a.pos, "Admin.Field needs the name of a parameter")
                fields[name] = field
                i = close + 1
            }
        }
        val type = str("type").ifEmpty { Admin.ACTION }
        return try {
            AdminMeta(str("group"), type, str("title"), str("description"), str("icon"), number(a.arg("order"), a, "order") ?: 100, number(a.arg("groupOrder"), a, "groupOrder"), str("ability"),
                fields, texts(a.arg("columns"), a.pos), str("confirm"), flag("danger") ?: false, flag("autoLoad"), str("submitLabel"), flag("hidden") ?: false)
        } catch (e: RuntimeException) {
            src.fail(a.pos, e.message ?: "@Admin can't be read")
        }
    }

    // -----------------------------------------------------------------------------------------
    // Code with markup in it

    /** Copies code from {@code from} until {@code stop} says so at depth 0; returns where the token that stopped it is. */
    private fun code(from: Int, stop: (Token, Boolean) -> Boolean): Int {
        val stack = ArrayDeque<Pair<Char, Boolean>>() // bracket, and whether a condition's ( ) that markup may follow
        var i = from
        var copied = from
        var prev: Token? = null
        var afterCondition = false
        var statement = true
        while (true) {
            val t = lex.next(i)
            if (stack.isEmpty() && stop(t, statement)) { out.copy(copied, t.pos); return t.pos }
            if (t.kind == Kind.END) src.fail(from, "The code that begins here has no end: a bracket is missing")
            if (t.op("<") && startsMarkup(t, prev, afterCondition)) {
                out.copy(copied, t.pos)
                i = markup(t.pos)
                copied = i
                prev = Token(Kind.OP, ")", i - 1, i, false)
                afterCondition = false; statement = false
                continue
            }
            val c = current
            val begins = statement || t.afterNewline || prev == null || prev.op(";") || prev.op("{")
            if (c != null && begins && (t.id("var") || t.id("val"))) {
                val e = signal(c, t, copied)
                if (e > 0) { i = e; copied = e; prev = Token(Kind.OP, "(", e - 1, e, false); stack.addLast('(' to false); afterCondition = false; statement = false; continue }
            }
            if (c != null && t.id("fun") && begins) {
                val b = localFunction(t)
                if (b > 0) {
                    out.copy(copied, b + 1); copied = b + 1
                    out.add(shadows(c, b, skipValue(b + 1)), b + 1)
                    stack.addLast('{' to false); depth++
                    i = b + 1; prev = Token(Kind.OP, "{", b, b + 1, false); statement = true; afterCondition = false
                    continue
                }
            }
            afterCondition = false
            statement = false
            if (t.op("@") && prev?.end != t.pos) lex.next(t.end).let { if (it.pos == t.end && it.kind == Kind.ID && (it.text in GUARDS || it.text in ENTRIES)) src.fail(t.pos, "@${it.text} has no effect here: it belongs on a function of the file, outside of others and of classes") }
            if (t.kind == Kind.OP) when (t.text) {
                "(" -> stack.addLast('(' to (prev != null && (prev.id("if") || prev.id("while") || prev.id("for") || prev.id("when"))))
                "[" -> stack.addLast('[' to false)
                "{" -> { stack.addLast('{' to false); depth++; statement = true }
                ")", "]", "}" -> {
                    val o = stack.removeLastOrNull()
                    if (o == null || Lexer.CLOSES[o.first] != t.text[0]) src.fail(t.pos, "This ${t.text} closes nothing" + if (o != null) ": ${Lexer.CLOSES[o.first]} was expected" else "")
                    afterCondition = o.second
                    if (t.text == "}") depth--
                }
                ";" -> statement = true
                "->" -> statement = true
            }
            prev = t
            i = t.end
        }
    }

    /** Whether < begins markup: never behind a value, where it compares, or a name, where it is a type's bracket. */
    private fun startsMarkup(t: Token, prev: Token?, afterCondition: Boolean): Boolean {
        val c = s.getOrNull(t.end) ?: return false
        if (!(c.isLetter() || c == '>' || c == '_')) return false
        if (prev == null || afterCondition) return true
        return when (prev.kind) {
            Kind.OP -> !(prev.text == ")" || prev.text == "]" || prev.text == "}" || prev.text == "!!" || prev.text == "++" || prev.text == "--") || t.afterNewline
            Kind.ID -> prev.text == "return" || prev.text.startsWith("return@") || prev.text == "else" || prev.text == "in" || (t.afterNewline && prev.text != "fun")
            else -> t.afterNewline
        }
    }

    /** `var n by state(2)` and its like, written as a call that gets the variable's name; returns the position behind its ( or 0. */
    private fun signal(c: Declared, kw: Token, copied: Int): Int {
        val name = lex.next(kw.end)
        if (name.kind != Kind.ID) return 0
        var t = lex.next(name.end)
        val typeFrom = t.pos
        if (t.op(":")) {
            t = lex.next(t.end)
            var angle = 0
            while (t.kind != Kind.END && !(angle == 0 && (t.id("by") || t.op("=") || t.afterNewline))) {
                if (t.op("<")) angle++ else if (t.op(">")) angle--
                t = lex.next(if (t.op("(")) lex.closing(t.pos) + 1 else t.end)
            }
        }
        if (!t.id("by")) {
            if (t.op("=")) {
                val f = lex.next(t.end)
                val p = lex.next(f.end)
                if (f.id("state") && (p.op("(") || p.op("<"))) src.fail(t.pos, "State is written with `by`: var ${name.text} by state(...)")
            }
            return 0
        }
        val f = lex.next(t.end)
        if (f.text !in SIGNALS) return 0
        var p = lex.next(f.end)
        var typesTo = f.end
        if (p.op("<")) {
            var angle = 0
            do { if (p.op("<")) angle++ else if (p.op(">")) angle--; typesTo = p.end; p = lex.next(p.end) } while (angle > 0 && p.kind != Kind.END)
        }
        if (!p.op("(")) return 0
        if (depth != 1) src.fail(kw.pos, "${f.text}() belongs at the top of the component, not in a block, a loop or a function: the page has to know it before anything is drawn")
        val plain = name.text.trim('`')
        if (f.text == "state" && kw.id("val")) src.fail(kw.pos, "State that never changes is an ordinary value: write `val $plain = ...`, or `var $plain by state(...)`")
        if (plain in c.states) src.fail(name.pos, "$plain is there twice in ${c.name}")
        c.states[plain] = name.pos
        if (f.text == "context") {
            val close = lex.closing(p.pos)
            val parts = split(p.end, close)
            if (parts.isNotEmpty()) c.contexts.add(ContextVar(plain, s.substring(parts[0].first, parts[0].second).trim(), parts.getOrNull(1)?.let { s.substring(it.first, it.second).trim() }))
        }
        out.copy(copied, kw.pos)
        out.add("val", kw.pos)
        out.copy(kw.end, typeFrom.coerceAtMost(t.pos))
        if (typeFrom < t.pos) out.copy(typeFrom, t.pos)
        out.add("=", t.pos)
        out.copy(t.end, f.pos)
        out.add("__lyn.", f.pos)
        out.copy(f.pos, typesTo)
        out.lines(typesTo, p.pos)
        val empty = lex.next(p.end).op(")")
        out.add("(\"$plain\"" + if (empty) "" else ", ", p.pos)
        return p.end
    }

    /** The { of a local function's body, or 0 when it has none. */
    private fun localFunction(fn: Token): Int {
        var t = lex.next(fn.end)
        while (t.kind != Kind.END && !t.op("(") && !t.op("{") && !t.op("=")) t = lex.next(t.end)
        if (!t.op("(")) return 0
        t = lex.next(lex.closing(t.pos) + 1)
        if (t.op(":")) { t = lex.next(t.end); while (t.kind != Kind.END && !t.op("{") && !t.op("=") && !t.afterNewline) t = lex.next(if (t.op("(")) lex.closing(t.pos) + 1 else t.end) }
        return if (t.op("{")) t.pos else 0
    }

    /** Handlers get variables of their own for the state they change: `count++` in them compiles, and the browser part sees the state. */
    private fun shadows(c: Declared, from: Int, to: Int): String {
        if (c.states.isEmpty()) return ""
        val written = LinkedHashSet<String>()
        val own = ArrayList<Pair<String, Int>>() // what the handler declares itself under a name of the state, and how deep
        var depth = 0
        var several = false // in val (a, b) = ...
        var prev: Token? = null
        var i = from
        while (true) {
            val t = try { lex.next(i) } catch (e: CompileError) { break } // (text of markup inside the handler)
            if (t.kind == Kind.END || t.pos >= to) break
            val name = t.text.trim('`')
            val declares = prev != null && (prev.text == "val" || prev.text == "var")
            if (t.op("{")) depth++
            if (t.op("}")) { depth--; own.removeAll { it.second > depth } }
            if (several && t.op(")")) several = false
            if (declares && t.op("(")) several = true
            if (t.kind == Kind.ID && name in c.states && (declares || several && prev?.op(":") != true)) own.add(name to depth)
            else if (t.kind == Kind.ID && name in c.states && own.none { it.first == name } && !(prev != null && (prev.op(".") || prev.op("?.") || prev.op("::")))) {
                val n = lex.next(t.end)
                if ((n.kind == Kind.OP && n.text in ASSIGNS) || (prev != null && (prev.op("++") || prev.op("--")) && !t.afterNewline)) written.add(name)
            }
            prev = t
            i = t.end
        }
        return written.joinToString("") { " var `$it` = `$it`; " }
    }

    // -----------------------------------------------------------------------------------------
    // Markup

    private var nested: ArrayList<JsxNode>? = null

    /** Markup in code: an expression whose value is a LynNode. Returns the position behind it. */
    private fun markup(at: Int): Int {
        out.add("lynNode { __h -> ", at)
        val outer = nested
        val (node, end) = element(at)
        out.add("}", end)
        if (outer != null) outer.add(node) else jsx.add(node)
        return end
    }

    private fun quote(t: String): String {
        val sb = StringBuilder("\"")
        for (c in t) when (c) {
            '"' -> sb.append("\\\""); '\\' -> sb.append("\\\\"); '$' -> sb.append("\\$"); '\n' -> sb.append("\\n"); '\r' -> sb.append("\\r"); '\t' -> sb.append("\\t")
            else -> if (c < ' ' || c == '\u2028' || c == '\u2029') sb.append("\\u%04x".format(c.code)) else sb.append(c)
        }
        return sb.append('"').toString()
    }

    private fun name(from: Int): Int {
        var i = from
        while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_' || s[i] == '-' || s[i] == ':' || s[i] == '.')) i++
        return i
    }

    /** White space and comments inside a tag; copies its line breaks. */
    private fun gap(from: Int): Int { val e = lex.skip(from); out.lines(from, e); return e }

    /** Writes the element at {@code at} as calls on __h; returns it for the graph, and the position behind it. */
    private fun element(at: Int): Pair<JsxNode, Int> {
        val line = src.line(at)
        if (s.getOrNull(at + 1) == '>') {
            val kids = ArrayList<JsxNode>()
            val end = children(at, "", at + 2, kids)
            return Fragment(kids, line) to end
        }
        val nameEnd = name(at + 1)
        val tag = s.substring(at + 1, nameEnd)
        return if (tag[0].isUpperCase()) componentTag(at, tag, nameEnd, line) else htmlTag(at, tag, nameEnd, line)
    }

    private class Written(val name: String, val pos: Int, val from: Int, val to: Int, val kind: Char) // kind: s text, e expression, b alone

    /** Reads one attribute without writing anything. */
    private fun attribute(at: Int, tag: String): Written {
        if (s[at] == '{') src.fail(at, "Attributes are written one by one in Lyn: <$tag title={x}>, not {...x}")
        val e = name(at)
        if (e == at) src.fail(at, "An attribute or > was expected in <$tag>, not `${s[at]}`")
        val name = s.substring(at, e)
        val eq = lex.skip(e)
        if (s.getOrNull(eq) != '=') return Written(name, at, e, e, 'b')
        val v = lex.skip(eq + 1)
        return when (s.getOrNull(v)) {
            '"', '\'' -> {
                var c = v + 1
                while (c < s.length && s[c] != s[v]) c = if (s.startsWith("\${", c)) lex.closing(c + 1) + 1 else c + 1
                if (c >= s.length) src.fail(v, "The text of $name has no closing ${s[v]}")
                BRACED.find(s.substring(v + 1, c))?.let {
                    src.fail(v + 1 + it.range.first, "In quotes ${it.value} is only text. Write \$${it.value.trim('{', '}')} as in any string of Kotlin, or $name={...}")
                }
                Written(name, at, v + 1, c, 's')
            }
            '{' -> Written(name, at, v + 1, -1, 'e')
            else -> src.fail(v, "The value of $name is text in quotes or Kotlin in braces: $name=\"...\" or $name={...}")
        }
    }

    /** An attribute's value in quotes: text as in HTML, with $name and ${...} as in the strings of Kotlin. */
    private fun quoted(from: Int, to: Int) {
        val marks = (from until to).filter { s[it] == '$' && it + 1 < to && (s[it + 1] == '{' || s[it + 1].isLetter() || s[it + 1] == '_') }
        if (marks.isEmpty()) { out.add(quote(decode(s.substring(from, to))), from); out.lines(from, to); return }
        out.add("(\"\"", from)
        var i = from
        for (m in marks) {
            if (m < i) continue // one inside the braces of another
            out.add(" + ${quote(decode(s.substring(i, m)))} + ", i)
            out.lines(i, m)
            out.add("\"\${", m)
            if (s[m + 1] == '{') i = lex.next(code(m + 2) { n, _ -> n.op("}") }).end
            else {
                i = m + 1
                while (i < to && (s[i].isLetterOrDigit() || s[i] == '_')) i++
                out.copy(m + 1, i)
            }
            out.add("}\"", i)
        }
        out.add(" + ${quote(decode(s.substring(i, to)))})", i)
        out.lines(i, to)
    }

    /** The code of an attribute value in braces, up to the } that ends it; writes it. */
    private fun value(from: Int, what: String): Int {
        val first = lex.next(from)
        if (first.op("}")) src.fail(from, "$what={} is empty: write its value")
        val e = code(from) { n, _ -> n.op("}") }
        return lex.next(e).end
    }

    /** A handler's lambda, with variables for the state it changes. {@code from} is behind the attribute's {. */
    private fun handler(from: Int, what: String, label: String, event: Boolean = false): Int {
        val c = current
        val open = lex.next(from)
        val close = skipValue(open.end)
        val behind = lex.next(close + 1)
        if (!behind.op("}")) src.fail(behind.pos, "$what={{ ... }} ends here: `}` was expected")
        out.lines(from, open.pos)
        out.add("$label@", open.pos)
        out.copy(open.pos, open.end)
        // { e -> ... }: the variables go behind the arrow
        var body = open.end
        var t = lex.next(body)
        var plain = true
        var named = false
        while (plain && t.pos < close) {
            when {
                t.op("->") -> { out.copy(body, t.end); body = t.end; plain = false; named = true }
                t.kind == Kind.ID && !t.id("if") && !t.id("when") || t.op(",") || t.op(":") || t.op(".") || t.op("?") || t.op("<") || t.op(">") -> t = lex.next(t.end)
                t.op("(") -> t = lex.next(lex.closing(t.pos) + 1)
                else -> plain = false
            }
        }
        // An event has a name or none: `it` in a list's handler is the list's
        if (event && !named) out.add(" lynEvent -> ", body)
        if (c != null) out.add(shadows(c, body, close), body)
        val e = code(body) { n, _ -> n.op("}") }
        out.copy(e, e + 1)
        out.lines(e + 1, behind.pos)
        return behind.end
    }

    private fun htmlTag(at: Int, tag: String, nameEnd: Int, line: Int): Pair<JsxNode, Int> {
        val attrs = ArrayList<Attr>()
        val kids = ArrayList<JsxNode>()
        val outer = nested
        nested = kids
        val guard = guard(at, tag, nameEnd)
        out.add("__h.tag(${quote(tag)}); ", at)
        var i = nameEnd
        val seen = HashSet<String>()
        while (true) {
            i = gap(i)
            if (i >= s.length) src.fail(at, "<$tag> has no end: > is missing")
            if (s[i] == '>' || s.startsWith("/>", i)) break
            if (s[i] == '/') src.fail(i, "/> was expected here")
            val a = attribute(i, tag)
            if (!seen.add(a.name.lowercase())) src.fail(a.pos, "<$tag> has the attribute ${a.name} twice")
            attrs.add(Attr(a.name, when (a.kind) { 's' -> "string"; 'b' -> "bool"; else -> "expr" }, if (a.kind == 'e') "" else s.substring(a.from, a.to), src.line(a.pos)))
            val n = if (a.name == "className") "class" else if (a.name == "htmlFor") "for" else a.name
            val isEvent = n.length > 2 && n.startsWith("on") && n[2].isUpperCase()
            if (n.lowercase() == "srcdoc") src.fail(a.pos, "srcdoc isn't allowed: a page inside a page can't be kept safe")
            when {
                n == "permission" -> { out.lines(a.pos, a.to + 1); i = a.to + 1 }
                isEvent -> {
                    if (a.kind != 'e') src.fail(a.pos, "${a.name} needs a handler: ${a.name}={{ ... }}")
                    val event = EVENTS[n] ?: n.substring(2).lowercase()
                    out.lines(a.pos, a.from)
                    val lambda = lex.next(a.from).op("{") && lex.next(lex.closing(lex.next(a.from).pos) + 1).op("}")
                    if (lambda) {
                        out.add("__h.on(${quote(event)}) ", a.pos)
                        i = handler(a.from, a.name, n, event = true)
                        out.add("; ", i)
                    } else {
                        out.add("__h.does(${quote(event)}, ", a.pos)
                        i = value(a.from, a.name)
                        out.add("); ", i)
                    }
                }
                n.lowercase().startsWith("on") && a.kind != 'e' -> src.fail(a.pos, "Handlers are Kotlin in Lyn: ${"on" + n.substring(2).replaceFirstChar { it.uppercaseChar() }}={{ ... }}, not JavaScript in quotes")
                n.lowercase().startsWith("on") -> src.fail(a.pos, "An event's name has a capital letter behind on: ${"on" + n.substring(2).replaceFirstChar { it.uppercaseChar() }}")
                a.kind == 'b' -> { out.add("__h.attr(${quote(n)}, true); ", a.pos); i = a.to }
                a.kind == 's' -> { out.add("__h.attr(${quote(n)}, ", a.pos); out.lines(a.pos, a.from); quoted(a.from, a.to); out.add("); ", a.to); i = a.to + 1 }
                else -> {
                    out.lines(a.pos, a.from)
                    out.add(if (n == "html") "__h.html(" else if (n == "key") "__h.key(" else "__h.attr(${quote(n)}, ", a.pos)
                    i = value(a.from, a.name)
                    out.add("); ", i)
                }
            }
        }
        out.add("__h.open(); ", i)
        val end: Int
        if (s.startsWith("/>", i)) end = i + 2
        else if (tag.lowercase() in VOID) {
            end = i + 1
            if (s.startsWith("</$tag>", end)) src.fail(end, "<$tag> has no content and no </$tag>")
        }
        else if (tag.lowercase() == "script" || tag.lowercase() == "style") {
            // Text as it is: braces belong to CSS and JavaScript
            val close = Regex("</${Regex.escape(tag)}\\s*>").find(s, i + 1) ?: src.fail(at, "<$tag> is never closed: </$tag> is missing")
            val inner = s.substring(i + 1, close.range.first)
            if (inner.trim().startsWith("{") && inner.trim().endsWith("}") && tag.lowercase() == "style") {
                end = children(at, tag, i + 1, kids, closeCall = false)
            } else {
                out.add("__h.source(${quote(inner)}); ", i + 1)
                out.lines(i + 1, close.range.last + 1)
                end = close.range.last + 1
            }
        }
        else end = children(at, tag, i + 1, kids, closeCall = false)
        out.add("__h.end(); ", end)
        if (guard) out.add("}; ", end)
        nested = outer
        return Element(tag, attrs, kids, line) to end
    }

    /** Behind an attribute's value, without writing it: finds the closing } although the value may hold markup. */
    private fun skipValue(from: Int): Int {
        val quiet = Front(s, src.file, defaultPackage)
        quiet.current = current?.let { Declared(it.name, it.pos, true, emptyList(), emptyList(), "", false, "").also { q -> q.states.putAll(it.states) } }
        quiet.depth = 5
        return quiet.code(from) { n, _ -> n.op("}") }
    }

    /** permission="...": the element, or the component, is there for those who have it. */
    private fun guard(at: Int, tag: String, nameEnd: Int): Boolean {
        var guard = false
        var i = nameEnd
        while (true) {
            i = lex.skip(i)
            if (i >= s.length || s[i] == '>' || s[i] == '/') return guard
            val a = attribute(i, tag)
            if (a.name == "permission") {
                if (a.kind != 's') src.fail(a.pos, "permission is a name in quotes: permission=\"tasks.delete\"")
                out.add("if (lynAllowed(${quote(decode(s.substring(a.from, a.to)))})) { ", at)
                guard = true
            }
            i = when (a.kind) { 'b' -> a.to; 's' -> a.to + 1; else -> lex.next(skipValue(a.from)).end }
        }
    }

    private fun componentTag(at: Int, tag: String, nameEnd: Int, line: Int): Pair<JsxNode, Int> {
        if (tag.contains('.') || tag.contains('-')) src.fail(at, "A component is named without its package: <${tag.substringAfterLast('.').replace("-", "")}>")
        tags.putIfAbsent(tag, at + 1)
        val attrs = ArrayList<Attr>()
        val kids = ArrayList<JsxNode>()
        val outer = nested
        nested = kids
        val guard = guard(at, tag, nameEnd)
        out.add("__h.comp(\"$tag\"", at)
        // key belongs to the list, not to the component
        var i = nameEnd
        while (true) {
            i = lex.skip(i)
            if (i >= s.length || s[i] == '>' || s[i] == '/') break
            val a = attribute(i, tag)
            val end = when (a.kind) { 'b' -> a.to; 's' -> a.to + 1; else -> lex.next(skipValue(a.from)).end }
            if (a.name == "key") {
                out.add(", ", a.pos)
                if (a.kind == 'e') out.copy(a.from, end - 1) else out.add(quote(decode(s.substring(a.from, a.to))), a.pos)
                if (s.substring(i, end).contains('\n')) src.fail(a.pos, "key={...} goes on one line")
            }
            i = end
        }
        out.add(") { ", at)
        out.add("", at + 1)
        out.copy(at + 1, nameEnd)
        out.add("(", nameEnd)
        i = nameEnd
        val seen = HashSet<String>()
        while (true) {
            i = gap(i)
            if (i >= s.length) src.fail(at, "<$tag> has no end: > is missing")
            if (s[i] == '>' || s.startsWith("/>", i)) break
            if (s[i] == '/') src.fail(i, "/> was expected here")
            val a = attribute(i, tag)
            if (!seen.add(a.name)) src.fail(a.pos, "<$tag> has ${a.name} twice")
            if (a.name.any { it == '-' || it == ':' || it == '.' }) src.fail(a.pos, "${a.name} can't be a parameter of $tag: Kotlin's names have no - in them")
            attrs.add(Attr(a.name, when (a.kind) { 's' -> "string"; 'b' -> "bool"; else -> "expr" }, if (a.kind == 'e') "" else s.substring(a.from, a.to), src.line(a.pos)))
            if (a.name == "key" || a.name == "permission") { i = when (a.kind) { 'b' -> a.to; 's' -> a.to + 1; else -> lex.next(skipValue(a.from)).end }; continue }
            out.add("`", a.pos)
            out.copy(a.pos, a.pos + a.name.length)
            out.add("` = ", a.pos)
            when (a.kind) {
                'b' -> { out.add("true", a.pos); i = a.to }
                's' -> { out.lines(a.pos, a.from); quoted(a.from, a.to); i = a.to + 1 }
                else -> {
                    out.lines(a.pos, a.from)
                    val first = lex.next(a.from)
                    // {{ ... }} is a lambda: a handler of ours that the component calls, or markup it asks for
                    i = if (first.op("{") && lex.next(lex.closingWithMarkup(first.pos)).op("}")) handler(a.from, a.name, a.name) else value(a.from, a.name)
                }
            }
            out.add(", ", i)
        }
        val end: Int
        if (s.startsWith("/>", i)) end = i + 2
        else {
            val textFrom = i + 1
            if (Regex("\\s*</${Regex.escape(tag)}\\s*>").matchesAt(s, textFrom)) {
                val close = s.indexOf('>', textFrom)
                out.lines(textFrom, close); end = close + 1
            } else {
                if ("children" in seen) src.fail(at, "<$tag> gets its children twice: as an attribute and between its tags")
                out.add("children = lynNode { __h -> ", i)
                end = children(at, tag, textFrom, kids, closeCall = false)
                out.add("}", end)
            }
        }
        out.add(") }; ", end)
        if (guard) out.add("}; ", end)
        nested = outer
        return Component(tag, attrs, kids, line) to end
    }

    /** Behind the } of a lambda that may have markup in it. */
    private fun Lexer.closingWithMarkup(open: Int): Int = skipValue(open + 1) + 1

    /** The children of an element up to its end tag; returns the position behind that. */
    private fun children(at: Int, tag: String, from: Int, kids: ArrayList<JsxNode>, closeCall: Boolean = true): Int {
        val outer = nested
        nested = kids
        var i = from
        while (true) {
            var e = i
            while (e < s.length && s[e] != '<' && s[e] != '{') {
                if (s[e] == '}') src.fail(e, "A single } in markup: write {\"}\"} to show one")
                e++
            }
            text(i, e, kids)
            if (e >= s.length) src.fail(at, if (tag == "") "<> is never closed: </> is missing" else "<$tag> is never closed: </$tag> is missing")
            i = e
            if (s[i] == '{') {
                val inner = lex.skip(i + 1)
                if (s.getOrNull(inner) == '}') { out.lines(i, inner); i = inner + 1; continue } // only a comment
                out.add("__h.put(", i)
                val c = code(i + 1) { n, _ -> n.op("}") }
                out.add("); ", c)
                i = lex.next(c).end
                continue
            }
            if (s.startsWith("</", i)) {
                val n = name(i + 2)
                val close = lex.skip(n)
                val closes = s.substring(i + 2, n)
                if (closes != tag) src.fail(i, (if (closes == "") "</>" else "</$closes>") + " closes nothing here: " + (if (tag == "") "</> for the <>" else "</$tag> for the <$tag>") + " in line ${src.line(at)} was expected")
                if (s.getOrNull(close) != '>') src.fail(close, "> was expected")
                out.lines(i, close)
                nested = outer
                return close + 1
            }
            if (s.startsWith("<!--", i)) {
                val c = s.indexOf("-->", i)
                if (c < 0) src.fail(i, "This comment has no end: --> is missing")
                out.lines(i, c); i = c + 3
                continue
            }
            val n = s.getOrNull(i + 1)
            if (n == null || !(n.isLetter() || n == '>' || n == '_')) src.fail(i, "A single < in markup: write {\"<\"} to show one")
            val (node, end) = element(i)
            kids.add(node)
            i = end
        }
    }

    /** Text as JSX reads it: line breaks with the space around them go, a space between words on one line stays. */
    private fun text(from: Int, to: Int, kids: ArrayList<JsxNode>) {
        if (from == to) return
        val raw = s.substring(from, to)
        val lines = raw.split('\n')
        val kept = ArrayList<String>()
        for ((k, l) in lines.withIndex()) {
            var x = l.replace('\t', ' ').replace("\r", "")
            if (k > 0) x = x.trimStart(' ')
            if (k < lines.size - 1) x = x.trimEnd(' ')
            if (x.isNotEmpty()) kept.add(x)
        }
        val t = decode(kept.joinToString(" "))
        if (t.isNotEmpty()) { out.add("__h.txt(${quote(t)}); ", from); kids.add(Text(t)) }
        out.lines(from, to)
    }

    companion object {
        val SIGNALS = setOf("state", "context", "live", "call")
        val GUARDS = setOf("Auth", "Permission", "RateLimit", "Middleware", "Public")
        val ENTRIES = setOf("Page", "Route", "Rpc", "Admin", "Service")
        private val MODIFIERS = setOf("public", "inline", "suspend", "operator", "infix", "tailrec", "data", "sealed", "abstract", "open", "enum", "annotation", "const", "lateinit", "value", "final", "external", "expect", "actual", "inner", "override")
        private val STARTS = MODIFIERS + setOf("fun", "class", "interface", "object", "typealias", "val", "var", "private", "internal", "import")
        private val ASSIGNS = setOf("=", "+=", "-=", "*=", "/=", "%=", "++", "--")
        private val EVENTS = mapOf("onDoubleClick" to "dblclick", "onMount" to "mount")
        private val CONSTANTS = mapOf("Admin.TABLE" to "table", "Admin.STATS" to "stats", "Admin.FORM" to "form", "Admin.ACTION" to "action", "Admin.LOG" to "log", "Admin.DETAIL" to "detail",
            "Admin.CHART" to "chart", "Admin.IMPORT" to "import", "Admin.CUSTOM" to "custom")
        val BRACED = Regex("(?<!\\$)\\{[A-Za-z_][A-Za-z0-9_.]*}")
        val VOID = setOf("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr")
        private val ENTITIES = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to "\u00a0", "copy" to "©", "reg" to "®", "trade" to "™", "hellip" to "…", "mdash" to "—",
            "ndash" to "–", "lsquo" to "‘", "rsquo" to "’", "ldquo" to "“", "rdquo" to "”", "laquo" to "«", "raquo" to "»", "times" to "×", "middot" to "·", "bull" to "•", "larr" to "←", "rarr" to "→",
            "uarr" to "↑", "darr" to "↓", "euro" to "€", "pound" to "£", "yen" to "¥", "cent" to "¢", "deg" to "°", "plusmn" to "±", "frac12" to "½", "check" to "✓", "shy" to "\u00ad", "ensp" to "\u2002",
            "emsp" to "\u2003", "thinsp" to "\u2009", "infin" to "∞", "ne" to "≠", "le" to "≤", "ge" to "≥", "sect" to "§", "para" to "¶", "divide" to "÷", "minus" to "−", "zwnj" to "\u200c", "zwj" to "\u200d")

        fun decode(t: String): String = if ('&' !in t) t else Regex("&(#[xX][0-9a-fA-F]{1,6}|#[0-9]{1,7}|[A-Za-z][A-Za-z0-9]*);").replace(t) { m ->
            val e = m.groupValues[1]
            if (e[0] != '#') ENTITIES[e] ?: m.value
            else (if (e[1] == 'x' || e[1] == 'X') e.substring(2).toInt(16) else e.substring(1).toInt()).let { c -> if (c in 1..0x10FFFF && c !in 0xD800..0xDFFF) String(Character.toChars(c)) else "\uFFFD" }
        }

        fun unescape(t: String): String {
            val sb = StringBuilder()
            var i = 0
            while (i < t.length) {
                if (t[i] != '\\' || i + 1 >= t.length) { sb.append(t[i++]); continue }
                when (val c = t[i + 1]) {
                    'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r'); 'b' -> sb.append('\b')
                    'u' -> { sb.append(t.substring(i + 2, i + 6).toInt(16).toChar()); i += 4 }
                    else -> sb.append(c)
                }
                i += 2
            }
            return sb.toString()
        }
    }
}
