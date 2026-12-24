package app

import dev.lyn.http.LynApp
import dev.lyn.kotlin.Db

/** Runs once, before the first request. */
fun configure(app: LynApp) {
    Db.run("""CREATE TABLE IF NOT EXISTS items (
        id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'open',
        created_at TEXT NOT NULL DEFAULT (datetime('now')))""")
}
