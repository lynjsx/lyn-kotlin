package dev.lyn.util;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Zero-dependency Java 8 compatibility utilities (replacing Java 9-17 stdlib additions:
 * Files.readString/writeString, InputStream.readAllBytes/readNBytes, List.of, Map.of,
 * String.isBlank/repeat, and java.net.http.HttpClient).
 */
public final class Java8 {
    private Java8() {}

    public static String readString(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    public static void writeString(Path path, String content) throws IOException {
        Files.write(path, content.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Writes a file only its owner can read (0600 where the file system has POSIX permissions): queue payloads,
     * cache entries and other data the framework persists may hold personal data or tokens.
     */
    public static void writePrivate(Path path, String content) throws IOException {
        // Written next to the target and renamed over it: never readable by others for a moment (the umask's 0644
        // until the chmod), and a reader in another process sees the old or the new content, not half of it
        Path dir = path.toAbsolutePath().getParent();
        Path tmp = Files.createTempFile(dir, ".lyn-", ".tmp"); // 0600
        try {
            Files.write(tmp, content.getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp, path, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** Creates a directory (and parents) only its owner can enter (0700 on POSIX file systems). */
    public static void createPrivateDirectories(Path dir) throws IOException {
        boolean existed = Files.isDirectory(dir);
        Files.createDirectories(dir);
        if (!existed) restrict(dir, "rwx------");
    }

    private static final Object DIR_LOCK = new Object();
    private static final ThreadLocal<Set<Path>> DIRS_HELD = ThreadLocal.withInitial(HashSet::new);

    /**
     * Runs {@code body} while holding an exclusive lock on {@code dir} (its {@code .lyn.lock} file), against other
     * threads and other processes: what makes "read, decide, write" on shared files atomic. On a file system without
     * locks (some network mounts) only this JVM's threads are kept apart.
     */
    public static <T> T withDirectoryLock(Path dir, java.util.function.Supplier<T> body) {
        Path key = dir.toAbsolutePath().normalize();
        if (DIRS_HELD.get().contains(key)) return body.get(); // this thread has it already
        synchronized (DIR_LOCK) {
            java.nio.channels.FileChannel ch = null;
            DIRS_HELD.get().add(key);
            try {
                try {
                    ch = java.nio.channels.FileChannel.open(dir.resolve(".lyn.lock"),
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
                    ch.lock();
                } catch (IOException | RuntimeException noLocksHere) {
                    // see above
                }
                return body.get();
            } finally {
                DIRS_HELD.get().remove(key);
                if (ch != null) try { ch.close(); } catch (IOException ignored) {}
            }
        }
    }

    private static void restrict(Path p, String perms) {
        try {
            if (Files.getFileStore(p).supportsFileAttributeView(java.nio.file.attribute.PosixFileAttributeView.class)) {
                Files.setPosixFilePermissions(p, java.nio.file.attribute.PosixFilePermissions.fromString(perms));
            }
        } catch (IOException | UnsupportedOperationException ignored) {
            // Windows / non-POSIX volumes: the directory's ACLs apply
        }
    }

    public static byte[] readAllBytes(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /** Thrown by {@link #readAllBytes(InputStream, long)} when the stream exceeds the limit. */
    public static final class TooLargeException extends IOException {
        public TooLargeException(long limit) { super("Body exceeds " + limit + " bytes"); }
    }

    /** Reads at most {@code limit} bytes (limit <= 0: unlimited); throws TooLargeException beyond it. */
    public static byte[] readAllBytes(InputStream in, long limit) throws IOException {
        if (limit <= 0) return readAllBytes(in);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > limit) throw new TooLargeException(limit);
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    public static byte[] readNBytes(InputStream in, int len) throws IOException {
        if (len <= 0) return new byte[0];
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) return Arrays.copyOf(buf, off);
            off += n;
        }
        return buf;
    }

    public static boolean isBlank(String s) {
        if (s == null || s.isEmpty()) return true;
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isWhitespace(s.charAt(i))) return false;
        }
        return true;
    }

    public static String repeat(String s, int count) {
        if (count <= 0 || s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length() * count);
        for (int i = 0; i < count; i++) sb.append(s);
        return sb.toString();
    }

    @SafeVarargs
    public static <T> List<T> listOf(T... items) {
        if (items == null || items.length == 0) return Collections.emptyList();
        return Collections.unmodifiableList(Arrays.asList(items));
    }

    @SafeVarargs
    public static <T> Set<T> setOf(T... items) {
        if (items == null || items.length == 0) return Collections.emptySet();
        return Collections.unmodifiableSet(new LinkedHashSet<T>(Arrays.asList(items)));
    }

    public static <K, V> Map<K, V> mapOf() {
        return Collections.emptyMap();
    }

    public static <K, V> Map<K, V> mapOf(K k1, V v1) {
        Map<K, V> m = new LinkedHashMap<K, V>();
        m.put(k1, v1);
        return Collections.unmodifiableMap(m);
    }

    public static <K, V> Map<K, V> mapOf(K k1, V v1, K k2, V v2) {
        Map<K, V> m = new LinkedHashMap<K, V>();
        m.put(k1, v1); m.put(k2, v2);
        return Collections.unmodifiableMap(m);
    }

    public static <K, V> Map<K, V> mapOf(K k1, V v1, K k2, V v2, K k3, V v3) {
        Map<K, V> m = new LinkedHashMap<K, V>();
        m.put(k1, v1); m.put(k2, v2); m.put(k3, v3);
        return Collections.unmodifiableMap(m);
    }

    public static <K, V> Map<K, V> mapOf(K k1, V v1, K k2, V v2, K k3, V v3, K k4, V v4) {
        Map<K, V> m = new LinkedHashMap<K, V>();
        m.put(k1, v1); m.put(k2, v2); m.put(k3, v3); m.put(k4, v4);
        return Collections.unmodifiableMap(m);
    }

    public static <K, V> Map<K, V> mapOf(K k1, V v1, K k2, V v2, K k3, V v3, K k4, V v4, K k5, V v5) {
        Map<K, V> m = new LinkedHashMap<K, V>();
        m.put(k1, v1); m.put(k2, v2); m.put(k3, v3); m.put(k4, v4); m.put(k5, v5);
        return Collections.unmodifiableMap(m);
    }

    public static Map<String, Object> linkedMap(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        if (kv != null) {
            for (int i = 0; i + 1 < kv.length; i += 2) {
                m.put(String.valueOf(kv[i]), kv[i + 1]);
            }
        }
        return m;
    }

    public static Map<String, String> stringMap(String... kv) {
        Map<String, String> m = new LinkedHashMap<String, String>();
        if (kv != null) {
            for (int i = 0; i + 1 < kv.length; i += 2) {
                m.put(kv[i], kv[i + 1]);
            }
        }
        return Collections.unmodifiableMap(m);
    }

    public static final class HttpResult {
        public final int status;
        public final byte[] body;
        public final Map<String, List<String>> headers;

        public HttpResult(int status, byte[] body, Map<String, List<String>> headers) {
            this.status = status;
            this.body = body != null ? body : new byte[0];
            this.headers = headers != null ? headers : Collections.<String, List<String>>emptyMap();
        }

        public String bodyString() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    /** Java 8 zero-dep HTTP client over java.net.HttpURLConnection. */
    public static HttpResult httpRequest(String method, String urlStr, Map<String, String> headers,
                                         byte[] body, int timeoutMs) throws IOException {
        return httpRequest(method, urlStr, headers, body, timeoutMs, MAX_RESPONSE_BYTES);
    }

    /** Largest response body read into memory unless the caller says otherwise ({@code -Dlyn.http.maxResponseBytes}). */
    public static final long MAX_RESPONSE_BYTES = Long.getLong("lyn.http.maxResponseBytes", 256L * 1024 * 1024);

    /** httpRequest that gives up (TooLargeException) once the response body exceeds {@code maxResponseBytes}. */
    public static HttpResult httpRequest(String method, String urlStr, Map<String, String> headers,
                                         byte[] body, int timeoutMs, long maxResponseBytes) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod(method);
        // A redirect would re-send signed/credentialed requests somewhere the caller didn't choose
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(timeoutMs > 0 ? timeoutMs : 15000);
        conn.setReadTimeout(timeoutMs > 0 ? timeoutMs : 15000);
        conn.setUseCaches(false);
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
        }
        if (body != null && body.length > 0 && !method.equals("GET") && !method.equals("HEAD")) {
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(body.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body);
            }
        }
        int status = conn.getResponseCode();
        InputStream stream = (status >= 400) ? conn.getErrorStream() : conn.getInputStream();
        byte[] respBytes;
        try {
            respBytes = stream != null ? readAllBytes(stream, maxResponseBytes) : new byte[0];
        } catch (TooLargeException e) {
            conn.disconnect(); // close() would read the rest to reuse the connection
            throw e;
        }
        if (stream != null) stream.close();
        Map<String, List<String>> respHdrs = conn.getHeaderFields();
        conn.disconnect();
        return new HttpResult(status, respBytes, respHdrs);
    }

    /** Returns true when running on JDK 9+ (where javac supports --release). */
    public static boolean isJava9OrHigher() {
        String v = System.getProperty("java.specification.version", "1.8");
        return !v.startsWith("1.");
    }
}
