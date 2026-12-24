package dev.lyn.studio;

import dev.lyn.LynProject;
import dev.lyn.auth.LynAuth;
import dev.lyn.compiler.Analyzer.Param;
import dev.lyn.db.LynDb;
import dev.lyn.http.LynRequest;
import dev.lyn.http.LynResponse;
import dev.lyn.json.LynJson;
import dev.lyn.runtime.ServerRegistry;
import dev.lyn.util.Java8;

import java.security.SecureRandom;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The last 80 requests for Lyn Studio's profiler: route, params, headers, active user, response, SQL statements and
 * error. Kept in this process's memory, only while Studio is on.
 *
 * <p>Sensitive headers (Cookie, Authorization, ...) and values under sensitive keys (password, token, secret, ...) are
 * hidden before they are kept. A server function's arguments are sent by position, so they are matched to its
 * parameter names first. Text that isn't JSON or a form is searched for {@code password=...} and the like. A value
 * hidden in the request is hidden wherever else the entry repeats it: the URL, a header, the answer, an error, SQL and
 * its values. SQL values are also hidden when they go to a sensitive column or look like a password hash.
 */
public final class Profiler {
    private static final int MAX_ENTRIES = 80;
    private static final int MAX_BODY_CHARS = 4096;
    private static final int MAX_PARSED_RESPONSE = 256 * 1024;
    private static final int MAX_QUERIES = 50;
    /** Characters of a statement that are kept: an import may write megabytes in one. */
    private static final int LONGEST_SQL = 100_000;
    private static final String MASK = "••••••••";
    private static final Set<String> REDACT_HEADERS = new HashSet<>(Arrays.asList("cookie", "set-cookie", "authorization",
        "x-csrf-token", "x-api-key", "proxy-authorization", "x-lyn-service-sig", "x-lyn-service-sig-v2", "x-lyn-service-sig-v3"));
    /** Compared with a name's letters and digits only: api_key, api-key and apiKey are all apikey. */
    private static final String[] REDACT_KEYS = { "password", "passwd", "pwd", "passphrase", "secret", "token", "apikey",
        "privatekey", "credential", "authorization", "creditcard", "cardnumber", "cvv" };
    private static final Pattern SSN = Pattern.compile("(?i:(?<![A-Za-z])ssn(?![a-z]))|Ssn(?![a-z])|(?<![A-Z])SSN(?![A-Za-z])"); // not className
    private static final Pattern PASSWORD_HASH = Pattern.compile("\\$(?:2[abxy]|argon2i|argon2id)\\$.*|pbkdf2\\$.*", Pattern.DOTALL);
    /** A sensitive name and its value in plain text: password=x, "api_key": "x", X-Token: x, &lt;secret>x. */
    private static final Pattern SECRET_IN_TEXT = Pattern.compile(
        "([\\w.-]{0,40}(?:password|passwd|pwd|passphrase|secret|token|credential|api[_-]?key|private[_-]?key|credit[_-]?card|card[_-]?number|cvv|(?<![a-z])ssn(?![a-z])|authorization)[\\w.-]{0,40}\\\\*[\"']?\\s*[:=>]\\s*)"
        + "(\\\\*\"(?:[^\"\\\\]|\\\\.)*+\"?|'[^']*+'?|(?:Bearer |Basic )?[^\\s,;&<>\"'{}\\[\\]]+)", Pattern.CASE_INSENSITIVE);
    /** A list or an object under a name in text: where it ends isn't known. */
    private static final Pattern LIST_IN_TEXT = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*+)\"\\s*:\\s*[\\[{]");
    /** A URL's or a form's name=value, whose name may be percent-encoded. */
    private static final Pattern PAIR_IN_TEXT = Pattern.compile("((?:^|[?&;\\s])([^=&?;\\s\"<>]{1,200})=)([^&;\\s\"<>]+)");
    /** A page's field or meta tag. */
    private static final Pattern FIELD_IN_TEXT = Pattern.compile("(\\bname=\"([^\"]*)\"[^<>]*?\\s(?:value|content)=\")([^\"]+)");
    private static final Pattern HASH_OR_JWT = Pattern.compile("\\$(?:2[abxy]|argon2id?)\\$[^\\s\"'<>&]+|\\bpbkdf2\\$[^\\s\"'<>&]+|\\beyJ[\\w-]+\\.[\\w-]+\\.[\\w-]*");
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final SecureRandom RNG = new SecureRandom();

    private final Deque<Map<String, Object>> entries = new ArrayDeque<>();
    private volatile Map<String, Object> lastCompile;

    /** What LynApp knows about a request besides the request and its response. */
    public static final class Details {
        /** kind (page, endpoint or rpc), pattern, handler and params; null when nothing matched. */
        public Map<String, Object> route;
        public Object user;
        public boolean impersonating;
        /** The context values the page set or read. */
        public Map<String, Object> context = Collections.emptyMap();
        public List<LynDb.QueryRecord> queries = Collections.emptyList();
        public String error;
    }

    public void record(LynRequest req, LynResponse res, double durationMs, Details d, ServerRegistry functions) {
        Set<String> secrets = new HashSet<>();
        Object routeParams = d.route == null ? null : d.route.get("params");
        collectSecrets(rawQuery(req), null, secrets, 0);
        collectSecrets(routeParams, null, secrets, 0);
        Object body = body(req, secrets);
        Object rpc = null;
        if (body instanceof Map<?, ?> && (((Map<?, ?>) body).containsKey("fn") || ((Map<?, ?>) body).containsKey("batch"))) {
            body = redactRpc((Map<?, ?>) body, functions, secrets);
            rpc = body;
        }
        double sqlMs = 0;
        List<Map<String, Object>> queries = new ArrayList<>();
        for (LynDb.QueryRecord q : d.queries) {
            sqlMs += q.durationMs;
            if (queries.size() < MAX_QUERIES) {
                queries.add(Java8.linkedMap("connection", q.connection, "sql", sql(q.sql, secrets), "bindings", redactBindings(q, secrets), "rows", q.rows, "durationMs", round(q.durationMs), "time", q.time));
            }
        }
        Runtime vm = Runtime.getRuntime();

        Map<String, Object> e = new LinkedHashMap<>();
        e.put("id", String.format("%08x", RNG.nextInt()));
        e.put("time", LocalTime.now().format(CLOCK));
        e.put("timestamp", System.currentTimeMillis() / 1000.0);
        e.put("method", req.method);
        e.put("uri", redactText(req.path + (req.queryString.isEmpty() ? "" : "?" + req.queryString), secrets, 1024));
        e.put("path", forget(req.path, secrets));
        e.put("ip", req.clientIp());
        e.put("status", res.status);
        e.put("durationMs", round(durationMs));
        e.put("memoryMb", round((vm.totalMemory() - vm.freeMemory()) / 1048576.0));
        e.put("route", safe(d.route, secrets));
        e.put("params", Java8.linkedMap("query", safe(rawQuery(req), secrets),
            "route", safe(routeParams == null ? new LinkedHashMap<String, Object>() : routeParams, secrets),
            "body", forgetIn(body, secrets), "rpc", forgetIn(rpc, secrets)));
        e.put("headers", redactHeaders(req.headers, secrets));
        e.put("context", Java8.linkedMap("user", userSummary(d.user), "isImpersonating", d.impersonating, "values", safe(d.context, secrets)));
        e.put("response", Java8.linkedMap("status", res.status, "size", res.bodyBytes.length, "headers", redactHeaders(res.headers, secrets), "preview", preview(res, secrets)));
        e.put("queryCount", d.queries.size());
        e.put("totalSqlMs", round(sqlMs));
        e.put("queries", queries);
        e.put("error", d.error == null ? null : forget(d.error, secrets));
        synchronized (entries) {
            entries.addFirst(e);
            while (entries.size() > MAX_ENTRIES) entries.removeLast();
        }
    }

    static String sql(String sql, Set<String> secrets) {
        if (sql == null) return null;
        // Some more than is kept is looked at: a secret that the cut goes through is taken out before it
        boolean more = sql.length() > 3 * LONGEST_SQL;
        String s = forget(more ? sql.substring(0, 3 * LONGEST_SQL) : sql, secrets);
        int length = s.codePointCount(0, s.length());
        return !more && length <= LONGEST_SQL ? s : s.substring(0, s.offsetByCodePoints(0, Math.min(length, LONGEST_SQL))) + "… (cut at 100,000 characters)";
    }

    /** The recorded requests, newest first. */
    public List<Map<String, Object>> entries() {
        synchronized (entries) { return new ArrayList<>(entries); }
    }

    public void clear() {
        synchronized (entries) { entries.clear(); }
    }

    public void recordCompile(double durationMs, int compiledFiles, int totalFiles) {
        lastCompile = Java8.linkedMap("durationMs", round(durationMs), "compiledFiles", compiledFiles, "totalFiles", totalFiles,
            "time", LocalTime.now().format(CLOCK), "timestamp", System.currentTimeMillis() / 1000.0);
    }

    public Map<String, Object> lastCompile() { return lastCompile; }

    public static double round(double ms) { return Math.round(ms * 100.0) / 100.0; }

    private static Object rawQuery(LynRequest req) {
        try {
            return req.query();
        } catch (RuntimeException tooMany) {
            return new LinkedHashMap<String, Object>();
        }
    }

    private static Map<String, Object> userSummary(Object user) {
        if (!(user instanceof Map<?, ?>)) return null;
        Map<?, ?> u = (Map<?, ?>) user;
        Map<String, Object> out = new LinkedHashMap<>();
        for (String k : new String[] { "id", "name", "fullName", "email", "role", "status" }) {
            if (u.containsKey(k)) out.put(k, sanitize(u.get(k), 0));
        }
        Object id = LynAuth.idOf(u); // whatever the app calls that column
        if (id != null) out.put("id", sanitize(id, 0));
        else out.remove("id"); // (another account's, in a table that has both columns)
        return out.isEmpty() ? null : out;
    }

    private static Object body(LynRequest req, Set<String> secrets) {
        String ct = req.contentType().toLowerCase(Locale.ROOT);
        if (req.rawBytes.length == 0) return null;
        try {
            if (ct.startsWith("multipart/form-data")) {
                Map<String, Object> form = new LinkedHashMap<String, Object>(req.form());
                collectSecrets(form, null, secrets, 0);
                for (Map.Entry<String, dev.lyn.http.UploadedFile> f : req.files().entrySet()) form.put(f.getKey(), "(file)");
                return sanitize(form, 0, secrets);
            }
            String raw = req.rawBody();
            if (Java8.isBlank(raw)) return null;
            char first = raw.trim().charAt(0);
            if (ct.contains("json") || first == '{' || first == '[') {
                Object parsed = req.json();
                if (parsed instanceof Map<?, ?> || parsed instanceof List<?>) {
                    collectSecrets(parsed, null, secrets, 0);
                    return sanitize(parsed, 0, secrets);
                }
            }
            if (ct.contains("application/x-www-form-urlencoded")) {
                Map<String, String> form = req.form();
                collectSecrets(form, null, secrets, 0);
                return sanitize(form, 0, secrets);
            }
            return redactText(raw, secrets, MAX_BODY_CHARS);
        } catch (RuntimeException notWhatItSays) {
            return "(" + req.rawBytes.length + " bytes that could not be read as " + (ct.isEmpty() ? "text" : cut(ct, 80)) + ")";
        }
    }

    /** Text that has no keys to look at: the values of sensitive names in it, and what the request hid, are hidden. */
    static String redactText(String text, Set<String> secrets, int max) {
        // Some more than is shown, so that a value at the end isn't cut before it is recognized
        String s = forget(text.length() > max * 2 ? text.substring(0, max * 2) : text, secrets);
        s = SECRET_IN_TEXT.matcher(s).replaceAll("$1" + MASK);
        // "tokens": [... or "args": [... (those go by position): all that follows
        for (Matcher m = LIST_IN_TEXT.matcher(s); m.find(); ) {
            if (m.group(1).equals("args") || isSensitiveKey(m.group(1))) {
                s = s.substring(0, m.end()) + MASK;
                break;
            }
        }
        s = hideNamed(PAIR_IN_TEXT, s);
        s = hideNamed(FIELD_IN_TEXT, s);
        return cut(HASH_OR_JWT.matcher(s).replaceAll(MASK), max);
    }

    /** Hides group 3, which follows group 1, where group 2 is a sensitive name or it is an address with a secret of its own. */
    private static String hideNamed(Pattern named, String text) {
        StringBuffer out = new StringBuffer();
        Matcher m = named.matcher(text);
        while (m.find()) {
            String name = m.group(2);
            if (name.indexOf('%') >= 0) {
                try { name = java.net.URLDecoder.decode(name, "UTF-8"); } catch (java.io.UnsupportedEncodingException | IllegalArgumentException asItIs) { /* not an escape */ }
            }
            m.appendReplacement(out, Matcher.quoteReplacement(isSensitiveKey(name) || Mask.holdsSecret(m.group(3)) ? m.group(1) + MASK : m.group()));
        }
        return m.appendTail(out).toString();
    }

    /** Takes out the values hidden elsewhere in this request, however they are escaped (not ones so short that they are in every text). */
    static String forget(String text, Set<String> secrets) {
        text = Mask.secrets(text); // passwords in addresses, and what .env keeps secret
        if (text == null || secrets.isEmpty()) return text;
        Set<String> forms = new TreeSet<>((a, b) -> a.length() != b.length() ? b.length() - a.length() : a.compareTo(b)); // the longest first
        for (String secret : secrets) {
            if (secret.length() < 4) continue;
            String json = LynJson.stringify(secret), url = urlEncoded(secret);
            forms.addAll(Arrays.asList(secret, json.substring(1, json.length() - 1), url, url.replace("+", "%20"), LynProject.escHtml(secret)));
        }
        for (String form : forms) text = text.replace(form, MASK);
        return text;
    }

    private static String urlEncoded(String s) {
        try { return java.net.URLEncoder.encode(s, "UTF-8"); } catch (java.io.UnsupportedEncodingException never) { return s; }
    }

    private static Object safe(Object value, Set<String> secrets) { return forgetIn(sanitize(value, 0, secrets), secrets); }

    /** {@link #forget} in every text of a sanitized value. */
    private static Object forgetIn(Object value, Set<String> secrets) {
        if (value instanceof String) return forget((String) value, secrets);
        if (value instanceof Map<?, ?>) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) value).entrySet()) out.put(String.valueOf(e.getKey()), forgetIn(e.getValue(), secrets));
            return out;
        }
        if (value instanceof List<?>) {
            List<Object> out = new ArrayList<>();
            for (Object v : (List<?>) value) out.add(forgetIn(v, secrets));
            return out;
        }
        return value instanceof Number && secrets.contains(numberText(value)) ? MASK : value;
    }

    /** A secret's text: a string, or a number long enough to be one (a PIN, a card number). */
    private static void remember(Object value, Set<String> secrets) {
        String text = value instanceof String ? (String) value : value instanceof Number && numberText(value).length() >= 4 ? numberText(value) : "";
        if (!text.isEmpty()) secrets.add(text);
    }

    private static String numberText(Object number) {
        String s = LynJson.stringify(number);
        return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
    }

    private static Object preview(LynResponse res, Set<String> secrets) {
        if (res.bodyBytes.length == 0) return null;
        String ct = String.valueOf(res.header("Content-Type")).toLowerCase(Locale.ROOT);
        if (ct.contains("json") && res.bodyBytes.length <= MAX_PARSED_RESPONSE) {
            try {
                Object parsed = LynJson.parse(res.body());
                if (parsed instanceof Map<?, ?> || parsed instanceof List<?>) return safe(parsed, secrets);
            } catch (RuntimeException notJson) { /* shown as text */ }
        }
        if (!ct.contains("json") && !ct.startsWith("text/") && !ct.contains("xml") && !ct.contains("javascript")) return "(" + res.bodyBytes.length + " bytes)";
        return redactText(new String(res.bodyBytes, 0, Math.min(res.bodyBytes.length, 4096), java.nio.charset.StandardCharsets.UTF_8), secrets, 512);
    }

    /**
     * Hides the arguments of {"fn": ..., "args": [...]} (and of each call of a batch) by the function's parameter
     * names: the browser sends them by position, so nothing in the call says which one is a password.
     */
    private static Map<String, Object> redactRpc(Map<?, ?> payload, ServerRegistry functions, Set<String> secrets) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : payload.entrySet()) out.put(String.valueOf(e.getKey()), e.getValue());
        if (out.get("batch") instanceof List<?>) {
            List<Object> calls = new ArrayList<>();
            for (Object call : (List<?>) out.get("batch")) calls.add(call instanceof Map<?, ?> ? redactRpc((Map<?, ?>) call, functions, secrets) : call);
            out.put("batch", calls);
            return out;
        }
        if (!(out.get("fn") instanceof String) || !(out.get("args") instanceof List<?>)) return out;
        ServerRegistry.Entry fn = functions == null ? null : functions.get((String) out.get("fn"));
        List<Param> names = new ArrayList<>();
        // The request itself is a parameter that takes no argument
        if (fn != null && fn.params() != null) for (Param p : fn.params()) if (!String.valueOf(p.type()).endsWith("LynRequest")) names.add(p);
        List<Object> args = new ArrayList<>();
        for (Object value : (List<?>) out.get("args")) {
            Param p = names.isEmpty() ? null : names.get(Math.min(args.size(), names.size() - 1));
            // A function that isn't known can't be matched by name: keep nothing that could be a secret
            boolean hide = fn == null ? value instanceof String : p != null && isSensitiveKey(p.name());
            if (hide) remember(value, secrets);
            args.add(hide ? MASK : value);
        }
        out.put("args", args);
        return out;
    }

    private static List<Object> redactBindings(LynDb.QueryRecord q, Set<String> secrets) {
        List<Object> out = new ArrayList<>();
        List<List<String>> columns = SqlPlaceholders.columns(q.sql, q.bindings.size());
        for (int i = 0; i < q.bindings.size() && i < 100; i++) {
            Object v = q.bindings.get(i);
            boolean text = v != null && !(v instanceof Number) && !(v instanceof Boolean);
            boolean hide = (v instanceof Number && secrets.contains(numberText(v)))
                || (v instanceof String && (secrets.contains(v) || PASSWORD_HASH.matcher((String) v).matches()));
            for (String column : columns.get(i)) hide |= v != null && isSensitiveKey(column) || text && column.equals(SqlPlaceholders.UNKNOWN);
            out.add(hide ? MASK : v instanceof CharSequence || !text ? safe(v, secrets) : redactText(String.valueOf(v), secrets, 200));
        }
        return out;
    }

    /** Notes the values under sensitive keys, to hide them again where SQL binds them. */
    private static void collectSecrets(Object value, String key, Set<String> secrets, int depth) {
        if (depth > 6) return;
        if (value instanceof Map<?, ?>) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) value).entrySet()) collectSecrets(e.getValue(), String.valueOf(e.getKey()), secrets, depth + 1);
        } else if (value instanceof Collection<?>) {
            for (Object v : (Collection<?>) value) collectSecrets(v, key, secrets, depth + 1);
        } else if (key != null && isSensitiveKey(key)) {
            remember(value, secrets);
        }
    }

    private static Map<String, Object> redactHeaders(Map<String, String> headers, Set<String> secrets) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : headers.entrySet()) {
            String name = e.getKey().toLowerCase(Locale.ROOT);
            out.put(e.getKey(), REDACT_HEADERS.contains(name) || isSensitiveKey(name) || Mask.isSecretName(name) ? MASK
                : e.getValue() == null ? null : redactText(e.getValue(), secrets, 1024)); // Referer and Location have URLs
        }
        return out;
    }

    /** A copy that is safe to keep and to show: sensitive keys hidden, long and deep values cut. */
    public static Object sanitize(Object value, int depth) { return sanitize(value, depth, Collections.<String>emptySet()); }

    private static Object sanitize(Object value, int depth, Set<String> secrets) {
        if (value == null || value instanceof Number || value instanceof Boolean) return value;
        if (value instanceof CharSequence || value instanceof Character) {
            // Masked before it is cut: the end of an address would be missing, and its password there in part
            String text = value.toString(), masked = Mask.url(text); // (a field can be an address with a secret: next=/reset?token=abc)
            if (masked.equals(text) && Mask.holdsSecret(text)) return MASK;
            text = masked;
            return cut(forget(text.length() > MAX_PARSED_RESPONSE ? text.substring(0, MAX_PARSED_RESPONSE) : text, secrets), 1024);
        }
        if (depth > 6) return "…";
        if (value instanceof Map<?, ?>) {
            Map<?, ?> m = (Map<?, ?>) value;
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (out.size() >= 100) {
                    out.put("…", "(" + (m.size() - 100) + " more)");
                    break;
                }
                String k = String.valueOf(e.getKey());
                out.put(k, isSensitiveKey(k) ? MASK : sanitize(e.getValue(), depth + 1, secrets));
            }
            return out;
        }
        if (value instanceof Collection<?>) {
            List<Object> out = new ArrayList<>();
            for (Object v : (Collection<?>) value) {
                if (out.size() >= 100) {
                    out.add("… (" + (((Collection<?>) value).size() - 100) + " more)");
                    break;
                }
                out.add(sanitize(v, depth + 1, secrets));
            }
            return out;
        }
        return value.getClass().getSimpleName();
    }

    private static String cut(String s, int max) {
        if (s == null || s.length() <= max) return s;
        int end = Character.isHighSurrogate(s.charAt(max - 1)) ? max - 1 : max;
        return s.substring(0, end) + "…";
    }

    public static boolean isSensitiveKey(String key) {
        String k = key.replaceAll("[^A-Za-z0-9]+", "").toLowerCase(Locale.ROOT);
        for (String s : REDACT_KEYS) if (k.contains(s)) return true;
        return SSN.matcher(key).find();
    }
}
