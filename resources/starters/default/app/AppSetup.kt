package app

import dev.lyn.Permissions
import dev.lyn.http.LynApp
import dev.lyn.kotlin.Auth
import dev.lyn.kotlin.Db
import dev.lyn.kotlin.text

/** Runs once, before the first request: sessions, tables, abilities, jobs. */
fun configure(app: LynApp) {
    // Reads the cookie that Auth.signIn() sets; APP_KEY from .env signs it
    app.use(LynApp.sessionMiddleware(null))

    Db.run("""CREATE TABLE IF NOT EXISTS users (
        id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, email TEXT NOT NULL UNIQUE, password TEXT NOT NULL,
        role TEXT NOT NULL DEFAULT 'member', created_at TEXT NOT NULL DEFAULT (datetime('now')))""")
%TABLES%
    Permissions.define("admin.access", "Open Lyn Admin", "System", "")
    Auth.gate("admin") { it.text("role") == "admin" }
}
