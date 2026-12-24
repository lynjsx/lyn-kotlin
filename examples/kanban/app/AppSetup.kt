package app

import dev.lyn.LynConfig
import dev.lyn.Permissions
import dev.lyn.auth.LynAuth
import dev.lyn.http.LynApp
import dev.lyn.kotlin.Db
import dev.lyn.kotlin.text
import dev.lyn.queue.LynQueue
import dev.lyn.schedule.LynSchedule

private val everybody = listOf("tasks.create", "tasks.edit", "insights.view")
private val leads = everybody + listOf("tasks.delete", "sprints.manage", "insights.export")
private val admins = leads + listOf("users.manage", "admin.access")

/** Runs once, before the first request: sessions, tables, who may do what, jobs. */
fun configure(app: LynApp) {
    app.use(LynApp.sessionMiddleware(null))
    // While developing, whoever opens the board is Maya, until they choose somebody else
    if (Demo.developing) app.use { req, next ->
        if (LynAuth.user() == null) LynAuth.login(LynAuth.stripPassword(Db.first("SELECT * FROM users WHERE id = 1")))
        next.apply(req)
    }

    createTables()
    if (Db.first("SELECT id FROM users LIMIT 1") == null) Db.transaction { seed() }

    for ((key, label) in mapOf(
        "tasks.create" to "Add tasks", "tasks.edit" to "Move and edit tasks", "tasks.delete" to "Delete tasks",
        "sprints.manage" to "Start and finish sprints", "insights.view" to "See the numbers", "insights.export" to "Export tasks",
        "users.manage" to "Manage accounts", "admin.access" to "Open Lyn Admin",
    )) Permissions.define(key, label, key.substringBefore('.'), "")
    Permissions.resolveUsing { user ->
        when ((user as? Map<*, *>)?.get("role")) { "admin" -> admins; "lead" -> leads; "member" -> everybody; else -> emptyList() }
    }

    LynQueue.define("export-tasks") { payload, job ->
        val code = payload["project"].toString()
        job.progress(20, "Reading the tasks")
        val csv = tasksAsCsv(code)
        job.progress(90, "Writing the file")
        Db.insert("exports", "project" to code, "content" to csv)
        mapOf("tasks" to csv.trim().lines().size - 1)
    }
    LynSchedule.dailyAt("burndown", "23:55") { for (s in Db.query("SELECT id FROM sprints WHERE status = 'active'")) snapshot(s["id"]) }
    LynSchedule.weekly("tidy-exports", 0, "04:10") { Db.run("DELETE FROM exports WHERE created_at < datetime('now', '-7 days')") }
}

/** Who may sign in how. The word that is in this file is only good while developing. */
object Demo {
    val developing = !LynConfig.isProductionEnv()
    private val given = System.getenv("DEMO_PASSWORD").orEmpty()
    /** DEMO_LOGIN=on makes a public demo: the sign-in page shows the accounts, and a press takes one. */
    val open = developing || (System.getenv("DEMO_LOGIN") == "on" && given != "")
    /** The password of the seeded accounts; without one nobody can sign in to them. */
    val password = if (developing) "demo1234" else given
}

/** The tasks of a project as CSV. A cell that a spreadsheet would run as a formula gets an apostrophe. */
fun tasksAsCsv(project: String): String {
    fun cell(v: Any?): String {
        val s = v?.toString().orEmpty().let { if (it.isNotEmpty() && it[0] in "=+-@\t\r") "'$it" else it }
        return "\"" + s.replace("\"", "\"\"") + "\""
    }
    val rows = Db.query("""SELECT t.code, t.title, c.name AS status, t.priority, t.points, u.name AS owner, t.due
        FROM tasks t JOIN columns c ON c.id = t.column_id JOIN projects p ON p.id = t.project_id LEFT JOIN users u ON u.id = t.owner_id
        WHERE p.code = ? ORDER BY c.position, t.position""", project)
    val head = listOf("code", "title", "status", "priority", "points", "owner", "due")
    return (listOf(head.joinToString(",")) + rows.map { r -> head.joinToString(",") { cell(r[it]) } }).joinToString("\r\n", postfix = "\r\n")
}

/** How many points of a sprint are left today; one row a day. */
fun snapshot(sprint: Any?) {
    val sum = Db.first("""SELECT coalesce(sum(points), 0) AS total, coalesce(sum(CASE WHEN c.done = 0 THEN points END), 0) AS remaining
        FROM tasks t JOIN columns c ON c.id = t.column_id WHERE t.sprint_id = ?""", sprint)!!
    Db.run("""INSERT INTO snapshots (sprint_id, day, remaining, total) VALUES (?, date('now'), ?, ?)
        ON CONFLICT (sprint_id, day) DO UPDATE SET remaining = excluded.remaining, total = excluded.total""", sprint, sum["remaining"], sum["total"])
}
