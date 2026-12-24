package dev.lyn.runtime;

import java.util.*;

/** Thread-local per-request page metadata (title, head tags, HTTP status, headers, redirect, path). */
public final class Page {
    public static final class State {
        public String title;
        /** Somebody set the title; and what is around that can't change it any more. */
        private boolean titled, titleKept;
        public final List<String> head = new ArrayList<>();
        public int status = 200;
        public final Map<String, String> headers = new LinkedHashMap<>();
        public String redirectUrl;
        public int redirectStatus = 302;
        /** Set by redirectExternal: the target may be another site. */
        public boolean redirectExternal;
        public String path = "/";
        public Map<String, String> query = new LinkedHashMap<>();
        public Map<String, String> params = new LinkedHashMap<>();
        /** The HTTP request being answered (null when rendering outside one, e.g. in a test). */
        public dev.lyn.http.LynRequest request;
    }

    private static final ThreadLocal<State> CURRENT = ThreadLocal.withInitial(State::new);

    private Page() {}

    public static State reset(String title, String path, Map<String, String> query, Map<String, String> params) {
        State st = new State();
        st.request = CURRENT.get().request; // the request outlives the page's own state
        st.title = title;
        st.path = path == null ? "/" : path;
        if (query != null) st.query.putAll(query);
        if (params != null) st.params.putAll(params);
        CURRENT.set(st);
        return st;
    }

    /** Starts a request on this thread with a clean state; returns what was there for {@link #restore}. */
    public static State enter(String path, Map<String, String> query) {
        State prev = CURRENT.get();
        reset(null, path, query, null);
        return prev;
    }

    public static void restore(State prev) { CURRENT.set(prev != null ? prev : new State()); }

    public static State snapshot() { return CURRENT.get(); }

    public static String title(String value) {
        State st = CURRENT.get();
        if (value != null && !st.titleKept) { st.title = value; st.titled = true; }
        return st.title;
    }

    /** The page is drawn before the layouts around it: a title that it has set wins over theirs. */
    public static void keepTitle() { State st = CURRENT.get(); st.titleKept = st.titled; }

    public static String title() { return CURRENT.get().title; }

    public static void head(String html) {
        if (html != null && !html.isEmpty()) CURRENT.get().head.add(html);
    }

    public static void meta(String name, String content) {
        if (name == null || content == null) return;
        String n = dev.lyn.LynProject.escHtml(name);
        String c = dev.lyn.LynProject.escHtml(content);
        head("<meta name=\"" + n + "\" content=\"" + c + "\">");
    }

    public static int status(int code) {
        CURRENT.get().status = code;
        return code;
    }

    public static void header(String name, String value) {
        CURRENT.get().headers.put(name, value);
    }

    /**
     * Redirects within this app. An absolute URL is allowed only for the request's own host or a host listed in
     * {@code redirect_hosts}; anything else (another site, "//host", "/\\host", javascript:) is sent to "/" instead,
     * so a user-supplied target can't be an open redirect. Use {@link #redirectExternal} to leave the site.
     */
    public static String redirect(String url) { return redirect(url, 302); }

    public static String redirect(String url, int code) {
        State s = CURRENT.get();
        s.redirectUrl = url;
        s.redirectStatus = code;
        s.redirectExternal = false;
        return url;
    }

    /** Redirects to another site on purpose (http/https only; anything else is refused with "/"). */
    public static String redirectExternal(String url) { return redirectExternal(url, 302); }

    public static String redirectExternal(String url, int code) {
        boolean web = url != null && url.matches("(?i)https?://[^\\s\\\\]+");
        redirect(web ? url : "/", code);
        CURRENT.get().redirectExternal = web;
        return url;
    }

    /**
     * Redirects only to a same-origin path (e.g. a user-supplied ?next=): absolute URLs, scheme-relative
     * "//host" and "/\\host" forms fall back to {@code fallback} (default "/"), so it can't be an open redirect.
     */
    public static String redirectLocal(String url) { return redirectLocal(url, "/", 302); }

    public static String redirectLocal(String url, String fallback, int code) {
        return redirect(isLocalPath(url) ? url : (fallback == null ? "/" : fallback), code);
    }

    public static boolean isLocalPath(String url) {
        if (url == null || url.isEmpty() || url.charAt(0) != '/') return false;
        if (url.length() > 1 && (url.charAt(1) == '/' || url.charAt(1) == '\\')) return false;
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c < 0x20 || c == 0x7f) return false;
        }
        return true;
    }

    public static String path() { return CURRENT.get().path; }
    /** The request this page answers: cookies, headers, the client address. Null outside an HTTP request. */
    public static dev.lyn.http.LynRequest request() { return CURRENT.get().request; }
    public static String query(String key) { return CURRENT.get().query.get(key); }
    /** The query value, or {@code def} when the key is missing or empty. */
    public static String query(String key, String def) {
        String v = query(key);
        return v == null || v.isEmpty() ? def : v;
    }
    /** The query value as an int; {@code def} when it is missing or not a whole number. */
    public static int queryInt(String key, int def) {
        long v = queryLong(key, def);
        return v < Integer.MIN_VALUE || v > Integer.MAX_VALUE ? def : (int) v;
    }
    /** The query value as a long; {@code def} when it is missing or not a whole number. */
    public static long queryLong(String key, long def) {
        String v = query(key);
        if (v == null) return def;
        try { return Long.parseLong(v.trim()); } catch (NumberFormatException e) { return def; }
    }
    /** The query value as a double; {@code def} when it is missing, not a number, NaN or infinite. */
    public static double queryDouble(String key, double def) {
        String v = query(key);
        if (v == null) return def;
        try {
            double d = Double.parseDouble(v.trim());
            return Double.isNaN(d) || Double.isInfinite(d) ? def : d;
        } catch (NumberFormatException e) { return def; }
    }
    /** The query value as a boolean: 1/true/yes/on and 0/false/no/off (any case); {@code def} otherwise. */
    public static boolean queryBool(String key, boolean def) {
        String v = query(key);
        if (v == null) return def;
        switch (v.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "1": case "true": case "yes": case "on": return true;
            case "0": case "false": case "no": case "off": return false;
            default: return def;
        }
    }
    public static String param(String key) {
        State s = CURRENT.get();
        return s.params.containsKey(key) ? s.params.get(key) : s.query.get(key);
    }
}
