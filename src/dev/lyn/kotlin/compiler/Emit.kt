@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package dev.lyn.kotlin.compiler

import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.IrFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrReturnTargetSymbol
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*

/** Something that the browser part can't have, at a place in the code. */
class Unsupported(val at: IrElement, override val message: String) : RuntimeException(message)

/** The browser code of one component, with what it needs around it. */
class Script {
    private val names = HashMap<String, Int>()
    /** Functions and components in front of the registration, by what they are made from. */
    val parts = LinkedHashMap<IrFunctionSymbol, String>()
    val named = HashMap<IrFunctionSymbol, String>()
    val asyncs = HashSet<IrFunctionSymbol>()
    val modules = LinkedHashSet<String>()
    /** The properties of the app's classes that the browser reads: class to names, * for all of them. */
    val reads = LinkedHashMap<String, LinkedHashSet<String>>()
    var everything = false
    val calls = LinkedHashSet<String>()

    fun name(wanted: String): String {
        var w = wanted.map { if (it.isLetterOrDigit() || it == '_' || it == '$') it else '$' }.joinToString("")
        if (w.isEmpty() || w[0].isDigit()) w = "_$w"
        if (w in RESERVED) w += "$"
        val n = names.merge(w, 1, Int::plus)!!
        return if (n == 1) w else name("$w$$n")
    }

    fun read(c: IrClass, property: String) { reads.getOrPut(Types.jvm(c)) { LinkedHashSet() }.add(property) }

    /** The whole of a value leaves the code that is known here: all of it has to be there. */
    fun whole(t: IrType, depth: Int = 0) {
        if (depth > 6) return
        when (Types.kind(t)) {
            '?' -> if (Types.name(t) == "kotlin.Any") everything = true
            'A' -> {
                val c = Types.cls(t)!!
                val set = reads.getOrPut(Types.jvm(c)) { LinkedHashSet() }
                if (set.add("*")) for (p in Types.properties(c)) p.getter?.returnType?.let { whole(it, depth + 1) }
            }
        }
        for (a in (t as? IrSimpleType)?.arguments ?: emptyList()) a.typeOrNull?.let { whole(it, depth + 1) }
    }

    fun shape(): String = if (everything) "*" else reads.entries.joinToString(";") { it.key + ":" + it.value.joinToString(",") }

    companion object {
        private val RESERVED = setOf("s", "p", "e", "await", "async", "break", "case", "catch", "class", "const", "continue", "debugger", "default", "delete", "do", "else", "enum", "export", "extends", "false",
            "finally", "for", "function", "if", "implements", "import", "in", "instanceof", "interface", "let", "new", "null", "package", "private", "protected", "public", "return", "static", "super", "switch",
            "this", "throw", "true", "try", "typeof", "var", "void", "while", "with", "yield", "eval", "arguments", "undefined", "NaN", "Infinity", "window", "document", "console", "Math", "Number", "String",
            "Array", "Object", "BigInt", "Date", "Symbol", "JSON", "Promise", "__kt", "__pe", "__lyn", "setTimeout", "location")
    }
}

/** One JavaScript function while it is written. */
class Frame(val target: IrReturnTargetSymbol?, val mayWait: Boolean, val up: Frame? = null) {
    var waits = false
    val temps = ArrayList<String>()
    /** Lambdas written as the body of a loop: `return@forEach` is `continue` there. */
    val loops = HashMap<IrReturnTargetSymbol, String>()
}

/** Where the server's own values go that browser code reads; see Browser.Region. */
interface Captures {
    /** The JavaScript that reads the value; null: this one is written out instead. */
    fun take(e: IrExpression, guards: List<IrExpression?>, name: String?): String?
    /** A name inside an expression for a value of the server. */
    fun alias(v: IrVariable, guards: List<IrExpression?>)
    fun mayTrue(e: IrExpression, names: Map<IrValueSymbol, String>): Guard
    fun mayFalse(e: IrExpression, names: Map<IrValueSymbol, String>): Guard
}

/** What the server knows of a condition: nothing (it may be so), or an expression. */
class Guard(val make: (() -> IrExpression)?)

class Env(
    val frame: Frame,
    val names: HashMap<IrValueSymbol, String>, // what is JavaScript's own here: a variable's name, or s.name
    val captures: Captures?,
    val handler: Boolean,
    var guards: List<IrExpression?> = emptyList(),
    val whole: Component,
) {
    fun with(frame: Frame = this.frame, handler: Boolean = this.handler, guards: List<IrExpression?> = this.guards) = Env(frame, names, captures, handler, guards, whole)
}

/** What {@link Emit} asks of the component whose code it writes. */
interface Component {
    val script: Script
    /** Whether the expression follows state or belongs to the browser for another reason. */
    fun moves(e: IrElement, names: Map<IrValueSymbol, String>): Boolean
    /** JavaScript for a variable of the component that isn't the browser's own; null: the server's. */
    fun value(v: IrValueDeclaration, env: Env): String?
    fun component(call: IrCall, key: IrExpression?, env: Env, em: Emit): String
    /** A function in the component, or an app's function that is shared: its name and what goes in front of its arguments. */
    fun function(f: IrSimpleFunction, at: IrElement, env: Env): Pair<String, String>?
    fun guard(cond: IrExpression, yes: Boolean, env: Env): IrExpression?
    /** Notes a problem so that the next one is found too; false: it is for the caller. */
    fun note(x: Unsupported): Boolean
    /** For a variable by call(): its name, and which of the component's calls it is. */
    fun asked(v: IrValueDeclaration): Pair<String, Int>?
    /** The state that a handler's variable stands for: s.name. */
    fun shadow(v: IrValueDeclaration): String?
}

/** Kotlin's tree as JavaScript with the same results. What it doesn't know is an error, never a guess. */
class Emit(private val script: Script) {
    companion object {
        const val H = "dev.lyn.kotlin.LynHtml."
        private const val FLOAT = "Float has other digits in the browser: use Double"

        fun js(s: String): String {
            val sb = StringBuilder("\"")
            for (c in s) when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c < ' ' || c == '<' || c == '\u2028' || c == '\u2029' || c.isSurrogate() || c == '\u007f' -> sb.append("\\u%04x".format(c.code))
                else -> sb.append(c)
            }
            return sb.append('"').toString()
        }

        fun fq(f: IrFunction): String {
            val p = (f as? IrSimpleFunction)?.correspondingPropertySymbol?.owner
            return (p?.fqNameWhenAvailable ?: f.fqNameWhenAvailable)?.asString() ?: f.name.asString()
        }

        fun plain(f: IrFunction): String = (f as? IrSimpleFunction)?.correspondingPropertySymbol?.owner?.name?.asString() ?: f.name.asString()

        /** The lambda that builds markup, when the expression is a lynNode call. */
        fun markup(e: IrExpression?): IrFunction? {
            val c = strip(e) as? IrCall ?: return null
            if (fq(c.symbol.owner) != "dev.lyn.kotlin.lynNode") return null
            return (strip(c.arguments[0]) as? IrFunctionExpression)?.function
        }

        fun strip(e: IrExpression?): IrExpression? {
            var x = e
            while (true) {
                x = when {
                    x is IrTypeOperatorCall && (x.operator == IrTypeOperator.IMPLICIT_CAST || x.operator == IrTypeOperator.IMPLICIT_COERCION_TO_UNIT || x.operator == IrTypeOperator.IMPLICIT_NOTNULL || x.operator == IrTypeOperator.SAM_CONVERSION) -> x.argument
                    x is IrBlock && x.statements.size == 1 && x.statements[0] is IrExpression && x !is IrReturnableBlock -> x.statements[0] as IrExpression
                    else -> return x
                }
            }
        }

        private val COMPARE = mapOf("kotlin.internal.ir.greater" to ">", "kotlin.internal.ir.less" to "<", "kotlin.internal.ir.greaterOrEqual" to ">=", "kotlin.internal.ir.lessOrEqual" to "<=")
        private val ARITH = mapOf("plus" to "+", "minus" to "-", "times" to "*", "div" to "/", "rem" to "%")
        private val OF = setOf("listOf", "listOfNotNull", "mutableListOf", "arrayListOf", "setOf", "mutableSetOf", "mapOf", "mutableMapOf", "linkedMapOf").map { "kotlin.collections.$it" }.toSet()
        private val SCOPES = setOf("kotlin.let", "kotlin.run", "kotlin.with", "kotlin.also", "kotlin.apply", "kotlin.takeIf", "kotlin.takeUnless", "kotlin.repeat")
        private val WAITING = mapOf("map" to "map", "forEach" to "map", "filter" to "filter", "any" to "any", "all" to "all", "none" to "none", "firstOrNull" to "find", "find" to "find")
    }

    private var last: IrElement? = null
    private fun no(at: IrElement, message: String): Nothing = throw Unsupported(if (at.startOffset >= 0) at else last ?: at, message)
    private fun here(e: IrElement) { if (e.startOffset >= 0) last = e }

    // -----------------------------------------------------------------------------------------
    // Expressions

    fun ex(e: IrExpression, env: Env): String {
        here(e)
        // What only the server knows is computed there, and is on the page as a value
        val caps = env.captures
        if (caps != null && !env.handler && plainly(e) && !env.whole.moves(e, env.names)) caps.take(e, env.guards, null)?.let { return it }
        return when (e) {
            is IrConst -> constant(e)
            is IrGetValue -> get(e, env)
            is IrSetValue -> set(e, env)
            is IrStringConcatenation -> concat(e.arguments, env)
            is IrWhen -> choice(e, env)
            is IrTypeOperatorCall -> typed(e, env)
            is IrCall -> call(e, env)
            is IrConstructorCall -> construct(e, env)
            is IrFunctionExpression -> lambda(e.function, env)
            is IrFunctionReference -> reference(e, env)
            is IrRichFunctionReference -> lambda(e.invokeFunction, env)
            is IrPropertyReference -> property(e.symbol.owner, "x", e, env).let { "(x) => $it" }
            is IrRichPropertyReference -> lambda(e.getterFunction, env)
            is IrGetEnumValue -> js(e.symbol.owner.name.asString())
            is IrGetObjectValue -> if (Types.kind(e.type) == 'U') "undefined" else no(e, "${e.symbol.owner.name.asString()} is the server's: the browser can't use it")
            is IrVararg -> vararg(e, env)
            is IrThrow -> "__kt.raise(${ex(e.value, env)})"
            is IrBlock -> block(e, env)
            is IrComposite -> closure(e, env)
            is IrTry, is IrWhileLoop, is IrDoWhileLoop -> closure(e, env)
            is IrReturn -> no(e, "`return` can't be in the middle of an expression in the browser part: put it on a line of its own")
            is IrBreakContinue -> no(e, "`break` and `continue` can't be in the middle of an expression in the browser part")
            is IrGetField -> no(e, "This field is the server's: the browser can't read it")
            else -> no(e, "The browser part can't do this (${e.javaClass.simpleName.removePrefix("Ir").removeSuffix("Impl")})")
        }
    }

    /** Whether it is worth asking the server for: constants and code that builds functions or markup are written out. */
    private fun plainly(e: IrExpression): Boolean = when (e) {
        is IrConst, is IrFunctionExpression, is IrFunctionReference, is IrPropertyReference, is IrRichPropertyReference, is IrRichFunctionReference, is IrGetEnumValue, is IrGetObjectValue, is IrThrow, is IrVararg, is IrReturn, is IrSetValue -> false
        is IrStringConcatenation -> e.arguments.any { it !is IrConst }
        is IrConstructorCall -> !Types.name(e.type).let { it.startsWith("java.util.") || it.startsWith("kotlin.collections.") }
        is IrCall -> markup(e) == null && !(e.symbol.owner.fileOrNull == null && plain(e.symbol.owner).let { it.startsWith("mutable") || it.startsWith("toMutable") || it == "arrayListOf" || it == "linkedMapOf" }) && !(fq(e.symbol.owner) == "kotlin.collections.emptyList") && !(e.origin == IrStatementOrigin.UMINUS && e.arguments[0] is IrConst)
        is IrTypeOperatorCall -> plainly(e.argument)
        is IrBlock -> strip(e)?.let { it !== e && plainly(it) } ?: false || (strip(e) === e && !built(e))
        is IrWhen -> !built(e)
        else -> true
    } && Types.kind(e.type).let { it != 'N' && it != 'U' && it != 'F' }

    /** Whether markup is written inside: then its parts are asked for one by one, so that what the server ruled out stays there. */
    private fun built(e: IrElement): Boolean {
        var found = false
        e.acceptVoidAll { if (it is IrCall && fq(it.symbol.owner) == "dev.lyn.kotlin.lynNode") found = true }
        return found
    }

    /** The type of what is compared: Kotlin gives an ?: or an if in a compareBy only the type Comparable. */
    private fun compared(e: IrExpression): org.jetbrains.kotlin.ir.types.IrType {
        val x = strip(e)!!
        val all = when (x) {
            is IrWhen -> x.branches.map { compared(it.result) }
            is IrBlock -> listOfNotNull((x.statements.lastOrNull() as? IrExpression)?.let(::compared))
            else -> emptyList()
        }
        return all.firstOrNull { Types.name(it) != "kotlin.Comparable" && Types.name(it) != "kotlin.Nothing" } ?: x.type
    }

    private fun constant(e: IrConst): String = when (val v = e.value) {
        null -> "null"
        is String -> js(v)
        is Char -> js(v.toString())
        is Boolean -> v.toString()
        is Long -> if (v in -9007199254740991L..9007199254740991L) v.toString() else js(v.toString())
        is Double -> number(v)
        is Float -> no(e, FLOAT)
        else -> v.toString()
    }.let { if (it.startsWith("-")) "($it)" else it }

    private fun number(v: Double): String = when {
        v.isNaN() -> "NaN"
        v.isInfinite() -> if (v > 0) "Infinity" else "-Infinity"
        v == Math.rint(v) && Math.abs(v) < 1e15 -> if (v == 0.0 && 1 / v < 0) "-0" else v.toLong().toString()
        else -> v.toString().replace("E", "e")
    }

    private fun get(e: IrGetValue, env: Env): String {
        val d = e.symbol.owner
        env.names[e.symbol]?.let { return it }
        env.whole.value(d, env)?.let { return it }
        env.captures?.take(e, env.guards, d.name.asString())?.let { return it }
        no(e, "`${d.name.asString()}` is the server's, and this code runs in the browser alone")
    }

    private fun set(e: IrSetValue, env: Env): String {
        val to = env.names[e.symbol] ?: no(e, "`${e.symbol.owner.name.asString()}` can't be changed here: a handler changes state and its own variables")
        return "$to = ${ex(e.value, env)}"
    }

    private fun typed(e: IrTypeOperatorCall, env: Env): String = when (e.operator) {
        IrTypeOperator.IMPLICIT_CAST, IrTypeOperator.IMPLICIT_COERCION_TO_UNIT, IrTypeOperator.IMPLICIT_NOTNULL, IrTypeOperator.SAM_CONVERSION -> ex(e.argument, env)
        IrTypeOperator.CAST, IrTypeOperator.SAFE_CAST -> {
            if (Types.kind(e.typeOperand) == Types.kind(e.argument.type) || Types.kind(e.argument.type) == 'X') ex(e.argument, env)
            else no(e, "A cast to ${Types.show(e.typeOperand)} can't be checked in the browser")
        }
        IrTypeOperator.INSTANCEOF, IrTypeOperator.NOT_INSTANCEOF -> {
            val not = if (e.operator == IrTypeOperator.NOT_INSTANCEOF) "!" else ""
            val a = ex(e.argument, env)
            when (Types.kind(e.typeOperand)) {
                'S' -> "$not(typeof $a === \"string\")"
                'B' -> "$not(typeof $a === \"boolean\")"
                'X' -> "${not}__kt.isA($a, ${js(Types.name(e.typeOperand).substringAfterLast('.'))})"
                else -> no(e, "`is ${Types.show(e.typeOperand)}` can't be told in the browser")
            }
        }
        else -> no(e, "The browser part can't do this conversion")
    }

    private fun concat(parts: List<IrExpression>, env: Env): String {
        val list = parts.map { text(it, env) }
        val head = parts.firstOrNull()?.let { it is IrConst && it.value is String || Types.kind(it.type) == 'S' && !Types.nullable(it.type) } ?: true
        return "(" + (if (head) "" else "\"\" + ") + list.joinToString(" + ").ifEmpty { "\"\"" } + ")"
    }

    /** What toString() gives, as in a text template: null is "null". */
    fun text(e: IrExpression, env: Env): String {
        val c = strip(e)
        if (c is IrConst) return js(c.value.toString())
        return string(ex(e, env), e.type, e, env)
    }

    private fun string(v: String, t: IrType, at: IrElement, env: Env): String {
        val k = Types.kind(t)
        if (Types.nullable(t) && k != 'S' && k != 'I' && k != 'J' && k != 'B' && k != 'C' && k != 'O' && k != 'V') return "__kt.orNull($v, (x) => ${string("x", t.makeNotNull(), at, env)})"
        return when (k) {
            'S', 'C', 'V' -> if (Types.nullable(t)) "String($v)" else v
            'I', 'J', 'B' -> "String($v)"
            'D' -> "__kt.d($v)"
            'O' -> { if (Types.cls(t)?.let { Types.own(it, "toString") } == true) no(at, "${Types.show(t)} has a toString() of its own, which runs on the server only: use a property or .name"); "String($v)" }
            'L' -> { val i = Types.item(t) ?: no(at, "This list's text isn't known in the browser"); "(\"[\" + $v.map((x) => ${string("x", i, at, env)}).join(\", \") + \"]\")" }
            'M' -> "(\"{\" + $v.map((x) => ${string("x[0]", Types.arg(t, 0)!!, at, env)} + \"=\" + ${string("x[1]", Types.arg(t, 1)!!, at, env)}).join(\", \") + \"}\")"
            'P' -> "__kt.put($v, (x) => \"(\" + ${string("x.first", Types.arg(t, 0)!!, at, env)} + \", \" + ${string("x.second", Types.arg(t, 1)!!, at, env)} + \")\")"
            'A' -> {
                val c = Types.cls(t)!!
                if (Types.own(c, "toString")) no(at, "${c.name} has a toString() of its own, which runs on the server only: use its properties")
                val ps = Types.properties(c)
                for (p in ps) script.read(c, p.name.asString())
                "__kt.put($v, (x) => ${js(c.name.asString() + "(")}" + ps.withIndex().joinToString("") { (i, p) -> " + ${js((if (i > 0) ", " else "") + p.name.asString() + "=")} + ${string("x." + p.name.asString(), p.getter!!.returnType, at, env)}" } + " + \")\")"
            }
            'U' -> "\"kotlin.Unit\""
            else -> no(at, if (Types.name(t) == "kotlin.Float") FLOAT else if (Types.name(t) == "kotlin.Any" || Types.name(t) == "kotlin.Comparable") "What this shows can be of more than one type: write it as text (\"\$x\") where it is made" else "The text of a ${Types.show(t)} isn't the same in the browser: use one of its properties")
        }
    }

    // -----------------------------------------------------------------------------------------
    // Conditions

    private fun choice(e: IrWhen, env: Env): String {
        if (e.origin == IrStatementOrigin.ANDAND || e.origin == IrStatementOrigin.OROR) {
            val and = e.origin == IrStatementOrigin.ANDAND
            val a = e.branches[0].condition
            val b = if (and) e.branches[0].result else e.branches[1].result
            val left = ex(a, env)
            return "($left ${if (and) "&&" else "||"} ${ex(b, env.with(guards = env.guards + env.whole.guard(a, and, env)))})"
        }
        val sb = StringBuilder("(")
        var g = env
        var open = false
        for (b in e.branches) {
            if (always(b.condition)) { sb.append(ex(b.result, g)); open = true; break }
            val c = ex(b.condition, g)
            sb.append(c).append(" ? ").append(ex(b.result, g.with(guards = g.guards + g.whole.guard(b.condition, true, g)))).append(" : ")
            g = g.with(guards = g.guards + g.whole.guard(b.condition, false, g))
        }
        if (!open) sb.append("undefined")
        return sb.append(")").toString()
    }

    fun always(c: IrExpression) = c is IrConst && c.value == true

    /** A block as an expression: what the compiler named itself goes into variables of the function, the rest gets a function of its own. */
    private fun block(e: IrBlock, env: Env, write: (IrExpression, Env) -> String = ::ex): String {
        val s = e.statements
        if (s.isEmpty()) return "undefined"
        if (s.size == 1 && s[0] is IrExpression) return write(s[0] as IrExpression, env)
        val value = s.last() as? IrExpression
        if (value == null || s.dropLast(1).any { it is IrVariable && it.origin != IrDeclarationOrigin.IR_TEMPORARY_VARIABLE || it !is IrExpression && it !is IrVariable || it is IrLoop || it is IrTry || it is IrReturn } || value is IrLoop) return closure(e, env)
        if (jumps(e)) no(e, "`return` can't be in the middle of an expression in the browser part: put it on a line of its own")
        val parts = ArrayList<String>()
        for (x in s.dropLast(1)) {
            if (x is IrVariable) {
                if (static(x, env)) continue
                val init = x.initializer ?: continue
                val n = script.name("t")
                env.frame.temps.add(n)
                val v = ex(init, env)
                env.names[x.symbol] = n
                parts.add("$n = $v")
            } else ex(x as IrExpression, env).let { if (it != "undefined") parts.add(it) }
        }
        val v = write(value, env)
        return if (parts.isEmpty()) v else "(" + parts.joinToString(", ") + ", " + v + ")"
    }

    /** A name for something of the server's in the middle of code that both have: it stays there. */
    private fun static(x: IrVariable, env: Env): Boolean {
        val caps = env.captures ?: return false
        if (env.handler || x.isVar || Types.name(x.type).let { "Mutable" in it || it.startsWith("java.util.") } || x.initializer == null || env.whole.moves(x.initializer!!, env.names) || Types.kind(x.type) == 'F' || built(x.initializer!!)) return false
        caps.alias(x, env.guards)
        return true
    }

    private fun closure(e: IrExpression, env: Env): String {
        val f = Frame(null, env.frame.mayWait, env.frame)
        val body = statements(e, env.with(frame = f), Sink.RETURN)
        val fn = "() => {${temps(f)}$body}"
        if (!f.waits) return "($fn)()"
        env.frame.waits = true
        return "(await (async $fn)())"
    }

    private fun temps(f: Frame) = if (f.temps.isEmpty()) "" else " let ${f.temps.joinToString(", ")};"

    // -----------------------------------------------------------------------------------------
    // Functions

    /** A lambda as an arrow function. */
    fun lambda(fn: IrFunction, env: Env, mayWait: Boolean? = null): String {
        val inline = mayWait ?: false
        val f = Frame(fn.symbol, inline || (env.handler && Types.kind(fn.returnType) == 'U'), env.frame)
        val ps = fn.parameters.map { p -> script.name(p.name.asString().let { if (it.startsWith("<") || it.startsWith("$")) "self" else it }).also { env.names[p.symbol] = it } }
        val body = function(fn, env.with(frame = f), f)
        if (f.waits && mayWait == null) script.asyncs.add(fn.symbol)
        return (if (f.waits) "async " else "") + "(" + ps.joinToString(", ") + ") => " + body
    }

    /** The body behind =>. */
    fun function(fn: IrFunction, env: Env, f: Frame): String {
        // A value with nothing but an initial value: @Shared val kinds = listOf("bug", "chore")
        val p = (fn as? IrSimpleFunction)?.correspondingPropertySymbol?.owner
        if (p != null && fn === p.getter && fn.origin == IrDeclarationOrigin.DEFAULT_PROPERTY_ACCESSOR && p.backingField != null && p.parentClassOrNull == null) {
            if (p.isVar) no(fn, "a var is the server's own: it can change there at any time")
            val v = ex(p.backingField!!.initializer?.expression ?: no(fn, "it has no value here"), env)
            return if (f.temps.isEmpty()) (if (v.startsWith("{")) "($v)" else v) else "{${temps(f)} return $v; }"
        }
        val all = (fn.body as? IrBlockBody)?.statements ?: (fn.body as? IrExpressionBody)?.let { listOf(it.expression) } ?: return "{}"
        val only = all.singleOrNull()
        if (only is IrReturn && only.returnTargetSymbol == fn.symbol && !needsStatements(only.value)) {
            val v = ex(only.value, env)
            if (f.temps.isEmpty()) return if (v.startsWith("{")) "($v)" else v
            return "{${temps(f)} return $v; }"
        }
        val sb = StringBuilder()
        sequence(all, env) { s, g, _ -> sb.append(statement(s, g)) }
        return "{${temps(f)}$sb }"
    }

    private fun needsStatements(e: IrExpression): Boolean = Types.kind(e.type) == 'U' || jumps(e) || strip(e).let { it is IrTry || it is IrLoop || (it is IrBlock && it.statements.any { s -> s is IrVariable && s.origin != IrDeclarationOrigin.IR_TEMPORARY_VARIABLE }) || (it is IrWhen && it.branches.any { b -> needsStatements(b.result) }) }

    private fun reference(e: IrFunctionReference, env: Env): String {
        val f = e.symbol.owner
        val ps = f.parameters.indices.map { "a$it" }
        val given = f.parameters.indices.filter { e.arguments[it] == null }
        val args = f.parameters.indices.map { if (e.arguments[it] != null) ex(e.arguments[it]!!, env) else ps[it] }
        if (f is IrSimpleFunction) {
            env.whole.function(f, e, env)?.let { (n, front) ->
                if (f.symbol in script.asyncs) { script.asyncs.add(e.symbol); return "async (${given.joinToString(", ") { ps[it] }}) => await $n($front${args.joinToString(", ")})" }
                return "(${given.joinToString(", ") { ps[it] }}) => $n($front${args.joinToString(", ")})"
            }
            Table.both[key(f, f.parameters.firstOrNull()?.type)]?.let { return "(${given.joinToString(", ") { ps[it] }}) => " + fill(it, args, f.parameters.map { p -> p.type }, e, env) }
        }
        no(e, "`::${plain(f)}` can't run in the browser: " + serverOnly(f))
    }

    /** Whether a return or a break leaves the expression. */
    private fun jumps(e: IrElement): Boolean {
        val inside = HashSet<Any>()
        var found = false
        e.acceptVoidAll { x ->
            when (x) {
                is IrFunction -> inside.add(x.symbol)
                is IrLoop -> inside.add(x)
                is IrReturnableBlock -> inside.add(x.symbol)
            }
        }
        e.acceptVoidAll { x -> if (x is IrReturn && x.returnTargetSymbol !in inside || x is IrBreakContinue && x.loop !in inside) found = true }
        return found
    }

    // -----------------------------------------------------------------------------------------
    // Statements

    /** What becomes of a statement's value. */
    enum class Sink { DROP, RETURN }

    private val labels = HashMap<Any, String>()

    fun statement(s: IrStatement, env: Env, sink: Sink = Sink.DROP, into: String? = null): String {
        here(s)
        val m = if (s.startOffset >= 0) "\u0001${s.startOffset}\u0002" else ""
        fun out(v: String) = when {
            into != null -> " $m$into = $v;"
            sink == Sink.RETURN -> " ${m}return $v;"
            v == "undefined" || v == "null" -> ""
            else -> " $m$v;"
        }
        when (s) {
            is IrVariable -> {
                if (static(s, env)) return ""
                val init = s.initializer
                val n = script.name(s.name.asString().let { if (it.startsWith("<")) "x" else it })
                env.whole.shadow(s)?.let { env.names[s.symbol] = it; return "" }
                if (init == null) { env.names[s.symbol] = n; return " ${m}let $n;" }
                if (jumps(init) || init is IrTry || (strip(init) as? IrWhen)?.branches?.any { needsStatements(it.result) && Types.kind(it.result.type) != 'U' } == true) {
                    val code = statement(init, env, Sink.DROP, n)
                    env.names[s.symbol] = n
                    return " ${m}let $n;$code"
                }
                val v = ex(init, env)
                env.names[s.symbol] = n
                return " $m${if (s.isVar) "let" else "const"} $n = $v;"
            }
            is IrSimpleFunction -> {
                env.whole.function(s, s, env)
                return ""
            }
            is IrTypeOperatorCall -> if (s.operator == IrTypeOperator.IMPLICIT_COERCION_TO_UNIT || s.operator == IrTypeOperator.IMPLICIT_CAST) return statement(s.argument, env, sink, into)
            is IrReturn -> {
                env.frame.loops[s.returnTargetSymbol]?.let { return effect(s.value, env) + " ${m}continue $it;" }
                var f: Frame? = env.frame
                if (f!!.target == null) while (f != null && f.target == null) f = f.up
                if (env.frame.target == null || f?.target != s.returnTargetSymbol) no(s, "This `return` leaves a function inside another one, which JavaScript has no way to say: use if and else, or a for loop")
                if (Types.kind(s.value.type) == 'U') return effect(s.value, env) + " ${m}return;"
                if (Types.never(s.value.type)) return statement(s.value, env)
                return statement(s.value, env, Sink.RETURN)
            }
            is IrWhen -> if (s.origin != IrStatementOrigin.ANDAND && s.origin != IrStatementOrigin.OROR && (sink == Sink.DROP && into == null || needsStatements(s) || jumps(s))) {
                val sb = StringBuilder()
                var g = env
                for ((i, b) in s.branches.withIndex()) {
                    if (always(b.condition)) { sb.append(if (i == 0) " {" else " else {").append(statement(b.result, g, sink, into)).append(" }"); break }
                    val c = ex(b.condition, g)
                    sb.append(if (i == 0) " ${m}if (" else " else if (").append(c).append(") {").append(statement(b.result, g.with(guards = g.guards + g.whole.guard(b.condition, true, g)), sink, into)).append(" }")
                    g = g.with(guards = g.guards + g.whole.guard(b.condition, false, g))
                }
                return sb.toString()
            }
            is IrTry -> {
                val sb = StringBuilder(" ${m}try {").append(statement(s.tryResult, env, sink, into)).append(" }")
                if (s.catches.isNotEmpty()) {
                    val n = script.name("x")
                    sb.append(" catch ($n) {")
                    var all = false
                    for ((i, c) in s.catches.withIndex()) {
                        val t = Types.name(c.catchParameter.type).substringAfterLast('.')
                        env.names[c.catchParameter.symbol] = n
                        val body = statement(c.result, env, sink, into)
                        if (t == "Exception" || t == "Throwable" || t == "RuntimeException") { sb.append(if (i == 0) body else " else {$body }"); all = true; break }
                        sb.append(if (i == 0) " if (" else " else if (").append("__kt.isA($n, ${js(t)})) {").append(body).append(" }")
                    }
                    if (!all) sb.append(" else throw $n;")
                    sb.append(" }")
                }
                s.finallyExpression?.let { sb.append(" finally {").append(statement(it, env)).append(" }") }
                return sb.toString()
            }
            is IrThrow -> return " ${m}throw ${ex(s.value, env)};"
            is IrWhileLoop -> {
                val c = ex(s.condition, env)
                val b = s.body?.let { statement(it, env) } ?: ""
                return " $m${label(s)}while ($c) {$b }"
            }
            is IrDoWhileLoop -> {
                val b = s.body?.let { statement(it, env) } ?: ""
                return " $m${label(s)}do {$b } while (${ex(s.condition, env)});"
            }
            is IrBreak -> return " break ${labels.getOrPut(s.loop) { script.name("L") }};"
            is IrContinue -> return " continue ${labels.getOrPut(s.loop) { script.name("L") }};"
            is IrContainerExpression -> {
                forLoop(s, env)?.let { return " $m$it" }
                if (s is IrBlock && sink == Sink.DROP && into == null && (s.origin == IrStatementOrigin.POSTFIX_INCR || s.origin == IrStatementOrigin.POSTFIX_DECR)) {
                    val v = s.statements.filterIsInstance<IrVariable>().singleOrNull()
                    val w = s.statements.mapNotNull { strip(it as? IrExpression) as? IrSetValue }.singleOrNull()
                    if (v != null && w != null) { env.names[v.symbol] = ex(v.initializer!!, env); return " $m${ex(w, env)};" }
                }
                val inner = s.statements
                val sb = StringBuilder()
                sequence(inner, env) { x, g, i -> sb.append(if (i == inner.size - 1) statement(x, g, sink, into) else statement(x, g)) }
                return if (s is IrBlock && inner.any { it is IrVariable } && sink == Sink.DROP) " {$sb }" else sb.toString()
            }
            is IrCall -> looping(s, env)?.let { return it }
            is IrClass -> no(s, "A class inside a handler or markup is only the server's: declare it at the top of the file")
        }
        val e = s as? IrExpression ?: no(s, "This can't be in the browser part")
        if (Types.never(e.type)) return " $m${ex(e, env)};"
        return out(ex(e, env))
    }

    /** Statements one after the other: behind `if (!admin) return`, the server knows that it may be an admin. */
    fun sequence(list: List<IrStatement>, env: Env, write: (IrStatement, Env, Int) -> Unit) {
        var g = env
        for ((i, s) in list.withIndex()) {
            write(s, g, i)
            g = g.with(guards = g.guards + behind(s, g))
        }
    }

    private fun behind(s: IrStatement, env: Env): List<IrExpression?> {
        val w = strip(s as? IrExpression) as? IrWhen ?: return emptyList()
        if (env.captures == null || w.origin == IrStatementOrigin.ANDAND || w.origin == IrStatementOrigin.OROR) return emptyList()
        fun leaves(e: IrExpression) = Types.never(e.type) || (e as? IrContainerExpression)?.statements?.lastOrNull().let { it is IrReturn || it is IrThrow || it is IrBreakContinue } || e is IrReturn
        val out = ArrayList<IrExpression?>()
        if (w.branches.size == 2 && always(w.branches[1].condition) && leaves(w.branches[1].result) && !leaves(w.branches[0].result)) out.add(env.whole.guard(w.branches[0].condition, true, env))
        for (b in w.branches) if (!always(b.condition) && leaves(b.result)) out.add(env.whole.guard(b.condition, false, env)) else break
        return out
    }

    private fun effect(e: IrExpression, env: Env): String = if (e is IrGetObjectValue) "" else statement(e, env)

    private fun statements(e: IrExpression, env: Env, sink: Sink): String = statement(e, env, sink)

    private fun label(l: Any) = labels[l]?.let { "$it: " } ?: ""

    /** `for (x in list)`, which Kotlin's compiler has as a while loop over an iterator. */
    private fun forLoop(e: IrContainerExpression, env: Env): String? {
        if (e.origin != IrStatementOrigin.FOR_LOOP) return null
        val it = e.statements.firstOrNull() as? IrVariable ?: return null
        val loop = e.statements.getOrNull(1) as? IrWhileLoop ?: return null
        val source = (strip(it.initializer) as? IrCall)?.arguments?.get(0) ?: return null
        val body = loop.body as? IrContainerExpression ?: return null
        val item = body.statements.firstOrNull() as? IrVariable ?: return null
        val list = ex(source, env)
        val sb = StringBuilder()
        val n = script.name(item.name.asString().let { x -> if (x.startsWith("<")) "x" else x })
        env.names[item.symbol] = n
        sequence(body.statements.drop(1), env) { s, g, _ -> sb.append(statement(s, g)) }
        return "${label(loop)}for (const $n of ${if (source.type.let(Types::kind) == 'S') "$list.split(\"\")" else list}) {$sb }"
    }

    /** forEach and repeat as statements are loops, so that they can wait and `return` works in them. */
    private fun looping(c: IrCall, env: Env): String? {
        if (!env.handler) return null
        val f = c.symbol.owner
        val name = fq(f)
        val repeat = name == "kotlin.repeat"
        if (!repeat && name != "kotlin.collections.forEach") return null
        val fn = (strip(c.arguments[1]) as? IrFunctionExpression)?.function ?: return null
        val list = if (repeat) "__kt.range(0, ${ex(c.arguments[0]!!, env)} - 1)" else ex(c.arguments[0]!!, env)
        val n = script.name(fn.parameters.last().name.asString().let { x -> if (x.startsWith("<")) "x" else x })
        env.names[fn.parameters.last().symbol] = n
        val label = script.name("L")
        env.frame.loops[fn.symbol] = label
        val body = StringBuilder()
        sequence((fn.body as IrBlockBody).statements, env) { s, g, _ -> body.append(statement(s, g)) }
        return " $label: for (const $n of $list) {$body }"
    }

    // -----------------------------------------------------------------------------------------
    // Calls

    private fun key(f: IrFunction, receiver: IrType?): String = (receiver?.let(Types::kind) ?: 'F') + "." + plain(f)

    private fun serverOnly(f: IrFunction): String {
        val n = plain(f)
        if (f is IrSimpleFunction && f.parent is IrFunction) return "$n() is inside another function: put it at the top of the file and mark it @Shared"
        return if (f is IrSimpleFunction && f.fileOrNull != null) "$n() is a function of the server. Call it for a value before the markup, make it @Rpc and call it in a handler, or, if it only computes something and may be read by everybody, mark it @Shared"
        else "`$n` isn't among the functions of Kotlin's library that the browser part has. Compute the value on the server (a val that isn't built from state, or an @Rpc function)"
    }

    /** A member of what `by call(...)` gives: each is state of its own in the page. */
    private fun asked(e: IrCall, member: String, env: Env): String {
        val (n, at) = (strip(e.arguments[0]) as? IrGetValue)?.let { env.whole.asked(it.symbol.owner) } ?: no(e, "`$member` can be asked only of a value made with `by call(...)` in this component")
        fun state(k: String) = "s[${js("$n.$k")}]"
        return when (member) {
            "data" -> "__kt.typed(${state("data")}, ${described(Types.arg(e.arguments[0]!!.type, 0) ?: no(e, "What call() answers has to be said: call<Weather>(...)"), e)})"
            "problems" -> "__kt.fieldErrors({ data: ${state("errorData")} })"
            "run" -> {
                if (!env.handler) no(e, "run() is for handlers: a GET is asked by itself when the page is there")
                val body = e.arguments[1]
                val k = body?.let { Types.kind(it.type) }
                env.frame.waits = true
                val v = if (body == null || strip(body).let { it is IrConst && it.value == null }) "" else if (Types.name(body.type) == "dev.lyn.kotlin.LynFile") ", " + ex(body, env)
                else if (k == 'M' || k == 'A' || k == 'L') ", __kt.outgoing(${ex(body, env)}, ${sent(body, e)})" else no(body, "run() sends a map, a data class, a list or a file")
                "(await s.__call($at$v))"
            }
            else -> state(member)
        }
    }

    /** The same for what is sent: in mapOf("name" to name, "tags" to tags) each value has a type of its own. */
    private fun sent(x: IrExpression, at: IrElement): String {
        val c = strip(x) as? IrCall
        val pairs = (c?.takeIf { fq(it.symbol.owner) == "kotlin.collections.mapOf" }?.arguments?.get(0)?.let { (it as? IrVararg)?.elements ?: listOf(it) }).orEmpty().map { strip(it as? IrExpression) as? IrCall }
        val keys = pairs.map { p -> p?.takeIf { fq(it.symbol.owner) == "kotlin.to" }?.let { (strip(it.arguments[0]) as? IrConst)?.value as? String } }
        if (pairs.isEmpty() || keys.any { it == null }) return described(x.type, at)
        return "[\"o\", { ${pairs.indices.joinToString(", ") { js(keys[it]!!) + ": " + sent(pairs[it]!!.arguments[1]!!, at) }} }]"
    }

    /** A type for the browser's part, which makes Kotlin's values of JSON and JSON of them; see typed() in runtime/kotlin.js. */
    private fun described(t: IrType, at: IrElement, depth: Int = 0): String {
        if (depth > 8) no(at, "${Types.show(t)} is too deep for call()")
        val d = when (Types.kind(t)) {
            'S', 'V', 'C' -> "\"s\""
            'I' -> "\"i\""
            'J', 'D' -> "\"n\""
            'B' -> "\"b\""
            'O' -> "[\"e\", [${Types.entries(Types.cls(t)!!).joinToString(", ") { js(it.name.asString()) }}]]"
            'L' -> "[\"l\", ${described(Types.item(t) ?: no(at, "The kind of items isn't known"), at, depth + 1)}]"
            'M' -> { if (Types.arg(t, 0)?.let(Types::kind) != 'S') no(at, "Maps of call() have texts as their keys"); "[\"m\", ${described(Types.arg(t, 1) ?: no(at, "The kind of values isn't known"), at, depth + 1)}]" }
            'A' -> "{ " + Types.properties(Types.cls(t)!!).joinToString(", ") { p -> js(p.name.asString()) + ": " + described(p.getter?.returnType ?: p.backingField!!.type, at, depth + 1) } + " }"
            else -> if (Types.name(t) == "kotlin.Any") "\"*\"" else no(at, "call() can't send or read ${Types.show(t)}: it knows texts, numbers, Boolean, lists, maps and data classes")
        }
        return if (Types.nullable(t)) "[\"?\", $d]" else d
    }

    private fun call(e: IrCall, env: Env): String {
        val f = e.symbol.owner
        val name = fq(f)
        val a = e.arguments
        val first = a.firstOrNull()
        markup(e)?.let { fn -> return kids(fn, env, true) }
        if (name.startsWith("dev.lyn.kotlin.LynCall.")) return asked(e, name.substringAfterLast('.'), env)
        if (name.endsWith("oWhenBranchMatchedException")) return "__kt.fail(\"No branch of when fits\")"
        COMPARE[name]?.let { op ->
            if (Types.kind(a[0]!!.type) == 'J' || Types.kind(a[1]!!.type) == 'J') return "(__kt.lcmp(${ex(a[0]!!, env)}, ${ex(a[1]!!, env)}) $op 0)"
            return "(${ex(a[0]!!, env)} $op ${ex(a[1]!!, env)})"
        }
        when (name) {
            "kotlin.internal.ir.EQEQ", "kotlin.internal.ir.ieee754equals" -> return equal(a[0]!!, a[1]!!, e, env)
            "kotlin.Boolean.not" -> return if (e.origin == IrStatementOrigin.EXCLEQ) equal((strip(a[0]) as? IrCall)?.arguments?.get(0) ?: return "!${ex(a[0]!!, env)}", (strip(a[0]) as IrCall).arguments[1]!!, e, env, true) else "!${ex(a[0]!!, env)}"
            "dev.lyn.kotlin.rawHtml" -> return "__kt.node({ \$h: ${ex(a[0]!!, env)} })"
            "dev.lyn.kotlin.lynAllowed", "dev.lyn.kotlin.isAllowed" -> no(e, "What a visitor may do is known on the server only: put it into a val before the markup (`val mayDelete = isAllowed(\"...\")`)")
            "kotlin.Any.toString", "kotlin.toString" -> return text(first!!, env)
            "kotlin.Any.equals" -> return equal(a[0]!!, a[1]!!, e, env)
            "kotlin.collections.joinToString" -> {
                val list = ex(first!!, env)
                val sep = listOf(1, 2, 3, 4, 5).map { a.getOrNull(it)?.let { x -> ex(x, env) } ?: "undefined" }
                val by = a.getOrNull(6)
                val item = Types.item(first.type) ?: no(e, "joinToString() needs a list whose kind of items is known")
                val fn = if (by != null) ex(by, env) else "(x) => " + string("x", item, e, env).let { if (it.startsWith("{")) "($it)" else it }
                return "__kt.join($list, ${sep.joinToString(", ")}, $fn)"
            }
            "kotlin.text.format" -> no(e, "String.format() isn't in the browser part: format the value on the server, or use padStart() and roundToInt()")
            "kotlin.comparisons.naturalOrder" -> return comparator(Types.arg(e.type, 0) ?: no(e, "What is compared here isn't known"), e)
            "kotlin.comparisons.reverseOrder" -> return "((a, b) => (${comparator(Types.arg(e.type, 0) ?: no(e, "What is compared here isn't known"), e)})(b, a))"
            "kotlin.comparisons.reversed", "java.util.Comparator.reversed" -> return "__kt.put(${ex(first!!, env)}, (f) => (a, b) => f(b, a))"
            "kotlin.comparisons.compareBy", "kotlin.comparisons.compareByDescending", "kotlin.comparisons.thenBy", "kotlin.comparisons.thenByDescending" -> {
                val then = name.contains(".then")
                val keys = a.drop(if (then) 1 else 0).filterNotNull().flatMap { x -> (x as? IrVararg)?.elements?.map { it as IrExpression } ?: listOf(x) }.map { x ->
                    val of = (((strip(x) as? IrFunctionExpression)?.function?.body as? IrBlockBody)?.statements?.lastOrNull() as? IrReturn)?.value?.let(::compared) ?: (x.type as? IrSimpleType)?.arguments?.lastOrNull()?.typeOrNull ?: no(x, "What is compared here isn't known")
                    "__kt.key(${ex(x, env)}, ${comparator(of, x)}${if (name.endsWith("Descending")) ", true" else ""})"
                }
                return if (!then && keys.size == 1) keys[0] else "__kt.byAll(" + ((if (then) listOf(ex(first!!, env)) else emptyList()) + keys).joinToString(", ") + ")"
            }
            "kotlin.lazy" -> no(e, "`by lazy` isn't in the browser part: write the value itself")
        }
        // A property: of a data class, an enum, or one that the app wrote
        val prop = f.correspondingPropertySymbol?.owner
        if (prop != null && f === prop.getter) {
            val r = first
            if (r == null) {
                (prop.backingField?.initializer?.expression as? IrConst)?.takeIf { prop.isConst }?.let { return constant(it) }
                env.captures?.take(e, env.guards, prop.name.asString())?.let { return it }
                env.whole.function(f, e, env)?.let { (n, front) -> return "$n($front)" }
                no(e, "`${prop.name.asString()}` is the server's, and this code runs in the browser alone. Mark it @Shared if the browser may compute it too (then everybody can read its code)")
            }
            if (env.handler && env.captures != null && chain(e, env)) env.captures.take(e, env.guards, path(e))?.let { return it }
            if (prop.fileOrNull != null || Types.kind(r.type) == 'O' || Types.kind(r.type) == 'A') return property(prop, ex(r, env), e, env)
        }
        if (prop != null && f === prop.setter) {
            if (!env.handler) no(e, "Something is changed here while the page is drawn: that is for handlers")
            return "${ex(first!!, env)}.${prop.name.asString()} = ${ex(a[1]!!, env)}"
        }
        // Functions of a data class
        val owner = f.parentClassOrNull
        if (owner != null && owner.isData && f.name.asString().startsWith("component") && f.origin == IrDeclarationOrigin.GENERATED_DATA_CLASS_MEMBER) {
            val p = Types.properties(owner)[f.name.asString().removePrefix("component").toInt() - 1]
            return property(p, ex(first!!, env), e, env)
        }
        if (owner != null && owner.isData && f.name.asString() == "copy" && f.origin == IrDeclarationOrigin.GENERATED_DATA_CLASS_MEMBER) {
            script.whole(first!!.type)
            val x = ex(first, env)
            return "__kt.copy($x, {" + f.parameters.drop(1).withIndex().filter { a[it.index + 1] != null }.joinToString(", ") { (i, p) -> " ${p.name.asString()}: ${ex(a[i + 1]!!, env)}" } + " })"
        }
        if (owner != null && owner.kind == org.jetbrains.kotlin.descriptors.ClassKind.ENUM_CLASS && f.name.asString() == "values") return "[" + Types.entries(owner).joinToString(", ") { js(it.name.asString()) } + "]"
        // A handler, or another function in a variable
        if (f.name.asString() == "invoke" && first != null && Types.kind(first.type) == 'F') return invoke(e, first, env)
        // The app's own functions
        if (f.hasAnnotation(org.jetbrains.kotlin.name.FqName("dev.lyn.kotlin.Rpc"))) return remote(e, f, env)
        env.whole.function(f, e, env)?.let { (n, front) ->
            val args = f.parameters.indices.map { i -> a[i]?.let { ex(it, env) } ?: "undefined" }.dropLastWhile { it == "undefined" }
            val call = "$n($front${args.joinToString(", ")})"
            if (f.symbol !in script.asyncs) return call
            if (!env.frame.mayWait) no(e, "${plain(f)}() asks the server, which can't be waited for here: call it straight in the handler")
            env.frame.waits = true
            return "(await $call)"
        }
        if (f.name.asString() == "invoke" || owner?.name?.asString() == "LynScope") no(e, "This belongs at the top of the component")
        if (a.any { it != null && Types.name(it.type) == "kotlin.Float" }) no(e, FLOAT)
        // Numbers
        val k = first?.let { Types.kind(it.type) } ?: 'F'
        ARITH[f.name.asString()]?.let { op ->
            if (k in "IJD" && a.size == 2 && Types.kind(a[1]!!.type) in "IJD") {
                val x = ex(first!!, env); val y = ex(a[1]!!, env)
                return when (Types.kind(f.returnType)) {
                    'I' -> when (op) { "*" -> "Math.imul($x, $y)"; "/" -> "__kt.idiv($x, $y)"; "%" -> "__kt.irem($x, $y)"; else -> "($x $op $y | 0)" }
                    'J' -> "__kt.ln(${js(op)}, $x, $y)"
                    'D' -> {
                        // NaN is text in the page's JSON, and + would join it
                        fun of(v: IrExpression, c: String) = if (Types.kind(v.type) == 'J') "Number($c)" else if (op == "+" && Types.kind(v.type) == 'D' && Regex("[A-Za-z_$][A-Za-z0-9_$.]*").matches(c)) "+$c" else c
                        "(${of(first, x)} $op ${of(a[1]!!, y)})"
                    }
                    else -> no(e, FLOAT)
                }
            }
            if (k == 'C' && a.size == 2) {
                val x = ex(first!!, env); val y = ex(a[1]!!, env)
                return if (Types.kind(a[1]!!.type) == 'C') "($x.charCodeAt(0) - $y.charCodeAt(0))" else "String.fromCharCode($x.charCodeAt(0) $op $y & 65535)"
            }
            if (k == 'S' && op == "+") return "(${if (Types.nullable(first!!.type)) "String(${ex(first, env)})" else ex(first, env)} + ${text(a[1]!!, env)})"
            if (k == 'L' && a.size == 2 && (op == "+" || op == "-")) {
                val many = Types.kind(f.parameters[1].type) == 'L'
                val x = ex(first!!, env); val y = ex(a[1]!!, env)
                val set = Types.name(f.returnType).endsWith("Set")
                if (op == "+") return (if (set) "__kt.distinct" else "") + (if (many) "([...$x, ...$y])" else "([...$x, $y])").let { if (set) it else it.substring(1, it.length - 1) }
                return if (many) "$x.filter((x) => __kt.index($y, x) < 0)" else "__kt.minus($x, $y)"
            }
            if (k == 'M' && a.size == 2) {
                val x = ex(first!!, env); val y = ex(a[1]!!, env)
                if (op == "+") return "__kt.mplus($x, ${when (Types.kind(a[1]!!.type)) { 'P' -> "[[$y.first, $y.second]]"; 'M' -> y; else -> "$y.map((x) => [x.first, x.second])" }})"
                if (op == "-") return "$x.filter((x) => " + (if (Types.kind(f.parameters[1].type) == 'L') "__kt.index($y, x[0]) < 0" else "!__kt.eq(x[0], $y)") + ")"
            }
        }
        val n = f.name.asString()
        if (n == "rangeTo" || n == "rangeUntil") {
            if (k == 'C') return "__kt.chars(${ex(first!!, env)}, ${ex(a[1]!!, env)})"
            if (k == 'I') return "__kt.range(${ex(first!!, env)}, ${ex(a[1]!!, env)}${if (n == "rangeUntil") " - 1" else ""})"
            no(e, "A range of ${Types.show(first!!.type)} can only be asked for `in`")
        }
        if (n == "contains" && a.size == 2) {
            val r = strip(first) as? IrCall
            val rn = r?.symbol?.owner?.name?.asString()
            if (r != null && (rn == "rangeTo" || rn == "rangeUntil" || fq(r.symbol.owner) == "kotlin.ranges.until") && Types.kind(r.arguments[0]!!.type) in "ICDS") {
                return "__kt.within(${ex(a[1]!!, env)}, ${ex(r.arguments[0]!!, env)}, ${ex(r.arguments[1]!!, env)}, ${rn != "rangeTo"})"
            }
        }
        // Kotlin's library
        val lib = f.fileOrNull == null || f.isFakeOverride
        if (n == "compareTo" && k == 'O') return "(${comparator(first!!.type, e)})(${ex(first, env)}, ${ex(a[1]!!, env)})"
        if (lib) {
            var args: List<String?> = a.mapIndexed { i, x -> if (x == null || i == 0 && name.startsWith("dev.lyn.kotlin.Browser.")) null else argument(x, e, i, env) }
            if (name in OF && args.size == 1 && args[0] != null && (f.parameters[0] as IrValueParameter).varargElementType == null) args = listOf("[${args[0]}]")
            val only = if (k == 'L' && first != null && (env.handler || own(first, env)) && Types.name(first.type).endsWith("Set")) Table.handler["Q.${plain(f)}"] else null // (a set)
            // list += others: the same name as for one thing
            val many = if (k == 'L' && f.parameters.getOrNull(1)?.name?.asString() == "elements" && (env.handler || own(first, env))) when (plain(f)) { "plusAssign" -> Table.handler[if (only != null) "Q.addAll" else "L.addAll"]; "minusAssign" -> Table.handler["L.removeAll"]; else -> null } else null
            val t = many ?: only ?: Table.both["F.$name"] ?: (if (first != null) Table.both["$k.${plain(f)}"] else null) ?: (if (env.handler || own(first, env)) Table.handler["F.$name"] ?: Table.handler["$k.${plain(f)}"] else null)
            scope(e, f, name, args, env)?.let { return it }
            if (t != null) {
                if (env.handler && first != null && plain(f) in Table.CHANGES && Table.both["$k.${plain(f)}"] == null && k !in "LM") no(e, serverOnly(f))
                // An argument that the line of the table doesn't speak of would be passed over
                for (i in 1 until a.size) if (a[i] != null && !Regex("#[a-z]?$i(?![0-9])").containsMatchIn(t)) no(a[i]!!, "In the browser ${plain(f)}() has no `${f.parameters[i].name}`")
                val waiting = e.arguments.any { x -> val l = strip(x); l is IrFunctionExpression && l.function.symbol in script.asyncs }
                if (waiting) return waitingFor(e, f, args.map { v -> v ?: "undefined" }, env)
                return fill(t, args.map { v -> v ?: "undefined" }, f.parameters.mapIndexed { i, q -> a[i]?.type ?: q.type }, e, env)
            }
            if (name.startsWith("dev.lyn.kotlin.")) no(e, "${plain(f)} belongs in a handler: it is for the browser, after something happened")
            if (!env.handler && Table.handler["$k.${plain(f)}"] != null) no(e, "${plain(f)}() changes a list while the page is drawn: that is for handlers")
        }
        no(e, serverOnly(f))
    }

    /** A list that the code made itself, in a `run { ... }`: it may be filled while drawing. */
    private fun own(e: IrExpression?, env: Env) = (strip(e) as? IrGetValue)?.let { it.symbol.owner is IrVariable && it.symbol in env.names } == true

    /** An argument of a library function: a lambda may wait only where that is written as a loop. */
    private fun argument(v: IrExpression, call: IrCall, i: Int, env: Env): String {
        val fn = (strip(v) as? IrFunctionExpression)?.function ?: return ex(v, env)
        val name = fq(call.symbol.owner)
        val may = env.handler && env.frame.mayWait && (name in SCOPES || plain(call.symbol.owner) in WAITING) || name == "dev.lyn.kotlin.Browser.after"
        val s = lambda(fn, env, may)
        if (s.startsWith("async ") && name != "dev.lyn.kotlin.Browser.after") script.asyncs.add(fn.symbol)
        return s
    }

    /** let, run, also, ... */
    private fun scope(e: IrCall, f: IrSimpleFunction, name: String, args: List<String?>, env: Env): String? {
        if (name !in SCOPES) return null
        val fn = args.last()!!
        val waits = fn.startsWith("async ")
        fun wait(s: String): String { if (!waits) return s; env.frame.waits = true; return "(await $s)" }
        val a = if (waits) "a" else ""
        return when (name) {
            "kotlin.let", "kotlin.with" -> wait("($fn)(${args[0]})")
            "kotlin.run" -> wait("($fn)(${if (args.size == 2) args[0] else ""})")
            "kotlin.also", "kotlin.apply" -> wait("__kt.${a}also(${args[0]}, $fn)")
            "kotlin.takeIf" -> wait("__kt.${a}takeIf(${args[0]}, $fn, true)")
            "kotlin.takeUnless" -> wait("__kt.${a}takeIf(${args[0]}, $fn, false)")
            else -> wait("__kt.${if (waits) "wait.map" else "map"}(__kt.range(0, ${args[0]} - 1), $fn)")
        }
    }

    private fun waitingFor(e: IrCall, f: IrFunction, args: List<String>, env: Env): String {
        val w = WAITING[plain(f)] ?: no(e, "${plain(f)} { ... } can't wait for the server in the middle: call the server function before it, or in a for loop")
        env.frame.waits = true
        return "(await __kt.wait.$w(${args.joinToString(", ")}))"
    }

    /** Puts the arguments into a line of the table. */
    private fun fill(t: String, args: List<String>, types: List<IrType>, at: IrElement, env: Env): String {
        fun type(i: Int) = types[i]
        fun result(i: Int): IrType? = (types.getOrNull(i) as? IrSimpleType)?.arguments?.lastOrNull()?.typeOrNull
        val twice = Regex("#0(?![0-9])").findAll(t).count() > 1 && args.isNotEmpty() && !Regex("[A-Za-z_$][A-Za-z0-9_$.]*").matches(args[0])
        val s = Regex("#([a-z]?)([0-9])").replace(t) { m ->
            val i = m.groupValues[2].toInt()
            when (m.groupValues[1]) {
                "" -> if (i == 0 && twice) "\u0003" else args.getOrNull(i) ?: "undefined"
                "s" -> string(args[i], type(i), at, env)
                "c" -> comparator(if (i == 0) Types.item(type(0)) ?: type(0) else result(i) ?: no(at, "What is compared here isn't known"), at)
                "k" -> js((result(i)?.let(Types::kind) ?: '?').toString())
                "e" -> js((Types.item(type(i))?.let(Types::kind) ?: '?').toString())
                "t" -> js(Types.kind(type(i)).toString())
                else -> "undefined"
            }
        }.replace(Regex("(, undefined)+\\)"), ")")
        return if (twice) "__kt.put(${args[0]}, (r) => ${s.replace("\u0003", "r").let { if (it.startsWith("{")) "($it)" else it }})" else if (s.startsWith("{")) "($s)" else s
    }

    /** How values of a type are put in order. */
    private fun comparator(t: IrType, at: IrElement): String = when (Types.kind(t)) {
        'I', 'C', 'B', 'S' -> "__kt.order"
        'D' -> "__kt.dcmp"
        'J' -> "__kt.lcmp"
        'O' -> "__kt.by([" + Types.entries(Types.cls(t)!!).joinToString(", ") { js(it.name.asString()) } + "])"
        else -> no(at, "${Types.show(t)} can't be put in order in the browser")
    }

    private fun equal(x: IrExpression, y: IrExpression, at: IrElement, env: Env, not: Boolean = false): String {
        val a = Types.kind(x.type); val b = Types.kind(y.type)
        val l = ex(x, env); val r = ex(y, env)
        if (y is IrConst && y.value == null || x is IrConst && x.value == null) return "($l ${if (not) "!=" else "=="} $r)"
        if (a in "SCIJDBO" && b in "SCIJDBO") return "(${if (Types.nullable(x.type)) "($l ?? null)" else l} ${if (not) "!==" else "==="} ${if (Types.nullable(y.type)) "($r ?? null)" else r})"
        for (z in listOf(x, y)) {
            val c = Types.cls(z.type)
            if (c != null && Types.kind(z.type) == 'A' && Types.own(c, "equals")) no(at, "${c.name} has an equals() of its own, which runs on the server only")
            script.whole(z.type)
        }
        if (a !in "ALMPTVE" || b !in "ALMPTVE") no(at, "${Types.show(x.type)} can't be compared in the browser as Kotlin does it")
        return (if (not) "!" else "") + (if (a == 'M') "__kt.meq" else if (Types.name(x.type).endsWith("Set")) "__kt.seteq" else "__kt.eq") + "($l, $r)"
    }

    private fun chain(e: IrExpression, env: Env): Boolean = when (e) {
        is IrGetValue -> env.names[e.symbol] == null && env.whole.value(e.symbol.owner, env) == null
        is IrCall -> {
            val p = e.symbol.owner.correspondingPropertySymbol?.owner
            p != null && e.symbol.owner === p.getter && (e.arguments.isEmpty() || (Types.kind(e.arguments[0]!!.type) == 'A' && !Types.nullable(e.arguments[0]!!.type) && chain(e.arguments[0]!!, env)))
        }
        is IrTypeOperatorCall -> e.operator == IrTypeOperator.IMPLICIT_CAST && !Types.nullable(e.type) && chain(e.argument, env)
        else -> false
    }

    private fun path(e: IrExpression): String = when (e) {
        is IrGetValue -> e.symbol.owner.name.asString()
        is IrCall -> (e.arguments.firstOrNull()?.let { path(it) + "_" } ?: "") + plain(e.symbol.owner)
        is IrTypeOperatorCall -> path(e.argument)
        else -> "x"
    }

    private fun property(p: IrProperty, on: String, at: IrElement, env: Env): String {
        val n = p.name.asString()
        val c = p.parentClassOrNull
        if (c != null && c.kind == org.jetbrains.kotlin.descriptors.ClassKind.ENUM_CLASS || p.fqNameWhenAvailable?.asString()?.startsWith("kotlin.Enum.") == true) {
            if (n == "name") return on
            if (n == "entries" && c != null) return "[" + Types.entries(c).joinToString(", ") { js(it.name.asString()) } + "]"
            val e = c?.takeIf { it.kind == org.jetbrains.kotlin.descriptors.ClassKind.ENUM_CLASS } ?: (at as? IrCall)?.arguments?.firstOrNull()?.type?.let(Types::cls) ?: no(at, "This enum isn't known here")
            val all = Types.entries(e)
            if (n == "ordinal") return "[" + all.joinToString(", ") { js(it.name.asString()) } + "].indexOf($on)"
            val i = e.primaryConstructor?.parameters?.indexOfFirst { it.name.asString() == n } ?: -1
            val values = all.map { x -> ((x.initializerExpression?.expression as? IrEnumConstructorCall)?.arguments?.getOrNull(i) ?: e.primaryConstructor?.parameters?.getOrNull(i)?.defaultValue?.expression) as? IrConst }
            if (i < 0 || values.any { it == null }) no(at, "${e.name}.$n is computed on the server: the browser part knows an enum's constants only")
            return "({ " + all.indices.joinToString(", ") { js(all[it].name.asString()) + ": " + constant(values[it]!!) } + " })[$on]"
        }
        if (c != null && c.isData && Types.ownProperty(p)) { script.read(c, n); return "$on.$n" }
        val g = p.getter
        if (g != null && p.fileOrNull != null) env.whole.function(g, at, env)?.let { (name, front) -> return "$name($front$on)" }
        no(at, "`$n` is computed on the server. Mark it @Shared if the browser may compute it too (then everybody can read its code)")
    }

    private fun invoke(e: IrCall, fn: IrExpression, env: Env): String {
        val args = e.arguments.drop(1).map { it?.let { x -> ex(x, env) } ?: "undefined" }
        val v = strip(fn)
        if (v is IrGetValue && env.names[v.symbol] == null) {
            // A handler that the component got as a parameter
            if (!env.handler) no(e, "${v.symbol.owner.name.asString()}() is called while the page is drawn: a handler's function is for handlers")
            val n = ex(v, env)
            if (args.size > 1) no(e, "A function that a component gets has one parameter at most: give it a data class or a Pair")
            env.frame.waits = env.frame.waits || env.frame.mayWait
            return (if (env.frame.mayWait) "(await " else "(") + "$n?.(s, p" + args.joinToString("") { ", $it" } + "))"
        }
        return "${ex(fn, env)}(${args.joinToString(", ")})"
    }

    /** A server function, called as if it were here. */
    private fun remote(e: IrCall, f: IrSimpleFunction, env: Env): String {
        val n = plain(f)
        if (!env.handler) no(e, "$n() asks the server, and markup that follows state is drawn in the browser: call it in a handler and keep the answer in state")
        if (!env.frame.mayWait) no(e, "$n() asks the server, which can't be waited for in here: call it straight in the handler, or in a for loop")
        env.frame.waits = true
        script.modules.add("server")
        script.calls.add(n)
        val args = f.parameters.indices.map { i -> e.arguments[i]?.let { script.whole(it.type); ex(it, env) } ?: "null" }.toMutableList()
        while (args.isNotEmpty() && args.last() == "null" && e.arguments[args.size - 1] == null) args.removeLast()
        return "(await __lyn.callServer(${js(n)}, [${args.joinToString(", ")}]))"
    }

    private fun construct(e: IrConstructorCall, env: Env): String {
        val c = Types.constructed(e.symbol.owner)
        val n = c.fqNameWhenAvailable?.asString() ?: ""
        val a = e.arguments
        if (c.isData && (c.fileOrNull != null) && e.symbol.owner.isPrimary) {
            // Names of earlier parameters may be in the default of a later one
            val given = e.symbol.owner.parameters.mapIndexed { i, p ->
                val v = a[i] ?: p.defaultValue?.expression ?: no(e, "${c.name} needs ${p.name}")
                p.name.asString() to ex(v, if (a[i] == null) Env(env.frame, HashMap(env.names), null, env.handler, env.guards, env.whole) else env)
            }
            return "({ " + given.joinToString(", ") { "${it.first}: ${it.second}" } + " })"
        }
        return when {
            n == "kotlin.Pair" -> "({ first: ${ex(a[0]!!, env)}, second: ${ex(a[1]!!, env)} })"
            n == "kotlin.Triple" -> "({ first: ${ex(a[0]!!, env)}, second: ${ex(a[1]!!, env)}, third: ${ex(a[2]!!, env)} })"
            n == "java.util.ArrayList" || n == "java.util.LinkedHashSet" || n == "java.util.LinkedHashMap" || n == "java.util.HashMap" || n == "java.util.HashSet" -> if (a.isEmpty() || Types.kind(a[0]!!.type) == 'I') "[]" else if (Types.kind(a[0]!!.type) == 'M') "${ex(a[0]!!, env)}.map((x) => x.slice())" else "${ex(a[0]!!, env)}.slice()"
            n.endsWith("Exception") || n.endsWith("Error") -> "__kt.error(${js(c.name.asString())}, ${a.firstOrNull()?.takeIf { Types.kind(it.type) == 'S' }?.let { ex(it, env) } ?: "null"})"
            else -> no(e, "${c.name} is a class of the server: the browser part knows data classes")
        }
    }

    private fun vararg(e: IrVararg, env: Env): String = "[" + e.elements.joinToString(", ") { if (it is IrSpreadElement) "..." + ex(it.expression, env) else ex(it as IrExpression, env) } + "]"

    // -----------------------------------------------------------------------------------------
    // Markup

    private class Tag(val name: String) { val attrs = ArrayList<String>(); val kids = ArrayList<String>() }

    /** Markup as calls of __pe.h(). */
    fun kids(fn: IrFunction, env: Env, one: Boolean): String {
        script.modules.add("blocks")
        env.names[fn.parameters.last().symbol] = "__h"
        val list = write((fn.body as IrBlockBody).statements, env)
        return if (one && list.size == 1) list[0] else "[" + list.joinToString(", ") + "]"
    }

    private fun write(statements: List<IrStatement>, env: Env): List<String> {
        val stack = ArrayList<Tag>()
        val top = Tag("")
        stack.add(top)
        for (s in statements) {
            here(s)
            val x = strip(s as? IrExpression)
            if (x is IrWhen) { // permission="..."
                val c = x.branches[0].condition
                val v = env.captures?.take(c, env.guards, null) ?: no(x, "permission=\"...\" is known on the server only: give the component a parameter for it")
                val inner = write((strip(x.branches[0].result) as? IrContainerExpression ?: x.branches[0].result as IrContainerExpression).statements, env.with(guards = env.guards + env.whole.guard(c, true, env)))
                stack.last().kids.add("($v ? [${inner.joinToString(", ")}] : null)")
                continue
            }
            if (x is IrGetObjectValue || x is IrReturn && x.value is IrGetObjectValue) continue
            val c = (if (x is IrReturn) strip(x.value) else x) as? IrCall ?: no(s, "This can't be in markup")
            val a = c.arguments
            val name = fq(c.symbol.owner)
            if (!name.startsWith(H)) no(c, "This can't be in markup")
            when (name.removePrefix(H)) {
                "tag" -> stack.add(Tag((a[1] as IrConst).value as String))
                "attr" -> stack.last().attrs.add("${js((a[1] as IrConst).value as String)}: ${noting(env) { attribute((a[1] as IrConst).value as String, a[2]!!, env) }}")
                "key" -> stack.last().attrs.add("\"key\": ${ex(a[1]!!, env)}")
                "html" -> stack.last().attrs.add("\"html\": ${html(a[1]!!, env)}")
                "on", "does" -> { val ev = (a[1] as IrConst).value as String; stack.last().attrs.add("\"on${ev.replaceFirstChar { it.uppercaseChar() }}\": ${handler(ev, a[2]!!, env)}") }
                "open" -> {}
                "end" -> {
                    val t = stack.removeLast()
                    stack.last().kids.add("__pe.h(${js(t.name)}, ${if (t.attrs.isEmpty()) "null" else "{ " + t.attrs.joinToString(", ") + " }"}${t.kids.joinToString("") { ", $it" }})")
                }
                "txt", "source" -> stack.last().kids.add(js((a[1] as IrConst).value as String))
                "put" -> stack.last().kids.add(noting(env) { shown(a[1]!!, env) })
                "comp" -> {
                    val render = (strip(a[3]) as IrFunctionExpression).function
                    val body = (render.body as IrBlockBody).statements.last().let { if (it is IrReturn) it.value else it as IrExpression }
                    stack.last().kids.add(env.whole.component(strip(body) as? IrCall ?: no(c, "This component can't be drawn in the browser"), a[2]?.takeIf { it !is IrConst || it.value != null }, env, this))
                }
                else -> no(c, "This can't be in markup")
            }
        }
        return top.kids
    }

    private fun noting(env: Env, write: () -> String): String = try { write() } catch (x: Unsupported) { if (env.whole.note(x)) "null" else throw x }

    /** What {x} shows. */
    fun shown(e: IrExpression, env: Env): String {
        val k = Types.kind(e.type)
        return when (k) {
            'S', 'C', 'I', 'J', 'B', 'H', 'V', 'U' -> ex(e, env)
            'D' -> "__kt.show(${ex(e, env)})"
            'O' -> text(e, env).let { if (Types.nullable(e.type)) ex(e, env) else it }
            'N' -> ex(e, env)
            'L' -> {
                val i = Types.item(e.type)
                val ik = i?.let(Types::kind) ?: 'H'
                when (ik) {
                    'S', 'C', 'I', 'J', 'B', 'H', 'V', 'N' -> ex(e, env)
                    'D' -> "${ex(e, env)}.map(__kt.show)"
                    'L' -> ex(e, env)
                    else -> "${ex(e, env)}.map((x) => ${string("x", i!!, e, env)})"
                }
            }
            else -> if (strip(e) is IrConst) ex(e, env) else if (k == '?' && strip(e).let { it is IrWhen || it is IrBlock }) mixed(e, env) else string(ex(e, env), e.type, e, env)
        }
    }

    /** {if (x) "text" else <b/>}: Kotlin only knows that it is something, but each part says what it is. */
    private fun mixed(e: IrExpression, env: Env): String {
        (strip(e) as? IrBlock)?.let { return block(it, env, ::shown) }
        val w = strip(e) as? IrWhen ?: no(e, "What this shows isn't known: write it as text (\"\$x\") or as markup")
        val sb = StringBuilder("(")
        var g = env
        var open = false
        for (b in w.branches) {
            if (always(b.condition)) { sb.append(shown(b.result, g)); open = true; break }
            sb.append(ex(b.condition, g)).append(" ? ").append(shown(b.result, g.with(guards = g.guards + g.whole.guard(b.condition, true, g)))).append(" : ")
            g = g.with(guards = g.guards + g.whole.guard(b.condition, false, g))
        }
        return sb.append(if (open) ")" else "null)").toString()
    }

    fun attribute(name: String, e: IrExpression, env: Env): String {
        val k = Types.kind(e.type)
        return when {
            k in "SCIJBOV" -> ex(e, env)
            k == 'D' -> "__kt.show(${ex(e, env)})"
            k == 'M' && (name == "class" || name == "style") -> "__kt.object(${ex(e, env)})"
            k == 'L' && name == "class" || strip(e) is IrConst -> ex(e, env)
            Types.nullable(e.type) -> "((x) => x == null ? null : ${string("x", e.type, e, env)})(${ex(e, env)})"
            else -> string(ex(e, env), e.type, e, env)
        }
    }

    fun html(e: IrExpression, env: Env): String {
        val c = strip(e) as? IrCall
        if (c != null && fq(c.symbol.owner) == "dev.lyn.kotlin.rawHtml") return ex(c.arguments[0]!!, env)
        if (Types.kind(e.type) != 'H') no(e, "html={...} takes rawHtml(...): text that somebody wrote is never HTML by itself")
        return "__kt.html(${ex(e, env).let { if (it.startsWith("__kt.node(") && it.endsWith(")")) it.substring(10, it.length - 1) else it }})"
    }

    // -----------------------------------------------------------------------------------------
    // Handlers

    /** A handler of an element: (s, p, e) => ... */
    fun handler(event: String, e: IrExpression, env: Env): String {
        val x = strip(e)!!
        val f = Frame((x as? IrFunctionExpression)?.function?.symbol, true)
        val h = env.with(frame = f, handler = true)
        val get = if (event == "mount") "e = __kt.mounted(e); " else ""
        if (x is IrFunctionExpression) {
            x.function.parameters.lastOrNull()?.let { h.names[it.symbol] = "e" }
            var body = function(x.function, h, f)
            if (!body.startsWith("{")) body = "{ $body; }"
            return (if (f.waits) "async " else "") + "(s, p, e) => {" + (if (get != "") " $get" else "") + body.substring(1)
        }
        // A function that has a name, or that the component was given
        val takes = ((e.type as? IrSimpleType)?.arguments?.size ?: 1) > 1
        val v = if (x is IrGetValue && h.names[x.symbol] == null) "${ex(x, h)}?.(s, p${if (takes) ", e" else ""})" else "(${ex(e, h)})?.(${if (takes) "e" else ""})"
        return "(s, p, e) => ${if (get != "") "{ $get return $v; }" else v}"
    }
}

fun IrElement.acceptVoidAll(visit: (IrElement) -> Unit) {
    accept(object : org.jetbrains.kotlin.ir.visitors.IrVisitorVoid() {
        override fun visitElement(element: IrElement) { visit(element); element.acceptChildren(this, null) }
    }, null)
}
