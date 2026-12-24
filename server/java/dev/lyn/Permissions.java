package dev.lyn;

import dev.lyn.LynProject.CompEntry;
import dev.lyn.LynProject.EndpointRoute;
import dev.lyn.auth.LynAuth;
import dev.lyn.compiler.Analyzer.PermissionAnn;
import dev.lyn.db.LynDb;
import dev.lyn.json.LynJson;
import dev.lyn.runtime.ServerRegistry;
import dev.lyn.util.Java8;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.*;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Granular RBAC &amp; Permission Objects Engine for Lyn Kotlin (.lynk).
 *
 * Developers define Permission Objects anywhere in their app:
 *   1. JSX element tag:        {@code <div permission="tasks.delete">...</div>}
 *   2. JSX component tag:      {@code <BillingPanel permission="billing.view" />}
 *   3. Component/route/RPC:    {@code @Permission(value = "analytics.view", label = "View Analytics")}
 *   4. Body or JSX flow:       {@code isAllowed("tasks.create")} / {@code is_allowed("tasks.create")}
 *   5. Programmatic registry:  {@code Permissions.define("reports.export", ...)}
 *
 * Persists Roles, User Groups, Memberships, and Custom Permissions via {@link LynDb} when a DB
 * connection is configured, with a thread-safe in-memory fallback when no DB is attached.
 */
public final class Permissions {
    public static final String TABLE_PERMISSIONS = "lyn_permission_objects";
    public static final String TABLE_ROLES = "lyn_roles";
    public static final String TABLE_ROLE_PERMISSIONS = "lyn_role_permissions";
    public static final String TABLE_GROUPS = "lyn_user_groups";
    public static final String TABLE_GROUP_MEMBERS = "lyn_user_group_members";
    public static final String TABLE_GROUP_ROLES = "lyn_group_roles";
    public static final String TABLE_USER_ROLES = "lyn_user_roles";

    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final Pattern VALID_PERM_KEY = Pattern.compile("^[a-z0-9][a-z0-9._:*-]{0,188}$");
    private static final Pattern JSX_PERM_ATTR = Pattern.compile(
        "<([A-Za-z][A-Za-z0-9_.:-]*)\\b[^>]*?\\bpermission\\s*=\\s*(?:\"([^\"]+)\"|'([^']+)')",
        Pattern.DOTALL
    );
    private static final Pattern CALL_PERM_RE = Pattern.compile(
        "(?:\\b(?:isAllowed|is_allowed)|Permissions\\.allowed)\\s*\\(\\s*(?:\"([^\"]+)\"|'([^']+)')"
    );
    private static final Pattern METHOD_DECL_RE = Pattern.compile(
        "(?:public|private|protected)\\s+(?:static\\s+)?[A-Za-z_][A-Za-z0-9_.<>?,\\[\\]\\s]*?\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*\\("
    );
    private static final Pattern RETURN_JSX_RE = Pattern.compile("return\\s*\\(?\\s*<", Pattern.DOTALL);

    private static final Map<String, Map<String, Object>> DEFINED = new ConcurrentHashMap<>();
    private static volatile Function<Object, List<String>> resolver;
    /** grant(): for the current request (LynApp ends it there) or, outside one, the current thread. */
    private static final ThreadLocal<List<String>> GRANTED = new ThreadLocal<>();
    private static final class Cached {
        final List<String> permissions;
        final long until;
        Cached(List<String> permissions, long until) { this.permissions = permissions; this.until = until; }
    }

    private static final Map<String, Cached> CACHE = new ConcurrentHashMap<>();
    /** With a database, another process can change roles: what it revokes stops working here after this long. */
    private static final long DB_CACHE_MS = 5_000L;
    private static final int MAX_CACHED_USERS = 10_000;
    /** LynDb.generation() the CACHE entries were read under: another database (LynDb.reset/connect) empties it. */
    private static volatile long cacheGeneration = -1;
    private static volatile boolean tablesEnsured = false;

    // Thread-safe in-memory fallback store used when no LynDb connection is attached
    private static final Object MEM_LOCK = new Object();
    private static final AtomicInteger MEM_ROLE_SEQ = new AtomicInteger(0);
    private static final AtomicInteger MEM_GROUP_SEQ = new AtomicInteger(0);
    private static final Map<String, Map<String, Object>> MEM_PERMS = new LinkedHashMap<>();
    private static final Map<Integer, MemRole> MEM_ROLES = new LinkedHashMap<>();
    private static final Map<Integer, MemGroup> MEM_GROUPS = new LinkedHashMap<>();
    private static final Map<String, Set<Integer>> MEM_USER_ROLES = new LinkedHashMap<>();

    private static final class MemRole {
        final int id;
        String slug;
        String name;
        String description;
        boolean isSystem;
        final Set<String> permissions = new LinkedHashSet<>();

        MemRole(int id, String slug, String name, String description, boolean isSystem) {
            this.id = id;
            this.slug = slug;
            this.name = name;
            this.description = description;
            this.isSystem = isSystem;
        }
    }

    private static final class MemGroup {
        final int id;
        String slug;
        String name;
        String description;
        final Set<Integer> roleIds = new LinkedHashSet<>();
        final Set<String> memberIds = new LinkedHashSet<>();

        MemGroup(int id, String slug, String name, String description) {
            this.id = id;
            this.slug = slug;
            this.name = name;
            this.description = description;
        }
    }

    private Permissions() {}

    // -------------------------------------------------------------------------
    // Definition, Overrides & Evaluation

    public static void define(String key) {
        define(key, "", "", "");
    }

    public static void define(String key, String label, String category, String description) {
        String clean = normalizeKey(key);
        if (clean.isEmpty()) {
            throw new IllegalArgumentException("Permission key cannot be empty");
        }
        String lbl = label != null && !label.trim().isEmpty() ? label.trim() : humanizeKey(clean);
        String cat = category != null && !category.trim().isEmpty() ? category.trim() : categoryOf(clean);
        String desc = description == null ? "" : description.trim();
        DEFINED.put(clean, Java8.linkedMap("key", clean, "label", lbl, "category", cat, "description", desc));
    }

    public static Map<String, Map<String, Object>> defined() {
        return new LinkedHashMap<>(DEFINED);
    }

    public static void resolveUsing(Function<Object, List<String>> customResolver) {
        resolver = customResolver;
        clearCache();
    }

    /**
     * Grants an explicit list of permission keys for the current request (outside a request: the current thread), in
     * place of what the user holds; pass null to restore normal evaluation. Rules for everyone go in resolveUsing().
     */
    public static void grant(List<String> permissions) {
        if (permissions == null) {
            GRANTED.remove();
        } else {
            GRANTED.set(normalizeList(permissions));
        }
        clearCache();
    }

    public static void grant(String... permissions) {
        grant(permissions == null ? (List<String>) null : Arrays.asList(permissions));
    }

    /** Called by LynApp around every request: the returned action ends a grant() made during it. */
    public static Runnable beginRequest() {
        final List<String> before = GRANTED.get();
        return () -> { if (before == null) GRANTED.remove(); else GRANTED.set(before); };
    }

    public static void clearCache() {
        CACHE.clear();
    }

    public static void reset() {
        DEFINED.clear();
        resolver = null;
        GRANTED.remove();
        CACHE.clear();
        tablesEnsured = false;
        tablesSeen = null;
        synchronized (MEM_LOCK) {
            MEM_ROLE_SEQ.set(0);
            MEM_GROUP_SEQ.set(0);
            MEM_PERMS.clear();
            MEM_ROLES.clear();
            MEM_GROUPS.clear();
            MEM_USER_ROLES.clear();
        }
    }

    /** Returns true if the active user holds permission (supports OR 'a|b' and wildcards '*', 'tasks.*', 'billing:*'). */
    public static boolean allowed(String permission) {
        return allowed(permission, null, false);
    }

    public static boolean allowed(String permission, Object user) {
        return allowed(permission, user, true);
    }

    private static boolean allowed(String permission, Object user, boolean userSpecified) {
        List<String> wanted = splitKeys(permission);
        if (wanted.isEmpty()) return false;
        List<String> effective = userSpecified ? effectivePermissions(user) : effectivePermissions();
        if (effective.isEmpty()) return false;
        for (String needle : wanted) {
            for (String grant : effective) {
                if (matches(grant, needle)) return true;
            }
        }
        return false;
    }

    public static boolean allowedAll(Collection<String> permissions) {
        return allowedAll(permissions, null, false);
    }

    public static boolean allowedAll(Collection<String> permissions, Object user) {
        return allowedAll(permissions, user, true);
    }

    private static boolean allowedAll(Collection<String> permissions, Object user, boolean userSpecified) {
        if (permissions == null || permissions.isEmpty()) return false;
        for (String p : permissions) {
            if (!(userSpecified ? allowed(p, user) : allowed(p))) return false;
        }
        return true;
    }

    public static List<String> effectivePermissions() {
        List<String> override = GRANTED.get();
        if (override != null) {
            return new ArrayList<>(override);
        }
        return effectivePermissions(LynAuth.user());
    }

    public static List<String> effectivePermissions(Object user) {
        Object target = user != null ? user : LynAuth.user();
        Function<Object, List<String>> res = resolver;
        if (res != null) {
            return normalizeList(res.apply(target));
        }
        List<String> override = GRANTED.get();
        if (override != null) {
            return new ArrayList<>(override);
        }
        if (target == null) {
            return Collections.emptyList();
        }

        // The user object's own list counts too: the same id with other inline permissions is another cache entry
        Object inlinePerms = extractField(target, "permissions");
        String cacheKey = userCacheKey(target, inlinePerms);
        if (cacheKey != null) {
            // Cached rows belong to the database they were read from: LynDb.reset() or a new connection (another
            // test suite, tenant or database) must not see them. The generation in the key covers a racing put
            long generation = LynDb.generation();
            if (generation != cacheGeneration) {
                CACHE.clear();
                cacheGeneration = generation;
            }
            cacheKey = generation + ":" + cacheKey;
            Cached cached = CACHE.get(cacheKey);
            if (cached != null && System.currentTimeMillis() < cached.until) return new ArrayList<>(cached.permissions);
        }

        List<String> perms = new ArrayList<>();
        // Inline user.permissions list if provided
        if (inlinePerms instanceof Collection<?>) {
            for (Object p : (Collection<?>) inlinePerms) {
                if (p != null) {
                    String k = normalizeKey(String.valueOf(p));
                    if (!k.isEmpty()) perms.add(k);
                }
            }
        }

        if (useDb()) {
            if (hasTables()) {
                List<Integer> roleIds = dbUserRoleIds(target);
                if (!roleIds.isEmpty()) {
                    List<Map<String, Object>> rows = LynDb.table(TABLE_ROLE_PERMISSIONS)
                        .where("role_id", "IN", roleIds)
                        .get();
                    for (Map<String, Object> row : rows) {
                        String k = normalizeKey(strVal(row.get("permission_key")));
                        if (!k.isEmpty()) perms.add(k);
                    }
                }
            }
        } else {
            synchronized (MEM_LOCK) {
                Set<Integer> roleIds = memUserRoleIds(target);
                for (Integer rid : roleIds) {
                    MemRole r = MEM_ROLES.get(rid);
                    if (r != null) perms.addAll(r.permissions);
                }
            }
        }

        List<String> result = normalizeList(perms);
        if (cacheKey != null) {
            if (CACHE.size() >= MAX_CACHED_USERS) CACHE.clear();
            CACHE.put(cacheKey, new Cached(result, useDb() ? System.currentTimeMillis() + DB_CACHE_MS : Long.MAX_VALUE));
        }
        return new ArrayList<>(result);
    }

    public static boolean isActive() {
        if (resolver != null || GRANTED.get() != null || !DEFINED.isEmpty()) return true;
        if (useDb()) return hasTables();
        synchronized (MEM_LOCK) {
            return !MEM_ROLES.isEmpty() || !MEM_GROUPS.isEmpty() || !MEM_PERMS.isEmpty();
        }
    }

    private static boolean useDb() {
        return LynDb.hasConnection();
    }

    public static boolean hasTables() {
        if (!useDb()) return false;
        // Asked for by every page whose browser code asks, and each question to a SQLite file runs the sqlite3 program
        long generation = LynDb.generation(), now = System.currentTimeMillis();
        TablesSeen seen = tablesSeen;
        if (seen != null && seen.generation == generation && now - seen.at < DB_CACHE_MS && now >= seen.at) return seen.found;
        boolean found = LynDb.hasTable(TABLE_ROLES) && LynDb.hasTable(TABLE_ROLE_PERMISSIONS);
        tablesSeen = new TablesSeen(generation, now, found);
        return found;
    }

    private static final class TablesSeen {
        final long generation, at;
        final boolean found;
        TablesSeen(long generation, long at, boolean found) { this.generation = generation; this.at = at; this.found = found; }
    }

    private static volatile TablesSeen tablesSeen;

    /** Creates the 7 RBAC tables idempotently when a DB is connected (no-op in memory mode). */
    public static synchronized void ensureTables() {
        if (!useDb()) {
            return;
        }
        if (tablesEnsured && hasTables()) {
            return;
        }
        LynDb.Conn conn = LynDb.connection();
        LynDb.Dialect d = conn.dialect();
        String id = d == LynDb.Dialect.POSTGRES ? "id BIGSERIAL PRIMARY KEY, "
            : d == LynDb.Dialect.MYSQL ? "id BIGINT AUTO_INCREMENT PRIMARY KEY, "
            : "id INTEGER PRIMARY KEY AUTOINCREMENT, ";
        conn.execute(
            "CREATE TABLE IF NOT EXISTS " + TABLE_PERMISSIONS + " ("
            + id
            + "perm_key VARCHAR(190) NOT NULL UNIQUE, "
            + "label VARCHAR(190) NOT NULL DEFAULT '', "
            + "category VARCHAR(120) NOT NULL DEFAULT 'General', "
            + "description TEXT, "
            + "is_custom INTEGER NOT NULL DEFAULT 1, "
            + "created_at TEXT, "
            + "updated_at TEXT);"
        );
        conn.execute(
            "CREATE TABLE IF NOT EXISTS " + TABLE_ROLES + " ("
            + id
            + "slug VARCHAR(120) NOT NULL UNIQUE, "
            + "name VARCHAR(160) NOT NULL, "
            + "description TEXT, "
            + "is_system INTEGER NOT NULL DEFAULT 0, "
            + "created_at TEXT, "
            + "updated_at TEXT);"
        );
        conn.execute(
            "CREATE TABLE IF NOT EXISTS " + TABLE_ROLE_PERMISSIONS + " ("
            + id
            + "role_id INTEGER NOT NULL, "
            + "permission_key VARCHAR(190) NOT NULL, "
            + "UNIQUE(role_id, permission_key));"
        );
        conn.execute(
            "CREATE TABLE IF NOT EXISTS " + TABLE_GROUPS + " ("
            + id
            + "slug VARCHAR(120) NOT NULL UNIQUE, "
            + "name VARCHAR(160) NOT NULL, "
            + "description TEXT, "
            + "created_at TEXT, "
            + "updated_at TEXT);"
        );
        conn.execute(
            "CREATE TABLE IF NOT EXISTS " + TABLE_GROUP_MEMBERS + " ("
            + id
            + "group_id INTEGER NOT NULL, "
            + "user_id VARCHAR(120) NOT NULL, "
            + "UNIQUE(group_id, user_id));"
        );
        conn.execute(
            "CREATE TABLE IF NOT EXISTS " + TABLE_GROUP_ROLES + " ("
            + id
            + "group_id INTEGER NOT NULL, "
            + "role_id INTEGER NOT NULL, "
            + "UNIQUE(group_id, role_id));"
        );
        conn.execute(
            "CREATE TABLE IF NOT EXISTS " + TABLE_USER_ROLES + " ("
            + id
            + "user_id VARCHAR(120) NOT NULL, "
            + "role_id INTEGER NOT NULL, "
            + "UNIQUE(user_id, role_id));"
        );
        tablesEnsured = true;
        tablesSeen = null;
    }

    /**
     * Makes a change of roles and groups with what it checked first in one transaction, or not at all: nobody else changes
     * them meanwhile, also from another process. The first change makes the tables.
     */
    public static <T> T change(Supplier<T> work) {
        T out;
        if (useDb()) {
            ensureTables();
            LynDb.Conn conn = LynDb.connection();
            boolean lock = conn.dialect() == LynDb.Dialect.POSTGRES || conn.dialect() == LynDb.Dialect.MYSQL; // SQLite has one writer
            out = conn.transaction(() -> {
                if (lock) conn.query("SELECT id FROM " + TABLE_ROLES + " ORDER BY id FOR UPDATE");
                return work.get();
            });
        } else {
            synchronized (MEM_LOCK) { out = work.get(); }
        }
        clearCache();
        return out;
    }

    /** The ids without doubles. One that no role has is refused: the role that gets it later would go to them unchecked. */
    private static List<Integer> existingRoles(Collection<Integer> roleIds) {
        Set<Integer> ids = new LinkedHashSet<>();
        if (roleIds != null) for (Integer id : roleIds) if (id != null) ids.add(id);
        Set<Integer> known = ids.isEmpty() ? Collections.<Integer>emptySet() : roleIdsThere();
        for (Integer id : ids) if (!known.contains(id)) throw new IllegalArgumentException("Role #" + id + " not found.");
        return new ArrayList<>(ids);
    }

    private static Set<Integer> roleIdsThere() {
        if (!useDb()) synchronized (MEM_LOCK) { return new HashSet<>(MEM_ROLES.keySet()); }
        return idsOf(TABLE_ROLES);
    }

    private static Set<Integer> idsOf(String table) {
        Set<Integer> out = new HashSet<>();
        for (Map<String, Object> row : LynDb.table(table).select("id").get()) out.add(toInt(row.get("id")));
        return out;
    }

    private static void requireGroup(int id) {
        boolean there;
        if (useDb()) there = LynDb.table(TABLE_GROUPS).where("id", id).exists();
        else synchronized (MEM_LOCK) { there = MEM_GROUPS.containsKey(id); }
        if (!there) throw new IllegalArgumentException("User group #" + id + " not found.");
    }

    // -------------------------------------------------------------------------
    // Static Discovery of Permission Objects Across a .lynk Project

    /** The permissions that the project's code names and those kept in the database (or in memory). */
    public static List<Map<String, Object>> discoverInProject(LynProject project) { return discover(project, true); }

    /** Only those that the code names: no database is asked. */
    public static List<Map<String, Object>> declaredIn(LynProject project) { return discover(project, false); }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> discover(LynProject project, boolean stored) {
        Map<String, Map<String, Object>> catalog = new LinkedHashMap<>();

        if (project != null) {
            // 1. Scan every .lynk file for JSX permission attributes and isAllowed()/is_allowed()/Permissions.allowed() calls
            List<Path> files = collectLynjFiles(project);
            for (Path absPath : files) {
                String code;
                try {
                    code = Java8.readString(absPath);
                } catch (IOException e) {
                    continue;
                }
                if (code == null || code.isEmpty()) continue;
                String rel = relDisplay(project, absPath);
                List<MethodLoc> fnMap = mapMethodLines(code);

                Matcher jm = JSX_PERM_ATTR.matcher(code);
                while (jm.find()) {
                    int offset = jm.start();
                    int line = countLines(code, offset) + 1;
                    String tag = jm.group(1);
                    String val = jm.group(2) != null ? jm.group(2) : jm.group(3);
                    boolean isComp = tag != null && !tag.isEmpty() && Character.isUpperCase(tag.charAt(0));
                    String enclosing = enclosingMethodAtLine(fnMap, line);
                    addToCatalog(catalog, val, Java8.linkedMap(
                        "kind", isComp ? "jsx_component" : "jsx_tag",
                        "tag", "<" + tag + " permission>",
                        "component", enclosing,
                        "file", rel,
                        "line", line
                    ), "", "", "", false);
                }

                Matcher cm = CALL_PERM_RE.matcher(code);
                while (cm.find()) {
                    int offset = cm.start();
                    int line = countLines(code, offset) + 1;
                    String val = cm.group(1) != null ? cm.group(1) : cm.group(2);
                    String full = cm.group(0);
                    String enclosing = enclosingMethodAtLine(fnMap, line);
                    String kind = isInsideJsxReturn(code, offset) ? "jsx_flow" : "component_body";
                    String tag = full.contains("is_allowed")
                        ? "is_allowed()"
                        : (full.contains("Permissions.") ? "Permissions.allowed()" : "isAllowed()");
                    addToCatalog(catalog, val, Java8.linkedMap(
                        "kind", kind,
                        "tag", tag,
                        "component", enclosing,
                        "file", rel,
                        "line", line
                    ), "", "", "", false);
                }
            }

            // 2. Inspect compiled @Permission(...) annotations on components, endpoints, RPCs, and admin-only functions
            for (CompEntry ce : project.components().values()) {
                if (ce.permissions() == null) continue;
                for (PermissionAnn p : ce.permissions()) {
                    addToCatalog(catalog, p.key(), Java8.linkedMap(
                        "kind", "component_attr",
                        "tag", "@Permission",
                        "component", ce.name(),
                        "file", relDisplay(project, Paths.get(ce.file())),
                        "line", ce.line()
                    ), p.label(), p.group(), p.description(), false);
                }
            }
            for (EndpointRoute ep : project.endpoints()) {
                if (ep.permissions() == null) continue;
                for (PermissionAnn p : ep.permissions()) {
                    addToCatalog(catalog, p.key(), Java8.linkedMap(
                        "kind", "function_attr",
                        "tag", "@Permission",
                        "component", ep.name(),
                        "file", relDisplay(project, Paths.get(ep.file())),
                        "line", ep.line()
                    ), p.label(), p.group(), p.description(), false);
                }
            }
            for (ServerRegistry.Entry fn : project.serverRegistry().all()) {
                if (fn.permissions() == null) continue;
                for (PermissionAnn p : fn.permissions()) {
                    addToCatalog(catalog, p.key(), Java8.linkedMap(
                        "kind", "function_attr",
                        "tag", "@Permission",
                        "component", fn.name(),
                        "file", relDisplay(project, Paths.get(fn.file())),
                        "line", fn.line()
                    ), p.label(), p.group(), p.description(), false);
                }
            }
            for (LynProject.AdminFnEntry af : project.adminOnlyFunctions()) {
                if (af.permissions() == null) continue;
                for (PermissionAnn p : af.permissions()) {
                    addToCatalog(catalog, p.key(), Java8.linkedMap(
                        "kind", "function_attr",
                        "tag", "@Permission",
                        "component", af.name(),
                        "file", relDisplay(project, Paths.get(af.file())),
                        "line", af.line()
                    ), p.label(), p.group(), p.description(), false);
                }
            }
        }

        // 3. Programmatic Permissions.define(...)
        for (Map<String, Object> def : DEFINED.values()) {
            addToCatalog(catalog, strVal(def.get("key")), Java8.linkedMap(
                "kind", "defined",
                "tag", "Permissions.define()"
            ), strVal(def.get("label")), strVal(def.get("category")), strVal(def.get("description")), false);
        }

        // 4. Custom DB-stored or in-memory permission objects
        if (!stored) {
            // (only what the code names)
        } else if (useDb()) {
            if (LynDb.hasTable(TABLE_PERMISSIONS)) {
                for (Map<String, Object> row : LynDb.table(TABLE_PERMISSIONS).orderBy("perm_key", "ASC").get()) {
                    String k = normalizeKey(strVal(row.get("perm_key")));
                    if (k.isEmpty()) continue;
                    addToCatalog(catalog, k, Java8.linkedMap(
                        "kind", "custom",
                        "tag", "Admin Custom"
                    ), strVal(row.get("label")), strVal(row.get("category")), strVal(row.get("description")),
                        toBool(row.get("is_custom"), true));
                }
            }
        } else {
            synchronized (MEM_LOCK) {
                for (Map<String, Object> row : MEM_PERMS.values()) {
                    String k = normalizeKey(strVal(row.get("key")));
                    if (k.isEmpty()) continue;
                    addToCatalog(catalog, k, Java8.linkedMap(
                        "kind", "custom",
                        "tag", "Admin Custom"
                    ), strVal(row.get("label")), strVal(row.get("category")), strVal(row.get("description")), true);
                }
            }
        }

        List<Map<String, Object>> list = new ArrayList<>(catalog.values());
        list.sort((a, b) -> {
            int c = strVal(a.get("category")).toLowerCase(Locale.ROOT)
                .compareTo(strVal(b.get("category")).toLowerCase(Locale.ROOT));
            if (c != 0) return c;
            return strVal(a.get("key")).toLowerCase(Locale.ROOT)
                .compareTo(strVal(b.get("key")).toLowerCase(Locale.ROOT));
        });
        return list;
    }

    @SuppressWarnings("unchecked")
    private static void addToCatalog(Map<String, Map<String, Object>> catalog, String rawKey, Map<String, Object> source,
                                     String label, String category, String description, boolean isCustom) {
        String lbl = label == null ? "" : label.trim();
        String cat = category == null ? "" : category.trim();
        String desc = description == null ? "" : description.trim();
        for (String single : splitKeys(rawKey)) {
            Map<String, Object> entry = catalog.get(single);
            if (entry == null) {
                entry = new LinkedHashMap<>();
                entry.put("key", single);
                entry.put("label", !lbl.isEmpty() ? lbl : humanizeKey(single));
                entry.put("category", !cat.isEmpty() ? cat : categoryOf(single));
                entry.put("description", desc);
                entry.put("isCustom", isCustom);
                entry.put("custom", isCustom);
                entry.put("sources", new ArrayList<Map<String, Object>>());
                catalog.put(single, entry);
            } else {
                if (!lbl.isEmpty() && humanizeKey(single).equals(entry.get("label"))) {
                    entry.put("label", lbl);
                }
                if (!cat.isEmpty() && categoryOf(single).equals(entry.get("category"))) {
                    entry.put("category", cat);
                }
                if (!desc.isEmpty() && strVal(entry.get("description")).isEmpty()) {
                    entry.put("description", desc);
                }
                if (isCustom) {
                    entry.put("isCustom", true);
                    entry.put("custom", true);
                }
            }
            List<Map<String, Object>> sources = (List<Map<String, Object>>) entry.get("sources");
            String sig = LynJson.stringify(source);
            boolean dup = false;
            for (Map<String, Object> existing : sources) {
                if (LynJson.stringify(existing).equals(sig)) {
                    dup = true;
                    break;
                }
            }
            if (!dup) sources.add(source);
        }
    }

    // -------------------------------------------------------------------------
    // Admin CRUD: Permission Objects, Roles, User Groups, Members, Inspector

    public static Map<String, Object> saveCustomPermission(String key, String label, String category, String description) {
        return change(() -> savePermission(key, label, category, description));
    }

    private static Map<String, Object> savePermission(String key, String label, String category, String description) {
        String clean = normalizeKey(key);
        if (clean.isEmpty() || !VALID_PERM_KEY.matcher(clean).matches()) {
            throw new IllegalArgumentException(
                "Invalid permission key '" + key + "'. Use lowercase letters, numbers, dots, colons, underscores, or hyphens (e.g. 'tasks.delete')."
            );
        }
        String finalLabel = label != null && !label.trim().isEmpty() ? label.trim() : humanizeKey(clean);
        String finalCat = category != null && !category.trim().isEmpty() ? category.trim() : categoryOf(clean);
        String finalDesc = description == null ? "" : description.trim();

        if (useDb()) {
            Map<String, Object> existing = LynDb.table(TABLE_PERMISSIONS).where("perm_key", clean).first();
            String now = nowTs();
            if (existing != null) {
                LynDb.table(TABLE_PERMISSIONS).where("id", toInt(existing.get("id"))).update(Java8.linkedMap(
                    "label", finalLabel,
                    "category", finalCat,
                    "description", finalDesc,
                    "updated_at", now
                ));
            } else {
                LynDb.table(TABLE_PERMISSIONS).insert(Java8.linkedMap(
                    "perm_key", clean,
                    "label", finalLabel,
                    "category", finalCat,
                    "description", finalDesc,
                    "is_custom", 1,
                    "created_at", now
                ));
            }
        } else {
            synchronized (MEM_LOCK) {
                MEM_PERMS.put(clean, Java8.linkedMap(
                    "key", clean,
                    "label", finalLabel,
                    "category", finalCat,
                    "description", finalDesc,
                    "isCustom", true,
                    "custom", true
                ));
            }
        }

        return Java8.linkedMap(
            "key", clean,
            "label", finalLabel,
            "category", finalCat,
            "description", finalDesc,
            "isCustom", true,
            "custom", true
        );
    }

    public static boolean deleteCustomPermission(String key) {
        String clean = normalizeKey(key);
        if (clean.isEmpty() || noTables()) return false;
        return change(() -> deletePermission(clean));
    }

    /** With a database that has none of these tables there is nothing to delete, and nothing to make them for. */
    private static boolean noTables() {
        if (!useDb()) return false;
        tablesSeen = null;
        return !hasTables();
    }

    private static boolean deletePermission(String clean) {
        boolean deleted;
        if (useDb()) {
            boolean existed = LynDb.table(TABLE_PERMISSIONS).where("perm_key", clean).exists();
            LynDb.table(TABLE_PERMISSIONS).where("perm_key", clean).delete();
            LynDb.table(TABLE_ROLE_PERMISSIONS).where("permission_key", clean).delete();
            deleted = existed;
        } else {
            synchronized (MEM_LOCK) {
                deleted = MEM_PERMS.remove(clean) != null;
                for (MemRole r : MEM_ROLES.values()) r.permissions.remove(clean);
            }
        }
        return deleted;
    }

    public static List<Map<String, Object>> listRoles() {
        if (useDb()) {
            if (!hasTables()) return Collections.emptyList();
            List<Map<String, Object>> roles = LynDb.table(TABLE_ROLES).orderBy("name", "ASC").get();
            List<Map<String, Object>> rpRows = LynDb.table(TABLE_ROLE_PERMISSIONS).get();
            List<Map<String, Object>> grRows = LynDb.hasTable(TABLE_GROUP_ROLES)
                ? LynDb.table(TABLE_GROUP_ROLES).get() : Collections.<Map<String, Object>>emptyList();

            Map<Integer, List<String>> permsByRole = new HashMap<>();
            for (Map<String, Object> rp : rpRows) {
                int rid = toInt(rp.get("role_id"));
                permsByRole.computeIfAbsent(rid, k -> new ArrayList<String>()).add(strVal(rp.get("permission_key")));
            }
            Map<Integer, Set<Integer>> groupsByRole = new HashMap<>();
            Set<Integer> groups = grRows.isEmpty() ? Collections.<Integer>emptySet() : idsOf(TABLE_GROUPS);
            for (Map<String, Object> gr : grRows) {
                if (!groups.contains(toInt(gr.get("group_id")))) continue; // of a group that is gone
                int rid = toInt(gr.get("role_id"));
                groupsByRole.computeIfAbsent(rid, k -> new LinkedHashSet<Integer>()).add(toInt(gr.get("group_id")));
            }

            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> r : roles) {
                int rid = toInt(r.get("id"));
                List<String> perms = normalizeList(permsByRole.get(rid));
                List<Integer> gids = new ArrayList<>(groupsByRole.getOrDefault(rid, Collections.<Integer>emptySet()));
                out.add(rolePayload(rid, strVal(r.get("slug")), strVal(r.get("name")),
                    strVal(r.get("description")), toBool(r.get("is_system"), false), perms, gids));
            }
            return out;
        }

        synchronized (MEM_LOCK) {
            Map<Integer, Set<Integer>> groupsByRole = new HashMap<>();
            for (MemGroup g : MEM_GROUPS.values()) {
                for (Integer rid : g.roleIds) {
                    groupsByRole.computeIfAbsent(rid, k -> new LinkedHashSet<Integer>()).add(g.id);
                }
            }
            List<MemRole> sorted = new ArrayList<>(MEM_ROLES.values());
            sorted.sort(Comparator.comparing(r -> r.name.toLowerCase(Locale.ROOT)));
            List<Map<String, Object>> out = new ArrayList<>();
            for (MemRole r : sorted) {
                List<String> perms = normalizeList(r.permissions);
                List<Integer> gids = new ArrayList<>(groupsByRole.getOrDefault(r.id, Collections.<Integer>emptySet()));
                out.add(rolePayload(r.id, r.slug, r.name, r.description, r.isSystem, perms, gids));
            }
            return out;
        }
    }

    private static Map<String, Object> rolePayload(int id, String slug, String name, String desc,
                                                   boolean isSystem, List<String> perms, List<Integer> gids) {
        return Java8.linkedMap(
            "id", id,
            "slug", slug,
            "name", name,
            "description", desc,
            "isSystem", isSystem,
            "permissions", perms,
            "permissionCount", perms.size(),
            "groupIds", gids,
            "groupCount", gids.size()
        );
    }

    public static Map<String, Object> getRole(int id) {
        for (Map<String, Object> r : listRoles()) {
            if (toInt(r.get("id")) == id) return r;
        }
        return null;
    }

    public static Map<String, Object> createRole(String name, String slug, String description, List<String> permissions) {
        return createRole(name, slug, description, permissions, false);
    }

    public static Map<String, Object> createRole(String name, String slug, String description,
                                                 List<String> permissions, boolean isSystem) {
        int id = change(() -> insertRole(name, slug, description, permissions, isSystem));
        return getRole(id);
    }

    private static int insertRole(String name, String slug, String description, List<String> permissions, boolean isSystem) {
        String cleanName = name == null ? "" : name.trim();
        if (cleanName.isEmpty()) throw new IllegalArgumentException("Role name is required.");
        String cleanSlug = slugify(slug != null && !slug.trim().isEmpty() ? slug : cleanName);
        String cleanDesc = description == null ? "" : description.trim();
        List<String> cleanPerms = normalizeList(permissions);

        int id;
        if (useDb()) {
            if (LynDb.table(TABLE_ROLES).where("slug", cleanSlug).first() != null) {
                throw new IllegalArgumentException("Role slug '" + cleanSlug + "' already exists.");
            }
            Long inserted = LynDb.table(TABLE_ROLES).insert(Java8.linkedMap(
                "slug", cleanSlug,
                "name", cleanName,
                "description", cleanDesc,
                "is_system", isSystem ? 1 : 0,
                "created_at", nowTs()
            ));
            if (inserted == null) {
                Map<String, Object> row = LynDb.table(TABLE_ROLES).where("slug", cleanSlug).first();
                id = row != null ? toInt(row.get("id")) : 0;
            } else {
                id = inserted.intValue();
            }
            if (!cleanPerms.isEmpty()) {
                putRolePermissions(id, cleanPerms);
            }
        } else {
            synchronized (MEM_LOCK) {
                for (MemRole existing : MEM_ROLES.values()) {
                    if (existing.slug.equals(cleanSlug)) {
                        throw new IllegalArgumentException("Role slug '" + cleanSlug + "' already exists.");
                    }
                }
                id = MEM_ROLE_SEQ.incrementAndGet();
                MemRole r = new MemRole(id, cleanSlug, cleanName, cleanDesc, isSystem);
                r.permissions.addAll(cleanPerms);
                MEM_ROLES.put(id, r);
            }
        }
        return id;
    }

    public static Map<String, Object> updateRole(int id, String name, String description,
                                                 List<String> permissions, String slug) {
        change(() -> { changeRole(id, name, description, permissions, slug); return null; });
        return getRole(id);
    }

    private static void changeRole(int id, String name, String description, List<String> permissions, String slug) {
        String cleanName = name == null ? "" : name.trim();
        if (cleanName.isEmpty()) throw new IllegalArgumentException("Role name is required.");
        String cleanDesc = description == null ? "" : description.trim();

        if (useDb()) {
            Map<String, Object> existing = LynDb.table(TABLE_ROLES).where("id", id).first();
            if (existing == null) throw new IllegalArgumentException("Role #" + id + " not found.");
            Map<String, Object> update = Java8.linkedMap(
                "name", cleanName,
                "description", cleanDesc,
                "updated_at", nowTs()
            );
            if (slug != null && !slug.trim().isEmpty()) {
                String cleanSlug = slugify(slug);
                Map<String, Object> clash = LynDb.table(TABLE_ROLES).where("slug", cleanSlug).first();
                if (clash != null && toInt(clash.get("id")) != id) {
                    throw new IllegalArgumentException("Role slug '" + cleanSlug + "' is already in use.");
                }
                update.put("slug", cleanSlug);
            }
            LynDb.table(TABLE_ROLES).where("id", id).update(update);
            if (permissions != null) putRolePermissions(id, permissions);
        } else {
            synchronized (MEM_LOCK) {
                MemRole r = MEM_ROLES.get(id);
                if (r == null) throw new IllegalArgumentException("Role #" + id + " not found.");
                if (slug != null && !slug.trim().isEmpty()) {
                    String cleanSlug = slugify(slug);
                    for (MemRole other : MEM_ROLES.values()) {
                        if (other.id != id && other.slug.equals(cleanSlug)) {
                            throw new IllegalArgumentException("Role slug '" + cleanSlug + "' is already in use.");
                        }
                    }
                    r.slug = cleanSlug;
                }
                r.name = cleanName;
                r.description = cleanDesc;
                if (permissions != null) {
                    r.permissions.clear();
                    r.permissions.addAll(normalizeList(permissions));
                }
            }
        }
    }

    public static List<String> setRolePermissions(int roleId, Collection<String> permissionKeys) {
        return change(() -> {
            existingRoles(Collections.singletonList(roleId));
            return putRolePermissions(roleId, permissionKeys);
        });
    }

    private static List<String> putRolePermissions(int roleId, Collection<String> permissionKeys) {
        List<String> clean = normalizeList(permissionKeys);
        if (useDb()) {
            LynDb.table(TABLE_ROLE_PERMISSIONS).where("role_id", roleId).delete();
            for (String k : clean) {
                LynDb.table(TABLE_ROLE_PERMISSIONS).insert(Java8.linkedMap(
                    "role_id", roleId,
                    "permission_key", k
                ));
            }
        } else {
            synchronized (MEM_LOCK) {
                MemRole r = MEM_ROLES.get(roleId);
                if (r != null) {
                    r.permissions.clear();
                    r.permissions.addAll(clean);
                }
            }
        }
        return clean;
    }

    public static boolean deleteRole(int id) { return !noTables() && change(() -> removeRole(id)); }

    private static boolean removeRole(int id) {
        boolean deleted;
        if (useDb()) {
            boolean existed = LynDb.table(TABLE_ROLES).where("id", id).exists();
            LynDb.table(TABLE_ROLE_PERMISSIONS).where("role_id", id).delete();
            LynDb.table(TABLE_GROUP_ROLES).where("role_id", id).delete();
            LynDb.table(TABLE_USER_ROLES).where("role_id", id).delete();
            LynDb.table(TABLE_ROLES).where("id", id).delete();
            deleted = existed;
        } else {
            synchronized (MEM_LOCK) {
                deleted = MEM_ROLES.remove(id) != null;
                for (MemGroup g : MEM_GROUPS.values()) g.roleIds.remove(id);
                for (Set<Integer> rs : MEM_USER_ROLES.values()) rs.remove(id);
            }
        }
        return deleted;
    }

    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> listUserGroups() {
        Map<Integer, Map<String, Object>> rolesById = new HashMap<>();
        for (Map<String, Object> r : listRoles()) {
            rolesById.put(toInt(r.get("id")), r);
        }

        if (useDb()) {
            if (!LynDb.hasTable(TABLE_GROUPS)) return Collections.emptyList();
            List<Map<String, Object>> groups = LynDb.table(TABLE_GROUPS).orderBy("name", "ASC").get();
            List<Map<String, Object>> grRows = LynDb.hasTable(TABLE_GROUP_ROLES)
                ? LynDb.table(TABLE_GROUP_ROLES).get() : Collections.<Map<String, Object>>emptyList();
            List<Map<String, Object>> gmRows = LynDb.hasTable(TABLE_GROUP_MEMBERS)
                ? LynDb.table(TABLE_GROUP_MEMBERS).get() : Collections.<Map<String, Object>>emptyList();

            Map<Integer, Set<Integer>> roleIdsByGroup = new HashMap<>();
            for (Map<String, Object> gr : grRows) {
                if (!rolesById.containsKey(toInt(gr.get("role_id")))) continue; // of a role that is gone
                roleIdsByGroup.computeIfAbsent(toInt(gr.get("group_id")), k -> new LinkedHashSet<Integer>())
                    .add(toInt(gr.get("role_id")));
            }
            Map<Integer, Set<String>> membersByGroup = new HashMap<>();
            for (Map<String, Object> gm : gmRows) {
                membersByGroup.computeIfAbsent(toInt(gm.get("group_id")), k -> new LinkedHashSet<String>())
                    .add(strVal(gm.get("user_id")));
            }

            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> g : groups) {
                int gid = toInt(g.get("id"));
                List<Integer> rids = new ArrayList<>(roleIdsByGroup.getOrDefault(gid, Collections.<Integer>emptySet()));
                List<String> mids = new ArrayList<>(membersByGroup.getOrDefault(gid, Collections.<String>emptySet()));
                out.add(groupPayload(gid, strVal(g.get("slug")), strVal(g.get("name")),
                    strVal(g.get("description")), rids, mids, rolesById));
            }
            return out;
        }

        synchronized (MEM_LOCK) {
            List<MemGroup> sorted = new ArrayList<>(MEM_GROUPS.values());
            sorted.sort(Comparator.comparing(g -> g.name.toLowerCase(Locale.ROOT)));
            List<Map<String, Object>> out = new ArrayList<>();
            for (MemGroup g : sorted) {
                out.add(groupPayload(g.id, g.slug, g.name, g.description,
                    new ArrayList<>(g.roleIds), new ArrayList<>(g.memberIds), rolesById));
            }
            return out;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> groupPayload(int id, String slug, String name, String desc,
                                                    List<Integer> rids, List<String> mids,
                                                    Map<Integer, Map<String, Object>> rolesById) {
        List<Map<String, Object>> roleObjs = new ArrayList<>();
        List<String> effectivePerms = new ArrayList<>();
        for (Integer rid : rids) {
            Map<String, Object> r = rolesById.get(rid);
            if (r != null) {
                roleObjs.add(Java8.linkedMap(
                    "id", r.get("id"),
                    "slug", r.get("slug"),
                    "name", r.get("name"),
                    "permissionCount", r.get("permissionCount")
                ));
                Object ps = r.get("permissions");
                if (ps instanceof Collection<?>) {
                    for (Object p : (Collection<?>) ps) effectivePerms.add(String.valueOf(p));
                }
            }
        }
        return Java8.linkedMap(
            "id", id,
            "slug", slug,
            "name", name,
            "description", desc,
            "roleIds", rids,
            "roles", roleObjs,
            "memberIds", mids,
            "memberCount", mids.size(),
            "effectivePermissions", normalizeList(effectivePerms)
        );
    }

    public static Map<String, Object> getUserGroup(int id) {
        for (Map<String, Object> g : listUserGroups()) {
            if (toInt(g.get("id")) == id) return g;
        }
        return null;
    }

    public static Map<String, Object> createUserGroup(String name, String slug, String description,
                                                      List<Integer> roleIds, List<?> memberIds) {
        int id = change(() -> insertGroup(name, slug, description, roleIds, memberIds));
        return getUserGroup(id);
    }

    private static int insertGroup(String name, String slug, String description, List<Integer> roleIds, List<?> memberIds) {
        String cleanName = name == null ? "" : name.trim();
        if (cleanName.isEmpty()) throw new IllegalArgumentException("User group name is required.");
        String cleanSlug = slugify(slug != null && !slug.trim().isEmpty() ? slug : cleanName);
        String cleanDesc = description == null ? "" : description.trim();
        List<Integer> roles = existingRoles(roleIds);

        int id;
        if (useDb()) {
            if (LynDb.table(TABLE_GROUPS).where("slug", cleanSlug).first() != null) {
                throw new IllegalArgumentException("User group slug '" + cleanSlug + "' already exists.");
            }
            Long inserted = LynDb.table(TABLE_GROUPS).insert(Java8.linkedMap(
                "slug", cleanSlug,
                "name", cleanName,
                "description", cleanDesc,
                "created_at", nowTs()
            ));
            if (inserted == null) {
                Map<String, Object> row = LynDb.table(TABLE_GROUPS).where("slug", cleanSlug).first();
                id = row != null ? toInt(row.get("id")) : 0;
            } else {
                id = inserted.intValue();
            }
            putGroupRoles(id, roles);
            putGroupMembers(id, memberIds);
        } else {
            synchronized (MEM_LOCK) {
                for (MemGroup existing : MEM_GROUPS.values()) {
                    if (existing.slug.equals(cleanSlug)) {
                        throw new IllegalArgumentException("User group slug '" + cleanSlug + "' already exists.");
                    }
                }
                id = MEM_GROUP_SEQ.incrementAndGet();
                MemGroup g = new MemGroup(id, cleanSlug, cleanName, cleanDesc);
                MEM_GROUPS.put(id, g);
                g.roleIds.addAll(roles);
                if (memberIds != null) {
                    for (Object mid : memberIds) {
                        String s = mid == null ? "" : String.valueOf(mid).trim();
                        if (!s.isEmpty()) g.memberIds.add(s);
                    }
                }
            }
        }
        return id;
    }

    public static Map<String, Object> updateUserGroup(int id, String name, String description,
                                                      List<Integer> roleIds, List<?> memberIds, String slug) {
        change(() -> { changeGroup(id, name, description, roleIds, memberIds, slug); return null; });
        return getUserGroup(id);
    }

    private static void changeGroup(int id, String name, String description, List<Integer> roleIds, List<?> memberIds, String slug) {
        String cleanName = name == null ? "" : name.trim();
        if (cleanName.isEmpty()) throw new IllegalArgumentException("User group name is required.");
        String cleanDesc = description == null ? "" : description.trim();
        requireGroup(id);
        List<Integer> roles = existingRoles(roleIds);

        if (useDb()) {
            Map<String, Object> update = Java8.linkedMap(
                "name", cleanName,
                "description", cleanDesc,
                "updated_at", nowTs()
            );
            if (slug != null && !slug.trim().isEmpty()) {
                String cleanSlug = slugify(slug);
                Map<String, Object> clash = LynDb.table(TABLE_GROUPS).where("slug", cleanSlug).first();
                if (clash != null && toInt(clash.get("id")) != id) {
                    throw new IllegalArgumentException("User group slug '" + cleanSlug + "' is already in use.");
                }
                update.put("slug", cleanSlug);
            }
            LynDb.table(TABLE_GROUPS).where("id", id).update(update);
            if (roleIds != null) putGroupRoles(id, roles);
            if (memberIds != null) putGroupMembers(id, memberIds);
        } else {
            synchronized (MEM_LOCK) {
                MemGroup g = MEM_GROUPS.get(id);
                if (slug != null && !slug.trim().isEmpty()) {
                    String cleanSlug = slugify(slug);
                    for (MemGroup other : MEM_GROUPS.values()) {
                        if (other.id != id && other.slug.equals(cleanSlug)) {
                            throw new IllegalArgumentException("User group slug '" + cleanSlug + "' is already in use.");
                        }
                    }
                    g.slug = cleanSlug;
                }
                g.name = cleanName;
                g.description = cleanDesc;
                if (roleIds != null) {
                    g.roleIds.clear();
                    g.roleIds.addAll(roles);
                }
                if (memberIds != null) {
                    g.memberIds.clear();
                    for (Object mid : memberIds) {
                        String s = mid == null ? "" : String.valueOf(mid).trim();
                        if (!s.isEmpty()) g.memberIds.add(s);
                    }
                }
            }
        }
    }

    public static List<Integer> setGroupRoles(int groupId, Collection<Integer> roleIds) {
        return change(() -> {
            requireGroup(groupId);
            return putGroupRoles(groupId, existingRoles(roleIds));
        });
    }

    private static List<Integer> putGroupRoles(int groupId, List<Integer> clean) {
        if (useDb()) {
            LynDb.table(TABLE_GROUP_ROLES).where("group_id", groupId).delete();
            for (Integer rid : clean) {
                LynDb.table(TABLE_GROUP_ROLES).insert(Java8.linkedMap("group_id", groupId, "role_id", rid));
            }
        } else {
            synchronized (MEM_LOCK) {
                MemGroup g = MEM_GROUPS.get(groupId);
                if (g != null) {
                    g.roleIds.clear();
                    g.roleIds.addAll(clean);
                }
            }
        }
        return new ArrayList<>(clean);
    }

    public static List<String> setGroupMembers(int groupId, Collection<?> memberIds) {
        return change(() -> {
            requireGroup(groupId);
            return putGroupMembers(groupId, memberIds);
        });
    }

    private static List<String> putGroupMembers(int groupId, Collection<?> memberIds) {
        Set<String> clean = new LinkedHashSet<>();
        if (memberIds != null) {
            for (Object v : memberIds) {
                String s = v == null ? "" : String.valueOf(v).trim();
                if (!s.isEmpty()) clean.add(s);
            }
        }
        if (useDb()) {
            LynDb.table(TABLE_GROUP_MEMBERS).where("group_id", groupId).delete();
            for (String uid : clean) {
                LynDb.table(TABLE_GROUP_MEMBERS).insert(Java8.linkedMap("group_id", groupId, "user_id", uid));
            }
        } else {
            synchronized (MEM_LOCK) {
                MemGroup g = MEM_GROUPS.get(groupId);
                if (g != null) {
                    g.memberIds.clear();
                    g.memberIds.addAll(clean);
                }
            }
        }
        return new ArrayList<>(clean);
    }

    public static boolean deleteUserGroup(int id) { return !noTables() && change(() -> removeGroup(id)); }

    private static boolean removeGroup(int id) {
        boolean deleted;
        if (useDb()) {
            boolean existed = LynDb.table(TABLE_GROUPS).where("id", id).exists();
            LynDb.table(TABLE_GROUP_ROLES).where("group_id", id).delete();
            LynDb.table(TABLE_GROUP_MEMBERS).where("group_id", id).delete();
            LynDb.table(TABLE_GROUPS).where("id", id).delete();
            deleted = existed;
        } else {
            synchronized (MEM_LOCK) {
                deleted = MEM_GROUPS.remove(id) != null;
            }
        }
        return deleted;
    }

    public static List<Integer> setUserRoles(Object userId, Collection<Integer> roleIds) {
        String uidStr = userId == null ? "" : String.valueOf(userId).trim();
        if (uidStr.isEmpty()) return Collections.emptyList();
        return change(() -> putUserRoles(uidStr, existingRoles(roleIds)));
    }

    private static List<Integer> putUserRoles(String uidStr, List<Integer> clean) {
        if (useDb()) {
            LynDb.table(TABLE_USER_ROLES).where("user_id", uidStr).delete();
            for (Integer rid : clean) {
                LynDb.table(TABLE_USER_ROLES).insert(Java8.linkedMap("user_id", uidStr, "role_id", rid));
            }
        } else {
            synchronized (MEM_LOCK) {
                MEM_USER_ROLES.put(uidStr, new LinkedHashSet<>(clean));
            }
        }
        return new ArrayList<>(clean);
    }

    /** The account with this id, without its password: from the users table, or the registered accounts. Null without one. */
    public static Map<String, Object> findAccount(Object userId) {
        return userId == null || String.valueOf(userId).trim().isEmpty() ? null : LynAuth.account(userId, null);
    }

    /**
     * What a user may do and why: their roles (each with where it comes from), groups and permission objects. An id that
     * has no account ({@link #findAccount}) is looked up all the same: a role or group may still name it.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> inspectUser(Object userId) {
        String uidStr = userId == null ? "" : String.valueOf(userId).trim();
        Map<String, Object> user = findAccount(userId);
        if (user == null) user = Java8.linkedMap(LynAuth.idColumn(), userId);

        List<Map<String, Object>> groups = new ArrayList<>();
        Map<Integer, List<String>> roleSources = new LinkedHashMap<>();
        Map<Integer, Map<String, Object>> allRoles = new LinkedHashMap<>();
        for (Map<String, Object> r : listRoles()) {
            allRoles.put(toInt(r.get("id")), r);
        }

        for (Map<String, Object> g : listUserGroups()) {
            List<String> memberIds = (List<String>) g.get("memberIds");
            if (memberIds != null && memberIds.contains(uidStr)) {
                groups.add(Java8.linkedMap("id", g.get("id"), "slug", g.get("slug"), "name", g.get("name")));
                List<Integer> rids = (List<Integer>) g.get("roleIds");
                if (rids != null) {
                    for (Integer rid : rids) {
                        roleSources.computeIfAbsent(rid, k -> new ArrayList<String>())
                            .add("group: " + strVal(g.get("name")));
                    }
                }
            }
        }

        if (useDb()) {
            if (LynDb.hasTable(TABLE_USER_ROLES)) {
                for (Map<String, Object> ur : LynDb.table(TABLE_USER_ROLES).where("user_id", uidStr).get()) {
                    roleSources.computeIfAbsent(toInt(ur.get("role_id")), k -> new ArrayList<String>())
                        .add("direct assignment");
                }
            }
        } else {
            synchronized (MEM_LOCK) {
                Set<Integer> direct = MEM_USER_ROLES.get(uidStr);
                if (direct != null) {
                    for (Integer rid : direct) {
                        roleSources.computeIfAbsent(rid, k -> new ArrayList<String>()).add("direct assignment");
                    }
                }
            }
        }

        String directSlug = strVal(user.get("role")).trim().toLowerCase(Locale.ROOT);
        if (!directSlug.isEmpty()) {
            for (Map.Entry<Integer, Map<String, Object>> e : allRoles.entrySet()) {
                if (strVal(e.getValue().get("slug")).toLowerCase(Locale.ROOT).equals(directSlug)) {
                    roleSources.computeIfAbsent(e.getKey(), k -> new ArrayList<String>())
                        .add("user.role (" + directSlug + ")");
                }
            }
        }

        List<Map<String, Object>> effectiveRoles = new ArrayList<>();
        for (Map.Entry<Integer, List<String>> e : roleSources.entrySet()) {
            Map<String, Object> r = allRoles.get(e.getKey());
            if (r != null) {
                List<String> uniqSources = new ArrayList<>(new LinkedHashSet<>(e.getValue()));
                effectiveRoles.add(Java8.linkedMap(
                    "id", e.getKey(),
                    "slug", r.get("slug"),
                    "name", r.get("name"),
                    "sources", uniqSources,
                    "permissions", r.get("permissions")
                ));
            }
        }

        // Who it is, and nothing else from the row: a users table also holds tokens, TOTP secrets, addresses...
        Map<String, Object> shown = new LinkedHashMap<>();
        for (String col : new String[] { LynAuth.idColumn(), "id", "name", "email", "username", "role", "permissions" }) {
            if (user.containsKey(col)) shown.put(col, user.get(col));
        }
        return Java8.linkedMap(
            "user", shown,
            "groups", groups,
            "roles", effectiveRoles,
            "permissions", effectivePermissions(user)
        );
    }

    // -------------------------------------------------------------------------
    // Internals & Key Helpers

    private static List<Integer> dbUserRoleIds(Object user) {
        Set<Integer> roleIds = new LinkedHashSet<>();
        String uidStr = extractUserId(user);
        String roleSlug = extractUserRoleSlug(user);

        if (!uidStr.isEmpty()) {
            if (LynDb.hasTable(TABLE_GROUP_MEMBERS) && LynDb.hasTable(TABLE_GROUP_ROLES)) {
                List<Map<String, Object>> gmRows = LynDb.table(TABLE_GROUP_MEMBERS).where("user_id", uidStr).get();
                List<Integer> groupIds = new ArrayList<>();
                for (Map<String, Object> gm : gmRows) groupIds.add(toInt(gm.get("group_id")));
                if (!groupIds.isEmpty()) groupIds.retainAll(idsOf(TABLE_GROUPS)); // not those of a group that is gone
                if (!groupIds.isEmpty()) {
                    for (Map<String, Object> gr : LynDb.table(TABLE_GROUP_ROLES).where("group_id", "IN", groupIds).get()) {
                        roleIds.add(toInt(gr.get("role_id")));
                    }
                }
            }
            if (LynDb.hasTable(TABLE_USER_ROLES)) {
                for (Map<String, Object> ur : LynDb.table(TABLE_USER_ROLES).where("user_id", uidStr).get()) {
                    roleIds.add(toInt(ur.get("role_id")));
                }
            }
        }

        if (!roleSlug.isEmpty() && LynDb.hasTable(TABLE_ROLES)) {
            Map<String, Object> row = LynDb.table(TABLE_ROLES).where("slug", roleSlug).first();
            if (row != null) roleIds.add(toInt(row.get("id")));
        }
        if (!roleIds.isEmpty()) roleIds.retainAll(idsOf(TABLE_ROLES));
        return new ArrayList<>(roleIds);
    }

    private static Set<Integer> memUserRoleIds(Object user) {
        Set<Integer> roleIds = new LinkedHashSet<>();
        String uidStr = extractUserId(user);
        String roleSlug = extractUserRoleSlug(user);

        if (!uidStr.isEmpty()) {
            for (MemGroup g : MEM_GROUPS.values()) {
                if (g.memberIds.contains(uidStr)) {
                    roleIds.addAll(g.roleIds);
                }
            }
            Set<Integer> direct = MEM_USER_ROLES.get(uidStr);
            if (direct != null) roleIds.addAll(direct);
        }
        if (!roleSlug.isEmpty()) {
            for (MemRole r : MEM_ROLES.values()) {
                if (r.slug.equalsIgnoreCase(roleSlug)) roleIds.add(r.id);
            }
        }
        return roleIds;
    }

    private static String extractUserId(Object user) {
        if (user instanceof Map<?, ?> && ((Map<?, ?>) user).containsKey(LynAuth.idColumn())) {
            Object id = LynAuth.idOf((Map<?, ?>) user);
            return id == null ? "" : String.valueOf(id).trim();
        }
        Object uid = extractField(user, LynAuth.idColumn());
        if (uid == null) uid = extractField(user, "id");
        if (uid == null) uid = extractField(user, "uid");
        if (uid == null) uid = extractField(user, "sub");
        return uid == null ? "" : String.valueOf(uid).trim();
    }

    private static String extractUserRoleSlug(Object user) {
        Object r = extractField(user, "role");
        return r == null ? "" : String.valueOf(r).trim().toLowerCase(Locale.ROOT);
    }

    private static Object extractField(Object target, String name) {
        if (target == null || name == null) return null;
        if (target instanceof Map<?, ?>) {
            return ((Map<?, ?>) target).get(name);
        }
        try {
            Method m = target.getClass().getMethod(name);
            return m.invoke(target);
        } catch (Exception ignored) {}
        try {
            String getter = "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
            Method m = target.getClass().getMethod(getter);
            return m.invoke(target);
        } catch (Exception ignored) {}
        try {
            Field f = target.getClass().getField(name);
            return f.get(target);
        } catch (Exception ignored) {}
        return null;
    }

    private static String userCacheKey(Object user, Object inlinePerms) {
        String uid = extractUserId(user);
        if (uid.isEmpty()) return null;
        String role = extractUserRoleSlug(user);
        StringBuilder key = new StringBuilder("u").append(uid.length()).append(':').append(uid)
            .append("|r").append(role.length()).append(':').append(role);
        if (inlinePerms instanceof Collection<?> && !((Collection<?>) inlinePerms).isEmpty()) {
            for (Object p : (Collection<?>) inlinePerms) {
                String k = normalizeKey(String.valueOf(p));
                key.append("|p").append(k.length()).append(':').append(k);
            }
        }
        return key.toString();
    }

    /** True when {@code user} holds everything {@code grantedKey} gives (a key or a wildcard such as "tasks.*" or "*"). */
    public static boolean covers(Object user, String grantedKey) {
        for (String own : effectivePermissions(user)) if (matches(own, grantedKey)) return true;
        return false;
    }

    /** The slug a role gets from a name or an explicit slug. */
    public static String roleSlug(String slugOrName) { return slugify(slugOrName); }

    public static boolean matches(String granted, String needed) {
        String g = normalizeKey(granted);
        String n = normalizeKey(needed);
        if (g.isEmpty() || n.isEmpty()) return false;
        if ("*".equals(g) || g.equals(n)) return true;
        if (g.endsWith(".*")) {
            return n.startsWith(g.substring(0, g.length() - 1));
        }
        if (g.endsWith(":*")) {
            return n.startsWith(g.substring(0, g.length() - 1));
        }
        return false;
    }

    public static List<String> splitKeys(String raw) {
        if (raw == null || raw.trim().isEmpty()) return Collections.emptyList();
        Set<String> out = new LinkedHashSet<>();
        for (String part : raw.split("[|,]+")) {
            String clean = normalizeKey(part);
            if (!clean.isEmpty()) out.add(clean);
        }
        return new ArrayList<>(out);
    }

    public static String normalizeKey(String key) {
        return key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
    }

    private static List<String> normalizeList(Collection<String> list) {
        if (list == null || list.isEmpty()) return Collections.emptyList();
        Set<String> set = new TreeSet<>();
        for (String s : list) {
            String k = normalizeKey(s);
            if (!k.isEmpty()) set.add(k);
        }
        return new ArrayList<>(set);
    }

    public static String categoryOf(String key) {
        if ("*".equals(key)) return "System";
        if (key == null) return "General";
        for (char sep : new char[] { '.', ':' }) {
            int pos = key.indexOf(sep);
            if (pos > 0) return humanizeWord(key.substring(0, pos));
        }
        return "General";
    }

    public static String humanizeKey(String key) {
        if ("*".equals(key)) return "Full Access (All Permissions)";
        if (key == null || key.isEmpty()) return "";
        String[] parts = key.split("[.:]+");
        List<String> words = new ArrayList<>();
        for (String p : parts) words.add(humanizeWord(p));
        return String.join(" \u2014 ", words);
    }

    private static String humanizeWord(String w) {
        if (w == null) return "";
        String clean = w.replaceAll("([a-z])([A-Z])", "$1 $2").replace('_', ' ').replace('-', ' ').trim();
        if (clean.isEmpty()) return "";
        String[] toks = clean.split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < toks.length; i++) {
            if (i > 0) sb.append(' ');
            String t = toks[i].toLowerCase(Locale.ROOT);
            sb.append(Character.toUpperCase(t.charAt(0))).append(t.substring(1));
        }
        return sb.toString();
    }

    private static String slugify(String text) {
        String s = text == null ? "" : text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", "");
        return s.isEmpty() ? "custom" : s;
    }

    private static List<Path> collectLynjFiles(LynProject project) {
        Set<Path> out = new TreeSet<>();
        out.addAll(project.compiledFiles().keySet());
        out.addAll(project.files());
        return new ArrayList<>(out);
    }

    private static String relDisplay(LynProject project, Path absPath) {
        Path norm = absPath.toAbsolutePath().normalize();
        Path root = project.config().root;
        return (root != null && norm.startsWith(root) ? root.relativize(norm) : norm).toString().replace('\\', '/');
    }

    private static final class MethodLoc {
        final String name;
        final int line;
        MethodLoc(String name, int line) { this.name = name; this.line = line; }
    }

    private static List<MethodLoc> mapMethodLines(String code) {
        List<MethodLoc> out = new ArrayList<>();
        Matcher m = METHOD_DECL_RE.matcher(code);
        while (m.find()) {
            out.add(new MethodLoc(m.group(1), countLines(code, m.start(1)) + 1));
        }
        return out;
    }

    private static String enclosingMethodAtLine(List<MethodLoc> fnMap, int line) {
        String current = "";
        for (MethodLoc fn : fnMap) {
            if (fn.line <= line) current = fn.name;
            else break;
        }
        return current;
    }

    private static boolean isInsideJsxReturn(String code, int offset) {
        String prefix = code.substring(0, Math.min(offset, code.length()));
        int lastReturn = prefix.lastIndexOf("return");
        if (lastReturn < 0) return false;
        return RETURN_JSX_RE.matcher(prefix.substring(lastReturn)).find();
    }

    private static int countLines(String s, int upTo) {
        int n = 0;
        int lim = Math.min(upTo, s.length());
        for (int i = 0; i < lim; i++) if (s.charAt(i) == '\n') n++;
        return n;
    }

    private static String nowTs() {
        return TS_FMT.format(Instant.now());
    }

    private static String strVal(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private static int toInt(Object v) {
        if (v instanceof Number) return ((Number) v).intValue();
        try { return Integer.parseInt(String.valueOf(v).trim()); } catch (Exception e) { return 0; }
    }

    private static boolean toBool(Object v, boolean def) {
        if (v == null) return def;
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        if (v instanceof Number) return ((Number) v).intValue() != 0;
        String s = String.valueOf(v).trim().toLowerCase(Locale.ROOT);
        if ("true".equals(s) || "1".equals(s) || "yes".equals(s)) return true;
        if ("false".equals(s) || "0".equals(s) || "no".equals(s)) return false;
        return def;
    }
}
