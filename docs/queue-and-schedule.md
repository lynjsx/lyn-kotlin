# Queue and schedule

```kotlin
// app/AppSetup.kt
package app

import dev.lyn.http.LynApp
import dev.lyn.queue.LynQueue
import dev.lyn.schedule.LynSchedule

fun configure(app: LynApp) {
    LynQueue.define("report") { payload, job ->
        val rows = (payload["rows"] as Number).toInt()
        for (i in 1..rows) job.progress(i * 100 / rows, "Row $i")
        mapOf("rows" to rows)
    }
    LynSchedule.dailyAt("tidy", "04:10") { println("tidied up") }
    LynSchedule.everyMinute("heartbeat") { println("still here") }
}
```

```kotlin
// ui/pages/index.lynk
@Rpc
@Public
fun startReport(rows: Int): String = LynQueue.dispatch("report", mapOf("rows" to rows.coerceIn(1, 1000)))

@Rpc
@Public
fun reportStatus(job: String): String {
    val p = LynQueue.progress(job) ?: fail(404, "There is no such job.")
    return "${p["status"]}: ${p["message"]}"
}

@Page("/")
fun Reports(): LynNode {
    var job by state("")
    var status by state("")
    return (
        <main>
            <button onClick={{ job = startReport(10); status = "started" }}>Start</button>
            <button disabled={job == ""} onClick={{ status = reportStatus(job) }}>Look</button>
            <p>{status}</p>
        </main>
    )
}
```

`lynk dev`, `lynk serve` and a built app also work the jobs, unless `"queue_worker": false` is in `lyn.json` or they are
started with `--no-worker`. `lynk queue:work` does it in a process of its own; `--once` ends when nothing is left. Jobs
are kept in `.lyn-queue/` and survive a restart.

A job that throws is tried again later, three times in all; `LynQueue.define(name, attempts) { ... }` says how often.
A job can run twice when a process dies in the middle: write it so that this does no harm.

The number of a job is random and long. Give it only to who started the job.

`lynk schedule:work` runs what is due, every minute, until it is stopped. Or let cron call `lynk schedule:run` each
minute. The web server doesn't do it. Besides `dailyAt` and `everyMinute` there are `everyFiveMinutes`, `hourly`,
`weekly` and `cron(name, "0 9 * * 1")`; `.withoutOverlapping()` skips a run while the last one goes on.
