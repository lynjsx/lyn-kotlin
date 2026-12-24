package app

import dev.lyn.LynConfig
import dev.lyn.Permissions
import dev.lyn.http.LynApp
import dev.lyn.kotlin.*

/** Runs once, before the first request: sessions, tables, who may do what. */
fun configure(app: LynApp) {
    app.use(LynApp.sessionMiddleware(null))

    for (sql in listOf(
        "CREATE TABLE IF NOT EXISTS users (id INTEGER PRIMARY KEY, name TEXT NOT NULL, email TEXT NOT NULL UNIQUE, password TEXT NOT NULL, role TEXT NOT NULL)",
        // The book: a row is never changed. A balance is the sum of its rows. Amounts are cents
        """CREATE TABLE IF NOT EXISTS entries (id INTEGER PRIMARY KEY, member_id INTEGER NOT NULL, account TEXT NOT NULL, amount INTEGER NOT NULL, note TEXT NOT NULL,
            by_id INTEGER NOT NULL, day TEXT NOT NULL)""",
        "CREATE INDEX IF NOT EXISTS entries_by_member ON entries (member_id, account)",
        """CREATE TABLE IF NOT EXISTS loans (id INTEGER PRIMARY KEY, member_id INTEGER NOT NULL, amount INTEGER NOT NULL, months INTEGER NOT NULL, purpose TEXT NOT NULL,
            status TEXT NOT NULL DEFAULT 'waiting', decided_by INTEGER, day TEXT NOT NULL)""",
    )) Db.run(sql)
    if (Db.first("SELECT id FROM users LIMIT 1") == null) Db.transaction { seed() }

    for ((key, label) in mapOf("money.record" to "Record what is paid in and out", "loans.decide" to "Decide about loans", "admin.access" to "Open Lyn Admin")) Permissions.define(key, label, key.substringBefore('.'), "")
    Permissions.resolveUsing { user ->
        when ((user as? Map<*, *>)?.get("role")) { "treasurer" -> listOf("money.record", "admin.access"); "board" -> listOf("loans.decide"); else -> emptyList() }
    }
}

private fun seed() {
    // Without a password for the demo nobody can sign in to these: it is one that nobody knows then
    val password = Auth.hashPassword(Demo.password.ifEmpty { java.util.UUID.randomUUID().toString() + java.util.UUID.randomUUID() })
    for ((name, role) in listOf("Tessa Moor" to "treasurer", "Bram Okoye" to "board", "Lena Fuchs" to "member", "Omar Haddad" to "member"))
        Db.insert("users", "name" to name, "email" to "${name.substringBefore(' ').lowercase()}@harbor.example", "password" to password, "role" to role)
    for ((member, month, cents) in listOf(Triple(3, 1, 50_000), Triple(3, 2, 25_000), Triple(4, 1, 120_000), Triple(4, 3, -20_000), Triple(2, 1, 80_000)))
        Db.insert("entries", "member_id" to member, "account" to "savings", "amount" to cents, "note" to if (cents > 0) "Paid in" else "Paid out", "by_id" to 1, "day" to "2026-0$month-05")
    Db.insert("loans", "member_id" to 4, "amount" to 150_000, "months" to 12, "purpose" to "A new boiler", "day" to "2026-03-10")
}

/** Who may sign in how. The word that is in this file is only good while developing. */
object Demo {
    val developing = !LynConfig.isProductionEnv()
    private val given = Env.get("DEMO_PASSWORD", "")
    /** DEMO_LOGIN=on makes a public demo: the sign-in page shows the accounts, and a press takes one. */
    val open = developing || (Env.get("DEMO_LOGIN") == "on" && given != "")
    /** The password of the seeded accounts; without one nobody can sign in to them. */
    val password = if (developing) "demo1234" else given
}
