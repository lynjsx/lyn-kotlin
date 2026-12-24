@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package dev.lyn.kotlin.compiler

import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrConstructor
import org.jetbrains.kotlin.ir.declarations.IrEnumEntry
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*

/** What the browser part has to know about a type. */
object Types {
    fun name(t: IrType): String = t.classFqName?.asString() ?: (t.classifierOrNull?.owner as? org.jetbrains.kotlin.ir.declarations.IrTypeParameter)?.superTypes?.firstOrNull()?.let { name(it) } ?: "?"
    fun cls(t: IrType): IrClass? = t.classOrNull?.owner
    fun nullable(t: IrType): Boolean = (t is IrSimpleType && (t.nullability == SimpleTypeNullability.MARKED_NULLABLE || (t.classifier.owner as? org.jetbrains.kotlin.ir.declarations.IrTypeParameter)?.superTypes?.any { nullable(it) } == true))
    fun arg(t: IrType, i: Int): IrType? = (t as? IrSimpleType)?.arguments?.getOrNull(i)?.typeOrNull

    private val INTS = setOf("kotlin.Int", "kotlin.Short", "kotlin.Byte")
    private val LISTS = setOf("kotlin.Array", "kotlin.IntArray", "kotlin.DoubleArray", "kotlin.LongArray", "kotlin.CharArray", "kotlin.BooleanArray", "kotlin.sequences.Sequence", "kotlin.collections.Iterable", "kotlin.collections.Iterator", "kotlin.collections.IntIterator", "kotlin.collections.CharIterator")
    private val TEXTS = setOf("java.time.LocalDate", "java.time.LocalDateTime", "java.time.LocalTime", "java.time.Instant", "java.time.ZonedDateTime", "java.time.OffsetDateTime", "java.time.Duration", "java.util.UUID", "java.math.BigDecimal", "java.math.BigInteger")

    /** The letter of {@link Table} for a type: what the browser has for its values. ? for none. */
    /** An expression of this type never has a value: it throws or leaves. `null` has the type Nothing?, and is a value. */
    fun never(t: IrType): Boolean = kind(t) == 'N' && !nullable(t)

    fun kind(t: IrType): Char {
        val n = name(t)
        return when {
            n == "kotlin.String" || n == "kotlin.CharSequence" -> 'S'
            n == "kotlin.Char" -> 'C'
            n in INTS -> 'I'
            n == "kotlin.Long" -> 'J'
            n == "kotlin.Double" -> 'D'
            n == "kotlin.Boolean" -> 'B'
            n == "kotlin.Unit" -> 'U'
            n == "kotlin.Nothing" -> 'N'
            n == "kotlin.Pair" -> 'P'
            n == "kotlin.Triple" -> 'T'
            n == "kotlin.collections.IndexedValue" -> 'W'
            n == "dev.lyn.runtime.LynNode" -> 'H'
            n in LISTS -> 'L'
            n in TEXTS -> 'V'
            n.startsWith("kotlin.Function") || n.startsWith("kotlin.reflect.K") -> 'F'
            else -> {
                val c = cls(t) ?: return '?'
                when {
                    c.kind == ClassKind.ENUM_CLASS || c.kind == ClassKind.ENUM_ENTRY -> 'O'
                    sub(c, "kotlin.collections.Map.Entry") || sub(c, "kotlin.collections.MutableMap.MutableEntry") -> 'E'
                    sub(c, "kotlin.collections.Map") -> 'M'
                    sub(c, "kotlin.collections.Iterable") -> 'L'
                    sub(c, "kotlin.Throwable") -> 'X'
                    c.isData -> 'A'
                    else -> '?'
                }
            }
        }
    }

    private fun sub(c: IrClass, name: String): Boolean = c.fqNameWhenAvailable?.asString() == name || c.superTypes.any { it.classOrNull?.owner?.let { s -> sub(s, name) } == true }

    /** What the items of a list, a range or an array are. */
    fun item(t: IrType): IrType? {
        arg(t, 0)?.let { if (kind(t) == 'L') return it }
        val c = cls(t) ?: return null
        return c.superTypes.firstNotNullOfOrNull { s -> if (kind(s) == 'L') item(s) else null }
    }

    fun isRange(t: IrType): Boolean = name(t).startsWith("kotlin.ranges.") || name(t) == "kotlin.IntArray"

    /** The properties of a data class that its constructor has, in order. */
    fun properties(c: IrClass): List<IrProperty> {
        val names = c.primaryConstructor?.parameters?.map { it.name.asString() } ?: return emptyList()
        val all = c.declarations.filterIsInstance<IrProperty>().associateBy { it.name.asString() }
        return names.mapNotNull { all[it] }
    }

    fun ownProperty(p: IrProperty): Boolean = p.parentClassOrNull?.let { c -> properties(c).any { it === p } } == true

    fun entries(c: IrClass): List<IrEnumEntry> = (if (c.kind == ClassKind.ENUM_ENTRY) c.parentAsClass else c).declarations.filterIsInstance<IrEnumEntry>()

    /** Whether a class has a toString() or equals() that somebody wrote. */
    fun own(c: IrClass, function: String): Boolean = c.functions.any { it.name.asString() == function && it.origin == org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin.DEFINED }

    fun constructed(c: IrConstructor): IrClass = c.parentAsClass

    /** Whether values of the type have something of a kind in them. */
    fun has(t: IrType, k: Char, depth: Int = 0): Boolean = kind(t) == k || (depth < 5 && ((t as? IrSimpleType)?.arguments ?: emptyList()).any { a -> a.typeOrNull?.let { has(it, k, depth + 1) } == true })

    /** Whether the page can have values of the type, so that the browser reads them. */
    fun carried(t: IrType, depth: Int = 0): Boolean {
        val k = kind(t)
        if (k == 'F' || k == 'X') return false
        if (k == '?') return name(t) == "kotlin.Any" || name(t) == "kotlin.Comparable"
        return depth > 4 || ((t as? IrSimpleType)?.arguments ?: emptyList()).all { a -> a.typeOrNull?.let { carried(it, depth + 1) } != false }
    }

    /** The name that the JVM has for a class: a.b.Outer$Inner. */
    fun jvm(c: IrClass): String { val p = c.parentClassOrNull; return if (p != null) jvm(p) + "$" + c.name.asString() else c.fqNameWhenAvailable?.asString() ?: c.name.asString() }

    /** As a reader writes it. */
    fun show(t: IrType): String {
        val n = name(t).substringAfterLast('.')
        val a = (t as? IrSimpleType)?.arguments?.mapNotNull { it.typeOrNull?.let(::show) } ?: emptyList()
        return n + (if (a.isEmpty()) "" else a.joinToString(", ", "<", ">")) + if (nullable(t)) "?" else ""
    }
}
