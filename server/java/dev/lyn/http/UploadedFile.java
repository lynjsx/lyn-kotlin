package dev.lyn.http;

import dev.lyn.json.LynJson;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

public final class UploadedFile implements LynJson.ToJson {
    public final String field;
    public final String filename;
    public final String contentType;
    public final byte[] bytes;

    public UploadedFile(String field, String filename, String contentType, byte[] bytes) {
        this.field = field == null ? "file" : field;
        this.filename = filename == null ? "upload.bin" : filename;
        this.contentType = contentType == null ? "application/octet-stream" : contentType;
        this.bytes = bytes == null ? new byte[0] : bytes;
    }

    public int size() { return bytes.length; }

    /** Decodes the uploaded bytes as UTF-8 text (convenient for CSV, JSON, or plain-text uploads). */
    public String text() { return new String(bytes, java.nio.charset.StandardCharsets.UTF_8); }

    public Path saveTo(Path dest) throws IOException {
        if (dest.getParent() != null) Files.createDirectories(dest.getParent());
        Files.write(dest, bytes);
        return dest;
    }

    /**
     * The client filename reduced to a safe basename: no directories, no control characters, no leading dots,
     * at most 200 characters, never empty. Use this (not {@link #filename}) whenever the name touches a path.
     */
    public String safeFilename() {
        String n = filename.replace('\\', '/');
        int slash = n.lastIndexOf('/');
        if (slash >= 0) n = n.substring(slash + 1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n.length(); i++) {
            char c = n.charAt(i);
            if (c < 0x20 || c == 0x7f || c == ':' || c == '*' || c == '?' || c == '"' || c == '<' || c == '>' || c == '|') continue;
            sb.append(c);
        }
        String out = sb.toString().trim();
        int dots = 0;
        while (dots < out.length() && out.charAt(dots) == '.') dots++;
        out = out.substring(dots);
        if (out.length() > 200) {
            int dot = out.lastIndexOf('.');
            String ext = dot > 0 && out.length() - dot <= 16 ? out.substring(dot) : "";
            int end = 200 - ext.length();
            if (Character.isHighSurrogate(out.charAt(end - 1))) end--;
            out = out.substring(0, end) + ext;
        }
        return out.isEmpty() ? "upload.bin" : out;
    }

    /** Saves into {@code dir} under {@link #safeFilename()}, refusing anything that would land outside it. */
    public Path saveInto(Path dir) throws IOException {
        Path base = dir.toAbsolutePath().normalize();
        Path dest = base.resolve(safeFilename()).normalize();
        if (!dest.startsWith(base) || dest.equals(base)) throw new IOException("Upload path escapes " + base);
        return saveTo(dest);
    }

    private static final java.security.SecureRandom RNG = new java.security.SecureRandom();

    /** Types that run script when a browser opens them from your origin: only accepted when allowed by exact name. */
    public static final Set<String> ACTIVE_TYPES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "text/html", "image/svg+xml", "application/xhtml+xml", "text/xml", "application/xml")));

    private static final Map<String, String> EXT = new HashMap<>();
    static {
        EXT.put("image/png", ".png"); EXT.put("image/jpeg", ".jpg"); EXT.put("image/gif", ".gif");
        EXT.put("image/webp", ".webp"); EXT.put("application/pdf", ".pdf"); EXT.put("application/zip", ".zip");
        EXT.put("video/mp4", ".mp4"); EXT.put("text/plain", ".txt"); EXT.put("text/html", ".html");
        EXT.put("image/svg+xml", ".svg"); EXT.put("application/xml", ".xml");
    }

    /**
     * The type the bytes actually are (magic numbers), independent of the client's claim: image/png, image/jpeg,
     * image/gif, image/webp, application/pdf, application/zip, video/mp4, image/svg+xml, text/html,
     * application/xml, text/plain, or application/octet-stream.
     */
    public String detectedType() {
        byte[] b = bytes;
        if (startsWith(b, 0, 0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a)) return "image/png";
        if (startsWith(b, 0, 0xff, 0xd8, 0xff)) return "image/jpeg";
        if (startsWith(b, 0, 'G', 'I', 'F', '8')) return "image/gif";
        if (startsWith(b, 0, 'R', 'I', 'F', 'F') && startsWith(b, 8, 'W', 'E', 'B', 'P')) return "image/webp";
        if (startsWith(b, 0, '%', 'P', 'D', 'F', '-')) return "application/pdf";
        if (startsWith(b, 0, 'P', 'K', 3, 4) || startsWith(b, 0, 'P', 'K', 5, 6)) return "application/zip";
        if (startsWith(b, 4, 'f', 't', 'y', 'p')) return "video/mp4";
        int n = Math.min(b.length, 4096);
        String head = new String(b, 0, n, java.nio.charset.StandardCharsets.ISO_8859_1);
        for (int i = 0; i < n; i++) {
            int c = b[i] & 0xff;
            if (c < 0x09 || (c > 0x0d && c < 0x20 && c != 0x1b)) return "application/octet-stream";
        }
        String lower = head.toLowerCase(Locale.ROOT);
        if (lower.contains("<svg")) return "image/svg+xml";
        if (lower.matches("(?s).*<(?:!doctype html|html|head|body|script|iframe|object|embed|img|a |style|meta|link|form|div|table|title)\\b.*")) return "text/html";
        if (lower.trim().startsWith("<?xml")) return "application/xml";
        return "text/plain";
    }

    private static boolean startsWith(byte[] b, int off, int... sig) {
        if (b.length < off + sig.length) return false;
        for (int i = 0; i < sig.length; i++) if ((b[off + i] & 0xff) != sig[i]) return false;
        return true;
    }

    /** A random file name (32 hex characters) with the extension of {@link #detectedType()}: safe to store and serve. */
    public String safeName() {
        byte[] r = new byte[16];
        RNG.nextBytes(r);
        StringBuilder sb = new StringBuilder();
        for (byte x : r) sb.append(Character.forDigit((x >> 4) & 0xf, 16)).append(Character.forDigit(x & 0xf, 16));
        return sb + EXT.getOrDefault(detectedType(), ".bin");
    }

    /**
     * Checks size and type against an allow-list (e.g. {@code validate(5_000_000, "image/png", "image/jpeg")} or
     * {@code "image/*"}): both the client's declared type and {@link #detectedType()} must be allowed, so a script
     * named avatar.png is refused. HTML, SVG and XML pass only when listed by exact name. Throws a 422
     * ValidationError naming the field.
     */
    public UploadedFile validate(long maxBytes, String... allowedTypes) {
        if (maxBytes > 0 && bytes.length > maxBytes) fail("is larger than " + maxBytes + " bytes");
        if (allowedTypes != null && allowedTypes.length > 0) {
            String declared = contentType.split(";")[0].trim().toLowerCase(Locale.ROOT);
            String detected = detectedType();
            if (!typeAllowed(declared, allowedTypes)) fail("type " + declared + " is not allowed");
            boolean detectedOk = typeAllowed(detected, allowedTypes)
                // Plain text and unknown binary can't run script: accept them for a declared non-active type
                || ((detected.equals("text/plain") || detected.equals("application/octet-stream"))
                    && !declared.startsWith("image/") && !ACTIVE_TYPES.contains(declared));
            if (!detectedOk) fail("content is " + detected + ", which is not allowed");
        }
        return this;
    }

    private static boolean typeAllowed(String type, String[] allowed) {
        for (String a : allowed) {
            String t = a.trim().toLowerCase(Locale.ROOT);
            if (t.equals(type)) return true;
            if (t.endsWith("/*") && type.startsWith(t.substring(0, t.length() - 1)) && !ACTIVE_TYPES.contains(type)) return true;
        }
        return false;
    }

    private void fail(String why) {
        Map<String, Object> errors = new LinkedHashMap<>();
        errors.put(field, Collections.singletonList("The " + field + " " + why + "."));
        throw new dev.lyn.LynErrors.ValidationError("Invalid upload: " + field + " " + why, errors);
    }

    @Override
    public Object toJsonValue() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("field", field);
        m.put("filename", filename);
        m.put("content_type", contentType);
        m.put("size", size());
        return m;
    }
}
