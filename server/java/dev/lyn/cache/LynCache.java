package dev.lyn.cache;

import dev.lyn.compiler.FileCompiler;
import dev.lyn.json.LynJson;
import dev.lyn.util.Java8;

import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.Stream;

/** Zero-dependency Cache with MemoryStore, FileStore, and pure-Java TCP RESP2 RedisStore (Java 8+). */
public final class LynCache {
    public interface Store {
        Object get(String key);
        Object put(String key, Object value, Integer ttlSeconds);
        default Object remember(String key, Integer ttlSeconds, Supplier<Object> loader) {
            Object v = get(key);
            return v != null ? v : put(key, loader.get(), ttlSeconds);
        }
        long increment(String key, long by, Integer ttlSeconds);
        void forget(String key);

        /** Forgets {@code key} only while it holds {@code value}: a lock that expired may be somebody else's by now. Atomic in the built-in stores. */
        default void forget(String key, Object value) { if (value.equals(get(key))) forget(key); }

        /**
         * Deletes the app's entries. The framework's own stay ({@link LynCache#isFrameworkKey}): emptying a cache must not
         * free the lock of a task that runs, start the numbers of live events again or let a signed-out session back in.
         */
        void flush();

        /**
         * Numbers {@code entry} and stores it as {@code prefix + number} for {@code ttlSeconds}. The number is the next one
         * of {@code counter}, and at least {@code atLeast}; whoever reads it there finds the entry, which holds as "prev"
         * the number before it. One step in the built-in stores.
         */
        default long append(String counter, String prefix, long atLeast, Map<String, Object> entry, int ttlSeconds) {
            String lock = counter + ":lock", mark = UUID.randomUUID().toString();
            long until = System.nanoTime() + 2_000_000_000L;
            while (!add(lock, mark, 10)) {
                if (System.nanoTime() > until) throw new IllegalStateException("the lock " + lock + " isn't given back");
                try {
                    Thread.sleep(2);
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted while waiting for the lock " + lock, stop);
                }
            }
            try {
                return appendTo(this, counter, prefix, atLeast, entry, ttlSeconds);
            } finally {
                forget(lock, mark);
            }
        }

        /**
         * Whether other processes see this store's entries. If so, rate limits, admin sign-in limits and service
         * nonces are kept here too, so they hold across all nodes and not once per process.
         */
        default boolean shared() { return false; }

        /** Stores {@code value} only if the key is absent (or expired); true when this call stored it. Atomic in the built-in stores. */
        default boolean add(String key, Object value, Integer ttlSeconds) {
            if (get(key) != null) return false;
            put(key, value, ttlSeconds);
            return true;
        }
    }

    /** A store that can say which keys it holds, for Lyn Studio's Cache view: keys, sizes and expiry, never values. */
    public interface Listing {
        /** Up to {@code limit} entries that haven't expired, by key. */
        List<Listed> entries(int limit);
    }

    /** One entry of {@link Listing}. */
    public static final class Listed {
        public final String key;
        /** The size of the stored value in bytes (as JSON, for values kept in memory). */
        public final long bytes;
        /** Unix seconds, or null for an entry that stays until it is forgotten. */
        public final Long expiresAt;
        public Listed(String key, long bytes, Long expiresAt) { this.key = key; this.bytes = bytes; this.expiresAt = expiresAt; }
    }

    private static volatile Store STORE = new MemoryStore();

    private LynCache() {}

    private static final List<String> FRAMEWORK = Collections.unmodifiableList(Arrays.asList("lyn:live:", "lyn:schedule:", "lyn:rate:", "lyn:nonce:", "lyn:revoked:", "lyn:revoked-sub:"));

    /** Whether the framework keeps something of its own under this key (locks, limits, sign-outs, live events): {@link #flush} leaves it. */
    public static boolean isFrameworkKey(String key) {
        for (String prefix : FRAMEWORK) if (key.startsWith(prefix)) return true;
        return false;
    }

    /** The steps of {@link Store#append}, for whoever holds the store's lock. */
    private static long appendTo(Store store, String counter, String prefix, long atLeast, Map<String, Object> entry, int ttlSeconds) {
        Object had = store.get(counter);
        long prev = had instanceof Number ? ((Number) had).longValue() : 0L, n = Math.max(prev + 1, atLeast);
        Map<String, Object> all = new LinkedHashMap<>();
        all.put("prev", prev);
        all.putAll(entry);
        store.put(prefix + n, all, ttlSeconds); // before the counter: nobody hears of a number that isn't there
        store.put(counter, n, null);
        return n;
    }

    public static Store store() { return STORE; }
    public static void use(Store custom) { STORE = custom; }
    public static void reset() { STORE = new MemoryStore(); }

    public static Object get(String key) { return STORE.get(key); }
    public static Object put(String key, Object val, Integer ttlSeconds) { return STORE.put(key, val, ttlSeconds); }
    public static Object remember(String key, Integer ttlSeconds, Supplier<Object> loader) { return STORE.remember(key, ttlSeconds, loader); }
    public static long increment(String key, long by, Integer ttlSeconds) { return STORE.increment(key, by, ttlSeconds); }
    public static void forget(String key) { STORE.forget(key); }
    public static void flush() { STORE.flush(); }

    public static final class MemoryStore implements Store, Listing {
        private static final class Entry {
            final Object val;
            final Long expMs;
            Entry(Object val, Long expMs) { this.val = val; this.expMs = expMs; }
        }
        private final Map<String, Entry> map = new ConcurrentHashMap<>();

        @Override
        public Object get(String key) {
            Entry e = map.get(key);
            if (e == null) return null;
            if (e.expMs != null && System.currentTimeMillis() > e.expMs) {
                map.remove(key);
                return null;
            }
            return e.val;
        }

        @Override
        public Object put(String key, Object val, Integer ttlSeconds) {
            Long exp = ttlSeconds != null ? System.currentTimeMillis() + ttlSeconds * 1000L : null;
            map.put(key, new Entry(val, exp));
            return val;
        }

        @Override
        public synchronized long increment(String key, long by, Integer ttlSeconds) {
            Object cur = get(key);
            long next = (cur instanceof Number ? ((Number) cur).longValue() : 0L) + by;
            put(key, next, ttlSeconds);
            return next;
        }

        @Override
        public synchronized boolean add(String key, Object value, Integer ttlSeconds) {
            if (get(key) != null) return false;
            put(key, value, ttlSeconds);
            return true;
        }

        @Override
        public synchronized long append(String counter, String prefix, long atLeast, Map<String, Object> entry, int ttlSeconds) {
            return appendTo(this, counter, prefix, atLeast, entry, ttlSeconds);
        }

        @Override public void forget(String key) { map.remove(key); }
        @Override public synchronized void forget(String key, Object value) { if (value.equals(get(key))) map.remove(key); }
        @Override public void flush() { map.keySet().removeIf(key -> !isFrameworkKey(key)); }

        @Override
        public List<Listed> entries(int limit) {
            long now = System.currentTimeMillis();
            List<Listed> out = new ArrayList<>();
            for (Map.Entry<String, Entry> e : new TreeMap<>(map).entrySet()) {
                if (out.size() >= limit) break;
                Entry v = e.getValue();
                if (v.expMs != null && v.expMs < now) continue;
                long bytes;
                try {
                    bytes = LynJson.stringify(v.val).getBytes(StandardCharsets.UTF_8).length;
                } catch (RuntimeException notJson) {
                    bytes = 0; // an object only this process can hold
                }
                out.add(new Listed(e.getKey(), bytes, v.expMs == null ? null : (Long) (v.expMs / 1000L)));
            }
            return out;
        }
    }

    public static final class FileStore implements Store, Listing {
        private final Path dir;

        public FileStore(Path dir) {
            this.dir = dir;
            try { Java8.createPrivateDirectories(dir); } catch (IOException e) { throw new UncheckedIOException(e); }
        }

        private Path fileFor(String key) { return dir.resolve(FileCompiler.sha1Hex(key) + ".cache"); }

        /**
         * What is stored, or null. An entry about tokens that were taken back which is there and can't be read counts:
         * those tokens are refused until the file can be read again, is written anew or is deleted.
         */
        @Override
        public Object get(String key) {
            Object value = read(key);
            if (value == EXPIRED) return null;
            if (value != null || !(key.startsWith("lyn:revoked:") || key.startsWith("lyn:revoked-sub:"))) return value;
            Path p = fileFor(key);
            try {
                Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes.class);
            } catch (NoSuchFileException notThere) {
                return null;
            } catch (IOException e) {
                // in a folder that this user may not enter, say
            }
            System.err.println("[lyn] Tokens are refused, because " + p + " says which were taken back and can't be read");
            return Long.MAX_VALUE; // later than any token was made
        }

        private static final Object EXPIRED = new Object();

        private Object read(String key) {
            Path p = fileFor(key);
            if (!Files.isRegularFile(p)) return null;
            try {
                Map<String, Object> m = LynJson.parseObject(Java8.readString(p));
                if (m.get("exp") instanceof Number && System.currentTimeMillis() > ((Number) m.get("exp")).longValue()) {
                    try { Files.deleteIfExists(p); } catch (IOException e) { /* it may stay, where this user may not delete it */ }
                    return EXPIRED;
                }
                return m.get("val");
            } catch (Exception e) {
                return null;
            }
        }

        @Override
        public Object put(String key, Object val, Integer ttlSeconds) {
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("key", key);
            rec.put("val", val);
            rec.put("exp", ttlSeconds != null ? System.currentTimeMillis() + ttlSeconds * 1000L : null);
            try {
                Path p = fileFor(key);
                Java8.writePrivate(p, LynJson.stringify(rec));
                // The file's time says when it expires, so the sweep below needn't read files that have not
                long until = rec.get("exp") instanceof Number ? ((Number) rec.get("exp")).longValue() : NEVER;
                Files.setLastModifiedTime(p, java.nio.file.attribute.FileTime.fromMillis(until));
            } catch (NoSuchFileException e) {
                // another process replaced or removed it at the same moment
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            sweepExpired();
            return val;
        }

        private static final long NEVER = 4_102_444_800_000L; // the year 2100
        private static final long SWEEP_EVERY_MS = 60_000L;
        private final java.util.concurrent.atomic.AtomicLong nextSweep =
            new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis() + SWEEP_EVERY_MS);

        /** Expired entries nobody reads again (a rate limit per visitor, say) would stay on disk for good. */
        private void sweepExpired() {
            long now = System.currentTimeMillis(), due = nextSweep.get();
            if (now < due || !nextSweep.compareAndSet(due, now + SWEEP_EVERY_MS)) return;
            Java8.withDirectoryLock(dir, () -> { deleteExpired(); return null; });
        }

        /** Deletes the files of expired entries; happens by itself about once a minute while entries are written. */
        public int deleteExpired() {
            long now = System.currentTimeMillis();
            int deleted = 0;
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.cache")) {
                for (Path p : ds) {
                    try {
                        if (Files.getLastModifiedTime(p).toMillis() >= now) continue;
                        Object exp = LynJson.parseObject(Java8.readString(p)).get("exp");
                        if (exp instanceof Number && ((Number) exp).longValue() < now && Files.deleteIfExists(p)) deleted++;
                    } catch (IOException | RuntimeException skip) {
                        // gone already, or not ours
                    }
                }
            } catch (IOException | DirectoryIteratorException ignored) {}
            return deleted;
        }

        /** Entries written by lyn-kotlin 0.7.3 or older don't hold their key, and aren't listed. */
        @Override
        public List<Listed> entries(int limit) {
            long now = System.currentTimeMillis();
            Map<String, Listed> out = new TreeMap<>();
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.cache")) {
                for (Path p : ds) {
                    if (out.size() >= limit) break;
                    try {
                        String json = Java8.readString(p);
                        Map<String, Object> rec = LynJson.parseObject(json);
                        Object exp = rec.get("exp");
                        if (!(rec.get("key") instanceof String) || (exp instanceof Number && ((Number) exp).longValue() < now)) continue;
                        String key = (String) rec.get("key");
                        out.put(key, new Listed(key, LynJson.stringify(rec.get("val")).getBytes(StandardCharsets.UTF_8).length,
                            exp instanceof Number ? (Long) (((Number) exp).longValue() / 1000L) : null));
                    } catch (IOException | RuntimeException gone) {
                        // removed meanwhile, or not ours
                    }
                }
            } catch (IOException | DirectoryIteratorException e) {
                throw new IllegalStateException("Can't list " + dir + ": " + e.getMessage(), e);
            }
            return new ArrayList<>(out.values());
        }

        @Override public boolean shared() { return true; }

        @Override
        public boolean add(String key, Object value, Integer ttlSeconds) {
            return Java8.withDirectoryLock(dir, () -> {
                if (get(key) != null) return false;
                put(key, value, ttlSeconds);
                return true;
            });
        }

        @Override
        public long increment(String key, long by, Integer ttlSeconds) {
            // Several processes share the directory: without the lock two of them read the same value and one count is lost
            return Java8.withDirectoryLock(dir, () -> {
                Object cur = get(key);
                long next = (cur instanceof Number ? ((Number) cur).longValue() : 0L) + by;
                put(key, next, ttlSeconds);
                return next;
            });
        }

        @Override
        public long append(String counter, String prefix, long atLeast, Map<String, Object> entry, int ttlSeconds) {
            return Java8.withDirectoryLock(dir, () -> appendTo(this, counter, prefix, atLeast, entry, ttlSeconds));
        }

        @Override
        public void forget(String key) {
            try { Files.deleteIfExists(fileFor(key)); } catch (IOException ignored) {}
        }

        @Override
        public void forget(String key, Object value) {
            Java8.withDirectoryLock(dir, () -> {
                if (value.equals(get(key))) forget(key);
                return null;
            });
        }

        @Override
        public void flush() {
            try (Stream<Path> stream = Files.list(dir)) {
                stream.filter(p -> p.toString().endsWith(".cache") && !isFrameworkEntry(p)).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            } catch (IOException ignored) {}
        }

        /** (Entries of lyn-kotlin 0.7.3 or older don't hold their key: they go.) */
        private static boolean isFrameworkEntry(Path file) {
            try {
                Object key = LynJson.parseObject(Java8.readString(file)).get("key");
                return key instanceof String && isFrameworkKey((String) key);
            } catch (IOException | RuntimeException unreadable) {
                return false;
            }
        }
    }

    /** Pure-Java TCP RESP2 Redis client — zero Jedis/Lettuce dependencies! */
    public static final class RedisStore implements Store, Listing {
        private final String host, password, prefix;
        private final int port, timeoutMs;

        public RedisStore(String host, int port, String password, String prefix) {
            this.host = host;
            this.port = port;
            this.password = password;
            this.prefix = prefix == null ? "lyn:" : prefix;
            this.timeoutMs = 2000;
        }

        @Override
        public Object get(String key) {
            Object raw = command("GET", prefix + key);
            if (raw == null) return null;
            try { return LynJson.parse(String.valueOf(raw)); }
            catch (Exception e) { return raw; }
        }

        @Override
        public Object put(String key, Object val, Integer ttlSeconds) {
            String enc = LynJson.stringify(val);
            if (ttlSeconds != null && ttlSeconds > 0) command("SETEX", prefix + key, String.valueOf(ttlSeconds), enc);
            else command("SET", prefix + key, enc);
            return val;
        }

        @Override
        public long increment(String key, long by, Integer ttlSeconds) {
            String k = prefix + key;
            Object res = command("INCRBY", k, String.valueOf(by));
            if (ttlSeconds != null && ttlSeconds > 0) command("EXPIRE", k, String.valueOf(ttlSeconds));
            return res instanceof Number ? ((Number) res).longValue() : Long.parseLong(String.valueOf(res));
        }

        @Override public boolean shared() { return true; }

        @Override
        public boolean add(String key, Object value, Integer ttlSeconds) {
            String enc = LynJson.stringify(value);
            Object res = ttlSeconds != null && ttlSeconds > 0
                ? command("SET", prefix + key, enc, "NX", "EX", String.valueOf(ttlSeconds))
                : command("SET", prefix + key, enc, "NX");
            return "OK".equals(res);
        }

        @Override public void forget(String key) { command("DEL", prefix + key); }

        // Redis runs a script in one step: nobody sees or does anything in between
        private static final String FORGET = "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end return 0";
        private static final String APPEND = "local prev = tonumber(redis.call('GET', KEYS[1]) or '0') or 0\n"
            + "local n = math.max(prev + 1, tonumber(ARGV[1]))\n"
            + "local id = string.format('%.0f', n)\n"
            + "redis.call('SETEX', ARGV[2] .. id, ARGV[3], '{\"prev\":' .. string.format('%.0f', prev) .. ',' .. ARGV[4])\n"
            + "redis.call('SET', KEYS[1], id)\n"
            + "return id";

        @Override public void forget(String key, Object value) { command("EVAL", FORGET, "1", prefix + key, LynJson.stringify(value)); }

        @Override
        public long append(String counter, String prefix, long atLeast, Map<String, Object> entry, int ttlSeconds) {
            return Long.parseLong(String.valueOf(command("EVAL", APPEND, "1", this.prefix + counter, String.valueOf(atLeast), this.prefix + prefix,
                String.valueOf(ttlSeconds), LynJson.stringify(entry).substring(1))));
        }

        /**
         * Deletes the keys that start with this store's prefix, but for the framework's own; nothing when the prefix is
         * empty (the server may hold more).
         */
        @Override
        public void flush() {
            if (prefix.isEmpty()) return;
            for (String key : keys(Integer.MAX_VALUE)) if (!isFrameworkKey(key.substring(prefix.length()))) command("DEL", key);
        }

        @Override
        public List<Listed> entries(int limit) {
            long now = System.currentTimeMillis() / 1000L;
            Map<String, Listed> out = new TreeMap<>();
            for (String key : keys(limit)) {
                Object bytes = command("STRLEN", key), ttl = command("TTL", key);
                long left = ttl instanceof Number ? ((Number) ttl).longValue() : -1L;
                if (left == -2L) continue; // expired meanwhile
                String name = key.substring(prefix.length());
                out.put(name, new Listed(name, bytes instanceof Number ? ((Number) bytes).longValue() : 0L, left < 0 ? null : (Long) (now + left)));
            }
            return new ArrayList<>(out.values());
        }

        /** This store's keys, prefix included, with SCAN: it doesn't stop the server as KEYS does. */
        private List<String> keys(int limit) {
            String pattern = prefix.replaceAll("([\\\\*?\\[\\]])", "\\\\$1") + "*";
            Set<String> out = new LinkedHashSet<>();
            String cursor = "0";
            for (int round = 0; round < 100_000; round++) {
                Object page = command("SCAN", cursor, "MATCH", pattern, "COUNT", "500");
                if (!(page instanceof List<?>) || ((List<?>) page).size() < 2) break;
                if (((List<?>) page).get(1) instanceof List<?>) {
                    for (Object k : (List<?>) ((List<?>) page).get(1)) {
                        if (String.valueOf(k).startsWith(prefix) && out.size() < limit) out.add(String.valueOf(k));
                    }
                }
                cursor = String.valueOf(((List<?>) page).get(0));
                if (cursor.equals("0") || out.size() >= limit) break;
            }
            return new ArrayList<>(out);
        }

        public Object command(String... parts) {
            try (Socket sock = new Socket()) {
                sock.connect(new java.net.InetSocketAddress(host, port), timeoutMs);
                sock.setSoTimeout(timeoutMs);
                OutputStream out = sock.getOutputStream();
                BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
                if (password != null && !password.isEmpty()) {
                    sendResp(out, new String[] { "AUTH", password });
                    readResp(in, 0);
                }
                sendResp(out, parts);
                return readResp(in, 0);
            } catch (IOException | NumberFormatException e) {
                throw new RuntimeException("Redis command failed: " + e.getMessage(), e);
            }
        }

        private static void sendResp(OutputStream out, String[] args) throws IOException {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            buf.write(("*" + args.length + "\r\n").getBytes(StandardCharsets.UTF_8));
            for (String a : args) {
                byte[] b = a.getBytes(StandardCharsets.UTF_8);
                buf.write(("$" + b.length + "\r\n").getBytes(StandardCharsets.UTF_8));
                buf.write(b);
                buf.write("\r\n".getBytes(StandardCharsets.UTF_8));
            }
            out.write(buf.toByteArray());
            out.flush();
        }

        /** Redis's own limit for one value; nothing this client sends makes a reply nest deeper than a few levels. */
        private static final int MAX_BULK = 512 * 1024 * 1024, MAX_DEPTH = 32, MAX_LINE = 64 * 1024;

        private static Object readResp(BufferedInputStream in, int depth) throws IOException {
            if (depth > MAX_DEPTH) throw new IOException("reply nested too deeply");
            String line = readLine(in);
            if (line.isEmpty()) {
                if (depth > 0) throw new EOFException("connection closed inside a reply");
                return null;
            }
            char p = line.charAt(0);
            String body = line.substring(1);
            switch (p) {
                case '+': return body;
                case '-': throw new RuntimeException("Redis error: " + body);
                case ':': return Long.parseLong(body);
                case '$': {
                    int len = Integer.parseInt(body);
                    if (len < 0) return null;
                    if (len > MAX_BULK) throw new IOException("reply of " + len + " bytes exceeds the limit");
                    // Read as it arrives: a length is only a claim until the bytes are there
                    ByteArrayOutputStream data = new ByteArrayOutputStream(Math.min(len, 8192));
                    byte[] buf = new byte[8192];
                    for (int left = len; left > 0; ) {
                        int n = in.read(buf, 0, Math.min(buf.length, left));
                        if (n < 0) throw new EOFException("connection closed inside a reply");
                        data.write(buf, 0, n);
                        left -= n;
                    }
                    Java8.readNBytes(in, 2);
                    return new String(data.toByteArray(), StandardCharsets.UTF_8);
                }
                case '*': {
                    int cnt = Integer.parseInt(body);
                    if (cnt < 0) return null;
                    List<Object> list = new ArrayList<>(Math.min(cnt, 1024));
                    for (int i = 0; i < cnt; i++) list.add(readResp(in, depth + 1));
                    return list;
                }
                default: return body;
            }
        }

        private static String readLine(BufferedInputStream in) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\r') { in.read(); break; }
                if (out.size() >= MAX_LINE) throw new IOException("reply line too long");
                out.write(b);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
