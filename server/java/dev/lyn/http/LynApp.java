package dev.lyn.http;

import dev.lyn.*;
import dev.lyn.LynErrors.*;
import dev.lyn.LynProject.*;
import dev.lyn.admin.AdminPanel;
import dev.lyn.auth.LynAuth;
import dev.lyn.compiler.Analyzer.Param;
import dev.lyn.compiler.Analyzer.PermissionAnn;
import dev.lyn.db.LynDb;
import dev.lyn.json.LynJson;
import dev.lyn.runtime.*;
import dev.lyn.studio.Impersonation;
import dev.lyn.studio.Mask;
import dev.lyn.studio.Profiler;
import dev.lyn.util.Java8;
import dev.lyn.util.LogText;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Function;
import java.util.regex.*;

/** Full-stack Lyn Kotlin HTTP Application handling pages, RPCs, live() SSE/ETag, Studio, uploads, and middleware (Java 8+). */
public final class LynApp {
    @FunctionalInterface
    public interface Middleware {
        LynResponse apply(LynRequest req, Function<LynRequest, LynResponse> next);
    }

    private static final Map<String, String> MIME = Java8.stringMap(
        "html", "text/html; charset=utf-8",
        "css", "text/css; charset=utf-8",
        "js", "application/javascript; charset=utf-8",
        "json", "application/json; charset=utf-8",
        "svg", "image/svg+xml",
        "png", "image/png",
        "jpg", "image/jpeg",
        "jpeg", "image/jpeg",
        "gif", "image/gif",
        "webp", "image/webp",
        "ico", "image/x-icon",
        "txt", "text/plain; charset=utf-8",
        "xml", "application/xml; charset=utf-8",
        "woff2", "font/woff2"
    );

    private static final Pattern ASSET_RE = Pattern.compile("\\A/_lyn/assets/([A-Za-z0-9_-]+)\\.js\\z");

    private final LynConfig config;
    private final LynProject project;
    private final Profiler profiler = new Profiler();
    private final LynStudio studio;
    /** app.studio(guard) turned Studio on, whatever the environment. */
    private volatile boolean studioOpened;
    private volatile AdminPanel adminPanel;
    private final List<Middleware> middlewares = new ArrayList<>();

    public LynApp(LynConfig config) {
        this(config, new LynProject(config).load());
    }

    public LynApp(LynConfig config, LynProject project) {
        this.config = config;
        this.project = project;
        profiler.recordCompile(project.lastBuildMs(), project.compiledFiles().size(), project.compiledFiles().size());
        this.studio = new LynStudio(project, profiler).app(this::middlewareNames, this::effectiveUser);
        if (config.dev && !LynConfig.isProductionEnv()) {
            this.adminPanel = new AdminPanel(project, AdminPanel.config()
                .defaultTitle(adminTitle())
                .allowLoopbackDev(true)
                .rpcPath(config.rpcPath)
                .studioUrl(() -> studioOn() ? LynStudio.PREFIX : null)
                .middleware(this::withRouteMiddleware)
            );
        }
        connectProjectDatabase(); // before the setup too: it may make tables
        runBootstrap();
        connectProjectDatabase();
        // Jobs of an app are on disk, so that they outlive the server and `lynk queue:work` sees them
        if (!dev.lyn.queue.LynQueue.manager().handlerNames().isEmpty() && dev.lyn.queue.LynQueue.manager().storageDir() == null
            && java.nio.file.Files.isRegularFile(config.root.resolve("lyn.json"))) dev.lyn.queue.LynQueue.useDirectory(config.root.resolve(".lyn-queue"));
    }

    /**
     * lyn.json's "database", when the bootstrap connected none: the SQLite file becomes LynDb's default connection,
     * opened on the first query (it runs the sqlite3 command-line program, or a SQLite JDBC driver on the classpath).
     */
    private void connectProjectDatabase() {
        if (config.database != null && !LynDb.hasConnection() && LynDb.sqliteAvailable()) {
            final Path file = config.database;
            LynDb.register("default", LynDb.Dialect.SQLITE, () -> LynDb.openSqlite(file.toString()));
        }
    }

    /** The class lyn.json's "bootstrap" names, or app/AppSetup.kt by convention. */
    public static final String DEFAULT_BOOTSTRAP = "app.AppSetupKt";

    /**
     * Runs the project's setup class once: {@code public static void configure(LynApp app)}. This is where an app
     * served by {@code lynk serve} adds sessions, middleware, an auth checker or its live allowlist. A class that
     * lyn.json names but that can't be found or run stops startup; the default name is optional.
     */
    private void runBootstrap() {
        String name = project.bootstrapClass();
        Class<?> cls = project.projectClass(name != null ? name : DEFAULT_BOOTSTRAP);
        if (cls == null) {
            if (name == null) return;
            throw new IllegalStateException("lyn.json \"bootstrap\": no class " + name
                + " in app/ (put it in app/ with its package, e.g. app/AppSetup.kt with `package app`)");
        }
        java.lang.reflect.Method configure;
        try {
            configure = cls.getMethod("configure", LynApp.class);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("Bootstrap class " + cls.getName() + " needs a top-level fun configure(app: LynApp)");
        }
        if (!java.lang.reflect.Modifier.isStatic(configure.getModifiers())) {
            throw new IllegalStateException("Bootstrap class " + cls.getName() + ": configure(app: LynApp) must be a top-level function");
        }
        try {
            configure.invoke(null, this);
        } catch (InvocationTargetException e) {
            Throwable c = e.getCause();
            if (c instanceof RuntimeException) throw (RuntimeException) c;
            if (c instanceof Error) throw (Error) c;
            throw new IllegalStateException("Bootstrap " + cls.getName() + ".configure failed: " + c, c);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Bootstrap " + cls.getName() + ".configure must be public", e);
        }
    }

    public static LynApp fromDir(Path dir) {
        return new LynApp(LynConfig.load(dir));
    }

    public LynConfig config() { return config; }
    public LynProject project() { return project; }
    public LynStudio studio() { return studio; }

    /**
     * Opens Lyn Studio at {@code /_lyn/studio} to the requests {@code guard} returns true for, wherever they come from
     * and in production too. Studio runs SQL, signs in as other users and writes files, so the guard must ask for more
     * than a signed-in user: {@code app.studio(req -> LynAuth.can("studio"))}. With {@code allowedHosts}, it answers
     * only at those host names.
     */
    public LynApp studio(java.util.function.Predicate<LynRequest> guard, String... allowedHosts) {
        if (guard == null) throw new IllegalArgumentException("app.studio(guard) needs a guard: it opens Studio to other computers");
        studio.guard(guard).allowedHosts(Arrays.asList(allowedHosts));
        studioOpened = true;
        return this;
    }

    private boolean studioOn() { return studioOpened || config.studioEnabled(); }

    private static boolean isStudio(String path) { return path.equals(LynStudio.PREFIX) || path.startsWith(LynStudio.PREFIX + "/"); }

    /** "<name> Admin" when lyn.json names the app. */
    private String adminTitle() { return config.name == null || config.name.trim().isEmpty() ? "Lyn Admin" : config.name.trim() + " Admin"; }
    public AdminPanel adminPanel() { return adminPanel; }

    /**
     * Enables or reconfigures the Application Admin Console at {@code /_lyn/admin}.
     * In production, at least one of guard, ability, authenticate, or LYN_ADMIN_PASSWORD(_HASH)
     * MUST be configured (fail-closed).
     */
    public LynApp admin() {
        return admin(AdminPanel.config());
    }

    public LynApp admin(String ability, String title) {
        return admin(AdminPanel.config().ability(ability).title(title));
    }

    public LynApp admin(AdminPanel.Config cfg) {
        AdminPanel.Config c = cfg != null ? cfg : AdminPanel.config();
        boolean hasExplicitAuth = c.guard() != null || c.ability() != null || c.authenticate() != null || AdminPanel.hasEnvCredentials();
        if (!hasExplicitAuth && LynConfig.isProductionEnv()) {
            throw new IllegalStateException(
                "Unguarded Lyn Admin (app.admin() without guard, ability, authenticate, or LYN_ADMIN_PASSWORD) is refused in production"
            );
        }
        if (!hasExplicitAuth) {
            c.allowLoopbackDev(true);
        }
        c.rpcPath(config.rpcPath);
        c.studioUrl(() -> studioOn() ? LynStudio.PREFIX : null);
        c.defaultTitle(adminTitle());
        c.middleware(this::withRouteMiddleware);
        this.adminPanel = new AdminPanel(project, c);
        return this;
    }

    public LynApp disableAdmin() {
        this.adminPanel = null;
        return this;
    }

    public LynApp use(Middleware mw) {
        middlewares.add(mw);
        return this;
    }

    private final Map<String, Middleware> namedMiddleware = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<Class<?>, Middleware> classMiddleware = Collections.synchronizedMap(new WeakHashMap<Class<?>, Middleware>());

    /**
     * Names a middleware for {@code @Middleware("name")} on pages, layouts, endpoints and server functions. Unlike
     * {@link #use}, it runs only on those routes, after their @Auth and @Permission checks.
     */
    public LynApp middleware(String name, Middleware mw) {
        if (name == null || name.trim().isEmpty() || mw == null) throw new IllegalArgumentException("middleware(name, mw) needs both");
        namedMiddleware.put(name.trim(), mw);
        return this;
    }

    /** A @Middleware entry: a registered name, or "AuditLog.class" (a class from app/ implementing Middleware). */
    private Middleware resolveMiddleware(String name) {
        Middleware mw = namedMiddleware.get(name);
        if (mw != null) return mw;
        if (name.endsWith(".class")) {
            String cn = name.substring(0, name.length() - ".class".length());
            Class<?> cls = project.projectClass(cn);
            if (cls == null && cn.indexOf('.') < 0) cls = project.projectClass("dev.lyn.compiled." + cn);
            if (cls != null && Middleware.class.isAssignableFrom(cls)) {
                synchronized (classMiddleware) {
                    mw = classMiddleware.get(cls);
                    if (mw == null) {
                        try {
                            mw = (Middleware) cls.getDeclaredConstructor().newInstance();
                        } catch (ReflectiveOperationException e) {
                            throw new IllegalStateException("@Middleware(" + name + "): " + cls.getName() + " needs a public no-argument constructor", e);
                        }
                        classMiddleware.put(cls, mw);
                    }
                }
                return mw;
            }
            throw new IllegalStateException("@Middleware(" + name + "): no class " + cn + " in app/ that implements LynApp.Middleware");
        }
        // Fail closed: a route that names a middleware nobody registered must not run without it
        throw new IllegalStateException("@Middleware(\"" + name + "\"): no middleware has this name; register it in AppSetup with app.middleware(\"" + name + "\", (req, next) -> ...)");
    }

    /** Runs {@code inner} inside the named middleware, the first name outermost. */
    private LynResponse withRouteMiddleware(List<String> names, LynRequest req, Function<LynRequest, LynResponse> inner) {
        if (names == null || names.isEmpty()) return inner.apply(req);
        Function<LynRequest, LynResponse> chain = inner;
        for (int i = names.size() - 1; i >= 0; i--) {
            final Middleware mw = resolveMiddleware(names.get(i));
            final Function<LynRequest, LynResponse> nextFn = chain;
            chain = r -> mw.apply(r, nextFn);
        }
        return chain.apply(req);
    }

    /** A route middleware that answered an RPC itself instead of calling next. */
    private static final class MiddlewareAnswer extends RuntimeException {
        final LynResponse response;
        MiddlewareAnswer(LynResponse response) { super("Refused by middleware", null, false, false); this.response = response; }
    }

    private Object invokeWithMiddleware(ServerRegistry.Entry entry, LynRequest req, Object activeUser, java.util.function.Supplier<Object> call) {
        if (entry.middleware().isEmpty() || req.forwarded) return call.get();
        // The function's own guards come first, as on pages and endpoints (they are checked again, without cost, inside)
        project.serverRegistry().checkAuth(entry.auth(), activeUser);
        project.serverRegistry().checkAdminAbility(entry.admin(), activeUser);
        project.serverRegistry().checkPermissions(entry.permissions(), activeUser);
        final Object[] box = new Object[1];
        final LynResponse done = LynResponse.text("", 200);
        LynResponse res = withRouteMiddleware(entry.middleware(), req, r -> { box[0] = call.get(); return done; });
        if (res != done) throw new MiddlewareAnswer(res);
        return box[0];
    }

    /**
     * Signs in the user of the session cookie ({@code null}: the one LynAuth.startSession sets), or of an
     * {@code Authorization: Bearer} token from LynAuth.issueApiToken.
     */
    public static Middleware sessionMiddleware(String cookieName) { return new SessionMiddleware(cookieName); }

    private static final class SessionMiddleware implements Middleware {
        private final String cookieName;
        private final Pattern cookie;

        SessionMiddleware(String cookieName) {
            this.cookieName = cookieName;
            this.cookie = Pattern.compile("(?:^|;\\s*)" + Pattern.quote(cookieName == null ? LynAuth.SESSION_COOKIE : cookieName) + "=([^;]+)");
        }

        @Override
        public LynResponse apply(LynRequest req, Function<LynRequest, LynResponse> next) {
            String hdr = req.header("cookie");
            if (hdr != null) {
                Matcher m = cookie.matcher(hdr);
                if (m.find()) {
                    Map<String, Object> data = LynAuth.decodeSession(m.group(1));
                    if (data != null) signIn(req, data);
                }
            }
            String authz = req.header("authorization");
            if (req.user == null && authz != null && authz.regionMatches(true, 0, "Bearer ", 0, 7)) {
                // API clients: a token from LynAuth.issueApiToken (no cookie, so no CSRF to fear)
                Map<String, Object> data = LynAuth.verifyToken(LynAuth.PURPOSE_API, authz.substring(7).trim());
                if (data != null) signIn(req, data);
            }
            return next.apply(req);
        }

        /** While Studio's "sign in as" is on, the session's user is the one behind it. */
        private static void signIn(LynRequest req, Map<String, Object> user) {
            if (req.impersonated != null) req.impersonator = user;
            else req.user = user;
        }

        @Override public String toString() { return cookieName == null ? "LynApp.sessionMiddleware" : "LynApp.sessionMiddleware(\"" + cookieName + "\")"; }
    }

    /** What Studio calls the middlewares of use(): their class, or their own toString. */
    private List<String> middlewareNames() {
        List<String> out = new ArrayList<>();
        for (Middleware mw : middlewares) {
            String cls = mw.getClass().getName(), own = String.valueOf(mw);
            if (!own.startsWith(cls + "@")) {
                out.add(own);
                continue;
            }
            int lambda = cls.indexOf("$$Lambda");
            String name = (lambda >= 0 ? cls.substring(0, lambda) : cls).replaceFirst("\\Adev\\.lyn\\.compiled\\.", "").replace('$', '.');
            out.add(lambda >= 0 ? name + " (lambda)" : name);
        }
        return out;
    }

    public LynResponse handle(LynRequest req) {
        // Server threads are pooled: LynAuth.login(), Page and z-index state belong to this request and must not be
        // there for the next visitor the thread serves. What the embedding app had set before comes back afterwards.
        if (req.path.length() > 1 && req.path.endsWith("/") && !req.path.endsWith("//")
            && !req.path.equals(config.rpcPath) && !req.path.equals(config.livePath)) {
            req.path = req.path.substring(0, req.path.length() - 1);
        }
        Runnable restoreUser = LynAuth.beginRequest(), restoreGrants = Permissions.beginRequest();
        Page.State prevPage = Page.enter(req.path, null);
        Page.snapshot().request = req;
        ZIndex.reset();
        try {
            return handleRequest(req);
        } finally {
            ZIndex.reset();
            Page.restore(prevPage);
            restoreGrants.run();
            restoreUser.run();
        }
    }

    private LynResponse handleRequest(LynRequest req) {
        long t0 = System.nanoTime();
        resolveClient(req, config.trustedProxies);

        boolean studioPath = isStudio(req.path), on = studioOn();
        // Studio's "sign in as": the user it chose, before the app's middleware looks for one
        if (on) Impersonation.apply(req);
        boolean recorded = on && !studioPath && !req.path.startsWith("/_lyn/admin")
            && !req.path.startsWith("/_lyn/assets") && !req.path.equals("/_lyn/hmr");
        Runnable stopRecording = null;
        if (recorded) {
            req.trace = new Profiler.Details();
            req.trace.queries = new ArrayList<>();
            stopRecording = LynDb.recordQueries(req.trace.queries);
        }

        LynResponse res;
        try {
            if (req.path.equals("/_lyn/hmr")) {
                // Handled BEFORE reloadIfChanged() so a broken .lynk still returns 200 with the updated code hash
                if ((req.method.equals("GET") || req.method.equals("HEAD")) && hmrAllowed(req)) {
                    res = LynResponse.json(project.hmrFingerprint(), 200, Java8.mapOf("Cache-Control", "no-store"));
                } else {
                    res = LynResponse.text("Not found", 404);
                }
            } else {
                long limit = config.bodyLimitFor(req.path, req.contentType());
                if (limit > 0 && req.rawBytes.length > limit) {
                    res = LynResponse.json(Java8.linkedMap("ok", false, "error", "Request body too large"), 413);
                } else {
                    // Studio compiles by itself: its page and Diagnostics must open while a file doesn't compile
                    if (config.hmrEnabled() && !req.path.startsWith("/_lyn/assets/") && !(on && studioPath) && project.reloadIfChanged()) {
                        profiler.recordCompile(project.lastBuildMs(), project.compiledFiles().size(), project.compiledFiles().size());
                    }
                    Function<LynRequest, LynResponse> chain = this::dispatch;
                    for (int i = middlewares.size() - 1; i >= 0; i--) {
                        final Middleware mw = middlewares.get(i);
                        final Function<LynRequest, LynResponse> nextFn = chain;
                        chain = r -> mw.apply(r, nextFn);
                    }
                    res = chain.apply(req);
                }
            }
        } catch (Throwable err) {
            traceError(req, err);
            res = handleError(err, req);
        } finally {
            if (stopRecording != null) stopRecording.run();
        }
        res = hardenResponse(res, req);
        if (config.hstsMaxAge > 0 && req.secure) {
            res.headerIfAbsent("Strict-Transport-Security", "max-age=" + config.hstsMaxAge + "; includeSubDomains");
        }

        double ms = (System.nanoTime() - t0) / 1_000_000.0;
        if (recorded) profiler.record(req, res, ms, req.trace, project.serverRegistry());
        return res;
    }

    /** Notes an unexpected error for the profiler; a 404 or a failed validation is an answer, not an error. */
    private static void traceError(LynRequest req, Throwable err) {
        if (req.trace == null || err instanceof ValidationError || (err instanceof HttpError && ((HttpError) err).status < 500)) return;
        req.trace.error = err.getMessage() != null ? err.getMessage() : err.toString();
    }

    private static void traceRoute(LynRequest req, String kind, String pattern, String handler, Map<String, String> params) {
        if (req.trace != null) req.trace.route = Java8.linkedMap("kind", kind, "pattern", pattern, "handler", handler,
            "params", params == null ? new LinkedHashMap<String, String>() : params);
    }

    private static void traceContext(LynRequest req, ComponentContext ctx) {
        if (req.trace != null && ctx != null) req.trace.context = ctx.contextStore().all();
    }

    /** Default security headers (never overriding the app's own) and CRLF-safe header values. */
    private LynResponse hardenResponse(LynResponse res, LynRequest req) {
        if (res == null) res = LynResponse.text("", 204);
        if (req.path.equals(config.rpcPath) || req.path.startsWith("/_lyn/studio")) {
            res.headerIfAbsent("Cache-Control", "no-store");
        } else if (req.user != null || req.header("cookie") != null || req.header("authorization") != null
            || res.header("Set-Cookie") != null) {
            // An answer to someone in particular: a shared cache (CDN, nginx proxy_cache) must not give it to others
            res.headerIfAbsent("Cache-Control", "private, no-cache");
        }
        res.headerIfAbsent("X-Content-Type-Options", "nosniff");
        res.headerIfAbsent("X-Frame-Options", "SAMEORIGIN");
        res.headerIfAbsent("Referrer-Policy", "strict-origin-when-cross-origin");
        res.headerIfAbsent("Cross-Origin-Opener-Policy", "same-origin");
        return res.sanitizeHeaders();
    }

    // ---------------------------------------------------------------------------------------------
    // Client address behind trusted proxies

    /**
     * Sets {@code req.clientIp} and {@code req.secure}. X-Forwarded-For (read right to left, skipping trusted
     * hops), X-Real-IP and X-Forwarded-Proto count only when the socket peer is one of {@code trusted}; otherwise
     * the socket address is the client and the headers are ignored.
     */
    public static void resolveClient(LynRequest req, List<String> trusted) {
        req.clientIp = req.remoteAddr;
        if (trusted == null || trusted.isEmpty() || !isTrustedProxy(req.remoteAddr, trusted)) return;
        String xff = req.header("x-forwarded-for");
        String client = null;
        if (xff != null) {
            String[] hops = xff.split(",");
            for (int i = hops.length - 1; i >= 0; i--) {
                String hop = hops[i].trim();
                if (ipBytes(hop) == null) break;          // garbage: stop at the last address we could trust
                client = hop;
                if (!isTrustedProxy(hop, trusted)) break; // the first untrusted hop is the client
            }
        } else if (req.header("x-real-ip") != null && ipBytes(req.header("x-real-ip").trim()) != null) {
            client = req.header("x-real-ip").trim();
        }
        if (client != null) req.clientIp = client;
        String proto = req.header("x-forwarded-proto");
        if (proto != null && proto.split(",")[0].trim().equalsIgnoreCase("https")) req.secure = true;
    }

    /** True when {@code ip} is listed in {@code trusted} (addresses or CIDR ranges such as 10.0.0.0/8, fd00::/8). */
    public static boolean isTrustedProxy(String ip, List<String> trusted) {
        byte[] addr = ipBytes(ip);
        if (addr == null || trusted == null) return false;
        for (String entry : trusted) {
            if (entry == null) continue;
            String e = entry.trim();
            int slash = e.indexOf('/');
            byte[] net = ipBytes(slash >= 0 ? e.substring(0, slash) : e);
            if (net == null || net.length != addr.length) continue;
            int bits = net.length * 8;
            if (slash >= 0) {
                try { bits = Integer.parseInt(e.substring(slash + 1).trim()); } catch (NumberFormatException nfe) { continue; }
                if (bits < 0 || bits > net.length * 8) continue;
            }
            boolean match = true;
            for (int b = 0; b < bits && match; b++) {
                int mask = 0x80 >>> (b % 8);
                match = (addr[b / 8] & mask) == (net[b / 8] & mask);
            }
            if (match) return true;
        }
        return false;
    }

    /** The bytes of an IP literal (never a DNS lookup), or null when {@code s} isn't one. */
    static byte[] ipBytes(String s) {
        if (s == null) return null;
        String a = s.trim();
        if (a.startsWith("[") && a.endsWith("]")) a = a.substring(1, a.length() - 1);
        int pct = a.indexOf('%');
        if (pct >= 0) a = a.substring(0, pct);
        if (a.isEmpty() || !a.matches("[0-9A-Fa-f:.]+")) return null;
        if (a.indexOf(':') < 0 && !a.matches("\\d{1,3}(?:\\.\\d{1,3}){3}")) return null;
        try {
            return java.net.InetAddress.getByName(a).getAddress();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The address a rate limit counts: an IPv4 address, or the /64 network of an IPv6 one. A single customer gets at
     * least a /64, so counting whole IPv6 addresses would give one visitor 2^64 separate limits.
     */
    public static String rateLimitAddress(String ip) {
        if (ip == null) return "127.0.0.1";
        if (ip.indexOf(':') < 0) return ip;
        byte[] b = ipBytes(ip);
        if (b == null || b.length != 16) return ip; // IPv4-mapped (::ffff:a.b.c.d) comes back as 4 bytes
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i++) sb.append(String.format("%02x", b[i]));
        return sb.append("/64").toString();
    }

    // ---------------------------------------------------------------------------------------------
    // Redirects

    private static final Pattern SCHEME_RE = Pattern.compile("\\A[A-Za-z][A-Za-z0-9+.-]*:");

    /**
     * Whether a server-side Page.redirect target stays on this app: a local path ("/x", never "//host" or
     * "/\\host"), a relative one, or an http(s) URL for this request's Host or a configured redirect_hosts entry.
     * Page.redirectExternal(url) skips this check.
     */
    boolean isAllowedRedirect(String url, LynRequest req) {
        // A browser drops spaces around an address: " //host" is "//host" to it
        if (url == null || url.isEmpty() || url.charAt(0) == ' ') return false;
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '\\') return false;
        }
        if (url.startsWith("/")) return Page.isLocalPath(url);
        if (!SCHEME_RE.matcher(url).find()) return true; // relative: "edit", "?page=2", "../list"
        try {
            java.net.URI u = new java.net.URI(url);
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            if ((!scheme.equals("http") && !scheme.equals("https")) || u.getHost() == null) return false;
            String host = u.getHost().toLowerCase(Locale.ROOT);
            if (config.redirectHosts.contains(host)) return true;
            String reqHost = req.header("host");
            if (reqHost == null) return false;
            String h = reqHost.trim().toLowerCase(Locale.ROOT);
            if (h.startsWith("[")) h = h.substring(1, Math.max(1, h.indexOf(']')));
            else if (h.indexOf(':') >= 0 && h.indexOf(':') == h.lastIndexOf(':')) h = h.substring(0, h.indexOf(':'));
            String uh = host.startsWith("[") ? host.substring(1, host.length() - 1) : host;
            return uh.equals(h);
        } catch (java.net.URISyntaxException e) {
            return false;
        }
    }

    /** Whether an address is this computer's; what a request says about its visitor is {@link LocalVisitor#isLocal}'s. */
    public static boolean isLoopback(String ip) { return LocalVisitor.isLoopback(ip); }

    /**
     * Cross-site request: the browser's Fetch Metadata says so, or (browsers without it) the Origin header names
     * another host than the request's own Host / X-Forwarded-Host, or is the opaque "null". Non-browser clients send
     * neither header and are not affected.
     */
    private boolean isCrossSite(LynRequest req) {
        if (!config.csrf) return false;
        String site = req.header("sec-fetch-site");
        if (site != null) return site.trim().equalsIgnoreCase("cross-site");
        String origin = req.header("origin");
        if (origin == null) return false;
        origin = origin.trim();
        if (origin.equalsIgnoreCase("null")) return true;
        String originHost;
        try {
            java.net.URI u = new java.net.URI(origin);
            if (u.getHost() == null) return true;
            originHost = u.getHost().toLowerCase(Locale.ROOT) + (u.getPort() > 0 ? ":" + u.getPort() : "");
        } catch (java.net.URISyntaxException e) {
            return true;
        }
        boolean sawHost = false;
        for (String h : new String[] { req.header("x-forwarded-host"), req.header("host") }) {
            if (h == null) continue;
            sawHost = true;
            String first = h.split(",")[0].trim().toLowerCase(Locale.ROOT);
            if (first.equals(originHost) || stripDefaultPort(first).equals(stripDefaultPort(originHost))) return false;
        }
        return sawHost; // no Host to compare against (in-process calls): can't tell, don't refuse
    }

    private static String stripDefaultPort(String hostPort) {
        return hostPort.endsWith(":80") || hostPort.endsWith(":443") ? hostPort.substring(0, hostPort.lastIndexOf(':')) : hostPort;
    }

    private static boolean isSafeMethod(String m) {
        return m.equals("GET") || m.equals("HEAD") || m.equals("OPTIONS");
    }

    private static LynResponse forbidden(String msg) {
        return LynResponse.json(Java8.linkedMap("ok", false, "error", msg), 403);
    }

    /**
     * HMR answers only a local developer in dev mode (never in production): dev enabled, non-production
     * environment, a visitor at this computer, local Host header, and no cross-site Origin / Sec-Fetch-Site.
     */
    public boolean hmrAllowed(LynRequest req) {
        if (!config.hmrEnabled()) return false;
        if (!LocalVisitor.isLocal(req)) return false;
        String site = req.header("sec-fetch-site");
        if (site != null && site.trim().equalsIgnoreCase("cross-site")) return false;
        String origin = req.header("origin");
        if (origin != null) {
            try {
                java.net.URI o = new java.net.URI(origin.trim());
                if (o.getHost() == null || !isLocalHostHeader(o.getHost(), config.studioHosts)) return false;
            } catch (java.net.URISyntaxException e) {
                return false;
            }
        }
        return isLocalHostHeader(req.header("host"), config.studioHosts);
    }

    /** Host header (port stripped) is localhost, *.localhost, 127.x.x.x, [::1], or listed in {@code extra}. */
    public static boolean isLocalHostHeader(String hostHeader, List<String> extra) {
        if (hostHeader == null) return true; // HTTP/1.0 clients and in-process tests send none
        return LocalVisitor.isLocalHost(hostHeader) || (extra != null && extra.contains(LocalVisitor.hostName(hostHeader)));
    }

    private LynResponse dispatch(LynRequest req) {
        String path = req.path;
        String method = req.method;
        if (req.impersonated != null) {
            // An app's own middleware may have put its user in place of the one chosen in Studio
            if (req.user != req.impersonated) req.impersonator = req.user;
            else if (req.impersonator == null) req.impersonator = LynAuth.user(); // ...or signed it in with LynAuth.login()
            req.user = req.impersonated;
            LynAuth.login(req.impersonated);
        }

        if (path.equals("/_lyn/health")) {
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("ok", true);
            h.put("framework", "lyn-kotlin");
            if (config.dev) {
                h.put("version", LynConfig.VERSION);
                h.put("java", System.getProperty("java.version"));
            }
            h.put("hash", project.versionHash());
            return LynResponse.json(h);
        }

        if (adminPanel != null && adminPanel.handles(path)) {
            return adminPanel.handle(req);
        }

        if (path.startsWith("/_lyn/storage/") && isSafeMethod(method)) {
            return serveSignedFile(req);
        }

        if (studioOn() && isStudio(path)) return studio.handle(req); // its own checks: see LynStudio.refusal

        Matcher am = ASSET_RE.matcher(path);
        if (method.equals("GET") && am.matches()) {
            String js = BrowserRuntime.assetJs(am.group(1));
            if (js == null || js.isEmpty()) return LynResponse.text("Not found", 404);
            return new LynResponse(200, Java8.mapOf(
                "Content-Type", "application/javascript; charset=utf-8",
                "Cache-Control", config.dev ? "no-cache" : "public, max-age=31536000, immutable"
            ), js.getBytes(StandardCharsets.UTF_8));
        }

        if (path.equals(config.rpcPath)) {
            if (!method.equals("POST")) return LynResponse.json(Java8.linkedMap("ok", false, "error", "Method not allowed"), 405);
            if (config.csrf) {
                // A custom header forces a CORS preflight that Lyn never approves: cross-site forms can't send it.
                if (isCrossSite(req) || req.header("x-lyn-rpc") == null) {
                    return forbidden("RPC requests require the X-Lyn-Rpc header from the same site");
                }
            }
            LynResponse meshDenied = checkServiceSignature(req);
            if (meshDenied != null) return meshDenied;
            return handleRpc(req, effectiveUser(req));
        }

        if (path.equals(config.livePath)) {
            return handleLive(req, effectiveUser(req));
        }

        Match<EndpointRoute> epMatch = project.matchEndpoint(method, path);
        if (epMatch != null) {
            if (!isSafeMethod(method) && isCrossSite(req)) return forbidden("Cross-site request refused");
            req.routeParams = epMatch.params();
            traceRoute(req, "endpoint", epMatch.route().pattern(), epMatch.route().name(), epMatch.params());
            return handleEndpoint(epMatch.route(), epMatch.params(), req, effectiveUser(req));
        }

        if (method.equals("GET") || method.equals("HEAD")) {
            LynResponse staticRes = serveStatic(path);
            if (staticRes != null) return staticRes;
        }

        if (method.equals("GET") || method.equals("HEAD")) {
            Match<PageRoute> pm = project.matchPage(path);
            if (pm != null) {
                traceRoute(req, "page", pm.route().pattern(), pm.route().comp(), pm.params());
                Object activeUser = effectiveUser(req);
                LynResponse denied = checkPageAuth(pm.route(), req, activeUser);
                if (denied != null) return denied;
                return withRouteMiddleware(pageMiddleware(pm.route()), req, r -> {
                    RenderResult out = project.renderPage(pm.route(), pm.params(), path, r.query(), activeUser);
                    traceContext(req, out.ctx());
                    if (out.redirectUrl() != null) {
                        String loc = out.redirectUrl();
                        if (!out.redirectExternal() && !isAllowedRedirect(loc, r)) {
                            System.err.println("[lyn] refused an off-site Page.redirect to " + LogText.line(loc)
                                + " (use Page.redirectExternal or redirect_hosts); sending / instead");
                            loc = "/";
                        }
                        return LynResponse.redirect(loc, out.redirectStatus());
                    }
                    return LynResponse.html(out.html(), out.status(), out.headers());
                });
            }
        }

        java.util.Set<String> others = project.methodsAt(path);
        if (!others.isEmpty()) {
            LynResponse not = LynResponse.json(Java8.linkedMap("ok", false, "error", method + " isn't allowed here"), 405);
            not.headers.put("Allow", String.join(", ", others));
            return not;
        }

        if (project.notFoundRoute() != null) {
            Object activeUser = effectiveUser(req);
            PageRoute nf = project.notFoundRoute();
            LynResponse denied = checkPageAuth(nf, req, activeUser);
            if (denied != null) return denied;
            return withRouteMiddleware(pageMiddleware(nf), req, r -> {
                RenderResult out = project.renderPage(nf, Java8.mapOf("path", path), path, r.query(), activeUser);
                return LynResponse.html(out.html(), 404, out.headers());
            });
        }
        return LynResponse.html("<h1>404 Not Found</h1><p>No route matches <code>" + LynProject.escHtml(path) + "</code></p>", 404, Collections.<String, String>emptyMap());
    }

    private Object effectiveUser(LynRequest req) {
        Object user = findUser(req);
        if (req.trace != null) {
            req.trace.user = user;
            req.trace.impersonating = req.impersonated != null;
        }
        return user;
    }

    private Object findUser(LynRequest req) {
        if (req.user != null) return req.user;
        if (adminPanel != null) {
            Map<String, Object> adminUser = adminPanel.resolveAdminSessionUser(req);
            if (adminUser != null) return adminUser;
        }
        return LynAuth.user();
    }

    /**
     * Enforces @Auth, @Permission and @RateLimit on the page component and the layouts around it: login redirect / 401
     * for guests, 403 for missing abilities.
     */
    private LynResponse checkPageAuth(PageRoute route, LynRequest req, Object activeUser) {
        for (String layout : route.layouts()) {
            LynResponse denied = checkComponentAuth(layout, req, activeUser);
            if (denied != null) return denied;
        }
        return checkComponentAuth(route.comp(), req, activeUser);
    }

    /** @Middleware on the layouts around a page (outermost first), then on the page. */
    private List<String> pageMiddleware(PageRoute route) {
        List<String> names = new ArrayList<>();
        for (String layout : route.layouts()) {
            CompEntry ce = project.components().get(layout);
            if (ce != null) names.addAll(ce.middleware());
        }
        CompEntry ce = project.components().get(route.comp());
        if (ce != null) names.addAll(ce.middleware());
        return names;
    }

    private LynResponse checkComponentAuth(String comp, LynRequest req, Object activeUser) {
        CompEntry ce = project.components().get(comp);
        if (ce == null) return null;
        int status = 0;
        if (ce.auth() != null) {
            status = project.serverRegistry().authStatus(ce.auth(), activeUser);
        }
        if (status == 0 && ce.rateLimit() != null) {
            project.serverRegistry().checkRateLimit("page:" + comp, ce.rateLimit(), req.clientIp());
        }
        if (status == 0 && ce.permissions() != null && !ce.permissions().isEmpty()) {
            for (PermissionAnn p : ce.permissions()) {
                if (!p.enforce()) continue;
                if (p.fallback() != null && !p.fallback().isEmpty()) continue;
                if (!Permissions.allowed(p.key(), activeUser)) {
                    status = activeUser == null ? 401 : 403;
                    break;
                }
            }
        }
        if (status == 0) return null;
        boolean onLoginPage = config.loginPath != null && config.loginPath.split("\\?", 2)[0].equals(req.path);
        if (status == 401 && config.loginPath != null && !config.loginPath.isEmpty() && !onLoginPage) {
            String next = req.path + (req.queryString.isEmpty() ? "" : "?" + req.queryString);
            String sep = config.loginPath.contains("?") ? "&" : "?";
            try {
                return LynResponse.redirect(config.loginPath + sep + "next=" + java.net.URLEncoder.encode(next, "UTF-8"), 302);
            } catch (java.io.UnsupportedEncodingException e) {
                return LynResponse.redirect(config.loginPath, 302);
            }
        }
        String title = status == 401 ? "401 Authentication required" : "403 Forbidden";
        return LynResponse.html("<!doctype html><title>" + title + "</title><h1>" + title + "</h1>", status,
            Java8.mapOf("Cache-Control", "no-store"));
    }

    /** Error text for this visitor: what the app raises for its visitors always, anything else only for the developer. */
    private String publicErrorMessage(Throwable err, LynRequest req) {
        if (err instanceof HttpError || err instanceof ValidationError) return String.valueOf(err.getMessage());
        if (LocalVisitor.seesErrors(req, config)) return errorDetails(err);
        return "Internal server error";
    }

    /** What an error tells the developer: its message (its class without one) and where it is, without passwords and keys. */
    private static String errorDetails(Throwable err) {
        String msg = err.getMessage() != null ? err.getMessage() : err.toString(), where = LynSourceMap.location(err);
        return Mask.secrets(Mask.start(where == null ? msg : msg + "\n    at " + where, 64 << 10));
    }

    private static final java.security.SecureRandom REF_RNG = new java.security.SecureRandom();

    /**
     * Logs an unexpected error (method, path, stack trace; never the body) to stderr and returns a short reference
     * the client also gets, so a user's report can be matched to the log line.
     */
    static String logUnexpected(Throwable err, LynRequest req) {
        String ref = Long.toHexString(REF_RNG.nextLong() & 0xffffffffffffL);
        LynSourceMap.apply(err); // frames of compiled .lynk code name the .lynk file and line
        String where = LynSourceMap.location(err);
        System.err.println("[lyn] error ref=" + ref + " " + LogText.line(req.method) + " " + LogText.line(req.path)
            + (where != null ? " at " + LogText.line(where) : "") + "\n" + LogText.stackTrace(err));
        return ref;
    }

    /**
     * Service mesh: a node with LYN_SERVICE_SECRET checks every signature it is sent (a bad or replayed one is 401);
     * a service-only node (lynk serve --service, "service_only": true) also refuses unsigned RPCs.
     */
    private LynResponse checkServiceSignature(LynRequest req) {
        boolean signed = req.header("x-lyn-service-sig-v3") != null || req.header("x-lyn-service-sig-v2") != null
            || req.header("x-lyn-service-sig") != null;
        if (!signed && !config.serviceOnly) return null;
        String secret = dev.lyn.service.LynService.serviceSecret();
        if (secret == null) {
            return config.serviceOnly
                ? LynResponse.json(Java8.linkedMap("ok", false, "error", "Service node has no LYN_SERVICE_SECRET"), 503)
                : null; // no secret: signatures mean nothing here, the call is an ordinary RPC
        }
        boolean ok;
        if (req.header("x-lyn-service-sig-v3") != null || req.header("x-lyn-service-sig-v2") != null || config.serviceOnly) {
            ok = dev.lyn.service.LynService.verifyRequest(req, secret, 300);
        } else {
            // Legacy body-only signature (other Lyn ports): checked, though it can't be protected against replay
            ok = dev.lyn.service.LynService.verifySignature(req.rawBody(), req.header("x-lyn-service-sig"), secret);
            if (ok) req.serviceVerified = Boolean.TRUE; // a mesh call: it may reach functions browsers don't call
        }
        if (!ok) return LynResponse.json(Java8.linkedMap("ok", false, "error", "Invalid or replayed service signature"), 401,
            Java8.mapOf(dev.lyn.service.LynService.REFUSED_HEADER, "1"));
        return null;
    }

    private static final int MAX_BATCH = 50;
    private static final int MAX_LIVE_CHANNELS = 50;

    @SuppressWarnings("unchecked")
    private LynResponse handleRpc(LynRequest req, Object activeUser) {
        Object body;
        try {
            body = req.json();
        } catch (HttpError badJson) {
            body = null;
        }
        Map<String, Object> payload = body instanceof Map<?, ?> ? (Map<String, Object>) body : Collections.<String, Object>emptyMap();
        if (payload.isEmpty() || (!payload.containsKey("fn") && !(payload.get("batch") instanceof List<?>))) {
            return LynResponse.json(Java8.linkedMap("ok", false, "error", "Invalid JSON body"), 400);
        }

        // A service node acts for the user the gateway signed in: the body is covered by the V3 signature it checked
        if (config.serviceOnly && Boolean.TRUE.equals(req.serviceVerified) && Boolean.TRUE.equals(payload.get("forwarded"))) {
            req.forwarded = true;
            final Object user = payload.get("user") instanceof Map<?, ?> ? payload.get("user") : null;
            return dev.lyn.auth.LynAuth.withUser(user, () -> handleRpc(req, payload, user));
        }
        return handleRpc(req, payload, activeUser);
    }

    @SuppressWarnings("unchecked")
    private LynResponse handleRpc(LynRequest req, Map<String, Object> payload, Object activeUser) {
        ComponentContext ctx = new ComponentContext(new ContextStore(), project.liveHub(), activeUser);

        if (payload.get("batch") instanceof List<?>) {
            List<?> batch = (List<?>) payload.get("batch");
            if (batch.size() > MAX_BATCH) {
                return LynResponse.json(Java8.linkedMap("ok", false, "error", "Batch too large (max " + MAX_BATCH + ")"), 413);
            }
            traceRoute(req, "rpc", config.rpcPath, "batch of " + batch.size(), null);
            List<Map<String, Object>> results = new ArrayList<>();
            for (Object item : batch) {
                if (!(item instanceof Map<?, ?>)) continue;
                Map<?, ?> cm = (Map<?, ?>) item;
                String fn = String.valueOf(cm.get("fn"));
                Object rawArgs = cm.get("args");
                try {
                    Object res = ComponentContext.withContext(ctx, () -> invokeRpcPayload(fn, rawArgs, activeUser, req));
                    Map<String, Object> ok = new LinkedHashMap<>();
                    ok.put("ok", true);
                    ok.put("result", res);
                    results.add(ok);
                } catch (MiddlewareAnswer answered) {
                    results.add(Java8.linkedMap("ok", false, "error", "Refused by middleware", "status", answered.response.status));
                } catch (Throwable err) {
                    Map<String, Object> fail = Java8.linkedMap("ok", false, "error", publicErrorMessage(err, req));
                    traceError(req, err);
                    if (!(err instanceof HttpError) && !(err instanceof ValidationError)) fail.put("ref", logUnexpected(err, req));
                    if (err instanceof HttpError) fail.put("status", ((HttpError) err).status);
                    if (err instanceof ValidationError) {
                        fail.put("status", 422);
                        fail.put("errors", ((ValidationError) err).errors);
                        fail.put("data", Java8.linkedMap("errors", ((ValidationError) err).errors));
                    }
                    results.add(fail);
                }
            }
            traceContext(req, ctx);
            return withPageHeaders(LynResponse.json(Java8.linkedMap("ok", true, "results", results)));
        }

        String fn = String.valueOf(payload.get("fn"));
        Object rawArgs = payload.get("args");
        traceRoute(req, "rpc", config.rpcPath, fn, null);
        Object result;
        try {
            result = ComponentContext.withContext(ctx, () -> invokeRpcPayload(fn, rawArgs, activeUser, req));
        } catch (MiddlewareAnswer answered) {
            return answered.response;
        } finally {
            traceContext(req, ctx);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("result", result);
        return withPageHeaders(LynResponse.json(out));
    }

    /** What a server function said with Page.header(): the cookie of Auth.signIn() is one. */
    private static LynResponse withPageHeaders(LynResponse res) {
        res.headers.putAll(Page.snapshot().headers);
        return res;
    }

    @SuppressWarnings("unchecked")
    private Object invokeRpcPayload(String fn, Object rawArgs, Object activeUser, LynRequest req) {
        ServerRegistry.Entry entry = project.serverRegistry().get(fn);
        // Only what browser code calls is an RPC; any other public function answers signed mesh calls only
        if (entry == null || (!entry.browser() && !Boolean.TRUE.equals(req.serviceVerified))) {
            throw new HttpError("Unknown server function: " + fn, 404);
        }
        // A forwarded call ends here: two nodes that name each other for a service would pass it back and forth
        if (!req.forwarded && dev.lyn.service.LynService.isRemote(entry.service())) {
            if (rawArgs != null && !(rawArgs instanceof List<?>) && !(rawArgs instanceof Map<?, ?>)) throw badArgs();
            // Guards, rate limit and middleware run here, where the visitor is known; the node checks the guards again
            return invokeWithMiddleware(entry, req, activeUser, () -> {
                project.serverRegistry().checkGuards(entry, activeUser, req.clientIp(), req);
                return dev.lyn.service.LynService.forward(entry.service(), fn, rawArgs, activeUser);
            });
        }
        if (rawArgs instanceof Map<?, ?>) {
            return invokeWithMiddleware(entry, req, activeUser,
                () -> dev.lyn.runtime.HostValues.INSTANCE.toBrowser(project.serverRegistry().invokeNamed(entry, (Map<String, Object>) rawArgs, activeUser, req.clientIp(), req)));
        }
        if (rawArgs != null && !(rawArgs instanceof List<?>)) {
            throw badArgs();
        }
        List<Object> positional = rawArgs instanceof List<?> ? (List<Object>) rawArgs : Collections.<Object>emptyList();
        return invokeWithMiddleware(entry, req, activeUser,
            () -> dev.lyn.runtime.HostValues.INSTANCE.toBrowser(project.serverRegistry().invoke(fn, positional, activeUser, req.clientIp(), req)));
    }

    private static HttpError badArgs() {
        return new HttpError("Invalid RPC call: \"args\" must be a list of arguments or an object of named arguments", 400);
    }

    private LynResponse handleLive(LynRequest req, Object activeUser) {
        LiveHub hub = project.liveHub();
        String chRaw = req.query("channels");
        if (chRaw == null) chRaw = req.query("channel");
        List<String> channels = new ArrayList<>();
        if (chRaw != null && !Java8.isBlank(chRaw)) {
            for (String ch : chRaw.split(",")) {
                String t = ch.trim();
                if (t.isEmpty()) continue;
                if (!hub.isAllowed(t) || !hub.isAuthorized(t, activeUser)) {
                    return LynResponse.json(Java8.linkedMap("ok", false, "error", "Channel '" + t + "' is not allowed"), 403);
                }
                if (!channels.contains(t)) channels.add(t);
                if (channels.size() > MAX_LIVE_CHANNELS) {
                    return LynResponse.json(Java8.linkedMap("ok", false, "error", "Too many channels (max " + MAX_LIVE_CHANNELS + ")"), 400);
                }
            }
        }

        String curStr = req.query("cursor") != null ? req.query("cursor") : req.query("since");
        long cursor = 0L;
        if (curStr != null && !Java8.isBlank(curStr)) {
            try {
                cursor = Long.parseLong(curStr.trim());
            } catch (NumberFormatException e) {
                return LynResponse.json(Java8.linkedMap("ok", false, "error", "Invalid cursor"), 400);
            }
        }

        String accept = req.header("accept");
        if ("1".equals(req.query("stream")) || (accept != null && accept.toLowerCase(Locale.ROOT).contains("text/event-stream"))) {
            LiveHub.News news = hub.news(cursor, channels);
            String data = LynJson.stringify(Java8.linkedMap("cursor", news.cursor, "events", news.events));
            String sse = "event: batch\ndata: " + data + "\n\n";
            return new LynResponse(200, Java8.mapOf(
                "Content-Type", "text/event-stream; charset=utf-8",
                "Cache-Control", "private, no-cache"
            ), sse.getBytes(StandardCharsets.UTF_8));
        }

        LiveHub.News news = hub.news(cursor, channels);
        String etag = LiveHub.etagFor(channels, news.cursor);
        if (etag.equals(req.header("if-none-match")) && cursor >= news.cursor) {
            return new LynResponse(304, Java8.mapOf("ETag", etag, "Cache-Control", "private, no-cache"), new byte[0]);
        }

        return LynResponse.json(
            Java8.linkedMap("cursor", news.cursor, "events", news.events),
            200,
            Java8.mapOf("ETag", etag, "Cache-Control", "private, no-cache")
        );
    }

    private LynResponse handleEndpoint(EndpointRoute ep, Map<String, String> params, LynRequest req, Object activeUser) {
        project.serverRegistry().checkAuth(ep.auth(), activeUser);
        project.serverRegistry().checkAdminAbility(ep.admin(), activeUser);
        project.serverRegistry().checkPermissions(ep.permissions(), activeUser);
        project.serverRegistry().checkRateLimit("endpoint:" + ep.name(), ep.rateLimit(), req.clientIp());
        // A JSON body that doesn't parse is a 400 before the endpoint runs, whether it binds parameters or reads
        // req.json() itself; it must never look like an empty body
        if (req.isJson()) req.json();
        return withRouteMiddleware(ep.middleware(), req, r -> runEndpoint(ep, params, r, activeUser));
    }

    private LynResponse runEndpoint(EndpointRoute ep, Map<String, String> params, LynRequest req, Object activeUser) {
        ComponentContext ctx = new ComponentContext(new ContextStore(), project.liveHub(), activeUser);
        Object res = ComponentContext.withContext(ctx, () -> {
            Class<?>[] pTypes = ep.method().getParameterTypes();
            List<Param> fp = ep.fnParams();
            Map<String, Object> given = new LinkedHashMap<>();
            for (int i = 0; i < pTypes.length && i < fp.size(); i++) {
                String pname = fp.get(i).name();
                if (pTypes[i] == LynRequest.class) given.put(pname, req);
                else if (pTypes[i] == UploadedFile.class) given.put(pname, req.file(pname));
                else if (params.containsKey(pname)) given.put(pname, params.get(pname));
                else {
                    Object raw = req.param(pname);
                    // ?tag=a&tag=b (or tag[]=a&tag[]=b) fills a List or Set parameter; scalars keep the last value
                    if (!(raw instanceof Collection<?>) && Collection.class.isAssignableFrom(pTypes[i])) {
                        List<String> many = req.paramValues(pname);
                        if (!many.isEmpty()) raw = many;
                    }
                    if (raw != null) given.put(pname, raw);
                }
            }
            return ServerRegistry.call(ep.method(), ep.instance(), fp, given);
        });

        traceContext(req, ctx);
        if (!(res instanceof LynResponse)) return withPageHeaders(LynResponse.json(res, Page.snapshot().status));
        Page.snapshot().headers.forEach(((LynResponse) res).headers::putIfAbsent); // its own win
        return (LynResponse) res;
    }

    /** A file behind a LynStorage.signedUrl link: 403 when the signature is wrong or expired, 404 when gone. */
    private LynResponse serveSignedFile(LynRequest req) {
        String diskName = req.path.substring("/_lyn/storage/".length());
        String[] target = { diskName, req.query("key") };
        if (!dev.lyn.storage.LynStorage.verifySignedUrl(diskName, target[1], req.query("expires"), req.query("signature"))) {
            return LynResponse.json(Java8.linkedMap("ok", false, "error", "Invalid or expired link"), 403);
        }
        byte[] bytes;
        try {
            bytes = dev.lyn.storage.LynStorage.disk(target[0]).get(target[1]);
        } catch (RuntimeException e) {
            bytes = null;
        }
        if (bytes == null) return LynResponse.json(Java8.linkedMap("ok", false, "error", "Not found"), 404);
        String fn = target[1].substring(target[1].lastIndexOf('/') + 1);
        int dot = fn.lastIndexOf('.');
        String ext = dot > 0 ? fn.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        String safeName = fn.replaceAll("[^A-Za-z0-9._-]", "_");
        LynResponse res = new LynResponse(200, Java8.mapOf("Content-Type", MIME.getOrDefault(ext, "application/octet-stream"),
            "Content-Disposition", "attachment; filename=\"" + safeName + "\"", "Cache-Control", "private, no-store"), bytes);
        res.headers.put("Content-Security-Policy", "default-src 'none'; sandbox");
        res.headers.put("X-Content-Type-Options", "nosniff");
        return res;
    }

    private LynResponse serveStatic(String path) {
        if (path.contains("..") || path.indexOf('\0') >= 0 || path.contains("\\")) return null;
        // //private/a.txt must not be another name for /private/a.txt, which a middleware may guard
        if (path.contains("//")) return null;
        String rel = path.startsWith("/") ? path.substring(1) : path;
        if (rel.isEmpty()) return null;
        // No dotfiles (.env, .git, .htpasswd…) except the /.well-known/ convention
        for (String seg : rel.split("/")) {
            if (seg.startsWith(".") && !(seg.equals(".well-known") && rel.startsWith(".well-known/"))) return null;
        }
        Path pub = config.publicDir.toAbsolutePath().normalize();
        Path full;
        try {
            full = pub.resolve(rel).normalize();
        } catch (InvalidPathException e) {
            return null; // a name this file system can't have
        }
        // The one look at the disk that every page costs: a file in public/ goes before it, also one that is new
        if (!full.startsWith(pub) || !Files.isRegularFile(full)) return null;
        try {
            // Symlinks must not lead outside public/
            if (!full.toRealPath().startsWith(pub.toRealPath())) return null;
            byte[] bytes = Files.readAllBytes(full);
            String fn = full.getFileName().toString();
            int dot = fn.lastIndexOf('.');
            String ext = dot > 0 ? fn.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
            String ct = MIME.getOrDefault(ext, "application/octet-stream");
            LynResponse res = new LynResponse(200, Java8.mapOf(
                "Content-Type", ct,
                "Cache-Control", config.dev ? "no-cache" : "public, max-age=3600"
            ), bytes);
            // An SVG opened directly runs its scripts with this origin: serve it as a sandboxed, script-less image
            if (ext.equals("svg")) res.headers.put("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; img-src data:; sandbox");
            return res;
        } catch (IOException e) {
            return null;
        }
    }

    private LynResponse handleError(Throwable err, LynRequest req) {
        if (err instanceof ValidationError) {
            ValidationError ve = (ValidationError) err;
            // "data" is where the browser runtime looks (err.data, as in Lyn for PHP); "errors" stays for API clients
            return LynResponse.json(Java8.linkedMap("ok", false, "error", ve.getMessage(), "errors", ve.errors,
                "data", Java8.linkedMap("errors", ve.errors)), 422);
        }
        if (err instanceof HttpError) {
            HttpError he = (HttpError) err;
            return LynResponse.json(Java8.linkedMap("ok", false, "error", he.getMessage()), he.status);
        }
        String ref = logUnexpected(err, req);
        boolean sees = LocalVisitor.seesErrors(req, config);
        String accept = req.header("accept");
        boolean isApi = req.path.startsWith("/_lyn/") || (accept != null && accept.toLowerCase(Locale.ROOT).contains("json"));
        if (isApi) {
            return LynResponse.json(Java8.linkedMap("ok", false, "error", sees ? errorDetails(err) : "Internal server error", "ref", ref), 500);
        }
        String text = sees ? errorDetails(err) : "Internal server error (ref " + ref + ")"
            + (config.dev && !LynConfig.isProductionEnv() ? "\n\nThe details are in the terminal of the development server, and in a browser on the developer's own computer." : "");
        // (runtime/hmr.js shows the <pre> of a page with this title over the page that is open)
        return LynResponse.html(
            "<!doctype html><html><head><title>Lyn error</title></head><body style=\"font-family:system-ui;padding:32px;background:#1e1e1e;color:#f4f4f4\">"
            + "<h1>500 Error</h1><pre style=\"background:#111;padding:16px;border-radius:6px;overflow:auto;white-space:pre-wrap\">" + LynProject.escHtml(text) + "</pre></body></html>",
            500, Java8.mapOf("Cache-Control", "no-store")
        );
    }
}
