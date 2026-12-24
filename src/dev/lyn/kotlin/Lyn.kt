package dev.lyn.kotlin

import dev.lyn.LynConfig
import dev.lyn.LynErrors.HttpError
import dev.lyn.LynErrors.ValidationError
import dev.lyn.LynProject
import dev.lyn.auth.LynAuth
import dev.lyn.http.LynRequest
import dev.lyn.http.LynResponse
import dev.lyn.json.LynJson
import dev.lyn.runtime.ComponentContext
import dev.lyn.runtime.LiveHub
import dev.lyn.runtime.LynBase
import dev.lyn.runtime.LynNode

/** What .env and the system's environment say; the system wins. */
object Env {
    fun get(name: String): String? = dev.lyn.env.LynEnv.get(name)
    fun get(name: String, otherwise: String): String = dev.lyn.env.LynEnv.get(name) ?: otherwise
}

/** The version of Lyn Kotlin. */
val LYN_VERSION: String get() = LynConfig.VERSION

// ---------------------------------------------------------------------------------------------
// Annotations

/** The address of a page: `@Page("/tasks/{id}")` on a component. A file in ui/pages has the address of its place without one. */
@Target(AnnotationTarget.FUNCTION)
annotation class Page(val path: String) {
    /** What the page says about itself, and how it was asked for. */
    companion object {
        fun title(text: String) { P.title(text) }
        fun head(html: String) { P.head(html) }
        fun status(code: Int) { P.status(code) }
        fun header(name: String, value: String) { P.header(name, value) }
        /** Sends the visitor to another page of this site: `if (moved) return Page.redirect("/new")`. */
        fun redirect(path: String, status: Int = 302): LynNode { P.redirect(path, status); return LynNode("") }
        /** Sends the visitor to another site, on purpose. */
        fun redirectExternal(url: String, status: Int = 302): LynNode { P.redirectExternal(url, status); return LynNode("") }
        fun path(): String = P.path()
        fun query(name: String, default: String = ""): String = P.query(name) ?: default
        fun param(name: String): String? = P.param(name)
        fun request(): LynRequest? = P.request()
    }
}
private typealias P = dev.lyn.runtime.Page

/** An endpoint: the function answers at this address, with JSON for whatever it returns. */
@Target(AnnotationTarget.FUNCTION)
annotation class Route(val path: String, val methods: Array<String> = ["GET"])

/**
 * A function that only computes something, and that the browser may run too, in handlers and in markup that follows
 * state: `@Shared fun price(cents: Int) = ...`. Everybody can read its code there.
 */
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY)
annotation class Shared

/** The browser may call this function; who may is said by @Public, @Auth or @Permission. */
@Target(AnnotationTarget.FUNCTION)
annotation class Rpc

/** Everybody may call this function. */
@Target(AnnotationTarget.FUNCTION)
annotation class Public

/** Only for those who are signed in and, with a name in it, have that ability. */
@Target(AnnotationTarget.FUNCTION)
annotation class Auth(val ability: String = "") {
    /** Who is signed in, and signing in and out: in pages, endpoints and server functions. */
    companion object {
        /** The signed-in user, or null. */
        fun user(): Row? {
            val u = LynAuth.user() as? Map<*, *> ?: return null
            return u.entries.associate { it.key.toString() to it.value }
        }
        /** The user's id, or 0 for a guest. */
        fun id(): Int = user()?.int(LynAuth.idColumn()) ?: 0
        fun can(ability: String): Boolean = LynAuth.can(ability)
        /** The account with this email and password, or null. It takes as long for an address that has no account. */
        fun attempt(email: String, password: String): Row? = LynAuth.attempt(email.trim(), password)
        /** Signs somebody in: the answer sets a session cookie, signed with APP_KEY. */
        fun signIn(user: Row) {
            cookie(LynAuth.startSession(LynResponse.text("", 200), user, P.request()))
            LynAuth.login(LynAuth.stripPassword(user))
        }
        /** Signs out: the cookie is cleared, and the session it named is worth nothing from now on. */
        fun signOut() { cookie(LynAuth.endSession(LynResponse.text("", 200), P.request())) }
        fun hashPassword(password: String): String = LynAuth.hashPassword(password)
        fun verifyPassword(password: String, hash: String): Boolean = LynAuth.verifyPassword(password, hash)
        /** Says who has an ability: `Auth.gate("staff") { it.text("role") == "staff" }`, in app/AppSetup.kt. */
        fun gate(ability: String, allowed: (Row) -> Boolean) {
            LynAuth.defineGate(ability) { u -> (u as? Map<*, *>)?.let { m -> allowed(m.entries.associate { it.key.toString() to it.value }) } ?: false }
        }
        private fun cookie(res: LynResponse) { res.headers["Set-Cookie"]?.let { P.header("Set-Cookie", it) } }
    }
}

/** At most {@code max} requests of one address in {@code per} seconds. */
@Target(AnnotationTarget.FUNCTION)
annotation class RateLimit(val max: Int, val per: Int = 60)

/** Middleware that app.middleware(name, ...) registered, in this order. */
@Target(AnnotationTarget.FUNCTION)
annotation class Middleware(vararg val names: String)

/** This function runs in the process of a service when the app is split. */
@Target(AnnotationTarget.FUNCTION)
annotation class Service(val name: String)

// ---------------------------------------------------------------------------------------------
// What pages use

private fun compiled(what: String): Nothing = throw IllegalStateException("$what only works in a component of a .lynk or .lkot file, where Lyn's compiler reads it")

/** A value that the page follows: `var count by state(0)`. It changes in handlers only. */
fun <T> state(initial: T): T = compiled("state()")

/**
 * An address that the browser asks, and that the page follows: `val weather by call<Weather>("/api/weather?city=$city")`.
 * GET is asked when the page is there, everything else (or with lazy) only by run().
 */
fun <T> call(url: String, method: String = "GET", lazy: Boolean = method != "GET"): LynCall<T> = compiled("call()")

/** What a call has so far. On the server that is nothing: the browser asks. */
class LynCall<T> internal constructor() {
    /** The last good answer. */
    val data: T? get() = null
    /** "idle", "loading", "success" or "error" */
    val status: String get() = "idle"
    val loading: Boolean get() = false
    /** What went wrong, in the server's words. */
    val error: String? get() = null
    /** The problems by field that validate() found. */
    val problems: Map<String, String> get() = emptyMap()
    /** The status of the last answer, or 0. */
    val code: Int get() = 0
    /** How much of what is sent has arrived, 0 to 100. */
    val progress: Int get() = 0
    /** Asks, again too. With something to send: a map, a data class or a file. An older request that is still running is forgotten. */
    fun run(body: Any? = null) { browser() }
}

/** A file that somebody chose, in a handler: `e.target.file`. */
class LynFile internal constructor() {
    val name: String get() = browser()
    val size: Long get() = browser()
    val type: String get() = browser()
}

/** A text as part of an address: "a b" is "a%20b". */
fun urlEncode(text: String): String = java.net.URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20").replace("%21", "!").replace("%27", "'").replace("%28", "(").replace("%29", ")").replace("%7E", "~")

/** Whether the visitor has a permission. */
fun isAllowed(permission: String): Boolean = Base.allowed(permission)

/** Text that is HTML already, and is put into the page as it is. Never for what somebody else wrote. */
fun rawHtml(html: String): LynNode = LynNode(html)

/** Checks input by rules such as mapOf("email" to "required|email"); a problem is a 422 that names the field. */
fun validate(data: Map<String, Any?>, rules: Map<String, String>): Map<String, Any?> = Base.check(data, rules)

/** Refuses a request: `fail(404, "No such task")`. */
fun fail(status: Int, message: String): Nothing = throw HttpError(message, status)

/** Tells every page that follows the channel. */
fun liveNotify(channel: String, payload: Any? = null) { LiveHub.global().notify(channel, payload) }

/** What a server function said about the fields, in a catch of a handler: field to problem. */
fun fieldErrors(error: Throwable): Map<String, String> =
    (error as? ValidationError)?.errors?.entries?.associate { (k, v) -> k to ((v as? List<*>)?.firstOrNull() ?: v).toString() } ?: emptyMap()

private fun browser(): Nothing = throw IllegalStateException("This runs in the browser only")

/** An event in a handler. It exists in the browser only. */
class LynEvent internal constructor() {
    val target: LynElement get() = browser()
    val currentTarget: LynElement get() = browser()
    val type: String get() = browser()
    val key: String get() = browser()
    val code: String get() = browser()
    val ctrlKey: Boolean get() = browser()
    val shiftKey: Boolean get() = browser()
    val altKey: Boolean get() = browser()
    val metaKey: Boolean get() = browser()
    val clientX: Int get() = browser()
    val clientY: Int get() = browser()
    fun preventDefault() { browser() }
    fun stopPropagation() { browser() }
    /** The fields of the form that the event is about, by name. */
    fun form(): Map<String, String> = browser()
    /** What is dragged: a text of the app's own. */
    fun setDragData(text: String) { browser() }
    fun dragData(): String = browser()
}

/** An element of the page in a handler. */
class LynElement internal constructor() {
    val value: String get() = browser()
    val checked: Boolean get() = browser()
    val name: String get() = browser()
    val id: String get() = browser()
    val scrollTop: Int get() = browser()
    /** The chosen file of <input type="file">, or null. */
    val file: LynFile? get() = browser()
    val files: List<LynFile> get() = browser()
    /** The value of data-NAME, or null. */
    fun data(name: String): String? = browser()
    fun focus() { browser() }
    fun reset() { browser() }
}

/** What only a browser can do. All of it is for handlers. */
object Browser {
    fun confirm(question: String): Boolean = browser()
    fun alert(text: String) { browser() }
    /** Shows another page of this site; with reload the browser loads it anew, layout and all, as after signing in. */
    fun navigate(path: String, reload: Boolean = false) { browser() }
    fun reload() { browser() }
    fun log(value: Any?) { browser() }
    fun focus(id: String) { browser() }
    fun copy(text: String) { browser() }
    /** Kept by this visitor's browser. */
    fun load(key: String): String? = browser()
    fun save(key: String, value: String) { browser() }
    fun forget(key: String) { browser() }
    /** Runs the code after so many milliseconds. */
    fun after(milliseconds: Int, action: () -> Unit) { browser() }
}

// ---------------------------------------------------------------------------------------------
// What compiled components call

@PublishedApi internal object Base : LynBase() {
    fun allowed(p: String) = isAllowed(p)
    fun check(data: Map<String, Any?>, rules: Map<String, String>): Map<String, Any?> = validate(data, rules)
    fun child(v: Any?): String = _renderChild(plain(v))
    fun esc(v: String): String = _esc(v)
    /** class takes a list, of which what is null or false is left out, or a map from a name to whether it is there. */
    fun attr(name: String, v: Any?): String = _renderAttr(name, plain(if (name == "class") names(v) else v))
    private fun names(v: Any?): Any? = when (v) {
        is Iterable<*> -> v.filter { it != null && it != false && it != "" }.joinToString(" ").ifEmpty { null }
        is Map<*, *> -> v.filterValues { it == true }.keys.joinToString(" ").ifEmpty { null }
        else -> v
    }
    fun textarea(v: Any?): String = _textareaValue(plain(v))
    fun select(v: Any?, options: String): String = _selectOptions(plain(v), options)
    fun <T> context(key: String, def: T, comp: String): T = _contextGet(key, def, comp)
    fun live(channel: String, rpc: String, args: List<Any?>): Map<String, Any?> = _liveSpec(channel, rpc, args)

    /** Kotlin's own kinds of value as the ones that the renderer knows. */
    private fun plain(v: Any?): Any? = when (v) {
        Unit -> null
        is Array<*> -> v.toList()
        is Sequence<*> -> v.toList()
        is Collection<*> -> v
        is Iterable<*> -> v.toList()
        else -> v
    }
}

/** Written by the compiler on data classes: the properties that have to be given. */
@Target(AnnotationTarget.CLASS)
annotation class Needs(vararg val names: String)

fun lynScope(name: String): LynScope = LynScope(name)

fun lynAllowed(permission: String): Boolean = permission.split('|').any { isAllowed(it.trim()) }

/** Markup: what the block writes. */
inline fun lynNode(write: (LynHtml) -> Unit): LynNode {
    val h = LynHtml()
    write(h)
    return h.node()
}

/** One component while the server draws it. The compiler adds the calls that begin with an underscore. */
class LynScope(private val name: String) {
    private val state = LinkedHashMap<String, Any?>()
    private val props = LinkedHashMap<String, Any?>()
    private var live: LinkedHashMap<String, Any?>? = null

    fun <T> state(name: String, initial: T): T { state[name] = initial; return initial }

    fun <T> context(name: String, key: String, default: T): T {
        val v = Base.context(key, default, this.name)
        state[name] = v
        return v
    }

    /** A value that is loaded anew when somebody tells the channel: `var orders by live("orders", listOrders())`. */
    fun <T> live(name: String, channel: String, value: T): T { state[name] = value; return value }

    fun <T> call(name: String, url: String, method: String = "GET", lazy: Boolean = method != "GET"): LynCall<T> {
        for ((k, v) in listOf("data" to null, "status" to "idle", "loading" to false, "error" to null, "errorData" to null, "code" to 0, "progress" to 0)) state["$name.$k"] = v
        return LynCall()
    }

    fun _live(name: String, channel: String, rpc: String, args: Array<Any?>) {
        (live ?: LinkedHashMap<String, Any?>().also { live = it })[name] = Base.live(channel, rpc, args.map { KotlinValues.wire(it, null) })
    }

    /** Something of the server's that the browser part reads. */
    fun _cap(key: String, value: Any?) { props[key] = value }

    /** Ends an interactive component: its root gets the marks, its state and what it reads go into the page. */
    fun _done(node: LynNode?, modules: String, shape: String): LynNode {
        val ctx = ComponentContext.current()
        val shapes = if (shape == "*") null else KotlinValues.shape(shape)
        if (inside) {
            // In markup that the browser draws again: it takes over the state from here
            if (state.isEmpty()) return node ?: LynNode("")
            val mark = " data-pe-s=\"" + Base.esc(LynJson.stringify(state.mapValues { KotlinValues.wire(it.value, null) })) + "\""
            val h = node?.html() ?: ""
            return LynNode(if (node != null && node.isElement) marked(h, mark) else "<div$mark style=\"display:contents\">$h</div>", true)
        }
        val id = ctx?.nextIslandId() ?: "i1"
        val marks = " data-pe-id=\"$id\" data-pe-comp=\"$name\""
        val html = node?.html() ?: ""
        val out = if (node != null && node.isElement) marked(html, marks) else "<div$marks style=\"display:contents\">$html</div>"
        ctx?.registerIsland(id, name, state.mapValues { KotlinValues.wire(it.value, shapes) }, props.mapValues { KotlinValues.wire(it.value, shapes) }, live ?: emptyMap(),
            if (modules.isEmpty()) emptyList() else modules.split(','), emptyList())
        return LynNode(out, true)
    }

    private val inside = drawn.get() > 0

    private fun marked(html: String, marks: String): String {
        var i = 1
        while (i < html.length && html[i] != ' ' && html[i] != '>' && html[i] != '/') i++
        return html.substring(0, i) + marks + html.substring(i)
    }

    /** From here on the browser draws the component by itself: its returns depend on its state. */
    fun _begin() { drawn.set(drawn.get() + 1) }
    fun _whole(slot: Int, node: LynNode?): LynNode {
        drawn.set(drawn.get() - 1)
        return if (inside) node ?: LynNode("") else LynNode("<!--pe:b:$slot-->" + (node?.html() ?: "") + "<!--/pe:b:$slot-->")
    }

    internal companion object {
        /** How deep this thread is in markup that the browser draws again: no marks of the server's own in there. */
        val drawn: ThreadLocal<Int> = ThreadLocal.withInitial { 0 }
    }
}

/** Writes markup on the server. */
class LynHtml @PublishedApi internal constructor() {
    private val sb = StringBuilder()
    private var depth = 0
    private var roots = 0
    private var other = false
    private var open = false // inside a start tag
    private val tags = ArrayList<String>()
    private var field: Any? = null // the value of a textarea or a select whose content is being written
    private val fields = ArrayList<Any?>()
    private val starts = ArrayList<Int>()

    fun tag(name: String) {
        if (depth == 0) roots++
        depth++
        tags.add(name); fields.add(null); starts.add(0)
        sb.append('<').append(name)
        open = true
    }

    private val plain = LynScope.drawn.get() > 0

    fun _mark(el: Int) { if (!plain) sb.append(" data-pe-e=\"").append(el).append('"') }

    fun attr(name: String, value: Any?) {
        val tag = tags.last().lowercase()
        if (name == "value" && (tag == "textarea" || tag == "select")) { fields[fields.size - 1] = value ?: ""; return }
        sb.append(Base.attr(name, value))
    }

    /** Only for the list that the element is in. */
    fun key(value: Any?) {}

    /** HTML that is trusted: what rawHtml() made, or a LynNode. Text is escaped. */
    fun html(value: Any?) {
        sb.append(" data-pe-html=\"\"")
        fields[fields.size - 1] = Inner(Base.child(value))
    }

    fun on(event: String, handler: (LynEvent) -> Unit) {}
    fun does(event: String, handler: (LynEvent) -> Unit) {}
    @JvmName("doesPlain") fun does(event: String, handler: () -> Unit) {}

    fun open() {
        sb.append('>')
        open = false
        when (val f = fields.last()) {
            null -> {}
            is Inner -> sb.append(f.html)
            else -> if (tags.last().lowercase() == "textarea") sb.append(Base.textarea(f)) else starts[starts.size - 1] = sb.length
        }
    }

    fun end() {
        val tag = tags.removeAt(tags.size - 1)
        val f = fields.removeAt(fields.size - 1)
        val from = starts.removeAt(starts.size - 1)
        if (f != null && f !is Inner && tag.lowercase() == "select") {
            val options = sb.substring(from)
            sb.setLength(from)
            sb.append(Base.select(f, options))
        }
        depth--
        if (tag.lowercase() !in VOID) sb.append("</").append(tag).append('>')
    }

    fun txt(text: String) { if (depth == 0) other = true; if (!filled()) sb.append(Base.esc(text)) }
    fun source(text: String) { sb.append(text) }
    fun put(value: Any?) { if (depth == 0) other = true; if (!filled()) sb.append(Base.child(value)) }

    fun _text(slot: Int, value: Any?) {
        if (plain) { put(value); return }
        if (depth == 0) other = true
        sb.append("<!--pe:t:").append(slot).append("-->").append(Base.child(value)).append("<!--/pe:t:").append(slot).append("-->")
    }
    fun _from(slot: Int) {
        if (depth == 0 && !plain) other = true
        if (!plain) sb.append("<!--pe:b:").append(slot).append("-->")
        LynScope.drawn.set(LynScope.drawn.get() + 1)
    }
    fun _to(slot: Int) {
        LynScope.drawn.set(LynScope.drawn.get() - 1)
        if (!plain) sb.append("<!--/pe:b:").append(slot).append("-->")
    }

    fun comp(name: String, key: Any? = null, render: () -> LynNode?) {
        val level = LynScope.drawn.get()
        val node = try { LynProject.guarded(name) { render() } } finally { LynScope.drawn.set(level) }
        if (depth == 0) { if (node.isElement) roots++ else other = true }
        sb.append(node.html())
    }

    private fun filled(): Boolean = fields.isNotEmpty() && fields.last().let { it is Inner || (it != null && tags.last().lowercase() == "textarea") }

    fun node(): LynNode = LynNode(sb.toString(), roots == 1 && !other)

    private class Inner(val html: String)

    private companion object {
        val VOID = setOf("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr")
    }
}
