@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package dev.lyn.kotlin.compiler

import dev.lyn.LynErrors.CompileError
import dev.lyn.compiler.JsEmitter.CompMeta
import dev.lyn.kotlin.compiler.Emit.Companion.fq
import dev.lyn.kotlin.compiler.Emit.Companion.js
import dev.lyn.kotlin.compiler.Emit.Companion.markup
import dev.lyn.kotlin.compiler.Emit.Companion.strip
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.builders.*
import org.jetbrains.kotlin.ir.builders.declarations.buildVariable
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.IrFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import java.util.IdentityHashMap

/**
 * Finds out what of each component moves in the browser, writes the JavaScript for it (Emit.kt), and marks the
 * places in what the server runs. It works on the tree that Kotlin's compiler made: every name and type is known.
 */
class Browser(val job: Job, val module: IrModuleFragment, val context: IrPluginContext) {
    private class Home(val unit: Unit1, val code: Generated)
    private val homes = HashMap<IrFunctionSymbol, Home>()
    private val facts = HashMap<IrFunctionSymbol, Facts>()
    private val edits = ArrayList<() -> Unit>()
    private val places = SourceMap(job.units.values.toList())
    private val html = cls("dev.lyn.kotlin", "LynHtml")
    private val scope = cls("dev.lyn.kotlin", "LynScope")

    private fun cls(pkg: String, name: String) = context.referenceClass(ClassId(FqName(pkg), Name.identifier(name)))!!.owner
    private fun method(c: IrClass, name: String): IrSimpleFunctionSymbol = c.functions.first { it.name.asString() == name }.symbol

    fun run() {
        val components = ArrayList<IrSimpleFunction>()
        for (f in module.files) {
            f.acceptVoidAll { if (it is IrClass && it.isData) needs(it) }
            val (u, g) = job.units[f.fileEntry.name] ?: continue
            val names = u.functions.filter { it.component }.map { it.name }.toSet()
            for (d in f.declarations) {
                val component = d is IrSimpleFunction && d.name.asString() in names && Types.kind(d.returnType) == 'H'
                if (component) { homes[(d as IrSimpleFunction).symbol] = Home(u, g); components.add(d) }
                else d.acceptVoidAll { x ->
                    if (x is IrCall && (fq(x.symbol.owner) == Emit.H + "on" || fq(x.symbol.owner) == Emit.H + "does") && !shared(d))
                        error(u, g, x, "A handler belongs in a component: a function that returns LynNode and whose name begins with a capital letter")
                }
            }
        }
        for (c in components) { homes.getValue(c.symbol).let { c.body?.accept(Drawing(it.unit, it.code), null) }; c.transformChildren(inOrder, null) }
        val plans = components.map { Island(it) }
        for (p in plans) p.plan()
        if (job.errors.isNotEmpty()) return
        for (e in edits) e()
        for (p in plans) p.fn.patchDeclarationParents(p.fn.parent)
    }

    /** What only a browser can do, asked for while the server draws: handlers and functions for them are passed over. */
    private inner class Drawing(val u: Unit1, val g: Generated) : org.jetbrains.kotlin.ir.visitors.IrVisitorVoid() {
        override fun visitElement(element: IrElement) = element.acceptChildren(this, null)
        override fun visitSimpleFunction(declaration: IrSimpleFunction) { if (declaration.name.isSpecial) super.visitSimpleFunction(declaration) }
        override fun visitFunctionExpression(expression: IrFunctionExpression) { if (Types.kind(expression.function.returnType) != 'U') super.visitFunctionExpression(expression) }
        override fun visitCall(expression: IrCall) {
            val name = fq(expression.symbol.owner)
            if (name == Emit.H + "on" || name == Emit.H + "does") return
            if (name.startsWith("dev.lyn.kotlin.Browser.")) error(u, g, expression, "Browser.${expression.symbol.owner.name.asString()}() belongs in a handler: the server draws this, and has no browser")
            if (name == "dev.lyn.kotlin.lynNode") for (a in expression.arguments) (strip(a) as? IrFunctionExpression)?.function?.body?.accept(this, null)
            super.visitCall(expression)
        }
    }

    /** Tells the server which properties of a data class have no default: a class file doesn't say. */
    private fun needs(c: IrClass) {
        val must = c.primaryConstructor?.parameters?.filter { it.defaultValue == null }?.map { it.name.asString() } ?: return
        val annotation = cls("dev.lyn.kotlin", "Needs").primaryConstructor!!
        val b = DeclarationIrBuilder(context, c.symbol)
        c.annotations = c.annotations + org.jetbrains.kotlin.ir.expressions.impl.IrAnnotationImpl(c.startOffset, c.endOffset, annotation.parentAsClass.defaultType, annotation.symbol, 0, 0).apply {
            arguments[0] = b.irVararg(context.irBuiltIns.stringType, must.map { b.irString(it) })
        }
    }

    /** f(b = 1, a = 2) is a block with a name for each argument in Kotlin's tree: here it is a call again. */
    private val inOrder = object : IrElementTransformerVoid() {
        override fun visitBlock(expression: IrBlock): IrExpression {
            super.visitBlock(expression)
            if (expression.origin != IrStatementOrigin.ARGUMENTS_REORDERING_FOR_CALL) return expression
            val call = strip(expression.statements.last() as? IrExpression) as? IrFunctionAccessExpression ?: return expression
            val given = expression.statements.filterIsInstance<IrVariable>().associate { it.symbol to it.initializer }
            for ((i, a) in call.arguments.withIndex()) if (a is IrGetValue) given[a.symbol]?.let { call.arguments[i] = it }
            return call
        }
    }

    private fun shared(d: IrDeclaration) = d.hasAnnotation(SHARED)

    private fun error(u: Unit1, g: Generated, at: IrElement, message: String) {
        val pos = g.source(maxOf(0, at.startOffset))
        job.errors.add(CompileError(message, u.source.file, u.source.line(pos), u.source.col(pos)))
    }

    // -----------------------------------------------------------------------------------------
    // What a component has

    private class Signal(val name: String, val kind: String, val call: IrCall, val variable: IrVariable)

    private inner class Facts(val fn: IrSimpleFunction) {
        val signals = LinkedHashMap<IrValueSymbol, Signal>()
        /** Variables that are computed from state, or hold markup with handlers. */
        val moving = HashSet<IrValueSymbol>()
        val functions = HashSet<IrFunctionSymbol>()
        val local = LinkedHashSet<IrFunctionSymbol>()
        var handlers = false

        init {
            val variables = ArrayList<IrVariable>()
            val locals = ArrayList<IrSimpleFunction>()
            val written = ArrayList<IrSetValue>()
            fn.body?.acceptOutside { x ->
                when {
                    x is IrVariable -> {
                        val c = x.initializer as? IrCall
                        val n = c?.let { fq(it.symbol.owner) } ?: ""
                        if (n.startsWith("dev.lyn.kotlin.LynScope.") && n.substringAfterLast('.') in Front.SIGNALS) signals[x.symbol] = Signal(((c!!.arguments[1]) as IrConst).value as String, n.substringAfterLast('.'), c, x)
                        else variables.add(x)
                    }
                    x is IrSimpleFunction && x.origin == IrDeclarationOrigin.LOCAL_FUNCTION -> { locals.add(x); local.add(x.symbol) }
                    x is IrSetValue -> written.add(x)
                    x is IrCall && fq(x.symbol.owner) == Emit.H + "on" -> handlers = true
                    x is IrCall && fq(x.symbol.owner) == Emit.H + "does" -> if (strip(x.arguments[2]) !is IrGetValue) handlers = true
                }
            }
            var more = true
            while (more) {
                more = false
                for (v in variables) if (v.symbol !in moving && v.initializer?.let { moves(it, emptyMap()) } == true) { moving.add(v.symbol); more = true }
                for (f in locals) if (f.symbol !in functions && (f.body?.let { moves(it, emptyMap()) } == true)) { functions.add(f.symbol); more = true }
                for (w in written) if (w.symbol !in moving && moves(w.value, emptyMap())) { moving.add(w.symbol); more = true }
            }
        }

        fun moves(e: IrElement, names: Map<IrValueSymbol, String>): Boolean {
            var found = false
            e.acceptVoidAll { x ->
                if (found) return@acceptVoidAll
                when (x) {
                    is IrGetValue -> if (x.symbol in signals || x.symbol in moving || x.symbol in names) found = true
                    is IrCall -> {
                        val f = x.symbol.owner
                        if (x.symbol in functions || fq(f) == Emit.H + "on" || fq(f) == Emit.H + "does") found = true
                        else if (homesOrComponent(x)) for (a in x.arguments) if (a != null && handler(a)) found = true
                    }
                    is IrFunctionReference -> if (x.symbol in functions) found = true
                }
            }
            return found
        }

        val interactive: Boolean get() = signals.isNotEmpty() || handlers
    }

    /** Whether an argument is a handler: a function that returns nothing. */
    private fun handler(a: IrExpression) = Types.kind(a.type) == 'F' && ((a.type as? IrSimpleType)?.arguments?.lastOrNull()?.typeOrNull?.let { Types.kind(it) } == 'U') && strip(a) !is IrConst

    private fun homesOrComponent(c: IrCall) = c.symbol in homes || (Types.kind(c.symbol.owner.returnType) == 'H' && c.symbol.owner.name.asString()[0].isUpperCase())

    /** Everything but what is in handlers. */
    private fun IrElement.acceptOutside(visit: (IrElement) -> Unit) {
        accept(object : org.jetbrains.kotlin.ir.visitors.IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                visit(element)
                if (element is IrCall && fq(element.symbol.owner).let { it == Emit.H + "on" || it == Emit.H + "does" }) return
                element.acceptChildren(this, null)
            }
        }, null)
    }

    private fun factsOf(fn: IrSimpleFunction) = facts.getOrPut(fn.symbol) { Facts(fn) }

    // -----------------------------------------------------------------------------------------
    // The parts that both forms of a component have

    private abstract inner class Part(val fn: IrSimpleFunction, override val script: Script) : Component {
        val facts = factsOf(fn)
        val home = homes[fn.symbol]!!
        val emit = Emit(script)

        override fun moves(e: IrElement, names: Map<IrValueSymbol, String>) = facts.moves(e, names)

        override fun guard(cond: IrExpression, yes: Boolean, env: Env): IrExpression? {
            val c = env.captures ?: return null
            return (if (yes) c.mayTrue(cond, env.names) else c.mayFalse(cond, env.names)).make?.invoke()
        }

        /** The name of state that a handler's variable stands for. */
        override fun asked(v: IrValueDeclaration): Pair<String, Int>? {
            val s = facts.signals[v.symbol]?.takeIf { it.kind == "call" } ?: return null
            return s.name to facts.signals.values.filter { it.kind == "call" }.indexOf(s)
        }

        override fun shadow(v: IrValueDeclaration): String? {
            // (inside `chosen?.let { }` Kotlin knows that chosen isn't null, and says so with a cast)
            val g = strip((v as? IrVariable)?.takeIf { it.isVar }?.initializer) as? IrGetValue ?: return null
            return facts.signals[g.symbol]?.takeIf { it.name == v.name.asString() }?.let { "s." + it.name }
        }

        override fun function(f: IrSimpleFunction, at: IrElement, env: Env): Pair<String, String>? {
            if (f.symbol in facts.local) return localFunction(f, env)
            if (!shared(f) && f.correspondingPropertySymbol?.owner?.let(::shared) != true) return null
            script.named[f.symbol]?.let { return it to "" }
            val n = script.name(Emit.plain(f))
            script.named[f.symbol] = n
            val frame = Frame(f.symbol, false)
            val e = Env(frame, HashMap(), null, false, emptyList(), this)
            val home = f.fileOrNull?.let { job.units[it.fileEntry.name] }
            try {
                val ps = parameters(f, e)
                script.parts[f.symbol] = "const $n = ($ps) => ${emit.function(f, e, frame)};".let { if (home != null) places.of(it, home.first) else it }
            } catch (x: Unsupported) {
                if (home != null) error(home.first, home.second, x.at, "${Emit.plain(f)}() is @Shared, and the browser can't do this: ${x.message}")
                throw Unsupported(at, "${Emit.plain(f)}() can't run in the browser (${x.message})")
            }
            return n to ""
        }

        protected fun parameters(f: IrFunction, e: Env): String = f.parameters.map { p ->
            val n = script.name(p.name.asString().let { if (it.startsWith("<") || it.startsWith("$")) "self" else it })
            e.names[p.symbol] = n
            n + (p.defaultValue?.let { " = " + emit.ex(it.expression, e) } ?: "")
        }.joinToString(", ")

        protected abstract fun localFunction(f: IrSimpleFunction, env: Env): Pair<String, String>?

        override fun component(call: IrCall, key: IrExpression?, env: Env, em: Emit): String {
            val target = call.symbol.owner
            if (target.symbol !in homes) throw Unsupported(call, "${target.name.asString()} isn't a component of this app, so the browser can't draw it")
            // With nothing in it that moves, the server draws it and the page has the HTML
            if (env.captures != null && !moves(call, env.names) && !factsOf(target).interactive) env.captures.take(call, env.guards, null)?.let { return it }
            script.modules.add("blocks"); script.modules.add("components")
            val form = form(target, script, call)
            val props = ArrayList<String>()
            var children = "undefined"
            for ((i, p) in target.parameters.withIndex()) {
                val a = call.arguments[i] ?: continue
                val n = p.name.asString()
                if (Types.kind(p.type) == 'F' && !(a is IrConst)) {
                    if (((p.type as IrSimpleType).arguments.lastOrNull()?.typeOrNull?.let { Types.kind(it) }) != 'U') {
                        props.add("$n: ${em.ex(a, env)}")
                        continue
                    }
                    if (!Regex("on[A-Z].*").matches(n)) throw Unsupported(a, "A handler that a component gets has a name such as onPress: call $n of ${target.name.asString()} on${n.replaceFirstChar { it.uppercaseChar() }}")
                    props.add("$n: ${em.handler("prop", a, env)}")
                } else if (Types.kind(p.type) == 'H') {
                    val v = markup(a)?.let { em.kids(it, env, false) } ?: em.shown(a, env)
                    if (n == "children") children = v else props.add("$n: $v")
                } else props.add("$n: ${em.ex(a, env)}")
            }
            val k = key?.let { em.ex(it, env) }
            return "__pe.c($form, {${if (props.isEmpty()) "" else " " + props.joinToString(", ") + " "}}" + (if (children != "undefined" || k != null) ", $children" else "") + (if (k != null) ", $k" else "") + ")"
        }
    }

    /** A component as the browser draws it by itself, for markup that follows state: its name in the script. */
    private fun form(fn: IrSimpleFunction, script: Script, at: IrElement): String {
        script.named[fn.symbol]?.let { return it }
        val n = script.name(fn.name.asString())
        script.named[fn.symbol] = n
        try {
            script.parts[fn.symbol] = places.of("const $n = ${Drawn(fn, script).write()};", homes[fn.symbol]!!.unit)
        } catch (x: Unsupported) {
            val h = homes[fn.symbol]!!
            val line = h.unit.source.line(h.code.source(maxOf(0, x.at.startOffset)))
            throw Unsupported(at, "The browser has to draw <${fn.name.asString()}> here, because it is in markup that follows state or gets a handler, and line $line of ${h.unit.source.file.substringAfterLast('/')} can't run there: ${x.message}")
        }
        return n
    }

    // -----------------------------------------------------------------------------------------
    // Drawn by the browser

    private inner class Drawn(fn: IrSimpleFunction, script: Script) : Part(fn, script) {
        override fun note(x: Unsupported) = false
        private val failed = HashMap<IrValueSymbol, Unsupported>()
        private var inDefaults = false

        override fun value(v: IrValueDeclaration, env: Env): String? {
            shadow(v)?.let { return it }
            failed[v.symbol]?.let { throw Unsupported(it.at, it.message) }
            facts.signals[v.symbol]?.let { if (it.kind == "call") throw Unsupported(it.call, "`${it.name}` is used by what it has: ${it.name}.data, ${it.name}.loading, ${it.name}.run(...). Hand those on") else return "s." + it.name }
            if (v is IrValueParameter && v.parent == fn) return if (inDefaults) throw Unsupported(v, "The value of a parameter that isn't given can't come from another parameter here") else "p." + v.name.asString()
            return null
        }

        override fun localFunction(f: IrSimpleFunction, env: Env): Pair<String, String>? {
            script.named[f.symbol]?.let { return it to "s, p, " }
            return null
        }

        private fun env(target: Boolean): Env {
            val names = HashMap<IrValueSymbol, String>()
            return Env(Frame(if (target) fn.symbol else null, false), names, null, false, emptyList(), this)
        }

        fun write(): String {
            for (s in facts.signals.values) if (s.kind != "state" && s.kind != "context") throw Unsupported(s.call, "${s.kind}() is for components that the server draws")
            val body = (fn.body as IrBlockBody).statements
            val sb = StringBuilder("{ name: ${js(fn.name.asString())}")
            val defaults = fn.parameters.filter { it.defaultValue != null || Types.nullable(it.type) || Types.kind(it.type) == 'H' }
            if (defaults.isNotEmpty()) {
                val e = env(false)
                inDefaults = true
                sb.append(", d: () => ({ ").append(defaults.joinToString(", ") { p -> p.name.asString() + ": " + (p.defaultValue?.let { d -> if (Types.kind(p.type) == 'F' && strip(d.expression) is IrFunctionExpression) emit.handler("prop", d.expression, e) else emit.ex(d.expression, e) } ?: "null") }).append(" })")
                inDefaults = false
            }
            if (facts.signals.isNotEmpty()) {
                val e = env(false)
                val code = StringBuilder()
                val last = facts.signals.values.last().variable
                for (s in body) {
                    if (s is IrVariable) {
                        val sig = facts.signals[s.symbol]
                        if (sig != null) {
                            val n = script.name(sig.name)
                            code.append(" const $n = ${emit.ex(sig.call.arguments[if (sig.kind == "context") 3 else 2]!!, e)};")
                            e.names[s.symbol] = n
                        } else define(s, e, code)
                    }
                    if (s === last) break
                }
                sb.append(", init: (p) => {").append(code).append(" return { ").append(facts.signals.entries.joinToString(", ") { (k, v) -> v.name + ": " + e.names[k] }).append(" }; }")
                contexts(facts)?.let { sb.append(", context: ").append(it); script.modules.add("context") }
            }
            failed.clear()
            val e = env(true)
            sb.append(", render: (s, p) => {")
            val code = StringBuilder()
            for (s in body) {
                if (s is IrVariable) { if (s.symbol !in facts.signals && !(Types.name(s.type) == "dev.lyn.kotlin.LynScope")) define(s, e, code); continue }
                if (s is IrSimpleFunction) {
                    val n = script.name(s.name.asString())
                    script.named[s.symbol] = n
                    val f = Frame(s.symbol, true)
                    val inner = Env(f, HashMap(e.names), null, true, emptyList(), this)
                    val ps = parameters(s, inner)
                    val b = emit.function(s, inner, f)
                    if (f.waits) script.asyncs.add(s.symbol)
                    code.append(" const $n = ${if (f.waits) "async " else ""}(s, p${if (ps == "") "" else ", $ps"}) => $b;")
                    continue
                }
                if ((strip(s as? IrExpression) as? IrCall)?.let { fq(it.symbol.owner).startsWith("dev.lyn.kotlin.Page.") } == true) continue
                code.append(emit.statement(s, e))
            }
            if (e.frame.temps.isNotEmpty()) sb.append(" let ").append(e.frame.temps.joinToString(", ")).append(";")
            return sb.append(code).append(" } }").toString()
        }

        /** A variable; one that the browser can't have is an error only when something needs it. */
        private fun define(v: IrVariable, e: Env, code: StringBuilder) {
            if (Types.name(v.type) == "dev.lyn.kotlin.LynScope") return
            try { code.append(emit.statement(v, e)) } catch (x: Unsupported) { failed[v.symbol] = x }
        }
    }

    private fun contexts(f: Facts): String? {
        val c = f.signals.values.filter { it.kind == "context" }
        if (c.isEmpty()) return null
        return "{ " + c.joinToString(", ") { s ->
            val k = (strip(s.call.arguments[2]) as? IrConst)?.value as? String ?: throw Unsupported(s.call, "context() needs its name written out: context(\"cart\", ...)")
            s.name + ": " + js(k)
        } + " }"
    }

    // -----------------------------------------------------------------------------------------
    // Drawn by the server, and alive in the browser

    private inner class Island(fn: IrSimpleFunction) : Part(fn, Script()) {
        private val derived = HashMap<IrValueSymbol, String>()
        private val keys = HashMap<Any, String>()
        private val events = ArrayList<String>()
        private val texts = ArrayList<String>()
        private val attrs = ArrayList<String>()
        private val blocks = ArrayList<String>()
        private val page = ArrayList<String>()
        private val calls = ArrayList<String>()
        private var elements = 0
        private var spots = 0
        private val b = DeclarationIrBuilder(context, fn.symbol, fn.startOffset, fn.endOffset)
        private lateinit var lyn: IrVariable
        private val later = HashMap<IrFunctionSymbol, Pair<Region, IrSimpleFunction>>()
        private var wholeFrom: IrStatement? = null
        /** What the server worked out ahead, by the expression that it was. */
        private val temps = IdentityHashMap<IrExpression, IrVariable>()
        private var wholeSlot = 0

        private fun env(r: Region?, target: IrFunctionSymbol? = null) = Env(Frame(target, false), HashMap(), r, false, emptyList(), this)

        private fun <T> attempt(at: IrElement, run: () -> T): T? = try { run() } catch (x: Unsupported) { error(home.unit, home.code, if (x.at.startOffset >= 0) x.at else at, x.message); null }

        override fun value(v: IrValueDeclaration, env: Env): String? {
            shadow(v)?.let { return it }
            facts.signals[v.symbol]?.let { if (it.kind == "call") throw Unsupported(it.call, "`${it.name}` is used by what it has: ${it.name}.data, ${it.name}.loading, ${it.name}.run(...). Hand those on") else return "s." + it.name }
            derived[v.symbol]?.let { return "$it(s, p)" }
            if (v is IrValueParameter && v.parent == fn && Types.kind(v.type) == 'F') return "null"
            if (v.symbol in facts.moving && v is IrVariable) throw Unsupported(v, if (v.isVar) "`${v.name.asString()}` is changed while the page is drawn and depends on state. The browser follows values: compute it in one expression (sumOf, count, joinToString, fold, or run { ... })"
                else "`${v.name.asString()}` can't be read here")
            return null
        }

        override fun localFunction(f: IrSimpleFunction, env: Env): Pair<String, String>? {
            script.named[f.symbol]?.let { return it to "s, p, " }
            val (region, _) = later[f.symbol] ?: throw Unsupported(f, "A function in the middle of markup can't be used by the browser: write it at the top of the component")
            val n = script.name(f.name.asString())
            script.named[f.symbol] = n
            val asks = asks(f)
            if (asks) script.asyncs.add(f.symbol)
            val frame = Frame(f.symbol, true)
            val e = Env(frame, HashMap(), region, Types.kind(f.returnType) != 'H' && (writes(f) || asks), emptyList(), this)
            val ps = parameters(f, e)
            val body = emit.function(f, e, frame)
            script.parts[f.symbol] = places.of("const $n = ${if (frame.waits) "async " else ""}(s, p${if (ps == "") "" else ", $ps"}) => $body;", home.unit)
            return n to "s, p, "
        }

        private fun writes(f: IrFunction): Boolean { var w = false; f.acceptVoidAll { if (it is IrVariable && shadow(it) != null || it is IrCall && fq(it.symbol.owner).startsWith("dev.lyn.kotlin.Browser.")) w = true }; return w || Types.kind(f.returnType) == 'U' }

        /** Whether a function asks the server, itself or through another one. */
        private fun asks(f: IrFunction, seen: MutableSet<IrFunctionSymbol> = HashSet()): Boolean {
            if (!seen.add(f.symbol)) return false
            var a = false
            f.acceptVoidAll { if (it is IrCall && (it.symbol.owner.hasAnnotation(RPC) || it.symbol in facts.local && asks(it.symbol.owner, seen))) a = true }
            return a
        }

        override fun note(x: Unsupported): Boolean { error(home.unit, home.code, x.at, x.message); return true }

        fun plan() {
            val body = fn.body as? IrBlockBody ?: return
            lyn = body.statements.firstOrNull() as? IrVariable ?: return
            if (!facts.interactive && !needed(body)) return
            attempt(fn) { body(body.statements) }
            finish(body)
        }

        /** Whether something in it moves although it has no state itself: a component that gets a handler. */
        private fun needed(body: IrBlockBody): Boolean {
            var gives = false
            body.acceptVoidAll { x -> if (x is IrCall && homesOrComponent(x) && x.arguments.any { a -> a != null && handler(a) && strip(a) !is IrGetValue }) gives = true }
            return gives
        }

        // ----- statements of the component

        private fun body(list: MutableList<IrStatement>) {
            for (s in list.toList()) {
                if (wholeFrom != null) return
                when {
                    s === lyn -> {}
                    s is IrVariable && s.symbol in facts.signals -> signal(facts.signals[s.symbol]!!, list)
                    s is IrVariable -> variable(s, list)
                    s is IrSimpleFunction -> { val r = Region(); later[s.symbol] = r to s; edits.add { r.apply(list, s) } }
                    s is IrReturn && s.returnTargetSymbol == fn.symbol -> { attempt(s) { place(s.value) } }
                    s is IrReturn -> {}
                    s is IrExpression -> effect(s, list)
                }
            }
        }

        private fun effect(s: IrExpression, list: MutableList<IrStatement>) {
            val x = strip(s)
            val returns = s.returns()
            if (x is IrWhen && returns) {
                if (x.branches.all { !facts.moves(it.condition, emptyMap()) }) {
                    for (br in x.branches) {
                        val r = br.result
                        if (r is IrContainerExpression) body(r.statements)
                        else if (r is IrReturn) attempt(r) { place(r.value) }
                        if (wholeFrom != null) throw Unsupported(r, "A `return` that depends on state goes behind the ones that depend on the server, not inside them")
                    }
                    return
                }
                whole(s, list)
                return
            }
            if (returns && facts.moves(s, emptyMap())) { whole(s, list); return }
            val c = x as? IrCall
            val n = c?.let { fq(it.symbol.owner) }
            if (c != null && (n == "dev.lyn.kotlin.Page.title" || n == "dev.lyn.kotlin.Page.head") || c != null && n?.endsWith("Page.Companion.title") == true) {
                val a = c.arguments[1]!!
                if (!facts.moves(a, emptyMap())) return
                val r = Region()
                attempt(a) { page.add("{ kind: ${js(n!!.substringAfterLast('.'))}, fn: (s, p) => ${arrow(a, env(r)) { v, e -> emit.ex(v, e) }} }") }
                edits.add { r.apply(list, s) }
                return
            }
            var asks: IrCall? = null
            s.acceptVoidAll { if (it is IrCall && fq(it.symbol.owner) == "dev.lyn.kotlin.LynCall.run") asks = it }
            asks?.let { r -> attempt(r) { throw Unsupported(r, "run() is for handlers: here the page is being drawn. A request that is sent when the page is shown is a call() with lazy = false") } }
            // A loop that adds up what follows state
            var wrong: IrSetValue? = null
            s.acceptVoidAll { if (it is IrSetValue && it.symbol in facts.moving) wrong = it }
            wrong?.let { w -> attempt(w) { throw Unsupported(w, "`${w.symbol.owner.name.asString()}` is changed while the page is drawn and depends on state. The browser follows values: compute it in one expression (sumOf, count, joinToString, fold, or run { ... })") } }
        }

        private fun IrElement.returns(): Boolean { var f = false; acceptVoidAll { if (it is IrReturn && it.returnTargetSymbol == fn.symbol) f = true }; return f }

        private fun signal(s: Signal, list: MutableList<IrStatement>) {
            if (s.kind != "call") for (a in s.call.arguments.drop(1)) if (a != null && facts.moves(a, emptyMap())) { attempt(a) { throw Unsupported(a, "`${s.name}` begins with a value that depends on other state. State begins with a value from the server; what follows from state is an ordinary val") } }
            when (s.kind) {
                "context" -> script.modules.add("context")
                "call" -> attempt(s.call) {
                    script.modules.add("call"); script.modules.add("kotlin")
                    val r = Region()
                    fun part(a: IrExpression) = "(s, p) => ${arrow(a, env(r)) { v, e -> emit.ex(v, e) }}"
                    val method = s.call.arguments[3]
                    val lazy = s.call.arguments[4]?.let(::part) ?: ((strip(method) as? IrConst)?.value as? String).let { if (method != null && it == null) throw Unsupported(s.call, "Say lazy = true or false when the method is computed") else (it ?: "GET") != "GET" }
                    val vars = listOf("data", "status", "error", "loading", "progress", "errorData", "code").joinToString(", ") { "$it: ${js("${s.name}.$it")}" }
                    calls.add("{ vars: { $vars }, url: ${part(s.call.arguments[2]!!)}${method?.let { ", method: ${part(it)}" } ?: ""}, lazy: $lazy }")
                    edits.add { r.apply(list, s.variable) }
                }
                "live" -> attempt(s.call) {
                    script.modules.add("live"); script.modules.add("server")
                    val c = strip(s.call.arguments[3]) as? IrCall
                    if (c == null || !c.symbol.owner.hasAnnotation(RPC)) throw Unsupported(s.call, "live() needs a call of an @Rpc function, which the page asks again when the channel is told: live(\"orders\", listOrders())")
                    script.calls.add(Emit.plain(c.symbol.owner))
                    edits.add {
                        val at = list.indexOf(s.variable)
                        val args = c.symbol.owner.parameters.indices.map { c.arguments[it] }.dropLastWhile { it == null }.map { it?.deepCopyWithSymbols(fn) ?: b.irNull() }
                        list.add(at + 1, b.irCall(method(scope, "_live")).apply {
                            arguments[0] = b.irGet(lyn); arguments[1] = b.irString(s.name); arguments[2] = s.call.arguments[2]!!.deepCopyWithSymbols(fn); arguments[3] = b.irString(Emit.plain(c.symbol.owner))
                            arguments[4] = b.irCall(context.referenceFunctions(org.jetbrains.kotlin.name.CallableId(FqName("kotlin"), Name.identifier("arrayOf"))).first()).apply {
                                typeArguments[0] = context.irBuiltIns.anyNType
                                arguments[0] = IrVarargOf(args)
                            }
                        })
                    }
                }
            }
        }

        private fun IrVarargOf(args: List<IrExpression>): IrExpression = b.irVararg(context.irBuiltIns.anyNType, args)

        /** A value that follows state: a function of the script that computes it once per change. */
        private fun variable(v: IrVariable, list: MutableList<IrStatement>) {
            if (v.symbol !in facts.moving) return
            if (v.isVar) { attempt(v) { value(v, env(null)) }; return }
            val r = Region()
            attempt(v) {
                val n = script.name(v.name.asString())
                val f = Frame(null, false)
                val e = Env(f, HashMap(), r, false, emptyList(), this)
                val x = v.initializer!!
                val code = arrow(x, e) { y, z -> emit.ex(y, z) }
                script.parts[org.jetbrains.kotlin.ir.symbols.impl.IrSimpleFunctionSymbolImpl()] = places.of("const $n = (s, p) => __pe.d(s, ${js(n)}, () => $code);", home.unit)
                derived[v.symbol] = n
            } ?: run { derived[v.symbol] = "undefined" }
            edits.add { r.apply(list, v) }
        }

        private fun arrow(x: IrExpression, e: Env, write: (IrExpression, Env) -> String): String {
            val c = write(x, e)
            if (e.frame.temps.isNotEmpty()) return "{ let ${e.frame.temps.joinToString(", ")}; return $c; }"
            return if (c.startsWith("{")) "($c)" else c
        }

        /** From the first `return` that depends on state on, the browser draws the component by itself. */
        private fun whole(from: IrStatement, list: MutableList<IrStatement>) {
            wholeFrom = from
            wholeSlot = ++spots
            script.modules.add("blocks")
            val r = Region()
            val rest = list.subList(list.indexOf(from), list.size).toList()
            attempt(from) {
                val e = env(r, fn.symbol)
                val sb = StringBuilder()
                emit.sequence(rest, e) { s, g, _ ->
                    if (s is IrVariable && s.symbol in facts.signals) throw Unsupported(s, "State goes before the first `return`")
                    if (s is IrSimpleFunction) later[s.symbol] = r to s
                    else sb.append(emit.statement(s, g))
                }
                blocks.add("\"$wholeSlot\": (s, p) => {${if (e.frame.temps.isEmpty()) "" else " let ${e.frame.temps.joinToString(", ")};"}$sb }")
            }
            edits.add {
                for (s in rest) s.wrapReturns()
                r.apply(list, *rest.toTypedArray())
                list.add(list.indexOf(rest[0]), b.irCall(method(scope, "_begin")).apply { arguments[0] = b.irGet(lyn) })
            }
        }

        private fun IrStatement.wrapReturns() {
            transformChildrenVoidReturns { x -> x.value = b.irCall(method(scope, "_whole")).apply { arguments[0] = b.irGet(lyn); arguments[1] = b.irInt(wholeSlot); arguments[2] = x.value } }
        }

        private fun IrStatement.transformChildrenVoidReturns(change: (IrReturn) -> Unit) {
            val all = ArrayList<IrReturn>()
            acceptVoidAll { if (it is IrReturn && it.returnTargetSymbol == fn.symbol) all.add(it) }
            all.forEach(change)
        }

        // ----- markup, as the server draws it

        private fun holds(e: IrExpression): Boolean = facts.moves(e, emptyMap())

        /** Whether the server's own conditions alone decide what of e is there, so that it can stay where it is. */
        private fun placeable(e: IrExpression): Boolean {
            if (!holds(e)) return true
            if (markup(e) != null) return true
            return when (val x = strip(e)) {
                is IrWhen -> x.origin != IrStatementOrigin.ANDAND && x.origin != IrStatementOrigin.OROR && x.branches.all { !holds(it.condition) && placeable(it.result) }
                is IrBlock -> x.statements.dropLast(1).all { it is IrVariable && it.symbol !in facts.moving } && (x.statements.lastOrNull() as? IrExpression)?.let(::placeable) ?: false
                else -> false
            }
        }

        private fun place(e: IrExpression) {
            if (!holds(e)) return
            markup(e)?.let { markup((it.body as IrBlockBody).statements); return }
            when (val x = strip(e)) {
                is IrWhen -> if (placeable(x)) { for (br in x.branches) place(br.result); return }
                is IrBlock -> if (placeable(x)) { place(x.statements.last() as IrExpression); return }
            }
            throw Unsupported(e, "What a component returns is markup: put this into an element or into <>...</>, or return early: if (...) return null")
        }

        private fun markup(list: MutableList<IrStatement>) {
            var tag: IrStatement? = null
            var number = 0
            fun mark(): Int {
                if (number == 0) {
                    number = ++elements
                    val t = tag!!
                    val n = number
                    edits.add { list.add(list.indexOf(t) + 1, b.irCall(method(html, "_mark")).apply { arguments[0] = (strip(t as IrExpression) as IrCall).arguments[0]!!.deepCopyWithSymbols(fn); arguments[1] = b.irInt(n) }) }
                }
                return number
            }
            for (s in list.toList()) {
                val x = strip(s as? IrExpression) ?: continue
                if (x is IrWhen) { (strip(x.branches[0].result) as? IrContainerExpression ?: x.branches[0].result as? IrContainerExpression)?.let { markup(it.statements) }; continue }
                val c = x as? IrCall ?: (x as? IrReturn)?.value?.let(::strip) as? IrCall ?: continue
                val a = c.arguments
                when (fq(c.symbol.owner).removePrefix(Emit.H)) {
                    "tag" -> { tag = s; number = 0 }
                    "attr", "html" -> {
                        val isHtml = a.size == 2
                        val v = a.last()!!
                        if (holds(v)) attempt(v) {
                            val n = mark()
                            val r = Region()
                            val e = env(r)
                            val code = arrow(v, e) { y, z -> if (isHtml) emit.html(y, z) else emit.attribute((a[1] as IrConst).value as String, y, z) }
                            attrs.add("{ el: $n, attr: ${if (isHtml) "\"html\"" else js((a[1] as IrConst).value as String)}, fn: (s, p) => $code }")
                            edits.add { r.apply(list, s) }
                        }
                    }
                    "on", "does" -> {
                        val event = (a[1] as IrConst).value as String
                        val h = strip(a[2])
                        val r = Region()
                        if (!(h is IrGetValue && h.symbol.owner is IrValueParameter)) attempt(c) {
                            val n = mark()
                            events.add("{ el: $n, event: ${js(event)}, fn: ${emit.handler(event, a[2]!!, env(r))} }")
                        }
                        edits.add { r.apply(list, s); list.remove(s) }
                    }
                    "put" -> {
                        val v = a[1]!!
                        if (!holds(v)) continue
                        if (placeable(v)) { attempt(v) { place(v) }; continue }
                        slot(v, c, s, list, null)
                    }
                    "comp" -> if (holds(c)) component(c, s, list)
                }
            }
        }

        /** A place whose content the browser writes. */
        private fun slot(v: IrExpression, put: IrCall, s: IrStatement, list: MutableList<IrStatement>, inner: ((Env) -> String)?) {
            val r = Region()
            val n = ++spots
            val text = inner == null && Types.kind(v.type) in "SCIJDBOVA" && Types.kind(v.type) != 'A'
            attempt(v) {
                val code = arrow(v, env(r)) { y, z -> inner?.invoke(z) ?: emit.shown(y, z) }
                (if (text) texts else blocks).add("\"$n\": (s, p) => $code")
                if (!text) script.modules.add("blocks")
            }
            edits.add {
                r.apply(list, s)
                val i = list.indexOf(s)
                val h = put.arguments[0]!!
                if (text) list[i] = b.irCall(method(html, "_text")).apply { arguments[0] = h; arguments[1] = b.irInt(n); arguments[2] = r.now(v) }
                else {
                    list.add(i, b.irCall(method(html, "_from")).apply { arguments[0] = h.deepCopyWithSymbols(fn); arguments[1] = b.irInt(n) })
                    list.add(i + 2, b.irCall(method(html, "_to")).apply { arguments[0] = h.deepCopyWithSymbols(fn); arguments[1] = b.irInt(n) })
                }
            }
        }

        /** <Card ...>...</Card> with something in it that moves. */
        private fun component(c: IrCall, s: IrStatement, list: MutableList<IrStatement>) {
            val render = (strip(c.arguments[3]) as? IrFunctionExpression)?.function ?: return
            val call = strip((render.body as IrBlockBody).statements.last().let { if (it is IrReturn) it.value else it as IrExpression }) as? IrCall ?: return
            val target = call.symbol.owner
            // Markup that a component without state of its own shows once stays the server's, alive where it is
            val alive = call.arguments.withIndex().filter { (_, a) -> a != null && holds(a) }
            if (target.symbol in homes && !factsOf(target).interactive && alive.all { (i, a) -> markup(a) != null && once(target, target.parameters[i]) } && c.arguments[2]?.let(::holds) != true) {
                for ((_, a) in alive) attempt(a!!) { place(a) }
                return
            }
            slot(call, c, s, list) { e -> component(call, c.arguments[2]?.takeIf { it !is IrConst || it.value != null }, e, emit) }
        }

        /** Whether a component shows a parameter in one place, whatever happens. */
        private fun once(target: IrSimpleFunction, p: IrValueParameter): Boolean {
            var all = 0
            var shown = 0
            target.body?.acceptVoidAll { x ->
                if (x is IrGetValue && x.symbol == p.symbol) all++
                if (x is IrCall && fq(x.symbol.owner) == Emit.H + "put" && (strip(x.arguments[1]) as? IrGetValue)?.symbol == p.symbol) shown++
            }
            if (all != 1) return false
            if (shown == 1) return true
            // handed on as the children of another one
            var handed = false
            target.body?.acceptVoidAll { x ->
                if (x is IrCall && x.symbol in homes) x.arguments.forEachIndexed { i, a -> if (a != null && markup(a) == null && (strip(a) as? IrGetValue)?.symbol == p.symbol && !factsOf(x.symbol.owner).interactive && once(x.symbol.owner, x.symbol.owner.parameters[i])) handed = true }
            }
            return handed
        }

        // ----- the end

        private fun finish(body: IrBlockBody) {
            val defs = ArrayList<String>()
            attempt(fn) { contexts(facts)?.let { defs.add("context: $it") } }
            if (events.isNotEmpty()) defs.add("events: [ ${events.joinToString(", ")} ]")
            if (texts.isNotEmpty()) defs.add("texts: { ${texts.joinToString(", ")} }")
            if (attrs.isNotEmpty()) defs.add("attrs: [ ${attrs.joinToString(", ")} ]")
            if (blocks.isNotEmpty()) defs.add("blocks: { ${blocks.joinToString(", ")} }")
            if (calls.isNotEmpty()) defs.add("calls: [ ${calls.joinToString(", ")} ]")
            if (page.isNotEmpty()) defs.add("page: [ ${page.joinToString(", ")} ]")
            val name = fn.name.asString()
            var code = "__lyn.register(${js(name)}, { ${defs.joinToString(", ")} });"
            if (script.parts.isNotEmpty()) code = "(() => { ${script.parts.values.joinToString("\n")}\n$code })();"
            val marked = code
            code = SourceMap.plain(code)
            if ("__kt." in code) { script.modules.add("kotlin"); script.modules.add("blocks") }
            val modules = listOf("blocks", "kotlin", "components", "context", "server", "live", "call").filter { it in script.modules }
            val file = home.unit.source.file
            job.scripts.getOrPut(file) { LinkedHashMap() }[name] = code
            job.debug.getOrPut(file) { LinkedHashMap() }[name] = places.debug(marked, home.unit, name)
            job.meta.getOrPut(file) { LinkedHashMap() }[name] = CompMeta(true, modules, emptyList(), code.toByteArray().size)
            job.calls.getOrPut(file) { LinkedHashSet() }.addAll(script.calls)
            val shape = script.shape()
            edits.add {
                body.transformReturns { v -> b.irCall(method(scope, "_done")).apply { arguments[0] = b.irGet(lyn); arguments[1] = v; arguments[2] = b.irString(modules.joinToString(",")); arguments[3] = b.irString(shape) } }
            }
        }

        private fun IrBlockBody.transformReturns(change: (IrExpression) -> IrExpression) {
            val all = ArrayList<IrReturn>()
            acceptVoidAll { if (it is IrReturn && it.returnTargetSymbol == fn.symbol) all.add(it) }
            for (r in all) r.value = change(r.value)
        }

        // ----- values of the server that the browser reads

        private inner class Region : Captures {
            private val out = ArrayList<IrStatement>()
            private val aliases = HashMap<IrValueSymbol, IrVariable>()
            private val have = HashSet<String>()

            private fun temp(e: IrExpression, guards: List<IrExpression?>): IrVariable {
                temps[e]?.let { return it }
                val gs = guards.filterNotNull()
                val type = if (gs.isEmpty()) e.type else e.type.makeNullable()
                val v = buildVariable(fn, e.startOffset, e.endOffset, IrDeclarationOrigin.IR_TEMPORARY_VARIABLE, Name.identifier("lyn${++count}"), type)
                v.initializer = if (gs.isEmpty()) e else b.irIfThenElse(type, all(gs), e, b.irNull())
                out.add(v)
                temps[e] = v
                strip(e)?.let { if (it !== e) temps[it] = v }
                return v
            }

            private fun all(gs: List<IrExpression>): IrExpression = gs.map { it.deepCopyWithSymbols(fn) }.reduce { x, y -> both(x, y) }
            private fun both(x: IrExpression, y: IrExpression) = b.irIfThenElse(context.irBuiltIns.booleanType, x, y, b.irFalse())
            private fun either(x: IrExpression, y: IrExpression) = b.irIfThenElse(context.irBuiltIns.booleanType, x, b.irTrue(), y)

            private fun read(v: IrVariable, type: IrType): IrExpression = b.irGet(v).let { if (Types.nullable(v.type) && !Types.nullable(type)) b.irImplicitCast(it, type) else it }

            override fun take(e: IrExpression, guards: List<IrExpression?>, name: String?): String? {
                val x = strip(e)!!
                val key: String
                val value: () -> IrExpression
                if (Types.kind(e.type) == 'F') return "null"
                if (!Types.carried(e.type)) return null
                if (x is IrGetValue) {
                    val a = aliases[x.symbol]
                    key = keys.getOrPut(x.symbol) { key(x.symbol.owner.name.asString()) }
                    value = { if (a != null) b.irGet(a) else b.irGet(x.symbol.owner.type, x.symbol) }
                } else {
                    key = if (name != null) keys.getOrPut("chain " + name) { key(name) } else keys.getOrPut(e) { key("k") }
                    val t = temp(e, guards)
                    value = { b.irGet(t) }
                }
                val gs = guards.filterNotNull()
                if (key !in have) {
                    if (gs.isEmpty()) have.add(key)
                    val call = b.irCall(method(scope, "_cap")).apply { arguments[0] = b.irGet(lyn); arguments[1] = b.irString(key); arguments[2] = value() }
                    out.add(if (gs.isEmpty()) call else b.irIfThen(context.irBuiltIns.unitType, all(gs), call))
                }
                return if (Types.has(e.type, 'H')) "__kt.node(p.$key)" else "p.$key"
            }

            private fun key(n: String): String = script.name("p." + n.filter { it.isLetterOrDigit() || it == '_' }).removePrefix("p$")

            override fun alias(v: IrVariable, guards: List<IrExpression?>) {
                aliases[v.symbol] = temp(v.initializer!!, guards)
            }

            /** The condition as the server can ask it here; null when it takes state, or something of a loop. */
            private fun known(e: IrExpression, names: Map<IrValueSymbol, String>): IrExpression? {
                val x = strip(e)!!
                (temps[e] ?: temps[x])?.let { t -> return if (Types.nullable(t.type) && Types.kind(t.type) == 'B' && !Types.nullable(e.type)) b.irEquals(b.irGet(t), b.irTrue()) else b.irGet(t) }
                if (x is IrConst) return x.deepCopyWithSymbols(fn)
                if (e is IrTypeOperatorCall && e.operator == IrTypeOperator.IMPLICIT_CAST) return known(e.argument, names)?.let { b.irImplicitCast(it, e.type) }
                if (x is IrGetValue) {
                    val v = x.symbol.owner
                    aliases[x.symbol]?.let { return b.irGet(it) }
                    if (x.symbol in names || x.symbol in facts.moving) return (v as? IrVariable)?.takeIf { !it.isVar && shadow(it) == null }?.initializer?.let { known(it, names) }
                    if (x.symbol in facts.signals || (v is IrValueParameter && v.parent != fn) || (v is IrVariable && v.isVar)) return null
                    return b.irGet(v.type, x.symbol)
                }
                if (x is IrCall) {
                    val f = x.symbol.owner
                    val n = fq(f)
                    val getter = f.correspondingPropertySymbol?.owner?.getter === f && f.parentClassOrNull != null
                    if (!(n.startsWith("kotlin.internal.ir.") || n == "kotlin.Boolean.not" || getter || (f.fileOrNull == null && Table.both.containsKey(Types.kind(x.arguments.firstOrNull()?.type ?: return null) + "." + Emit.plain(f))))) return null
                    if (x.arguments.any { it is IrFunctionExpression }) return null
                    val args = x.arguments.map { a -> if (a == null) null else known(a, names) ?: return null }
                    return b.irCall(x.symbol, x.type).apply { origin = x.origin; for (i in x.typeArguments.indices) typeArguments[i] = x.typeArguments[i]; for ((i, a) in args.withIndex()) arguments[i] = a }
                }
                return null
            }

            private fun not(e: IrExpression) = b.irIfThenElse(context.irBuiltIns.booleanType, e, b.irFalse(), b.irTrue())

            private fun combine(x: Guard, y: Guard, and: Boolean): Guard {
                if (and) {
                    if (x.make == null) return y
                    if (y.make == null) return x
                    return Guard { both(x.make.invoke(), y.make.invoke()) }
                }
                if (x.make == null || y.make == null) return Guard(null)
                return Guard { either(x.make.invoke(), y.make.invoke()) }
            }

            override fun mayTrue(e: IrExpression, names: Map<IrValueSymbol, String>) = may(e, true, names)
            override fun mayFalse(e: IrExpression, names: Map<IrValueSymbol, String>) = may(e, false, names)

            /** Whether e can be yes (or no) for some state, as far as the server can tell. */
            private fun may(e: IrExpression, yes: Boolean, names: Map<IrValueSymbol, String>): Guard {
                if (known(e, names) != null) return Guard { known(e, names)!!.let { if (yes) it else not(it) } }
                val x = strip(e)!!
                if (x is IrWhen && x.origin == IrStatementOrigin.ANDAND) return combine(may(x.branches[0].condition, yes, names), may(x.branches[0].result, yes, names), yes)
                if (x is IrWhen && x.origin == IrStatementOrigin.OROR) return combine(may(x.branches[0].condition, yes, names), may(x.branches[1].result, yes, names), !yes)
                if (x is IrWhen) {
                    var all: Guard? = null
                    var before = Guard(null)
                    for (br in x.branches) {
                        val here = combine(before, combine(may(br.condition, true, names), may(br.result, yes, names), true), true)
                        all = if (all == null) here else combine(all, here, false)
                        before = combine(before, may(br.condition, false, names), true)
                    }
                    return all ?: Guard(null)
                }
                if (x is IrGetValue && (x.symbol in names || x.symbol in facts.moving)) {
                    val v = x.symbol.owner as? IrVariable
                    if (v != null && !v.isVar && shadow(v) == null) v.initializer?.let { return may(it, yes, names) }
                }
                if (x is IrCall && fq(x.symbol.owner) == "kotlin.Boolean.not") return may(x.arguments[0]!!, !yes, names)
                // x == true and the like
                if (x is IrCall && fq(x.symbol.owner) == "kotlin.internal.ir.EQEQ") for (i in 0..1) {
                    val c = strip(x.arguments[i]) as? IrConst
                    if (c != null && c.value is Boolean && Types.kind(x.arguments[1 - i]!!.type) == 'B') return may(x.arguments[1 - i]!!, if (c.value == true) yes else !yes, names)
                }
                return Guard(null)
            }

            private val swap = object : IrElementTransformerVoid() {
                override fun visitExpression(expression: IrExpression): IrExpression {
                    temps[expression]?.let { t -> return read(t, expression.type) }
                    return super.visitExpression(expression)
                }
            }
            private val rename = object : IrElementTransformerVoid() {
                override fun visitGetValue(expression: IrGetValue): IrExpression = aliases[expression.symbol]?.let { read(it, expression.type) } ?: expression
            }

            /** e, with what was computed ahead of it taken from there. */
            fun now(e: IrExpression): IrExpression = if (temps.isEmpty()) e else e.transform(swap, null)

            /** Puts the values in front of the first statement and uses them in all of them. */
            fun apply(list: MutableList<IrStatement>, vararg used: IrStatement) {
                if (out.isEmpty()) return
                for (u in used) {
                    val i = list.indexOf(u)
                    val n = u.transform(swap, null) as IrStatement
                    if (i >= 0) list[i] = n
                }
                val at = list.indexOfFirst { it === used[0] }.let { if (it >= 0) it else 0 }
                for (s in out) if (aliases.isNotEmpty()) s.transformChildrenVoid(rename)
                list.addAll(at, out)
            }
        }
    }

    private var count = 0

    private fun IrStatement.transformChildrenVoid(t: IrElementTransformerVoid) { transformChildren(t, null) }

    companion object {
        private val SHARED = FqName("dev.lyn.kotlin.Shared")
        private val RPC = FqName("dev.lyn.kotlin.Rpc")
    }
}
