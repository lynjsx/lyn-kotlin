package dev.lyn;

import dev.lyn.compiler.SourceFile;
import dev.lyn.LynErrors.HttpError;
import dev.lyn.LynProject.*;
import dev.lyn.admin.AdminPanel;
import dev.lyn.auth.LynAuth;
import dev.lyn.cache.LynCache;
import dev.lyn.compiler.Analyzer;
import dev.lyn.compiler.FileCompiler.CompiledFile;
import dev.lyn.db.LynDb;
import dev.lyn.env.LynEnv;
import dev.lyn.http.*;
import dev.lyn.json.LynJson;
import dev.lyn.queue.LynQueue;
import dev.lyn.runtime.Page;
import dev.lyn.runtime.ServerRegistry;
import dev.lyn.service.LynService;
import dev.lyn.studio.*;
import dev.lyn.ui.CrudScaffold;
import dev.lyn.ui.RemoteRegistry;
import dev.lyn.ui.UiKit;
import dev.lyn.util.Java8;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Lyn Studio at {@code /_lyn/studio}: the page every Lyn port serves ({@link SharedUi}) and the API behind it, which
 * reads the project and can run SQL, sign in as another user and write files. So it answers only a local developer:
 * see {@link #refusal}. LynApp serves it in development, or where the app asks for it with {@link LynApp#studio}.
 */
public final class LynStudio {
    public static final String PREFIX = "/_lyn/studio";
    /** Environment variable (or .env): more host names Studio answers to, separated by commas. */
    public static final String HOSTS_ENV = "LYN_STUDIO_HOSTS";

    private static final Pattern COMMIT = Pattern.compile("[0-9a-f]{40}|[0-9a-f]{64}");

    private final LynProject project;
    private final Profiler profiler;
    private final StudioActivity activity;
    private volatile Predicate<LynRequest> guard;
    private volatile List<String> allowedHosts = Collections.emptyList();
    private volatile Supplier<List<String>> globalMiddlewares = Collections::emptyList;
    private volatile Function<LynRequest, Object> currentUser = r -> r.user;

    public LynStudio(LynProject project, Profiler profiler) {
        this.project = project;
        this.profiler = profiler;
        this.activity = new StudioActivity(project);
    }

    /** Opens Studio to the requests {@code guard} returns true for, instead of to this computer only. */
    public LynStudio guard(Predicate<LynRequest> guard) { this.guard = guard; return this; }

    /** Host names Studio answers to besides localhost, as LYN_STUDIO_HOSTS and lyn.json's "studio_hosts". */
    public LynStudio allowedHosts(Collection<String> names) {
        this.allowedHosts = names == null ? Collections.<String>emptyList() : new ArrayList<>(names);
        return this;
    }

    /** How LynApp tells Studio what its app.use() middlewares are called and who is signed in. */
    public LynStudio app(Supplier<List<String>> globalMiddlewares, Function<LynRequest, Object> currentUser) {
        this.globalMiddlewares = globalMiddlewares;
        this.currentUser = currentUser;
        return this;
    }

    public LynResponse handle(LynRequest req) {
        LynResponse refused = refusal(req);
        if (refused != null) return refused;
        activity.renew();
        String sub = req.path.startsWith(PREFIX) ? req.path.substring(PREFIX.length()) : "";
        if (sub.isEmpty() || sub.equals("/")) {
            return LynResponse.html(SharedUi.studioPage(), 200, Java8.mapOf("Cache-Control", "no-store", "X-Content-Type-Options", "nosniff",
                "X-Frame-Options", "DENY", "Referrer-Policy", "no-referrer"));
        }
        if (!sub.startsWith("/api/")) return LynResponse.text("Not Found", 404);
        try {
            return api(sub.substring(5), req);
        } catch (HttpError e) {
            return error(e.getMessage(), e.status);
        } catch (Exception e) {
            return error(Mask.message(e), 500);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Who may use it

    private static final List<String> SAME_SITE = Arrays.asList("same-origin", "same-site", "none");

    private static LynResponse error(String message, int status) { return LynResponse.json(Java8.linkedMap("error", Mask.message(message)), status); }

    /**
     * Why a request isn't answered, or null. In order: a Host name that DNS rebinding could use (only localhost,
     * *.localhost, an IP address and the allowed names are answered), a request that another site's page sent, and a
     * visitor who isn't at this computer ({@link LocalVisitor}). A {@link #guard}, or lyn.json's "studio_remote", replaces the rules about this computer.
     */
    private LynResponse refusal(LynRequest req) {
        List<String> names = allowedNames();
        String host = req.header("host");
        boolean local = guard == null && !project.config().studioRemote;
        boolean named = host != null && !host.trim().isEmpty();
        boolean listed = named && names.contains(LocalVisitor.hostName(host));
        if (named && !listed && (local || !names.isEmpty()) && (guard != null || !LocalVisitor.isLocalOrIpHost(host))) {
            String shown = LocalVisitor.hostName(host);
            return error("Lyn Studio doesn't answer to the host name '" + shown + "': only to localhost, *.localhost, an IP address and the names you allow, so that"
                + " a page on another site can't reach it through DNS rebinding. To open Studio at this name, add " + HOSTS_ENV + "=" + shown + " to .env.", 403);
        }
        String site = req.header("sec-fetch-site");
        if (site != null && !SAME_SITE.contains(site.trim().toLowerCase(Locale.ROOT))) { // cross-site, or what no browser sends
            return error("Lyn dev tools do not answer requests from other sites. Open the URL directly.", 403);
        }
        LynResponse foreign = foreignOrigin(req);
        if (foreign != null) return foreign;
        if (guard != null) return allows(guard, req) ? null : error("Forbidden", 403);
        if (!local) return null;
        return LocalVisitor.isLocal(req) ? null
            : error("Lyn Studio is restricted to localhost unless an explicit guard is configured" + LocalVisitor.reason(req), 403);
    }

    /**
     * Asks the guard, with LynAuth and {@code req.user} about who is really signed in: also while they act as another
     * user, who may not open Studio, or they couldn't stop.
     */
    private boolean allows(Predicate<LynRequest> guard, LynRequest req) {
        boolean acting = req.impersonated != null;
        Object seen = req.user, own = acting ? req.impersonator : currentUser.apply(req);
        Object who = own == null && !acting ? LynAuth.user() : own;
        if (acting) req.user = own;
        try {
            return LynAuth.withUser(who, () -> guard.test(req));
        } finally {
            if (acting) req.user = seen;
        }
    }

    private List<String> allowedNames() {
        List<String> all = new ArrayList<>(allowedHosts);
        all.addAll(project.config().studioHosts);
        for (String list : new String[] { LynEnv.get(HOSTS_ENV), System.getenv(HOSTS_ENV) }) {
            if (list != null) all.addAll(Arrays.asList(list.split(",")));
        }
        List<String> names = new ArrayList<>();
        for (String h : all) if (h != null && !h.trim().isEmpty()) names.add(LocalVisitor.hostName(h));
        return names;
    }

    /**
     * An Origin that isn't this host. A browser may send "null" for Studio's own POST (its page has the referrer policy
     * no-referrer); that is accepted only with the X-Lyn-Studio header, which another site can't send without a
     * preflight Lyn never answers.
     */
    private static LynResponse foreignOrigin(LynRequest req) {
        String origin = req.header("origin");
        if (origin == null || (origin.trim().equals("null") && "1".equals(req.header("x-lyn-studio")))) return null;
        String host = req.header("host");
        try {
            java.net.URI o = new java.net.URI(origin.trim());
            if (o.getHost() != null && o.getScheme() != null && host != null) {
                String port = o.getScheme().equalsIgnoreCase("https") ? ":443" : ":80";
                String from = o.getHost().toLowerCase(Locale.ROOT) + (o.getPort() > 0 ? ":" + o.getPort() : port);
                String here = host.trim().toLowerCase(Locale.ROOT);
                if (!here.matches(".*[^:]:\\d+")) here += port;
                if (from.equals(here)) return null;
            }
        } catch (java.net.URISyntaxException notAnOrigin) { /* refused */ }
        return error("Cross-origin requests to Lyn Studio are not allowed", 403);
    }

    /** What changes something or answers with a secret: a POST, made by Studio's own page. */
    private static LynResponse mutation(LynRequest req, Supplier<LynResponse> action) {
        if (!"POST".equals(req.method)) return LynResponse.json(Java8.linkedMap("error", "Method Not Allowed"), 405, Java8.mapOf("Allow", "POST"));
        return studioCall(req, action);
    }

    /** A request of Studio's own page: it has the X-Lyn-Studio header, and nothing says that another site sent it. */
    private static LynResponse studioCall(LynRequest req, Supplier<LynResponse> action) {
        if (!"1".equals(req.header("x-lyn-studio"))) return error("Missing X-Lyn-Studio header", 403);
        String site = req.header("sec-fetch-site");
        if (site != null && !site.trim().equalsIgnoreCase("same-origin") && !site.trim().equalsIgnoreCase("none")) {
            return error("Cross-site requests to Lyn Studio are not allowed", 403);
        }
        return action.get();
    }

    /** A page Studio shows in a frame, which can't send a header: the browser must say the request is Studio's own. */
    private static LynResponse frame(LynRequest req, Supplier<LynResponse> action) {
        String site = req.header("sec-fetch-site");
        if (site == null || !site.trim().equalsIgnoreCase("same-origin")) {
            return LynResponse.text("Lyn Studio only shows this page inside Studio itself (it needs a browser that sends Sec-Fetch-Site: same-origin).", 403);
        }
        return action.get();
    }

    // ---------------------------------------------------------------------------------------------
    // The API

    private LynResponse api(String action, LynRequest req) {
        // What the app sent to its users isn't kept in production, nor shown to whom a guard lets in
        if (project.config().isProduction() && (action.equals("mail") || action.startsWith("mail/"))) return error(UNKNOWN, 404);
        switch (action) {
            case "overview": return LynResponse.json(overview());
            case "routes": return LynResponse.json(routes());
            case "graph": return LynResponse.json(project.graph());
            case "services": return LynResponse.json(services());
            case "middlewares": return LynResponse.json(middlewares());
            case "impersonation": return LynResponse.json(impersonation(req));
            case "impersonation/start": return mutation(req, () -> impersonate(req));
            case "impersonation/stop": return mutation(req, () -> stopImpersonating(req));
            case "env/reveal": return mutation(req, () -> revealEnv(req));
            case "db/connections": return LynResponse.json(connections());
            case "db/tables": return LynResponse.json(dbTables(req.query("connection")));
            case "db/rows": return dbRows(req);
            case "db/query": return mutation(req, () -> dbQuery(req));
            case "migrations": return LynResponse.json(migrations(req.query("connection")));
            case "migrations/run": return mutation(req, () -> migrate(req, "applied"));
            case "migrations/rollback": return mutation(req, () -> migrate(req, "rolledBack"));
            case "queue": return LynResponse.json(queue());
            case "queue/work": return mutation(req, () -> queueWork(req));
            case "queue/retry": return mutation(req, () -> queueRetry(req));
            case "queue/forget": return mutation(req, () -> queueForget(req));
            case "cache": return LynResponse.json(cache());
            case "cache/forget": return mutation(req, () -> {
                String key = text(body(req), "key");
                if (key.isEmpty()) return error("Missing key", 422);
                LynCache.forget(key);
                return LynResponse.json(Java8.linkedMap("ok", true));
            });
            case "cache/flush": return mutation(req, () -> {
                LynCache.flush();
                return LynResponse.json(Java8.linkedMap("ok", true));
            });
            case "profiler": return LynResponse.json(Java8.linkedMap("entries", profiler.entries()));
            case "profiler/clear": return mutation(req, () -> {
                profiler.clear();
                return LynResponse.json(Java8.linkedMap("ok", true));
            });
            case "ui/catalog": return LynResponse.json(uiCatalog());
            // These fetch code from GitHub (and the demo runs it): another site's <img> or <script> must not start one
            case "ui/remote": return studioCall(req, () -> uiRemote(req));
            case "ui/remote/preview": return studioCall(req, () -> uiPreview(req));
            case "ui/remote/demo": return frame(req, () -> uiDemo(req));
            case "ui/remote/install": return mutation(req, () -> uiRemoteInstall(req));
            case "ui/add": return mutation(req, () -> uiAdd(req));
            case "ui/crud": return mutation(req, () -> uiCrud(req));
            case "ui/export": return mutation(req, () -> uiExport(req));
            case "ui/install": return mutation(req, () -> uiInstall(req));
            case "diagnostics": return LynResponse.json(diagnostics());
            // What the app sent to people: a request must come from Studio's page
            case "live": return studioCall(req, () -> LynResponse.json(activity.live()));
            case "live/send": return mutation(req, () -> LynResponse.json(activity.send(body(req))));
            case "schedules": return LynResponse.json(activity.schedules());
            case "schedules/run": return mutation(req, () -> LynResponse.json(activity.run(body(req))));
            case "mail": return studioCall(req, () -> LynResponse.json(activity.mail()));
            case "mail/message": return studioCall(req, () -> LynResponse.json(activity.message(req.query("id"))));
            case "mail/clear": return mutation(req, () -> LynResponse.json(activity.clearMail()));
            default: return error(UNKNOWN, 404);
        }
    }

    private static final String UNKNOWN = "Unknown studio endpoint";

    /** The JSON object a call sends; an empty body has no fields. */
    private static Map<String, Object> body(LynRequest req) {
        try {
            return req.jsonMap();
        } catch (HttpError notAnObject) {
            throw new HttpError("Send a JSON object", 400);
        }
    }

    /** A text field of a JSON body, trimmed; "" when it isn't there. A list, an object or a boolean isn't converted: 422. */
    static String text(Map<String, Object> body, String key) {
        Object v = body.get(key);
        if (v != null && !(v instanceof String) && !(v instanceof Number)) throw new HttpError("\"" + key + "\" must be text", 422);
        return v == null ? "" : String.valueOf(v).trim();
    }

    /** On only for true, or 1: what switches something on (writes, overwriting a file) must not do so by its type. */
    private static boolean flag(Map<String, Object> body, String key) {
        Object v = body.get(key);
        String s = v == null ? "" : String.valueOf(v);
        if (Boolean.TRUE.equals(v) || s.equals("1")) return true;
        if (Boolean.FALSE.equals(v) || s.isEmpty() || s.equals("0")) return false;
        throw new HttpError("\"" + key + "\" must be true or false", 422);
    }

    private static int wholeNumber(Map<String, Object> body, String key, int def, int min, int max) {
        Object v = body.get(key);
        if (v == null) return def;
        if (!(v instanceof String || v instanceof Number) || !String.valueOf(v).trim().matches("[+-]?\\d{1,18}")) throw new HttpError("\"" + key + "\" must be a whole number", 422);
        return number(v, def, min, max);
    }

    private static int number(Object v, int def, int min, int max) {
        int n = def;
        try { if (v != null) n = (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, Double.parseDouble(String.valueOf(v)))); }
        catch (NumberFormatException notANumber) { /* the default */ }
        return Math.max(min, Math.min(max, n));
    }

    private String relPath(String file) { return file == null || file.isEmpty() ? "" : project.displayPath(Paths.get(file)); }

    /** Compiles the project again when a file changed. Its errors go to the caller. */
    private double refresh() {
        long t0 = System.nanoTime();
        boolean rebuilt = project.reloadIfChanged();
        double ms = (System.nanoTime() - t0) / 1e6;
        if (rebuilt) profiler.recordCompile(project.lastBuildMs(), project.compiledFiles().size(), project.compiledFiles().size());
        return ms;
    }

    private Map<String, Object> overview() {
        double refreshMs = 0;
        // The page needs this answer to start: what doesn't compile is under Diagnostics
        try { refreshMs = refresh(); } catch (RuntimeException shownInDiagnostics) { /* the last good build is described */ }
        Collection<CompEntry> comps = project.components().values();
        int interactive = 0;
        for (CompEntry c : comps) if (c.meta() != null && c.meta().interactive()) interactive++;
        List<Map<String, Object>> entries = profiler.entries();
        int errors = 0;
        for (Map<String, Object> e : entries) if (((Number) e.get("status")).intValue() >= 500 || e.get("error") != null) errors++;
        List<String> tables = tables();
        boolean db = tables != null;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("root", project.config().root.toString());
        out.put("navigation", project.config().navigation);
        out.put("filesCount", project.files().size());
        out.put("componentsCount", comps.size());
        out.put("interactiveComponentsCount", interactive);
        out.put("staticComponentsCount", comps.size() - interactive);
        out.put("pagesCount", project.pageRoutes().size());
        out.put("endpointsCount", project.endpoints().size());
        out.put("serverFunctionsCount", project.serverRegistry().browserCalled().size());
        out.put("dbConnected", db);
        out.put("dbDriver", driver("default"));
        out.put("tablesCount", db ? tables.size() : 0);
        out.put("recentRequests", entries.size());
        out.put("recentErrors", errors);
        out.put("lastCompile", profiler.lastCompile());
        out.put("refreshMs", Profiler.round(refreshMs));
        out.put("env", env());
        out.put("framework", PortInfo.framework(project.config()));
        out.put("features", PortInfo.studioFeatures(project.config().isProduction()));
        out.put("text", PortInfo.studioText());
        return out;
    }

    /** The database's tables; null without a database, or when it doesn't answer (the Database tab says why). */
    private static List<String> tables() {
        try {
            return LynDb.hasConnection() ? opened("default").tables() : null;
        } catch (RuntimeException unreachable) {
            return null;
        }
    }

    private static String driver(LynDb.Conn db) { return db.dialect().name().toLowerCase(Locale.ROOT); }

    /** Also of a connection that isn't open, or doesn't answer; null when there is none, or only its function knows. */
    private static String driver(String connection) {
        LynDb.Dialect d = LynDb.dialectOf(connection);
        return d == null ? null : d.name().toLowerCase(Locale.ROOT);
    }

    // Environment

    /**
     * What .env gave the app, by name. A secret's value has its middle hidden ({@link #maskMiddle}); a URL password in
     * another value (SPRING_DATASOURCE_URL=postgres://u:p@db/x) is hidden as in {@link Mask#credentials}. A masked variable's full value is never here, only in
     * {@code env/reveal}.
     */
    private static List<Map<String, Object>> env() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String key : new TreeSet<>(LynEnv.allLoaded().keySet())) {
            String value = LynEnv.loadedFromFile(key);
            if (value == null) continue;
            boolean secret = Mask.isSecretName(key);
            String shown = secret ? maskMiddle(value) : Mask.credentials(value);
            out.add(Java8.linkedMap("key", key, "value", shown, "masked", secret || !shown.equals(value)));
        }
        return out;
    }

    /**
     * Hides the middle of a value and keeps a few characters at each end, so two values can be told apart: under 8
     * characters it is hidden whole, 8 to 15 keep 2 at each end, 16 or more keep 4. It counts characters (code
     * points), so a character outside the BMP is never cut in half.
     */
    public static String maskMiddle(String value) {
        String v = value == null ? "" : value;
        int n = v.codePointCount(0, v.length());
        if (n < 8) return "••••••••";
        int keep = n >= 16 ? 4 : 2;
        int headEnd = v.offsetByCodePoints(0, keep);
        int tailStart = v.offsetByCodePoints(v.length(), -keep);
        return v.substring(0, headEnd) + "••••••••" + v.substring(tailStart);
    }

    private static LynResponse revealEnv(LynRequest req) {
        String k = text(body(req), "key");
        String value = LynEnv.loadedFromFile(k);
        if (value == null) return error("Unknown .env variable", 404);
        return LynResponse.json(Java8.linkedMap("key", k, "value", value));
    }

    // Routes, services, middleware

    private Map<String, Object> routes() {
        refresh();
        List<Map<String, Object>> pages = new ArrayList<>(), endpoints = new ArrayList<>(), functions = new ArrayList<>();
        for (PageRoute r : project.pageRoutes()) {
            pages.add(Java8.linkedMap("method", "GET", "path", r.pattern(), "component", r.comp(), "layouts", r.layouts(),
                "attributes", Attributes.of(project.components().get(r.comp()))));
        }
        for (EndpointRoute ep : project.endpoints()) {
            endpoints.add(Java8.linkedMap("method", String.join("|", ep.methods()), "path", ep.pattern(), "function", ep.name(),
                "params", params(ep.fnParams()), "attributes", Attributes.of(ep)));
        }
        for (ServerRegistry.Entry fn : project.serverRegistry().browserCalled()) {
            List<String> callers = new ArrayList<>();
            for (Map.Entry<Path, CompiledFile> file : project.compiledFiles().entrySet()) {
                if (file.getValue().serverCalls().contains(fn.name())) callers.add(project.displayPath(file.getKey()));
            }
            functions.add(Java8.linkedMap("function", fn.name(), "path", relPath(fn.file()), "line", fn.line(), "callers", callers,
                "params", params(fn.params()), "signature", Attributes.signature(fn.name(), fn.params()), "attributes", Attributes.of(fn)));
        }
        return Java8.linkedMap("pages", pages, "endpoints", endpoints, "serverFunctions", functions);
    }

    private static List<Map<String, Object>> params(List<Analyzer.Param> of) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (of != null) for (Analyzer.Param p : of) out.add(Java8.linkedMap("name", p.name(), "type", p.type(), "optional", p.defaultExpr() != null));
        return out;
    }

    private static Map<String, Object> services() {
        List<Map<String, Object>> list = LynService.describe();
        for (Map<String, Object> s : list) {
            String url = Mask.credentials(String.valueOf(s.get("url")));
            s.put("url", url);
            s.put("urls", Collections.singletonList(url));
        }
        return Java8.linkedMap("self", LynService.selfName(), "services", list);
    }

    private Map<String, Object> middlewares() {
        refresh();
        List<Map<String, Object>> matrix = new ArrayList<>();
        for (PageRoute r : project.pageRoutes()) {
            CompEntry c = project.components().get(r.comp());
            // A layout's guards cover the pages in it
            List<String> names = new ArrayList<>();
            boolean guarded = c != null && Attributes.isProtected(c.auth(), c.permissions());
            for (String layout : r.layouts()) {
                CompEntry l = project.components().get(layout);
                if (l == null) continue;
                for (String a : Attributes.of(l)) names.add(a + " on " + layout);
                guarded |= Attributes.isProtected(l.auth(), l.permissions());
            }
            names.addAll(Attributes.of(c));
            matrix.add(row("page", "GET", r.pattern(), r.comp(), names, guarded));
        }
        for (EndpointRoute ep : project.endpoints()) {
            matrix.add(row("endpoint", String.join("|", ep.methods()), ep.pattern(), ep.name(), Attributes.of(ep),
                Attributes.isProtected(ep.auth(), ep.permissions())));
        }
        for (ServerRegistry.Entry fn : project.serverRegistry().browserCalled()) {
            matrix.add(row("rpc", "RPC", fn.name() + "()", fn.name(), Attributes.of(fn), Attributes.isProtected(fn.auth(), fn.permissions())));
        }
        return Java8.linkedMap("global", globalMiddlewares.get(), "builtin", PortInfo.builtinMiddlewares(), "routes", matrix);
    }

    private static Map<String, Object> row(String kind, String method, String target, String symbol, List<String> middlewares, boolean guarded) {
        return Java8.linkedMap("kind", kind, "method", method, "target", target, "symbol", symbol, "middlewares", middlewares, "protected", guarded);
    }

    // Sign in as

    private Map<String, Object> impersonation(LynRequest req) {
        Map<String, Object> out = who(req);
        List<Map<String, Object>> accounts = new ArrayList<>();
        for (Map<String, Object> a : LynAuth.impersonatableAccounts(50)) {
            if (withId(a).get("id") != null) accounts.add(withId(a)); // without one it couldn't be picked
        }
        out.put("accounts", accounts);
        return out;
    }

    /** The page finds an account by {@code id}, whatever the app calls that column. */
    private static Map<String, Object> withId(Map<String, Object> account) {
        Object id = LynAuth.idOf(account);
        if (id == account.get("id")) return account;
        Map<String, Object> out = new LinkedHashMap<>(account);
        out.put("id", id);
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> who(LynRequest req) {
        Object user = currentUser.apply(req);
        Object shown = user == null || user instanceof Map<?, ?> ? user : Java8.linkedMap(LynAuth.idColumn(), String.valueOf(user));
        return Java8.linkedMap("currentUser", shown == null ? null : withId(LynAuth.stripPassword((Map<String, Object>) shown)),
            "isImpersonating", req.impersonated != null, "impersonatorId", Impersonation.impersonatorId(req));
    }

    private LynResponse impersonate(LynRequest req) {
        String id = text(body(req), "id"), email = text(body(req), "email");
        if (id.isEmpty() && email.isEmpty()) return error("Specify an account id or email to impersonate", 400);
        Map<String, Object> account = LynAuth.account(id, email);
        if (account == null) return error("No account has this " + (id.isEmpty() ? "email" : "id"), 404);
        return signedInAs(req, Impersonation.set(req, account));
    }

    /** Gives the browser its own user back. Without a "sign in as" to stop, the button is a sign-out: it says so. */
    private LynResponse stopImpersonating(LynRequest req) {
        if (req.impersonated != null) {
            String cookie = Impersonation.set(req, null);
            LynAuth.login(req.user); // this request was signed in as the other user until now
            return signedInAs(req, cookie);
        }
        AdminPanel.endSession(req);
        LynResponse out = LynAuth.endSession(LynResponse.json(null), req);
        req.user = null;
        return signedInAs(req, out.headers.get("Set-Cookie"));
    }

    private LynResponse signedInAs(LynRequest req, String cookie) {
        Map<String, Object> out = Java8.linkedMap("ok", true);
        out.putAll(who(req));
        return LynResponse.json(out, 200, Java8.mapOf("Set-Cookie", cookie));
    }

    // Database

    private static final String NOT_CONNECTED = "Database is not connected";

    private static Map<String, Object> connections() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (String name : LynDb.connectionNames()) {
            list.add(Java8.linkedMap("name", name, "driver", driver(name)));
        }
        return Java8.linkedMap("default", LynDb.hasConnection() ? "default" : null, "connections", list);
    }

    /** The name of the connection a request is about: "default" without one. An unknown name is 404. */
    private static String named(String connection) {
        if (connection == null || connection.isEmpty() || connection.equals("default")) return "default";
        if (!LynDb.hasConnection(connection)) throw new HttpError("No connection is called \"" + Mask.cut(connection, 100) + "\"", 404);
        return connection;
    }

    private static String named(Map<String, Object> body) {
        text(body, "connection"); // (422 when it isn't text)
        return named(body.get("connection") == null ? null : String.valueOf(body.get("connection")));
    }

    /** How long a database may take to answer the first call (a variable for tests). */
    static volatile long openSeconds = 5;

    /** The connection, opened as the app opens it. A server that doesn't answer keeps the driver waiting, not Studio. */
    private static LynDb.Conn opened(String name) {
        LynDb.Conn open = LynDb.openConnection(name);
        if (open != null) return open;
        FutureTask<LynDb.Conn> opening = new FutureTask<>(() -> LynDb.connection(name));
        Thread t = new Thread(opening, "lyn-studio-db");
        t.setDaemon(true);
        t.start();
        try {
            return opening.get(openSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException slow) {
            throw new HttpError("The connection \"" + Mask.cut(name, 100) + "\" didn't open within " + openSeconds + " seconds", 500);
        } catch (ExecutionException e) {
            throw new HttpError(Mask.message(e.getCause()), 500);
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
            throw new HttpError("Interrupted", 500);
        }
    }

    private static Map<String, Object> dbTables(String connection) {
        String name = named(connection);
        if (!LynDb.hasConnection(name)) return Java8.linkedMap("connected", false, "tables", Collections.emptyList());
        LynDb.Conn db = opened(name);
        boolean count = name.equals("default"); // another one can be a reporting database with billions of rows
        List<Map<String, Object>> out = new ArrayList<>();
        for (String table : db.tables()) {
            try {
                out.add(Java8.linkedMap("name", table, "rows", count ? db.rowCount(table) : null, "columns", db.columnDetails(table)));
            } catch (RuntimeException e) { // no permission, a missing extension: the other tables are still shown
                out.add(Java8.linkedMap("name", table, "rows", null, "columns", Collections.emptyList(), "error", Mask.message(e)));
            }
        }
        return Java8.linkedMap("connected", true, "driver", driver(db), "tables", out);
    }

    private static LynResponse dbRows(LynRequest req) {
        String name = named(req.query("connection"));
        if (!LynDb.hasConnection(name)) return error(NOT_CONNECTED, 400);
        LynDb.Conn db = opened(name);
        String table = req.query("table");
        if (table == null || !db.tables().contains(table)) return error("Unknown table", 404);
        Map<String, Object> page = db.page(table, number(req.query("page"), 1, 1, Integer.MAX_VALUE), number(req.query("perPage"), 25, 1, 100));
        page.put("columns", db.columnDetails(table));
        page.put("items", shown(page.get("items"), false));
        return LynResponse.json(page);
    }

    /**
     * Rows as the page can show them: a browser would round a whole number beyond 2^53, so it goes as text, and
     * binary values as a text that says so.
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> shown(Object rows, boolean untyped) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : (List<Map<String, Object>>) rows) {
            Map<String, Object> r = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : row.entrySet()) {
                Object v = e.getValue();
                boolean big = v instanceof java.math.BigInteger || v instanceof java.math.BigDecimal
                    || (v instanceof Long && ((Long) v > MAX_SAFE || (Long) v < -MAX_SAFE)); // (Math.abs(Long.MIN_VALUE) is negative)
                r.put(e.getKey(), big ? String.valueOf(v) : v instanceof byte[] ? binary((byte[]) v) : untyped && v instanceof String ? binaryOrText((String) v) : v);
            }
            out.add(r);
        }
        return out;
    }

    private static final long MAX_SAFE = 9007199254740991L;

    /** As {@link LynDb.Conn#page} says it for a table's columns. */
    private static String binary(byte[] bytes) {
        StringBuilder out = new StringBuilder(String.format(Locale.ROOT, "binary, %,d bytes: 0x", bytes.length));
        for (int i = 0; i < bytes.length && i < 32; i++) out.append(String.format("%02x", bytes[i]));
        return out.append(bytes.length > 32 ? "..." : "").toString();
    }

    /**
     * The sqlite3 program writes a BLOB as a text of one character a byte. The SQL Runner's columns have no type to ask
     * for, so a text of such characters with control characters no text has is taken for one.
     */
    private static String binaryOrText(String text) {
        boolean control = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c > 0xff) return text;
            control |= c < 0x20 ? c != '\t' && c != '\n' && c != '\r' && c != '\f' && c != 0x1b : c >= 0x7f && c < 0xa0;
        }
        return control ? binary(text.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)) : text;
    }

    private static LynResponse dbQuery(LynRequest req) {
        Map<String, Object> body = body(req);
        String name = named(body);
        if (!LynDb.hasConnection(name)) return error(NOT_CONNECTED, 400);
        String sql = text(body, "sql");
        boolean allowWrite = flag(body, "allowWrite");
        if (sql.isEmpty()) return error("SQL query is required", 400);
        LynDb.Conn db = opened(name);
        String problem = SqlGuard.problem(sql, db.dialect());
        if (problem != null && !allowWrite) {
            return error("Not run, because " + problem + ". To run it anyway, enable \"Allow write queries\"", 403);
        }
        long t0 = System.nanoTime();
        Map<String, Object> out = Java8.linkedMap("type", problem == null ? "select" : "statement");
        if (problem == null) {
            out.putAll(SqlGuard.select(db, sql, 200));
            out.put("rows", shown(out.get("rows"), !db.isJdbc()));
        }
        else out.put("affected", db.statement(sql));
        out.put("durationMs", Profiler.round((System.nanoTime() - t0) / 1e6));
        return LynResponse.json(out);
    }

    private Map<String, Object> migrations(String connection) {
        String name = named(connection);
        if (!LynDb.hasConnection(name)) return Java8.linkedMap("connected", false, "migrations", Collections.emptyList());
        LynDb.Conn db = opened(name);
        db.tables(); // a database that is gone says so here: without its list every migration would look pending
        return Java8.linkedMap("connected", true, "directory", project.config().migrationsDir.toString(), "runnable", name.equals("default"),
            "migrations", new LynDb.Migrator(db).status(project.migrations()));
    }

    private LynResponse migrate(LynRequest req, String what) {
        String name = named(body(req));
        // A migration is Java code: LynDb.table(...) in it means the default connection, whatever connection it was given
        if (!name.equals("default")) return error("This app's migrations run on the default connection only", 422);
        if (!LynDb.hasConnection()) return error(NOT_CONNECTED, 400);
        Map<String, LynDb.Migration> all = project.migrations();
        LynDb.Migrator migrator = new LynDb.Migrator(opened(name));
        List<String> done = what.equals("applied") ? migrator.migrate(all) : migrator.rollbackBatch(all);
        return LynResponse.json(Java8.linkedMap("ok", true, what, done, "migrations", migrator.status(all)));
    }

    // Jobs

    private static Map<String, Object> queue() {
        LynQueue.Manager q = LynQueue.manager();
        List<Map<String, Object>> failed = readable(q.failedList(50));
        for (Map<String, Object> j : failed) j.remove("jobId"); // (the contract has the id only)
        for (Map<String, Object> j : failed) j.put("payload", LynJson.stringify(j.get("payload"))); // the page shows a failed job's as text
        return Java8.linkedMap("connected", true, "initialized", true, "stats", q.counts(), "jobs", readable(q.openJobs(50)),
            "failed", failed, "progress", readable(q.recentProgress(25)));
    }

    private static final String[] JOB_ERRORS = { "lastError", "error_message", "trace", "error", "message" };

    /** A job's payload may hold a password or a token, and so may its errors: hidden here, as in the profiler. */
    private static List<Map<String, Object>> readable(List<Map<String, Object>> jobs) {
        for (Map<String, Object> j : jobs) {
            if (j.containsKey("payload")) j.put("payload", Profiler.sanitize(j.get("payload"), 0));
            for (String error : JOB_ERRORS) if (j.get(error) != null) j.put(error, Mask.secrets(String.valueOf(j.get(error))));
        }
        return jobs;
    }

    private LynResponse queueWork(LynRequest req) {
        LynQueue.Manager q = LynQueue.manager();
        String queue = text(body(req), "queue");
        int most = wholeNumber(body(req), "maxJobs", 25, 1, 100);
        // lyn-kotlin has one queue, "default"
        int processed = queue.isEmpty() || Arrays.asList(queue.split("\\s*,\\s*")).contains("default") ? q.work(most) : 0;
        return LynResponse.json(Java8.linkedMap("ok", true, "processed", processed, "stats", q.counts()));
    }

    private static final String WHICH_JOB = "Specify a failed job id or all=true";

    private static LynResponse queueRetry(LynRequest req) {
        LynQueue.Manager q = LynQueue.manager();
        if (flag(body(req), "all")) return LynResponse.json(Java8.linkedMap("ok", true, "retried", q.retryAll(), "stats", q.counts()));
        String id = text(body(req), "id");
        if (id.isEmpty()) return error(WHICH_JOB, 400);
        String job = q.retry(id);
        if (job == null) return error("No failed job has the id " + id, 404);
        return LynResponse.json(Java8.linkedMap("ok", true, "retried", 1, "jobId", LynQueue.Manager.number(job), "stats", q.counts()));
    }

    private static LynResponse queueForget(LynRequest req) {
        LynQueue.Manager q = LynQueue.manager();
        if (flag(body(req), "all")) return LynResponse.json(Java8.linkedMap("ok", true, "removed", q.flushFailed(), "stats", q.counts()));
        String id = text(body(req), "id");
        if (id.isEmpty()) return error(WHICH_JOB, 400);
        if (!q.forget(id)) return error("No failed job has the id " + id, 404);
        return LynResponse.json(Java8.linkedMap("ok", true, "removed", 1, "stats", q.counts()));
    }

    // Cache

    /** The keys, never the values: those may be what one visitor saw. */
    private static Map<String, Object> cache() {
        LynCache.Store store = LynCache.store();
        List<Map<String, Object>> entries = new ArrayList<>();
        String problem = null;
        if (store instanceof LynCache.Listing) {
            try {
                for (LynCache.Listed e : ((LynCache.Listing) store).entries(200)) {
                    entries.add(Java8.linkedMap("key", e.key, "bytes", e.bytes, "expiresAt", e.expiresAt));
                }
            } catch (RuntimeException e) {
                problem = Mask.message(e);
            }
        }
        return Java8.linkedMap("store", store.getClass().getSimpleName(), "listed", store instanceof LynCache.Listing, "entries", entries,
            "now", System.currentTimeMillis() / 1000L, "error", problem);
    }

    // Components

    private Path componentsDir() { return project.config().componentsDir(); }

    /** The Java package that .lynk code compiles into, whatever folder a file is in. */
    private static final String NAMESPACE = "dev.lyn.compiled";

    /** The name may come from somebody's registry.json: only one that a component can have is looked up. */
    private boolean installed(String name) { return name.matches("[A-Za-z0-9_-]+") && Files.isRegularFile(SourceFile.target(componentsDir(), name, SourceFile.DEFAULT)); }

    private Map<String, Object> uiCatalog() {
        List<Map<String, Object>> catalog = new ArrayList<>();
        for (UiKit.Entry e : UiKit.catalog().values()) {
            Map<String, Object> m = e.toMap();
            m.put("installed", installed(e.name));
            catalog.add(m);
        }
        List<String> tables = tables(), files = new ArrayList<>();
        if (tables == null) tables = new ArrayList<>();
        tables.removeIf(t -> t.startsWith("_lyn_"));
        for (Path p : project.files()) files.add(project.displayPath(p));
        return Java8.linkedMap("catalog", catalog, "componentsDir", project.displayPath(componentsDir()), "componentsNamespace", NAMESPACE,
            "tables", tables, "files", files);
    }

    private static String repo(String v) { return v == null || v.trim().isEmpty() ? RemoteRegistry.DEFAULT_REPO : v.trim(); }

    private static String branch(String v) { return v == null || v.trim().isEmpty() ? RemoteRegistry.DEFAULT_BRANCH : v.trim(); }

    @SuppressWarnings("unchecked")
    private LynResponse uiRemote(LynRequest req) {
        Map<String, Object> out = new LinkedHashMap<>(RemoteRegistry.list(repo(req.query("repo")), branch(req.query("branch")),
            project.config().cacheDir, "1".equals(req.query("refresh"))));
        List<Map<String, Object>> items = new ArrayList<>();
        for (Object item : (List<Object>) out.get("items")) {
            Map<String, Object> m = new LinkedHashMap<>((Map<String, Object>) item);
            m.put("installed", installed(String.valueOf(m.get("name"))));
            items.add(m);
        }
        out.put("items", items);
        out.put("componentsDir", project.displayPath(componentsDir()));
        out.put("componentsNamespace", NAMESPACE);
        return LynResponse.json(out);
    }

    private static LynResponse uiPreview(LynRequest req) {
        String file = req.query("file");
        if (file == null || file.trim().isEmpty()) return error("File parameter is required", 400);
        return LynResponse.json(RemoteRegistry.preview(file.trim(), repo(req.query("repo")), branch(req.query("branch"))).toMap());
    }

    /**
     * The demo of a component of the online registry, as a page. It is somebody else's code: {@link RemoteDemo} runs it
     * in a process of its own, and the browser keeps the page apart from Studio (no scripts of it see Studio's origin).
     */
    private static LynResponse uiDemo(LynRequest req) {
        String file = req.query("file"), demo = req.query("demo");
        if (file == null || file.trim().isEmpty() || demo == null || demo.trim().isEmpty()) {
            return demo(LynResponse.text("Both file and demo parameters are required", 400));
        }
        try {
            String repo = repo(req.query("repo"));
            RemoteRegistry.Preview component = RemoteRegistry.preview(file.trim(), repo, branch(req.query("branch")));
            // The same commit, also when the branch moves between the two
            RemoteRegistry.Preview shown = RemoteRegistry.preview(demo.trim(), repo, component.commit);
            String title = file.trim().substring(file.trim().lastIndexOf('/') + 1).replaceAll("\\..*", "") + " Demo";
            return demo(LynResponse.html(RemoteDemo.page(title, component.source, shown.source), 200, Collections.<String, String>emptyMap()));
        } catch (RuntimeException e) { // shown in the frame, as text
            return demo(LynResponse.text(Mask.message(e), 500));
        }
    }

    /** The headers of whatever the frame shows, an error too (it may repeat the demo's own words): also right when it is opened by itself. */
    private static LynResponse demo(LynResponse res) {
        res.headers.put("Cache-Control", "no-store");
        res.headers.put("Content-Security-Policy", "sandbox allow-scripts; frame-ancestors 'self'; form-action 'none'; base-uri 'none'");
        res.headers.put("X-Frame-Options", "SAMEORIGIN");
        res.headers.put("X-Content-Type-Options", "nosniff");
        res.headers.put("Referrer-Policy", "no-referrer");
        return res;
    }

    /** After a file was written: a mistake in it is Diagnostics' business, not a failed installation. */
    private LynResponse written(Map<String, Object> out) {
        try { refresh(); } catch (LynErrors.CompileError shownInDiagnostics) { /* see Diagnostics */ }
        return LynResponse.json(out);
    }

    private LynResponse uiRemoteInstall(LynRequest req) {
        Map<String, Object> body = body(req);
        String file = text(body, "file");
        if (file.isEmpty()) return error("Component file is required", 400);
        // The commit the developer looked at, not what the branch points to by now
        String commit = text(body, "commit");
        if (!commit.isEmpty() && !COMMIT.matcher(commit).matches()) return error("\"commit\" must be a full commit id (40 or 64 hex digits)", 422);
        RemoteRegistry.Installed done = RemoteRegistry.installPinned(file, componentsDir(), repo(text(body, "repo")), branch(text(body, "branch")),
            commit.isEmpty() ? null : commit, flag(body, "force"), project);
        return written(Java8.linkedMap("ok", true, "path", project.displayPath(done.path), "namespace", NAMESPACE, "commit", done.commit, "sha256", done.sha256));
    }

    private LynResponse uiAdd(LynRequest req) {
        String name = text(body(req), "name");
        if (name.isEmpty()) return error("Component name is required", 400);
        Path path = UiKit.add(name, componentsDir(), flag(body(req), "force"), project);
        return written(Java8.linkedMap("ok", true, "path", project.displayPath(path), "namespace", NAMESPACE));
    }

    private LynResponse uiCrud(LynRequest req) {
        Map<String, Object> body = body(req);
        String model = text(body, "model");
        if (model.isEmpty()) return error("Model or table name is required", 400);
        String fields = text(body, "fields");
        CrudScaffold.Result r = CrudScaffold.generate(project, model, fields.isEmpty() ? null : CrudScaffold.parseFields(fields),
            flag(body, "virtual"), flag(body, "auth"), flag(body, "force"));
        Map<String, Object> made = Java8.linkedMap("ok", true, "path", project.displayPath(r.path), "component", r.component, "table", r.table,
            "route", r.route, "mode", r.mode);
        if (r.migration != null) made.put("migration", project.displayPath(r.migration)); // the table isn't there yet: migrations/run makes it
        return written(made);
    }

    /** A project file as a bundle. Only the project's own source files: the path comes from the page. */
    private LynResponse uiExport(LynRequest req) {
        Map<String, Object> body = body(req);
        String wanted = text(body, "file");
        if (wanted.isEmpty() || wanted.contains("..")) return error("Valid project .lynk or .lkot file is required", 400);
        Path file = null;
        try {
            Path root = project.config().root.toRealPath();
            for (Path p : project.files()) {
                if (project.displayPath(p).equals(wanted.replaceFirst("^/+", "")) && p.toRealPath().startsWith(root)) file = p;
            }
        } catch (IOException gone) { /* unknown */ }
        if (file == null) return error("Only .lynk and .lkot files inside the project's sources can be exported", 404);
        Map<String, Object> meta = new LinkedHashMap<>();
        for (String key : new String[] { "name", "version", "author", "description" }) {
            if (!text(body, key).isEmpty()) meta.put(key, text(body, key));
        }
        return LynResponse.json(Java8.linkedMap("ok", true, "bundle", UiKit.export(file, null, meta)));
    }

    private LynResponse uiInstall(LynRequest req) {
        String bundle = text(body(req), "bundle");
        if (bundle.isEmpty()) return error("Paste a .lyn-ui.json bundle to install", 400);
        Path path = UiKit.installText(bundle, componentsDir(), flag(body(req), "force"), project);
        return written(Java8.linkedMap("ok", true, "path", project.displayPath(path), "namespace", NAMESPACE));
    }

    // Diagnostics

    private Map<String, Object> diagnostics() {
        CheckResult check = project.check();
        List<Map<String, Object>> problems = new ArrayList<>();
        Map<String, Integer> errors = new TreeMap<>();
        for (Path file : project.files()) errors.put(project.displayPath(file), 0);
        for (Map<String, Object> d : check.diagnostics()) {
            String file = relPath(d.get("file") == null ? null : String.valueOf(d.get("file")));
            problems.add(Java8.linkedMap("message", d.get("message"), "file", file, "line", d.get("line"), "column", d.get("col")));
            errors.merge(file, 1, Integer::sum); // one that isn't a .lynk file too: a helper class
        }
        List<Map<String, Object>> checked = new ArrayList<>();
        for (Map.Entry<String, Integer> e : errors.entrySet()) checked.add(Java8.linkedMap("file", e.getKey(), "errors", e.getValue(), "warnings", 0));
        checked.sort(Comparator.comparingInt((Map<String, Object> c) -> (Integer) c.get("errors")).reversed()); // (then by file, as they are)
        return Java8.linkedMap("files", check.files(), "checked", checked, "problems", problems);
    }
}
