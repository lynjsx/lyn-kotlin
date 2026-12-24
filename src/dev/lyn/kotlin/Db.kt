package dev.lyn.kotlin

import dev.lyn.db.LynDb

/** One row of a table: its columns by name. */
typealias Row = Map<String, Any?>

/** A column as text; "" when it is null or not there. */
fun Row.text(column: String): String = this[column]?.toString() ?: ""
fun Row.textOrNull(column: String): String? = this[column]?.toString()
fun Row.int(column: String): Int = intOrNull(column) ?: 0
fun Row.intOrNull(column: String): Int? = when (val v = this[column]) { is Number -> v.toInt(); is Boolean -> if (v) 1 else 0; is String -> v.trim().toIntOrNull(); else -> null }
fun Row.long(column: String): Long = when (val v = this[column]) { is Number -> v.toLong(); is String -> v.trim().toLongOrNull() ?: 0; else -> 0 }
fun Row.double(column: String): Double = when (val v = this[column]) { is Number -> v.toDouble(); is String -> v.trim().toDoubleOrNull() ?: 0.0; else -> 0.0 }
fun Row.bool(column: String): Boolean = when (val v = this[column]) { is Boolean -> v; is Number -> v.toInt() != 0; is String -> v == "1" || v.equals("true", true) || v == "t"; else -> false }

/**
 * The app's database: lyn.json's "database", or the one that app/AppSetup.kt connects. Values go in the places of the
 * question marks and are never part of the SQL.
 */
object Db {
    fun query(sql: String, vararg values: Any?): List<Row> = LynDb.connection().query(sql, values.toList())
    fun first(sql: String, vararg values: Any?): Row? = LynDb.connection().queryOne(sql, values.toList())
    fun run(sql: String, vararg values: Any?) { LynDb.connection().execute(sql, values.toList()) }

    /** Adds a row and gives its id: `Db.insert("notes", "title" to "Tea")`. */
    fun insert(table: String, vararg values: Pair<String, Any?>): Int = LynDb.table(table).insert(linkedMapOf(*values))?.toInt() ?: 0

    /** Changes the row with this id; how many there were. */
    fun update(table: String, id: Any?, vararg values: Pair<String, Any?>): Int = LynDb.table(table).where("id", id).updateCount(linkedMapOf(*values))
    fun delete(table: String, id: Any?): Int = LynDb.table(table).where("id", id).deleteCount()

    /** The query builder: `Db.table("notes").where("done", 0).orderBy("id", "desc").limit(20).get()`. */
    fun table(name: String): LynDb.Query = LynDb.table(name)
    fun hasTable(name: String): Boolean = LynDb.hasTable(name)

    /** All of it or nothing: an exception takes back what the block has written. */
    fun <T> transaction(work: () -> T): T = LynDb.connection().transaction(java.util.function.Supplier { work() })
}

/** A class in database/migrations: `lynk migrate` runs the ones that haven't run, by name. */
typealias Migration = LynDb.Migration
typealias Connection = LynDb.Conn

fun Connection.createTable(name: String, columns: LynDb.Schema.Table.() -> Unit) = LynDb.Schema.create(this, name) { it.columns() }
fun Connection.changeTable(name: String, columns: LynDb.Schema.Table.() -> Unit) = LynDb.Schema.table(this, name) { it.columns() }
fun Connection.dropTable(name: String) = LynDb.Schema.drop(this, name)
