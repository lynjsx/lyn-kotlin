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
        """CREATE TABLE IF NOT EXISTS threads (id INTEGER PRIMARY KEY, category TEXT NOT NULL, title TEXT NOT NULL, user_id INTEGER NOT NULL, created TEXT NOT NULL,
            active TEXT NOT NULL, locked INTEGER NOT NULL DEFAULT 0, solution_id INTEGER)""",
        "CREATE TABLE IF NOT EXISTS posts (id INTEGER PRIMARY KEY, thread_id INTEGER NOT NULL, user_id INTEGER NOT NULL, body TEXT NOT NULL, created TEXT NOT NULL, hidden INTEGER NOT NULL DEFAULT 0)",
        "CREATE INDEX IF NOT EXISTS posts_by_thread ON posts (thread_id)",
        "CREATE TABLE IF NOT EXISTS likes (post_id INTEGER NOT NULL, user_id INTEGER NOT NULL, PRIMARY KEY (post_id, user_id))",
    )) Db.run(sql)
    if (Db.first("SELECT id FROM users LIMIT 1") == null) Db.transaction { seed() }

    Permissions.define("posts.moderate", "Lock threads and hide posts", "posts", "")
    Permissions.define("admin.access", "Open Lyn Admin", "admin", "")
    Permissions.resolveUsing { user ->
        when ((user as? Map<*, *>)?.get("role")) { "admin" -> listOf("posts.moderate", "admin.access"); "moderator" -> listOf("posts.moderate"); else -> emptyList() }
    }
}

private fun seed() {
    // Without a password for the demo nobody can sign in to these: it is one that nobody knows then
    val password = Auth.hashPassword(Demo.password.ifEmpty { java.util.UUID.randomUUID().toString() + java.util.UUID.randomUUID() })
    for ((name, role) in listOf("Ada Brandt" to "admin", "Milo Reyes" to "moderator", "Nora Kim" to "member", "Sam Field" to "member"))
        Db.insert("users", "name" to name, "email" to "${name.substringBefore(' ').lowercase()}@commons.example", "password" to password, "role" to role)

    var minute = 0
    fun now() = "2026-01-05 09:%02d".format(minute++)
    fun thread(category: String, title: String, vararg posts: Pair<Int, String>): List<Int> {
        val at = now()
        val id = Db.insert("threads", "category" to category, "title" to title, "user_id" to posts[0].first, "created" to at, "active" to at)
        return listOf(id) + posts.map { (user, body) -> Db.insert("posts", "thread_id" to id, "user_id" to user, "body" to body, "created" to now()) }
    }
    val rules = thread("news", "Welcome, and how we talk here", 1 to "Be kind, stay on the subject, and say what you tried.\n\nQuestions go into Help.")
    Db.update("threads", rules[0], "locked" to 1)
    val filter = thread("help", "How do I keep a filter in the address?", 3 to "I want to send a colleague the list as I see it.",
        4 to "Read it with Page.query() and make the filters links.", 2 to "A form with method=\"get\" does it too.")
    Db.update("threads", filter[0], "solution_id" to filter[2])
    Db.insert("likes", "post_id" to filter[2], "user_id" to 3)
    thread("show", "A reading list for our book club", 4 to "Forty lines, one table. It shows who has which book.", 3 to "Nice! Does it send reminders?")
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
