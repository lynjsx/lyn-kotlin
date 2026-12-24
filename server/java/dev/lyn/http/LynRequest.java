package dev.lyn.http;

import dev.lyn.json.LynJson;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;

public final class LynRequest {
    public final String method;
    /** Without the slash at the end: LynApp drops it, since /admin/ is the page /admin (middleware compares this). */
    public String path;
    public final String queryString;
    public final Map<String, String> headers = new LinkedHashMap<>();
    public final byte[] rawBytes;
    /** The address that connected; "" when nobody knows it (then the request isn't from this computer). */
    public final String remoteAddr;
    public Object user;
    public Map<String, String> routeParams = new LinkedHashMap<>();
    /**
     * The client's address: the socket peer, or (when the peer is a configured trusted proxy) the address it reports
     * in X-Forwarded-For / X-Real-IP. Set by LynApp; rate limits key on it.
     */
    public String clientIp;
    /** Whether the client connected over HTTPS (the adapter says so, or a trusted proxy's X-Forwarded-Proto). */
    public boolean secure;
    /** Outcome of LynService.verifyRequest for this request (null: not checked yet), so middleware and app agree. */
    public Boolean serviceVerified;
    /** An RPC of a visitor that the gateway forwarded to this service node: rate limits and middleware ran there. */
    public boolean forwarded;
    /** The Admin Console session AdminPanel resolved for this request (empty: none; null: not looked at yet). */
    public Map<String, Object> adminSession;
    /** The user Studio's "sign in as" put into {@link #user}, and the one it replaced (null: nobody was signed in). */
    public Map<String, Object> impersonated;
    public Object impersonator;
    /** What Studio's profiler shows about this request; null when it isn't recorded. */
    public dev.lyn.studio.Profiler.Details trace;

    private static final Pattern BOUNDARY_RE = Pattern.compile("boundary=(?:\"([^\"]+)\"|([^\\s;]+))", Pattern.CASE_INSENSITIVE);
    private static final Pattern NAME_RE = Pattern.compile("\\bname=\"([^\"]+)\"");
    private static final Pattern FILENAME_RE = Pattern.compile("\\bfilename=\"([^\"]*)\"");
    /** Multipart parts beyond this are ignored (the body size limit bounds memory; this bounds work). */
    public static final int MAX_MULTIPART_PARTS = 1000;
    private static final int MAX_BOUNDARY = 70;
    /** URL-encoded fields accepted in one query string or form body; more is a 400 (10 MB can hold millions). */
    public static final int MAX_FORM_FIELDS = 10_000;

    private Map<String, String> parsedQuery;
    private Object parsedJson;
    private boolean jsonParsed;
    private boolean jsonInvalid;
    private Map<String, String> parsedForm;
    private Map<String, UploadedFile> parsedFiles;
    private boolean multipartParsed;

    public LynRequest(String method, String path, String queryString, Map<String, String> headers,
                      byte[] body, String remoteAddr) {
        this(method, path, queryString, headers, body, remoteAddr, null);
    }

    public LynRequest(String method, String path, String queryString, Map<String, String> headers,
                      byte[] body, String remoteAddr, Object user) {
        this.method = method == null ? "GET" : method.toUpperCase(Locale.ROOT);
        this.path = path == null || path.isEmpty() ? "/" : path;
        this.queryString = queryString == null ? "" : queryString;
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                this.headers.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
            }
        }
        this.rawBytes = body == null ? new byte[0] : body;
        this.remoteAddr = remoteAddr == null ? "" : remoteAddr;
        this.user = user;
        this.clientIp = this.remoteAddr;
    }

    /** The client address rate limits and logs should use (see {@link #clientIp}). */
    public String clientIp() { return clientIp != null ? clientIp : remoteAddr; }

    public String rawBody() { return new String(rawBytes, StandardCharsets.UTF_8); }
    public String header(String name) { return headers.get(name.toLowerCase(Locale.ROOT)); }
    public String contentType() { return headers.getOrDefault("content-type", ""); }

    public Map<String, String> query() {
        if (parsedQuery == null) parsedQuery = parseUrlEncoded(queryString);
        return parsedQuery;
    }

    public String query(String key) { return query().get(key); }

    /**
     * Every value of a repeated key, in order: {@code ?tag=a&tag=b} and {@code ?tag[]=a&tag[]=b} both give [a, b].
     * {@link #query(String)} keeps only the last one.
     */
    public List<String> queryValues(String key) { return valuesOf(queryString, key); }

    /**
     * Every value of a repeated key in the query string, then in a URL-encoded or multipart form body. A
     * {@code List} or {@code Set} parameter of an endpoint binds these.
     */
    public List<String> paramValues(String key) {
        List<String> out = new ArrayList<>(queryValues(key));
        String ct = contentType().toLowerCase(Locale.ROOT);
        if (ct.startsWith("application/x-www-form-urlencoded")) {
            out.addAll(valuesOf(rawBody(), key));
        } else if (out.isEmpty() && ct.startsWith("multipart/form-data")) {
            String one = form().containsKey(key) ? form().get(key) : form().get(key + "[]");
            if (one != null) out.add(one);
        }
        return out;
    }

    private static List<String> valuesOf(String s, String key) {
        List<String> out = new ArrayList<>();
        if (s == null || s.isEmpty()) return out;
        String listKey = key + "[]";
        int fields = 0;
        for (int from = 0, amp; from <= s.length(); from = amp + 1) {
            amp = s.indexOf('&', from);
            if (amp < 0) amp = s.length();
            String pair = s.substring(from, amp);
            if (pair.isEmpty()) continue;
            if (++fields > MAX_FORM_FIELDS) {
                throw new dev.lyn.LynErrors.HttpError("Too many form or query fields (max " + MAX_FORM_FIELDS + ")", 400);
            }
            int eq = pair.indexOf('=');
            String k = urlDecode(eq >= 0 ? pair.substring(0, eq) : pair);
            if (k.equals(key) || k.equals(listKey)) out.add(urlDecode(eq >= 0 ? pair.substring(eq + 1) : ""));
        }
        return out;
    }

    /**
     * The body parsed as JSON; null for an empty body. A body that isn't JSON, or nests deeper than
     * {@link LynJson#MAX_DEPTH} levels, is the client's mistake: {@code HttpError} 400 "Invalid JSON body".
     */
    public Object json() {
        if (!jsonParsed) {
            String s = rawBody().trim();
            if (!s.isEmpty()) {
                try {
                    parsedJson = LynJson.parse(s);
                } catch (RuntimeException e) {
                    jsonInvalid = true;
                }
            }
            jsonParsed = true;
        }
        if (jsonInvalid) throw new dev.lyn.LynErrors.HttpError("Invalid JSON body", 400);
        return parsedJson;
    }

    /** True when the body is (or claims to be) JSON by its Content-Type. */
    public boolean isJson() {
        String ct = contentType().toLowerCase(Locale.ROOT);
        return ct.startsWith("application/json") || (ct.startsWith("application/") && ct.contains("+json"));
    }

    /**
     * The JSON body as an object; empty for an empty body. Malformed JSON, and JSON that is not an object
     * ({@code [1,2]}, {@code "x"}), answer 400 instead of looking like an empty object.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> jsonMap() {
        Object v = json();
        if (v == null) return Collections.<String, Object>emptyMap();
        if (!(v instanceof Map<?, ?>)) throw new dev.lyn.LynErrors.HttpError("Invalid JSON body: expected an object", 400);
        return (Map<String, Object>) v;
    }

    public Map<String, String> form() {
        if (contentType().toLowerCase(Locale.ROOT).startsWith("multipart/form-data")) {
            ensureMultipart();
            return parsedForm;
        }
        // A JSON body is no form: param() falls through to here for a name the JSON doesn't have
        if (parsedForm == null) {
            parsedForm = contentType().toLowerCase(Locale.ROOT).contains("json") ? new LinkedHashMap<>() : parseUrlEncoded(rawBody());
        }
        return parsedForm;
    }

    public Map<String, UploadedFile> files() {
        if (contentType().toLowerCase(Locale.ROOT).startsWith("multipart/form-data")) {
            ensureMultipart();
            return parsedFiles;
        }
        return Collections.emptyMap();
    }

    public UploadedFile file(String field) { return files().get(field); }

    public Object param(String key) {
        if (routeParams.containsKey(key)) return routeParams.get(key);
        if (query().containsKey(key)) return query().get(key);
        if (contentType().toLowerCase(Locale.ROOT).contains("json")) {
            Map<String, Object> jm = jsonMap();
            if (jm.containsKey(key)) return jm.get(key);
        }
        return form().get(key);
    }

    private void ensureMultipart() {
        if (multipartParsed) return;
        multipartParsed = true;
        parsedForm = new LinkedHashMap<>();
        parsedFiles = new LinkedHashMap<>();

        Matcher bm = BOUNDARY_RE.matcher(contentType());
        if (!bm.find()) return;
        String boundary = bm.group(1) != null ? bm.group(1) : bm.group(2);
        // RFC 2046 allows 70 characters. Searching 10 MB for one of 300,000 takes minutes
        if (boundary.length() > MAX_BOUNDARY) throw new dev.lyn.LynErrors.HttpError("Multipart boundary too long", 400);
        String delim = "--" + boundary;
        String raw = new String(rawBytes, StandardCharsets.ISO_8859_1);

        String[] parts = raw.split(Pattern.quote(delim), MAX_MULTIPART_PARTS + 2);
        int limit = Math.min(parts.length, MAX_MULTIPART_PARTS + 1);
        for (int i = 1; i < limit; i++) {
            String part = parts[i];
            if (part.startsWith("--")) break;
            if (part.startsWith("\r\n")) part = part.substring(2);
            else if (part.startsWith("\n")) part = part.substring(1);
            if (part.endsWith("\r\n")) part = part.substring(0, part.length() - 2);
            else if (part.endsWith("\n")) part = part.substring(0, part.length() - 1);

            int sep = part.indexOf("\r\n\r\n");
            int sepLen = 4;
            if (sep < 0) { sep = part.indexOf("\n\n"); sepLen = 2; }
            if (sep < 0) continue;

            String hdrBlock = part.substring(0, sep);
            String bodyLatin = part.substring(sep + sepLen);
            Map<String, String> ph = new LinkedHashMap<>();
            for (String line : hdrBlock.split("\\r?\\n")) {
                int col = line.indexOf(':');
                if (col > 0) ph.put(line.substring(0, col).trim().toLowerCase(Locale.ROOT), line.substring(col + 1).trim());
            }
            String disp = ph.getOrDefault("content-disposition", "");
            Matcher nm = NAME_RE.matcher(disp);
            if (!nm.find()) continue;
            String field = nm.group(1);
            Matcher fm = FILENAME_RE.matcher(disp);
            byte[] partBytes = bodyLatin.getBytes(StandardCharsets.ISO_8859_1);
            if (fm.find()) {
                parsedFiles.put(field, new UploadedFile(
                    field, fm.group(1), ph.getOrDefault("content-type", "application/octet-stream"), partBytes
                ));
            } else {
                parsedForm.put(field, new String(partBytes, StandardCharsets.UTF_8));
            }
        }
    }

    private static Map<String, String> parseUrlEncoded(String s) {
        Map<String, String> out = new LinkedHashMap<>();
        if (s == null || s.isEmpty()) return out;
        int fields = 0;
        for (int from = 0, amp; from <= s.length(); from = amp + 1) {
            amp = s.indexOf('&', from);
            if (amp < 0) amp = s.length();
            String pair = s.substring(from, amp);
            if (pair.isEmpty()) continue;
            if (++fields > MAX_FORM_FIELDS) {
                throw new dev.lyn.LynErrors.HttpError("Too many form or query fields (max " + MAX_FORM_FIELDS + ")", 400);
            }
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            String v = eq >= 0 ? pair.substring(eq + 1) : "";
            out.put(urlDecode(k), urlDecode(v));
        }
        return out;
    }

    /** application/x-www-form-urlencoded decoding as browsers do it: a '%' that starts no valid escape stays a '%'. */
    private static String urlDecode(String s) {
        if (s.indexOf('%') < 0) return s.replace('+', ' ');
        byte[] in = s.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[in.length];
        int n = 0;
        for (int i = 0; i < in.length; i++) {
            int hi, lo;
            if (in[i] == '%' && i + 2 < in.length
                && (hi = Character.digit((char) in[i + 1], 16)) >= 0 && (lo = Character.digit((char) in[i + 2], 16)) >= 0) {
                out[n++] = (byte) (hi << 4 | lo);
                i += 2;
            } else {
                out[n++] = in[i] == '+' ? (byte) ' ' : in[i];
            }
        }
        return new String(out, 0, n, StandardCharsets.UTF_8);
    }
}
