package dev.lyn.auth;

import dev.lyn.LynErrors.HttpError;
import dev.lyn.Permissions;
import dev.lyn.db.LynDb;
import dev.lyn.json.LynJson;
import dev.lyn.runtime.ComponentContext;

import javax.crypto.*;
import javax.crypto.spec.*;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Zero-dependency JCA security primitives: PBKDF2WithHmacSHA256 password hashing,
 * HMAC-SHA256 signed stateless sessions, constant-time CSRF verification, and OAuth 2.0 PKCE (Java 8+).
 */
public final class LynAuth {
    public static final class PkcePair {
        private final String verifier, challenge, method;
        public PkcePair(String verifier, String challenge, String method) {
            this.verifier = verifier; this.challenge = challenge; this.method = method;
        }
        public String verifier() { return verifier; }
        public String challenge() { return challenge; }
        public String method() { return method; }
    }

    private static final SecureRandom RNG = new SecureRandom();
    private static volatile String SECRET;

    private static volatile String tableName = "users";
    private static volatile String idColumn = "id";
    private static volatile String passwordColumn = "password";
    private static volatile String emailColumn = "email";
    private static volatile String loginRedirectPath = "/login";
    private static volatile Supplier<Object> currentUserResolver;
    private static volatile Supplier<List<Map<String, Object>>> accountsResolver;
    private static final Map<String, Predicate<Object>> GATES = new ConcurrentHashMap<>();
    private static final List<Map<String, Object>> REGISTERED_USERS = Collections.synchronizedList(new ArrayList<Map<String, Object>>());
    private static final ThreadLocal<Object> CURRENT_USER = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> HAS_OVERRIDE = new ThreadLocal<>();

    private LynAuth() {}

    // -------------------------------------------------------------------------
    // User Session, Gates, RBAC Fallback & Accounts Configuration

    public static void configure(String table, String idCol, String pwCol, String loginRedirect,
                                 Supplier<Object> userResolver, Supplier<List<Map<String, Object>>> accounts) {
        if (table != null && !table.trim().isEmpty()) tableName = table.trim();
        if (idCol != null && !idCol.trim().isEmpty()) idColumn = idCol.trim();
        if (pwCol != null && !pwCol.trim().isEmpty()) passwordColumn = pwCol.trim();
        if (loginRedirect != null && !loginRedirect.trim().isEmpty()) loginRedirectPath = loginRedirect.trim();
        if (userResolver != null) currentUserResolver = userResolver;
        if (accounts != null) accountsResolver = accounts;
        clearCache();
    }

    public static void setCurrentUserResolver(Supplier<Object> resolver) {
        currentUserResolver = resolver;
        clearCache();
    }

    public static void setAccountsResolver(Supplier<List<Map<String, Object>>> resolver) {
        accountsResolver = resolver;
    }

    public static void setTableConfig(String table, String idCol, String pwCol) {
        if (table != null && !table.trim().isEmpty()) tableName = table.trim();
        if (idCol != null && !idCol.trim().isEmpty()) idColumn = idCol.trim();
        if (pwCol != null && !pwCol.trim().isEmpty()) passwordColumn = pwCol.trim();
    }

    public static void setLoginRedirect(String path) {
        if (path != null && !path.trim().isEmpty()) loginRedirectPath = path.trim();
    }

    public static String tableName() { return tableName; }
    public static String idColumn() { return idColumn; }

    /**
     * An account's id: what its row has in {@link #idColumn}. Only a row without that column is known by its "id": where
     * it has both, "id" may be another account's.
     */
    public static Object idOf(Map<?, ?> account) { return account.containsKey(idColumn) ? account.get(idColumn) : account.get("id"); }
    public static String passwordColumn() { return passwordColumn; }
    public static String emailColumn() { return emailColumn; }
    /** The column attempt() looks a user up by (default "email"). */
    public static void setEmailColumn(String col) { if (col != null && !col.trim().isEmpty()) emailColumn = col.trim(); }

    // -------------------------------------------------------------------------
    // Sign-in: attempt(), the session cookie, API tokens

    /** The cookie startSession() sets and sessionMiddleware(null) reads. */
    public static final String SESSION_COOKIE = "lyn_session";
    /** The purpose of API tokens (issueApiToken), read from Authorization: Bearer by sessionMiddleware. */
    public static final String PURPOSE_API = "api";
    private static volatile String timingHash;

    /**
     * Checks an email and password against the users table (tableName/emailColumn/passwordColumn, when LynDb has the
     * table) or the registered users. On success the user (password removed) is signed in for this request and
     * returned; otherwise null. An unknown email costs as much time as a wrong password. A hash made with fewer
     * iterations than today's is replaced in the table.
     */
    public static Map<String, Object> attempt(String email, String password) {
        if (email == null || password == null || email.isEmpty() || email.length() > 320) return null;
        Map<String, Object> row = null;
        boolean fromDb = LynDb.hasConnection() && LynDb.hasTable(tableName);
        if (fromDb) {
            row = LynDb.table(tableName).where(emailColumn, email).first();
        } else {
            for (Map<String, Object> u : registeredUsersRaw()) {
                if (email.equalsIgnoreCase(String.valueOf(u.get(emailColumn)))) { row = u; break; }
            }
        }
        Object stored = row == null ? null : row.get(passwordColumn);
        if (stored == null) {
            verifyPassword(password, timingHash()); // same cost as a real check
            return null;
        }
        if (!verifyPassword(password, String.valueOf(stored))) return null;
        if (fromDb && needsRehash(String.valueOf(stored)) && row.get(idColumn) != null) {
            LynDb.table(tableName).where(idColumn, row.get(idColumn)).update(Collections.<String, Object>singletonMap(passwordColumn, hashPassword(password)));
        }
        Map<String, Object> user = stripPassword(row);
        login(user);
        return user;
    }

    private static String timingHash() {
        String h = timingHash;
        if (h == null) {
            synchronized (LynAuth.class) {
                if (timingHash == null) timingHash = hashPassword("lyn-timing-guard-" + System.nanoTime());
                h = timingHash;
            }
        }
        return h;
    }

    /**
     * Signs user in on the browser: res gets the session cookie (SESSION_COOKIE, HttpOnly, SameSite=Lax, Secure over
     * HTTPS) holding the user without its password, valid 7 days unless ttlSeconds says otherwise.
     */
    public static dev.lyn.http.LynResponse startSession(dev.lyn.http.LynResponse res, Map<String, Object> user, dev.lyn.http.LynRequest req) {
        return startSession(res, user, 7 * 86400L, req != null && req.secure);
    }

    public static dev.lyn.http.LynResponse startSession(dev.lyn.http.LynResponse res, Map<String, Object> user, long ttlSeconds, boolean secure) {
        dev.lyn.studio.Impersonation.end(dev.lyn.runtime.Page.request()); // Studio's "sign in as" ends with a real sign-in
        res.headers.put("Set-Cookie", sessionCookie(SESSION_COOKIE, encodeSession(stripPassword(user), ttlSeconds), ttlSeconds, secure));
        return res;
    }

    /** Ends the browser's session: revokes the token it sent, and res clears the cookie. */
    public static dev.lyn.http.LynResponse endSession(dev.lyn.http.LynResponse res, dev.lyn.http.LynRequest req) {
        String cookie = req == null ? null : req.header("cookie");
        if (cookie != null) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?:^|;\\s*)" + SESSION_COOKIE + "=([^;]+)").matcher(cookie);
            if (m.find()) revokeToken(m.group(1));
        }
        dev.lyn.studio.Impersonation.end(req);
        logout();
        res.headers.put("Set-Cookie", clearSessionCookie(SESSION_COOKIE, req != null && req.secure));
        return res;
    }

    /** A token for API clients: sent as Authorization: Bearer, sessionMiddleware signs its user in. */
    public static String issueApiToken(Map<String, Object> user, long ttlSeconds) {
        return signToken(PURPOSE_API, stripPassword(user), ttlSeconds);
    }
    public static String loginRedirect() { return loginRedirectPath; }

    /** Registers in-memory user accounts (useful when no SQL DB is attached, e.g. demos/tests). */
    public static void registerUsers(List<Map<String, Object>> users) {
        synchronized (REGISTERED_USERS) {
            REGISTERED_USERS.clear();
            if (users != null) {
                for (Map<String, Object> u : users) {
                    if (u != null) REGISTERED_USERS.add(new LinkedHashMap<>(u));
                }
            }
        }
    }

    public static List<Map<String, Object>> registeredUsersRaw() {
        synchronized (REGISTERED_USERS) {
            List<Map<String, Object>> copy = new ArrayList<>(REGISTERED_USERS.size());
            for (Map<String, Object> u : REGISTERED_USERS) copy.add(new LinkedHashMap<>(u));
            return copy;
        }
    }

    public static void login(Object user) {
        CURRENT_USER.set(user);
        HAS_OVERRIDE.set(Boolean.TRUE);
        Permissions.clearCache();
    }

    public static void logout() {
        CURRENT_USER.remove();
        HAS_OVERRIDE.remove();
        Permissions.clearCache();
    }

    /**
     * Called by LynApp around every request: the returned action puts this thread's login state back to what it was,
     * so a login() in a page, endpoint or middleware ends with its own request (a session cookie is what carries a
     * sign-in to the next one).
     */
    public static Runnable beginRequest() {
        final Object prevUser = CURRENT_USER.get();
        final Boolean prevHas = HAS_OVERRIDE.get();
        return () -> {
            if (Boolean.TRUE.equals(prevHas)) {
                CURRENT_USER.set(prevUser);
                HAS_OVERRIDE.set(Boolean.TRUE);
            } else {
                CURRENT_USER.remove();
                HAS_OVERRIDE.remove();
            }
        };
    }

    public static <T> T withUser(Object user, Supplier<T> action) {
        Object prevUser = CURRENT_USER.get();
        Boolean prevHas = HAS_OVERRIDE.get();
        CURRENT_USER.set(user);
        HAS_OVERRIDE.set(Boolean.TRUE);
        try {
            return action.get();
        } finally {
            if (Boolean.TRUE.equals(prevHas)) {
                CURRENT_USER.set(prevUser);
                HAS_OVERRIDE.set(Boolean.TRUE);
            } else {
                CURRENT_USER.remove();
                HAS_OVERRIDE.remove();
            }
        }
    }

    public static Object user() {
        if (Boolean.TRUE.equals(HAS_OVERRIDE.get())) {
            return CURRENT_USER.get();
        }
        ComponentContext ctx = ComponentContext.current();
        if (ctx != null && ctx.user() != null) {
            return ctx.user();
        }
        Supplier<Object> resolver = currentUserResolver;
        if (resolver != null) {
            return resolver.get();
        }
        return null;
    }

    public static boolean check() { return user() != null; }
    public static boolean guest() { return user() == null; }

    /** Whether Studio's "sign in as" put another user in this request's place. */
    public static boolean isImpersonating() {
        dev.lyn.http.LynRequest req = dev.lyn.runtime.Page.request();
        return req != null && req.impersonated != null;
    }

    /** The id of the user who acts as another one ({@link #isImpersonating}); null when they weren't signed in. */
    public static Object impersonatorId() { return dev.lyn.studio.Impersonation.impersonatorId(dev.lyn.runtime.Page.request()); }

    public static void defineGate(String ability, Predicate<Object> gate) {
        if (ability == null || ability.trim().isEmpty()) throw new IllegalArgumentException("Gate ability cannot be empty");
        if (gate == null) GATES.remove(ability.trim());
        else GATES.put(ability.trim(), gate);
    }

    public static boolean hasGate(String ability) {
        return ability != null && GATES.containsKey(ability.trim());
    }

    /**
     * Checks whether the active user satisfies an ability gate.
     * Falls back seamlessly to Permissions.allowed(ability, user) when no explicit gate is registered.
     */
    public static boolean can(String ability) {
        return can(ability, user());
    }

    public static boolean can(String ability, Object targetUser) {
        if (ability == null || ability.trim().isEmpty()) return false;
        if (targetUser == null) return false;
        Predicate<Object> gate = GATES.get(ability.trim());
        if (gate != null) {
            return gate.test(targetUser);
        }
        return Permissions.allowed(ability, targetUser);
    }

    public static void authorize(String ability) {
        Object u = user();
        if (u == null) throw new HttpError("Unauthenticated", 401);
        if (ability != null && !ability.trim().isEmpty() && !can(ability, u)) {
            throw new HttpError("Forbidden", 403);
        }
    }

    /**
     * Lists sanitized user accounts (no password columns) from accountsResolver, DB users table, or registeredUsers.
     * Throws when the database can't be read.
     */
    public static List<Map<String, Object>> impersonatableAccounts(int limit) {
        int cap = limit <= 0 ? 50 : limit;
        List<Map<String, Object>> raw = null;
        Supplier<List<Map<String, Object>>> ar = accountsResolver;
        if (ar != null) {
            raw = ar.get();
        } else if (LynDb.hasConnection() && LynDb.hasTable(tableName)) {
            raw = LynDb.table(tableName).limit(cap).get();
        }
        if ((raw == null || raw.isEmpty()) && !REGISTERED_USERS.isEmpty()) {
            raw = registeredUsersRaw();
        }
        if (raw == null) return Collections.emptyList();
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < raw.size() && i < cap; i++) {
            out.add(stripPassword(raw.get(i)));
        }
        return out;
    }

    /** The accounts with one of these roles (any case), without their passwords: asked for by role, so that customers in front of them don't hide them. */
    public static List<Map<String, Object>> accountsWithRole(Collection<String> roles, int limit) {
        List<Map<String, Object>> rows = new ArrayList<>(impersonatableAccounts(accountsResolver == null ? limit : Integer.MAX_VALUE));
        if (accountsResolver == null && LynDb.hasConnection() && LynDb.hasTable(tableName)
            && LynDb.connection().columnDetails(tableName).stream().anyMatch(c -> "role".equals(c.get("name")))) {
            Set<Object> written = new LinkedHashSet<>();
            for (String r : roles) Collections.addAll(written, r, r.toUpperCase(Locale.ROOT), Character.toUpperCase(r.charAt(0)) + r.substring(1));
            for (Map<String, Object> row : LynDb.table(tableName).whereIn("role", written).limit(limit).get()) rows.add(stripPassword(row));
        }
        Map<String, Map<String, Object>> found = new LinkedHashMap<>();
        for (Map<String, Object> a : rows) {
            boolean one = a.get("role") != null && roles.contains(String.valueOf(a.get("role")).trim().toLowerCase(Locale.ROOT));
            if (one && found.size() < limit) found.putIfAbsent(String.valueOf(idOf(a)), a);
        }
        return new ArrayList<>(found.values());
    }

    /**
     * The row of the account with this id in the users table, password column included; null when none has it. The id may
     * be text for a number or a UUID: PostgreSQL compares no column with a value of another type, and MySQL takes "7x" for 7.
     */
    public static Map<String, Object> accountRow(Object id) {
        String text = id == null ? "" : String.valueOf(id).trim();
        if (text.isEmpty()) return null;
        Object value = id instanceof String && text.matches("-?\\d{1,18}") ? (Object) Long.valueOf(text) : id;
        LynDb.Conn db = LynDb.connection();
        if (db.isJdbc()) {
            String type = "";
            for (Map<String, Object> c : db.columnDetails(tableName)) if (idColumn.equalsIgnoreCase((String) c.get("name"))) type = String.valueOf(c.get("type")).toLowerCase(Locale.ROOT);
            if (type.contains("char") || type.contains("text")) value = text;
            else if (type.equals("uuid")) {
                try { value = UUID.fromString(text); } catch (IllegalArgumentException noUuid) { return null; }
            } else if (value instanceof String) return null; // a number's column
        }
        Map<String, Object> row = db.table(tableName).where(idColumn, value).first();
        if (row == null && value != id && !db.isJdbc()) row = db.table(tableName).where(idColumn, id).first(); // SQLite: digits in a column of texts
        return row != null && text.equalsIgnoreCase(String.valueOf(row.get(idColumn))) ? row : null;
    }

    /** The account with this id, or, without one, with this email; without its password. Null when there is none. */
    public static Map<String, Object> account(Object id, String email) {
        String wanted = id == null ? "" : String.valueOf(id).trim();
        Supplier<List<Map<String, Object>>> ar = accountsResolver;
        if (ar == null && LynDb.hasConnection() && LynDb.hasTable(tableName)) { // asked for it, not for all: there may be millions
            Map<String, Object> row = !wanted.isEmpty() ? accountRow(id) : LynDb.table(tableName).where(emailColumn, email).first();
            if (row == null && wanted.isEmpty()) row = LynDb.table(tableName).where(emailColumn, email.toLowerCase(Locale.ROOT)).first();
            if (row != null) return stripPassword(row);
        }
        List<Map<String, Object>> known = ar != null ? ar.get() : registeredUsersRaw();
        if (known != null) for (Map<String, Object> u : known) {
            boolean same = wanted.isEmpty() ? email != null && email.equalsIgnoreCase(String.valueOf(u.get(emailColumn))) : idOf(u) != null && wanted.equals(String.valueOf(idOf(u)).trim());
            if (same) return stripPassword(u);
        }
        return null;
    }

    public static Map<String, Object> stripPassword(Map<String, Object> row) {
        Map<String, Object> copy = new LinkedHashMap<>();
        if (row != null) {
            for (Map.Entry<String, Object> e : row.entrySet()) {
                String k = e.getKey();
                if (k == null) continue;
                if (k.equalsIgnoreCase(passwordColumn) || k.equalsIgnoreCase("password") || k.equalsIgnoreCase("password_hash")) {
                    continue;
                }
                copy.put(k, e.getValue());
            }
        }
        return copy;
    }

    public static void clearCache() {
        Permissions.clearCache();
    }

    public static void reset() {
        tableName = "users";
        idColumn = "id";
        passwordColumn = "password";
        emailColumn = "email";
        loginRedirectPath = "/login";
        currentUserResolver = null;
        accountsResolver = null;
        GATES.clear();
        REGISTERED_USERS.clear();
        CURRENT_USER.remove();
        HAS_OVERRIDE.remove();
        revocations = new MemoryRevocationStore();
        Permissions.clearCache();
    }

    public static void setSecret(String s) { SECRET = s; }

    private static volatile String devSecret;
    private static volatile boolean warnedDefault, warnedShort;

    /**
     * The HMAC key for sessions: setSecret(), else LYN_APP_SECRET, else APP_KEY (process environment or .env; lynk new
     * writes a random APP_KEY).
     * In production (LYN_ENV/APP_ENV=production, or lynk serve --prod) a missing secret is an error. Elsewhere a
     * random per-process key is used: never a key anyone can read in the source, at the cost of sessions not
     * surviving a restart until a secret is configured.
     */
    public static String secret() {
        String s = SECRET;
        String name = "LYN_APP_SECRET";
        if (s == null || s.isEmpty()) s = dev.lyn.env.LynEnv.get("LYN_APP_SECRET");
        if ((s == null || s.isEmpty()) && hasAppKey()) s = dev.lyn.env.LynEnv.get(name = "APP_KEY");
        if (s != null && !s.isEmpty()) {
            if (s.getBytes(StandardCharsets.UTF_8).length < 32) {
                // A short key can be brute-forced offline from any token: production refuses it outright
                if (dev.lyn.LynConfig.isProductionEnv()) {
                    throw new IllegalStateException(name + " must be at least 32 bytes in production: refusing to sign or verify sessions with it");
                }
                if (!warnedShort) {
                    warnedShort = true;
                    System.err.println("[lyn] WARNING: " + name + " is shorter than 32 bytes; use a long random value (production refuses it).");
                }
            }
            return s;
        }
        if (dev.lyn.LynConfig.isProductionEnv()) {
            throw new IllegalStateException("LYN_APP_SECRET (or APP_KEY) must be set in production: refusing to sign or verify sessions without it");
        }
        String d = devSecret;
        if (d == null) {
            synchronized (LynAuth.class) {
                if (devSecret == null) {
                    byte[] b = new byte[32];
                    RNG.nextBytes(b);
                    devSecret = hex(b);
                }
                d = devSecret;
            }
        }
        if (!warnedDefault) {
            warnedDefault = true;
            System.err.println("[lyn] WARNING: LYN_APP_SECRET (or APP_KEY) is not set; using a random per-process key (sessions end on restart).");
        }
        return d;
    }

    /** Whether LYN_APP_SECRET or APP_KEY has a value. */
    public static boolean hasSecret() {
        String s = dev.lyn.env.LynEnv.get("LYN_APP_SECRET");
        return (s != null && !s.isEmpty()) || hasAppKey();
    }

    private static boolean hasAppKey() {
        String s = dev.lyn.env.LynEnv.get("APP_KEY");
        return s != null && !s.isEmpty();
    }

    /** OWASP (2023) guidance for PBKDF2-HMAC-SHA256. */
    public static final int DEFAULT_ITERATIONS = 600_000;
    private static final int MIN_ITERATIONS = 1_000;
    private static final int MAX_ITERATIONS = 10_000_000;

    public static String hashPassword(String password) { return hashPassword(password, DEFAULT_ITERATIONS); }

    /** True when a stored hash uses fewer iterations than the current default (re-hash after a successful login). */
    public static boolean needsRehash(String stored) {
        if (stored == null) return true;
        String[] parts = stored.split("\\$");
        if (parts.length != 4 || !"pbkdf2".equals(parts[0])) return true;
        try {
            return Integer.parseInt(parts[1]) < DEFAULT_ITERATIONS;
        } catch (NumberFormatException e) {
            return true;
        }
    }

    public static String hashPassword(String password, int iterations) {
        byte[] salt = new byte[16];
        RNG.nextBytes(salt);
        String saltHex = hex(salt);
        String dkHex = pbkdf2(password, saltHex, iterations);
        return "pbkdf2$" + iterations + "$" + saltHex + "$" + dkHex;
    }

    public static boolean verifyPassword(String password, String stored) {
        if (stored == null) return false;
        String[] parts = stored.split("\\$");
        if (parts.length != 4 || !"pbkdf2".equals(parts[0])) return false;
        try {
            int iterations = Integer.parseInt(parts[1]);
            if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS || password == null) return false;
            String dk = pbkdf2(password, parts[2], iterations);
            return secureCompare(dk, parts[3]);
        } catch (Exception e) {
            return false;
        }
    }

    /** The purpose of the tokens encodeSession makes (the app's sign-in session). */
    public static final String PURPOSE_SESSION = "session";

    /** A signed sign-in session token (purpose {@value #PURPOSE_SESSION}); see {@link #signToken}. */
    public static String encodeSession(Map<String, Object> payload, long ttlSeconds) {
        return signToken(PURPOSE_SESSION, payload, ttlSeconds);
    }

    /** The payload of a valid, unexpired, unrevoked session token made by encodeSession, or null. */
    public static Map<String, Object> decodeSession(String token) {
        return verifyToken(PURPOSE_SESSION, token);
    }

    /**
     * An HMAC-signed token for one purpose ("session", "password-reset", "email-verify", ...), with an expiry
     * ({@code _exp}), the purpose ({@code _aud}) and a random id ({@code _jti}, for {@link #revokeToken}). A token
     * made for one purpose is refused by {@link #verifyToken} for any other, so a reset link can't sign anyone in.
     */
    public static String signToken(String purpose, Map<String, Object> payload, long ttlSeconds) {
        return signToken(purpose, payload, ttlSeconds, null);
    }

    /** signToken for one audience ({@code _for}): only verifyToken(purpose, token, audience, ...) accepts it. */
    public static String signToken(String purpose, Map<String, Object> payload, long ttlSeconds, String audience) {
        if (purpose == null || purpose.trim().isEmpty()) throw new IllegalArgumentException("Token purpose is required");
        Map<String, Object> data = new LinkedHashMap<>(payload != null ? payload : Collections.<String, Object>emptyMap());
        if (audience != null) data.put("_for", audience);
        long now = System.currentTimeMillis() / 1000L;
        byte[] id = new byte[16];
        RNG.nextBytes(id);
        data.put("_aud", purpose.trim());
        data.put("_jti", hex(id));
        data.put("_iat", now);
        data.put("_ims", System.currentTimeMillis()); // to the millisecond, for revokeUserTokens
        data.put("_exp", now + ttlSeconds);
        String b64 = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(LynJson.stringify(data).getBytes(StandardCharsets.UTF_8));
        String sig = hmacHex(b64, secret());
        return b64 + "." + sig;
    }

    /** The payload of a valid token for {@code purpose} (signed, unexpired, not revoked), or null. */
    public static Map<String, Object> verifyToken(String purpose, String token) {
        return verifyToken(purpose, token, null, 0);
    }

    /**
     * A token made with {@link #signToken(String, Map, long, String)} for this audience (a service, an app: null
     * accepts only tokens without one), accepted up to leewaySeconds after it expired (clock skew between nodes).
     */
    public static Map<String, Object> verifyToken(String purpose, String token, String audience, long leewaySeconds) {
        if (purpose == null || token == null || token.length() > 16_384) return null;
        int dot = token.indexOf('.');
        if (dot <= 0 || dot == token.length() - 1) return null;
        String b64 = token.substring(0, dot);
        String sig = token.substring(dot + 1);
        if (!secureCompare(sig, hmacHex(b64, secret()))) return null;
        try {
            String json = new String(Base64.getUrlDecoder().decode(b64), StandardCharsets.UTF_8);
            Map<String, Object> parsed = LynJson.parseObject(json);
            // Every token signToken() makes has _exp: one without it would never expire, so it isn't valid
            if (!(parsed.get("_exp") instanceof Number)) return null;
            if ((System.currentTimeMillis() / 1000L) > ((Number) parsed.get("_exp")).longValue() + Math.max(0, leewaySeconds)) return null;
            if (!Objects.equals(audience, parsed.get("_for"))) return null;
            // A token minted for another purpose (or before purposes existed) is not this kind of token
            if (!purpose.trim().equals(parsed.get("_aud"))) return null;
            Object jti = parsed.get("_jti");
            if (jti instanceof String && isRevoked((String) jti)) return null;
            String subject = tokenSubject(parsed);
            if (subject != null) {
                Object ims = parsed.get("_ims"), iat = parsed.get("_iat");
                long issued = ims instanceof Number ? ((Number) ims).longValue()
                    : iat instanceof Number ? ((Number) iat).longValue() * 1000L : 0L;
                if (issued <= revocations.revokedUpTo(subject)) return null;
            }
            return parsed;
        } catch (Exception e) {
            return null;
        }
    }

    // -------------------------------------------------------------------------
    // Revocation (log out server-side)

    /** Where revoked token ids live until they would have expired anyway. The default is this process's memory. */
    public interface RevocationStore {
        void revoke(String jti, long expiresEpochSeconds);
        boolean isRevoked(String jti);

        /** Remembers that every token of {@code subject} issued up to {@code cutoffMillis} is revoked. */
        default void revokeUpTo(String subject, long cutoffMillis, long expiresEpochSeconds) {
            throw new UnsupportedOperationException("This RevocationStore does not implement revokeUpTo (LynAuth.revokeUserTokens needs it)");
        }

        /** The cut-off {@link #revokeUpTo} stored for {@code subject}, or 0. */
        default long revokedUpTo(String subject) { return 0L; }
    }

    /**
     * Revocations in a LynCache store: with RedisStore every node sees a log-out, with FileStore it survives a restart.
     * {@code LynAuth.useRevocationStore(new LynAuth.CacheRevocationStore(LynCache.store()))}
     */
    public static final class CacheRevocationStore implements RevocationStore {
        private final dev.lyn.cache.LynCache.Store cache;
        public CacheRevocationStore(dev.lyn.cache.LynCache.Store cache) {
            this.cache = Objects.requireNonNull(cache, "cache");
        }
        private static Integer ttl(long exp) {
            return (int) Math.max(1, Math.min(Integer.MAX_VALUE, exp - System.currentTimeMillis() / 1000L + 1));
        }
        @Override public void revoke(String jti, long exp) { cache.put("lyn:revoked:" + jti, 1, ttl(exp)); }
        @Override public boolean isRevoked(String jti) { return cache.get("lyn:revoked:" + jti) != null; }
        @Override public void revokeUpTo(String subject, long cutoff, long exp) { cache.put("lyn:revoked-sub:" + subject, cutoff, ttl(exp)); }
        @Override public long revokedUpTo(String subject) {
            Object v = cache.get("lyn:revoked-sub:" + subject);
            return v == null ? 0L : v instanceof Number ? ((Number) v).longValue() : Long.MAX_VALUE; // (no time: nobody can say)
        }
    }

    /** In-process store, pruned of ids whose tokens have expired. Use a shared store when running several nodes. */
    public static final class MemoryRevocationStore implements RevocationStore {
        private final Map<String, Long> revoked = new ConcurrentHashMap<>();
        @Override public void revoke(String jti, long exp) {
            long now = System.currentTimeMillis() / 1000L;
            if (revoked.size() > 10_000) revoked.values().removeIf(e -> e < now);
            revoked.put(jti, exp);
        }
        @Override public boolean isRevoked(String jti) {
            Long exp = revoked.get(jti);
            return exp != null && exp >= System.currentTimeMillis() / 1000L;
        }
        /** subject -> { cut-off in ms, when the last token it covers has expired (epoch seconds) } */
        private final Map<String, long[]> subjects = new ConcurrentHashMap<>();
        @Override public void revokeUpTo(String subject, long cutoff, long exp) {
            long now = System.currentTimeMillis() / 1000L;
            if (subjects.size() > 10_000) subjects.values().removeIf(e -> e[1] < now);
            subjects.put(subject, new long[] { cutoff, exp });
        }
        @Override public long revokedUpTo(String subject) {
            long[] e = subjects.get(subject);
            return e != null && e[1] >= System.currentTimeMillis() / 1000L ? e[0] : 0L;
        }
    }

    private static volatile RevocationStore revocations = new MemoryRevocationStore();

    /** Replaces the revocation store (e.g. one backed by LynCache's Redis store, so every node sees a logout). */
    public static void useRevocationStore(RevocationStore store) {
        revocations = store != null ? store : new MemoryRevocationStore();
    }

    /**
     * Revokes a token made by signToken/encodeSession (log out): it stops verifying even though its signature and
     * expiry are still good. Returns false for a token that isn't valid anyway.
     */
    public static boolean revokeToken(String token) {
        if (token == null) return false;
        int dot = token.indexOf('.');
        if (dot <= 0 || dot == token.length() - 1) return false;
        String b64 = token.substring(0, dot);
        if (!secureCompare(token.substring(dot + 1), hmacHex(b64, secret()))) return false;
        try {
            Map<String, Object> parsed = LynJson.parseObject(new String(Base64.getUrlDecoder().decode(b64), StandardCharsets.UTF_8));
            if (!(parsed.get("_jti") instanceof String) || !(parsed.get("_exp") instanceof Number)) return false;
            revocations.revoke((String) parsed.get("_jti"), ((Number) parsed.get("_exp")).longValue());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** The user a token was made for: its payload's id column, "id", "uid" or "sub". */
    private static String tokenSubject(Map<String, Object> payload) {
        for (String k : new String[] { idColumn, "id", "uid", "sub" }) {
            Object v = payload.get(k);
            if (v != null && !(v instanceof Map<?, ?>) && !(v instanceof Collection<?>)) return String.valueOf(v);
        }
        return null;
    }

    /**
     * Signs a user out everywhere: every token made for this id so far (sessions, reset links, admin sign-ins) stops
     * verifying; tokens made afterwards work. Call it when the password or the role changes, or the account is
     * disabled, then give the current browser a new session.
     *
     * @param longestTtlSeconds the longest lifetime you give tokens: how long this has to be remembered
     */
    public static void revokeUserTokens(Object userId, long longestTtlSeconds) {
        if (userId == null) throw new IllegalArgumentException("User id is required");
        long cutoff = System.currentTimeMillis();
        revocations.revokeUpTo(String.valueOf(userId), cutoff, cutoff / 1000L + Math.max(1, longestTtlSeconds) + 1);
        // A token issued right after this call must not fall into the revoked millisecond
        while (System.currentTimeMillis() <= cutoff) Thread.yield();
    }

    private static boolean isRevoked(String jti) {
        return revocations.isRevoked(jti);
    }

    private static final java.util.regex.Pattern COOKIE_NAME = java.util.regex.Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");

    /**
     * A Set-Cookie header value for a session token: {@code Path=/; HttpOnly; SameSite=Lax}, {@code Max-Age}, and
     * {@code Secure} when {@code secure} (always, behind HTTPS). Use it with
     * {@code new LynResponse(...).headers.put("Set-Cookie", LynAuth.sessionCookie("lyn_session", token, ttl, true))}.
     */
    public static String sessionCookie(String name, String token, long maxAgeSeconds, boolean secure) {
        if (name == null || !COOKIE_NAME.matcher(name).matches()) throw new IllegalArgumentException("Invalid cookie name");
        if (token == null || !token.matches("[A-Za-z0-9_.-]*")) throw new IllegalArgumentException("Invalid session token");
        return name + "=" + token + "; Path=/; Max-Age=" + Math.max(0, maxAgeSeconds) + "; HttpOnly; SameSite=Lax"
            + (secure ? "; Secure" : "");
    }

    /** A Set-Cookie header value that removes the session cookie (log out). */
    public static String clearSessionCookie(String name, boolean secure) {
        return sessionCookie(name, "", 0, secure);
    }

    public static String generateCsrfToken() {
        byte[] b = new byte[24];
        RNG.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    public static boolean verifyCsrf(String sessionTok, String providedTok) {
        if (sessionTok == null || providedTok == null || sessionTok.isEmpty() || providedTok.isEmpty()) return false;
        return secureCompare(sessionTok, providedTok);
    }

    public static boolean secureCompare(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    public static PkcePair pkcePair() {
        byte[] b = new byte[32];
        RNG.nextBytes(b);
        String verifier = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        try {
            byte[] dig = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.UTF_8));
            String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(dig);
            return new PkcePair(verifier, challenge, "S256");
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    public static String oauthAuthorizeUrl(String endpoint, String clientId, String redirectUri,
                                           String scope, String state, String codeChallenge) {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("response_type", "code");
        p.put("client_id", clientId);
        p.put("redirect_uri", redirectUri);
        p.put("scope", scope == null ? "openid email profile" : scope);
        if (state != null) p.put("state", state);
        if (codeChallenge != null) {
            p.put("code_challenge", codeChallenge);
            p.put("code_challenge_method", "S256");
        }
        List<String> pairs = new ArrayList<>();
        for (Map.Entry<String, String> e : p.entrySet()) {
            pairs.add(urlEncode(e.getKey()) + "=" + urlEncode(e.getValue()));
        }
        return endpoint + "?" + String.join("&", pairs);
    }

    private static String urlEncode(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); }
        catch (UnsupportedEncodingException e) { throw new RuntimeException(e); }
    }

    private static String pbkdf2(String password, String salt, int iterations) {
        try {
            PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt.getBytes(StandardCharsets.UTF_8), iterations, 256);
            SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return hex(skf.generateSecret(spec).getEncoded());
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    public static String hmacHex(String data, String key) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return hex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }
}
