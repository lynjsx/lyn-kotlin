package dev.lyn.runtime;

import dev.lyn.LynErrors.HttpError;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Server context set in src/AppSetup: values (or per-request resolvers) every component and server function can read
 * with {@link #get}, and that a component's {@code context("key", def)} starts from. A policy keeps a key on the
 * server ({@link Policy#serverOnly}), or limits which components may bind it ({@link Policy#allow},
 * {@link Policy#guard}).
 *
 * <pre>
 * LynContext.set("locale", "en");
 * LynContext.define("plan", () -&gt; billing.planOf(LynAuth.user()));          // once per request, when first read
 * LynContext.set("stripeKey", LynEnv.require("STRIPE_SECRET")).serverOnly();
 * LynContext.define("metrics", Metrics::now).allow("Admin*");
 * </pre>
 */
public final class LynContext {
    private LynContext() {}

    public static final class Policy {
        private volatile boolean serverOnly;
        private volatile List<String> allow = Collections.emptyList();
        private volatile Predicate<String> guard;

        /** get() reads it; no component may bind it with context(...), so it never reaches a browser. */
        public Policy serverOnly() { this.serverOnly = true; return this; }

        /** Only these components (names, or patterns with *) may bind it with context(...). */
        public Policy allow(String... components) { this.allow = Arrays.asList(components); return this; }

        /** Asked with the component's name before a component binds it: false refuses. */
        public Policy guard(Predicate<String> guard) { this.guard = guard; return this; }
    }

    private static final Map<String, Object> VALUES = new ConcurrentHashMap<>();
    private static final Map<String, Supplier<Object>> RESOLVERS = new ConcurrentHashMap<>();
    private static final Map<String, Policy> POLICIES = new ConcurrentHashMap<>();
    private static final Object NULL = new Object();

    /** A value for every request. */
    public static Policy set(String key, Object value) {
        RESOLVERS.remove(key);
        VALUES.put(key, value == null ? NULL : value);
        return POLICIES.computeIfAbsent(key, k -> new Policy());
    }

    /** A value computed once per request, when first read (the signed-in user's plan, the tenant). */
    public static Policy define(String key, Supplier<Object> resolver) {
        VALUES.remove(key);
        RESOLVERS.put(key, resolver);
        return POLICIES.computeIfAbsent(key, k -> new Policy());
    }

    public static boolean has(String key) { return VALUES.containsKey(key) || RESOLVERS.containsKey(key); }

    /** The key's value on the server (policies don't apply: this is server code), or def. */
    public static Object get(String key, Object def) {
        Object v = VALUES.get(key);
        if (v != null) return v == NULL ? null : v;
        Supplier<Object> r = RESOLVERS.get(key);
        if (r == null) return def;
        ComponentContext ctx = ComponentContext.current();
        if (ctx == null) return r.get();
        Map<String, Object> cache = ctx.contextStore().resolved();
        if (cache.containsKey(key)) return cache.get(key);
        Object value = r.get();
        cache.put(key, value);
        return value;
    }

    /** Whether component may bind key with context(...): false for a server-only key, or one its policy refuses. */
    public static boolean canBind(String key, String component) {
        Policy p = POLICIES.get(key);
        if (p == null) return true;
        if (p.serverOnly) return false;
        if (!p.allow.isEmpty() && (component == null || !matches(component, p.allow))) return false;
        Predicate<String> g = p.guard;
        return g == null || g.test(component);
    }

    /** Throws 403 when component may not bind key. */
    public static void checkBind(String key, String component) {
        if (canBind(key, component)) return;
        Policy p = POLICIES.get(key);
        throw new HttpError(p != null && p.serverOnly
            ? "Context '" + key + "' is server-only: read it with LynContext.get(...), not context(...) in <" + component + ">"
            : "Component <" + component + "> is not allowed to use context '" + key + "'", 403);
    }

    private static boolean matches(String component, List<String> patterns) {
        for (String p : patterns) {
            String rx = java.util.regex.Pattern.quote(p).replace("*", "\\E.*\\Q");
            if (component.matches(rx)) return true;
        }
        return false;
    }

    public static void reset() {
        VALUES.clear();
        RESOLVERS.clear();
        POLICIES.clear();
    }
}
