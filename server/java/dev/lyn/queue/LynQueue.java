package dev.lyn.queue;

import dev.lyn.json.LynJson;
import dev.lyn.runtime.LiveHub;
import dev.lyn.util.Java8;
import dev.lyn.util.LogText;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.function.BiFunction;
import java.util.stream.Stream;

/**
 * Durable zero-dependency Job Queue with exponential retries, dead-letter failed tracking,
 * and live UI progress broadcasting (`job.progress(pct, msg)` -> `live("job:" + id, jobProgress(id))`) (Java 8+).
 */
public final class LynQueue {
    private static final List<String> PROGRESS_KEYS = Java8.listOf("id", "name", "status", "percent", "message", "attempts", "error", "result");
    private static final Set<String> FOR_VISITORS = Java8.setOf(dev.lyn.LynErrors.HttpError.class.getName(), dev.lyn.LynErrors.ValidationError.class.getName());

    public static final class JobContext {
        private final Manager mgr;
        public final String id, name;
        public final Map<String, Object> payload;
        public final int attempts;
        final String reservation;

        @SuppressWarnings("unchecked")
        JobContext(Manager mgr, Map<String, Object> rec) {
            this.mgr = mgr;
            this.id = String.valueOf(rec.get("id"));
            this.name = String.valueOf(rec.get("name"));
            Object pObj = rec.get("payload");
            this.payload = pObj instanceof Map<?, ?> ? (Map<String, Object>) pObj : Collections.<String, Object>emptyMap();
            this.attempts = ((Number) rec.get("attempts")).intValue();
            this.reservation = rec.get("reservation") == null ? null : String.valueOf(rec.get("reservation"));
        }

        /**
         * Keeps the job for another lease (LynQueue.leaseSeconds, default 60 s). False when another worker has taken
         * it over because the lease ran out: stop then, its result would be dropped. progress() renews it too, and
         * changes nothing when another worker has the job.
         */
        public boolean extendLease() { return mgr.extendLease(id, reservation); }

        public void progress(int percent, String message) {
            int pct = Math.max(0, Math.min(100, percent));
            mgr.report(id, reservation, pct, message, pct >= 100 ? "completed" : "running");
        }
    }

    private static final class HandlerSpec {
        final BiFunction<Map<String, Object>, JobContext, Object> handler;
        final int maxAttempts;
        HandlerSpec(BiFunction<Map<String, Object>, JobContext, Object> handler, int maxAttempts) {
            this.handler = handler;
            this.maxAttempts = maxAttempts;
        }
    }

    public static final class Manager {
        private static final java.security.SecureRandom ID_RNG = new java.security.SecureRandom();
        private final Path storageDir;
        private final Map<String, HandlerSpec> handlers = new LinkedHashMap<>();
        private final Map<String, Map<String, Object>> jobs = new LinkedHashMap<>();
        private final List<String> order = new ArrayList<>();
        private volatile long leaseMs = 60_000L;

        /** How long a worker holds a job before another may take it as crashed (default 60 s). */
        public void leaseSeconds(long seconds) { this.leaseMs = Math.max(1, seconds) * 1000L; }

        public Manager(Path storageDir) {
            this.storageDir = storageDir;
            if (storageDir != null) {
                try { Java8.createPrivateDirectories(storageDir); } catch (IOException ignored) {}
                loadPersisted();
            }
        }

        /** The directory jobs are kept in (null: in memory, this process only). */
        public Path storageDir() { return storageDir; }

        /** Names of the jobs this manager has a handler for. */
        public synchronized Set<String> handlerNames() { return new TreeSet<>(handlers.keySet()); }

        public synchronized void define(String name, int maxAttempts, BiFunction<Map<String, Object>, JobContext, Object> handler) {
            handlers.put(name, new HandlerSpec(handler, maxAttempts));
        }

        public synchronized String dispatch(String name, Map<String, Object> payload, long delaySeconds) {
            return dispatch(name, payload, delaySeconds, null);
        }

        /**
         * Dispatches a job. With a uniqueKey, a job with the same key that is still queued or running is returned
         * instead of a new one (across processes sharing the directory); the key is free again once it finishes.
         */
        public synchronized String dispatch(String name, Map<String, Object> payload, long delaySeconds, String uniqueKey) {
            if (uniqueKey == null) return dispatchNew(name, payload, delaySeconds, null);
            return storageDir == null ? dispatchUnique(name, payload, delaySeconds, uniqueKey)
                : Java8.withDirectoryLock(storageDir, () -> dispatchUnique(name, payload, delaySeconds, uniqueKey));
        }

        private String dispatchUnique(String name, Map<String, Object> payload, long delaySeconds, String uniqueKey) {
            if (storageDir != null) loadNew();
            for (String jid : order) {
                Map<String, Object> j = jobs.get(jid);
                if (j == null || !uniqueKey.equals(j.get("unique_key"))) continue;
                if (storageDir != null) {
                    Map<String, Object> onDisk = readRecord(jid);
                    if (onDisk != null) { jobs.put(jid, onDisk); j = onDisk; }
                }
                String st = String.valueOf(j.get("status"));
                if (st.equals("queued") || st.equals("running")) return jid;
            }
            return dispatchNew(name, payload, delaySeconds, uniqueKey);
        }

        private String dispatchNew(String name, Map<String, Object> payload, long delaySeconds, String uniqueKey) {
            // 128 random bits: "job:<id>" is a live channel, so the id is the capability to read the job's progress
            byte[] rnd = new byte[16];
            ID_RNG.nextBytes(rnd);
            StringBuilder hex = new StringBuilder("job_");
            for (byte b : rnd) hex.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
            String id = hex.toString();
            HandlerSpec spec = handlers.get(name);
            long now = System.currentTimeMillis();
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("id", id);
            rec.put("name", name);
            rec.put("payload", payload != null ? payload : Collections.<String, Object>emptyMap());
            rec.put("status", "queued");
            rec.put("percent", 0);
            rec.put("message", "Queued");
            rec.put("attempts", 0);
            rec.put("max_attempts", spec != null ? spec.maxAttempts : 3);
            rec.put("available_at", now + delaySeconds * 1000L);
            rec.put("created_at", now);
            rec.put("error", null);
            rec.put("result", null);
            if (uniqueKey != null) rec.put("unique_key", uniqueKey);
            try {
                write(rec);
            } catch (IOException e) {
                // An id would say that the job is safe: no worker in another process, and no restart, would know it
                throw new java.io.UncheckedIOException("The job " + name + " can't be written to " + storageDir + ": " + e, e);
            }
            jobs.put(id, rec);
            order.add(id);
            publish(rec);
            return id;
        }

        public synchronized void updateProgress(String id, int percent, String message, String status) {
            report(id, null, percent, message, status);
        }

        /** With a reservation: only while the job is still that worker's, whose lease starts again. */
        private synchronized void report(String id, String reservation, int percent, String message, String status) {
            Map<String, Object> rec = locked(() -> {
                Map<String, Object> known = jobs.get(id);
                if (known == null) return null;
                // Compared and written under one lock: another worker may take the job over at any time
                Map<String, Object> onDisk = storageDir == null ? null : readRecord(id);
                if (onDisk != null && !Objects.equals(onDisk.get("reservation"), known.get("reservation"))) {
                    if (reservation != null) return null;
                    jobs.put(id, known = onDisk);
                }
                if (reservation != null && !reservation.equals(known.get("reservation"))) return null;
                if (reservation != null) known.put("lease_until", System.currentTimeMillis() + leaseMs);
                known.put("reported", true);
                known.put("percent", percent);
                if (message != null) known.put("message", message);
                if (status != null) known.put("status", status);
                persist(known);
                return known;
            });
            if (rec != null) publish(rec);
        }

        /** Runs {@code body} while no other process changes the directory. Call with this manager's lock held. */
        private <T> T locked(java.util.function.Supplier<T> body) {
            return storageDir == null ? body.get() : Java8.withDirectoryLock(storageDir, body);
        }

        public synchronized Map<String, Object> progress(String id) {
            Map<String, Object> rec = jobs.get(id);
            if (storageDir != null && (rec == null || !"completed".equals(rec.get("status")))) {
                // Another process (lynk queue:work) may have taken the job further than this one knows
                Map<String, Object> onDisk = readRecord(id);
                if (onDisk != null) rec = onDisk;
            }
            return rec == null ? null : progressView(rec);
        }

        /**
         * What pages may read of a job: that it failed, not why (an exception's text names tables, hosts and paths), unless
         * the job threw an HttpError or ValidationError, which are written for visitors. In development too: failedJobs(),
         * Studio and the terminal have the reason.
         */
        private static Map<String, Object> progressView(Map<String, Object> rec) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (String k : PROGRESS_KEYS) out.put(k, rec.get(k));
            if (rec.get("error") != null) {
                String error = String.valueOf(rec.get("error")), message = String.valueOf(rec.get("message"));
                boolean inMessage = message.endsWith(": " + error);
                String before = inMessage ? message.substring(0, message.length() - error.length() - 2) : message;
                boolean forVisitors = FOR_VISITORS.contains(String.valueOf(rec.get("error_class")));
                if (inMessage && !forVisitors) out.put("message", before);
                out.put("error", forVisitors ? error : "The job failed");
            }
            return out;
        }

        public Map<String, Object> workNext() { return workNext(System.currentTimeMillis()); }

        public Map<String, Object> workNext(long nowMs) {
            final Map<String, Object> rec;
            HandlerSpec spec;
            synchronized (this) {
                // Workers in several processes share the directory: taking a job is "see it queued, mark it running"
                // under the directory's lock, so two of them never run the same one
                rec = locked(() -> reserve(nowMs));
                if (rec == null) return null;
                spec = handlers.get(String.valueOf(rec.get("name")));
                if (spec == null && dev.lyn.mail.LynMail.QUEUE_JOB.equals(rec.get("name"))) {
                    spec = new HandlerSpec((payload, job) -> dev.lyn.mail.LynMail.deliverQueued(payload), 3);
                }
            }
            publish(rec);
            if (spec == null) return fail(rec, "No job handler defined for '" + rec.get("name") + "'", null);

            try {
                JobContext ctx = new JobContext(this, rec);
                Object result = spec.handler.apply(ctx.payload, ctx);
                return end(rec, "completed", () -> {
                    rec.put("status", "completed");
                    rec.put("percent", 100);
                    if ("Queued".equals(rec.get("message"))) rec.put("message", "Completed");
                    rec.put("result", result);
                    rec.put("error", null);
                    rec.remove("error_class");
                    rec.remove("trace");
                    pruneFinished(String.valueOf(rec.get("id")));
                });
            } catch (Throwable e) {
                // An Error too (a StackOverflowError on a hostile payload): the job fails, the worker goes on
                return fail(rec, e.getMessage() != null ? e.getMessage() : e.toString(), e);
            }
        }

        /** The next due job, marked running, or null. Call with this manager's lock (and the directory's) held. */
        private Map<String, Object> reserve(long nowMs) {
            Map<String, Object> rec = reserveKnown(nowMs);
            if (rec != null || storageDir == null) return rec;
            loadNew();
            // A job that failed here may be queued again by now, or deleted: Studio does that from another process
            for (Map<String, Object> j : new ArrayList<>(jobs.values())) if ("failed".equals(j.get("status"))) reread(String.valueOf(j.get("id")));
            return reserveKnown(nowMs);
        }

        private void reread(String id) {
            Map<String, Object> onDisk = readRecord(id);
            if (onDisk != null) jobs.put(id, onDisk);
            else if (Files.isDirectory(storageDir) && !Files.exists(storageDir.resolve(id + ".json"))) drop(id); // (the folder is away, not the job)
        }

        private Map<String, Object> reserveKnown(long nowMs) {
            for (String jid : new ArrayList<>(order)) {
                Map<String, Object> j = jobs.get(jid);
                if (!isDue(j, nowMs)) continue;
                if (storageDir != null) {
                    Map<String, Object> onDisk = readRecord(jid);
                    if (onDisk != null) {
                        jobs.put(jid, onDisk);
                        j = onDisk;
                        if (!isDue(j, nowMs)) continue; // another worker has it, or had it and put it back for later
                    }
                }
                if ("running".equals(j.get("status")) && j.get("max_attempts") instanceof Number
                    && ((Number) j.get("attempts")).intValue() >= ((Number) j.get("max_attempts")).intValue()) {
                    j.put("status", "failed");
                    j.put("error", "The worker running it stopped (lease ran out) on the last attempt");
                    j.put("message", "Failed: " + j.get("error"));
                    persist(j);
                    pruneFinished(jid);
                    continue;
                }
                if ("running".equals(j.get("status"))) {
                    System.err.println("[lyn] job " + jid + " (" + LogText.line(String.valueOf(j.get("name")))
                        + "): its worker's lease ran out, running it again");
                }
                j.put("status", "running");
                j.put("attempts", ((Number) j.get("attempts")).intValue() + 1);
                j.put("reservation", Long.toHexString(ID_RNG.nextLong()));
                j.put("lease_until", nowMs + leaseMs);
                if (!persist(j) && readRecord(jid) != null) {
                    // The file still says "waiting" (disk full, folder read-only): the job would run again and again
                    late.remove(jid);
                    reread(jid);
                    return null;
                }
                return j;
            }
            return null;
        }

        private static boolean isDue(Map<String, Object> j, long nowMs) {
            if (j == null || !(j.get("attempts") instanceof Number)) return false;
            if ("running".equals(j.get("status"))) {
                // A worker that died (or hangs) past its lease: the job is taken again
                return j.get("lease_until") instanceof Number && ((Number) j.get("lease_until")).longValue() < nowMs;
            }
            return "queued".equals(j.get("status")) && j.get("available_at") instanceof Number
                && ((Number) j.get("available_at")).longValue() <= nowMs;
        }

        /** Writes how a run ended with {@code change}, unless another worker has the job by now. */
        private Map<String, Object> end(Map<String, Object> rec, String outcome, Runnable change) {
            Map<String, Object> late;
            synchronized (this) {
                late = locked(() -> {
                    if (!stillOurs(rec)) return lateResult(rec, outcome);
                    change.run();
                    persist(rec);
                    return null;
                });
            }
            if (late != null) return late;
            publish(rec);
            return rec;
        }

        /** Whether rec's reservation is still the job's own (another worker takes it over when the lease runs out). */
        private boolean stillOurs(Map<String, Object> rec) {
            if (storageDir == null || rec.get("reservation") == null) return true;
            Map<String, Object> onDisk = readRecord(String.valueOf(rec.get("id")));
            return onDisk == null || Objects.equals(onDisk.get("reservation"), rec.get("reservation"));
        }

        private Map<String, Object> lateResult(Map<String, Object> rec, String outcome) {
            System.err.println("[lyn] job " + rec.get("id") + " " + outcome + " after its lease ran out and another worker took it: "
                + "this result is dropped (call job.extendLease() or job.progress() in long jobs)");
            Map<String, Object> onDisk = readRecord(String.valueOf(rec.get("id")));
            if (onDisk != null) jobs.put(String.valueOf(rec.get("id")), onDisk);
            return onDisk != null ? onDisk : rec;
        }

        synchronized boolean extendLease(String id, String reservation) {
            Map<String, Object> rec = jobs.get(id);
            if (rec == null) return false;
            return locked(() -> {
                Map<String, Object> onDisk = storageDir == null ? null : readRecord(id);
                if (onDisk != null && reservation != null && !reservation.equals(onDisk.get("reservation"))) return false;
                rec.put("lease_until", System.currentTimeMillis() + leaseMs);
                persist(rec);
                return true;
            });
        }

        /** Finished jobs kept in memory (for progress() and Studio); older ones stay on disk when there is a directory. */
        private static final int MAX_FINISHED = 1_000;
        private final Deque<String> finished = new ArrayDeque<>();

        private void pruneFinished(String id) {
            finished.addLast(id);
            while (finished.size() > MAX_FINISHED) {
                String old = finished.pollFirst();
                Map<String, Object> rec = jobs.get(old);
                if (rec == null || "queued".equals(rec.get("status")) || "running".equals(rec.get("status"))) continue;
                jobs.remove(old);
                order.remove(old);
            }
        }

        public List<Map<String, Object>> workAll() {
            List<Map<String, Object>> ran = new ArrayList<>();
            Map<String, Object> j;
            while ((j = workNext()) != null) ran.add(j);
            return ran;
        }

        public synchronized Map<String, Object> stats() {
            int q = 0, r = 0, c = 0, f = 0;
            for (Map<String, Object> j : jobs.values()) {
                String st = String.valueOf(j.get("status"));
                if ("queued".equals(st)) q++;
                else if ("running".equals(st)) r++;
                else if ("completed".equals(st)) c++;
                else if ("failed".equals(st)) f++;
            }
            List<Map<String, Object>> recent = new ArrayList<>();
            int start = Math.max(0, order.size() - 25);
            for (int i = order.size() - 1; i >= start; i--) recent.add(progressView(jobs.get(order.get(i))));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("queued", q);
            out.put("running", r);
            out.put("completed", c);
            out.put("failed", f);
            out.put("recent", recent);
            return out;
        }

        public synchronized List<Map<String, Object>> failedJobs() {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> j : jobs.values()) if ("failed".equals(j.get("status"))) out.add(j);
            return out;
        }

        private Map<String, Object> fail(Map<String, Object> rec, String msg, Throwable cause) {
            int att = ((Number) rec.get("attempts")).intValue(), max = ((Number) rec.get("max_attempts")).intValue();
            // The one place that always has the error: pages and live events get "The job failed"
            System.err.println("[lyn] job " + rec.get("id") + " (" + LogText.line(String.valueOf(rec.get("name"))) + ") failed, attempt " + att + " of " + max
                + (cause == null ? ": " + LogText.line(msg) : "\n" + LogText.stackTrace(dev.lyn.runtime.LynSourceMap.apply(cause))));
            return end(rec, "failed", () -> {
                rec.put("error", msg);
                rec.put("error_class", cause == null ? null : cause.getClass().getName());
                rec.put("trace", cause == null ? null : trace(cause));
                if (att < max) {
                    rec.put("status", "queued");
                    rec.put("available_at", System.currentTimeMillis() + (long) Math.pow(2, att) * 1000L);
                    rec.put("message", "Retry " + att + "/" + max + ": " + msg);
                } else {
                    rec.put("status", "failed");
                    rec.put("message", "Failed: " + msg);
                    pruneFinished(String.valueOf(rec.get("id")));
                }
            });
        }

        private static final int TRACE_CHARS = 8_000;

        /** For Studio: job status answers and progress events don't have it. */
        private static String trace(Throwable cause) {
            java.io.StringWriter out = new java.io.StringWriter();
            cause.printStackTrace(new java.io.PrintWriter(out, true));
            // Hidden before it is cut: half an address no longer looks like one
            return dev.lyn.studio.Mask.cut(dev.lyn.studio.Mask.secrets(out.toString()), TRACE_CHARS);
        }

        // ---- What Lyn Studio's Queue tab shows and does ----

        /**
         * A job's number in Studio, whose page works with numbers: taken from its id's random digits. {@link #retry} and
         * {@link #forget} take either.
         */
        public static long number(String id) {
            String hex = id.startsWith("job_") && id.substring(4).matches("[0-9a-f]{13,}") ? id.substring(4) : dev.lyn.compiler.FileCompiler.sha1Hex(id);
            return Long.parseLong(hex.substring(0, 13), 16);
        }

        private static final int MAX_REREAD = 2_000;

        /** Brings memory up to date with the directory: workers in other processes take jobs, finish them and add new ones. */
        private void syncFromDisk() {
            if (storageDir == null) return;
            loadNew();
            int read = 0;
            for (String id : new ArrayList<>(order)) {
                Map<String, Object> known = jobs.get(id);
                if (known == null || "completed".equals(known.get("status")) || ++read > MAX_REREAD) continue;
                reread(id);
            }
        }

        private void drop(String id) {
            jobs.remove(id);
            order.remove(id);
            finished.remove(id);
        }

        private static long longOf(Object v) { return v instanceof Number ? ((Number) v).longValue() : 0L; }

        private static Long seconds(Object ms) { return ms instanceof Number ? (Long) (((Number) ms).longValue() / 1000L) : null; }

        /** How many jobs wait ({@code pending}), wait for their time ({@code delayed}), run ({@code reserved}) and have {@code failed}. */
        public synchronized Map<String, Object> counts() {
            syncFromDisk();
            long now = System.currentTimeMillis();
            int pending = 0, delayed = 0, reserved = 0, failed = 0;
            for (Map<String, Object> j : jobs.values()) {
                String st = String.valueOf(j.get("status"));
                if (st.equals("running")) reserved++;
                else if (st.equals("failed")) failed++;
                else if (st.equals("queued")) { if (longOf(j.get("available_at")) > now) delayed++; else pending++; }
            }
            int open = pending + delayed + reserved;
            return Java8.linkedMap("pending", pending, "delayed", delayed, "reserved", reserved, "failed", failed,
                "queues", open == 0 ? new LinkedHashMap<String, Object>() : Java8.linkedMap("default", open));
        }

        /** The jobs that wait or run, oldest first. Times are Unix seconds. */
        public synchronized List<Map<String, Object>> openJobs(int limit) {
            syncFromDisk();
            List<Map<String, Object>> out = new ArrayList<>();
            for (String id : order) {
                Map<String, Object> j = jobs.get(id);
                if (j == null || !("queued".equals(j.get("status")) || "running".equals(j.get("status")))) continue;
                if (out.size() >= limit) break;
                boolean running = "running".equals(j.get("status"));
                out.add(Java8.linkedMap("id", number(id), "jobId", id, "queue", "default", "name", j.get("name"), "payload", j.get("payload"),
                    "attempts", j.get("attempts"), "maxAttempts", j.get("max_attempts"), "priority", 0,
                    "availableAt", seconds(j.get("available_at")), "reservedAt", running ? seconds(longOf(j.get("lease_until")) - leaseMs) : null,
                    "reservedBy", running ? j.get("reservation") : null, "uniqueKey", j.get("unique_key"),
                    "lastError", j.get("error"), "createdAt", seconds(j.get("created_at"))));
            }
            return out;
        }

        /** The jobs that failed for good, newest first. */
        public synchronized List<Map<String, Object>> failedList(int limit) {
            syncFromDisk();
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> j : newestFirst("failed")) {
                if (out.size() >= limit) break;
                String id = String.valueOf(j.get("id"));
                out.add(Java8.linkedMap("id", number(id), "jobId", id, "queue", "default", "name", j.get("name"), "payload", j.get("payload"),
                    "attempts", j.get("attempts"), "exception_class", j.get("error_class") == null ? "" : j.get("error_class"),
                    "error_message", j.get("error") == null ? "" : j.get("error"), "trace", j.get("trace"),
                    // (one that failed under 0.7.3 or older has no updated_at)
                    "failed_at", seconds(j.get("updated_at") != null ? j.get("updated_at") : j.get("available_at"))));
            }
            return out;
        }

        private List<Map<String, Object>> newestFirst(String status) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> j : jobs.values()) if (status == null || status.equals(j.get("status"))) out.add(j);
            out.sort((a, b) -> Long.compare(longOf(b.get("updated_at")), longOf(a.get("updated_at"))));
            return out;
        }

        /** The progress of the jobs that reported some (job.progress), latest first. */
        public synchronized List<Map<String, Object>> recentProgress(int limit) {
            syncFromDisk();
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> j : newestFirst(null)) {
                if (!Boolean.TRUE.equals(j.get("reported"))) continue;
                if (out.size() >= limit) break;
                out.add(Java8.linkedMap("jobId", number(String.valueOf(j.get("id"))), "queue", "default", "name", j.get("name"), "status", j.get("status"),
                    "progress", j.get("percent"), "message", j.get("message"), "result", j.get("result"), "error", j.get("error"), "updatedAt", seconds(j.get("updated_at"))));
            }
            return out;
        }

        /** Runs at most {@code maxJobs} due jobs and returns how many ran. */
        public int work(int maxJobs) {
            int ran = 0;
            while (ran < maxJobs && workNext() != null) ran++;
            return ran;
        }

        private String failedId(Object idOrNumber) {
            syncFromDisk();
            if (idOrNumber == null) return null;
            String wanted = String.valueOf(idOrNumber);
            for (Map<String, Object> j : jobs.values()) {
                String id = String.valueOf(j.get("id"));
                if ("failed".equals(j.get("status")) && (id.equals(wanted) || String.valueOf(number(id)).equals(wanted))) return id;
            }
            return null;
        }

        /** Puts a failed job back in the queue, with all its attempts. Its id, or null when there is no such failed job. */
        public synchronized String retry(Object idOrNumber) {
            return storageDir == null ? requeue(idOrNumber) : Java8.withDirectoryLock(storageDir, () -> requeue(idOrNumber));
        }

        private String requeue(Object idOrNumber) {
            String id = failedId(idOrNumber);
            if (id == null) return null;
            Map<String, Object> rec = jobs.get(id);
            rec.put("status", "queued");
            rec.put("attempts", 0);
            rec.put("percent", 0);
            rec.put("message", "Queued");
            rec.put("available_at", System.currentTimeMillis());
            rec.remove("reservation");
            rec.remove("lease_until");
            finished.remove(id);
            persist(rec);
            publish(rec);
            return id;
        }

        /** Puts every failed job back in the queue and says how many there were. */
        public synchronized int retryAll() {
            int n = 0;
            for (String id : failedIds()) if (retry(id) != null) n++;
            return n;
        }

        /** Deletes a failed job. False when there is no such failed job. */
        public synchronized boolean forget(Object idOrNumber) {
            return storageDir == null ? delete(idOrNumber) : Java8.withDirectoryLock(storageDir, () -> delete(idOrNumber));
        }

        private boolean delete(Object idOrNumber) {
            String id = failedId(idOrNumber);
            if (id == null) return false;
            drop(id);
            if (storageDir != null) {
                try { Files.deleteIfExists(storageDir.resolve(id + ".json")); } catch (IOException e) { return false; }
            }
            return true;
        }

        /** Deletes every failed job and says how many there were. */
        public synchronized int flushFailed() {
            int n = 0;
            for (String id : failedIds()) if (forget(id)) n++;
            return n;
        }

        private List<String> failedIds() {
            syncFromDisk();
            List<String> ids = new ArrayList<>();
            for (Map<String, Object> j : jobs.values()) if ("failed".equals(j.get("status"))) ids.add(String.valueOf(j.get("id")));
            return ids;
        }

        private void publish(Map<String, Object> rec) {
            String id = String.valueOf(rec.get("id"));
            // Everyone who follows the job gets the same event, so none has the error's text
            LiveHub.global().notify("job:" + id, progressView(rec));
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("id", id);
            summary.put("name", rec.get("name"));
            summary.put("status", rec.get("status"));
            summary.put("percent", rec.get("percent"));
            LiveHub.global().notify("jobs", summary);
        }

        private void write(Map<String, Object> rec) throws IOException {
            rec.put("updated_at", System.currentTimeMillis());
            if (storageDir != null) Java8.writePrivate(storageDir.resolve(rec.get("id") + ".json"), LynJson.stringify(rec));
        }

        private boolean unwritten;

        /** Writes a change of a known job. Memory has it when the disk doesn't: said once until a write works again. */
        private boolean persist(Map<String, Object> rec) {
            try {
                write(rec);
                unwritten = false;
                late.remove(String.valueOf(rec.get("id")));
                return true;
            } catch (IOException e) {
                late.add(String.valueOf(rec.get("id")));
                if (!unwritten) System.err.println("[lyn] job " + rec.get("id") + " can't be written to " + storageDir + ", other processes don't see its changes: " + LogText.line(String.valueOf(e)));
                unwritten = true;
                return false;
            }
        }

        private static final java.util.regex.Pattern JOB_FILE = java.util.regex.Pattern.compile("(job_[0-9a-zA-Z_-]{1,64})\\.json");
        /** Job files already read once (memory then holds what is needed of them). */
        private final Set<String> seenFiles = new HashSet<>();

        private void loadPersisted() { loadNew(); }

        /** Jobs whose newest state couldn't be written (disk full, folder away). */
        private final Set<String> late = new LinkedHashSet<>();

        /** Writes them again: their files still say "running", and a job that is done would run once more after its lease. */
        private void writeLate() {
            if (late.isEmpty() || !Files.isDirectory(storageDir)) return;
            for (String id : new ArrayList<>(late)) {
                late.remove(id);
                Map<String, Object> rec = jobs.get(id), onDisk = readRecord(id);
                // Forgotten in the meantime, or another worker has the job: its news count more
                if (rec == null || onDisk == null || !Objects.equals(onDisk.get("reservation"), rec.get("reservation"))) continue;
                persist(rec);
            }
        }

        /** Reads the job files that have appeared since the last look: jobs other processes dispatched. */
        private void loadNew() {
            writeLate();
            List<String> ids = new ArrayList<>();
            try (Stream<Path> stream = Files.list(storageDir)) {
                stream.forEach(p -> {
                    java.util.regex.Matcher m = JOB_FILE.matcher(p.getFileName().toString());
                    if (m.matches() && !seenFiles.contains(m.group(1))) ids.add(m.group(1));
                });
            } catch (IOException | java.io.UncheckedIOException ignored) {}
            Collections.sort(ids);
            for (String id : ids) {
                Map<String, Object> rec = readRecord(id);
                if (rec == null) continue;
                seenFiles.add(id);
                if (jobs.containsKey(id)) continue;
                jobs.put(id, rec);
                order.add(id);
                if ("completed".equals(rec.get("status")) || "failed".equals(rec.get("status"))) pruneFinished(id);
            }
        }

        private Map<String, Object> readRecord(String id) {
            if (id == null || !JOB_FILE.matcher(id + ".json").matches()) return null;
            try {
                Map<String, Object> rec = LynJson.parseObject(Java8.readString(storageDir.resolve(id + ".json")));
                return id.equals(rec.get("id")) ? rec : null;
            } catch (Exception gone) {
                return null;
            }
        }
    }

    private static volatile Manager MANAGER = new Manager(null);

    private LynQueue() {}

    public static Manager manager() { return MANAGER; }
    /** Keeps jobs on disk in dir, shared with workers in other processes. Handlers already defined are kept. */
    public static void useDirectory(Path dir) {
        Manager next = new Manager(dir);
        Manager prev = MANAGER;
        synchronized (prev) {
            next.handlers.putAll(prev.handlers);
            next.leaseMs = prev.leaseMs;
        }
        MANAGER = next;
    }
    public static void useDir(Path dir) { useDirectory(dir); }
    public static void reset() { MANAGER = new Manager(null); }

    public static void define(String name, BiFunction<Map<String, Object>, JobContext, Object> handler) { MANAGER.define(name, 3, handler); }
    public static void define(String name, int maxAttempts, BiFunction<Map<String, Object>, JobContext, Object> handler) { MANAGER.define(name, maxAttempts, handler); }
    public static String dispatch(String name, Map<String, Object> payload) { return MANAGER.dispatch(name, payload, 0); }
    public static String dispatch(String name, Map<String, Object> payload, long delaySec) { return MANAGER.dispatch(name, payload, delaySec); }
    /** At most one queued or running job per uniqueKey: a second dispatch returns the first job's id. */
    public static String dispatchUnique(String uniqueKey, String name, Map<String, Object> payload) { return MANAGER.dispatch(name, payload, 0, uniqueKey); }
    public static String dispatchUnique(String uniqueKey, String name, Map<String, Object> payload, long delaySec) { return MANAGER.dispatch(name, payload, delaySec, uniqueKey); }
    public static void leaseSeconds(long seconds) { MANAGER.leaseSeconds(seconds); }
    public static Map<String, Object> progress(String id) { return MANAGER.progress(id); }
    public static Map<String, Object> workNext() { return MANAGER.workNext(); }
    public static List<Map<String, Object>> workAll() { return MANAGER.workAll(); }
    public static int workOnce() { return MANAGER.workAll().size(); }
    public static Map<String, Object> stats() { return MANAGER.stats(); }
    public static List<Map<String, Object>> failedJobs() { return MANAGER.failedJobs(); }
    /** Puts a failed job back in the queue; its id, or null when no failed job has this one. */
    public static String retry(String id) { return MANAGER.retry(id); }
    public static int retryAll() { return MANAGER.retryAll(); }
    /** Deletes a failed job. */
    public static boolean forget(String id) { return MANAGER.forget(id); }
    public static int flushFailed() { return MANAGER.flushFailed(); }
}
