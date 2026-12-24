package dev.lyn.kotlin

import dev.lyn.LynErrors.HttpError
import dev.lyn.compiler.Analyzer.Param
import dev.lyn.http.LynRequest
import dev.lyn.runtime.HostValues
import dev.lyn.runtime.HostValues.NOT_MINE
import dev.lyn.runtime.LynNode
import dev.lyn.runtime.Page
import dev.lyn.runtime.ServerRegistry
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.WildcardType
import java.util.concurrent.ConcurrentHashMap

/** Kotlin's values and calls for the server: data classes from JSON and back, default arguments, null. */
class KotlinValues : HostValues {
    override fun coerce(raw: Any?, type: Type, name: String): Any? = fromWire(raw, type, name)
    override fun toJson(value: Any): Any? = json(value)
    override fun toBrowser(value: Any?): Any? = wire(value, null)

    override fun call(method: Method, target: Any?, params: List<Param>, given: Map<String, Any?>, strict: Boolean): Any? {
        val types = method.genericParameterTypes
        val raw = method.parameterTypes
        val args = arrayOfNulls<Any?>(types.size)
        val masks = IntArray((types.size + 31) / 32)
        var defaults = false
        for (i in types.indices) {
            val p = params.getOrNull(i)
            val name = p?.name() ?: "arg$i"
            val nullable = p?.type()?.trim()?.endsWith("?") ?: true
            val value = if (given.containsKey(name)) given[name] else if (raw[i] == LynRequest::class.java) Page.request() else null
            if (value == null) {
                if (p?.defaultExpr() != null && !(nullable && given.containsKey(name))) { masks[i / 32] = masks[i / 32] or (1 shl (i % 32)); defaults = true; args[i] = zero(raw[i]); continue }
                if (nullable) continue
                if (strict) throw HttpError("'$name' is missing", 400)
                throw IllegalArgumentException("${method.name} needs `$name`" + if (raw[i] == LynNode::class.java) "" else ", and the address has no {$name} in it")
            }
            args[i] = if (!strict && boxed(raw[i]).isInstance(value) && value !is Collection<*> && value !is Map<*, *>) value else fromWire(value, types[i], name).let { if (it === NOT_MINE) ServerRegistry.coerce(value, raw[i], name) else it }
        }
        if (!defaults) return invoke(method, target, args)
        val other = method.declaringClass.declaredMethods.first { it.name == method.name + "\$default" && it.parameterCount == types.size + masks.size + 1 && it.parameterTypes.take(raw.size) == raw.toList() }
        return invoke(other, null, arrayOf(*args, *masks.toTypedArray(), null))
    }

    private fun invoke(m: Method, target: Any?, args: Array<Any?>): Any? {
        m.isAccessible = true
        return try { m.invoke(target, *args) } catch (e: IllegalAccessException) { throw InvocationTargetException(e) }
    }

    /** How a data class is made and read. */
    private class Shape(val type: Class<*>) {
        val constructor = type.declaredConstructors.filter { !it.isSynthetic }.maxByOrNull { it.parameterCount }!!.also { it.isAccessible = true }
        val names: List<String> = constructor.parameters.map { it.name }
        val types: Array<Type> = constructor.genericParameterTypes
        val getters: List<Method> = names.indices.map { type.getMethod("component${it + 1}").also { m -> m.isAccessible = true } }
        val must: Set<String>? = type.getAnnotation(Needs::class.java)?.names?.toSet()
        val withDefaults = type.declaredConstructors.firstOrNull { it.isSynthetic && it.parameterCount > names.size + 1 && it.parameterTypes.last().name == "kotlin.jvm.internal.DefaultConstructorMarker" }?.also { it.isAccessible = true }
    }

    companion object {
        private val SHAPES = object : ClassValue<Array<Shape?>>() {
            override fun computeValue(type: Class<*>): Array<Shape?> = arrayOf(if (isData(type)) runCatching { Shape(type) }.getOrNull() else null)
        }

        private fun isData(c: Class<*>) = c.isAnnotationPresent(Metadata::class.java) && c.methods.any { it.name == "component1" } && c.declaredMethods.any { it.name == "copy" || it.name.startsWith("copy$") || it.name.startsWith("copy-") }
        private fun shapeOf(c: Class<*>): Shape? = SHAPES.get(c)[0]

        private fun boxed(c: Class<*>): Class<*> = ServerRegistry.boxed(c)

        private fun zero(c: Class<*>): Any? = when (c) {
            java.lang.Boolean.TYPE -> false; Integer.TYPE -> 0; java.lang.Long.TYPE -> 0L; java.lang.Double.TYPE -> 0.0; java.lang.Float.TYPE -> 0f
            java.lang.Short.TYPE -> 0.toShort(); java.lang.Byte.TYPE -> 0.toByte(); Character.TYPE -> '\u0000'; else -> null
        }

        private fun raw(t: Type): Class<*> = when (t) {
            is Class<*> -> t
            is ParameterizedType -> t.rawType as Class<*>
            is WildcardType -> raw(t.upperBounds[0])
            else -> Any::class.java
        }
        private fun arg(t: Type, i: Int): Type = (t as? ParameterizedType)?.actualTypeArguments?.getOrNull(i)?.let { if (it is WildcardType) (it.lowerBounds.firstOrNull() ?: it.upperBounds[0]) else it } ?: Any::class.java

        /** A value from JSON as {@code type}; NOT_MINE for the types that the server knows itself. */
        fun fromWire(value: Any?, type: Type, name: String): Any? {
            if (value == null) return NOT_MINE
            val c = raw(type)
            if (c == Any::class.java) return value
            if (c == Pair::class.java) {
                val m = value as? Map<*, *> ?: throw bad(name, "a pair")
                return Pair(item(m["first"], arg(type, 0), "$name.first"), item(m["second"], arg(type, 1), "$name.second"))
            }
            if (c.isAssignableFrom(ArrayList::class.java) || c == List::class.java || c.isAssignableFrom(LinkedHashSet::class.java) || c == Set::class.java) {
                if (Map::class.java.isAssignableFrom(c)) return NOT_MINE
                val list = value as? Collection<*> ?: throw bad(name, "a list")
                val of = arg(type, 0)
                val items = list.mapIndexed { i, v -> item(v, of, "$name[$i]") }
                return if (List::class.java.isAssignableFrom(c) || c == Collection::class.java || c == Iterable::class.java) ArrayList(items) else LinkedHashSet(items)
            }
            if (Map::class.java.isAssignableFrom(c)) {
                val out = LinkedHashMap<Any?, Any?>()
                val pairs = when (value) {
                    is Map<*, *> -> value.entries.map { it.key to it.value }
                    is Collection<*> -> value.map { (it as? List<*>)?.takeIf { p -> p.size == 2 }?.let { p -> p[0] to p[1] } ?: throw bad(name, "a map") }
                    else -> throw bad(name, "a map")
                }
                for ((k, v) in pairs) out[item(k, arg(type, 0), "$name's key")] = item(v, arg(type, 1), "$name[$k]")
                return out
            }
            val shape = shapeOf(c) ?: return NOT_MINE
            if (c.isInstance(value)) return value
            val m = value as? Map<*, *> ?: throw bad(name, "a ${c.simpleName}")
            val args = arrayOfNulls<Any?>(shape.names.size)
            val masks = IntArray((args.size + 31) / 32)
            var defaults = false
            for ((i, n) in shape.names.withIndex()) {
                val at = shape.constructor.parameterTypes[i]
                if (m.containsKey(n) && m[n] != null) args[i] = item(m[n], shape.types[i], "$name.$n")
                else if (!m.containsKey(n) && shape.withDefaults != null && (shape.must == null || n !in shape.must)) { masks[i / 32] = masks[i / 32] or (1 shl (i % 32)); defaults = true; args[i] = zero(at) }
                else if (at.isPrimitive || shape.must != null && !m.containsKey(n)) throw HttpError("'$name.$n' is missing", 400)
            }
            return try {
                if (defaults) shape.withDefaults!!.newInstance(*args, *masks.toTypedArray(), null) else shape.constructor.newInstance(*args)
            } catch (e: InvocationTargetException) {
                val cause = e.targetException
                if (cause is NullPointerException) throw HttpError("'$name' isn't complete: ${shape.names.filterIndexed { i, _ -> args[i] == null }.joinToString()} missing", 400)
                if (cause is IllegalArgumentException) throw HttpError(cause.message ?: "'$name' isn't valid", 400)
                throw cause
            }
        }

        private fun item(value: Any?, type: Type, name: String): Any? {
            if (value == null) return null
            val own = fromWire(value, type, name)
            return if (own === NOT_MINE) ServerRegistry.coerce(value, raw(type), name) else own
        }

        private fun bad(name: String, what: String) = HttpError("Invalid value for '$name': expected $what", 400)

        /** What the JSON writer writes for a value of Kotlin's own. */
        fun json(value: Any): Any? = when {
            value is Pair<*, *> -> linkedMapOf("first" to value.first, "second" to value.second)
            value is Triple<*, *, *> -> linkedMapOf("first" to value.first, "second" to value.second, "third" to value.third)
            value is Unit -> null
            value is Enum<*> -> value.name
            value is Sequence<*> -> value.toList()
            value is Iterable<*> -> value.toList()
            else -> shapeOf(value.javaClass)?.let { s -> LinkedHashMap<String, Any?>().also { m -> s.names.forEachIndexed { i, n -> m[n] = s.getters[i].invoke(value) } } } ?: NOT_MINE
        }

        private const val SAFE = 9007199254740991L
        private val PARSED = ConcurrentHashMap<String, Map<String, Set<String>>>()

        /** "ui.Item:id,name;ui.User:*": the properties of each class that the browser part reads. */
        fun shape(text: String): Map<String, Set<String>> = PARSED.getOrPut(text) {
            text.split(';').filter { it.isNotEmpty() }.associate { it.substringBefore(':') to it.substringAfter(':').split(',').toSet() }
        }

        /**
         * A value as the browser part of a page has it: maps are lists of pairs (keys keep their type and order), whole
         * numbers that JavaScript would round are text, and an object has only the properties that are read there.
         */
        fun wire(v: Any?, shapes: Map<String, Set<String>>?): Any? = when (v) {
            null, is String, is Boolean, is Int, is Short, is Byte -> v
            is Long -> if (v in -SAFE..SAFE) v else v.toString()
            is Double -> if (v.isNaN() || v.isInfinite()) v.toString() else v // (JSON has no such numbers; the browser part reads the text as one)
            is Float -> wire(v.toDouble(), shapes)
            is Char -> v.toString()
            is LynNode -> linkedMapOf("\$h" to v.html())
            is Unit -> null
            is Enum<*> -> v.name
            is Map<*, *> -> v.entries.map { listOf(wire(it.key, shapes), wire(it.value, shapes)) }
            is Array<*> -> v.map { wire(it, shapes) }
            is IntArray -> v.toList()
            is Iterable<*> -> v.map { wire(it, shapes) }
            is Sequence<*> -> v.map { wire(it, shapes) }.toList()
            is Pair<*, *> -> linkedMapOf("first" to wire(v.first, shapes), "second" to wire(v.second, shapes))
            is Triple<*, *, *> -> linkedMapOf("first" to wire(v.first, shapes), "second" to wire(v.second, shapes), "third" to wire(v.third, shapes))
            is Function<*> -> null
            else -> {
                val s = shapeOf(v.javaClass)
                if (s == null) v.toString()
                else {
                    val read = shapes?.get(v.javaClass.name)
                    val m = LinkedHashMap<String, Any?>()
                    s.names.forEachIndexed { i, n -> if (shapes == null || (read != null && (n in read || "*" in read))) m[n] = wire(s.getters[i].invoke(v), shapes) }
                    m
                }
            }
        }
    }
}
