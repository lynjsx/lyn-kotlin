package dev.lyn.storage;

import dev.lyn.util.Java8;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Zero-dependency Storage: LocalDisk + AWS S3 / Cloudflare R2 / MinIO SigV4 S3Disk (Java 8+). */
public final class LynStorage {
    public interface Disk {
        String put(String key, byte[] content);
        byte[] get(String key);
        boolean exists(String key);
        boolean delete(String key);
        default String put(String key, String content) { return put(key, content.getBytes(StandardCharsets.UTF_8)); }

        /** Keys under prefix, sorted. */
        default List<String> list(String prefix) {
            throw new UnsupportedOperationException(getClass().getSimpleName() + " can't list keys");
        }

        /** Reads a key as a stream (null when missing); LocalDisk streams from the file. */
        default InputStream stream(String key) {
            byte[] b = get(key);
            return b == null ? null : new ByteArrayInputStream(b);
        }

        default boolean copy(String from, String to) {
            byte[] b = get(from);
            if (b == null) return false;
            put(to, b);
            return true;
        }

        default boolean move(String from, String to) {
            return copy(from, to) && delete(from);
        }
    }

    /**
     * A link to a file on a registered disk that works until it expires, for anyone holding it: LynApp serves it at
     * /_lyn/storage/{disk}?key=... after checking the HMAC (LynAuth's secret) and the expiry. It downloads as an
     * attachment, never rendered by the browser on this origin.
     */
    public static String signedUrl(String diskName, String key, long expiresSeconds) {
        disk(diskName); // must exist
        String clean = key.replace('\\', '/').replaceAll("^/+", "");
        long exp = System.currentTimeMillis() / 1000L + Math.max(1, expiresSeconds);
        try {
            return "/_lyn/storage/" + URLEncoder.encode(diskName, "UTF-8") + "?key=" + URLEncoder.encode(clean, "UTF-8")
                + "&expires=" + exp + "&signature=" + signature(diskName, clean, exp);
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String signature(String diskName, String key, long exp) {
        return dev.lyn.auth.LynAuth.hmacHex("storage\n" + diskName + "\n" + key + "\n" + exp, dev.lyn.auth.LynAuth.secret());
    }

    /** Checks a link signedUrl made: true when the signature matches and it hasn't expired. */
    public static boolean verifySignedUrl(String diskName, String key, String expires, String sig) {
        if (diskName == null || key == null || expires == null || sig == null) return false;
        long exp;
        try { exp = Long.parseLong(expires); } catch (NumberFormatException e) { return false; }
        if (System.currentTimeMillis() / 1000L > exp) return false;
        return dev.lyn.auth.LynAuth.secureCompare(signature(diskName, key, exp), sig);
    }

    private static final Map<String, Disk> DISKS = new ConcurrentHashMap<>();

    private LynStorage() {}

    public static Disk register(String name, Disk disk) { DISKS.put(name, disk); return disk; }
    public static Disk disk(String name) {
        Disk d = DISKS.get(name);
        if (d == null) throw new IllegalStateException("Storage disk '" + name + "' not registered");
        return d;
    }
    public static void reset() { DISKS.clear(); }

    public static final class LocalDisk implements Disk {
        private final Path root;
        private final String publicPrefix;

        public LocalDisk(Path root, String publicPrefix) {
            this.root = root.toAbsolutePath().normalize();
            this.publicPrefix = (publicPrefix == null ? "/uploads" : publicPrefix).replaceAll("/+$", "");
            try { Files.createDirectories(this.root); } catch (IOException e) { throw new UncheckedIOException(e); }
        }

        private Path safePath(String key) {
            String clean = key.replace('\\', '/').replaceAll("^/+", "");
            for (String seg : clean.split("/")) {
                if (seg.equals("..")) throw new IllegalArgumentException("Path traversal not allowed");
            }
            Path full = root.resolve(clean).normalize();
            if (!full.startsWith(root)) throw new IllegalArgumentException("Path escapes storage root");
            // Symlinks inside the root must not lead outside it: check the real path of the deepest existing part
            try {
                Path realRoot = root.toRealPath();
                if (!full.equals(root) && Files.isSymbolicLink(full)) throw new IllegalArgumentException("Path is a symbolic link");
                Path existing = full;
                while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) existing = existing.getParent();
                if (existing != null && !existing.toRealPath().startsWith(realRoot)) {
                    throw new IllegalArgumentException("Path escapes storage root");
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return full;
        }

        @Override
        public String put(String key, byte[] content) {
            Path p = safePath(key);
            try {
                if (p.getParent() != null) Files.createDirectories(p.getParent());
                Files.write(p, content);
                return key;
            } catch (IOException e) { throw new UncheckedIOException(e); }
        }

        @Override
        public byte[] get(String key) {
            Path p = safePath(key);
            if (!Files.isRegularFile(p)) return null;
            try { return Files.readAllBytes(p); } catch (IOException e) { throw new UncheckedIOException(e); }
        }

        @Override public boolean exists(String key) { return Files.isRegularFile(safePath(key)); }

        @Override
        public boolean delete(String key) {
            try { return Files.deleteIfExists(safePath(key)); } catch (IOException e) { return false; }
        }

        @Override
        public InputStream stream(String key) {
            Path p = safePath(key);
            if (!Files.isRegularFile(p)) return null;
            try { return Files.newInputStream(p); } catch (IOException e) { throw new UncheckedIOException(e); }
        }

        @Override
        public boolean move(String from, String to) {
            Path a = safePath(from), b = safePath(to);
            if (!Files.isRegularFile(a)) return false;
            try {
                if (b.getParent() != null) Files.createDirectories(b.getParent());
                Files.move(a, b, StandardCopyOption.REPLACE_EXISTING);
                return true;
            } catch (IOException e) { throw new UncheckedIOException(e); }
        }

        @Override
        public List<String> list(String prefix) {
            Path base = safePath(prefix == null ? "" : prefix);
            if (!Files.isDirectory(base)) return Collections.emptyList();
            try (Stream<Path> s = Files.walk(base)) {
                return s.filter(Files::isRegularFile)
                        .map(p -> root.relativize(p).toString().replace('\\', '/'))
                        .sorted()
                        .collect(Collectors.toList());
            } catch (IOException e) { return Collections.emptyList(); }
        }

        public String url(String key) {
            return publicPrefix + "/" + key.replaceAll("^/+", "");
        }
    }

    /** Pure-Java AWS Signature V4 S3 / Cloudflare R2 / MinIO client using HttpURLConnection (Java 8+, zero AWS SDK JAR!). */
    public static final class S3Disk implements Disk {
        private static final DateTimeFormatter AMZ_FMT = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
        private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);

        private final String bucket, region, endpoint, accessKey, secretKey;

        public S3Disk(String bucket, String region, String endpoint, String accessKey, String secretKey) {
            this.bucket = bucket;
            this.region = region == null ? "auto" : region;
            this.endpoint = (endpoint != null && !Java8.isBlank(endpoint) ? endpoint : "https://" + bucket + ".s3." + this.region + ".amazonaws.com").replaceAll("/+$", "");
            this.accessKey = accessKey;
            this.secretKey = secretKey;
        }

        public String signedUrl(String key, String method, int expiresSeconds) {
            return signedUrl(key, method, expiresSeconds, Instant.now());
        }

        public String signedUrl(String key, String method, int expiresSeconds, Instant now) {
            String amzDate = AMZ_FMT.format(now);
            String dateStamp = DATE_FMT.format(now);
            String scope = dateStamp + "/" + region + "/s3/aws4_request";
            String fullUrl = endpoint + "/" + encodeKey(key);
            URI uri = URI.create(fullUrl);
            String host = uri.getPort() > 0 ? uri.getHost() + ":" + uri.getPort() : uri.getHost();

            TreeMap<String, String> q = new TreeMap<>();
            q.put("X-Amz-Algorithm", "AWS4-HMAC-SHA256");
            q.put("X-Amz-Credential", accessKey + "/" + scope);
            q.put("X-Amz-Date", amzDate);
            q.put("X-Amz-Expires", String.valueOf(expiresSeconds));
            q.put("X-Amz-SignedHeaders", "host");

            List<String> pairs = new ArrayList<>();
            for (Map.Entry<String, String> e : q.entrySet()) pairs.add(uriEncode(e.getKey()) + "=" + uriEncode(e.getValue()));
            String canonQs = String.join("&", pairs);
            String canonReq = String.join("\n", method.toUpperCase(Locale.ROOT), uri.getRawPath(), canonQs, "host:" + host + "\n", "host", "UNSIGNED-PAYLOAD");
            String sts = String.join("\n", "AWS4-HMAC-SHA256", amzDate, scope, sha256Hex(canonReq));
            String sig = hex(hmacSha256(signingKey(dateStamp), sts));
            return fullUrl + "?" + canonQs + "&X-Amz-Signature=" + sig;
        }

        @Override
        public String put(String key, byte[] content) {
            try {
                Java8.HttpResult res = Java8.httpRequest("PUT", signedUrl(key, "PUT", 300), Collections.<String, String>emptyMap(), content, 15000);
                if (res.status < 200 || res.status >= 300) throw new RuntimeException("S3 PUT failed: HTTP " + res.status);
                return key;
            } catch (RuntimeException re) { throw re; }
            catch (Exception e) { throw new RuntimeException(e); }
        }

        @Override
        public byte[] get(String key) {
            try {
                Java8.HttpResult res = Java8.httpRequest("GET", signedUrl(key, "GET", 300), Collections.<String, String>emptyMap(), null, 15000);
                if (res.status == 404) return null;
                if (res.status < 200 || res.status >= 300) throw new RuntimeException("S3 GET failed: HTTP " + res.status);
                return res.body;
            } catch (RuntimeException re) { throw re; }
            catch (Exception e) { throw new RuntimeException(e); }
        }

        @Override public boolean exists(String key) { return get(key) != null; }

        @Override
        public boolean delete(String key) {
            try {
                Java8.HttpResult res = Java8.httpRequest("DELETE", signedUrl(key, "DELETE", 300), Collections.<String, String>emptyMap(), null, 15000);
                return (res.status >= 200 && res.status < 300) || res.status == 404;
            } catch (Exception e) { return false; }
        }

        private byte[] signingKey(String dateStamp) {
            byte[] kDate = hmacSha256(("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8), dateStamp);
            byte[] kRegion = hmacSha256(kDate, region);
            byte[] kService = hmacSha256(kRegion, "s3");
            return hmacSha256(kService, "aws4_request");
        }

        private static byte[] hmacSha256(byte[] key, String data) {
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(key, "HmacSHA256"));
                return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            } catch (Exception e) { throw new RuntimeException(e); }
        }

        private static String sha256Hex(String s) {
            try {
                return hex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
            } catch (Exception e) { throw new RuntimeException(e); }
        }

        private static String hex(byte[] b) {
            StringBuilder sb = new StringBuilder(b.length * 2);
            for (byte x : b) sb.append(String.format("%02x", x));
            return sb.toString();
        }

        private static String encodeKey(String key) {
            if (key == null) throw new IllegalArgumentException("Storage key is required");
            String[] segs = key.replaceAll("^/+", "").split("/");
            List<String> enc = new ArrayList<>(segs.length);
            for (String seg : segs) {
                // "." / ".." would be resolved by the endpoint (another prefix, or another bucket on path-style
                // endpoints); control characters have no business in a key
                if (seg.equals(".") || seg.equals("..")) throw new IllegalArgumentException("Path traversal not allowed in storage key");
                for (int i = 0; i < seg.length(); i++) {
                    if (seg.charAt(i) < 0x20 || seg.charAt(i) == 0x7f) throw new IllegalArgumentException("Control character in storage key");
                }
                enc.add(uriEncode(seg));
            }
            return String.join("/", enc);
        }

        private static String uriEncode(String s) {
            try {
                return URLEncoder.encode(s, "UTF-8").replace("+", "%20").replace("%7E", "~");
            } catch (UnsupportedEncodingException e) {
                throw new RuntimeException(e);
            }
        }
    }
}
