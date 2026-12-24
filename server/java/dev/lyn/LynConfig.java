package dev.lyn;

import dev.lyn.compiler.SourceFile;
import dev.lyn.env.LynEnv;
import dev.lyn.json.LynJson;
import dev.lyn.util.Java8;
import dev.lyn.util.LogText;

import java.nio.file.*;
import java.util.*;

public final class LynConfig {
    public static final String VERSION = "0.8.0";

    public Path root;
    /** The first source folder: lyn.json's "sources" (default ui/). */
    public Path uiDir;
    /** lyn.json "sources" with more than one folder: all of them, the first included. Empty: just {@link #uiDir}. */
    public List<Path> moreSources = new ArrayList<>();
    /** The pages folder (null: pages/ in the first source folder). See {@link #pagesDir()}. */
    public Path pages;
    /** "pages": false in lyn.json: no page comes from a file's place, only from @Route. */
    public boolean filePages = true;
    /** Where new components go (null: components/ in the first source folder). See {@link #componentsDir()}. */
    public Path components;
    /** lyn.json "extension": what the generators name a new file with, {@code lynj} or {@code ljava}. Both are read, always. */
    public String extension = SourceFile.DEFAULT;
    public Path publicDir;
    public Path cacheDir;
    /**
     * lyn.json "database": the SQLite file that becomes LynDb's default connection when the bootstrap connects none.
     * Opened on the first query. Null: no database unless the app connects one.
     */
    public Path database;
    /** lyn.json "migrations": the folder of LynDb.Migration classes (default database/migrations). */
    public Path migrationsDir;
    /** The app's name (lyn.json "name"): the page title's default and the Admin Console's title. Null: none given. */
    public String name;
    /** "spa": links load the next page in the background; "mpa": every link loads a whole page. */
    public String navigation = "spa";
    public boolean dev = true;
    public boolean studio = true;
    public String rpcPath = "/_lyn/rpc";
    public String livePath = "/_lyn/live";
    /** The title of a page that sets none: the app's {@link #name} when it has one. */
    public String title = "Lyn Kotlin App";
    /**
     * The code every new {@code LynApp} for this project runs once ({@code lynk serve} included), for sessions,
     * middleware, the database, auth checker, live allowlist: a .java file ("app/AppSetup.kt") or the name of a class
     * in app/, with {@code public static void configure(LynApp app)}. Defaults to {@code dev.lyn.compiled.AppSetup}
     * when app/ has such a class.
     */
    public String bootstrap;
    public String host = "127.0.0.1";
    /** The port {@code lynk serve} listens on unless --port is given. */
    public int port = 8080;
    /** Maximum accepted request body in bytes (413 above it). */
    public long maxBodyBytes = 10L * 1024 * 1024;
    /** Serve Lyn Studio to non-loopback clients (dev only). Off by default. */
    public boolean studioRemote = false;
    /** Cross-site request protection for RPC and unsafe endpoint methods. */
    public boolean csrf = true;
    /** Where anonymous users are redirected for @Auth pages (null: respond 401). */
    public String loginPath = null;
    /** Extra Host names Studio answers to besides localhost/127.x/[::1] (e.g. a dev container name). */
    public List<String> studioHosts = new ArrayList<>();
    /** `lynk serve` works queued jobs in the background ("queue_worker": false, or --no-worker, turns it off). */
    public boolean queueWorker = true;
    /** Service-only node: every RPC must carry a valid X-Lyn-Service-Sig-V3 (see LynService). */
    public boolean serviceOnly = false;
    /** Maximum JSON body (RPC calls and application/json requests) in bytes (413 above it). */
    public long maxJsonBytes = 1024L * 1024;
    /**
     * Reverse proxies whose X-Forwarded-For / X-Forwarded-Proto / X-Real-IP are believed (IP addresses or CIDR
     * ranges, e.g. "10.0.0.0/8"). Empty: the headers are ignored and the socket address is the client.
     * Also read from LYN_TRUSTED_PROXIES (comma-separated).
     */
    public List<String> trustedProxies = new ArrayList<>();
    /** Strict-Transport-Security max-age in seconds, sent on HTTPS requests only. 0 (default): no HSTS header. */
    public long hstsMaxAge = 0;
    /** Hosts Page.redirect(...) may send users to besides this app's own (e.g. "accounts.example.com"). */
    public List<String> redirectHosts = new ArrayList<>();

    private static volatile boolean forcedProduction = false;

    /** Marks this process as production (lynk serve --prod): no dev secret, no dev mode defaults. */
    public static void markProduction() { forcedProduction = true; }

    public LynConfig(Path root) {
        this.root = root.toAbsolutePath().normalize();
        this.uiDir = this.root.resolve("ui");
        this.publicDir = this.root.resolve("public");
        this.cacheDir = this.root.resolve(".lyn-cache");
        this.migrationsDir = this.root.resolve("database/migrations");
        if (isProductionEnv()) {
            this.dev = false;
            this.studio = false;
        }
        readTrustedProxiesEnv();
    }

    /**
     * True after markProduction(), or when LYN_ENV or APP_ENV (process environment or a loaded .env) names something other
     * than development, dev, local, test or testing. A name nobody knows ("staging", a typo) must not open the development
     * tools, so it counts as production, and stderr says so once.
     */
    public static boolean isProductionEnv() {
        if (forcedProduction) return true;
        return namesProduction("LYN_ENV") | namesProduction("APP_ENV");
    }

    private static final Set<String> DEVELOPMENT = Java8.setOf("development", "dev", "local", "test", "testing");

    private static boolean namesProduction(String key) {
        String v = LynEnv.get(key), name = v == null ? "" : v.trim().toLowerCase(Locale.ROOT);
        if (name.isEmpty() || DEVELOPMENT.contains(name)) return false;
        if (!name.equals("production") && !name.equals("prod")) {
            String shown = key + "=" + LogText.line(v.trim().substring(0, Math.min(v.trim().length(), 64)));
            if (NOTICED.put(shown, true) == null) System.err.println("[lyn] " + shown + " counts as production. Where you develop, write local, development or test");
        }
        return true;
    }

    /** The body limit for a request: the smaller JSON limit for RPC calls and JSON content types. */
    public long bodyLimitFor(String path, String contentType) {
        boolean json = (path != null && path.equals(rpcPath))
            || (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("json"));
        if (json && maxJsonBytes > 0) return maxBodyBytes > 0 ? Math.min(maxBodyBytes, maxJsonBytes) : maxJsonBytes;
        return maxBodyBytes;
    }

    /** True when running in production (dev disabled or LYN_ENV/APP_ENV=production or --prod). */
    public boolean isProduction() { return !dev || isProductionEnv(); }

    /** Hot Module Replacement is only ever active in dev mode outside production. */
    public boolean hmrEnabled() { return dev && !isProductionEnv(); }

    /** Studio is only ever served in dev mode with studio enabled (never in production). */
    public boolean studioEnabled() { return dev && studio && !isProductionEnv(); }

    public LynConfig(Path root, Path uiDir, Path publicDir, Path cacheDir,
                     String title, String navigation, String rpcPath, String livePath,
                     boolean dev, boolean studio) {
        this.root = root.toAbsolutePath().normalize();
        this.uiDir = norm(uiDir, this.root, "ui");
        this.publicDir = norm(publicDir, this.root, "public");
        this.cacheDir = norm(cacheDir, this.root, ".lyn-cache");
        this.migrationsDir = this.root.resolve("database/migrations");
        this.title = title;
        this.navigation = navigation;
        this.rpcPath = rpcPath;
        this.livePath = livePath;
        this.dev = dev;
        this.studio = studio;
        // LYN_ENV=production always wins, here too: no dev error pages, no Studio
        if (isProductionEnv()) {
            this.dev = false;
            this.studio = false;
        }
        readTrustedProxiesEnv();
    }

    private void readTrustedProxiesEnv() {
        String tp = LynEnv.get("LYN_TRUSTED_PROXIES");
        if (tp != null) {
            for (String p : tp.split(",")) if (!p.trim().isEmpty()) trustedProxies.add(p.trim());
        }
    }

    private static Path norm(Path p, Path root, String def) {
        Path use = p != null ? p : root.resolve(def);
        return (use.isAbsolute() ? use : root.resolve(use)).toAbsolutePath().normalize();
    }

    /** The folder whose files are pages at the URL of their path; null when lyn.json says "pages": false. */
    public Path pagesDir() {
        if (!filePages) return null;
        return (pages != null ? pages : uiDir.resolve("pages")).toAbsolutePath().normalize();
    }

    /** Where {@code lynk ui:add}, Studio's UI kit and {@code make:component} put components. */
    public Path componentsDir() {
        return (components != null ? components : uiDir.resolve("components")).toAbsolutePath().normalize();
    }

    /** The folders .lynk and .lkot files are read from: lyn.json's "sources", and its "pages" and "components" where they are elsewhere. */
    public List<Path> sourceDirs() {
        LinkedHashSet<Path> out = new LinkedHashSet<>();
        out.add(uiDir.toAbsolutePath().normalize());
        for (Path p : moreSources) out.add(p.toAbsolutePath().normalize());
        if (pages != null && filePages) out.add(pagesDir());
        if (components != null) out.add(componentsDir());
        // A folder inside another one is already read with it
        List<Path> dirs = new ArrayList<>(out);
        dirs.removeIf(d -> {
            for (Path o : out) if (!o.equals(d) && d.startsWith(o)) return true;
            return false;
        });
        return dirs;
    }

    /**
     * The folders whose .java files compile with the project: app/ (the server code), the migrations folder, and src/,
     * where projects made with lyn-kotlin 0.7.3 or older have both. An app/ that is a Gradle or Maven module of its own isn't Lyn's.
     */
    public List<Path> javaDirs() {
        List<Path> out = new ArrayList<>();
        Path app = root.resolve("app");
        if (!isBuildModule(app)) out.add(app);
        Path src = root.resolve("src");
        if (Files.isDirectory(src)) out.add(src);
        if (migrationsDir != null) out.add(migrationsDir);
        return out;
    }

    private static boolean isBuildModule(Path dir) {
        for (String f : new String[] { "build.gradle", "build.gradle.kts", "pom.xml" }) if (Files.exists(dir.resolve(f))) return true;
        return false;
    }

    private final List<String> oldNames = new ArrayList<>();

    /**
     * One line that names what this project still calls by its old name and the new one, such as
     * {@code lyn.json: "title" is now "name"}; null when there is nothing. The old names keep working.
     */
    public String oldNamesNotice() {
        List<String> keys = new ArrayList<>(oldNames);
        String src = usesOldSrc() ? "src/ is now app/ (migrations: database/migrations/)" : null;
        if (keys.isEmpty() && src == null) return null;
        String line = keys.isEmpty() ? src : "lyn.json: " + String.join(", ", keys) + (src != null ? "; " + src : "");
        return line + " (the old names still work)";
    }

    /** src/ with Java files of the app in it; a Maven or Gradle source tree (src/main) keeps its name. */
    private boolean usesOldSrc() {
        Path src = root.resolve("src");
        if (!Files.isDirectory(src) || Files.isDirectory(src.resolve("main"))) return false;
        try (java.util.stream.Stream<Path> s = Files.walk(src, 3)) {
            return s.anyMatch(p -> p.toString().endsWith(".java"));
        } catch (java.io.IOException | RuntimeException e) {
            return false;
        }
    }

    /** What was said about each project already: a server that reads lyn.json again says it once. */
    private static final Map<String, Boolean> NOTICED = new java.util.concurrent.ConcurrentHashMap<>();

    private void say(String notice) {
        if (notice != null && NOTICED.put(root + "\0" + notice, true) == null) System.err.println("[lyn] " + notice);
    }

    /** Keys of lyn.json whose value has the wrong type, with the type they take. */
    private final Map<String, String> wrongTypes = new LinkedHashMap<>();

    /**
     * One line that names the keys of lyn.json whose value can't be used, such as {@code lyn.json: "port" must be a
     * number}; null when there are none. They count as not set, and everything else in the file still counts;
     * {@code lynk check} fails until they are right.
     */
    public String wrongTypesNotice() {
        List<String> all = new ArrayList<>();
        for (Map.Entry<String, String> e : wrongTypes.entrySet()) all.add("\"" + e.getKey() + "\" must be " + e.getValue());
        return all.isEmpty() ? null : "lyn.json: " + String.join(", ", all) + " (ignored: the default is used)";
    }

    private static final List<String> KEYS = Arrays.asList("name", "title", "sources", "ui", "uiDir", "pages", "components", "extension", "public", "publicDir", "cache", "cacheDir",
        "navigation", "bootstrap", "database", "migrations", "port", "dev", "studio", "rpc_path", "rpcPath", "live_path", "livePath", "host", "max_body_bytes", "maxBodyBytes",
        "max_json_bytes", "maxJsonBytes", "studio_remote", "studioRemote", "csrf", "login_path", "loginPath", "queue_worker", "queueWorker", "service_only", "serviceOnly", "hsts",
        "studio_hosts", "studioHosts", "trusted_proxies", "trustedProxies", "redirect_hosts", "redirectHosts");
    private String misspelled;

    /** Names keys of lyn.json that nothing reads and that are almost one that is read; null when there are none. */
    public String misspelledNotice() { return misspelled; }

    private static String misspelled(Set<String> keys) {
        List<String> all = new ArrayList<>();
        for (String key : keys) {
            String best = null;
            int least = Math.min(2, (key.length() + 2) / 3) + 1;
            for (String known : KEYS) {
                int d = edits(key.toLowerCase(Locale.ROOT), known.toLowerCase(Locale.ROOT), least);
                if (d < least) { least = d; best = known; }
            }
            if (best != null && !KEYS.contains(key)) all.add("\"" + LogText.line(key) + "\" isn't a setting: did you mean \"" + best + "\"?");
        }
        return all.isEmpty() ? null : "lyn.json: " + String.join(" ", all);
    }

    /** How many letters to add, drop or change to make b of a; {@code no} when their lengths say it is at least that. */
    private static int edits(String a, String b, int no) {
        if (Math.abs(a.length() - b.length()) >= no) return no;
        int[] row = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) row[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            int corner = row[0];
            row[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int up = row[j];
                row[j] = Math.min(corner + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1), Math.min(up, row[j - 1]) + 1);
                corner = up;
            }
        }
        return row[b.length()];
    }

    /** Without its source folders there is no app, and without its bootstrap it would run without its access rules. */
    private void stopWithout(Path file, String... keys) {
        for (String k : keys) if (wrongTypes.containsKey(k)) throw new IllegalStateException(file + ": \"" + k + "\" must be " + wrongTypes.get(k));
    }

    private void wrongType(String key, String expected) { if (!wrongTypes.containsKey(key)) wrongTypes.put(key, expected); }

    /**
     * Reads the project in {@code dir}: its .env (values the process environment doesn't have) and then lyn.json. Old
     * key and folder names are read too, and named once on stderr ({@link #oldNamesNotice}).
     *
     * @throws IllegalStateException when lyn.json isn't a JSON object, or its "sources" or "bootstrap" can't be used
     */
    public static LynConfig load(Path dir) {
        // First: APP_ENV and LYN_TRUSTED_PROXIES of .env count for what follows
        LynEnv.loadDefaults(dir.toAbsolutePath().normalize().resolve(".env"));
        LynConfig cfg = new LynConfig(dir);
        Path jsonPath = cfg.root.resolve("lyn.json");
        if (Files.isRegularFile(jsonPath)) {
            Map<String, Object> settings = null;
            String json = "";
            try {
                json = Java8.readString(jsonPath);
                if (json.startsWith("\ufeff")) json = json.substring(1); // a BOM some Windows editors write
                Object value = Java8.isBlank(json) ? null : LynJson.parse(json);
                if (value != null && !(value instanceof Map<?, ?>)) throw new IllegalArgumentException("it holds no JSON object");
                if (value != null) settings = LynJson.parseObject(json);
            } catch (Exception e) {
                // Not with defaults: the file may have said "studio": false, or which class holds the access rules
                throw new IllegalStateException(jsonPath + " can't be read: " + LogText.line(whereInJson(json, String.valueOf(e.getMessage()))), e);
            }
            if (settings != null) cfg.read(settings);
            cfg.stopWithout(jsonPath, "sources", "bootstrap");
        }
        // LYN_ENV=production always wins over lyn.json: no dev mode, no Studio.
        if (isProductionEnv()) {
            cfg.dev = false;
            cfg.studio = false;
        }
        cfg.say(cfg.wrongTypesNotice());
        cfg.say(cfg.misspelledNotice());
        cfg.say(cfg.oldNamesNotice());
        return cfg;
    }

    private static final java.util.regex.Pattern AT = java.util.regex.Pattern.compile(" at (\\d+)$");

    /** The JSON reader's message with the line and column instead of the offset, and what a lyn.json often has and JSON doesn't. */
    private static String whereInJson(String json, String message) {
        java.util.regex.Matcher m = AT.matcher(message);
        boolean at = m.find();
        if (!at && !message.startsWith("Un")) return message; // the file itself can't be read, or it holds no object
        int offset = at ? Math.min(Integer.parseInt(m.group(1)), json.length()) : json.length();
        int line = 1, column = 1;
        for (int i = 0; i < offset; i++) {
            if (json.charAt(i) == '\n') { line++; column = 1; } else column++;
        }
        return (at ? message.substring(0, m.start()) : message) + " in line " + line + ", column " + column
            + " (comments and trailing commas aren't allowed in JSON)";
    }

    /** A key's value under its first name that lyn.json has: the standard one, then the spellings read before it. */
    private <T> T key(Map<String, Object> m, Class<T> type, String... names) {
        for (String n : names) {
            if (type.isInstance(m.get(n))) return type.cast(m.get(n));
            if (m.get(n) != null) wrongType(n, type == String.class ? "text" : type == Number.class ? "a number" : type == Boolean.class ? "true or false" : "a list of texts");
        }
        return null;
    }

    private Path path(String value) { return root.resolve(value).normalize(); }

    private void read(Map<String, Object> m) {
        misspelled = misspelled(m.keySet());
        String s = key(m, String.class, "name");
        if (s == null && (s = key(m, String.class, "title")) != null) oldNames.add("\"title\" is now \"name\"");
        if (s != null && !s.trim().isEmpty()) name = title = s;

        readSources(m);
        if (Boolean.FALSE.equals(m.get("pages"))) filePages = false;
        else if (m.get("pages") != null && !(m.get("pages") instanceof String)) wrongType("pages", "text or false");
        else if ((s = key(m, String.class, "pages")) != null) pages = path(s);
        if ((s = key(m, String.class, "components")) != null) components = path(s);
        if (SourceFile.EXTENSIONS.contains(m.get("extension"))) extension = (String) m.get("extension");
        else if (m.get("extension") != null) wrongType("extension", "\"" + String.join("\" or \"", SourceFile.EXTENSIONS) + "\"");
        if ((s = key(m, String.class, "public")) != null) publicDir = path(s);
        else if ((s = key(m, String.class, "publicDir")) != null) { publicDir = path(s); oldNames.add("\"publicDir\" is now \"public\""); }
        if ((s = key(m, String.class, "cache")) != null) cacheDir = path(s);
        else if ((s = key(m, String.class, "cacheDir")) != null) { cacheDir = path(s); oldNames.add("\"cacheDir\" is now \"cache\""); }
        if ((s = key(m, String.class, "navigation")) != null) {
            if (s.equals("ssr")) oldNames.add("\"navigation\": \"ssr\" is now \"mpa\"");
            navigation = s.equals("ssr") ? "mpa" : s;
        }
        if ((s = key(m, String.class, "bootstrap")) != null) bootstrap = s;
        if ((s = key(m, String.class, "database")) != null && !s.trim().isEmpty()) database = path(s);
        if ((s = key(m, String.class, "migrations")) != null && !s.trim().isEmpty()) migrationsDir = path(s);
        Number n = key(m, Number.class, "port");
        if (n != null) port = n.intValue();

        // lyn-kotlin's own settings
        Boolean b;
        if ((b = key(m, Boolean.class, "dev")) != null) dev = b;
        if ((b = key(m, Boolean.class, "studio")) != null) studio = b;
        if ((s = key(m, String.class, "rpcPath", "rpc_path")) != null) rpcPath = s;
        if ((s = key(m, String.class, "livePath", "live_path")) != null) livePath = s;
        if ((s = key(m, String.class, "host")) != null) host = s;
        if ((n = key(m, Number.class, "maxBodyBytes", "max_body_bytes")) != null) maxBodyBytes = n.longValue();
        if ((n = key(m, Number.class, "maxJsonBytes", "max_json_bytes")) != null) maxJsonBytes = n.longValue();
        if ((b = key(m, Boolean.class, "studioRemote", "studio_remote")) != null) studioRemote = b;
        if ((b = key(m, Boolean.class, "csrf")) != null) csrf = b;
        if ((s = key(m, String.class, "loginPath", "login_path")) != null) loginPath = s;
        if ((b = key(m, Boolean.class, "queueWorker", "queue_worker")) != null) queueWorker = b;
        if ((b = key(m, Boolean.class, "serviceOnly", "service_only")) != null) serviceOnly = b;
        if (m.get("hsts") instanceof Boolean) hstsMaxAge = (Boolean) m.get("hsts") ? 31536000L : 0L;
        else if (m.get("hsts") instanceof Number) hstsMaxAge = ((Number) m.get("hsts")).longValue();
        else if (m.get("hsts") != null) wrongType("hsts", "true, false or a number of seconds");
        for (String h : strings(m, "studio_hosts", "studioHosts")) studioHosts.add(h.toLowerCase(Locale.ROOT));
        trustedProxies.addAll(strings(m, "trusted_proxies", "trustedProxies"));
        for (String h : strings(m, "redirect_hosts", "redirectHosts")) redirectHosts.add(h.toLowerCase(Locale.ROOT));
    }

    /** "sources": {"ui": ""}, ["ui"] or just "ui"; before it was "ui": "ui" (or "uiDir"). The value of a folder is not used. */
    private void readSources(Map<String, Object> m) {
        List<Path> dirs = new ArrayList<>();
        Object v = m.get("sources");
        Collection<?> folders = v instanceof Map<?, ?> ? ((Map<?, ?>) v).keySet() : v instanceof List<?> ? (List<?>) v : v == null ? Collections.emptyList() : Collections.singletonList(v);
        for (Object f : folders) {
            if (f instanceof String && !((String) f).trim().isEmpty()) dirs.add(path(((String) f).trim()));
            else wrongType("sources", SOURCES);
        }
        if (dirs.isEmpty()) {
            for (String old : new String[] { "uiDir", "ui" }) {
                String s = key(m, String.class, old);
                if (s == null) continue;
                dirs.add(path(s));
                oldNames.add("\"" + old + "\" is now \"sources\"");
                break;
            }
        }
        if (dirs.isEmpty()) return;
        uiDir = dirs.get(0);
        moreSources = new ArrayList<>(dirs.subList(1, dirs.size()));
    }

    private static final String SOURCES = "an object or a list of folder names";

    private List<String> strings(Map<String, Object> m, String... names) {
        List<String> out = new ArrayList<>();
        List<?> list = key(m, List.class, names);
        if (list != null) for (Object v : list) {
            if (!(v instanceof String)) wrongType(m.get(names[0]) == list ? names[0] : names[1], "a list of texts");
            else if (!((String) v).trim().isEmpty()) out.add(((String) v).trim());
        }
        return out;
    }
}
