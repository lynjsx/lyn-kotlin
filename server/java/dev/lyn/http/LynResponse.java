package dev.lyn.http;

import dev.lyn.json.LynJson;
import dev.lyn.util.Java8;

import java.nio.charset.StandardCharsets;
import java.util.*;

public final class LynResponse {
    public final int status;
    public final Map<String, String> headers = new LinkedHashMap<>();
    public final byte[] bodyBytes;

    public LynResponse(int status, Map<String, String> headers, byte[] bodyBytes) {
        this.status = status;
        if (headers != null) this.headers.putAll(headers);
        this.bodyBytes = bodyBytes == null ? new byte[0] : bodyBytes;
    }

    public static LynResponse html(String html) { return html(html, 200, Collections.<String, String>emptyMap()); }
    public static LynResponse html(String html, int status, Map<String, String> extra) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Content-Type", "text/html; charset=utf-8");
        if (extra != null) h.putAll(extra);
        return new LynResponse(status, h, (html == null ? "" : html).getBytes(StandardCharsets.UTF_8));
    }

    public static LynResponse json(Object data) { return json(data, 200, Collections.<String, String>emptyMap()); }
    public static LynResponse json(Object data, int status) { return json(data, status, Collections.<String, String>emptyMap()); }
    public static LynResponse json(Object data, int status, Map<String, String> extra) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Content-Type", "application/json; charset=utf-8");
        if (extra != null) h.putAll(extra);
        return new LynResponse(status, h, LynJson.stringify(data).getBytes(StandardCharsets.UTF_8));
    }

    public static LynResponse text(String txt, int status) {
        return new LynResponse(status, Java8.mapOf("Content-Type", "text/plain; charset=utf-8"),
            (txt == null ? "" : txt).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Redirects to {@code location} as given, another site included. For a destination the visitor supplied
     * (a {@code ?next=}), use {@link #redirectLocal}.
     */
    public static LynResponse redirect(String location, int status) {
        return new LynResponse(status, Java8.mapOf("Location", location), new byte[0]);
    }

    /**
     * Redirects to {@code location} only when it is a path on this site ({@code /dashboard?tab=2}); an absolute URL,
     * {@code //host}, {@code /\\host}, {@code javascript:} or control characters send {@code fallback} instead, so a
     * user-supplied {@code next} can't be an open redirect. The same check as {@code Page.redirectLocal}.
     */
    public static LynResponse redirectLocal(String location, String fallback, int status) {
        return redirect(dev.lyn.runtime.Page.isLocalPath(location) ? location : (fallback == null ? "/" : fallback), status);
    }

    public static LynResponse redirectLocal(String location, int status) { return redirectLocal(location, "/", status); }

    public static LynResponse redirectLocal(String location) { return redirectLocal(location, "/", 302); }

    public String body() { return new String(bodyBytes, StandardCharsets.UTF_8); }
    public String bodyString() { return body(); }

    private static final java.util.regex.Pattern HEADER_TOKEN = java.util.regex.Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");

    /**
     * Without CR, LF and NUL, so a header value can never split the response. A character beyond Latin-1 becomes its
     * percent-encoded UTF-8: a server writes one byte for each character, and U+010A would be a line break.
     */
    public static String sanitizeHeaderValue(String v) { return v == null ? "" : encoded(v, 0, 0xff, true); }

    /** The value of a header as it is sent. An address goes out in ASCII: {@code /č} as {@code /%C4%8D}. */
    private static String headerValue(String name, String v) {
        // (Nothing is dropped from an address: "/", a line break and "/other.example" would become another site's)
        return name.equalsIgnoreCase("Location") && v != null ? encoded(v.trim(), 0x20, 0x7e, false) : sanitizeHeaderValue(v);
    }

    /** Percent-encodes the characters up to {@code above} and those beyond {@code to}, but for CR, LF and NUL that are dropped. */
    private static String encoded(String v, int above, int to, boolean drop) {
        StringBuilder sb = null;
        for (int i = 0, c; i < v.length(); i += Character.charCount(c)) {
            c = v.codePointAt(i);
            boolean gone = drop && (c == '\r' || c == '\n' || c == '\0');
            boolean kept = !gone && (drop || c > above) && c <= to;
            if (sb == null && !kept) sb = new StringBuilder(v.length() + 16).append(v, 0, i);
            if (sb == null || gone) continue;
            if (kept) {
                sb.append((char) c);
            } else {
                String one = c >= 0xd800 && c <= 0xdfff ? "\ufffd" : new String(Character.toChars(c)); // (half a pair is no character)
                for (byte b : one.getBytes(StandardCharsets.UTF_8)) sb.append(String.format("%%%02X", b));
            }
        }
        return sb == null ? v : sb.toString();
    }

    public static boolean isValidHeaderName(String name) {
        return name != null && HEADER_TOKEN.matcher(name).matches();
    }

    /** Drops invalid header names and makes every value one that can be sent, in place. */
    public LynResponse sanitizeHeaders() {
        Map<String, String> clean = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (!isValidHeaderName(e.getKey())) continue;
            clean.put(e.getKey(), headerValue(e.getKey(), e.getValue()));
        }
        headers.clear();
        headers.putAll(clean);
        return this;
    }

    /** Sets a header unless one with the same name (any case) is already present. */
    public LynResponse headerIfAbsent(String name, String value) {
        if (header(name) == null) headers.put(name, value);
        return this;
    }

    public String header(String name) {
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey().equalsIgnoreCase(name)) return e.getValue();
        }
        return null;
    }
}
