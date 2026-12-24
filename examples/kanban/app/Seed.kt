package app

import dev.lyn.kotlin.Auth
import dev.lyn.kotlin.Db
import java.time.LocalDate

fun createTables() {
    Db.run("""CREATE TABLE IF NOT EXISTS users (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, email TEXT NOT NULL UNIQUE,
        password TEXT NOT NULL, role TEXT NOT NULL, title TEXT NOT NULL, color TEXT NOT NULL, capacity INTEGER NOT NULL)""")
    Db.run("""CREATE TABLE IF NOT EXISTS projects (id INTEGER PRIMARY KEY AUTOINCREMENT, code TEXT NOT NULL UNIQUE, name TEXT NOT NULL, about TEXT NOT NULL,
        color TEXT NOT NULL, next_number INTEGER NOT NULL)""")
    Db.run("""CREATE TABLE IF NOT EXISTS columns (id INTEGER PRIMARY KEY AUTOINCREMENT, project_id INTEGER NOT NULL, name TEXT NOT NULL, color TEXT NOT NULL,
        most INTEGER NOT NULL, position INTEGER NOT NULL, done INTEGER NOT NULL)""")
    Db.run("""CREATE TABLE IF NOT EXISTS sprints (id INTEGER PRIMARY KEY AUTOINCREMENT, project_id INTEGER NOT NULL, name TEXT NOT NULL, goal TEXT NOT NULL,
        starts TEXT NOT NULL, ends TEXT NOT NULL, status TEXT NOT NULL)""")
    Db.run("""CREATE TABLE IF NOT EXISTS tasks (id INTEGER PRIMARY KEY AUTOINCREMENT, project_id INTEGER NOT NULL, column_id INTEGER NOT NULL, sprint_id INTEGER,
        code TEXT NOT NULL UNIQUE, title TEXT NOT NULL, about TEXT NOT NULL DEFAULT '', priority TEXT NOT NULL, kind TEXT NOT NULL, points INTEGER NOT NULL,
        owner_id INTEGER, due TEXT, position INTEGER NOT NULL)""")
    Db.run("""CREATE TABLE IF NOT EXISTS comments (id INTEGER PRIMARY KEY AUTOINCREMENT, task_id INTEGER NOT NULL, user_id INTEGER NOT NULL, body TEXT NOT NULL,
        created_at TEXT NOT NULL DEFAULT (datetime('now')))""")
    Db.run("""CREATE TABLE IF NOT EXISTS activity (id INTEGER PRIMARY KEY AUTOINCREMENT, who TEXT NOT NULL, what TEXT NOT NULL,
        created_at TEXT NOT NULL DEFAULT (datetime('now')))""")
    Db.run("CREATE TABLE IF NOT EXISTS snapshots (sprint_id INTEGER NOT NULL, day TEXT NOT NULL, remaining INTEGER NOT NULL, total INTEGER NOT NULL, PRIMARY KEY (sprint_id, day))")
    Db.run("""CREATE TABLE IF NOT EXISTS exports (id INTEGER PRIMARY KEY AUTOINCREMENT, project TEXT NOT NULL, content TEXT NOT NULL,
        created_at TEXT NOT NULL DEFAULT (datetime('now')))""")
}

private class Seeding(val project: Int, val code: String, val columns: List<Int>, var number: Int) {
    val counts = IntArray(columns.size)
    fun task(column: Int, sprint: Int?, title: String, priority: String, kind: String, points: Int, owner: Int?, due: Int, about: String = ""): Int =
        Db.insert("tasks", "project_id" to project, "column_id" to columns[column], "sprint_id" to sprint, "code" to "$code-${number++}", "title" to title, "about" to about,
            "priority" to priority, "kind" to kind, "points" to points, "owner_id" to owner, "due" to day(due), "position" to counts[column]++)
}

private fun day(offset: Int) = LocalDate.now().plusDays(offset.toLong()).toString()

fun seed() {
    // Without a password of its own (see Demo) an account gets one that nobody knows
    val password = Auth.hashPassword(Demo.password.ifEmpty { java.util.UUID.randomUUID().toString() + java.util.UUID.randomUUID() })
    fun user(name: String, role: String, title: String, color: String, capacity: Int) =
        Db.insert("users", "name" to name, "email" to name.substringBefore(' ').lowercase() + "@sprintflow.io", "password" to password, "role" to role,
            "title" to title, "color" to color, "capacity" to capacity)
    user("Maya Chen", "admin", "Product lead", "#4f46e5", 16)
    val jordan = user("Jordan Reyes", "lead", "Backend lead", "#0891b2", 20)
    val aisha = user("Aisha Khan", "lead", "Design lead", "#db2777", 18)
    val lucas = user("Lucas Meyer", "member", "Frontend engineer", "#059669", 20)
    val nadia = user("Nadia Petrova", "member", "Platform engineer", "#d97706", 20)
    val rafael = user("Rafael Costa", "member", "Quality engineer", "#7c3aed", 16)

    fun project(code: String, name: String, about: String, color: String, first: Int): Seeding {
        val id = Db.insert("projects", "code" to code, "name" to name, "about" to about, "color" to color, "next_number" to 0)
        val columns = listOf("Backlog" to 0, "Ready" to 5, "In Progress" to 3, "In Review" to 3, "Done" to 0).mapIndexed { i, (title, most) ->
            Db.insert("columns", "project_id" to id, "name" to title, "color" to listOf("#94a3b8", "#6366f1", "#f59e0b", "#0ea5e9", "#10b981")[i],
                "most" to most, "position" to i, "done" to if (i == 4) 1 else 0)
        }
        return Seeding(id, code, columns, first)
    }
    fun sprint(p: Seeding, name: String, goal: String, from: Int, status: String) =
        Db.insert("sprints", "project_id" to p.project, "name" to name, "goal" to goal, "starts" to day(from), "ends" to day(from + 13), "status" to status)

    val sfl = project("SFL", "SprintFlow web", "The board that the team works on every day", "#6366f1", 101)
    val old = sprint(sfl, "Sprint 11", "Comments and checklists", -20, "finished")
    val now = sprint(sfl, "Sprint 12", "Moving cards feels instant", -6, "active")
    val next = sprint(sfl, "Sprint 13", "Single sign-on", 8, "planned")
    sfl.task(0, null, "Colours of its own for a column", "medium", "feature", 5, null, 18, "Let a project choose the colour of a column and when its limit warns.")
    sfl.task(0, next, "Sign in with the company's account", "high", "feature", 8, null, 14, "Groups of the company's directory become roles here.")
    sfl.task(0, null, "A list of the keyboard shortcuts", "low", "chore", 2, null, 12, "Shown when somebody presses the question mark.")
    val upload = sfl.task(1, now, "Progress of an upload in the drawer", "high", "feature", 5, lucas, 3, "People think that nothing happens with a large file.")
    sfl.task(1, now, "A second click on a filter adds to the history", "urgent", "bug", 3, rafael, 1, "Going back takes two presses then.")
    sfl.task(1, now, "Mail about tasks that are due", "medium", "chore", 3, null, 4, "Every morning, to the leads.")
    val drag = sfl.task(2, now, "Cards can be dropped between two others", "urgent", "feature", 8, lucas, 1, "With a line that shows where the card will be.")
    sfl.task(2, now, "Two people move cards at the same time", "high", "bug", 5, jordan, 2, "The later one gets an error from the database.")
    sfl.task(2, now, "Contrast of the dark theme", "medium", "chore", 3, aisha, 3, "Every badge has to reach 4.5 to 1.")
    sfl.task(3, now, "Share tasks out by free capacity", "high", "feature", 5, jordan, 1, "A job that gives tasks without an owner to who has the most room.")
    sfl.task(3, now, "Export tasks in the background", "medium", "feature", 3, nadia, 3, "A large project takes longer than a request should.")
    sfl.task(4, now, "The title of the tab follows the filter", "medium", "feature", 3, aisha, -1)
    sfl.task(4, now, "Try the board as one file on the server", "high", "spike", 5, jordan, -2, "Java is all that the machine needs.")
    sfl.task(4, old, "Comments on a task", "medium", "feature", 5, lucas, -9)
    sfl.task(4, old, "Tests of what people do on the board", "high", "chore", 5, rafael, -8)

    val api = project("API", "Public API", "What partners build on", "#0891b2", 201)
    val apiNow = sprint(api, "API sprint 4", "Keys that change without a pause", -4, "active")
    api.task(0, null, "Say how many requests are left", "medium", "feature", 3, null, 8, "In the headers of every answer.")
    api.task(1, apiNow, "Ten thousand messages a second", "high", "spike", 5, nadia, 5, "For an hour, without losing one.")
    api.task(2, apiNow, "Two keys are valid while they change", "urgent", "feature", 5, jordan, 1, "The old one for a day longer.")
    api.task(3, apiNow, "Check the size of a direct upload", "high", "feature", 5, nadia, 2)
    api.task(4, apiNow, "A stream of events goes on after a break", "medium", "feature", 3, jordan, -1)

    val mob = project("MOB", "Mobile", "The board on a phone", "#db2777", 301)
    val mobNow = sprint(mob, "Mobile sprint 2", "One thumb is enough", -3, "active")
    mob.task(1, mobNow, "Move a card with one tap", "high", "feature", 3, aisha, 2)
    mob.task(2, mobNow, "The numbers fit a small screen", "medium", "feature", 3, aisha, 2)
    mob.task(3, mobNow, "The app's colour follows the theme", "low", "chore", 2, lucas, 5)
    mob.task(4, mobNow, "Say when there is no connection", "medium", "bug", 2, rafael, -1)

    for (p in listOf(sfl, api, mob)) Db.update("projects", p.project, "next_number" to p.number)
    Db.insert("comments", "task_id" to drag, "user_id" to aisha, "body" to "The line should be two pixels, one is lost on a bright screen.")
    Db.insert("comments", "task_id" to drag, "user_id" to lucas, "body" to "Done, and it moves with the card's column now.")
    Db.insert("comments", "task_id" to upload, "user_id" to rafael, "body" to "I test it with a file of 200 MB.")
    for ((who, what) in listOf("Jordan Reyes" to "started Sprint 12", "Lucas Meyer" to "moved SFL-107 to In Progress", "Aisha Khan" to "finished SFL-112"))
        Db.insert("activity", "who" to who, "what" to what)
    listOf(43, 43, 38, 35, 31).forEachIndexed { i, left -> Db.insert("snapshots", "sprint_id" to now, "day" to day(i - 5), "remaining" to left, "total" to 43) }
}
