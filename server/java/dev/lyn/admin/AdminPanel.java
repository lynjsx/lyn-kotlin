package dev.lyn.admin;

import dev.lyn.*;
import dev.lyn.AdminGroups.GroupMeta;
import dev.lyn.AdminRegistry.AdminMeta;
import dev.lyn.AdminRegistry.ParamSpec;
import dev.lyn.AdminRegistry.RegisteredItem;
import dev.lyn.LynErrors.HttpError;
import dev.lyn.LynErrors.ValidationError;
import dev.lyn.LynProject.AdminFnEntry;
import dev.lyn.LynProject.EndpointRoute;
import dev.lyn.auth.LynAuth;
import dev.lyn.compiler.Analyzer.AuthAnn;
import dev.lyn.compiler.Analyzer.Param;
import dev.lyn.compiler.Analyzer.PermissionAnn;
import dev.lyn.compiler.Analyzer.RateLimitAnn;
import dev.lyn.db.LynDb;
import dev.lyn.env.LynEnv;
import dev.lyn.http.LocalVisitor;
import dev.lyn.http.LynApp;
import dev.lyn.http.LynRequest;
import dev.lyn.http.LynResponse;
import dev.lyn.http.UploadedFile;
import dev.lyn.json.LynJson;
import dev.lyn.runtime.ComponentContext;
import dev.lyn.runtime.ContextStore;
import dev.lyn.runtime.ServerRegistry;
import dev.lyn.studio.Attributes;
import dev.lyn.studio.Mask;
import dev.lyn.studio.PortInfo;
import dev.lyn.studio.SharedUi;
import dev.lyn.util.Java8;
import dev.lyn.util.LogText;

import java.lang.reflect.Method;
import java.net.URI;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Application Admin Console mounted at {@code /_lyn/admin} (Java 8+).
 *
 * Mirrors Lyn Studio's visual design and security model while surfacing application-level
 * admin endpoints, server RPCs, admin-only {@code @Admin} functions, programmatic handlers,
 * CSV imports, granular RBAC Permission Objects / Roles / User Groups, and built-in docs.
 */
public final class AdminPanel {
    public static final String PREFIX = "/_lyn/admin";
    public static final String HEADER = "X-Lyn-Admin";
    public static final String HOSTS_ENV = "LYN_ADMIN_HOSTS";
    public static final String SESSION_COOKIE = "lyn_admin_session";
    /** Token purpose of the admin cookie: an app session token (or any other) is not an admin sign-in. */
    public static final String TOKEN_PURPOSE = "admin";

    /** The permission for the Access Control tab, for people who aren't administrators: they can't grant more than they hold. */
    public static final String RBAC_PERMISSION = "admin.rbac";

    private static final long SESSION_TTL_SECONDS = 8L * 3600L;
    private static final int LOGIN_RATE_MAX = 10;
    private static final long LOGIN_RATE_WINDOW_MS = 60_000L;
    private static final Pattern COOKIE_RE = Pattern.compile("(?:^|;\\s*)" + Pattern.quote(SESSION_COOKIE) + "=([^;]+)");
    private static final Set<String> ADMIN_ROLES = Java8.setOf("admin", "super", "superadmin", "super_admin", "owner");

    private static final Map<String, Deque<Long>> LOGIN_ATTEMPTS = new ConcurrentHashMap<>();
    private static volatile String dummyHash;

    @FunctionalInterface
    public interface Authenticator {
        /** Return Boolean.TRUE, a Map<String, Object> user object, or null/Boolean.FALSE on failure. */
        Object authenticate(String identifier, String password, LynRequest request);
    }

    /** Runs {@code inner} inside a route's {@code @Middleware}. {@link LynApp#admin(Config)} supplies it. */
    @FunctionalInterface
    public interface MiddlewareRunner {
        LynResponse run(List<String> names, LynRequest request, Function<LynRequest, LynResponse> inner);
    }

    public static final class Config {
        private String title;
        private String defaultTitle = "Lyn Admin";
        private Predicate<LynRequest> guard;
        private String ability;
        private Authenticator authenticate;
        private boolean builtInLogin = true;
        private Boolean requireLogin;
        private boolean autoDiscover = true;
        private boolean includeAll = false;
        private boolean allowLoopbackDev = false;
        private final List<String> allowedHosts = new ArrayList<>();
        private String prefix = PREFIX;
        private String rpcPath = "/_lyn/rpc";
        private Supplier<String> studioUrl;
        private MiddlewareRunner middleware;

        public Config title(String title) {
            if (title != null && !title.trim().isEmpty()) this.title = title.trim();
            return this;
        }
        /** The title without a {@link #title(String)}: "&lt;name&gt; Admin" when lyn.json names the app. */
        public Config defaultTitle(String title) {
            if (title != null && !title.trim().isEmpty()) this.defaultTitle = title.trim();
            return this;
        }
        public Config guard(Predicate<LynRequest> guard) { this.guard = guard; return this; }
        public Config ability(String ability) {
            this.ability = (ability != null && !ability.trim().isEmpty()) ? ability.trim() : null;
            return this;
        }
        public Config authenticate(Authenticator authenticate) { this.authenticate = authenticate; return this; }
        public Config builtInLogin(boolean builtInLogin) { this.builtInLogin = builtInLogin; return this; }
        public Config requireLogin(Boolean requireLogin) { this.requireLogin = requireLogin; return this; }
        public Config autoDiscover(boolean autoDiscover) { this.autoDiscover = autoDiscover; return this; }
        public Config includeAll(boolean includeAll) { this.includeAll = includeAll; return this; }
        public Config allowLoopbackDev(boolean allowLoopbackDev) { this.allowLoopbackDev = allowLoopbackDev; return this; }
        public Config allowedHosts(String... hosts) {
            this.allowedHosts.clear();
            if (hosts != null) this.allowedHosts.addAll(Arrays.asList(hosts));
            return this;
        }
        public Config allowedHosts(Collection<String> hosts) {
            this.allowedHosts.clear();
            if (hosts != null) this.allowedHosts.addAll(hosts);
            return this;
        }
        public Config prefix(String prefix) {
            if (prefix != null && !prefix.trim().isEmpty()) {
                String p = prefix.trim();
                while (p.endsWith("/") && p.length() > 1) p = p.substring(0, p.length() - 1);
                this.prefix = p.startsWith("/") ? p : ("/" + p);
            }
            return this;
        }
        public Config rpcPath(String rpcPath) {
            if (rpcPath != null && !rpcPath.trim().isEmpty()) this.rpcPath = rpcPath.trim();
            return this;
        }
        public Config studioUrl(Supplier<String> studioUrl) { this.studioUrl = studioUrl; return this; }
        public Config studioUrl(String url) { this.studioUrl = () -> url; return this; }
        public Config middleware(MiddlewareRunner middleware) { this.middleware = middleware; return this; }

        public Predicate<LynRequest> guard() { return guard; }
        public String ability() { return ability; }
        public Authenticator authenticate() { return authenticate; }
        public boolean allowLoopbackDev() { return allowLoopbackDev; }
    }

    public static Config config() { return new Config(); }

    private static final class HandlerTarget {
        final String kind;
        final EndpointRoute endpoint;
        final ServerRegistry.Entry rpc;
        final AdminFnEntry adminFn;
        final RegisteredItem registered;
        final Map<String, Object> meta;

        HandlerTarget(String kind, EndpointRoute endpoint, ServerRegistry.Entry rpc,
                      AdminFnEntry adminFn, RegisteredItem registered, Map<String, Object> meta) {
            this.kind = kind;
            this.endpoint = endpoint;
            this.rpc = rpc;
            this.adminFn = adminFn;
            this.registered = registered;
            this.meta = meta;
        }

        List<String> middleware() {
            if (endpoint != null) return endpoint.middleware();
            if (rpc != null) return rpc.middleware();
            return adminFn != null ? adminFn.middleware() : Collections.<String>emptyList();
        }
    }

    public static final class DiscoveryResult {
        private final List<Map<String, Object>> groups;
        private final List<Map<String, Object>> items;
        private final Map<String, HandlerTarget> handlers;

        DiscoveryResult(List<Map<String, Object>> groups, List<Map<String, Object>> items,
                        Map<String, HandlerTarget> handlers) {
            this.groups = groups;
            this.items = items;
            this.handlers = handlers;
        }

        public List<Map<String, Object>> groups() { return groups; }
        public List<Map<String, Object>> items() { return items; }
        Map<String, HandlerTarget> handlers() { return handlers; }
    }

    private final LynProject project;
    private final String title;
    private final Predicate<LynRequest> guard;
    private final String ability;
    private final Authenticator authenticate;
    private final boolean builtInLogin;
    private final Boolean requireLogin;
    private final boolean autoDiscover;
    private final boolean includeAll;
    private final boolean allowLoopbackDev;
    private final List<String> allowedHosts;
    private final String prefix;
    private final String rpcPath;
    private final Supplier<String> studioUrl;
    private final MiddlewareRunner middleware;

    public AdminPanel(LynProject project, Config cfg) {
        Config c = cfg != null ? cfg : new Config();
        this.project = project;
        this.title = c.title != null ? c.title : c.defaultTitle;
        this.guard = c.guard;
        this.ability = c.ability;
        this.authenticate = c.authenticate;
        this.builtInLogin = c.builtInLogin;
        this.requireLogin = c.requireLogin;
        this.autoDiscover = c.autoDiscover;
        this.includeAll = c.includeAll;
        // Never in production, whatever the configuration says
        this.allowLoopbackDev = !LynConfig.isProductionEnv() && c.allowLoopbackDev;
        this.allowedHosts = new ArrayList<>(c.allowedHosts);
        this.prefix = c.prefix;
        this.rpcPath = c.rpcPath;
        this.studioUrl = c.studioUrl;
        this.middleware = c.middleware;
    }

    public String prefix() { return prefix; }
    public String title() { return title; }

    public boolean handles(String path) {
        if (path == null) return false;
        return path.equals(prefix) || path.startsWith(prefix + "/");
    }

    public static boolean hasEnvCredentials() {
        return envStr("LYN_ADMIN_PASSWORD_HASH") != null || envStr("LYN_ADMIN_PASSWORD") != null;
    }

    public static void clearRateLimits() {
        LOGIN_ATTEMPTS.clear();
        ACCOUNT_FAILURES.clear();
        KNOWN_ADDRESSES.clear();
    }

    /** Decodes and returns the authenticated admin session user from the request cookie, or null. */
    public Map<String, Object> resolveAdminSessionUser(LynRequest req) {
        if (req == null) return null;
        if (req.adminSession == null) {
            Map<String, Object> user = readAdminSession(req);
            req.adminSession = user != null ? user : Collections.<String, Object>emptyMap();
        }
        return req.adminSession.isEmpty() ? null : req.adminSession;
    }

    private Map<String, Object> readAdminSession(LynRequest req) {
        String cookieHdr = req.header("cookie");
        if (cookieHdr == null || cookieHdr.isEmpty()) return null;
        Matcher m = COOKIE_RE.matcher(cookieHdr);
        if (!m.find()) return null;
        String token = m.group(1).trim();
        if (token.isEmpty()) return null;
        try {
            Map<String, Object> decoded = LynAuth.verifyToken(TOKEN_PURPOSE, token);
            if (decoded == null) return null;
            return currentAccount(decoded, req);
        } catch (AccountsUnreachable e) {
            throw e; // whose session it is can't be told: that isn't nobody's
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * The account a session token stands for, as it is now: a token is good for 8 hours, but not for an account that
     * has been deleted, demoted or given another password since. Null when it no longer is that account's session.
     */
    private Map<String, Object> currentAccount(Map<String, Object> token, LynRequest req) {
        String source = strVal(token.get("_src"));
        if ("custom".equals(source)) {
            return authenticate != null ? normalizeUser(token) : null; // only the app's authenticator knows more
        }
        if ("env".equals(source)) {
            return authenticate == null && hasEnvCredentials() && LynAuth.secureCompare(envFingerprint(), strVal(token.get("_pv")))
                ? normalizeUser(token) : null;
        }
        if ("dev".equals(source)) {
            return normalizeUser(devAdminAccount(token.get("_uid"), req)); // only where, and for whom, it could be made now
        }
        if (!"account".equals(source) || authenticate != null || hasEnvCredentials()) return null;
        Map<String, Object> row = accountById(token.get("_uid"));
        if (row == null || !(row.get(LynAuth.passwordColumn()) instanceof String)) return null;
        if (!LynAuth.secureCompare(fingerprint((String) row.get(LynAuth.passwordColumn())), strVal(token.get("_pv")))) return null;
        return normalizeUser(row);
    }

    /** The account's row (password column included) from the users table, or the registered accounts without one. */
    private Map<String, Object> accountById(Object id) {
        if (id == null) return null;
        if (hasDbUsersTable()) return fromDatabase(() -> LynAuth.accountRow(id));
        for (Map<String, Object> u : LynAuth.registeredUsersRaw()) {
            if (String.valueOf(id).equals(String.valueOf(accountId(u)))) return u;
        }
        return null;
    }

    private static Object accountId(Map<String, Object> row) {
        return LynAuth.idOf(row);
    }

    /** Ties a session to the password it was made with, without putting the hash in the cookie. */
    private static String fingerprint(String storedPassword) {
        return LynAuth.hmacHex("lyn-admin-password:" + storedPassword, LynAuth.secret()).substring(0, 32);
    }

    private static String envFingerprint() {
        return fingerprint(envStr("LYN_ADMIN_PASSWORD_HASH") + "\n" + envStr("LYN_ADMIN_PASSWORD") + "\n" + envStr("LYN_ADMIN_EMAIL") + "\n" + envStr("LYN_ADMIN_USER"));
    }

    public LynResponse handle(LynRequest req) {
        LynResponse hostErr = hostError(req);
        if (hostErr != null) {
            return withSecurityHeaders(hostErr);
        }
        // While nothing says who may come in, a dev server's console is this computer's: its sign-in page and the
        // passwords of the users table too, also for a tunnel's visitors
        if (allowLoopbackDev && !hasExplicitAuth() && !LocalVisitor.isLocal(req)) {
            return withSecurityHeaders(onlyLocal(req));
        }

        String sub = req.path.length() > prefix.length() ? req.path.substring(prefix.length()) : "/";
        if (sub.isEmpty()) sub = "/";
        String method = req.method;

        // Public Admin auth routes
        if ("/login".equals(sub)) {
            if (!builtInLogin) {
                return withSecurityHeaders(LynResponse.text("Not Found", 404));
            }
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                return withSecurityHeaders(LynResponse.json(Java8.linkedMap("ok", false, "error", "Method Not Allowed"),
                    405, Java8.mapOf("Allow", "GET, HEAD")));
            }
            String html = "HEAD".equals(method) ? "" : renderLoginHtml(req);
            return withSecurityHeaders(LynResponse.html(html, 200, Collections.<String, String>emptyMap()));
        }

        if ("/api/login".equals(sub)) {
            LynResponse callErr = requireAdminCall(req);
            if (callErr != null) return withSecurityHeaders(callErr);
            if (!builtInLogin) {
                return withSecurityHeaders(LynResponse.json(Java8.linkedMap("ok", false, "error", "Built-in login is disabled"), 404));
            }
            return withSecurityHeaders(answer(req, () -> apiLogin(req)));
        }

        if ("/api/dev-login".equals(sub)) {
            LynResponse callErr = requireAdminCall(req);
            if (callErr != null) return withSecurityHeaders(callErr);
            return withSecurityHeaders(answer(req, () -> apiDevLogin(req)));
        }

        if ("/api/logout".equals(sub)) {
            LynResponse callErr = requireAdminCall(req);
            if (callErr != null) return withSecurityHeaders(callErr);
            return withSecurityHeaders(apiLogout(req));
        }

        boolean isApi = sub.startsWith("/api/");
        Map<String, Object> adminSession;
        try {
            adminSession = resolveAdminSessionUser(req);
        } catch (AccountsUnreachable e) {
            // The app's own rule, or its choice to ask for no sign-in, doesn't need the accounts
            if (guard == null && (ability != null || !Boolean.FALSE.equals(requireLogin))) return withSecurityHeaders(accountsUnreachable(req, sub.startsWith("/api/"), e));
            adminSession = null;
        }
        Object rawUser = adminSession != null ? adminSession : (req.user != null ? req.user : LynAuth.user());
        Map<String, Object> activeUser = normalizeUser(rawUser);

        if (isApi) {
            LynResponse callErr = requireAdminCall(req);
            if (callErr != null) return withSecurityHeaders(callErr);
        }

        LynResponse refused;
        try {
            refused = accessError(req, isApi, adminSession, rawUser);
        } catch (AccountsUnreachable e) {
            refused = accountsUnreachable(req, isApi, e);
        }
        if (refused != null) {
            return withSecurityHeaders(refused);
        }

        if ("/".equals(sub)) {
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                return withSecurityHeaders(LynResponse.json(Java8.linkedMap("ok", false, "error", "Method Not Allowed"),
                    405, Java8.mapOf("Allow", "GET, HEAD")));
            }
            String html = "HEAD".equals(method) ? "" : renderAdminHtml();
            return withSecurityHeaders(LynResponse.html(html, 200, Collections.<String, String>emptyMap()));
        }

        if (isApi) {
            String action = sub.substring(5);
            return withSecurityHeaders(answer(req, () -> handleApi(action, req, activeUser, rawUser)));
        }

        return withSecurityHeaders(LynResponse.text("Not Found", 404));
    }

    // -------------------------------------------------------------------------
    // Discovery

    public DiscoveryResult discover(boolean filterByCurrentUser, Object activeUser) {
        List<Map<String, Object>> items = new ArrayList<>();
        Map<String, HandlerTarget> handlers = new LinkedHashMap<>();
        Set<String> seenFnLower = new HashSet<>();

        // 1. HTTP Endpoints (@Route)
        for (EndpointRoute ep : project.endpoints()) {
            seenFnLower.add(ep.name().toLowerCase(Locale.ROOT));
            String primaryMethod = ep.methods().isEmpty() ? "GET" : ep.methods().get(0);
            Map<String, Object> item = inspectEndpoint(ep, primaryMethod);
            if (item == null) continue;
            if (filterByCurrentUser && !canUserAccessItem(item, activeUser)) continue;
            items.add(item);
            handlers.put(String.valueOf(item.get("id")), new HandlerTarget("endpoint", ep, null, null, null, item));
        }

        // 2. Public Server RPCs
        for (ServerRegistry.Entry rpc : project.serverRegistry().all()) {
            String low = rpc.name().toLowerCase(Locale.ROOT);
            if (seenFnLower.contains(low)) continue;
            seenFnLower.add(low);
            Map<String, Object> item = inspectRpc(rpc);
            if (item == null) continue;
            if (filterByCurrentUser && !canUserAccessItem(item, activeUser)) continue;
            items.add(item);
            handlers.put(String.valueOf(item.get("id")), new HandlerTarget("rpc", null, rpc, null, null, item));
        }

        // 3. Admin-only @Admin .lynk functions (not endpoints and never exposed on /_lyn/rpc)
        for (AdminFnEntry af : project.adminOnlyFunctions()) {
            String low = af.name().toLowerCase(Locale.ROOT);
            if (seenFnLower.contains(low)) continue;
            seenFnLower.add(low);
            if (af.admin() == null || af.admin().hidden) continue;
            Map<String, Object> item = buildItem(
                "admin_rpc:" + af.name(),
                "admin_rpc",
                af.name(),
                af.method(),
                af.params(),
                af.auth(),
                af.permissions(),
                af.admin(),
                null,
                null,
                af.docSummary(),
                project.displayPath(Paths.get(af.file())) + ":" + af.line(),
                "attribute",
                Attributes.of(af.auth(), af.rateLimit(), af.middleware(), af.admin(), af.permissions())
            );
            if (filterByCurrentUser && !canUserAccessItem(item, activeUser)) continue;
            items.add(item);
            handlers.put(String.valueOf(item.get("id")), new HandlerTarget("admin_rpc", null, null, af, null, item));
        }

        // 4. Programmatically registered handlers via AdminRegistry.register(...)
        for (RegisteredItem reg : AdminRegistry.registered().values()) {
            if (reg.meta().hidden) continue;
            Map<String, Object> item = buildRegisteredItem(reg);
            if (filterByCurrentUser && !canUserAccessItem(item, activeUser)) continue;
            items.add(item);
            handlers.put(String.valueOf(item.get("id")), new HandlerTarget("registered", null, null, null, reg, item));
        }

        // Sort items within groups
        items.sort((a, b) -> {
            int c = Integer.compare(toInt(a.get("order"), 100), toInt(b.get("order"), 100));
            if (c != 0) return c;
            c = strVal(a.get("title")).toLowerCase(Locale.ROOT).compareTo(strVal(b.get("title")).toLowerCase(Locale.ROOT));
            if (c != 0) return c;
            return strVal(a.get("id")).compareTo(strVal(b.get("id")));
        });

        // Aggregate groups with AdminGroups metadata and item groupOrder
        Map<String, GroupMeta> registeredGroups = AdminGroups.groups();
        Map<String, Map<String, Object>> groupMap = new LinkedHashMap<>();
        for (Map<String, Object> item : items) {
            String grpName = strVal(item.get("group"));
            String key = grpName.toLowerCase(Locale.ROOT);
            GroupMeta reg = registeredGroups.get(key);
            Map<String, Object> gm = groupMap.get(key);
            Integer itemGroupOrder = item.get("groupOrder") instanceof Number ? ((Number) item.get("groupOrder")).intValue() : null;
            int itemOrder = toInt(item.get("order"), 100);
            if (gm == null) {
                String finalName = reg != null ? reg.name() : grpName;
                gm = new LinkedHashMap<>();
                gm.put("name", finalName);
                gm.put("slug", slugify(finalName));
                gm.put("icon", reg != null ? reg.icon() : "");
                gm.put("order", reg != null ? reg.order() : (itemGroupOrder != null ? itemGroupOrder : itemOrder));
                gm.put("description", reg != null ? reg.description() : "");
                gm.put("count", 0);
                gm.put("types", new LinkedHashMap<String, Integer>()); // how many of each
                groupMap.put(key, gm);
            } else if (reg == null && itemGroupOrder != null && itemGroupOrder < toInt(gm.get("order"), 100)) {
                gm.put("order", itemGroupOrder);
            }
            gm.put("count", toInt(gm.get("count"), 0) + 1);
            @SuppressWarnings("unchecked")
            Map<String, Integer> types = (Map<String, Integer>) gm.get("types");
            types.merge(strVal(item.get("type")), 1, Integer::sum);
        }

        List<Map<String, Object>> groups = new ArrayList<>(groupMap.values());
        groups.sort((a, b) -> {
            int c = Integer.compare(toInt(a.get("order"), 100), toInt(b.get("order"), 100));
            if (c != 0) return c;
            return strVal(a.get("name")).toLowerCase(Locale.ROOT).compareTo(strVal(b.get("name")).toLowerCase(Locale.ROOT));
        });

        // The slug is the group's address on the page. Two names ("R&D" and "R D", or two without a Latin letter) can
        // come to the same one, or to one of the console's own tabs
        Set<String> taken = new HashSet<>(Arrays.asList("overview", "rbac", "docs"));
        for (Map<String, Object> group : groups) {
            String base = strVal(group.get("slug")), slug = base;
            for (int n = 2; !taken.add(slug); n++) slug = base + "-" + n;
            group.put("slug", slug);
        }
        for (Map<String, Object> item : items) {
            item.put("groupSlug", groupMap.get(strVal(item.get("group")).toLowerCase(Locale.ROOT)).get("slug"));
        }

        return new DiscoveryResult(groups, items, handlers);
    }

    private Map<String, Object> inspectEndpoint(EndpointRoute ep, String primaryMethod) {
        String id = "endpoint:" + primaryMethod + ":" + ep.pattern();
        String source = project.displayPath(Paths.get(ep.file())) + ":" + ep.line();
        if (ep.admin() != null) {
            if (ep.admin().hidden) return null;
            return buildItem(id, "endpoint", ep.name(), ep.method(), ep.fnParams(), ep.auth(), ep.permissions(),
                ep.admin(), ep, primaryMethod, ep.docSummary(), source, "attribute", Attributes.of(ep));
        }
        if (!includeAll && !(autoDiscover && matchesConvention(ep.name(), ep.pattern(), ep.auth()))) {
            return null;
        }
        AdminMeta inferred = inferMeta(ep.name(), ep.method(), ep.fnParams(), ep, primaryMethod);
        return buildItem(id, "endpoint", ep.name(), ep.method(), ep.fnParams(), ep.auth(), ep.permissions(),
            inferred, ep, primaryMethod, ep.docSummary(), source, "convention", Attributes.of(ep));
    }

    private Map<String, Object> inspectRpc(ServerRegistry.Entry rpc) {
        String id = "rpc:" + rpc.name();
        String source = project.displayPath(Paths.get(rpc.file())) + ":" + rpc.line();
        if (rpc.admin() != null) {
            if (rpc.admin().hidden) return null;
            return buildItem(id, "rpc", rpc.name(), rpc.method(), rpc.params(), rpc.auth(), rpc.permissions(),
                rpc.admin(), null, null, rpc.docSummary(), source, "attribute", Attributes.of(rpc));
        }
        if (!includeAll && !(autoDiscover && matchesConvention(rpc.name(), null, rpc.auth()))) {
            return null;
        }
        AdminMeta inferred = inferMeta(rpc.name(), rpc.method(), rpc.params(), null, "POST");
        return buildItem(id, "rpc", rpc.name(), rpc.method(), rpc.params(), rpc.auth(), rpc.permissions(),
            inferred, null, null, rpc.docSummary(), source, "convention", Attributes.of(rpc));
    }

    private boolean matchesConvention(String fnName, String path, AuthAnn auth) {
        if (path != null) {
            String p = path.toLowerCase(Locale.ROOT);
            if (p.equals("/admin") || p.startsWith("/admin/") || p.equals("/api/admin")
                || p.startsWith("/api/admin/") || p.contains("/admin/")) {
                return true;
            }
        }
        if (fnName != null) {
            String low = fnName.toLowerCase(Locale.ROOT);
            if (low.startsWith("admin_") || (fnName.startsWith("admin") && fnName.length() > 5 && Character.isUpperCase(fnName.charAt(5)))) {
                return true;
            }
        }
        if (auth != null && auth.ability() != null && auth.ability().toLowerCase(Locale.ROOT).contains("admin")) {
            return true;
        }
        return false;
    }

    private AdminMeta inferMeta(String fnName, Method method, List<Param> declared, EndpointRoute ep, String httpMethod) {
        String group = "General";
        if (ep != null && ep.pattern() != null) {
            String[] rawSegs = ep.pattern().replaceAll("^/+|/+$", "").split("/");
            List<String> segs = new ArrayList<>();
            for (String s : rawSegs) {
                if (s.isEmpty() || s.startsWith("{") || s.startsWith(":")) continue;
                segs.add(s);
            }
            while (!segs.isEmpty() && ("api".equalsIgnoreCase(segs.get(0)) || "admin".equalsIgnoreCase(segs.get(0)))) {
                segs.remove(0);
            }
            if (!segs.isEmpty()) {
                group = humanize(segs.get(0));
            }
        }

        String lower = snake(fnName);
        String m = httpMethod == null ? "POST" : httpMethod.toUpperCase(Locale.ROOT);
        boolean hasParams = false;
        boolean hasUpload = false;
        Class<?>[] pTypes = method != null ? method.getParameterTypes() : new Class<?>[0];
        for (int i = 0; i < pTypes.length; i++) {
            if (pTypes[i] == UploadedFile.class) hasUpload = true;
            if (pTypes[i] != LynRequest.class) hasParams = true;
        }

        String pathLower = ep != null && ep.pattern() != null ? ep.pattern().toLowerCase(Locale.ROOT) : "";
        String type;
        if ((hasUpload && (lower + " " + pathLower).matches(".*(import|csv|bulk).*"))
            || lower.matches("^(import_|csv_import|bulk_import).*")) {
            type = Admin.IMPORT;
        } else if (lower.matches(".*(stats|metrics|kpi|summary|overview|counts).*")) {
            type = Admin.STATS;
        } else if (lower.matches(".*(audit|log|logs|activity|activities|events|feed|history).*")) {
            type = Admin.LOG;
        } else if (lower.matches(".*(chart|breakdown|series|trend|distribution).*")) {
            type = Admin.CHART;
        } else if (lower.matches(".*(health|status|info|config|detail|inspect|get_|show_).*")) {
            type = Admin.DETAIL;
        } else if ("GET".equals(m) || lower.matches("^(list_|all_|search_|find_|browse_|fetch_).*")) {
            type = Admin.TABLE;
        } else if ("DELETE".equals(m) || lower.matches("^(delete_|remove_|purge_|prune_|clear_|reset_|flush_|run_|trigger_|dispatch_|revoke_|suspend_|ban_).*")) {
            type = Admin.ACTION;
        } else {
            type = hasParams ? Admin.FORM : Admin.ACTION;
        }

        boolean danger = "DELETE".equals(m)
            || lower.matches(".*(delete|remove|purge|prune|flush|revoke|reset|drop|destroy|ban|suspend).*");
        String title = humanize(fnName);
        return new AdminMeta(group, type, title, "", "", 100, null, null,
            Collections.<String, Map<String, Object>>emptyMap(), Collections.<String>emptyList(),
            danger ? ("Are you sure you want to run " + title + "?") : null,
            danger, null, null, false);
    }

    private static final List<String> RUN_BY_HAND = Java8.listOf(Admin.FORM, Admin.ACTION, Admin.IMPORT, Admin.CUSTOM);

    /** A route's pattern as the console's page fills it in: {@code /users/:id} and {@code /files/*path} with their names in braces. */
    private static String withBraces(String pattern) {
        String p = pattern.replaceAll("(?<=/)[:*]([^/]+)", "{$1}");
        return p.startsWith("/") ? p : "/" + p;
    }

    private Map<String, Object> buildItem(String id, String kind, String fn, Method method, List<Param> declared,
                                          AuthAnn auth, List<PermissionAnn> permissions, AdminMeta admin,
                                          EndpointRoute ep, String primaryMethod, String docSummary,
                                          String source, String discovery, List<String> attributes) {
        String itemTitle = (admin.title != null && !admin.title.trim().isEmpty()) ? admin.title.trim() : humanize(fn);
        String desc = !admin.description.isEmpty() ? admin.description : (docSummary != null ? docSummary : "");
        List<String> placeholders = ep != null ? ep.paramNames() : Collections.<String>emptyList();
        List<Map<String, Object>> params = extractMethodParams(method, declared, admin.fields, placeholders, ep, primaryMethod);

        boolean hasUpload = false;
        boolean hasRequired = false;
        for (Map<String, Object> p : params) {
            if ("file".equals(p.get("input"))) hasUpload = true;
            if (Boolean.TRUE.equals(p.get("required")) && (p.get("default") == null || "".equals(p.get("default")))) {
                hasRequired = true;
            }
        }

        // What changes something runs when somebody asks for it, whatever the app says: Refresh would run it again
        boolean autoLoad = !RUN_BY_HAND.contains(admin.type) && (admin.autoLoad != null
            ? admin.autoLoad.booleanValue()
            : AdminRegistry.defaultAutoLoad(admin.type) && !hasRequired);

        String authAbility = admin.ability;
        if (authAbility == null && auth != null && auth.ability() != null && !auth.ability().isEmpty()) {
            authAbility = auth.ability();
        }
        if (authAbility == null && permissions != null) {
            for (PermissionAnn p : permissions) {
                if (p.enforce()) {
                    authAbility = p.key();
                    break;
                }
            }
        }

        String submitLabel = (admin.submitLabel != null && !admin.submitLabel.trim().isEmpty())
            ? admin.submitLabel.trim() : defaultSubmitLabel(admin.type);

        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", id);
        item.put("kind", kind);
        item.put("group", admin.group);
        item.put("groupSlug", null); // set with the groups
        item.put("groupOrder", admin.groupOrder);
        item.put("type", admin.type);
        item.put("title", itemTitle);
        item.put("description", desc);
        item.put("icon", strVal(admin.icon));
        item.put("order", admin.order);
        item.put("ability", authAbility);
        item.put("method", ep != null ? primaryMethod : "POST");
        item.put("path", ep != null ? withBraces(ep.pattern()) : null);
        item.put("fn", fn);
        item.put("placeholders", placeholders);
        item.put("hasUpload", hasUpload);
        item.put("params", params);
        item.put("columns", new ArrayList<>(admin.columns));
        item.put("attributes", attributes);
        item.put("source", source);
        item.put("confirm", admin.confirm);
        item.put("danger", admin.danger);
        item.put("autoLoad", autoLoad);
        item.put("submitLabel", submitLabel);
        item.put("discovery", discovery);
        return item;
    }

    private Map<String, Object> buildRegisteredItem(RegisteredItem reg) {
        AdminMeta admin = reg.meta();
        String itemTitle = (admin.title != null && !admin.title.trim().isEmpty()) ? admin.title.trim() : humanize(reg.id());
        List<Map<String, Object>> params = extractRegisteredParams(reg.params(), admin.fields);
        boolean hasUpload = false;
        boolean hasRequired = false;
        for (Map<String, Object> p : params) {
            if ("file".equals(p.get("input"))) hasUpload = true;
            if (Boolean.TRUE.equals(p.get("required")) && (p.get("default") == null || "".equals(p.get("default")))) {
                hasRequired = true;
            }
        }
        // What changes something runs when somebody asks for it, whatever the app says: Refresh would run it again
        boolean autoLoad = !RUN_BY_HAND.contains(admin.type) && (admin.autoLoad != null
            ? admin.autoLoad.booleanValue()
            : AdminRegistry.defaultAutoLoad(admin.type) && !hasRequired);
        String submitLabel = (admin.submitLabel != null && !admin.submitLabel.trim().isEmpty())
            ? admin.submitLabel.trim() : defaultSubmitLabel(admin.type);

        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", "registered:" + reg.id());
        item.put("kind", "admin_rpc"); // called like one; "discovery" says that it was registered
        item.put("group", admin.group);
        item.put("groupSlug", null); // set with the groups
        item.put("groupOrder", admin.groupOrder);
        item.put("type", admin.type);
        item.put("title", itemTitle);
        item.put("description", admin.description);
        item.put("icon", strVal(admin.icon));
        item.put("order", admin.order);
        item.put("ability", admin.ability);
        item.put("method", "POST");
        item.put("path", null);
        item.put("fn", reg.id());
        item.put("placeholders", Collections.emptyList());
        item.put("hasUpload", hasUpload);
        item.put("params", params);
        item.put("columns", new ArrayList<>(admin.columns));
        item.put("attributes", Collections.emptyList());
        item.put("source", reg.source());
        item.put("confirm", admin.confirm);
        item.put("danger", admin.danger);
        item.put("autoLoad", autoLoad);
        item.put("submitLabel", submitLabel);
        item.put("discovery", "registered");
        return item;
    }

    private static List<Map<String, Object>> extractMethodParams(Method method, List<Param> declared,
                                                                 Map<String, Map<String, Object>> overrides,
                                                                 List<String> placeholders, EndpointRoute ep,
                                                                 String primaryMethod) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (method == null) return out;
        Set<String> pathSet = new HashSet<>(placeholders);
        Class<?>[] pTypes = method.getParameterTypes();
        List<Param> dec = declared != null ? declared : Collections.<Param>emptyList();
        boolean takesBody = ep != null && ("POST".equals(primaryMethod) || "PUT".equals(primaryMethod) || "PATCH".equals(primaryMethod));

        for (int i = 0; i < pTypes.length; i++) {
            Class<?> pt = pTypes[i];
            Param p = i < dec.size() ? dec.get(i) : null;
            String name = p != null ? p.name() : ("arg" + i);
            if (pt == LynRequest.class || "req".equals(name) || "request".equals(name)) {
                continue;
            }
            boolean isUpload = pt == UploadedFile.class;
            String javaType = p != null && p.type() != null ? p.type() : pt.getSimpleName();
            String typeKind = classifyType(pt, javaType);
            boolean hasDefault = p != null && p.defaultExpr() != null;
            Object defVal = hasDefault ? ServerRegistry.parseDefaultLiteral(p.defaultExpr()) : null;
            boolean nullable = !pt.isPrimitive();

            Map<String, Object> ov = overrides != null && overrides.containsKey(name) ? overrides.get(name) : Collections.<String, Object>emptyMap();
            String input = ov.get("type") instanceof String && !strVal(ov.get("type")).isEmpty()
                ? strVal(ov.get("type")).trim().toLowerCase(Locale.ROOT)
                : (isUpload ? "file" : inferInputType(name, typeKind));

            String source = ep == null ? "arg" : isUpload ? "file" : pathSet.contains(name) ? "path" : takesBody ? "body" : "query";

            List<Map<String, String>> options = normalizeOptions(ov.get("options"));
            if (!options.isEmpty() && !(ov.get("type") instanceof String && !strVal(ov.get("type")).isEmpty())) {
                input = "select";
            }

            boolean required;
            if (ov.containsKey("required") && ov.get("required") instanceof Boolean) {
                required = (Boolean) ov.get("required");
            } else if (pathSet.contains(name)) {
                required = true;
            } else if (hasDefault) {
                required = false;
            } else {
                required = true;
            }

            Object finalDefault = ov.containsKey("default") ? ov.get("default") : defVal;
            Object step = ov.containsKey("step") ? ov.get("step") : ("int".equals(typeKind) ? "1" : ("float".equals(typeKind) ? "any" : null));

            Map<String, Object> pm = new LinkedHashMap<>();
            pm.put("name", name);
            pm.put("label", ov.get("label") instanceof String && !strVal(ov.get("label")).isEmpty() ? ov.get("label") : humanize(name));
            pm.put("javaType", javaType);
            pm.put("valueType", typeKind);
            pm.put("input", input);
            pm.put("source", source);
            pm.put("required", required);
            pm.put("nullable", nullable);
            pm.put("default", finalDefault);
            pm.put("placeholder", strVal(ov.get("placeholder")));
            pm.put("help", strVal(ov.get("help")));
            pm.put("options", options);
            pm.put("min", ov.get("min"));
            pm.put("max", ov.get("max"));
            pm.put("step", step);
            pm.put("rows", ov.get("rows") instanceof Number ? ((Number) ov.get("rows")).intValue() : 3);
            out.add(pm);
        }
        return out;
    }

    private static List<Map<String, Object>> extractRegisteredParams(List<ParamSpec> specs,
                                                                     Map<String, Map<String, Object>> overrides) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (specs == null) return out;
        for (ParamSpec spec : specs) {
            String typeKind = classifyType(null, spec.javaType);
            Map<String, Object> ov = overrides != null && overrides.containsKey(spec.name) ? overrides.get(spec.name) : Collections.<String, Object>emptyMap();
            String input = ov.get("type") instanceof String && !strVal(ov.get("type")).isEmpty()
                ? strVal(ov.get("type")).trim().toLowerCase(Locale.ROOT)
                : ("UploadedFile".equals(spec.javaType) ? "file" : inferInputType(spec.name, typeKind));
            List<Map<String, String>> options = normalizeOptions(ov.get("options"));
            if (!options.isEmpty() && !(ov.get("type") instanceof String && !strVal(ov.get("type")).isEmpty())) {
                input = "select";
            }
            Map<String, Object> pm = new LinkedHashMap<>();
            pm.put("name", spec.name);
            pm.put("label", ov.get("label") instanceof String && !strVal(ov.get("label")).isEmpty() ? ov.get("label") : humanize(spec.name));
            pm.put("javaType", spec.javaType);
            pm.put("valueType", typeKind);
            pm.put("input", input);
            pm.put("source", "arg");
            pm.put("required", ov.get("required") instanceof Boolean ? ov.get("required") : spec.required);
            pm.put("nullable", spec.nullable);
            pm.put("default", ov.containsKey("default") ? ov.get("default") : spec.defaultValue);
            pm.put("placeholder", strVal(ov.get("placeholder")));
            pm.put("help", strVal(ov.get("help")));
            pm.put("options", options);
            pm.put("min", ov.get("min"));
            pm.put("max", ov.get("max"));
            pm.put("step", ov.containsKey("step") ? ov.get("step") : ("int".equals(typeKind) ? "1" : ("float".equals(typeKind) ? "any" : null)));
            pm.put("rows", ov.get("rows") instanceof Number ? ((Number) ov.get("rows")).intValue() : 3);
            out.add(pm);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, String>> normalizeOptions(Object raw) {
        List<Map<String, String>> out = new ArrayList<>();
        if (raw instanceof List<?>) {
            for (Object item : (List<?>) raw) {
                if (item instanceof Map<?, ?>) {
                    Map<?, ?> m = (Map<?, ?>) item;
                    String v = strVal(m.get("value"));
                    String l = m.get("label") != null ? strVal(m.get("label")) : v;
                    out.add(Java8.stringMap("value", v, "label", l));
                } else if (item != null) {
                    String s = String.valueOf(item);
                    int colon = s.indexOf(':');
                    if (colon > 0 && !s.contains("://")) {
                        out.add(Java8.stringMap("value", s.substring(0, colon).trim(), "label", s.substring(colon + 1).trim()));
                    } else {
                        out.add(Java8.stringMap("value", s, "label", s));
                    }
                }
            }
        } else if (raw instanceof Map<?, ?>) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) raw).entrySet()) {
                out.add(Java8.stringMap("value", String.valueOf(e.getKey()), "label", String.valueOf(e.getValue())));
            }
        }
        return out;
    }

    private static String classifyType(Class<?> cls, String typeName) {
        if (cls != null) {
            if (cls == boolean.class || cls == Boolean.class) return "bool";
            if (cls == int.class || cls == Integer.class || cls == long.class || cls == Long.class
                || cls == short.class || cls == Short.class || cls == byte.class || cls == Byte.class) return "int";
            if (cls == double.class || cls == Double.class || cls == float.class || cls == Float.class) return "float";
            if (Collection.class.isAssignableFrom(cls) || Map.class.isAssignableFrom(cls) || cls.isArray()) return "array";
        }
        String t = typeName == null ? "" : typeName.trim();
        if (t.equals("boolean") || t.equals("Boolean")) return "bool";
        if (t.equals("int") || t.equals("Integer") || t.equals("long") || t.equals("Long") || t.equals("short") || t.equals("byte")) return "int";
        if (t.equals("double") || t.equals("Double") || t.equals("float") || t.equals("Float") || t.equals("BigDecimal")) return "float";
        if (t.equals("Object") || t.equals("java.lang.Object")) return "mixed";
        if (t.startsWith("List") || t.startsWith("Map") || t.startsWith("Set") || t.endsWith("[]")) return "array";
        return "string";
    }

    private static String inferInputType(String name, String typeKind) {
        if ("bool".equals(typeKind)) return "checkbox";
        if ("int".equals(typeKind) || "float".equals(typeKind)) return "number";
        if ("array".equals(typeKind)) return "json";
        String low = snake(name);
        if (low.matches(".*(password|passwd|secret|token).*")) return "password";
        if (low.contains("email")) return "email";
        if (low.matches("(.*_)?date")) return "date";
        if (low.matches("(.*_)?(url|uri|link)|.*(website|endpoint|webhook).*")) return "url";
        if (low.matches(".*(body|content|description|notes|bio|message|reason|sql|json|payload|markdown|html|csv).*")) return "textarea";
        return "text";
    }

    /** {@code dueDate} as {@code due_date}, so that names are recognised in Java's spelling as in the other languages'. */
    private static String snake(String name) {
        return name == null ? "" : name.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
    }

    private static String defaultSubmitLabel(String type) {
        if (Admin.TABLE.equals(type) || Admin.LOG.equals(type)) return "Load";
        if (Admin.STATS.equals(type) || Admin.CHART.equals(type) || Admin.DETAIL.equals(type)) return "Fetch";
        if (Admin.FORM.equals(type)) return "Submit";
        if (Admin.ACTION.equals(type)) return "Run Action";
        if (Admin.IMPORT.equals(type)) return "Import CSV";
        return "Execute";
    }

    // -------------------------------------------------------------------------
    // Admin JSON API

    private LynResponse handleApi(String action, LynRequest req, Map<String, Object> activeUser, Object rawUser) {
        if ("schema".equals(action)) return apiSchema(req, activeUser, rawUser);
        if ("invoke".equals(action)) return apiInvoke(req, rawUser);
        if ("docs".equals(action)) return apiDocs(req);
        if (action.equals("rbac") || action.startsWith("rbac/")) {
            // Opening the console is one thing, deciding who may do what another
            if (!isFullAdmin(rawUser) && !LynAuth.can(RBAC_PERMISSION, rawUser)) {
                return rbacForbidden("Access Control needs an administrator or the '" + RBAC_PERMISSION + "' permission.");
            }
            if ("rbac".equals(action)) return apiRbacState(req);
            if ("rbac/permissions".equals(action)) return apiRbacPermissions(req, rawUser);
            if ("rbac/roles".equals(action)) return apiRbacRoles(req, rawUser);
            if ("rbac/groups".equals(action)) return apiRbacGroups(req, rawUser);
            if ("rbac/inspect".equals(action)) return apiRbacInspect(req);
        }
        return LynResponse.json(Java8.linkedMap("ok", false, "error", "Unknown admin API endpoint"), 404);
    }

    /** What an API call answers, its errors too: they get the console's headers like every other answer. */
    private LynResponse answer(LynRequest req, Supplier<LynResponse> call) {
        try {
            return call.get();
        } catch (AccountsUnreachable e) {
            return accountsUnreachable(req, true, e);
        } catch (HttpError e) { // a body that isn't a JSON object: 400
            return LynResponse.json(Java8.linkedMap("ok", false, "error", Mask.message(e)), e.status);
        } catch (IllegalArgumentException e) {
            return LynResponse.json(Java8.linkedMap("ok", false, "error", Mask.message(e)), 422);
        } catch (Throwable e) {
            return LynResponse.json(Java8.linkedMap("ok", false, "error", unexpected(e, req)), 500);
        }
    }

    /** The database, which would say whether the app has accounts, doesn't answer. */
    private static final class AccountsUnreachable extends RuntimeException {
        AccountsUnreachable(RuntimeException cause) { super(cause); }
    }

    private static <T> T fromDatabase(Supplier<T> question) {
        try {
            return question.get();
        } catch (RuntimeException e) {
            throw new AccountsUnreachable(e);
        }
    }

    /** "No accounts" would open the console to everybody at this computer, so nobody gets in until the database answers. */
    private LynResponse accountsUnreachable(LynRequest req, boolean isApi, AccountsUnreachable e) {
        logFailed(e.getCause(), req);
        String reason = "The database can't be reached, so Lyn can't check whether this console asks for a sign-in. The server's terminal or log has the details.";
        return isApi ? LynResponse.json(Java8.linkedMap("ok", false, "error", reason), 503)
            : LynResponse.html(renderForbiddenHtml(reason), 403, Collections.<String, String>emptyMap());
    }

    private static void logFailed(Throwable e, LynRequest req) {
        System.err.println("[lyn] " + LogText.line(req.method) + " " + LogText.line(req.path) + " failed\n" + LogText.stackTrace(dev.lyn.runtime.LynSourceMap.apply(e)));
    }

    /** What an unexpected error says to this visitor. The terminal has all of it. */
    private String unexpected(Throwable e, LynRequest req) {
        logFailed(e, req);
        return LocalVisitor.seesErrors(req, project.config()) ? Mask.message(e) : "Internal Server Error";
    }

    private LynResponse apiSchema(LynRequest req, Map<String, Object> activeUser, Object rawUser) {
        if (!"GET".equals(req.method)) {
            return LynResponse.json(Java8.linkedMap("ok", false, "error", "Method Not Allowed"), 405, Java8.mapOf("Allow", "GET"));
        }
        boolean filterByUser = ability != null || guard != null || rawUser != null;
        DiscoveryResult discovered = discover(filterByUser, rawUser);
        List<Map<String, Object>> items = discovered.items();
        List<Map<String, Object>> groups = discovered.groups();

        Map<String, Integer> byType = new LinkedHashMap<>();
        int endpointsCount = 0;
        int rpcsCount = 0;
        int adminRpcsCount = 0;
        for (Map<String, Object> it : items) {
            String t = strVal(it.get("type"));
            byType.put(t, byType.getOrDefault(t, 0) + 1);
            String k = strVal(it.get("kind"));
            if ("endpoint".equals(k)) endpointsCount++;
            else if ("rpc".equals(k)) rpcsCount++;
            else adminRpcsCount++;
        }

        // The console's page needs this answer to start: without a database it counts what the code names
        int permObjects, rolesCount = 0, userGroupsCount = 0;
        try {
            permObjects = Permissions.discoverInProject(project).size();
            rolesCount = Permissions.listRoles().size();
            userGroupsCount = Permissions.listUserGroups().size();
        } catch (RuntimeException unreachable) {
            permObjects = Permissions.declaredIn(project).size();
        }

        String sUrl = studioUrl != null ? studioUrl.get() : null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("title", title);
        out.put("prefix", prefix);
        out.put("rpcPath", rpcPath);
        out.put("studioUrl", sUrl);
        out.put("mode", hasExplicitAuth() ? "guarded" : "dev-loopback");
        out.put("loggedIn", activeUser != null);
        boolean loginAvailable;
        try { loginAvailable = hasAuthBackend(); } catch (AccountsUnreachable e) { loginAvailable = false; }
        out.put("loginAvailable", loginAvailable);
        out.put("user", activeUser);
        out.put("framework", PortInfo.framework(project.config()));
        out.put("features", PortInfo.ADMIN_FEATURES);
        out.put("text", PortInfo.adminText());
        out.put("rbacSummary", Java8.linkedMap(
            "permissions", permObjects,
            "roles", rolesCount,
            "groups", userGroupsCount
        ));
        out.put("counts", Java8.linkedMap(
            "total", items.size(),
            "groups", groups.size(),
            "endpoints", endpointsCount,
            "rpcs", rpcsCount,
            "adminRpcs", adminRpcsCount,
            "byType", byType
        ));
        out.put("groups", groups);
        out.put("items", items);
        return LynResponse.json(out);
    }

    /** The Docs tab: guide sections for Lyn Kotlin, in the shared page's markup. */
    private static LynResponse apiDocs(LynRequest req) {
        if (!"GET".equals(req.method)) {
            return LynResponse.json(Java8.linkedMap("ok", false, "error", "Method Not Allowed"), 405, Java8.mapOf("Allow", "GET"));
        }
        return LynResponse.json(Java8.linkedMap("ok", true, "sections", PortInfo.adminDocs()));
    }

    /** What a middleware answered in place of the function, in the invoke envelope. */
    private static LynResponse middlewareAnswer(LynResponse res, Object body, double ms) {
        String error = null;
        if (body instanceof Map<?, ?>) error = orNull(((Map<?, ?>) body).get("error"));
        else if (body instanceof String && ((String) body).length() <= 300 && !((String) body).contains("<")) error = orNull(body);
        return LynResponse.json(Java8.linkedMap(
            "ok", false,
            "status", res.status,
            "error", error != null ? error : "Refused by middleware (HTTP " + res.status + ")",
            "durationMs", ms
        ), res.status);
    }

    /** Every field's problems as a list: validate() keeps the first one as text. */
    private static Map<String, Object> errorLists(Map<String, Object> errors) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : errors.entrySet()) {
            out.put(e.getKey(), e.getValue() instanceof Collection<?> ? e.getValue() : Collections.singletonList(e.getValue()));
        }
        return out;
    }

    /** Runs the target inside its {@code @Middleware}, after the target's own guards as on its public route. */
    private Object throughMiddleware(HandlerTarget target, LynRequest req, Object user, Supplier<Object> call) {
        List<String> names = target.middleware();
        if (names.isEmpty()) return call.get();
        if (middleware == null) {
            // Fail closed: a function that names a middleware must not run without it
            throw new IllegalStateException("@Middleware on " + target.meta.get("fn") + "() needs a console opened with app.admin()");
        }
        ServerRegistry registry = project.serverRegistry();
        if (target.endpoint != null) {
            registry.checkAuth(target.endpoint.auth(), user);
            registry.checkPermissions(target.endpoint.permissions(), user);
        } else if (target.rpc != null) {
            registry.checkAuth(target.rpc.auth(), user);
            registry.checkPermissions(target.rpc.permissions(), user);
        } else {
            registry.checkAuth(target.adminFn.auth(), user);
            registry.checkPermissions(target.adminFn.permissions(), user);
        }
        final Object[] box = new Object[1];
        final LynResponse done = LynResponse.text("", 200);
        LynResponse res = middleware.run(names, req, r -> { box[0] = call.get(); return done; });
        return res == done ? box[0] : new MiddlewareAnswer(res);
    }

    private static final class MiddlewareAnswer {
        final LynResponse response;
        MiddlewareAnswer(LynResponse response) { this.response = response; }
    }

    @SuppressWarnings("unchecked")
    private LynResponse apiInvoke(LynRequest req, Object rawUser) {
        if (!"POST".equals(req.method)) {
            return LynResponse.json(Java8.linkedMap("ok", false, "error", "Method Not Allowed"), 405, Java8.mapOf("Allow", "POST"));
        }
        Map<String, Object> payload = req.jsonMap();
        String id = textOf(payload, "id").trim();
        if (id.isEmpty()) {
            return LynResponse.json(Java8.linkedMap("ok", false, "error", "Specify an admin item id"), 400);
        }
        if (payload.get("args") != null && !(payload.get("args") instanceof Map<?, ?>)) {
            return LynResponse.json(Java8.linkedMap("ok", false, "error", "\"args\" must be an object: {\"name\": value}"), 422);
        }
        Map<String, Object> args = payload.get("args") instanceof Map<?, ?>
            ? (Map<String, Object>) payload.get("args") : Collections.<String, Object>emptyMap();

        DiscoveryResult discovered = discover(false, rawUser);
        HandlerTarget target = discovered.handlers().get(id);
        if (target == null) {
            return LynResponse.json(Java8.linkedMap("ok", false, "error", "Unknown admin action '" + id + "'"), 404);
        }

        if (!canUserAccessItem(target.meta, rawUser)) {
            return LynResponse.json(Java8.linkedMap("ok", false, "error", "Forbidden"), 403);
        }

        long t0 = System.nanoTime();
        ComponentContext ctx = new ComponentContext(new ContextStore(), project.liveHub(), rawUser);
        try {
            Object result = ComponentContext.withContext(ctx, () -> throughMiddleware(target, req, rawUser, () -> {
                if (target.registered != null) {
                    try {
                        return target.registered.handler().invoke(new LinkedHashMap<>(args), req);
                    } catch (RuntimeException re) {
                        throw re;
                    } catch (Exception ex) {
                        throw new RuntimeException(ex.getMessage(), ex);
                    }
                }
                if (target.adminFn != null) {
                    AdminFnEntry af = target.adminFn;
                    return project.serverRegistry().invokeNamed(
                        af.name(), af.instance(), af.method(), af.params(),
                        af.auth(), af.permissions(), af.rateLimit(),
                        args, rawUser, req.clientIp(), req
                    );
                }
                if (target.rpc != null) {
                    ServerRegistry.Entry e = target.rpc;
                    return project.serverRegistry().invokeNamed(
                        e.name(), e.target(), e.method(), e.params(),
                        e.auth(), e.permissions(), e.rateLimit(),
                        args, rawUser, req.clientIp(), req
                    );
                }
                if (target.endpoint != null) {
                    EndpointRoute ep = target.endpoint;
                    return project.serverRegistry().invokeNamed(
                        ep.name(), ep.instance(), ep.method(), ep.fnParams(),
                        ep.auth(), ep.permissions(), ep.rateLimit(),
                        args, rawUser, req.clientIp(), req
                    );
                }
                throw new HttpError("No handler bound for " + id, 500);
            }));

            double ms = Math.round(((System.nanoTime() - t0) / 1_000_000.0) * 100.0) / 100.0;
            if (result instanceof LynResponse || result instanceof MiddlewareAnswer) {
                LynResponse lr = result instanceof LynResponse ? (LynResponse) result : ((MiddlewareAnswer) result).response;
                Object bodyVal = lr.body();
                try {
                    String s = lr.body().trim();
                    if (!s.isEmpty() && (s.startsWith("{") || s.startsWith("["))) {
                        bodyVal = LynJson.parse(s);
                    }
                } catch (Exception ignored) {}
                if (result instanceof MiddlewareAnswer && lr.status >= 400) return middlewareAnswer(lr, bodyVal, ms);
                return LynResponse.json(Java8.linkedMap(
                    "ok", lr.status < 400,
                    "status", lr.status,
                    "result", bodyVal,
                    "durationMs", ms
                ), lr.status >= 400 ? lr.status : 200);
            }
            return LynResponse.json(Java8.linkedMap(
                "ok", true,
                "status", 200,
                "result", result,
                "durationMs", ms
            ));
        } catch (ValidationError ve) {
            double ms = Math.round(((System.nanoTime() - t0) / 1_000_000.0) * 100.0) / 100.0;
            return LynResponse.json(Java8.linkedMap(
                "ok", false,
                "status", 422,
                "error", Mask.message(ve),
                "errors", errorLists(ve.errors),
                "durationMs", ms
            ), 422);
        } catch (HttpError he) {
            double ms = Math.round(((System.nanoTime() - t0) / 1_000_000.0) * 100.0) / 100.0;
            return LynResponse.json(Java8.linkedMap(
                "ok", false,
                "status", he.status,
                "error", Mask.message(he),
                "durationMs", ms
            ), he.status);
        } catch (Throwable err) {
            double ms = Math.round(((System.nanoTime() - t0) / 1_000_000.0) * 100.0) / 100.0;
            return LynResponse.json(Java8.linkedMap(
                "ok", false,
                "status", 500,
                "error", unexpected(err, req),
                "durationMs", ms
            ), 500);
        }
    }

    private LynResponse apiRbacState(LynRequest req) {
        if (!"GET".equals(req.method)) {
            return LynResponse.json(Java8.linkedMap("ok", false, "error", "Method Not Allowed"), 405, Java8.mapOf("Allow", "GET"));
        }
        boolean hasDb = LynDb.hasConnection();
        List<Map<String, Object>> permissions = Permissions.discoverInProject(project);
        List<Map<String, Object>> roles = Permissions.listRoles();
        List<Map<String, Object>> groups = Permissions.listUserGroups();
        List<Map<String, Object>> users = rbacUsers();

        return LynResponse.json(Java8.linkedMap(
            "ok", true,
            "dbAvailable", hasDb,
            "storageMode", hasDb ? "database" : "memory",
            "permissions", permissions,
            "roles", roles,
            "groups", groups,
            "users", users
        ));
    }

    private static LynResponse rbacForbidden(String msg) {
        return LynResponse.json(Java8.linkedMap("ok", false, "error", msg), 403);
    }

    /**
     * Whether this visitor may change any role, group and permission. Without a user (a guard, or the local developer)
     * whoever got in is trusted. With one: holders of "*", the account of LYN_ADMIN_PASSWORD, and users whose role is
     * an admin role (admin, superadmin, owner...) that nobody has defined a narrower RBAC role for.
     */
    private boolean isFullAdmin(Object user) {
        if (user == null) return guard != null || allowLoopbackDev;
        if (Permissions.covers(user, "*")) return true;
        Map<String, Object> u = normalizeUser(user);
        if (u == null) return false;
        if ("env-admin".equals(u.get("id")) && authenticate == null && hasEnvCredentials()) return true;
        String role = strVal(u.get("role")).trim().toLowerCase(Locale.ROOT);
        return ADMIN_ROLES.contains(role) && roleBySlug(role) == null;
    }

    private static Map<String, Object> roleBySlug(String slug) {
        for (Map<String, Object> r : Permissions.listRoles()) if (slug.equalsIgnoreCase(strVal(r.get("slug")))) return r;
        return null;
    }

    /**
     * A user with admin.rbac who isn't a full admin can't hand out, change or take away anything above what they hold
     * themselves. Returns the refusal, or null when {@code keys} and {@code roles} are all within reach.
     */
    private LynResponse beyondReach(Object user, Collection<String> keys, Collection<Integer> roleIds, String... slugs) {
        if (isFullAdmin(user)) return null;
        for (String k : keys) {
            if (!Permissions.covers(user, k)) return rbacForbidden("You can't change who holds '" + k + "': you don't hold it yourself.");
        }
        for (String slug : slugs) {
            // Defining a role named "admin" would redefine what every user with role=admin may do
            if (slug != null && ADMIN_ROLES.contains(Permissions.roleSlug(slug))) return rbacForbidden("Only a full admin can define the role '" + Permissions.roleSlug(slug) + "'.");
        }
        for (Integer id : roleIds) {
            Map<String, Object> role = Permissions.getRole(id);
            if (role == null) continue;
            LynResponse no = beyondReach(user, toStringList(role.get("permissions")), Collections.<Integer>emptyList(), strVal(role.get("slug")));
            if (no != null) return no;
        }
        return null;
    }

    /** Whether somebody may make a change, and the change, in one transaction: what they hold may be taken from them meanwhile. */
    private static LynResponse checked(Supplier<LynResponse> change) {
        // Where the tables aren't made yet nothing can be taken from anybody, and a refusal doesn't make them
        return LynDb.hasConnection() && !Permissions.hasTables() ? change.get() : Permissions.change(change);
    }

    private LynResponse apiRbacPermissions(LynRequest req, Object rawUser) {
        if ("POST".equals(req.method)) {
            Map<String, Object> body = req.jsonMap();
            LynResponse no = beyondReach(rawUser, Collections.singletonList(textOf(body, "key")), Collections.<Integer>emptyList());
            if (no != null) return no;
            Map<String, Object> saved = Permissions.saveCustomPermission(
                textOf(body, "key"),
                textOf(body, "label"),
                textOf(body, "category"),
                textOf(body, "description")
            );
            return LynResponse.json(Java8.linkedMap("ok", true, "permission", saved));
        }
        if ("DELETE".equals(req.method)) {
            Map<String, Object> body = req.jsonMap();
            String key = !body.isEmpty() ? textOf(body, "key") : strVal(req.query("key"));
            if (key.trim().isEmpty()) return LynResponse.json(Java8.linkedMap("ok", false, "error", "Permission key is required"), 400);
            LynResponse no = beyondReach(rawUser, Collections.singletonList(key), Collections.<Integer>emptyList()); // it leaves every role
            if (no != null) return no;
            boolean deleted = Permissions.deleteCustomPermission(key);
            return LynResponse.json(Java8.linkedMap("ok", true, "deleted", deleted));
        }
        return LynResponse.json(Java8.linkedMap("ok", false, "error", "Method Not Allowed"), 405, Java8.mapOf("Allow", "POST, DELETE"));
    }

    private LynResponse apiRbacRoles(LynRequest req, Object rawUser) {
        if ("POST".equals(req.method)) {
            Map<String, Object> body = req.jsonMap();
            int id = rowId(body.get("id"), "id");
            String name = textOf(body, "name");
            String slug = body.get("slug") == null ? null : textOf(body, "slug");
            String desc = textOf(body, "description");
            List<String> perms = texts(body, "permissions");
            return checked(() -> {
                LynResponse no = beyondReach(rawUser, perms, id > 0 ? Collections.singletonList(id) : Collections.<Integer>emptyList(),
                    slug != null && !slug.trim().isEmpty() ? slug : (id > 0 ? null : name));
                if (no != null) return no;

                Map<String, Object> role = id > 0
                    ? Permissions.updateRole(id, name, desc, perms, slug)
                    : Permissions.createRole(name, slug, desc, perms);
                return LynResponse.json(Java8.linkedMap("ok", true, "role", role));
            });
        }
        if ("DELETE".equals(req.method)) {
            Map<String, Object> body = req.jsonMap();
            int id = rowId(!body.isEmpty() ? body.get("id") : req.query("id"), "id");
            if (id <= 0) {
                return LynResponse.json(Java8.linkedMap("ok", false, "error", "Role id is required"), 400);
            }
            return checked(() -> {
                LynResponse no = beyondReach(rawUser, Collections.<String>emptyList(), Collections.singletonList(id));
                return no != null ? no : LynResponse.json(Java8.linkedMap("ok", true, "deleted", Permissions.deleteRole(id)));
            });
        }
        return LynResponse.json(Java8.linkedMap("ok", false, "error", "Method Not Allowed"), 405, Java8.mapOf("Allow", "POST, DELETE"));
    }

    private LynResponse apiRbacGroups(LynRequest req, Object rawUser) {
        if ("POST".equals(req.method)) {
            Map<String, Object> body = req.jsonMap();
            int id = rowId(body.get("id"), "id");
            String name = textOf(body, "name");
            String slug = body.get("slug") == null ? null : textOf(body, "slug");
            String desc = textOf(body, "description");
            List<Integer> roleIds = rowIds(listOf(body, "roleIds"), "roleIds");
            List<String> memberIds = texts(body, "memberIds");
            return checked(() -> {
                Set<Integer> touched = new LinkedHashSet<>(roleIds != null ? roleIds : Collections.<Integer>emptyList());
                if (id > 0) touched.addAll(groupRoleIds(id));
                LynResponse no = beyondReach(rawUser, Collections.<String>emptyList(), touched);
                if (no != null) return no;

                Map<String, Object> group = id > 0
                    ? Permissions.updateUserGroup(id, name, desc, roleIds, memberIds, slug)
                    : Permissions.createUserGroup(name, slug, desc, roleIds, memberIds);
                return LynResponse.json(Java8.linkedMap("ok", true, "group", group));
            });
        }
        if ("DELETE".equals(req.method)) {
            Map<String, Object> body = req.jsonMap();
            int id = rowId(!body.isEmpty() ? body.get("id") : req.query("id"), "id");
            if (id <= 0) {
                return LynResponse.json(Java8.linkedMap("ok", false, "error", "User group id is required"), 400);
            }
            return checked(() -> {
                LynResponse no = beyondReach(rawUser, Collections.<String>emptyList(), groupRoleIds(id));
                return no != null ? no : LynResponse.json(Java8.linkedMap("ok", true, "deleted", Permissions.deleteUserGroup(id)));
            });
        }
        return LynResponse.json(Java8.linkedMap("ok", false, "error", "Method Not Allowed"), 405, Java8.mapOf("Allow", "POST, DELETE"));
    }

    private static List<Integer> groupRoleIds(int groupId) {
        Map<String, Object> g = Permissions.getUserGroup(groupId);
        List<Integer> ids = g != null ? toIntList(g.get("roleIds")) : null;
        return ids != null ? ids : Collections.<Integer>emptyList();
    }

    @SuppressWarnings("unchecked")
    private LynResponse apiRbacInspect(LynRequest req) {
        if (!"GET".equals(req.method)) {
            return LynResponse.json(Java8.linkedMap("ok", false, "error", "Method Not Allowed"), 405, Java8.mapOf("Allow", "GET"));
        }
        String userId = strVal(req.query("userId")).trim();
        if (userId.isEmpty()) {
            return LynResponse.json(Java8.linkedMap("ok", false, "error", "Specify userId"), 400);
        }
        // Every digit counts: an id too long for a number stays text
        Object uid = userId.matches("\\d{1,9}") ? (Object) Integer.valueOf(userId) : userId.matches("\\d{10,18}") ? (Object) Long.valueOf(userId) : userId;
        if (Permissions.findAccount(uid) == null) {
            return LynResponse.json(Java8.linkedMap("ok", false, "error", "No account has the id " + userId), 404);
        }
        Map<String, Object> info = new LinkedHashMap<>(Permissions.inspectUser(uid));
        String checkKey = strVal(req.query("check")).trim();
        if (!checkKey.isEmpty()) {
            info.put("check", Java8.linkedMap(
                "key", checkKey,
                "allowed", Permissions.allowed(checkKey, info.get("user"))
            ));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        Map<String, Object> user = (Map<String, Object>) info.get("user");
        out.put("user", Java8.linkedMap("id", accountId(user), "name", user.get("name"), "email", user.get("email"), "role", user.get("role")));
        out.put("roles", info.get("roles"));
        out.put("groups", info.get("groups"));
        out.put("effectivePermissions", info.get("permissions"));
        out.put("permissions", info.get("permissions")); // the shared page reads this name
        if (info.containsKey("check")) out.put("check", info.get("check"));
        return LynResponse.json(out);
    }

    private List<Map<String, Object>> rbacUsers() {
        List<Map<String, Object>> accs = LynAuth.impersonatableAccounts(200);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : accs) {
            Object id = accountId(row);
            String idStr = id == null ? "" : String.valueOf(id);
            String email = strVal(row.get("email"));
            String name = strVal(row.get("name"));
            if (name.isEmpty()) name = !email.isEmpty() ? email : ("#" + idStr);
            out.add(Java8.linkedMap(
                "id", idStr,
                "name", name,
                "email", email,
                "role", strVal(row.get("role"))
            ));
        }
        return out;
    }

    // -------------------------------------------------------------------------
    // Authentication: Login, Dev Quick Admin Login, Logout, Access Control

    private boolean canUserAccessItem(Map<String, Object> item, Object activeUser) {
        String itemAbility = item.get("ability") instanceof String ? ((String) item.get("ability")).trim() : "";
        if (itemAbility.isEmpty()) return true;
        if (ability != null || guard != null || activeUser != null) {
            try {
                return LynAuth.can(itemAbility, activeUser);
            } catch (RuntimeException e) { // what they may do can't be read now
                System.err.println("[lyn] admin: the permission " + LogText.line(itemAbility) + " can't be checked: " + LogText.line(String.valueOf(e.getMessage())));
                return false;
            }
        }
        return allowLoopbackDev;
    }

    private LynResponse accessError(LynRequest req, boolean isApi, Map<String, Object> adminSession, Object activeUser) {
        if (guard != null) {
            // LynAuth.can(...) in a guard is about this visitor
            boolean allowed = activeUser != null && LynAuth.user() == null ? LynAuth.withUser(activeUser, () -> guard.test(req)) : guard.test(req);
            if (!allowed) {
                return isApi
                    ? LynResponse.json(Java8.linkedMap("ok", false, "error", "Forbidden"), 403)
                    : LynResponse.html(renderForbiddenHtml("Your request was rejected by the configured admin guard."), 403, Collections.<String, String>emptyMap());
            }
            return null;
        }

        Permissions.clearCache();
        boolean expectsJson = isApi || expectsJson(req);

        if (ability != null) {
            if (activeUser == null) {
                if (!expectsJson) {
                    if (builtInLogin) {
                        return LynResponse.html(renderLoginHtml(req), 200, Collections.<String, String>emptyMap());
                    }
                    return LynResponse.redirect(LynAuth.loginRedirect(), 302);
                }
                return LynResponse.json(Java8.linkedMap("ok", false, "error", "Unauthenticated"), 401);
            }
            if (!LynAuth.can(ability, activeUser)) {
                return expectsJson
                    ? LynResponse.json(Java8.linkedMap("ok", false, "error", "Forbidden"), 403)
                    : LynResponse.html(renderForbiddenHtml("Signed-in account lacks the required '" + ability + "' permission."), 403, Collections.<String, String>emptyMap());
            }
            return null;
        }

        if (shouldRequireLogin()) {
            if (adminSession == null) {
                if (!expectsJson) {
                    if (builtInLogin) {
                        return LynResponse.html(renderLoginHtml(req), 200, Collections.<String, String>emptyMap());
                    }
                    return LynResponse.redirect(LynAuth.loginRedirect(), 302);
                }
                return LynResponse.json(Java8.linkedMap("ok", false, "error", "Unauthenticated"), 401);
            }
            if (!isConsoleAccount(adminSession)) {
                return expectsJson
                    ? LynResponse.json(Java8.linkedMap("ok", false, "error", NOT_AN_ADMIN), 403)
                    : LynResponse.html(renderForbiddenHtml(NOT_AN_ADMIN), 403, Collections.<String, String>emptyMap());
            }
            return null;
        }

        if (allowLoopbackDev) return LocalVisitor.isLocal(req) ? null : onlyLocal(req);

        return LynResponse.json(Java8.linkedMap("ok", false, "error", "Forbidden"), 403);
    }

    private static LynResponse onlyLocal(LynRequest req) {
        return LynResponse.json(Java8.linkedMap(
            "ok", false,
            "error", "Lyn Admin is restricted to localhost in dev mode unless an ability, authenticator, or guard is configured" + LocalVisitor.reason(req)
        ), 403);
    }

    private static final String NOT_AN_ADMIN =
        "This account is not an administrator (its role is none of admin, superadmin, owner and it doesn't hold 'admin.access').";

    /**
     * With accounts from a users table and neither an ability nor an authenticator to judge them, a right password isn't
     * enough: the role must be an admin one, or RBAC must grant "admin.access". A table without a role column can't
     * tell its accounts apart, and lets all of them in as before.
     */
    private boolean isConsoleAccount(Map<String, Object> user) {
        if (ability != null || authenticate != null || hasEnvCredentials() || user == null) return true;
        if (ADMIN_ROLES.contains(strVal(user.get("role")).trim().toLowerCase(Locale.ROOT))) return true;
        return fromDatabase(() -> Permissions.allowed("admin.access", user)) || !accountsHaveRoles();
    }

    private boolean accountsHaveRoles() {
        if (hasDbUsersTable()) {
            for (String c : fromDatabase(() -> LynDb.columns(LynAuth.tableName()))) if (c.equalsIgnoreCase("role")) return true;
            return false;
        }
        for (Map<String, Object> u : LynAuth.registeredUsersRaw()) if (u.containsKey("role")) return true;
        return false;
    }

    private boolean hasExplicitAuth() {
        return guard != null || ability != null || authenticate != null || hasEnvCredentials();
    }

    private boolean shouldRequireLogin() {
        if (requireLogin != null) return requireLogin.booleanValue();
        if (ability != null || authenticate != null || hasEnvCredentials()) return true;
        return hasDbUsersTable() || !LynAuth.registeredUsersRaw().isEmpty();
    }

    private boolean hasAuthBackend() {
        return authenticate != null || hasEnvCredentials() || hasDbUsersTable() || !LynAuth.registeredUsersRaw().isEmpty();
    }

    private boolean hasDbUsersTable() {
        return LynDb.hasConnection() && fromDatabase(() -> LynDb.hasTable(LynAuth.tableName()));
    }

    private LynResponse apiLogin(LynRequest req) {
        if (!"POST".equals(req.method)) {
            return LynResponse.json(Java8.linkedMap("ok", false, "error", "Method Not Allowed"), 405, Java8.mapOf("Allow", "POST"));
        }

        String address = LynApp.rateLimitAddress(req.clientIp());
        String bucket = "lyn_admin_login:" + address;
        long retrySec = checkLoginRateLimit(bucket);
        if (retrySec == 0 && ServerRegistry.sharedCount(bucket, LOGIN_RATE_WINDOW_MS, System.currentTimeMillis()) > LOGIN_RATE_MAX) {
            retrySec = LOGIN_RATE_WINDOW_MS / 1000L;
        }
        if (retrySec > 0) {
            return LynResponse.json(
                Java8.linkedMap("ok", false, "error", "Too many login attempts. Try again in " + retrySec + "s."),
                429,
                Java8.mapOf("Retry-After", String.valueOf(retrySec))
            );
        }

        Map<String, Object> payload = req.jsonMap();
        String identity = textOf(payload, "email").trim();
        if (identity.isEmpty()) identity = textOf(payload, "username").trim();
        String password = textOf(payload, "password");
        if (identity.isEmpty() || password.isEmpty()) {
            return LynResponse.json(Java8.linkedMap("ok", false, "error", "Email/username and password are required."), 422);
        }

        // Guesses at one account are limited whatever address they come from, except from an address its owner has
        // signed in from: an attack must not lock them out
        String account = LynAuth.hmacHex("lyn-admin-login:" + identity.toLowerCase(Locale.ROOT), LynAuth.secret());
        long accountRetry = isKnownAddress(account + "|" + address) ? 0L : accountLimitedFor(account);
        if (accountRetry > 0) {
            return LynResponse.json(
                Java8.linkedMap("ok", false, "error", "Too many failed sign-ins for this account. Try again in " + accountRetry + "s."),
                429,
                Java8.mapOf("Retry-After", String.valueOf(accountRetry))
            );
        }

        Map<String, Object> user = null;
        Map<String, Object> session = new LinkedHashMap<>();

        if (authenticate != null) {
            session.put("_src", "custom");
            Object res = authenticate.authenticate(identity, password, req);
            if (Boolean.TRUE.equals(res)) {
                user = Java8.linkedMap("id", identity, "name", identity, "email", identity, "role", "admin");
            } else if (res instanceof Map<?, ?>) {
                user = normalizeUser(res);
            }
        } else if (hasEnvCredentials()) {
            session.put("_src", "env");
            session.put("_pv", envFingerprint());
            String envUser = envStr("LYN_ADMIN_EMAIL");
            if (envUser == null) envUser = envStr("LYN_ADMIN_USER");
            if (envUser == null) envUser = "admin";
            String envHash = envStr("LYN_ADMIN_PASSWORD_HASH");
            String envPass = envStr("LYN_ADMIN_PASSWORD");
            boolean userOk = LynAuth.secureCompare(envUser.toLowerCase(Locale.ROOT), identity.toLowerCase(Locale.ROOT));
            boolean passOk = false;
            if (envHash != null) {
                passOk = LynAuth.verifyPassword(password, envHash);
            } else if (envPass != null) {
                passOk = LynAuth.secureCompare(envPass, password);
            }
            if (userOk && passOk) {
                user = Java8.linkedMap("id", "env-admin", "name", envUser, "email", envUser, "role", "admin");
            }
        } else if (hasDbUsersTable()) {
            String table = LynAuth.tableName();
            String pwCol = LynAuth.passwordColumn();
            Set<String> cols = new HashSet<>();
            for (String c : LynDb.columns(table)) cols.add(c.toLowerCase(Locale.ROOT));
            Map<String, Object> row = null;
            if (cols.contains("email")) {
                row = LynDb.table(table).where("email", identity.toLowerCase(Locale.ROOT)).first();
                if (row == null && !identity.equals(identity.toLowerCase(Locale.ROOT))) {
                    row = LynDb.table(table).where("email", identity).first();
                }
            }
            if (row == null && cols.contains("username")) {
                row = LynDb.table(table).where("username", identity).first();
            }
            if (row == null || !(row.get(pwCol) instanceof String)) {
                LynAuth.verifyPassword(password, getDummyHash());
            } else if (LynAuth.verifyPassword(password, (String) row.get(pwCol))) {
                user = normalizeUser(row);
                accountSession(session, row, rehashIfNeeded(table, row, pwCol, password));
            }
        } else if (!LynAuth.registeredUsersRaw().isEmpty()) {
            String pwCol = LynAuth.passwordColumn();
            Map<String, Object> row = null;
            for (Map<String, Object> u : LynAuth.registeredUsersRaw()) {
                String em = strVal(u.get("email"));
                String un = strVal(u.get("username"));
                if ((!em.isEmpty() && em.equalsIgnoreCase(identity)) || (!un.isEmpty() && un.equalsIgnoreCase(identity))) {
                    row = u;
                    break;
                }
            }
            if (row == null || !(row.get(pwCol) instanceof String)) {
                LynAuth.verifyPassword(password, getDummyHash());
            } else if (LynAuth.verifyPassword(password, (String) row.get(pwCol))) {
                user = normalizeUser(row);
                accountSession(session, row, (String) row.get(pwCol));
            }
        } else {
            return LynResponse.json(Java8.linkedMap(
                "ok", false,
                "error", "No authentication backend configured. Connect a DB with a users table, set LYN_ADMIN_PASSWORD, or pass authenticate() to app.admin()."
            ), 400);
        }

        if (user == null) {
            countLoginFailure(account);
            if (ServerRegistry.sharedCount("lyn_admin_account:" + account, ACCOUNT_WINDOW_MS, System.currentTimeMillis()) >= ACCOUNT_FAILURES_MAX) {
                // Other nodes have seen the rest of the guesses
                for (int i = 0; i < ACCOUNT_FAILURES_MAX; i++) countLoginFailure(account);
            }
            return LynResponse.json(Java8.linkedMap("ok", false, "error", "Invalid email/username or password."), 401);
        }

        Permissions.clearCache();
        if (ability != null && !LynAuth.can(ability, user)) {
            return LynResponse.json(Java8.linkedMap(
                "ok", false,
                "error", "Account does not have the required '" + ability + "' permission."
            ), 403);
        }
        if (!isConsoleAccount(user)) {
            return LynResponse.json(Java8.linkedMap("ok", false, "error", NOT_AN_ADMIN), 403);
        }

        // The address keeps its count: clearing it let anyone with an account of their own guess at others without limit
        if (KNOWN_ADDRESSES.size() >= 10_000) {
            long oldest = System.currentTimeMillis() - KNOWN_ADDRESS_MS;
            KNOWN_ADDRESSES.values().removeIf(since -> since < oldest);
            if (KNOWN_ADDRESSES.size() >= 10_000) KNOWN_ADDRESSES.clear();
        }
        KNOWN_ADDRESSES.put(account + "|" + address, System.currentTimeMillis());
        String cookie = buildSessionCookie(user, session, req);
        return LynResponse.json(Java8.linkedMap("ok", true, "user", user), 200, Java8.mapOf("Set-Cookie", cookie));
    }

    private LynResponse apiDevLogin(LynRequest req) {
        if (!"POST".equals(req.method)) {
            return LynResponse.json(Java8.linkedMap("ok", false, "error", "Method Not Allowed"), 405, Java8.mapOf("Allow", "POST"));
        }
        if (!isLocalDevQuickLoginAllowed(req)) {
            return LynResponse.json(Java8.linkedMap(
                "ok", false,
                "error", "Quick admin picker is only available on localhost in development, when no password, ability, authenticator or guard is configured"
            ), 403);
        }
        Map<String, Object> payload = req.jsonMap();
        String targetId = textOf(payload, "id").trim();
        if (targetId.isEmpty()) {
            return LynResponse.json(Java8.linkedMap("ok", false, "error", "Specify an admin account id"), 422);
        }

        Map<String, Object> picked = devAdminAccount(targetId, req);
        if (picked == null) {
            return LynResponse.json(Java8.linkedMap(
                "ok", false,
                "error", "Admin account not found or does not have an admin role"
            ), 403);
        }

        Map<String, Object> user = normalizeUser(picked);
        Permissions.clearCache();
        String cookie = buildSessionCookie(user, Java8.linkedMap("_src", "dev", "_uid", accountId(picked)), req);
        return LynResponse.json(Java8.linkedMap("ok", true, "user", user), 200, Java8.mapOf("Set-Cookie", cookie));
    }

    /** Upgrades a stored hash made with older parameters (fewer PBKDF2 iterations) after a successful sign-in. */
    private static String rehashIfNeeded(String table, Map<String, Object> row, String pwCol, String password) {
        String stored = (String) row.get(pwCol);
        try {
            Object id = row.get(LynAuth.idColumn());
            if (id == null || !LynAuth.needsRehash(stored)) return stored;
            String upgraded = LynAuth.hashPassword(password);
            LynDb.table(table).where(LynAuth.idColumn(), id).update(Java8.linkedMap(pwCol, upgraded));
            return upgraded;
        } catch (RuntimeException e) {
            System.err.println("[lyn] admin: could not upgrade the password hash: " + LogText.line(e.getMessage()));
            return stored;
        }
    }

    private static void accountSession(Map<String, Object> session, Map<String, Object> row, String storedPassword) {
        session.put("_src", "account");
        session.put("_uid", accountId(row));
        session.put("_pv", fingerprint(storedPassword));
    }

    /** Ends the console's session of this browser: its token stops working even if a copy of the cookie survives. */
    public static void endSession(LynRequest req) {
        Matcher m = COOKIE_RE.matcher(strVal(req.header("cookie")));
        if (m.find()) LynAuth.revokeToken(m.group(1).trim());
        req.adminSession = Collections.emptyMap();
    }

    private LynResponse apiLogout(LynRequest req) {
        if (!"POST".equals(req.method)) {
            return LynResponse.json(Java8.linkedMap("ok", false, "error", "Method Not Allowed"), 405, Java8.mapOf("Allow", "POST"));
        }
        endSession(req);
        LynAuth.logout();
        Permissions.clearCache();
        String clearCookie = LynAuth.clearSessionCookie(SESSION_COOKIE, isHttpsRequest(req));
        return LynResponse.json(Java8.linkedMap("ok", true), 200, Java8.mapOf("Set-Cookie", clearCookie));
    }

    /**
     * Signing in without a password: only for the developer at this computer, and only while nothing else says who may
     * come in (an admin password, a guard, an ability, an authenticator).
     */
    private boolean isLocalDevQuickLoginAllowed(LynRequest req) { return isDeveloper(req) && asksForThisComputer(req); }

    private boolean isDeveloper(LynRequest req) {
        return allowLoopbackDev && project.config().dev && !LynConfig.isProductionEnv() && !hasExplicitAuth() && LocalVisitor.isLocal(req);
    }

    /**
     * DNS rebinding makes another site's page talk to 127.0.0.1 under its own name. A name in LYN_ADMIN_HOSTS doesn't
     * count: a tunnel's name is one.
     */
    private static boolean asksForThisComputer(LynRequest req) { return LocalVisitor.isLocalHost(req.header("host")); }

    /** The account of the quick sign-in list with this id, or null. */
    private Map<String, Object> devAdminAccount(Object id, LynRequest req) {
        for (Map<String, Object> acc : devAdminAccounts(req)) {
            Object aid = accountId(acc);
            if (aid != null && String.valueOf(aid).equals(String.valueOf(id))) return acc;
        }
        return null;
    }

    private List<Map<String, Object>> devAdminAccounts(LynRequest req) {
        return isLocalDevQuickLoginAllowed(req) ? adminAccounts() : Collections.<Map<String, Object>>emptyList();
    }

    private static List<Map<String, Object>> adminAccounts() {
        try {
            return LynAuth.accountsWithRole(ADMIN_ROLES, 50);
        } catch (Throwable e) {
            return Collections.emptyList();
        }
    }

    private String buildSessionCookie(Map<String, Object> user, Map<String, Object> session, LynRequest req) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (user != null) {
            payload.put("id", user.get("id"));
            payload.put("name", user.get("name"));
            payload.put("email", user.get("email"));
            payload.put("role", user.get("role"));
        }
        payload.putAll(session);
        payload.put("_admin", true);
        String token = LynAuth.signToken(TOKEN_PURPOSE, payload, SESSION_TTL_SECONDS);
        return LynAuth.sessionCookie(SESSION_COOKIE, token, SESSION_TTL_SECONDS, isHttpsRequest(req));
    }

    /** Secure cookies over HTTPS and always in production (a proxy that doesn't say https can't drop the flag). */
    private static boolean isHttpsRequest(LynRequest req) {
        if (req.secure || LynConfig.isProductionEnv()) return true;
        String proto = req.header("x-forwarded-proto");
        return proto != null && proto.trim().equalsIgnoreCase("https");
    }

    private static long checkLoginRateLimit(String bucket) {
        long now = System.currentTimeMillis();
        if (LOGIN_ATTEMPTS.size() > 10_000) {
            // Bounded memory: drop buckets whose attempts have all left the window
            LOGIN_ATTEMPTS.entrySet().removeIf(e -> {
                synchronized (e.getValue()) {
                    Long last = e.getValue().peekLast();
                    return last == null || last < now - LOGIN_RATE_WINDOW_MS;
                }
            });
        }
        Deque<Long> q = LOGIN_ATTEMPTS.computeIfAbsent(bucket, k -> new ArrayDeque<Long>());
        synchronized (q) {
            while (!q.isEmpty() && q.peekFirst() < now - LOGIN_RATE_WINDOW_MS) q.pollFirst();
            if (q.size() >= LOGIN_RATE_MAX) {
                long oldest = q.peekFirst();
                long remainMs = Math.max(1000L, (oldest + LOGIN_RATE_WINDOW_MS) - now);
                return (remainMs + 999L) / 1000L;
            }
            q.addLast(now);
            return 0L;
        }
    }

    private static final int ACCOUNT_FAILURES_MAX = 20;
    private static final long ACCOUNT_WINDOW_MS = 300_000L;
    /** Recent failed sign-ins per account (an HMAC of its name), and addresses a right password has come from. */
    private static final Map<String, Deque<Long>> ACCOUNT_FAILURES = new ConcurrentHashMap<>();
    private static final Map<String, Long> KNOWN_ADDRESSES = new ConcurrentHashMap<>();
    private static final long KNOWN_ADDRESS_MS = 30L * 24 * 3600_000L;

    /** Whether a right password for the account has come from this address in the last 30 days. */
    private static boolean isKnownAddress(String key) {
        Long since = KNOWN_ADDRESSES.get(key);
        return since != null && since > System.currentTimeMillis() - KNOWN_ADDRESS_MS;
    }

    private static long accountLimitedFor(String account) {
        Deque<Long> q = ACCOUNT_FAILURES.get(account);
        if (q == null) return 0L;
        long now = System.currentTimeMillis();
        synchronized (q) {
            while (!q.isEmpty() && q.peekFirst() < now - ACCOUNT_WINDOW_MS) q.pollFirst();
            return q.size() < ACCOUNT_FAILURES_MAX ? 0L : (Math.max(1000L, q.peekFirst() + ACCOUNT_WINDOW_MS - now) + 999L) / 1000L;
        }
    }

    private static void countLoginFailure(String account) {
        long now = System.currentTimeMillis();
        if (ACCOUNT_FAILURES.size() > 10_000) {
            ACCOUNT_FAILURES.values().removeIf(q -> {
                synchronized (q) {
                    return q.isEmpty() || q.peekLast() < now - ACCOUNT_WINDOW_MS;
                }
            });
            if (ACCOUNT_FAILURES.size() > 100_000) ACCOUNT_FAILURES.clear();
        }
        Deque<Long> q = ACCOUNT_FAILURES.computeIfAbsent(account, k -> new ArrayDeque<Long>());
        synchronized (q) {
            q.addLast(now);
            while (q.size() > ACCOUNT_FAILURES_MAX) q.pollFirst();
        }
    }

    private static String getDummyHash() {
        String h = dummyHash;
        if (h == null) {
            synchronized (AdminPanel.class) {
                if (dummyHash == null) {
                    // Same cost as a real hash, so an unknown account takes as long as a wrong password
                    dummyHash = LynAuth.hashPassword("lyn-admin-timing-guard-" + System.nanoTime());
                }
                h = dummyHash;
            }
        }
        return h;
    }

    // -------------------------------------------------------------------------
    // CSRF, Host Validation & Security Headers

    private LynResponse requireAdminCall(LynRequest req) {
        if (!"1".equals(req.header(HEADER))) {
            return LynResponse.json(Java8.linkedMap("ok", false, "error", "Missing " + HEADER + " header"), 403);
        }
        String site = req.header("sec-fetch-site");
        if (site != null) {
            String low = site.trim().toLowerCase(Locale.ROOT);
            if (!"same-origin".equals(low) && !"none".equals(low)) {
                return LynResponse.json(Java8.linkedMap("ok", false, "error", "Cross-site requests to Lyn Admin are not allowed"), 403);
            }
        }
        String origin = req.header("origin");
        if (origin != null && !"null".equalsIgnoreCase(origin.trim())) {
            String originHost = hostOfOrigin(origin.trim());
            String host = req.header("host");
            if (originHost == null || host == null || host.trim().isEmpty()
                || !originHost.equals(normalizeHostWithOrigin(host.trim(), origin.trim()))) {
                return LynResponse.json(Java8.linkedMap("ok", false, "error", "Cross-origin requests to Lyn Admin are not allowed"), 403);
            }
        }
        return null;
    }

    private LynResponse hostError(LynRequest req) {
        List<String> allowed = allowedHostNames();
        // A rule in the app's code decides alone; an admin password doesn't open a dev server to other names
        boolean dev = !LynConfig.isProductionEnv() && project.config().dev;
        boolean anyLocal = !hasExplicitAuth() || (dev && guard == null && ability == null && authenticate == null);
        if (!anyLocal && allowed.isEmpty()) {
            return null;
        }
        String raw = req.header("host");
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        String name = LocalVisitor.hostName(raw);
        if (allowed.contains(name) || (anyLocal && LocalVisitor.isLocalOrIpHost(raw))) return null;
        String shown = !name.isEmpty() ? name : raw.trim();
        return LynResponse.json(Java8.linkedMap(
            "ok", false,
            "error", "Lyn Admin does not answer to Host '" + shown + "'. Add " + HOSTS_ENV + "=" + shown + " or pass allowedHosts() to app.admin()."
        ), 403);
    }

    private List<String> allowedHostNames() {
        List<String> all = new ArrayList<>(allowedHosts);
        String env = envStr(HOSTS_ENV);
        if (env != null) {
            for (String h : env.split(",")) all.add(h);
        }
        Set<String> uniq = new LinkedHashSet<>();
        for (String h : all) {
            if (h != null && !h.trim().isEmpty()) {
                String n = LocalVisitor.hostName(h);
                if (!n.isEmpty()) uniq.add(n);
            }
        }
        return new ArrayList<>(uniq);
    }

    private static LynResponse withSecurityHeaders(LynResponse res) {
        res.headers.put("Cache-Control", "no-store");
        res.headers.put("X-Content-Type-Options", "nosniff");
        res.headers.put("X-Frame-Options", "DENY");
        res.headers.put("Content-Security-Policy", "frame-ancestors 'none'");
        res.headers.put("Cross-Origin-Resource-Policy", "same-origin");
        res.headers.put("Referrer-Policy", "no-referrer");
        return res;
    }

    // -------------------------------------------------------------------------
    // Pages (lyn-php's, shared by every port: src/main/resources/dev/lyn/studio/ui)

    private String renderAdminHtml() { return SharedUi.adminPage(title, prefix); }

    private String renderForbiddenHtml(String reason) { return SharedUi.adminForbiddenPage(title, prefix, reason); }

    private String renderLoginHtml(LynRequest req) {
        List<Map<String, Object>> accounts = new ArrayList<>();
        for (Map<String, Object> acc : devAdminAccounts(req)) {
            accounts.add(Java8.linkedMap(
                "id", strVal(accountId(acc)),
                "name", orNull(acc.get("name")),
                "email", orNull(acc.get("email")),
                "role", orNull(acc.get("role"))
            ));
        }
        boolean elsewhere = isDeveloper(req) && !asksForThisComputer(req) && !adminAccounts().isEmpty();
        return SharedUi.adminLoginPage(title, prefix, orNull(studioUrl != null ? studioUrl.get() : null), accounts, elsewhere);
    }

    // -------------------------------------------------------------------------
    // Utility Helpers

    /** Who it is, for the page. With the id under the app's own column name too, where permissions look for it. */
    private static Map<String, Object> normalizeUser(Object user) {
        if (user == null) return null;
        if (user instanceof Map<?, ?>) {
            Map<?, ?> m = (Map<?, ?>) user;
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", LynAuth.idOf(m));
            out.put(LynAuth.idColumn(), LynAuth.idOf(m));
            Object nm = m.get("name") != null ? m.get("name") : (m.get("fullName") != null ? m.get("fullName") : m.get("email"));
            out.put("name", nm);
            out.put("email", m.get("email"));
            out.put("role", m.get("role"));
            return out;
        }
        return null;
    }

    private static boolean expectsJson(LynRequest req) {
        String accept = req.header("accept");
        return accept != null && accept.toLowerCase(Locale.ROOT).contains("application/json");
    }

    private static String envStr(String key) {
        String v = LynEnv.get(key);
        if (v == null || v.trim().isEmpty()) v = System.getenv(key);
        return (v != null && !v.trim().isEmpty()) ? v.trim() : null;
    }

    private static String hostOfOrigin(String origin) {
        try {
            URI u = new URI(origin);
            if (u.getHost() == null) return null;
            String h = u.getHost().toLowerCase(Locale.ROOT);
            int port = u.getPort();
            String scheme = u.getScheme() != null ? u.getScheme().toLowerCase(Locale.ROOT) : "http";
            if (port > 0 && !((port == 80 && "http".equals(scheme)) || (port == 443 && "https".equals(scheme)))) {
                return h + ":" + port;
            }
            return h;
        } catch (Exception e) {
            return null;
        }
    }

    private static String normalizeHostWithOrigin(String host, String origin) {
        String h = host.toLowerCase(Locale.ROOT);
        if (origin.toLowerCase(Locale.ROOT).startsWith("http://") && h.endsWith(":80")) {
            return h.substring(0, h.length() - 3);
        }
        if (origin.toLowerCase(Locale.ROOT).startsWith("https://") && h.endsWith(":443")) {
            return h.substring(0, h.length() - 4);
        }
        return h;
    }

    private static String slugify(String text) {
        String s = text == null ? "" : text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        return s.isEmpty() ? "general" : s;
    }

    private static String humanize(String text) {
        if (text == null) return "";
        String clean = text.replaceAll("([a-z])([A-Z])", "$1 $2").replace('_', ' ').replace('-', ' ').trim();
        if (clean.isEmpty()) return "";
        String[] parts = clean.split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append(' ');
            String p = parts[i];
            sb.append(Character.toUpperCase(p.charAt(0))).append(p.substring(1).toLowerCase(Locale.ROOT));
        }
        return sb.toString();
    }

    private static String orNull(Object o) {
        return o == null || String.valueOf(o).isEmpty() ? null : String.valueOf(o);
    }

    private static String strVal(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    /** A text field of a JSON body: "" when it isn't there, refused (422) when it is a list, an object or a boolean. */
    private static String textOf(Map<String, Object> body, String key) {
        Object v = body.get(key);
        if (v != null && !(v instanceof String) && !(v instanceof Number)) throw new IllegalArgumentException("\"" + key + "\" must be text");
        return strVal(v);
    }

    /** A list field: null when it isn't there. Anything else is refused, not read as an empty list that takes everything away. */
    private static Object listOf(Map<String, Object> body, String key) {
        Object v = body.get(key);
        if (v != null && !(v instanceof Collection<?>)) throw new IllegalArgumentException("\"" + key + "\" must be a list");
        return v;
    }

    /** The id of a role or group; 0 when it isn't given. Any other value is refused: it must not name another row, or make a new one. */
    private static int rowId(Object v, String key) {
        String s = v == null ? "" : v instanceof Double && (Double) v == Math.rint((Double) v) ? new java.math.BigDecimal((Double) v).toPlainString() : String.valueOf(v).trim();
        if (s.isEmpty() || s.equals("0")) return 0;
        if (s.matches("0*[1-9]\\d{0,9}") && Long.parseLong(s) <= Integer.MAX_VALUE) return Integer.parseInt(s);
        throw new IllegalArgumentException("\"" + key + "\" must be a whole number, 1 or more");
    }

    private static List<Integer> rowIds(Object list, String key) {
        List<Integer> out = new ArrayList<>();
        if (list != null) for (Object v : (Collection<?>) list) {
            int id = rowId(v, key);
            if (id == 0) throw new IllegalArgumentException("\"" + key + "\" must hold ids");
            out.add(id);
        }
        return out;
    }

    private static int toInt(Object o, int def) {
        if (o instanceof Number) return ((Number) o).intValue();
        if (o instanceof String) {
            try { return Integer.parseInt(((String) o).trim()); } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    /** A list of texts or numbers. Anything else in it is refused: ["a"] in a list isn't a permission of the name "[a]". */
    private static List<String> texts(Map<String, Object> body, String key) {
        Object list = listOf(body, key);
        if (list != null) for (Object v : (Collection<?>) list) {
            if (v != null && !(v instanceof String) && !(v instanceof Number)) throw new IllegalArgumentException("\"" + key + "\" must be a list of texts");
        }
        return toStringList(list);
    }

    private static List<String> toStringList(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw instanceof Collection<?>) {
            for (Object x : (Collection<?>) raw) {
                if (x != null) out.add(String.valueOf(x));
            }
        }
        return out;
    }

    private static List<Integer> toIntList(Object raw) {
        List<Integer> out = new ArrayList<>();
        if (raw instanceof Collection<?>) {
            for (Object x : (Collection<?>) raw) {
                int v = toInt(x, 0);
                if (v > 0) out.add(v);
            }
        }
        return out;
    }
}
