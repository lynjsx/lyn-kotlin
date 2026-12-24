package dev.lyn.runtime;

import dev.lyn.AdminRegistry.AdminMeta;
import dev.lyn.LynErrors.HttpError;
import dev.lyn.Permissions;
import dev.lyn.auth.LynAuth;
import dev.lyn.compiler.Analyzer.*;
import dev.lyn.http.LynRequest;
import dev.lyn.http.UploadedFile;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Registry of callable Java server RPC functions with auth, sliding-window rate limiting, and type coercion (Java 8+). */
public final class ServerRegistry {
    @FunctionalInterface
    public interface AuthChecker {
        boolean check(Object user, String ability);
    }

    public static final class Entry {
        private final String name;
        private final Object target;
        private final Method method;
        private final String file;
        private final int line;
        private final List<Param> params;
        private final AuthAnn auth;
        private final RateLimitAnn rateLimit;
        private final List<PermissionAnn> permissions;
        private final AdminMeta admin;
        private final String docSummary;
        private volatile boolean browser = true;

        public Entry(String name, Object target, Method method, String file, int line,
                     List<Param> params, AuthAnn auth, RateLimitAnn rateLimit) {
            this(name, target, method, file, line, params, auth, rateLimit, Collections.<PermissionAnn>emptyList(), null, "");
        }

        public Entry(String name, Object target, Method method, String file, int line,
                     List<Param> params, AuthAnn auth, RateLimitAnn rateLimit,
                     List<PermissionAnn> permissions, AdminMeta admin, String docSummary) {
            this.name = name;
            this.target = target;
            this.method = method;
            this.file = file;
            this.line = line;
            this.params = params;
            this.auth = auth;
            this.rateLimit = rateLimit;
            this.permissions = permissions != null ? new ArrayList<>(permissions) : Collections.<PermissionAnn>emptyList();
            this.admin = admin;
            this.docSummary = docSummary == null ? "" : docSummary;
        }

        public String name() { return name; }
        public Object target() { return target; }
        public Method method() { return method; }
        public String file() { return file; }
        public int line() { return line; }
        public List<Param> params() { return params; }
        public AuthAnn auth() { return auth; }
        public RateLimitAnn rateLimit() { return rateLimit; }
        public List<PermissionAnn> permissions() { return permissions; }
        public AdminMeta admin() { return admin; }
        public String docSummary() { return docSummary; }

        /**
         * Whether browser code calls this function. A project registers every public function, but /_lyn/rpc serves
         * only the ones some handler, call() callback or live() calls; the others answer only signed mesh calls
         * (LynService.call), tests and server code. Entries registered by hand are browser-callable.
         */
        public boolean browser() { return browser; }
        public Entry browser(boolean called) { this.browser = called; return this; }
        private String service;
        /** @Service name, or null: once LynService knows that service's address, this function's RPCs are sent there. */
        public String service() { return service; }
        public Entry service(String name) { this.service = name; return this; }
        private List<String> middleware = Collections.emptyList();
        /** @Middleware names on this function, outermost first: they run around its RPC and mesh calls. */
        public List<String> middleware() { return middleware; }
        public Entry middleware(List<String> names) { this.middleware = names == null ? Collections.<String>emptyList() : new ArrayList<>(names); return this; }
    }

    private final Map<String, Entry> fns = new LinkedHashMap<>();
    private static final class RateBucket {
        final Deque<Long> hits = new ArrayDeque<>();
        volatile long windowMs;
    }

    private final Map<String, RateBucket> rateCounts = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong nextPrune = new java.util.concurrent.atomic.AtomicLong();
    private volatile AuthChecker authChecker;

    public void setAuthChecker(AuthChecker checker) { this.authChecker = checker; }
    public AuthChecker authChecker() { return this.authChecker; }

    public void register(Entry entry) { fns.put(entry.name(), entry); }
    public boolean has(String name) { return fns.containsKey(name); }
    public Entry get(String name) { return fns.get(name); }
    public List<Entry> all() {
        List<Entry> list = new ArrayList<>(fns.values());
        list.sort(Comparator.comparing(Entry::name));
        return list;
    }

    /** The functions browser code calls: what /_lyn/rpc serves to visitors. */
    public List<Entry> browserCalled() {
        List<Entry> list = new ArrayList<>();
        for (Entry e : all()) if (e.browser()) list.add(e);
        return list;
    }

    public Object invoke(String name, List<Object> args, Object user, String clientIp) {
        return invoke(name, args, user, clientIp, null);
    }

    /**
     * Calls a server function with positional arguments. A LynRequest parameter gets req (the RPC's own request) and
     * takes no argument: the arguments fill the other parameters in order. Missing trailing arguments are null (0,
     * false for primitives) or the parameter's default.
     */
    public Object invoke(String name, List<Object> args, Object user, String clientIp, LynRequest req) {
        Entry entry = fns.get(name);
        if (entry == null) throw new HttpError("Unknown server function: " + name, 404);

        checkGuards(entry, user, clientIp, req);

        List<Object> provided = args != null ? args : Collections.<Object>emptyList();
        List<Param> declared = entry.params() != null ? entry.params() : Collections.<Param>emptyList();
        Class<?>[] pTypes = entry.method().getParameterTypes();
        Map<String, Object> given = new LinkedHashMap<>();
        int next = 0;
        for (int i = 0; i < declared.size() && i < pTypes.length; i++) {
            if (pTypes[i] == LynRequest.class) given.put(declared.get(i).name(), req);
            else if (next < provided.size()) given.put(declared.get(i).name(), provided.get(next++));
        }
        if (next < provided.size()) throw new HttpError(name + "() takes " + next + " argument(s), got " + provided.size(), 400);
        return call(entry.method(), entry.target(), declared, given);
    }

    /** Calls a function of the app by names; defaults, types and null are the language's own (HostValues). */
    public static Object call(Method method, Object target, List<Param> params, Map<String, Object> given) {
        try {
            return HostValues.INSTANCE.call(method, target, params, given, true);
        } catch (InvocationTargetException ite) {
            Throwable cause = LynSourceMap.apply(ite.getCause());
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw new RuntimeException(cause != null ? cause.getMessage() : "RPC error", cause);
        }
    }

    /** Invokes a compiled method with named arguments (used by /_lyn/admin/api/invoke). */
    public Object invokeNamed(String name, Object target, Method method, List<Param> declaredParams,
                              AuthAnn auth, List<PermissionAnn> permissions, RateLimitAnn rateLimit,
                              Map<String, Object> namedArgs, Object user, String clientIp, LynRequest req) {
        return invokeNamed(name, target, method, declaredParams, auth, permissions, rateLimit, namedArgs, user, clientIp, req,
            "admin:" + name);
    }

    /** invokeNamed for a registered RPC function: shares the rate-limit bucket of {@link #invoke} (positional arguments). */
    public Object invokeNamed(Entry entry, Map<String, Object> namedArgs, Object user, String clientIp, LynRequest req) {
        checkAdminAbility(entry.admin(), user);
        return invokeNamed(entry.name(), entry.target(), entry.method(), entry.params(), entry.auth(), entry.permissions(),
            entry.rateLimit(), namedArgs, user, clientIp, req, entry.name());
    }

    private Object invokeNamed(String name, Object target, Method method, List<Param> declaredParams,
                               AuthAnn auth, List<PermissionAnn> permissions, RateLimitAnn rateLimit,
                               Map<String, Object> namedArgs, Object user, String clientIp, LynRequest req, String rateKey) {
        checkAuth(auth, user);
        checkPermissions(permissions, user);
        if (req == null || !req.forwarded) checkRateLimit(rateKey, rateLimit, clientIp);

        Class<?>[] pTypes = method.getParameterTypes();
        List<Param> declared = declaredParams != null ? declaredParams : Collections.<Param>emptyList();
        Map<String, Object> given = new LinkedHashMap<>(namedArgs != null ? namedArgs : Collections.<String, Object>emptyMap());
        for (int i = 0; i < pTypes.length && i < declared.size(); i++) {
            String pname = declared.get(i).name();
            if (pTypes[i] == LynRequest.class) given.put(pname, req);
            else if (pTypes[i] == UploadedFile.class && !(given.get(pname) instanceof UploadedFile)) given.put(pname, req != null ? req.file(pname) : null);
        }
        return call(method, target, declared, given);
    }

    /** Evaluates a simple Java literal default expression from a .lynk parameter (e.g. "member", 0, true, null). */
    public static Object parseDefaultLiteral(String expr) {
        if (expr == null) return null;
        String t = expr.trim();
        if (t.isEmpty() || "null".equals(t)) return null;
        if ("true".equals(t)) return Boolean.TRUE;
        if ("false".equals(t)) return Boolean.FALSE;
        if ((t.startsWith("\"") && t.endsWith("\"")) || (t.startsWith("'") && t.endsWith("'"))) {
            return t.substring(1, t.length() - 1)
                .replace("\\\"", "\"")
                .replace("\\'", "'")
                .replace("\\n", "\n")
                .replace("\\t", "\t")
                .replace("\\\\", "\\");
        }
        if (t.matches("-?\\d+[lL]?")) {
            String digits = t.endsWith("L") || t.endsWith("l") ? t.substring(0, t.length() - 1) : t;
            try { return Long.parseLong(digits); } catch (NumberFormatException ignored) {}
        }
        if (t.matches("-?\\d+\\.\\d+[dDfF]?")) {
            String digits = t.replaceAll("[dDfF]$", "");
            try { return Double.parseDouble(digits); } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    /** Every guard of a function: @Auth, @Admin(ability), @Permission, then @RateLimit. */
    public void checkGuards(Entry entry, Object user, String clientIp, LynRequest req) {
        checkAuth(entry.auth(), user);
        checkAdminAbility(entry.admin(), user);
        checkPermissions(entry.permissions(), user);
        if (req == null || !req.forwarded) checkRateLimit(entry.name(), entry.rateLimit(), clientIp);
    }

    /** Enforces an @Auth annotation (null: public). 401 for guests, 403 when the ability check fails. */
    public void checkAuth(AuthAnn auth, Object user) {
        if (auth == null) return;
        if (authChecker != null) {
            if (!authChecker.check(user, auth.ability())) {
                throw new HttpError(user != null ? "Forbidden" : "Authentication required", user != null ? 403 : 401);
            }
            return;
        }
        if (user == null) {
            throw new HttpError("Authentication required", 401);
        }
        if (auth.ability() != null && !auth.ability().isEmpty() && !LynAuth.can(auth.ability(), user)) {
            throw new HttpError("Forbidden", 403);
        }
    }

    /**
     * {@code @Admin(ability = ...)} holds for a function's own address too (its @Route, /_lyn/rpc), not only for the
     * Admin Console, which checks it itself.
     */
    public void checkAdminAbility(AdminMeta admin, Object user) {
        if (admin != null && admin.ability != null) checkAuth(new AuthAnn(admin.ability), user);
    }

    /** Enforces repeatable @Permission annotations (401 for guests, 403 for missing permission). */
    public void checkPermissions(List<PermissionAnn> perms, Object user) {
        if (perms == null || perms.isEmpty()) return;
        for (PermissionAnn p : perms) {
            if (!p.enforce()) continue;
            if (!Permissions.allowed(p.key(), user)) {
                if (user == null) {
                    throw new HttpError("Authentication required", 401);
                }
                throw new HttpError("Missing permission '" + p.key() + "'", 403);
            }
        }
    }

    /** Returns the HTTP status an @Auth check would fail with, or 0 when it passes. */
    public int authStatus(AuthAnn auth, Object user) {
        try {
            checkAuth(auth, user);
            return 0;
        } catch (HttpError e) {
            return e.status;
        }
    }

    /** Sliding-window rate limit keyed by name and client IP (null limit: no-op). */
    public void checkRateLimit(String name, RateLimitAnn limit, String clientIp) {
        if (limit == null) return;
        String key = name + "|" + dev.lyn.http.LynApp.rateLimitAddress(clientIp);
        long now = System.currentTimeMillis();
        long window = limit.perSeconds() * 1000L;
        if (rateCounts.size() > MAX_RATE_KEYS) pruneRateCounts(now);
        RateBucket bucket = rateCounts.computeIfAbsent(key, k -> new RateBucket());
        bucket.windowMs = window;
        Deque<Long> q = bucket.hits;
        synchronized (bucket) {
            while (!q.isEmpty() && q.peekFirst() < now - window) q.pollFirst();
            if (q.size() >= limit.max()) {
                throw new HttpError("Rate limit exceeded for " + name + "()", 429);
            }
            q.addLast(now);
        }
        if (window > 0 && sharedCount(key, window, now) > limit.max()) {
            throw new HttpError("Rate limit exceeded for " + name + "()", 429);
        }
    }

    /**
     * Hits of this key in the current window counted in LynCache when its store is shared between processes (Redis, a
     * directory): otherwise N nodes allow N times the limit. 0 when it isn't shared, or can't be reached (this
     * process's own count still holds).
     */
    public static long sharedCount(String key, long windowMs, long nowMs) {
        dev.lyn.cache.LynCache.Store store = dev.lyn.cache.LynCache.store();
        if (store == null || !store.shared()) return 0L;
        try {
            return store.increment("lyn:rate:" + (nowMs / windowMs) + ":" + key, 1, (int) Math.min(Integer.MAX_VALUE, windowMs / 1000L + 1));
        } catch (RuntimeException e) {
            warnShared(e);
            return 0L;
        }
    }

    private static volatile long nextSharedWarning;

    private static void warnShared(RuntimeException e) {
        long now = System.currentTimeMillis();
        if (now < nextSharedWarning) return;
        nextSharedWarning = now + 60_000L;
        System.err.println("[lyn] the shared cache can't be reached; rate limits hold per process: " + dev.lyn.util.LogText.line(e.getMessage()));
    }

    private static final int MAX_RATE_KEYS = 10_000;

    /** Drops buckets whose hits have all left their own window; at most one scan a second, whoever asks. */
    private void pruneRateCounts(long now) {
        long due = nextPrune.get();
        if (now < due || !nextPrune.compareAndSet(due, now + 1000L)) return;
        Iterator<RateBucket> it = rateCounts.values().iterator();
        while (it.hasNext()) {
            RateBucket b = it.next();
            synchronized (b) {
                Long last = b.hits.peekLast();
                if (last == null || last < now - b.windowMs) it.remove();
            }
        }
    }

    int rateKeyCount() { return rateCounts.size(); }

    public static Object coerce(Object raw, Class<?> target) { return coerce(raw, target, "argument"); }

    /**
     * Converts a JSON/form value to a Java parameter type, strictly: integers must be whole and in range, decimals
     * finite, booleans a recognised word, and structured values must match the declared type. Anything else is a
     * 400 naming the parameter (never a silent wrap-around, a toString() of a map, or a 500).
     */
    public static Object coerce(Object raw, Class<?> target, String pname) {
        Object own = HostValues.INSTANCE.coerce(raw, target, pname);
        if (own != HostValues.NOT_MINE) return own;
        if (raw == null) {
            if (!target.isPrimitive()) return null;
            if (target == boolean.class) return false;
            if (target == char.class) return '\0';
            if (target == long.class) return 0L;
            if (target == double.class) return 0.0;
            if (target == float.class) return 0.0f;
            if (target == short.class) return (short) 0;
            if (target == byte.class) return (byte) 0;
            return 0;
        }
        Class<?> t = box(target);
        // JSON has no NaN or Infinity: a number too large for a double (1e309) parses as Infinity
        if ((raw instanceof Double && !isFinite((Double) raw)) || (raw instanceof Float && !isFinite((Float) raw))) {
            throw bad(pname, "a finite number");
        }
        // An integer past long's range (12345678901234567890) is a BigInteger: it fits only what can hold it
        if (raw instanceof java.math.BigInteger && t != java.math.BigInteger.class && t != java.math.BigDecimal.class
            && t != Object.class && t != Number.class && t != String.class) {
            if (t == Double.class || t == Float.class) return t == Double.class ? (Object) ((java.math.BigInteger) raw).doubleValue() : (Object) ((java.math.BigInteger) raw).floatValue();
            throw bad(pname, t == Long.class ? "an integer between " + Long.MIN_VALUE + " and " + Long.MAX_VALUE
                : t == Integer.class ? "an integer between " + Integer.MIN_VALUE + " and " + Integer.MAX_VALUE
                : "a " + target.getSimpleName());
        }
        if (t.isInstance(raw)) return raw;
        try {
            if (t == String.class) {
                if (raw instanceof Map<?, ?> || raw instanceof Collection<?>) throw bad(pname, "a string");
                return String.valueOf(raw);
            }
            if (t == Integer.class) return (int) integral(raw, Integer.MIN_VALUE, Integer.MAX_VALUE, pname);
            if (t == Long.class) return integral(raw, Long.MIN_VALUE, Long.MAX_VALUE, pname);
            if (t == Short.class) return (short) integral(raw, Short.MIN_VALUE, Short.MAX_VALUE, pname);
            if (t == Byte.class) return (byte) integral(raw, Byte.MIN_VALUE, Byte.MAX_VALUE, pname);
            if (t == Double.class) return decimal(raw, pname);
            if (t == Float.class) {
                double d = decimal(raw, pname);
                if (Math.abs(d) > Float.MAX_VALUE) throw bad(pname, "a number in range");
                return (float) d;
            }
            if (t == Boolean.class) {
                if (raw instanceof Number) {
                    double d = ((Number) raw).doubleValue();
                    if (d == 0 || d == 1) return d == 1;
                    throw bad(pname, "a boolean");
                }
                String v = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
                if (v.equals("true") || v.equals("1") || v.equals("yes") || v.equals("on")) return true;
                if (v.equals("false") || v.equals("0") || v.equals("no") || v.equals("off") || v.isEmpty()) return false;
                throw bad(pname, "a boolean");
            }
            if (t == Character.class) {
                String v = String.valueOf(raw);
                if (v.length() != 1 || raw instanceof Map<?, ?> || raw instanceof Collection<?>) throw bad(pname, "a single character");
                return v.charAt(0);
            }
            if (t == java.math.BigDecimal.class) {
                if (raw instanceof Map<?, ?> || raw instanceof Collection<?>) throw bad(pname, "a number");
                return boundedDecimal(raw, pname);
            }
            if (t == java.math.BigInteger.class) {
                if (raw instanceof Map<?, ?> || raw instanceof Collection<?>) throw bad(pname, "an integer");
                return boundedDecimal(raw, pname).toBigIntegerExact();
            }
            if (t.isEnum()) {
                String v = String.valueOf(raw).trim();
                for (Object c : t.getEnumConstants()) if (((Enum<?>) c).name().equals(v)) return c;
                throw bad(pname, "one of " + Arrays.toString(t.getEnumConstants()));
            }
        } catch (HttpError e) {
            throw e;
        } catch (RuntimeException e) {
            throw bad(pname, "a valid " + target.getSimpleName());
        }
        throw bad(pname, "a " + target.getSimpleName());
    }

    private static HttpError bad(String pname, String expected) {
        return new HttpError("Invalid value for '" + pname + "': expected " + expected, 400);
    }

    private static boolean isFinite(double d) { return !Double.isNaN(d) && !Double.isInfinite(d); }

    /** Longest number text a parameter accepts, and how far an exponent may move the point: 1e64000000 is 10 characters
     *  that take BigDecimal 18 seconds to write out, and parsing long digit strings is quadratic. */
    private static final int MAX_NUMBER_CHARS = 1_000;

    private static java.math.BigDecimal boundedDecimal(Object raw, String pname) {
        String s = String.valueOf(raw).trim();
        if (s.length() > MAX_NUMBER_CHARS) throw bad(pname, "a number of at most " + MAX_NUMBER_CHARS + " characters");
        java.math.BigDecimal bd = new java.math.BigDecimal(s);
        if (Math.abs((long) bd.scale()) > MAX_NUMBER_CHARS) throw bad(pname, "a number in range");
        return bd;
    }

    private static long integral(Object raw, long min, long max, String pname) {
        if (raw instanceof Map<?, ?> || raw instanceof Collection<?> || raw instanceof Boolean) throw bad(pname, "an integer");
        java.math.BigDecimal bd;
        if (raw instanceof Integer || raw instanceof Long || raw instanceof Short || raw instanceof Byte) {
            bd = java.math.BigDecimal.valueOf(((Number) raw).longValue());
        } else if (raw instanceof Number) {
            double d = ((Number) raw).doubleValue();
            if (!isFinite(d)) throw bad(pname, "an integer");
            bd = boundedDecimal(raw, pname);
        } else {
            bd = boundedDecimal(raw, pname);
        }
        java.math.BigInteger bi;
        try { bi = bd.toBigIntegerExact(); } catch (ArithmeticException e) { throw bad(pname, "a whole number"); }
        if (bi.compareTo(java.math.BigInteger.valueOf(min)) < 0 || bi.compareTo(java.math.BigInteger.valueOf(max)) > 0) {
            throw bad(pname, "an integer between " + min + " and " + max);
        }
        return bi.longValue();
    }

    private static double decimal(Object raw, String pname) {
        if (raw instanceof Map<?, ?> || raw instanceof Collection<?> || raw instanceof Boolean) throw bad(pname, "a number");
        double d = raw instanceof Number ? ((Number) raw).doubleValue() : Double.parseDouble(String.valueOf(raw).trim());
        if (!isFinite(d)) throw bad(pname, "a finite number");
        return d;
    }

    /** The class a value of type c is at runtime (int.class -> Integer.class). */
    public static Class<?> boxed(Class<?> c) { return box(c); }

    private static Class<?> box(Class<?> c) {
        if (!c.isPrimitive()) return c;
        if (c == int.class) return Integer.class;
        if (c == long.class) return Long.class;
        if (c == double.class) return Double.class;
        if (c == float.class) return Float.class;
        if (c == boolean.class) return Boolean.class;
        if (c == short.class) return Short.class;
        if (c == byte.class) return Byte.class;
        if (c == char.class) return Character.class;
        return c;
    }
}
