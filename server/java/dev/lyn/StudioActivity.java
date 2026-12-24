package dev.lyn;

import dev.lyn.LynErrors.HttpError;
import dev.lyn.cache.LynCache;
import dev.lyn.json.LynJson;
import dev.lyn.runtime.LiveHub;
import dev.lyn.schedule.LynSchedule;
import dev.lyn.studio.Activity;
import dev.lyn.studio.Mask;
import dev.lyn.util.Java8;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.*;

/**
 * Studio's Activity tab: the live channels, the scheduled tasks with Run now, and the sent mail (docs/studio-api.md of
 * lyn-php, "Activity"). Reading any of it makes and changes nothing of the app's.
 */
public final class StudioActivity {
    private static final int EVENTS = 50, CHANNELS = 200, PAYLOAD = 64 << 10, SHOWN_JSON = 8 << 10;

    private final LynProject project;

    StudioActivity(LynProject project) { this.project = project; }

    private Activity store() { return new Activity(project.config().cacheDir); }

    /** Studio is in use: mails and runs are kept for the next day. */
    void renew() { if (!project.config().isProduction()) store().renew(); }

    // -------------------------------------------------------------------------------------------------- Live Hub

    Map<String, Object> live() {
        LiveHub hub = project.liveHub();
        LynCache.Store shared = hub.sharedStore();
        List<LiveHub.Event> events = null;
        String error = null;
        try {
            events = hub.recent(EVENTS);
        } catch (RuntimeException unreachable) {
            error = Mask.message(unreachable);
        }
        List<Map<String, Object>> channels = new ArrayList<>();
        Set<String> listed = new HashSet<>();
        for (String name : hub.registered()) if (listed.add(name)) channels.add(channel(name, LiveHub.isPattern(name)));
        List<LiveHub.Event> seen = new ArrayList<>(hub.inMemory());
        if (shared != null && events != null) seen.addAll(events); // (also of the time before this process started)
        seen.sort(Comparator.comparingLong(LiveHub.Event::id).reversed());
        for (LiveHub.Event ev : seen) if (listed.add(ev.channel())) channels.add(channel(ev.channel(), false));
        List<Map<String, Object>> shown = null;
        if (events != null) {
            shown = new ArrayList<>();
            for (LiveHub.Event ev : events) {
                shown.add(Java8.linkedMap("id", ev.id(), "channel", ev.channel(), "event", null,
                    "payload", Mask.start(LynJson.stringify(ev.payload()), SHOWN_JSON), "createdAt", ev.ts() > 0 ? ev.ts() / 1000 : null));
            }
        }
        return Java8.linkedMap("transport", transport(shared), "scope", shared == null ? "process" : "shared", "history", "all", "payloads", true,
            "error", error, "channels", channels.subList(0, Math.min(CHANNELS, channels.size())), "events", shown);
    }

    private static Map<String, Object> channel(String name, boolean pattern) {
        return Java8.linkedMap("name", name, "pattern", pattern, "subscribers", null); // lyn-kotlin doesn't count streams by channel
    }

    private static String transport(LynCache.Store shared) {
        if (shared == null) return "memory";
        if (shared instanceof LynCache.RedisStore) return "redis";
        if (shared instanceof LynCache.FileStore) return "file";
        String own = shared.getClass().getSimpleName();
        return own.isEmpty() ? "custom" : own;
    }

    Map<String, Object> send(Map<String, Object> body) {
        String channel = LynStudio.text(body, "channel");
        LynStudio.text(body, "payload"); // (422 when it isn't text)
        if (channel.isEmpty()) throw new HttpError("A channel is required", 400);
        if (LiveHub.isPattern(channel)) throw new HttpError("\"" + Mask.cut(channel, 100) + "\" stands for many channels: write the name of one", 422);
        String text = body.get("payload") == null ? "" : String.valueOf(body.get("payload"));
        if (Mask.isLonger(text, PAYLOAD)) throw new HttpError("\"payload\" is longer than 64 KiB", 422);
        LiveHub hub = project.liveHub();
        Object payload = payload(text);
        try {
            hub.publish(channel, payload);
        } catch (RuntimeException e) {
            throw new HttpError("The event wasn't published: " + Mask.message(e), 500);
        }
        return Java8.linkedMap("ok", true, "registered", hub.isAllowed(channel));
    }

    private static Object payload(String text) {
        try {
            if (!text.trim().isEmpty() && !strict(text)) throw new IllegalArgumentException();
            return LynJson.parse(text);
        } catch (IllegalArgumentException notJson) {
            throw new HttpError("\"payload\" isn't valid JSON", 422);
        }
    }

    /**
     * Whether the words of a text are those of JSON. {@link LynJson#parse}, which then sees whether they are in order, is
     * more forgiving: it takes 01, an escape there is none of and a line break in a text, and makes 1e400 infinite.
     */
    private static boolean strict(String s) {
        for (int i = 0; i < s.length(); ) {
            char c = s.charAt(i);
            if (c == '"') {
                for (i++; ; i++) {
                    if (i >= s.length() || s.charAt(i) < 0x20) return false;
                    if (s.charAt(i) == '"') break;
                    if (s.charAt(i) == '\\' && (++i >= s.length() || "\"\\/bfnrtu".indexOf(s.charAt(i)) < 0)) return false;
                }
                i++;
            } else if (c == '-' || c >= '0' && c <= '9') {
                int from = i;
                while (i < s.length() && "+-.eE0123456789".indexOf(s.charAt(i)) >= 0) i++;
                String number = s.substring(from, i);
                if (!number.matches("-?(?:0|[1-9]\\d*+)(?:\\.\\d++)?(?:[eE][+-]?\\d++)?") || Double.isInfinite(Double.parseDouble(number))) return false;
            } else if ("{}[],: \t\r\n".indexOf(c) >= 0 || c >= 'a' && c <= 'z') {
                i++;
            } else {
                return false; // a no-break space, a NUL
            }
        }
        return true;
    }

    // ------------------------------------------------------------------------------------------------- Schedules

    Map<String, Object> schedules() {
        Activity keeping = Activity.keeping();
        Map<String, Activity.TaskState> kept = keeping == null ? Collections.<String, Activity.TaskState>emptyMap() : keeping.runs();
        List<LynSchedule.Task> all = LynSchedule.tasks();
        List<String> keys = LynSchedule.keys(all);
        ZonedDateTime now = ZonedDateTime.now();
        List<Map<String, Object>> tasks = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) {
            LynSchedule.Task t = all.get(i);
            Activity.TaskState known = kept.get(keys.get(i));
            Activity.LastRun last = t.lastRun();
            if (known != null && known.last != null && (last == null || known.last.startedAt >= last.startedAt)) last = known.last;
            ZonedDateTime next = t.nextRun(now);
            tasks.add(Java8.linkedMap("id", Activity.taskId(i, t.name()), "name", String.valueOf(t.name()), "description", null,
                "expression", String.valueOf(t.expression()), "timezone", ZoneId.systemDefault().getId(), "problem", t.problem(),
                "nextRun", next == null ? null : next.toEpochSecond(), "running", t.isRunning() || known != null && known.running,
                "lastRun", last == null ? null : last.toMap()));
        }
        return Java8.linkedMap("scope", keeping == null ? "process" : "shared", "tasks", tasks);
    }

    /** How long schedules/run waits for the end of a task (a variable for tests). */
    static volatile long runNowSeconds = 30;

    private final Set<String> runningNow = ConcurrentHashMap.newKeySet();

    Map<String, Object> run(Map<String, Object> body) {
        LynStudio.text(body, "id"); // (422 when it is a list)
        String id = body.get("id") == null ? "" : String.valueOf(body.get("id"));
        if (id.isEmpty()) throw new HttpError("An id is required", 400);
        List<LynSchedule.Task> tasks = LynSchedule.tasks();
        for (int i = 0; i < tasks.size(); i++) if (Activity.taskId(i, tasks.get(i).name()).equals(id)) return runNow(id, tasks.get(i));
        throw new HttpError("No task has this id", 404);
    }

    private static Map<String, Object> result(String status, Object durationMs, Object error) {
        return Java8.linkedMap("ok", status.equals("ran") || status.equals("running"), "status", status, "durationMs", durationMs, "error", error);
    }

    /**
     * Runs a task as {@code lynk schedule:run} does, in a process of its own: it has no request and nobody is signed in, one
     * that calls System.exit() doesn't take the server along, and a long one goes on when Studio has stopped waiting.
     */
    private Map<String, Object> runNow(String id, LynSchedule.Task task) {
        if (!runningNow.add(id)) return result("skipped", null, Activity.STILL_RUNNING);
        CompletableFuture<Map<String, Object>> answer = new CompletableFuture<>();
        Thread t = new Thread(() -> {
            Map<String, Object> res;
            try {
                res = inAnotherProcess(id, task);
            } catch (Throwable e) {
                res = result("failed", null, Mask.message(e));
            }
            runningNow.remove(id);
            answer.complete(res);
        }, "lyn-run-now");
        t.setDaemon(true);
        t.start();
        try {
            return answer.get(runNowSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException | ExecutionException goesOn) { /* its result will be in lastRun */ }
        return result("running", null, null);
    }

    private Map<String, Object> inAnotherProcess(String id, LynSchedule.Task task) throws IOException, InterruptedException {
        Path dir = BuildDirs.temp(BuildDirs.RUN_NOW);
        Path file = dir.resolve("run.json");
        String mark = UUID.randomUUID().toString();
        try {
            Java8.writePrivate(file, LynJson.stringify(Java8.linkedMap("id", id, "mark", mark)));
            List<String> cmd = new ArrayList<>(Collections.singletonList(Paths.get(System.getProperty("java.home"), "bin", "java").toString()));
            cmd.addAll(jvmOptions(java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()));
            cmd.addAll(Arrays.asList("-cp", System.getProperty("java.class.path"), "dev.lyn.kotlin.cli.MainKt", "schedule:run", "--studio=" + file,
                project.config().root.toString()));
            Process p = new ProcessBuilder(cmd).start();
            p.getOutputStream().close();
            // What the task prints is for the server's log. Not by inheriting it: a task that goes on would hold it open
            log(p.getInputStream(), System.out);
            log(p.getErrorStream(), System.err);
            while (true) {
                boolean ended = p.waitFor(50, TimeUnit.MILLISECONDS);
                Map<String, Object> res;
                try {
                    res = read(file);
                } catch (NoSuchFileException removed) {
                    if (!ended) continue;
                    LynSchedule.endedBadly(task, mark);
                    LynSchedule.didntRun(task, FILE_REMOVED);
                    return result("failed", null, FILE_REMOVED);
                }
                Object status = res == null ? null : res.get("status");
                if (status != null && !status.equals("running")) { // (the process may go on, for threads the task started)
                    if (res.get("startedAt") instanceof Number) task.ran(Activity.LastRun.of(res));
                    return result(String.valueOf(status), res.get("durationMs"), res.get("error"));
                }
                if (ended) {
                    if (status != null) LynSchedule.endedBadly(task, mark);
                    return result("failed", null, status != null ? "The task ended its process (exit code " + p.exitValue() + ")"
                        : "The app ended before it ran the task (exit code " + p.exitValue() + "): the server's log may say why");
                }
            }
        } finally {
            BuildDirs.release(dir);
        }
    }

    private static final String FILE_REMOVED = "The task removed the file Studio keeps for this run";

    private static Map<String, Object> read(Path file) throws IOException {
        try {
            return LynJson.parseObject(Java8.readString(file));
        } catch (IllegalArgumentException halfWritten) {
            return null;
        }
    }

    /** This process's own options for the task's, without those only one process can have (a debugger's port). */
    static List<String> jvmOptions(List<String> all) {
        List<String> out = new ArrayList<>();
        for (String o : all) {
            boolean own = o.startsWith("-agent") || o.startsWith("-javaagent") || o.startsWith("-Xrun") || o.startsWith("-Xdebug") || o.startsWith("-Dcom.sun.management.");
            if (!own) out.add(o);
        }
        return out;
    }

    private static void log(InputStream in, PrintStream to) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[8192];
            try (InputStream from = in) {
                for (int n; (n = from.read(buf)) >= 0; ) { to.write(buf, 0, n); to.flush(); }
            } catch (IOException closed) { /* it ended */ }
        }, "lyn-run-now-log");
        t.setDaemon(true);
        t.start();
    }

    /**
     * What {@code lynk schedule:run --studio=<file> <folder>} does: runs the one task that the file names, and writes how it
     * went into it. A file, because what the task prints goes to the server's log.
     *
     * @param load loads the app, which registers its tasks
     */
    public static int runOne(Path file, Path cacheDir, Runnable load) throws IOException {
        Map<String, Object> request = LynJson.parseObject(Java8.readString(file));
        String id = String.valueOf(request.get("id"));
        try {
            load.run();
        } catch (Throwable e) {
            answer(file, "failed", null, null, Mask.message(e));
            return 1;
        }
        List<LynSchedule.Task> tasks = LynSchedule.tasks();
        for (int i = 0; i < tasks.size(); i++) {
            LynSchedule.Task t = tasks.get(i);
            if (!Activity.taskId(i, t.name()).equals(id)) continue;
            // One Run now of a task at a time, also of a task that may overlap: a second click is a mistake
            Runnable release = new Activity(cacheDir).once(LynSchedule.keys(tasks).get(i));
            if (release == null) {
                answer(file, "skipped", null, null, Activity.STILL_RUNNING);
                return 0;
            }
            boolean ran;
            try {
                ran = LynSchedule.runNow(t, String.valueOf(request.get("mark")), () -> {
                    try { answer(file, "running", null, null, null); } catch (IOException e) { throw new UncheckedIOException(e); }
                });
            } catch (Throwable e) {
                if (t.lastRun() == null) { // it can't write how it goes
                    answer(file, "failed", null, null, Mask.message(e));
                    return 1;
                }
                System.err.println("[lyn] scheduled task failed: " + dev.lyn.util.LogText.stackTrace(e));
                ran = true;
            } finally {
                release.run();
            }
            Activity.LastRun last = t.lastRun();
            if (ran) answer(file, last.status(), last.startedAt, last.durationMs, last.error);
            else answer(file, "skipped", null, null, Activity.STILL_RUNNING);
            return ran && last.error != null ? 1 : 0;
        }
        answer(file, "failed", null, null, "`lynk schedule:run` doesn't know this task: register it in app/AppSetup.kt");
        return 1;
    }

    private static void answer(Path file, String status, Object startedAt, Object durationMs, String error) throws IOException {
        String json = LynJson.stringify(Java8.linkedMap("status", status, "startedAt", startedAt, "durationMs", durationMs, "error", error));
        try { // Not made again when Studio has stopped waiting and deleted it
            Files.write(file, json.getBytes(StandardCharsets.UTF_8), StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (NoSuchFileException nobodyWaits) { /* the run itself is noted elsewhere */ }
    }

    // ------------------------------------------------------------------------------------------------- Sent Mail

    private static final String[] IN_LIST = { "id", "sentAt", "to", "recipients", "subject", "transport", "status", "error" };

    Map<String, Object> mail() {
        List<Map<String, Object>> messages = new ArrayList<>();
        for (Map<String, Object> m : store().mails()) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (String key : IN_LIST) row.put(key, m.get(key));
            messages.add(row);
        }
        return Java8.linkedMap("scope", "shared", "messages", messages);
    }

    Map<String, Object> message(String id) {
        if (id == null || id.isEmpty()) throw new HttpError("An id is required", 400);
        for (Map<String, Object> m : store().mails()) if (m.get("id").equals(id)) return m;
        throw new HttpError("This mail is no longer kept", 404);
    }

    Map<String, Object> clearMail() {
        store().clearMails();
        return Java8.linkedMap("ok", true);
    }
}
