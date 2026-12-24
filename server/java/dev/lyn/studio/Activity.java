package dev.lyn.studio;

import dev.lyn.LynConfig;
import dev.lyn.json.LynJson;
import dev.lyn.util.Java8;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.*;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * What Lyn Studio keeps itself so that its Activity pages have something to show: the last mails, and the last run of
 * each scheduled task. In files in the cache folder (.lyn-cache/studio), because mail is mostly sent by
 * {@code lynk queue:work} and tasks run in {@code lynk schedule:work}, which are other processes than the dev server.
 *
 * <p>Mails hold sign-in and reset links and people's addresses, so nothing is kept unless all of this is so:
 * <ul>
 * <li>it isn't production;</li>
 * <li>on.json says so, for this machine and a time that isn't over. The dev server writes it when it starts, and each
 *   request that Studio answers makes it last 24 hours from then. A process without LYN_ENV can't tell where it is, and a
 *   folder copied to a server would go on collecting mail there;</li>
 * <li>the process is the dev server or one of the {@code lynj} commands ({@link #keepIn}), not a test run.</li>
 * </ul>
 *
 * <p>Keeping never changes what the app does: every failure here is silent, and no lock is waited for longer than 100 ms.
 */
public final class Activity {
    private static final long KEEP_SECONDS = 24 * 3600;
    private static final int MAX_MAILS = 50, MAX_BODY = 256 << 10, MAX_TEXT = 1000, MAX_ITEMS = 100;
    private static final long MAX_BYTES = 8 << 20;

    // The texts of docs/studio-api.md, the same in every Lyn port
    public static final String STILL_RUNNING = "Not run: it is still running";
    private static final String TASK_DIED = "The task's process ended before it finished";

    /** Microseconds since 1970, and what this computer is called: replaced in tests. */
    static volatile LongSupplier clock = Activity::micros;
    static volatile Supplier<String> machine = Activity::hostName;

    private static volatile Activity kept;

    private final Path dir;

    /** The folder {@code studio} in a project's cache folder. Nothing is made until something is kept. */
    public Activity(Path cacheDir) { this.dir = cacheDir.toAbsolutePath().normalize().resolve("studio"); }

    /** Makes this process keep mails and runs in {@code cacheDir}, as long as {@link #keeping} finds that it may; null ends that. */
    public static void keepIn(Path cacheDir) {
        kept = cacheDir == null ? null : new Activity(cacheDir);
        machine.get(); // asked for now: the first answer may take a while, and sending a mail doesn't wait for it
    }

    /** Whether a test runner started this: what an app's tests send isn't mail anybody looks for. */
    public static boolean inTestRun() {
        for (StackTraceElement at : Thread.currentThread().getStackTrace()) if (TEST_RUNNERS.matcher(at.getClassName()).lookingAt()) return true;
        return false;
    }

    private static final Pattern TEST_RUNNERS = Pattern.compile("(?:org\\.junit|junit|org\\.testng|org\\.spockframework|io\\.kotest)\\.");

    /** The store of this process, or null when it keeps nothing (any more). */
    public static Activity keeping() {
        Activity s = kept;
        if (s == null || LynConfig.isProductionEnv()) return null;
        try {
            Map<String, Object> on = read(s.dir.resolve("on.json"));
            if (on == null || !(on.get("until") instanceof Number)) return null;
            if (((Number) on.get("until")).longValue() <= clock.getAsLong() / 1_000_000) {
                s.clearMails(); // nobody looks at them any more
                return null;
            }
            return machine.get().equals(on.get("machine")) && isPrivate(s.dir) ? s : null;
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    /** Studio is in use here: this computer keeps mails and runs for the next 24 hours. */
    public void renew() {
        if (LynConfig.isProductionEnv()) return;
        try {
            long until = clock.getAsLong() / 1_000_000 + KEEP_SECONDS;
            Path file = dir.resolve("on.json");
            Map<String, Object> on = read(file);
            if (on != null && machine.get().equals(on.get("machine")) && on.get("until") instanceof Number
                && Math.abs(((Number) on.get("until")).longValue() - until) < 60) return; // (a page of Studio makes several requests)
            if (folder(null) != null) Java8.writePrivate(file, LynJson.stringify(Java8.linkedMap("machine", machine.get(), "until", until)));
        } catch (IOException | RuntimeException notKept) { /* see above */ }
    }

    private static volatile String name;
    private static volatile long namedAt;

    /** This computer's name. A Mac's can change with the network it is on: asked again after a minute, in the background. */
    private static String hostName() {
        String had = name;
        if (had == null) return askName();
        if (System.nanoTime() - namedAt > 60_000_000_000L) {
            namedAt = System.nanoTime();
            Thread t = new Thread(Activity::askName, "lyn-host-name");
            t.setDaemon(true);
            t.start();
        }
        return had;
    }

    private static String askName() {
        String n;
        try {
            n = InetAddress.getLocalHost().getHostName();
        } catch (IOException noAddress) { // "name: name or service not known"
            n = String.valueOf(noAddress.getMessage()).split(":", 2)[0];
        }
        namedAt = System.nanoTime();
        return name = n;
    }

    private static final AtomicLong LAST = new AtomicLong();

    /** The time now. Never twice the same in this process, so that what is kept in one moment has an order. */
    private static long micros() {
        Instant now = Instant.now();
        long micros = now.getEpochSecond() * 1_000_000 + now.getNano() / 1000;
        return LAST.updateAndGet(last -> Math.max(last + 1, micros));
    }

    // ------------------------------------------------------------------------------------------------------- mails

    /** A mail the app's mailer handed over, as the app gave it. {@link #add} cuts and masks it. */
    public static final class Mail {
        public String from, to, subject, transport, text, html;
        /** sent, logged or failed; then error says why. */
        public String status = "sent", error;
        public Map<String, String> headers = Collections.emptyMap();
    }

    public static long now() { return clock.getAsLong(); }

    /** Keeps a mail that was handed over at {@code at} ({@link #now}). */
    public void add(Mail m, long at) {
        try {
            Path folder = folder("mail");
            if (folder == null) return;
            boolean cut = m.text != null && Mask.isLonger(m.text, MAX_BODY) || m.html != null && Mask.isLonger(m.html, MAX_BODY);
            List<Object> headers = new ArrayList<>();
            for (Map.Entry<String, String> h : m.headers.entrySet()) {
                if (headers.size() < MAX_ITEMS) headers.add(Java8.linkedMap("name", text(h.getKey()), "value", text(h.getValue())));
            }
            String error = m.error == null ? null : Mask.message(m.error);
            List<Object> to = m.to == null ? new ArrayList<>() : new ArrayList<>(Collections.singletonList(text(m.to)));
            // lyn-kotlin's messages have one address, and no Cc, Bcc, Reply-To or attachments
            Java8.writePrivate(folder.resolve(stamp(at) + ".json"), LynJson.stringify(Java8.linkedMap(
                "sentAt", at / 1_000_000, "from", text(m.from), "replyTo", null, "to", to, "cc", new ArrayList<>(), "bcc", new ArrayList<>(),
                "recipients", to.size(), "subject", m.subject == null ? "" : text(m.subject), "transport", text(m.transport), "status", m.status,
                "error", !m.status.equals("failed") ? null : error == null || Java8.isBlank(error) ? "The mail wasn't sent" : error,
                "text", body(m.text), "html", body(m.html), "cut", cut, "headers", headers, "attachments", new ArrayList<>())));
            prune();
        } catch (IOException | RuntimeException notKept) { /* see above */ }
    }

    private static String text(String s) { return s == null || s.isEmpty() ? null : Mask.cut(Mask.start(s, 4 * MAX_TEXT), MAX_TEXT); }

    private static String body(String s) { return s == null || s.isEmpty() ? null : Mask.start(s, MAX_BODY); }

    private static final List<String> MAIL_LISTS = Java8.listOf("to", "cc", "bcc", "headers", "attachments");
    private static final List<String> MAIL_STATUS = Java8.listOf("sent", "logged", "failed");

    /** The kept mails with their {@code id}, newest first, after those that are too old or too many are gone. */
    public List<Map<String, Object>> mails() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Path file : prune()) {
            Map<String, Object> m = read(file);
            boolean ours = m != null && m.get("sentAt") instanceof Number && MAIL_STATUS.contains(m.get("status"));
            for (String list : MAIL_LISTS) ours = ours && m.get(list) instanceof List<?>;
            if (!ours) continue; // not one that this version wrote
            String name = file.getFileName().toString();
            Map<String, Object> mail = Java8.linkedMap("id", name.substring(0, name.length() - 5));
            mail.putAll(m);
            out.add(mail);
        }
        return out;
    }

    /** Empties the list. */
    public void clearMails() {
        for (String end : new String[] { ".json", ".tmp" }) for (Path file : files("mail", end)) delete(file);
    }

    /** Deletes the mails that are too old or too many, and lists the files that stay, newest first. */
    public List<Path> prune() {
        long now = clock.getAsLong();
        for (Path file : files("mail", ".tmp")) {
            if (modified(file) < now / 1000 - 60_000) delete(file); // of a process that died while it wrote
        }
        String oldest = String.format("%016d-", now - KEEP_SECONDS * 1_000_000);
        List<Path> all = files("mail", ".json"), stay = new ArrayList<>();
        Collections.reverse(all);
        long size = 0;
        for (Path file : all) {
            size += file.toFile().length();
            if (stay.size() >= MAX_MAILS || size > MAX_BYTES || file.getFileName().toString().compareTo(oldest) < 0) delete(file);
            else stay.add(file);
        }
        return stay;
    }

    // -------------------------------------------------------------------------------------------------------- runs

    /** How a task's last run that ended went. */
    public static final class LastRun {
        /** Unix seconds. */
        public final long startedAt;
        /** Null when it didn't fail. */
        public final String error;
        public final Double durationMs;

        LastRun(long startedAt, Double durationMs, String error) {
            this.startedAt = startedAt; this.durationMs = durationMs; this.error = error;
        }

        /** A run that started at {@code startedAt} ({@link #now}) and ended just now. */
        public static LastRun ended(long startedAt, long nanos, Throwable failed) {
            return new LastRun(startedAt / 1_000_000, Profiler.round(nanos / 1e6), failed == null ? null : Mask.message(failed));
        }

        /** One that ended before the task began. */
        public static LastRun failed(long startedAt, String why) { return new LastRun(startedAt / 1_000_000, null, why); }

        /** What {@link #toMap} made. */
        public static LastRun of(Map<String, Object> m) {
            Object ms = m.get("durationMs"), error = m.get("error");
            return new LastRun(((Number) m.get("startedAt")).longValue(), ms instanceof Number ? ((Number) ms).doubleValue() : null,
                error == null ? null : String.valueOf(error));
        }

        public String status() { return error == null ? "ran" : "failed"; }

        public Map<String, Object> toMap() {
            return Java8.linkedMap("startedAt", startedAt, "status", status(), "durationMs", durationMs, "error", error);
        }
    }

    /** What is known of a task's runs. */
    public static final class TaskState {
        public boolean running;
        /** Null when none is known. */
        public LastRun last;
    }

    /**
     * What schedules/run takes: the task's position and name, so that the id of a task that was moved or renamed since
     * finds nothing rather than another one.
     */
    public static String taskId(int index, String name) { return index + ":" + name; }

    /** A key for each task that stays the same when another one is added or moved: its name, and which one of that name. */
    public static List<String> taskKeys(List<String> names) {
        Map<String, Integer> seen = new HashMap<>();
        List<String> keys = new ArrayList<>();
        for (String name : names) keys.add(dev.lyn.compiler.FileCompiler.sha1Hex(name + "\n" + seen.merge(name, 1, Integer::sum)));
        return keys;
    }

    /**
     * A run that goes on. It holds a lock that the system gives back when this process dies, so a run that never ends
     * isn't taken for one that goes on.
     */
    public final class Run {
        private final Lock lock;
        private final String task, at;

        private Run(Lock lock, String task, String at) { this.lock = lock; this.task = task; this.at = at; }

        /** Notes how it ended. {@code tasks} are the keys of all tasks there are: others are forgotten. */
        public void ended(LastRun last, Collection<String> tasks) {
            try {
                remember(task, Java8.linkedMap("at", at, "status", last.status(), "durationMs", last.durationMs, "error", last.error), tasks);
            } catch (IOException | RuntimeException notKept) {
                /* see above */
            } finally {
                delete(lock.file);
                lock.close();
            }
        }
    }

    /** Notes that the task with this key starts; null when that can't be kept. */
    public Run runStarted(String task) {
        try {
            Path folder = folder("runs");
            if (folder == null) return null;
            String at = stamp(clock.getAsLong());
            Lock lock = lockSoon(folder.resolve(at + "-" + task + ".run"));
            if (lock == null) return null;
            lock.channel.write(ByteBuffer.wrap(new byte[] { '1' })); // empty: not locked yet
            return new Run(lock, task, at);
        } catch (IOException | RuntimeException notKept) {
            return null;
        }
    }

    /** What is known of each task's runs, by key. */
    public Map<String, TaskState> runs() {
        Marks marks = new Marks();
        Map<String, TaskState> out = new HashMap<>();
        for (Map.Entry<String, Map<String, Object>> e : newest(lastRuns(), marks.dead).entrySet()) {
            Map<String, Object> run = new HashMap<>(e.getValue());
            run.put("startedAt", Long.parseLong(String.valueOf(run.get("at")).substring(0, 16)) / 1_000_000);
            TaskState state = new TaskState();
            state.last = LastRun.of(run);
            out.put(e.getKey(), state);
        }
        for (String task : marks.going) out.computeIfAbsent(task, t -> new TaskState()).running = true;
        return out;
    }

    /**
     * Takes the lock of Run now for the task with this key; null while somebody else has it. Without a folder for locks
     * there is none to wait for.
     */
    public Runnable once(String task) {
        try {
            Path folder = folder("runs");
            if (folder == null) return () -> { };
            Lock lock = lock(folder.resolve(task + ".lock"));
            return lock == null ? null : lock::close;
        } catch (IOException | RuntimeException noLocksHere) {
            return () -> { };
        }
    }

    private void remember(String task, Map<String, Object> run, Collection<String> tasks) throws IOException {
        Lock lock = lockSoon(dir.resolve("schedule.lock"));
        if (lock == null) return;
        try {
            Marks marks = new Marks();
            Map<String, Map<String, Object>> all = newest(newest(lastRuns(), marks.dead), Collections.singletonMap(task, run));
            all.keySet().retainAll(tasks);
            Java8.writePrivate(dir.resolve("schedule.json"), LynJson.stringify(all));
            for (Path file : marks.gone) delete(file);
        } finally {
            lock.close();
        }
    }

    private static final Pattern RUN_AT = Pattern.compile("\\d{16}-[0-9a-f]{8}");
    private static final Pattern MARK = Pattern.compile("(\\d{16}-[0-9a-f]{8})-([0-9a-f]{40})\\.run");

    /** What schedule.json says; what can't be read isn't there. */
    @SuppressWarnings("unchecked")
    private Map<String, Map<String, Object>> lastRuns() {
        Map<String, Map<String, Object>> out = new TreeMap<>();
        Map<String, Object> all = read(dir.resolve("schedule.json"));
        if (all != null) for (Map.Entry<String, Object> e : all.entrySet()) {
            if (!(e.getValue() instanceof Map<?, ?>)) continue;
            Map<String, Object> run = (Map<String, Object>) e.getValue();
            boolean failed = "failed".equals(run.get("status"));
            if (RUN_AT.matcher(String.valueOf(run.get("at"))).matches() && (failed || "ran".equals(run.get("status"))) && failed == (run.get("error") != null)) {
                out.put(e.getKey(), run);
            }
        }
        return out;
    }

    /** Of each task the run that started last. */
    private static Map<String, Map<String, Object>> newest(Map<String, Map<String, Object>> runs, Map<String, Map<String, Object>> others) {
        for (Map.Entry<String, Map<String, Object>> e : others.entrySet()) {
            Map<String, Object> had = runs.get(e.getKey());
            if (had == null || String.valueOf(e.getValue().get("at")).compareTo(String.valueOf(had.get("at"))) > 0) runs.put(e.getKey(), e.getValue());
        }
        return runs;
    }

    /**
     * The files of runs that have no end yet: the tasks whose process still holds one, the last run of tasks whose process
     * is gone, and the files of those.
     */
    private final class Marks {
        final Set<String> going = new HashSet<>();
        final Map<String, Map<String, Object>> dead = new HashMap<>();
        final List<Path> gone = new ArrayList<>();

        Marks() {
            for (Path file : files("runs", ".run")) {
                Matcher m = MARK.matcher(file.getFileName().toString());
                if (!m.matches()) continue;
                Boolean held = held(file);
                if (held == null) continue; // it ended just now, or it is about to be locked
                if (held) {
                    going.add(m.group(2));
                } else {
                    Map<String, Object> run = Java8.linkedMap("at", m.group(1), "status", "failed", "durationMs", null, "error", TASK_DIED);
                    newest(dead, Collections.singletonMap(m.group(2), run));
                    gone.add(file);
                }
            }
        }
    }

    // ------------------------------------------------------------------------------------------------------- files

    /**
     * The files this process has locked. The system's locks belong to the process: closing any other channel to such a
     * file would give the lock back, so it is never opened a second time.
     */
    private static final Set<Path> LOCKED = ConcurrentHashMap.newKeySet();

    static final class Lock {
        final Path file;
        private final FileChannel channel;

        private Lock(Path file, FileChannel channel) { this.file = file; this.channel = channel; }

        void close() {
            try { channel.close(); } catch (IOException gone) { /* the lock goes with it */ } finally { LOCKED.remove(file); }
        }
    }

    /** Makes the file if needed and locks it; null at once when somebody else has it. The process's end gives it back. */
    static Lock lock(Path file) throws IOException {
        if (!LOCKED.add(file)) return null;
        FileChannel ch = null;
        boolean ok = false;
        try {
            ch = FileChannel.open(file, new HashSet<OpenOption>(Arrays.asList(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)), only("rw-------"));
            ok = ch.tryLock() != null;
            return ok ? new Lock(file, ch) : null;
        } finally {
            if (!ok) {
                if (ch != null) ch.close();
                LOCKED.remove(file);
            }
        }
    }

    /** As {@link #lock}, tried for half a second: enough on a busy computer, and the task isn't held up for longer. */
    private static Lock lockSoon(Path file) throws IOException {
        long start = System.nanoTime();
        while (true) {
            Lock lock = lock(file);
            if (lock != null || System.nanoTime() - start >= 500_000_000L) return lock;
            try {
                Thread.sleep(5);
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    /** Whether a process has the file locked; null when it is gone, or empty: not locked yet. */
    private static Boolean held(Path file) {
        if (LOCKED.contains(file)) return true;
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS); FileLock mine = ch.tryLock(0, Long.MAX_VALUE, true)) {
            if (mine == null) return true;
            return ch.size() > 0 && Files.exists(file, LinkOption.NOFOLLOW_LINKS) ? false : null;
        } catch (IOException | RuntimeException gone) {
            return null;
        }
    }

    private static java.nio.file.attribute.FileAttribute<?>[] only(String permissions) {
        return POSIX ? new java.nio.file.attribute.FileAttribute<?>[] { PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions)) }
            : new java.nio.file.attribute.FileAttribute<?>[0];
    }

    private static final boolean POSIX = FileSystems.getDefault().supportedFileAttributeViews().contains("posix");

    /** The store's folder, or one in it, that only this user can open, made if needed; null when there can't be one. */
    private Path folder(String name) throws IOException {
        Files.createDirectories(dir.getParent());
        for (Path d : name == null ? new Path[] { dir } : new Path[] { dir, dir.resolve(name) }) {
            if (!Files.exists(d, LinkOption.NOFOLLOW_LINKS)) {
                try { Files.createDirectory(d, only("rwx------")); } catch (FileAlreadyExistsException another) { /* made it just now */ }
            }
            if (POSIX && Files.isDirectory(d, LinkOption.NOFOLLOW_LINKS)) Files.setPosixFilePermissions(d, PosixFilePermissions.fromString("rwx------"));
            if (!isPrivate(d)) return null;
        }
        return name == null ? dir : dir.resolve(name);
    }

    /** Whether it is a folder of this account's (not a link) that no other account can write to. */
    private static boolean isPrivate(Path d) throws IOException {
        if (!Files.isDirectory(d, LinkOption.NOFOLLOW_LINKS)) return false;
        if (!POSIX) return true; // the folder's access list applies
        PosixFileAttributes of = Files.readAttributes(d, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        String user = System.getProperty("user.name", "?");
        return !of.permissions().contains(PosixFilePermission.GROUP_WRITE) && !of.permissions().contains(PosixFilePermission.OTHERS_WRITE)
            && (user.equals(of.owner().getName()) || user.equals("?")); // ("?": a container's user without a name)
    }

    /** A name that sorts by time: 16 digits of microseconds, and something that no other has. */
    private static String stamp(long at) {
        return String.format("%016d-%08x", at, new java.security.SecureRandom().nextInt());
    }

    /** The files of a folder with this ending, oldest first. */
    private List<Path> files(String folder, String end) {
        List<Path> out = new ArrayList<>();
        try (Stream<Path> all = Files.list(dir.resolve(folder))) {
            all.filter(f -> f.getFileName().toString().endsWith(end)).forEach(out::add);
        } catch (IOException | RuntimeException none) { /* no such folder yet */ }
        Collections.sort(out);
        return out;
    }

    private static long modified(Path file) {
        try { return Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toMillis(); } catch (IOException gone) { return Long.MAX_VALUE; }
    }

    private static void delete(Path file) {
        try { Files.deleteIfExists(file); } catch (IOException | RuntimeException stays) { /* next time */ }
    }

    /** A JSON object from a file; null when there is none. (A pipe or a link that somebody put there isn't read.) */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> read(Path file) {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            Object v = LynJson.parse(Java8.readString(file));
            return v instanceof Map<?, ?> ? (Map<String, Object>) v : null;
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }
}
