package dev.lyn.runtime;

import dev.lyn.LynErrors.ValidationError;
import dev.lyn.LynProject;
import dev.lyn.env.LynEnv;
import dev.lyn.events.LynEvents;
import dev.lyn.queue.LynQueue;
import dev.lyn.util.Java8;
import dev.lyn.util.LogText;

import java.util.*;
import java.util.function.*;

/**
 * Superclass extended by every compiled .lynj file, providing all idiomatic Java 8+ SSR helpers
 * (`state`, `live`, `mapOf`, `listOf`, `map`, `filter`, `get`, `eq`, `upper`, `validate`, `zIndexNext`, `dispatchJob`, etc.).
 */
public abstract class LynBase {
    private static final Set<String> BOOL_ATTRS = Java8.setOf(
        "disabled", "checked", "selected", "readonly", "required",
        "multiple", "hidden", "open", "autofocus", "novalidate"
    );

    /** Whether an attribute is on or off by being there: disabled, checked, ... */
    public static boolean _isBooleanAttr(String name) {
        return BOOL_ATTRS.contains(name.toLowerCase(Locale.ROOT));
    }

    // Attributes whose values are the words "true" and "false", like every aria-* one (as in runtime/lyn.js)
    private static final Set<String> STRING_BOOLEANS = Java8.setOf("draggable", "spellcheck", "contenteditable");

    // --- Java 8+ Collection Literals usable in every .lynj file ---

    protected static Map<String, Object> mapOf(Object... kv) {
        return Java8.linkedMap(kv);
    }

    protected static Map<String, String> stringMap(String... kv) {
        return Java8.stringMap(kv);
    }

    @SafeVarargs
    protected static <T> List<T> listOf(T... items) {
        return Java8.listOf(items);
    }

    // --- Core JSX & Rendering Helpers ---

    protected static LynNode rawHtml(String html) { return new LynNode(html); }

    /**
     * The content of {@code <textarea value={x}>}: x escaped, with the newline the HTML parser drops after the start
     * tag added when x itself starts with one (a textarea has no value attribute).
     */
    protected static String _textareaValue(Object v) {
        String s = fieldText(v);
        return (s.startsWith("\n") || s.startsWith("\r") ? "\n" : "") + _esc(s);
    }

    /** A form field's value as text, as the browser part of a page writes it: true is "1", false and null are "". */
    static String fieldText(Object v) {
        if (v instanceof Boolean) return (Boolean) v ? "1" : "";
        return v == null ? "" : v instanceof LynNode ? ((LynNode) v).html() : String.valueOf(v);
    }

    /** The options of a select whose value is {@code v}, that one marked. */
    protected static String _selectOptions(Object v, String options) { return SelectOptions.mark(options, v); }

    protected static LynNode renderComponent(String name, Map<String, Object> props) {
        return LynProject.renderActiveComponent(name, props);
    }

    protected static String _esc(Object val) {
        if (val == null || val instanceof Boolean) return "";
        if (val instanceof LynNode) return ((LynNode) val).html();
        String s = String.valueOf(val);
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    protected static String _attrEsc(Object val) {
        if (val == null) return "";
        return String.valueOf(val)
            .replace("&", "&amp;")
            .replace("\"", "&quot;")
            .replace("<", "&lt;")
            .replace(">", "&gt;");
    }

    protected static String _renderChild(Object val) {
        if (val == null || val instanceof Boolean) return "";
        if (val instanceof LynNode) return ((LynNode) val).html();
        if (val instanceof Collection<?>) {
            StringBuilder sb = new StringBuilder();
            for (Object item : (Collection<?>) val) sb.append(_renderChild(item));
            return sb.toString();
        }
        return _esc(val);
    }

    private static final java.util.regex.Pattern ATTR_NAME = java.util.regex.Pattern.compile("[A-Za-z_:][-A-Za-z0-9_:.]*");
    private static final Set<String> URL_ATTRS = Java8.setOf(
        "href", "src", "action", "formaction", "xlink:href", "poster", "cite", "background",
        "data", "ping", "manifest", "codebase", "longdesc", "lowsrc", "dynsrc"
    );
    public static final String BLOCKED_URL = "about:invalid#lyn-blocked";
    private static final java.util.regex.Pattern SAFE_DATA_IMAGE =
        java.util.regex.Pattern.compile("^data:image/(?:png|gif|jpe?g|webp|avif|bmp|x-icon);", java.util.regex.Pattern.CASE_INSENSITIVE);

    /**
     * Neutralizes script-capable URLs (javascript:, vbscript:, non-image data:) in URL attributes. Browsers ignore
     * ASCII whitespace/control characters inside the scheme, so those are stripped before checking.
     */
    public static String sanitizeUrl(String url) {
        if (url == null) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c > 0x20 && c != 0x7f) sb.append(c);
        }
        String compact = sb.toString().toLowerCase(Locale.ROOT);
        if (compact.startsWith("javascript:") || compact.startsWith("vbscript:")) return BLOCKED_URL;
        if (compact.startsWith("data:") && !SAFE_DATA_IMAGE.matcher(compact).find()) return BLOCKED_URL;
        return url;
    }

    /** srcset / imagesrcset: every candidate URL must pass {@link #sanitizeUrl}, or the attribute is emptied. */
    public static String sanitizeSrcset(String srcset) {
        if (srcset == null) return null;
        for (String candidate : srcset.split(",")) {
            String[] parts = candidate.trim().split("[\\t\\n\\f\\r ]+");
            String url = parts.length > 0 ? parts[0] : "";
            if (!url.isEmpty() && BLOCKED_URL.equals(sanitizeUrl(url))) return "";
        }
        return srcset;
    }

    private static final java.util.regex.Pattern CSS_PROPERTY = java.util.regex.Pattern.compile("[-a-z_][-a-z0-9_]*");

    private static final java.util.regex.Pattern CSS_ESCAPE = java.util.regex.Pattern.compile("\\\\[\\s\\S]?|[;{}]");

    /**
     * A style map's value kept in its own declaration: what would end it ("red; position: fixed") gets a backslash, as
     * the browser does it too (cssEscape in runtime/lyn.js). Quoted strings and url(data:...;base64,...) keep working.
     */
    static String cssEscape(String css) {
        java.util.regex.Matcher m = CSS_ESCAPE.matcher(css);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String s = m.group();
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(s.length() == 2 ? s : "\\" + s));
        }
        return m.appendTail(sb).toString();
    }

    private static final java.util.regex.Pattern LYN_MARKERS =
        java.util.regex.Pattern.compile("data-pe-|(?:<!(?:--)?|</)(?=/?pe:)", java.util.regex.Pattern.CASE_INSENSITIVE);

    /**
     * {rawHtml(html)} written between tags. There is no element to mark with data-pe-html as html={...} does, so markers
     * the browser runtime would take for Lyn's own (data-pe-* attributes, pe: comments) are renamed.
     */
    protected static LynNode _rawChild(String html) {
        if (html == null) return rawHtml(html);
        java.util.regex.Matcher m = LYN_MARKERS.matcher(html);
        StringBuffer sb = new StringBuffer();
        while (m.find()) m.appendReplacement(sb, m.group().charAt(0) == '<' ? "$0 " : "data-x-pe-");
        return rawHtml(m.appendTail(sb).toString());
    }

    protected static String _renderAttr(String name, Object val) {
        // key identifies list items to the browser's diff (runtime/blocks.js), which never writes it to the DOM either
        // permission is a framework RBAC visibility guard and must never leak into rendered DOM HTML
        if (val == null || "html".equals(name) || "key".equals(name) || "permission".equals(name)) return "";
        String attr = "className".equals(name) ? "class" : ("htmlFor".equals(name) ? "for" : name);
        if (attr == null || !ATTR_NAME.matcher(attr).matches()) return "";
        String lowerName = attr.toLowerCase(Locale.ROOT);
        // Expression values never become inline handlers or iframe documents (the compiler refuses these too)
        if (lowerName.startsWith("on") || lowerName.equals("srcdoc")) return "";
        if (BOOL_ATTRS.contains(attr.toLowerCase(Locale.ROOT))) {
            return truthy(val) ? (" " + attr) : "";
        }
        if (val instanceof Boolean) {
            if (((Boolean) val).booleanValue()) return " " + attr + "=\"true\"";
            return STRING_BOOLEANS.contains(lowerName) || lowerName.startsWith("aria-") ? (" " + attr + "=\"false\"") : "";
        }
        if ("style".equals(attr) && val instanceof Map<?, ?>) {
            Map<?, ?> m = (Map<?, ?>) val;
            List<String> parts = new ArrayList<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (e.getValue() == null || Boolean.FALSE.equals(e.getValue())) continue;
                String k = String.valueOf(e.getKey()).replaceAll("([A-Z])", "-$1").toLowerCase(Locale.ROOT);
                if (CSS_PROPERTY.matcher(k).matches()) parts.add(k + ": " + cssEscape(String.valueOf(e.getValue())));
            }
            return parts.isEmpty() ? "" : (" style=\"" + _attrEsc(String.join("; ", parts)) + "\"");
        }
        if (URL_ATTRS.contains(attr.toLowerCase(Locale.ROOT))) {
            return " " + attr + "=\"" + _attrEsc(sanitizeUrl(String.valueOf(val))) + "\"";
        }
        if (lowerName.equals("srcset") || lowerName.equals("imagesrcset")) {
            return " " + attr + "=\"" + _attrEsc(sanitizeSrcset(String.valueOf(val))) + "\"";
        }
        return " " + attr + "=\"" + _attrEsc(val) + "\"";
    }

    @SuppressWarnings("unchecked")
    protected static <T> T _prop(Map<String, Object> props, String name, T defVal, Class<?> target) {
        if (props == null || !props.containsKey(name)) {
            // A LynRequest parameter gets the request being answered (a page reading a cookie, say)
            if (target == dev.lyn.http.LynRequest.class && defVal == null) return (T) Page.request();
            return defVal;
        }
        Object raw = props.get(name);
        // A prop is a Java value one component hands another while rendering: what the parameter's type holds passes
        // as it is (NaN and Infinity in a double or an Object too); only the wire (RPC, endpoints) wants finite numbers
        if (raw != null && ServerRegistry.boxed(target).isInstance(raw)) return (T) raw;
        try {
            return (T) ServerRegistry.coerce(raw, target, name);
        } catch (dev.lyn.LynErrors.HttpError e) {
            // Props come from the app's own templates: keep the lenient string conversion they always had
            if (target == String.class) return (T) String.valueOf(raw);
            // Text that doesn't parse (a route's :id from the URL, say) is the visitor's: a 400 as before
            if (raw instanceof String) throw e;
            // A bug in the page's own code, not in the request: a 500 that names the prop, not a 400 for the visitor
            throw new IllegalArgumentException("Prop '" + name + "' got " + (raw == null ? "null" : raw.getClass().getSimpleName()
                + " " + LogText.line(String.valueOf(raw))) + ", which a " + target.getSimpleName() + " parameter can't take: "
                + e.getMessage());
        }
    }

    protected static Map<String, Object> _mapOf(Object... kv) {
        return Java8.linkedMap(kv);
    }

    @SuppressWarnings("unchecked")
    protected static <T> T _contextGet(String key, T defVal) {
        return _contextGet(key, defVal, null);
    }

    /** context(key, def) in component comp: starts from LynContext's value for key, if AppSetup gave one. */
    protected static <T> T _contextGet(String key, T defVal, String comp) {
        boolean server = LynContext.has(key);
        if (server) LynContext.checkBind(key, comp);
        ComponentContext ctx = ComponentContext.current();
        if (ctx == null) return server ? (T) LynContext.get(key, defVal) : defVal;
        if (!ctx.contextStore().has(key)) ctx.contextStore().set(key, server ? LynContext.get(key, defVal) : defVal);
        return (T) ctx.contextStore().get(key, defVal);
    }

    protected static Map<String, Object> _liveSpec(String channel, String rpc, List<Object> args) {
        ComponentContext ctx = ComponentContext.current();
        long cur = ctx != null ? ctx.liveCursor() : LiveHub.global().cursor();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("channels", Java8.listOf(channel));
        m.put("rpc", rpc);
        m.put("args", args != null ? args : Collections.emptyList());
        m.put("cursor", cur);
        return m;
    }

    // --- Idiomatic Stdlib Helpers (mirroring runtime/java.js `__pe.jv.*` 1:1!) ---

    protected static boolean truthy(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        if (v instanceof Number) return ((Number) v).doubleValue() != 0.0;
        if (v instanceof String) return !((String) v).isEmpty();
        return true;
    }

    protected static String str(Object v) { return v == null ? "" : String.valueOf(v); }

    protected static double num(Object v) {
        if (v instanceof Number) return ((Number) v).doubleValue();
        try { return Double.parseDouble(str(v).trim()); } catch (Exception e) { return 0.0; }
    }

    protected static boolean eq(Object a, Object b) {
        if (Objects.equals(a, b)) return true;
        return a != null && b != null && String.valueOf(a).equals(String.valueOf(b));
    }

    protected static boolean ne(Object a, Object b) { return !eq(a, b); }

    protected static Object get(Object obj, Object key) { return get(obj, key, null); }

    protected static Object get(Object obj, Object key, Object fallback) {
        if (obj == null) return fallback;
        if (obj instanceof Map<?, ?>) {
            Map<?, ?> m = (Map<?, ?>) obj;
            Object v = m.get(key);
            if (v == null && key != null) v = m.get(String.valueOf(key));
            return v != null ? v : fallback;
        }
        if (obj instanceof List<?> && key instanceof Number) {
            List<?> l = (List<?>) obj;
            int idx = ((Number) key).intValue();
            return (idx >= 0 && idx < l.size()) ? l.get(idx) : fallback;
        }
        return fallback;
    }

    protected static int size(Object v) {
        if (v instanceof Collection<?>) return ((Collection<?>) v).size();
        if (v instanceof Map<?, ?>) return ((Map<?, ?>) v).size();
        if (v instanceof String) return ((String) v).length();
        return 0;
    }

    protected static int len(Object v) { return size(v); }
    protected static boolean isEmpty(Object v) { return size(v) == 0; }
    protected static String upper(Object s) { return str(s).toUpperCase(Locale.ROOT); }
    protected static String lower(Object s) { return str(s).toLowerCase(Locale.ROOT); }
    protected static String trim(Object s) { return str(s).trim(); }

    protected static boolean contains(Object haystack, Object needle) {
        if (haystack instanceof Collection<?>) return ((Collection<?>) haystack).contains(needle);
        return str(haystack).contains(str(needle));
    }

    protected static String join(String sep, Collection<?> items) {
        List<String> parts = new ArrayList<>();
        if (items != null) for (Object x : items) parts.add(str(x));
        return String.join(sep, parts);
    }

    protected static <T, R> List<R> map(Collection<T> list, Function<T, R> fn) {
        if (list == null) return Collections.emptyList();
        List<R> out = new ArrayList<>(list.size());
        for (T item : list) out.add(fn.apply(item));
        return out;
    }

    protected static <T> List<T> filter(Collection<T> list, Predicate<T> pred) {
        if (list == null) return Collections.emptyList();
        List<T> out = new ArrayList<>();
        for (T item : list) if (pred.test(item)) out.add(item);
        return out;
    }

    protected static <T> T find(Collection<T> list, Predicate<T> pred) {
        if (list == null) return null;
        for (T item : list) if (pred.test(item)) return item;
        return null;
    }

    protected static <T> boolean any(Collection<T> list, Predicate<T> pred) {
        return find(list, pred) != null;
    }

    protected static <T> int count(Collection<T> list, Predicate<T> pred) {
        return filter(list, pred).size();
    }

    protected static <T> List<T> concat(Collection<T> list, T item) {
        List<T> out = new ArrayList<>(list != null ? list : Collections.<T>emptyList());
        out.add(item);
        return out;
    }

    protected static boolean startsWith(Object s, Object prefix) { return str(s).startsWith(str(prefix)); }
    protected static boolean endsWith(Object s, Object suffix) { return str(s).endsWith(str(suffix)); }

    /** Splits on a literal separator (not a regex), keeping empty parts like JavaScript's String.split. */
    protected static List<String> split(Object s, Object sep) {
        String text = str(s), d = str(sep);
        List<String> out = new ArrayList<>();
        if (d.isEmpty()) {
            for (int i = 0; i < text.length(); i++) out.add(String.valueOf(text.charAt(i)));
            return out;
        }
        int from = 0, at;
        while ((at = text.indexOf(d, from)) >= 0) {
            out.add(text.substring(from, at));
            from = at + d.length();
        }
        out.add(text.substring(from));
        return out;
    }

    /**
     * Sorted copy in natural order: numbers by value (10 after 9), before everything else, which sorts as text
     * (String.compareTo). The browser's sort(list) is the same.
     */
    protected static <T> List<T> sort(Collection<T> list) {
        List<T> out = list != null ? new ArrayList<>(list) : new ArrayList<T>();
        out.sort(LynBase::naturalCompare);
        return out;
    }

    static int naturalCompare(Object a, Object b) {
        boolean an = a instanceof Number, bn = b instanceof Number;
        if (an && bn) return Double.compare(((Number) a).doubleValue(), ((Number) b).doubleValue());
        if (an != bn) return an ? -1 : 1;
        return str(a).compareTo(str(b));
    }

    /** Sorted copy using cmp, which compiles to the same (a, b) => number function in the browser. */
    protected static <T> List<T> sort(Collection<T> list, Comparator<T> cmp) {
        List<T> out = list != null ? new ArrayList<>(list) : new ArrayList<T>();
        out.sort(cmp);
        return out;
    }

    /**
     * Copy sorted by one map key: numerically when both values are numbers (or numeric strings), otherwise
     * case-insensitively as text. Stable, so rows with equal keys keep their order.
     */
    protected static <T> List<T> sortBy(Collection<T> list, Object key, boolean desc) {
        List<T> out = list != null ? new ArrayList<>(list) : new ArrayList<T>();
        int sign = desc ? -1 : 1;
        out.sort((x, y) -> {
            Object a = get(x, key), b = get(y, key);
            int c;
            if (isNumeric(a) && isNumeric(b)) c = Double.compare(num(a), num(b));
            else c = str(a).toLowerCase(Locale.ROOT).compareTo(str(b).toLowerCase(Locale.ROOT));
            return sign * Integer.signum(c);
        });
        return out;
    }

    private static boolean isNumeric(Object v) {
        if (v instanceof Number) return true;
        if (!(v instanceof String) || ((String) v).trim().isEmpty()) return false;
        try { Double.parseDouble(((String) v).trim()); return true; } catch (NumberFormatException e) { return false; }
    }

    protected static Object reverse(Object v) {
        if (v instanceof Collection<?>) {
            List<Object> out = new ArrayList<Object>((Collection<?>) v);
            Collections.reverse(out);
            return out;
        }
        return new StringBuilder(str(v)).reverse().toString();
    }

    protected static List<String> keys(Object m) {
        List<String> out = new ArrayList<>();
        if (m instanceof Map<?, ?>) for (Object k : ((Map<?, ?>) m).keySet()) out.add(str(k));
        return out;
    }

    protected static List<Object> values(Object m) {
        return m instanceof Map<?, ?> ? new ArrayList<Object>(((Map<?, ?>) m).values()) : new ArrayList<Object>();
    }

    /** min(a, b, ...) or min(list): the smallest as a number, or null when there is nothing to compare. */
    protected static Double min(Object... args) {
        List<Object> flat = flatArgs(args);
        if (flat.isEmpty()) return null;
        double m = Double.POSITIVE_INFINITY;
        for (Object o : flat) m = Math.min(m, num(o));
        return m;
    }

    protected static Double max(Object... args) {
        List<Object> flat = flatArgs(args);
        if (flat.isEmpty()) return null;
        double m = Double.NEGATIVE_INFINITY;
        for (Object o : flat) m = Math.max(m, num(o));
        return m;
    }

    private static List<Object> flatArgs(Object[] args) {
        if (args == null) return new ArrayList<>();
        if (args.length == 1 && args[0] instanceof Collection<?>) return new ArrayList<Object>((Collection<?>) args[0]);
        return new ArrayList<Object>(Arrays.asList(args));
    }

    protected static double sum(Collection<?> list) {
        double acc = 0;
        if (list != null) for (Object o : list) acc += num(o);
        return acc;
    }

    protected static <T> double sum(Collection<T> list, Function<T, ?> fn) {
        double acc = 0;
        if (list != null) for (T o : list) acc += num(fn.apply(o));
        return acc;
    }

    /** A number truncated toward zero, 0 for anything that isn't one (form values arrive as strings). */
    protected static int toInt(Object v) { return (int) num(v); }

    /** a / b rounded up (page counts): ceilDiv(31, 15) is 3. 0 when b is not positive. */
    protected static int ceilDiv(Object a, Object b) {
        int d = toInt(b);
        if (d <= 0) return 0;
        return (int) Math.ceil(toInt(a) / (double) d);
    }

    /** The integers from..to, both included; empty when to is less than from. */
    protected static List<Integer> range(Object from, Object to) {
        int a = toInt(from), b = toInt(to);
        List<Integer> out = new ArrayList<>();
        for (int i = a; i <= b; i++) out.add(i);
        return out;
    }

    /** Elements [from, to) as a new list, with both bounds clamped to the list, like JavaScript's Array.slice. */
    protected static <T> List<T> slice(Collection<T> list, Object from, Object to) {
        List<T> src = list != null ? new ArrayList<>(list) : new ArrayList<T>();
        int n = src.size();
        int a = Math.max(0, Math.min(n, toInt(from)));
        int b = to == null ? n : Math.max(a, Math.min(n, toInt(to)));
        return new ArrayList<>(src.subList(a, b));
    }

    protected static <T> List<T> slice(Collection<T> list, Object from) { return slice(list, from, null); }

    /** A copy of the map with key set to value: state updates replace a map instead of changing it. */
    protected static Map<String, Object> withKey(Object m, Object key, Object value) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (m instanceof Map<?, ?>) for (Map.Entry<?, ?> e : ((Map<?, ?>) m).entrySet()) out.put(str(e.getKey()), e.getValue());
        out.put(str(key), value);
        return out;
    }

    /**
     * The problem per field of a failed validation, e.g. {"email": "email must be a valid email"}: what a
     * server function's validate(...) rejected, in a catch block in the browser or on the server. Empty for
     * any other error.
     */
    protected static Map<String, Object> fieldErrors(Object err) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!(err instanceof ValidationError)) return out;
        for (Map.Entry<String, Object> e : ((ValidationError) err).errors.entrySet()) {
            Object v = e.getValue();
            out.put(e.getKey(), v instanceof List ? (((List<?>) v).isEmpty() ? "" : ((List<?>) v).get(0)) : v);
        }
        return out;
    }

    /** A copy of the list without the elements equal (eq) to item. */
    protected static <T> List<T> without(Collection<T> list, Object item) {
        List<T> out = new ArrayList<>();
        if (list != null) for (T x : list) if (!eq(x, item)) out.add(x);
        return out;
    }

    // --- Framework & Full-Stack Battery Helpers ---

    protected static int zIndex(String layer) { return ZIndex.layer(layer, 0); }
    protected static int zIndex(String layer, int offset) { return ZIndex.layer(layer, offset); }
    protected static int zIndexNext(String layer) { return ZIndex.next(layer); }
    protected static void zIndexRelease(String layer, int val) { ZIndex.release(layer, val); }

    protected static LiveHub.Event liveNotify(String channel) { return liveNotify(channel, null); }
    protected static LiveHub.Event liveNotify(String channel, Object payload) {
        ComponentContext ctx = ComponentContext.current();
        LiveHub hub = ctx != null ? ctx.liveHub() : LiveHub.global();
        return hub.notify(channel, payload);
    }

    protected static void navigate(String url) {}
    protected static void navigate(String url, Map<String, Object> opts) {}

    protected static String env(String key, String defVal) { return LynEnv.get(key, defVal); }
    protected static String dispatchJob(String name, Map<String, Object> payload) { return LynQueue.dispatch(name, payload); }
    protected static Map<String, Object> jobProgress(String id) { return LynQueue.progress(id); }
    protected static void emitEvent(String name, Map<String, Object> payload) { LynEvents.emit(name, payload); }

    // --- Granular RBAC Permission Helpers (available in every .lynj component, JSX flow & server function) ---

    protected static boolean isAllowed(String permission) {
        return dev.lyn.Permissions.allowed(permission);
    }

    protected static boolean isAllowed(String permission, Object user) {
        return dev.lyn.Permissions.allowed(permission, user);
    }

    protected static boolean is_allowed(String permission) {
        return dev.lyn.Permissions.allowed(permission);
    }

    protected static boolean is_allowed(String permission, Object user) {
        return dev.lyn.Permissions.allowed(permission, user);
    }

    private static final Set<String> NUMERIC_RULES = Java8.setOf("int", "integer", "numeric");
    private static final Set<String> FLAG_RULES = Java8.setOf("required", "nullable", "string", "email", "int", "integer", "numeric");

    /**
     * Validates {@code data} against Laravel-style rules: required, nullable, string, email, int/integer, numeric,
     * min:N, max:N, in:a,b. With a numeric rule (or a numeric value), min/max compare the number; otherwise the
     * length. An unknown rule is a programming error (IllegalArgumentException), never a silent pass.
     */
    protected static Map<String, Object> validate(Map<String, Object> data, Map<String, String> rules) {
        Map<String, Object> errors = new LinkedHashMap<>();
        Map<String, Object> clean = new LinkedHashMap<>();
        Map<String, Object> input = data != null ? data : Collections.<String, Object>emptyMap();

        for (Map.Entry<String, String> entry : rules.entrySet()) {
            String field = entry.getKey();
            Object val = input.get(field);
            String sVal = val == null ? "" : String.valueOf(val);
            boolean present = val != null && !Java8.isBlank(sVal);
            String[] checks = entry.getValue() == null ? new String[0] : entry.getValue().split("\\|");
            boolean numeric = val instanceof Number;
            for (String raw : checks) {
                String chk = raw.trim();
                if (chk.isEmpty()) continue;
                if (NUMERIC_RULES.contains(chk)) numeric = true;
                else if (!FLAG_RULES.contains(chk) && !chk.startsWith("min:") && !chk.startsWith("max:") && !chk.startsWith("in:")) {
                    throw new IllegalArgumentException("Unknown validation rule '" + chk + "' for " + field);
                }
            }

            for (String raw : checks) {
                String chk = raw.trim();
                if ("required".equals(chk) && !present) {
                    errors.put(field, field + " is required");
                    break;
                }
                if (!present) continue;
                if (chk.startsWith("min:") || chk.startsWith("max:")) {
                    boolean isMin = chk.startsWith("min:");
                    double bound = Double.parseDouble(chk.substring(4).trim());
                    String n = chk.substring(4).trim();
                    if (numeric) {
                        Double num = toNumberOrNull(val, sVal);
                        if (num == null) { errors.put(field, field + " must be a number"); break; }
                        if (isMin ? num < bound : num > bound) {
                            errors.put(field, field + " must be " + (isMin ? "at least " : "at most ") + n); break;
                        }
                    } else {
                        int len = sVal.codePointCount(0, sVal.length());
                        if (isMin ? len < bound : len > bound) {
                            errors.put(field, field + " must be " + (isMin ? "at least " : "at most ") + n + " characters"); break;
                        }
                    }
                } else if ("email".equals(chk) && !isEmail(sVal)) {
                    errors.put(field, field + " must be a valid email"); break;
                } else if (("int".equals(chk) || "integer".equals(chk)) && !(val instanceof Integer || val instanceof Long || val instanceof Short || val instanceof Byte)
                        && !sVal.matches("^-?\\d+$")) {
                    errors.put(field, field + " must be an integer"); break;
                } else if ("numeric".equals(chk) && toNumberOrNull(val, sVal) == null) {
                    errors.put(field, field + " must be a number"); break;
                } else if ("string".equals(chk) && !(val instanceof String)) {
                    errors.put(field, field + " must be a string"); break;
                } else if (chk.startsWith("in:")) {
                    Set<String> allowed = new HashSet<>(Arrays.asList(chk.substring(3).split(",")));
                    if (!allowed.contains(sVal)) { errors.put(field, field + " must be one of: " + chk.substring(3)); break; }
                }
            }
            if (input.containsKey(field)) clean.put(field, val);
        }
        if (!errors.isEmpty()) throw new ValidationError(errors);
        return clean;
    }

    /** local@domain.tld without spaces, at most 254 characters (the longest address SMTP can carry); one linear pass. */
    static boolean isEmail(String s) {
        if (s.length() > 254) return false;
        int at = s.indexOf('@');
        if (at <= 0 || s.indexOf('@', at + 1) >= 0) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ' ' || (c >= 0x09 && c <= 0x0d)) return false;
        }
        // a dot with something on both sides of it, after the @
        int dot = s.indexOf('.', at + 2);
        return dot >= 0 && dot < s.length() - 1;
    }

    // Possessive quantifiers: nothing here can match a shorter run of digits, so never try (the greedy form is quadratic)
    private static final java.util.regex.Pattern NUMBER =
        java.util.regex.Pattern.compile("-?(?:\\d++\\.?+\\d*+|\\.\\d++)(?:[eE][-+]?+\\d++)?+");

    private static Double toNumberOrNull(Object val, String sVal) {
        if (val instanceof Number) {
            double d = ((Number) val).doubleValue();
            return Double.isNaN(d) || Double.isInfinite(d) ? null : d;
        }
        if (!NUMBER.matcher(sVal.trim()).matches()) return null;
        double d = Double.parseDouble(sVal.trim());
        return Double.isInfinite(d) ? null : d;
    }
}
