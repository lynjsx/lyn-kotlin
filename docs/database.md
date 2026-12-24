# Database

`"database": "database/app.sqlite"` in `lyn.json` is all that SQLite needs, besides the `sqlite3` command. The file is
made with the first query.

```kotlin
// database/migrations/M20260101000000_create_accounts.kt
package database.migrations

import dev.lyn.kotlin.*

class M20260101000000_create_accounts : Migration {
    override fun up(db: Connection) {
        db.createTable("accounts") {
            id()
            string("name")
            integer("cents")
            timestamps()
        }
    }

    override fun down(db: Connection) { db.dropTable("accounts") }
}
```

`lynk make:migration create_accounts` writes such a file, and `lynk migrate` runs the ones that haven't run.
`lynk migrate:rollback` undoes the last ones, `lynk migrate:status` lists them.

```kotlin
// ui/pages/index.lynk
data class Account(val id: Int, val name: String, val cents: Int)

fun accounts(): List<Account> =
    Db.query("SELECT id, name, cents FROM accounts ORDER BY id").map { Account(it.int("id"), it.text("name"), it.int("cents")) }

@Rpc
@Public
fun open(name: String, cents: Int): List<Account> {
    Db.insert("accounts", "name" to name, "cents" to cents)
    return accounts()
}

@Rpc
@Public
fun send(from: Int, to: Int, cents: Int): List<Account> {
    if (cents <= 0) fail(422, "An amount is more than nothing.")
    Db.transaction {
        // The condition is in the statement: two requests at the same time can't both take the last money
        Db.run("UPDATE accounts SET cents = cents - ? WHERE id = ? AND cents >= ?", cents, from, cents)
        if (Db.first("SELECT changes() AS n")!!.int("n") == 0) fail(422, "There isn't enough on the account.")
        if (Db.first("SELECT id FROM accounts WHERE id = ?", to) == null) fail(404, "There is no such account.")
        Db.run("UPDATE accounts SET cents = cents + ? WHERE id = ?", cents, to)
    }
    return accounts()
}

@Page("/")
fun Accounts(): LynNode {
    var list by state(accounts())
    return (
        <main>
            <button onClick={{ list = open("Ada", 5000) }}>Open</button>
            <ul>{list.map { <li key={it.id}>{it.name}: {it.cents}</li> }}</ul>
        </main>
    )
}
```

| | |
| --- | --- |
| `Db.query(sql, values...)` | The rows |
| `Db.first(sql, values...)` | The first row, or null |
| `Db.run(sql, values...)` | Runs a statement |
| `Db.insert(table, "column" to value, ...)` | The new row's id |
| `Db.update(table, id, "column" to value, ...)`, `Db.delete(table, id)` | How many rows were changed |
| `Db.transaction { ... }` | All of it, or with an exception nothing |
| `Db.table("accounts").where("cents", ">", 100).orderBy("name", "ASC").get()` | A query in steps |

A row is a `Map<String, Any?>` with `text("name")`, `textOrNull()`, `int()`, `intOrNull()`, `long()`, `double()` and
`bool()`.

**Values go behind the statement, never into its text.** `Db.query("... WHERE name = ?", name)` is safe;
`"... WHERE name = '$name'"` lets a visitor write SQL.

PostgreSQL, MySQL and others need their JDBC driver on the class path and
`LynDb.connectJdbc(connection, "default")` in `app/AppSetup.kt`. That part comes from Lyn Java and has not been tried with
Lyn Kotlin.
