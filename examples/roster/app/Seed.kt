package app

import dev.lyn.kotlin.Auth
import dev.lyn.kotlin.Db
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters.previousOrSame

fun createTables() {
    for (sql in listOf(
        "CREATE TABLE IF NOT EXISTS departments (id INTEGER PRIMARY KEY, code TEXT NOT NULL, name TEXT NOT NULL, color TEXT NOT NULL, target INTEGER NOT NULL)",
        """CREATE TABLE IF NOT EXISTS users (id INTEGER PRIMARY KEY, name TEXT NOT NULL, email TEXT NOT NULL UNIQUE, password TEXT NOT NULL, role TEXT NOT NULL,
            title TEXT NOT NULL, department_id INTEGER NOT NULL, max_hours INTEGER NOT NULL, rate_cents INTEGER NOT NULL)""",
        """CREATE TABLE IF NOT EXISTS shifts (id INTEGER PRIMARY KEY, employee_id INTEGER, department_id INTEGER NOT NULL, day TEXT NOT NULL, start TEXT NOT NULL,
            finish TEXT NOT NULL, pause INTEGER NOT NULL, status TEXT NOT NULL, notes TEXT NOT NULL DEFAULT '')""",
        "CREATE INDEX IF NOT EXISTS shifts_by_day ON shifts (day)",
        """CREATE TABLE IF NOT EXISTS swaps (id INTEGER PRIMARY KEY, shift_id INTEGER NOT NULL, from_id INTEGER NOT NULL, to_id INTEGER NOT NULL, reason TEXT NOT NULL,
            status TEXT NOT NULL DEFAULT 'pending', reviewer TEXT NOT NULL DEFAULT '')""",
        """CREATE TABLE IF NOT EXISTS time_off (id INTEGER PRIMARY KEY, user_id INTEGER NOT NULL, first TEXT NOT NULL, last TEXT NOT NULL, reason TEXT NOT NULL,
            status TEXT NOT NULL DEFAULT 'pending', reviewer TEXT NOT NULL DEFAULT '')""",
    )) Db.run(sql)
}

fun seed() {
    for ((code, name, color, target) in listOf(listOf("ICU", "Intensive Care", "#6366f1", "2"), listOf("ER", "Emergency", "#ef4444", "2"), listOf("LAB", "Laboratory", "#0ea5e9", "1")))
        Db.insert("departments", "code" to code, "name" to name, "color" to color, "target" to target.toInt())

    // Without a password for the demo nobody can sign in to these: it is one that nobody knows then
    val password = Auth.hashPassword(Demo.password.ifEmpty { java.util.UUID.randomUUID().toString() + java.util.UUID.randomUUID() })
    for (p in listOf(
        Someone("Priya Nair", "admin", "Head of Nursing", 1, 40, 6200), Someone("Marcus Webb", "lead", "Shift Lead", 2, 40, 5100),
        Someone("Elena Petrova", "staff", "ICU Nurse", 1, 36, 4400), Someone("Tom Okafor", "staff", "ICU Nurse", 1, 36, 4250),
        Someone("Sofia Reyes", "staff", "ER Nurse", 2, 40, 4300), Someone("Jonas Lind", "staff", "Paramedic", 2, 32, 3900),
        Someone("Hana Sato", "staff", "Lab Technician", 3, 36, 3700), Someone("Ben Carter", "staff", "Lab Assistant", 3, 24, 2900),
    )) Db.insert("users", "name" to p.name, "email" to "${p.name.substringBefore(' ').lowercase()}@shiftgrid.io", "password" to password, "role" to p.role,
        "title" to p.title, "department_id" to p.department, "max_hours" to p.hours, "rate_cents" to p.rate)

    val monday = LocalDate.now().with(previousOrSame(DayOfWeek.MONDAY))
    fun shift(week: Int, day: Int, who: Int?, department: Int, start: String, finish: String, status: String, notes: String = "") =
        Db.insert("shifts", "employee_id" to who, "department_id" to department, "day" to monday.plusDays(week * 7L + day).toString(), "start" to start, "finish" to finish,
            "pause" to 30, "status" to status, "notes" to notes)
    for (week in -1..0) for (day in 0..4) {
        shift(week, day, if (day % 2 == 0) 3 else 4, 1, "07:00", "15:30", "published")
        shift(week, day, if (day % 2 == 0) 5 else 6, 2, "07:00", "15:30", "published", if (day == 0) "Handover with Marcus" else "")
        shift(week, day, if (day < 3) 7 else 8, 3, "08:00", "16:30", if (week == 0 && day > 2) "draft" else "published")
    }
    shift(0, 1, 2, 2, "15:00", "23:30", "published", "Lead")
    shift(0, 2, null, 1, "15:00", "23:30", "open", "Evening cover")
    shift(0, 5, null, 2, "22:00", "06:30", "open", "Night, over midnight")
    shift(0, 6, null, 1, "07:00", "15:30", "open")

    Db.insert("swaps", "shift_id" to Db.first("SELECT id FROM shifts WHERE employee_id = 5 AND day >= ? ORDER BY day LIMIT 1", monday)!!["id"], "from_id" to 5, "to_id" to 6, "reason" to "Dentist in the morning")
    Db.insert("time_off", "user_id" to 8, "first" to monday.plusDays(9), "last" to monday.plusDays(11), "reason" to "A long weekend")
    Db.insert("time_off", "user_id" to 4, "first" to monday.plusDays(5), "last" to monday.plusDays(6), "reason" to "Family visit", "status" to "approved", "reviewer" to "Priya Nair")
}

private class Someone(val name: String, val role: String, val title: String, val department: Int, val hours: Int, val rate: Int)
