package dev.lyn.studio;

import dev.lyn.LynConfig;
import dev.lyn.json.LynJson;
import dev.lyn.ui.RemoteRegistry;
import dev.lyn.util.Java8;

import java.util.*;

/**
 * What Studio's and the Admin Console's pages show that differs between Lyn ports: the framework's name, language and
 * file extension, the sections this port has, and the texts and code samples in Java. The pages themselves
 * (resources/dev/lyn/studio/ui) are the same files in every port.
 *
 * <p>The texts are HTML written here, never user data: the pages put them in as they are.
 */
public final class PortInfo {
    /** Every Studio section (tab.section); the pages hide the ones a port leaves out. */
    public static final List<String> STUDIO_FEATURES = Java8.listOf(
        "overview.summary", "overview.env", "overview.cache",
        "routes.pages", "routes.endpoints", "routes.rpc", "routes.services", "routes.playground",
        "graph",
        "auth.impersonation", "auth.matrix", "auth.global", "auth.builtin",
        "db.tables", "db.sql", "db.migrations", "db.queue", "db.connections",
        "activity.live", "activity.schedules", "activity.mail",
        "ui.catalog", "ui.remote", "ui.crud", "ui.export", "ui.install",
        "profiler",
        "diagnostics", "diagnostics.files");

    /** Every feature of the Admin Console. */
    public static final List<String> ADMIN_FEATURES = Java8.listOf(
        "groups", "login", "devLogin", "rbac", "rbac.inspect", "docs", "csv.import", "csv.export");

    private PortInfo() {}

    /** Without the sent mail in production, where none is kept. (lyn-kotlin has no workflows and no traces to show.) */
    public static List<String> studioFeatures(boolean production) {
        List<String> out = new ArrayList<>(STUDIO_FEATURES);
        if (production) out.remove("activity.mail");
        return out;
    }

    /** {@code fileExt} is the extension that the project's generators write (lyn.json's "extension"). */
    public static Map<String, Object> framework(LynConfig config) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", "Lyn Kotlin");
        out.put("id", "lyn-kotlin");
        out.put("lang", "java");
        out.put("version", LynConfig.VERSION);
        out.put("fileExt", "." + config.extension);
        out.put("runtime", "Java");
        out.put("runtimeVersion", System.getProperty("java.version"));
        out.put("componentsRepo", RemoteRegistry.DEFAULT_REPO);
        out.put("keywords", Java8.listOf("package", "import", "throws", "extends", "implements", "record", "var", "instanceof",
            "boolean", "int", "long", "double", "String", "List", "Map", "Object", "LynNode", "lynk", "java"));
        return out;
    }

    public static Map<String, String> studioText() {
        return Java8.stringMap(
            "envEmpty", "No .env variables loaded. Lyn reads the file <code>.env</code> in the project folder.",
            "cacheEmpty", "Nothing is cached. Keep a slow result with <code>LynCache.remember(\"key\", 60, () -&gt; ...)</code>.",
            "servicesEmpty", "No remote microservices registered. Call <code>LynService.register(\"billing\", \"http://...\", secret)</code> in app/AppSetup.kt.",
            "rpcPlaceholder", "Server function name (e.g. saveTask)",
            "middlewareEmpty", "No global middlewares registered via <code>app.use(...)</code>.",
            "accountsEmpty", "No accounts discovered. Connect a DB with a <code>users</code> table or call <code>LynAuth.setAccountsResolver(() -&gt; ...)</code> in app/AppSetup.kt.",
            "dbNotConnected", "No database connected. Set <code>\"database\": \"database/app.sqlite\"</code> in lyn.json (it needs the <code>sqlite3</code> program"
                + " or a SQLite JDBC driver), or call <code>LynDb.connectJdbc(connection, \"default\")</code> in app/AppSetup.kt.",
            "queueEmpty", "No active or delayed jobs in queue. Dispatch jobs with <code>LynQueue.dispatch(\"job_name\", payload)</code>.",
            "queueProgressEmpty", "No tracked progress yet. Call <code>job.progress(percent, message)</code> inside a job handler.",
            "liveEmpty", "No channels. Pages may follow every channel until the app names its own with <code>LiveHub.global().allow(\"orders\", \"orders:*\")</code> in app/AppSetup.kt.",
            "liveEventsEmpty", "No events yet. The app sends one with <code>LiveHub.global().notify(\"orders\", mapOf(\"id\", 1))</code>.",
            "schedulesEmpty", "No scheduled tasks. Add one with <code>LynSchedule.dailyAt(\"clean-up\", \"03:00\", () -&gt; cleanUp())</code> in app/AppSetup.kt.",
            "schedulesNote", "Due tasks run while <code>lynk schedule:work</code> runs, or when cron calls <code>lynk schedule:run</code> every minute. The dev server"
                + " doesn't start them. Run now starts the app's setup and the task in a process of its own; the lock of <code>withoutOverlapping()</code>"
                + " covers other processes only when they share the <code>LynCache</code> store.",
            "mailEmpty", "No mail yet. Mail sent with <code>LynMail.deliver(to, subject, html, text)</code> shows here; queued mail does once a queue worker has sent it.",
            "crudAuthLabel", "Protect with <code>@Auth</code>",
            "bundlePlaceholder", "{\"schema\":\"lyn-ui/v1\",\"name\":\"MyCard\",\"language\":\"lynj\",\"source\":\"public LynNode MyCard() { ... }\"}");
    }

    public static Map<String, String> adminText() {
        return Java8.stringMap(
            "emptyTitle", "Quickstart — Annotate Endpoints &amp; Server Functions with @Admin",
            "emptyIntro", "No admin endpoints or server functions were discovered yet. Add <code>@Admin(...)</code> to any <code>@Route</code> endpoint,"
                + " server function, or plain <code>.lynk</code> function (or create routes under <code>/api/admin/*</code>):",
            "emptyCode", String.join("\n",
                "@Admin(group = \"Users\", type = Admin.TABLE, title = \"All Users\")",
                "@Route(\"/api/admin/users\")",
                "public Map<String, Object> listAdminUsers(String search = \"\") { ... }",
                "",
                "@Admin(group = \"Users\", type = Admin.IMPORT, title = \"Import Users CSV\", columns = {\"name\", \"email\", \"role\"})",
                "@Route(value = \"/api/admin/users/import\", methods = {\"POST\"})",
                "public Map<String, Object> importAdminUsers(UploadedFile file, boolean dryRun = false) { ... }"),
            "discoveryAttribute", "@Admin",
            "discoveryRegistered", "AdminRegistry.register()",
            // {name} raw; {nameJson}, {iconJson}, {descriptionJson} as JSON strings; {order}, {nextOrder} numbers;
            // {slug} the group's slug and {slugIdent} the slug with non-alphanumerics as _
            "groupSnippet", String.join("\n",
                "// app/AppSetup.kt — Tab configuration for \"{name}\"",
                "AdminGroups.group({nameJson}, {iconJson}, {order}, {descriptionJson});",
                "",
                "// Add another endpoint or admin-only function to this tab (in a .lynk file):",
                "@Admin(group = {nameJson}, type = Admin.TABLE, title = \"New Panel\", order = {nextOrder})",
                "@Route(\"/api/admin/{slug}/example\")",
                "public Map<String, Object> example_{slugIdent}() { return mapOf(\"items\", listOf()); }"),
            "permissionAttr", "@Permission",
            "rbacDbWarn", "<strong>Database not connected:</strong> Roles and User Groups are kept in this process's memory and end with it. Set"
                + " <code>\"database\"</code> in lyn.json or call <code>LynDb.connectJdbc(...)</code> in app/AppSetup.kt to keep them.",
            "rbacNoPermissions", "No permission objects match. Add <code>&lt;div permission=\"key\"&gt;</code> or <code>isAllowed(\"key\")</code> in a"
                + " <code>.lynk</code> component, or define a custom permission object in the Permission Objects tab.");
    }

    /** The Admin Console's Docs tab: sections of HTML with the tokens the page fills in. */
    @SuppressWarnings("unchecked")
    public static List<Object> adminDocs() {
        Object sections = LynJson.parseObject(SharedUi.resource("/dev/lyn/studio/admin-docs.json")).get("sections");
        return sections instanceof List<?> ? (List<Object>) sections : Collections.emptyList();
    }

    /** The "Built-in" list of Studio's Auth &amp; Middleware tab. */
    public static List<Map<String, Object>> builtinMiddlewares() {
        return Java8.listOf(
            builtin("Security headers", "Page.header(\"X-Frame-Options\", \"DENY\")",
                "Every answer gets X-Content-Type-Options, X-Frame-Options, Referrer-Policy and Cross-Origin-Opener-Policy (and HSTS over HTTPS with \"hsts\": true in lyn.json); a header the app sets itself is kept"),
            builtin("LynApp.sessionMiddleware", "app.use(LynApp.sessionMiddleware(null))",
                "Signs in the user of the session cookie LynAuth.startSession sets, or of an Authorization: Bearer token from LynAuth.issueApiToken"),
            builtin("@Auth", "@Auth or @Auth(\"admin\")", "Requires a signed-in user and optionally an ability (302 to \"loginPath\" or 401 on pages, 401/403 on endpoints and server functions)"),
            builtin("@Permission", "@Permission(\"tasks.delete\")", "Requires a permission that roles and user groups grant (401/403)"),
            builtin("@RateLimit", "@RateLimit(max = 60, per = 60)", "Per-address rate limit (requests per seconds) with HTTP 429"),
            builtin("@Middleware", "@Middleware(\"audit\")", "Runs a middleware registered with app.middleware(\"audit\", (req, next) -> ...), or a class of the app, around one page, endpoint or server function"));
    }

    private static Map<String, Object> builtin(String name, String usage, String description) {
        return Java8.linkedMap("name", name, "usage", usage, "description", description);
    }
}
