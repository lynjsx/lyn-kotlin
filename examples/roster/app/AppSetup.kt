package app

import dev.lyn.LynConfig
import dev.lyn.Permissions
import dev.lyn.auth.LynAuth
import dev.lyn.http.LynApp
import dev.lyn.kotlin.*
import dev.lyn.queue.LynQueue
import roster.fillOpenShifts

private val staff = listOf("shifts.claim", "requests.send")
private val leads = staff + listOf("shifts.manage", "requests.review", "pay.view")

/** Runs once, before the first request: sessions, tables, who may do what, the job that fills open shifts. */
fun configure(app: LynApp) {
    app.use(LynApp.sessionMiddleware(null))
    // While developing, whoever opens the roster is Priya, until they choose somebody else
    if (Demo.developing) app.use { req, next ->
        if (LynAuth.user() == null) LynAuth.login(LynAuth.stripPassword(Db.first("SELECT * FROM users WHERE id = 1")))
        next.apply(req)
    }

    createTables()
    if (Db.first("SELECT id FROM users LIMIT 1") == null) Db.transaction { seed() }

    for ((key, label) in mapOf(
        "shifts.claim" to "Take open shifts", "shifts.manage" to "Plan, move and publish shifts",
        "requests.send" to "Ask for a swap or time off", "requests.review" to "Decide about requests", "pay.view" to "See pay and budget",
        "admin.access" to "Open Lyn Admin",
    )) Permissions.define(key, label, key.substringBefore('.'), "")
    Permissions.resolveUsing { user ->
        when ((user as? Map<*, *>)?.get("role")) { "admin" -> leads + "admin.access"; "lead" -> leads; "staff" -> staff; else -> emptyList() }
    }

    LynQueue.define("fill-open-shifts") { payload, job ->
        val given = fillOpenShifts(payload["week"].toString()) { done, all -> job.progress(done * 100 / all, "$done of $all") }
        liveNotify("roster")
        mapOf("given" to given)
    }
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
