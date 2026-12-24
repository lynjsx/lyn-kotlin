package dev.lyn.db;

import dev.lyn.json.LynJson;
import dev.lyn.runtime.LiveHub;
import dev.lyn.util.Java8;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Zero-dependency SQLite3 database layer + pluggable JDBC Connection support (PostgreSQL, MySQL, SQLite, H2),
 * lazy connection registration (`LynDb.register`), fluent Query Builder, Model with LiveHub auto-notify, and Migrator (Java 8+).
 */
public final class LynDb {
    private static final Map<String, Supplier<Conn>> FACTORIES = new ConcurrentHashMap<>();
    private static final Map<String, Conn> CONNECTIONS = new ConcurrentHashMap<>();
    private static final Map<String, Dialect> DIALECTS = new ConcurrentHashMap<>();
    /** Bumped whenever a connection is added, replaced or reset: caches of database rows compare it (see generation()). */
    private static final java.util.concurrent.atomic.AtomicLong GENERATION = new java.util.concurrent.atomic.AtomicLong();

    private LynDb() {}

    /**
     * Changes whenever {@link #register}, {@link #connect}, {@link #connectJdbc} or {@link #reset} could point a
     * connection name at another database. Process-wide caches of rows (such as {@code Permissions}' per-user
     * permissions) drop their entries when it changes, so one database never sees another's values.
     */
    public static long generation() { return GENERATION.get(); }

    public static void register(Supplier<Conn> factory) { register("default", factory); }

    public static void register(String name, Supplier<Conn> factory) { register(name, null, factory); }

    /** With its dialect, so that Lyn Studio can say what kind of database it is before it is opened, or when it can't be. */
    public static void register(String name, Dialect dialect, Supplier<Conn> factory) {
        if (dialect == null) DIALECTS.remove(name);
        else DIALECTS.put(name, dialect);
        FACTORIES.put(name, factory);
        CONNECTIONS.remove(name);
        GENERATION.incrementAndGet();
    }

    public static Conn connect(String sqlitePath) { return connect(sqlitePath, "default", false); }

    public static Conn connect(String sqlitePath, String name, boolean wal) {
        Conn c = new Conn(sqlitePath, wal, null);
        CONNECTIONS.put(name, c);
        GENERATION.incrementAndGet();
        return c;
    }

    /** Whether lyn-kotlin can open a SQLite file here: the sqlite3 program is on PATH, or a SQLite JDBC driver on the classpath. */
    public static boolean sqliteAvailable() { return Conn.sqliteCliFound() || sqliteDriverFound(); }

    private static boolean sqliteDriverFound() {
        try {
            Class.forName("org.sqlite.JDBC");
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    /** A connection to a SQLite file (made on first use) that isn't registered under a name: for {@link #register(Supplier)}. */
    public static Conn openSqlite(String path) {
        if (Conn.sqliteCliFound() || !sqliteDriverFound()) return new Conn(path, false, null);
        try {
            Path parent = path.startsWith("file:") ? null : Paths.get(path).toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            return new Conn(":jdbc:", false, DriverManager.getConnection("jdbc:sqlite:" + path));
        } catch (IOException | SQLException e) {
            throw new RuntimeException("Can't open the SQLite database " + path + ": " + e.getMessage(), e);
        }
    }

    /** One statement a request ran: what Studio's profiler shows. */
    public static final class QueryRecord {
        public final String sql;
        public final List<Object> bindings;
        /** Rows read (0 for a write). */
        public final int rows;
        public final double durationMs;
        /** The connection's name. */
        public final String connection;
        /** When it ran: Unix seconds. */
        public final double time;
        QueryRecord(String connection, String sql, List<Object> bindings, int rows, double durationMs, double time) {
            this.connection = connection; this.sql = sql; this.bindings = bindings; this.rows = rows; this.durationMs = durationMs; this.time = time;
        }
    }

    private static final int MAX_RECORDED = 200;
    private static final ThreadLocal<List<QueryRecord>> RECORDING = new ThreadLocal<>();

    /** Notes this thread's statements (the first 200) in {@code into} until the returned action runs. */
    public static Runnable recordQueries(List<QueryRecord> into) {
        final List<QueryRecord> before = RECORDING.get();
        RECORDING.set(into);
        return () -> { if (before == null) RECORDING.remove(); else RECORDING.set(before); };
    }

    private static <T> T recorded(Conn on, String sql, List<Object> params, Supplier<T> run) {
        List<QueryRecord> log = RECORDING.get();
        if (log == null) return run.get();
        long t0 = System.nanoTime();
        double at = System.currentTimeMillis() / 1000.0;
        int rows = 0;
        try {
            T result = run.get();
            if (result instanceof List<?>) rows = ((List<?>) result).size();
            return result;
        } finally {
            if (log.size() < MAX_RECORDED) {
                List<Object> values = params == null ? new ArrayList<>() : new ArrayList<>(params);
                log.add(new QueryRecord(nameOf(on), sql, values, rows, (System.nanoTime() - t0) / 1_000_000.0, at));
            }
        }
    }

    private static String nameOf(Conn conn) {
        for (Map.Entry<String, Conn> e : CONNECTIONS.entrySet()) if (e.getValue() == conn) return e.getKey();
        return "default"; // made with new Conn(), or replaced since
    }

    public static Conn connectJdbc(java.sql.Connection jdbcConn, String name) {
        Conn c = new Conn(":jdbc:", false, jdbcConn);
        CONNECTIONS.put(name, c);
        GENERATION.incrementAndGet();
        return c;
    }

    public static boolean hasConnection() { return hasConnection("default"); }

    public static boolean hasConnection(String name) {
        return CONNECTIONS.containsKey(name) || FACTORIES.containsKey(name);
    }

    public static boolean hasTable(String tableName) {
        return hasConnection() && connection().hasTable(tableName);
    }

    public static List<String> columns(String tableName) {
        return hasConnection() ? connection().columns(tableName) : Collections.<String>emptyList();
    }

    public static Conn connection() { return connection("default"); }

    /** The connection of this name, opened by the first thread that asks for it: the others wait and get the same one. */
    public static Conn connection(String name) {
        Conn c = CONNECTIONS.get(name);
        if (c != null) return c;
        synchronized (OPENING.computeIfAbsent(name, n -> new Object())) { // (each name its own: a factory may use another connection)
            while ((c = CONNECTIONS.get(name)) == null) {
                Supplier<Conn> f = FACTORIES.get(name);
                if (f == null) throw new IllegalStateException("No LynDb connection registered for '" + name + "'");
                c = f.get();
                if (c == null) throw new IllegalStateException("The LynDb connection '" + name + "' wasn't opened: its factory returned null");
                if (FACTORIES.get(name) == f) CONNECTIONS.putIfAbsent(name, c); // else registered anew meanwhile
            }
            return c;
        }
    }

    private static final Map<String, Object> OPENING = new ConcurrentHashMap<>();

    /** The names of all connections, "default" first, then by name. Opens none. */
    public static List<String> connectionNames() {
        Set<String> names = new TreeSet<>(CONNECTIONS.keySet());
        names.addAll(FACTORIES.keySet());
        List<String> out = new ArrayList<>(names);
        if (out.remove("default")) out.add(0, "default");
        return out;
    }

    /** The connection of this name if it is open, else null: asking opens nothing. */
    public static Conn openConnection(String name) { return CONNECTIONS.get(name); }

    /** What kind of database a connection is, without opening it; null when only its function knows. */
    public static Dialect dialectOf(String name) {
        Conn open = CONNECTIONS.get(name);
        return open != null ? open.dialect() : DIALECTS.get(name);
    }

    public static Query table(String tableName) { return connection().table(tableName); }
    public static Query table(String tableName, String connName) { return connection(connName).table(tableName); }

    public static void reset() {
        FACTORIES.clear();
        DIALECTS.clear();
        CONNECTIONS.clear();
        GENERATION.incrementAndGet();
    }

    /** The SQL a connection speaks: identifier quotes, id columns, upserts and LIMIT. OTHER is standard SQL (H2...). */
    public enum Dialect { SQLITE, POSTGRES, MYSQL, OTHER }

    public static final class Conn {
        private volatile Dialect dialect;

        /** Found from the JDBC connection's product name (MariaDB counts as MYSQL); SQLITE without JDBC. */
        public Dialect dialect() {
            Dialect d = dialect;
            if (d != null) return d;
            if (jdbc == null) return dialect = Dialect.SQLITE;
            String product = null;
            try {
                DatabaseMetaData md = jdbc.getMetaData();
                if (md != null) product = md.getDatabaseProductName();
            } catch (SQLException e) {
                return Dialect.OTHER; // not remembered: the next statement asks again
            }
            String n = product == null ? "" : product.toLowerCase(Locale.ROOT);
            if (n.contains("postgres")) d = Dialect.POSTGRES;
            else if (n.contains("mysql") || n.contains("mariadb")) d = Dialect.MYSQL;
            else if (n.contains("sqlite")) d = Dialect.SQLITE;
            else d = Dialect.OTHER;
            return dialect = d;
        }

        /** Names the dialect when the driver's product name doesn't tell it (a PostgreSQL-compatible database...). */
        public Conn dialect(Dialect d) { this.dialect = d; return this; }

        private final String path;
        private final boolean wal;
        private final java.sql.Connection jdbc;
        private boolean walApplied = false;

        public Conn(String path, boolean wal, java.sql.Connection jdbc) {
            this.path = path;
            this.wal = wal;
            this.jdbc = jdbc;
            if (jdbc == null && !":memory:".equals(path) && !path.startsWith("file:")) {
                Path parent = Paths.get(path).toAbsolutePath().getParent();
                if (parent != null) {
                    try { Files.createDirectories(parent); } catch (IOException ignored) {}
                }
            }
        }

        public boolean isJdbc() { return jdbc != null; }

        private static volatile Boolean CLI_FOUND;

        /** Whether the sqlite3 program runs here. */
        static boolean sqliteCliFound() {
            Boolean v = CLI_FOUND;
            if (v != null) return v;
            boolean ok;
            try {
                Process p = new ProcessBuilder("sqlite3", "-version").redirectErrorStream(true).start();
                p.getOutputStream().close();
                Java8.readAllBytes(p.getInputStream());
                ok = p.waitFor() == 0;
            } catch (Exception e) {
                ok = false;
            }
            CLI_FOUND = ok;
            return ok;
        }

        private static volatile Boolean SAFE_SUPPORTED;

        /** sqlite3 >= 3.37 supports -safe (no ATTACH, load_extension, readfile/writefile or shell dot-commands). */
        static boolean sqliteSafeSupported() {
            Boolean v = SAFE_SUPPORTED;
            if (v != null) return v;
            boolean ok;
            try {
                Process p = new ProcessBuilder("sqlite3", "-safe", ":memory:", "SELECT 1;").redirectErrorStream(true).start();
                String out = new String(Java8.readAllBytes(p.getInputStream()), StandardCharsets.UTF_8).trim();
                ok = p.waitFor() == 0 && out.equals("1");
            } catch (Exception e) {
                ok = false;
            }
            SAFE_SUPPORTED = ok;
            return ok;
        }

        private static volatile Boolean JSON_EXACT;

        /**
         * The sqlite3 program before 3.48 writes a BLOB in -json so that it can't be read back: a byte past 0x7f as it
         * is (not UTF-8), or, from 3.44 on, every control character as u001b without the backslash, in a text too. Its
         * quote mode says all of it; newer versions have an exact -json, and another quote mode.
         */
        static boolean sqliteJsonIsExact() {
            Boolean v = JSON_EXACT;
            if (v != null) return v;
            boolean ok = true;
            try {
                Process p = new ProcessBuilder("sqlite3", "-json", ":memory:", "SELECT x'1bff' AS b;").redirectErrorStream(true).start();
                String out = new String(Java8.readAllBytes(p.getInputStream()), StandardCharsets.UTF_8);
                ok = p.waitFor() != 0 || out.contains("\"\\" + "u001b\\" + "u00ff\"");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return true;
            } catch (IOException e) { /* no such program: what runs next says so */ }
            JSON_EXACT = ok;
            return ok;
        }

        /** sqlite3 echoes the failing input on later lines; keep the first line only, with quoted literals masked. */
        static String redactStderr(String stderr) {
            String first = stderr.split("\\r?\\n", 2)[0].trim();
            first = first.replaceAll("'[^']*+(?:''[^']*+)*+'", "'…'");
            return first.length() > 300 ? first.substring(0, 300) + "…" : first;
        }

        private static final java.util.regex.Pattern IDENT = java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");

        /**
         * Quotes a table/column name. Only plain identifiers are accepted: anything else is an error, never silently
         * rewritten (stripping characters let "is_admin;--" address the is_admin column).
         */
        public String quoteIdent(String name) {
            if (name == null || !IDENT.matcher(name).matches()) {
                throw new IllegalArgumentException("Invalid SQL identifier: " + (name == null ? "null" : LynDb.preview(name)));
            }
            return dialect() == Dialect.MYSQL ? "`" + name + "`" : "\"" + name + "\"";
        }

        /** A column as the query builder takes it: {@code title}, {@code notes.title}, {@code notes.*} or {@code *}. */
        String quoteColumn(String col) {
            if ("*".equals(col)) return "*";
            int dot = col == null ? -1 : col.indexOf('.');
            if (dot < 0) return quoteIdent(col);
            String rest = col.substring(dot + 1);
            return quoteIdent(col.substring(0, dot)) + "." + ("*".equals(rest) ? "*" : quoteIdent(rest));
        }

        /**
         * Renders a bound value as a SQLite literal for the CLI driver. Only well-known numeric types are
         * emitted bare; strings with control characters (NUL/CR/LF…) are sent as hex so the CLI's line reader
         * never sees them; anything else is a quoted string.
         */
        public String quoteVal(Object val) {
            if (val == null) return "NULL";
            if (val instanceof Boolean) return ((Boolean) val).booleanValue() ? "1" : "0";
            if (val instanceof Integer || val instanceof Long || val instanceof Short || val instanceof Byte
                || val instanceof java.math.BigInteger || val instanceof java.util.concurrent.atomic.AtomicInteger
                || val instanceof java.util.concurrent.atomic.AtomicLong) {
                return val instanceof java.math.BigInteger ? val.toString() : Long.toString(((Number) val).longValue());
            }
            if (val instanceof Double || val instanceof Float) {
                double d = ((Number) val).doubleValue();
                return (Double.isNaN(d) || Double.isInfinite(d)) ? "NULL" : Double.toString(d);
            }
            if (val instanceof java.math.BigDecimal) return ((java.math.BigDecimal) val).toPlainString();
            if (val instanceof byte[]) return "X'" + hex((byte[]) val) + "'";
            String str = String.valueOf(val);
            for (int i = 0; i < str.length(); i++) {
                char c = str.charAt(i);
                if (c < 0x20 || c == 0x7f || c == '\u2028' || c == '\u2029') {
                    return "CAST(X'" + hex(str.getBytes(StandardCharsets.UTF_8)) + "' AS TEXT)";
                }
            }
            return "'" + str.replace("'", "''") + "'";
        }

        private static String hex(byte[] b) {
            char[] digits = "0123456789ABCDEF".toCharArray();
            StringBuilder sb = new StringBuilder(b.length * 2);
            for (byte x : b) sb.append(digits[(x >> 4) & 0xf]).append(digits[x & 0xf]);
            return sb.toString();
        }

        /**
         * A bound value as the literal the sqlite3 CLI stores in its parameter table: text always goes as hex
         * (CAST(X'..' AS TEXT)), so no quote, backslash or control character in a value is ever read as SQL.
         */
        static String bindLiteral(Object val) {
            if (val == null) return "NULL";
            if (val instanceof Boolean) return ((Boolean) val).booleanValue() ? "1" : "0";
            if (val instanceof Integer || val instanceof Long || val instanceof Short || val instanceof Byte
                || val instanceof java.util.concurrent.atomic.AtomicInteger || val instanceof java.util.concurrent.atomic.AtomicLong) {
                return Long.toString(((Number) val).longValue());
            }
            if (val instanceof java.math.BigInteger) return val.toString();
            if (val instanceof Double || val instanceof Float) {
                double d = ((Number) val).doubleValue();
                return (Double.isNaN(d) || Double.isInfinite(d)) ? "NULL" : Double.toString(d);
            }
            if (val instanceof java.math.BigDecimal) return ((java.math.BigDecimal) val).toPlainString();
            if (val instanceof byte[]) return "X'" + hex((byte[]) val) + "'";
            String str = String.valueOf(val);
            if (str.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("Text with a NUL character (\\0) can't pass through the sqlite3 CLI driver "
                    + "(it would be cut at the NUL): bind it as byte[], or use a JDBC connection (LynDb.connectJdbc)");
            }
            return "CAST(X'" + hex(str.getBytes(StandardCharsets.UTF_8)) + "' AS TEXT)";
        }

        /**
         * The CLI's own parameter binding: values go into temp.sqlite_parameters and SQLite binds them to the
         * statement's ? placeholders itself (?1, ?2... per statement), so a ? inside a string literal or comment of
         * the SQL stays text, and no value is ever spliced into the SQL.
         */
        static String bindScript(List<Object> params, boolean clear) {
            if (params == null || params.isEmpty()) return clear ? ".parameter clear\n" : "";
            // .parameter clear drops the table (the previous statement's values); init creates it again
            StringBuilder sb = new StringBuilder(clear ? ".parameter clear\n.parameter init\n" : ".parameter init\n");
            sb.append("INSERT INTO temp.sqlite_parameters(key, value) VALUES ");
            for (int i = 0; i < params.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append("('?").append(i + 1).append("', ").append(bindLiteral(params.get(i))).append(')');
            }
            return sb.append(";\n").toString();
        }

        private synchronized void ensureWal() {
            if (wal && !walApplied && !":memory:".equals(path)) {
                walApplied = true;
                runSqliteCli("PRAGMA journal_mode = WAL;", null, "PRAGMA journal_mode = WAL;", false);
            }
        }

        private List<String> cliCommand(boolean bail, boolean asJson) {
            List<String> cmd = new ArrayList<>();
            cmd.add("sqlite3");
            if (bail) cmd.add("-bail");
            if (sqliteSafeSupported()) cmd.add("-safe");
            if (asJson) cmd.add("-json");
            cmd.add(path.startsWith("-") ? "./" + path : path);
            return cmd;
        }

        /** Waits this long for another process's write lock (a transaction() open elsewhere) before "database is locked". */
        private static final int BUSY_TIMEOUT_MS = 5000;

        /** @param sql the SQL to run; @param params its bound values; @param template the only SQL text errors may show. */
        private String runSqliteCli(String sql, List<Object> params, String template, boolean asJson) {
            String script = ".timeout " + BUSY_TIMEOUT_MS + "\n" + bindScript(params, false) + sql;
            try {
                Process p = new ProcessBuilder(cliCommand(true, asJson)).start();
                IOException unsent = null;
                try (OutputStream os = p.getOutputStream()) {
                    os.write((script + "\n").getBytes(StandardCharsets.UTF_8));
                } catch (IOException ended) { unsent = ended; /* it stopped at an error: stderr says which */ }
                String stdout = new String(Java8.readAllBytes(p.getInputStream()), StandardCharsets.UTF_8);
                String stderr = new String(Java8.readAllBytes(p.getErrorStream()), StandardCharsets.UTF_8);
                int code = p.waitFor();
                if (code != 0) throw new RuntimeException("SQLite error: " + redactStderr(stderr.trim()) + " (SQL: " + template + ")");
                if (unsent != null) throw unsent;
                return stdout;
            } catch (RuntimeException re) {
                throw re;
            } catch (Exception e) {
                throw new RuntimeException("SQLite execution failed: " + e.getMessage(), e);
            }
        }

        /** Runs an INSERT, UPDATE or DELETE and says how many rows it changed (on MySQL: how many it found). */
        int change(String sql, List<Object> params) {
            if (jdbc == null) return ((Number) queryOne(sql + "; SELECT changes() AS n;", params).get("n")).intValue();
            return recorded(this, sql, params, () -> {
                lockJdbc();
                try (PreparedStatement ps = jdbc.prepareStatement(sql)) {
                    bindJdbc(ps, params);
                    return ps.executeUpdate();
                } catch (SQLException e) {
                    throw new RuntimeException("JDBC execute error: " + e.getMessage(), e);
                } finally {
                    jdbcLock.unlock();
                }
            });
        }

        public boolean execute(String sql, List<Object> params) { return recorded(this, sql, params, () -> run(sql, params)); }

        private boolean run(String sql, List<Object> params) {
            if (jdbc != null) {
                lockJdbc();
                try (PreparedStatement ps = jdbc.prepareStatement(sql)) {
                    bindJdbc(ps, params);
                    ps.executeUpdate();
                    return true;
                } catch (SQLException e) {
                    throw new RuntimeException("JDBC execute error: " + e.getMessage(), e);
                } finally {
                    jdbcLock.unlock();
                }
            }
            CliSession session = cliSessionFor();
            if (session != null) {
                session.run(bindScript(params, true) + sql, sql);
                return true;
            }
            ensureWal();
            waitForOtherTransaction(() -> runSqliteCli(sql, params, sql, false));
            return true;
        }

        public boolean execute(String sql) { return execute(sql, Collections.<Object>emptyList()); }

        public List<Map<String, Object>> query(String sql, List<Object> params) { return recorded(this, sql, params, () -> read(sql, params)); }

        private static Map<String, Object> jdbcRow(ResultSet rs) throws SQLException {
            ResultSetMetaData md = rs.getMetaData();
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 1; i <= md.getColumnCount(); i++) row.put(md.getColumnLabel(i), rs.getObject(i));
            return row;
        }

        private List<Map<String, Object>> read(String sql, List<Object> params) {
            if (jdbc != null) {
                lockJdbc();
                try (PreparedStatement ps = jdbc.prepareStatement(sql)) {
                    bindJdbc(ps, params);
                    try (ResultSet rs = ps.executeQuery()) {
                        List<Map<String, Object>> rows = new ArrayList<>();
                        while (rs.next()) rows.add(jdbcRow(rs));
                        return rows;
                    }
                } catch (SQLException e) {
                    throw new RuntimeException("JDBC query error: " + e.getMessage(), e);
                } finally {
                    jdbcLock.unlock();
                }
            }
            CliSession session = cliSessionFor();
            String raw;
            if (session != null) {
                raw = session.run(bindScript(params, true) + sql, sql).trim();
            } else {
                ensureWal();
                raw = waitForOtherTransaction(() -> runSqliteCli(sql, params, sql, true)).trim();
            }
            return jsonRows(raw);
        }

        @SuppressWarnings("unchecked")
        private static List<Map<String, Object>> jsonRows(String raw) {
            List<Map<String, Object>> out = new ArrayList<>();
            if (raw.isEmpty()) return out;
            for (Object item : LynJson.parseArray(raw)) if (item instanceof Map<?, ?>) out.add((Map<String, Object>) item);
            return out;
        }

        /**
         * The rows of sqlite3's quote mode, the column names first: 'text' with each quote doubled, X'00ff', NULL and
         * numbers, with commas between them and a line for each row (a text has its line breaks as they are).
         */
        static List<Map<String, Object>> quotedRows(String raw) {
            List<Map<String, Object>> out = new ArrayList<>();
            List<Object> names = null, values = new ArrayList<>();
            int at = 0, end = raw.length();
            while (at < end) {
                if (raw.charAt(at) == '\'') {
                    StringBuilder text = new StringBuilder();
                    for (at++; at < end; at++) {
                        if (raw.charAt(at) == '\'' && (++at >= end || raw.charAt(at) != '\'')) break;
                        text.append(raw.charAt(at));
                    }
                    values.add(text.toString());
                } else {
                    int from = at;
                    while (at < end && ",\r\n".indexOf(raw.charAt(at)) < 0) at++;
                    values.add(quotedValue(raw.substring(from, at)));
                }
                if (at < end && raw.charAt(at) == ',') { at++; continue; }
                while (at < end && (raw.charAt(at) == '\r' || raw.charAt(at) == '\n')) at++;
                if (names == null) names = values;
                else {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 0; i < names.size() && i < values.size(); i++) row.put(String.valueOf(names.get(i)), values.get(i));
                    out.add(row);
                }
                values = new ArrayList<>();
            }
            return out;
        }

        private static Object quotedValue(String word) {
            if (word.equals("NULL")) return null;
            if (word.endsWith("Inf")) return word.startsWith("-") ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
            if (!word.startsWith("X'") && !word.startsWith("x'")) return LynJson.parseArray("[" + word + "]").get(0); // as -json's numbers are read
            byte[] bytes = new byte[(word.length() - 3) / 2];
            for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) Integer.parseInt(word.substring(2 + 2 * i, 4 + 2 * i), 16);
            return bytes;
        }

        public List<Map<String, Object>> query(String sql) { return query(sql, Collections.<Object>emptyList()); }

        public Map<String, Object> queryOne(String sql, List<Object> params) {
            List<Map<String, Object>> rows = query(sql, params);
            return rows.isEmpty() ? null : rows.get(0);
        }

        public Query table(String name) { return new Query(this, name); }

        /**
         * Whether the database has this table. Throws when it can't be read: that isn't a no, which may mean "nothing was
         * migrated yet" or "there are no accounts" to who asks.
         */
        public boolean hasTable(String tableName) {
            if (tableName == null || !IDENT.matcher(tableName).matches()) return false;
            if (jdbc != null) {
                try {
                    DatabaseMetaData md = jdbc.getMetaData();
                    try (ResultSet rs = md.getTables(catalog(), null, null, new String[] { "TABLE" })) {
                        while (rs.next()) {
                            String name = rs.getString("TABLE_NAME");
                            if (tableName.equalsIgnoreCase(name)) return true;
                        }
                    }
                    return false;
                } catch (SQLException e) {
                    try {
                        query("SELECT 1 FROM " + quoteIdent(tableName) + " WHERE 1=0;");
                        return true;
                    } catch (RuntimeException unreadable) {
                        throw new RuntimeException("JDBC query error: " + e.getMessage(), e);
                    }
                }
            }
            if (noFile()) return false;
            return queryOne("SELECT name FROM sqlite_master WHERE type = 'table' AND name = ?;", Java8.<Object>listOf(tableName)) != null;
        }

        /** Whether the SQLite file isn't there yet. Reading would make an empty one: only the app's first write does. (An address, file:app.sqlite?mode=ro, is SQLite's to read.) */
        private boolean noFile() { return jdbc == null && !":memory:".equals(path) && !path.startsWith("file:") && !Files.exists(Paths.get(path)); }

        /** The table's columns; none without such a table. Throws when the database can't be read. */
        public List<String> columns(String tableName) {
            if (tableName == null || !IDENT.matcher(tableName).matches()) return Collections.emptyList();
            List<String> out = new ArrayList<>();
            if (jdbc != null) {
                try {
                    DatabaseMetaData md = jdbc.getMetaData();
                    try (ResultSet rs = md.getColumns(catalog(), null, tableName, null)) {
                        while (rs.next()) {
                            out.add(rs.getString("COLUMN_NAME"));
                        }
                    }
                    return out;
                } catch (SQLException e) {
                    throw new RuntimeException("JDBC query error: " + e.getMessage(), e);
                }
            }
            if (noFile()) return out;
            for (Map<String, Object> row : query("PRAGMA table_info(" + quoteIdent(tableName) + ");")) out.add(String.valueOf(row.get("name")));
            return out;
        }

        /** MySQL's metadata calls cover every database on the server: ask about the connection's own. */
        private String catalog() throws SQLException {
            return dialect() == Dialect.MYSQL ? jdbc.getCatalog() : null;
        }

        // ---- What Lyn Studio's Database tab reads ----

        /** The tables of the database, by name (not SQLite's own, sqlite_*). */
        public List<String> tables() {
            List<String> out = new ArrayList<>();
            if (noFile()) return out;
            if (jdbc == null) {
                for (Map<String, Object> r : query("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name;")) {
                    String name = String.valueOf(r.get("name"));
                    if (!name.toLowerCase(Locale.ROOT).startsWith("sqlite_")) out.add(name);
                }
                return out;
            }
            lockJdbc();
            try (ResultSet rs = jdbc.getMetaData().getTables(catalog(), schema(), null, new String[] { "TABLE" })) {
                while (rs.next()) {
                    String name = rs.getString("TABLE_NAME");
                    if (name != null && !name.toLowerCase(Locale.ROOT).startsWith("sqlite_")) out.add(name);
                }
            } catch (SQLException e) {
                throw new RuntimeException("JDBC query error: " + e.getMessage(), e);
            } finally {
                jdbcLock.unlock();
            }
            Collections.sort(out);
            return out;
        }

        /** The schema unqualified table names mean; null (any) where the driver doesn't say. */
        private String schema() {
            try {
                return dialect() == Dialect.MYSQL || dialect() == Dialect.SQLITE ? null : jdbc.getSchema();
            } catch (SQLException | AbstractMethodError e) {
                return null;
            }
        }

        /** Each column of a table: name, type, nullable, default and pk. */
        public List<Map<String, Object>> columnDetails(String table) {
            List<Map<String, Object>> out = new ArrayList<>();
            if (jdbc == null) {
                for (Map<String, Object> r : query("PRAGMA table_info(" + quoteAny(table) + ");")) {
                    boolean required = r.get("notnull") instanceof Number && ((Number) r.get("notnull")).intValue() != 0;
                    boolean pk = r.get("pk") instanceof Number && ((Number) r.get("pk")).intValue() > 0;
                    out.add(Java8.linkedMap("name", String.valueOf(r.get("name")), "type", String.valueOf(r.get("type")),
                        "nullable", !required, "default", r.get("dflt_value"), "pk", pk));
                }
                return out;
            }
            lockJdbc();
            try {
                DatabaseMetaData md = jdbc.getMetaData();
                Set<String> keys = new HashSet<>();
                try (ResultSet rs = md.getPrimaryKeys(catalog(), schema(), table)) {
                    while (rs.next()) keys.add(rs.getString("COLUMN_NAME"));
                }
                String pattern = table.replace("\\", "\\\\").replace("_", "\\_").replace("%", "\\%");
                for (String name : new String[] { "\\".equals(md.getSearchStringEscape()) ? pattern : table, table }) {
                    try (ResultSet rs = md.getColumns(catalog(), schema(), name, null)) {
                        while (rs.next()) {
                            if (!table.equals(rs.getString("TABLE_NAME"))) continue;
                            String col = rs.getString("COLUMN_NAME");
                            out.add(Java8.linkedMap("name", col, "type", rs.getString("TYPE_NAME"),
                                "nullable", rs.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls,
                                "default", rs.getString("COLUMN_DEF"), "pk", keys.contains(col)));
                        }
                    }
                    if (!out.isEmpty()) break;
                }
            } catch (SQLException e) {
                throw new RuntimeException("JDBC query error: " + e.getMessage(), e);
            } finally {
                jdbcLock.unlock();
            }
            return out;
        }

        /** Quotes any table name, one with spaces too: only for names {@link #tables()} gave. */
        private String quoteAny(String name) {
            char q = dialect() == Dialect.MYSQL ? '`' : '"';
            return q + name.replace(String.valueOf(q), String.valueOf(q) + q) + q;
        }

        /** The number of rows of a table {@link #tables()} names. */
        public long rowCount(String table) {
            Map<String, Object> row = queryOne("SELECT COUNT(*) AS " + quoteIdent("cnt") + " FROM " + quoteAny(table), Collections.<Object>emptyList());
            Object n = row == null ? null : row.get("cnt");
            return n instanceof Number ? ((Number) n).longValue() : 0L;
        }

        /**
         * The columns of a page. The sqlite3 program would write a BLOB as text of one character a byte, all of it: its
         * size and first bytes instead.
         */
        private String shownColumns(String table) {
            if (jdbc != null) return "*";
            StringBuilder out = new StringBuilder();
            for (Map<String, Object> c : query("PRAGMA table_xinfo(" + quoteAny(table) + ");")) {
                if (c.get("hidden") instanceof Number && ((Number) c.get("hidden")).intValue() == 1) continue; // a virtual table's: not in *
                String name = quoteAny(String.valueOf(c.get("name")));
                out.append(out.length() == 0 ? "" : ", ").append("CASE WHEN typeof(").append(name).append(") = 'blob' THEN 'binary, ' || printf('%,d', length(").append(name)
                    .append(")) || ' bytes: 0x' || lower(hex(substr(").append(name).append(", 1, 32))) || CASE WHEN length(").append(name)
                    .append(") > 32 THEN '...' ELSE '' END ELSE ").append(name).append(" END AS ").append(name);
            }
            return out.length() == 0 ? "*" : out.toString();
        }

        /** One page of a table {@link #tables()} names: items, total, page, perPage, lastPage and hasMore. */
        public Map<String, Object> page(String table, int page, int perPage) {
            int per = Math.max(1, Math.min(1000, perPage));
            long at = Math.max(1, page);
            long total = rowCount(table);
            long last = Math.max(1, (total + per - 1) / per);
            List<Map<String, Object>> items = query("SELECT " + shownColumns(table) + " FROM " + quoteAny(table) + " LIMIT " + per + " OFFSET " + (at - 1) * per);
            return Java8.linkedMap("items", items, "total", total, "page", at, "perPage", per, "lastPage", last, "hasMore", at < last);
        }

        private static final int RUNNER_SECONDS = 30;
        private static final long RUNNER_BYTES = 64L * 1024 * 1024;

        /**
         * Runs one SELECT that can't write: SQLite with PRAGMA query_only, other databases in a read-only transaction
         * that is rolled back. Whether it is a single SELECT is for the caller to check first. At most 30 seconds.
         *
         * @return {@code rows} (the first {@code keep}) and {@code count} (all of them)
         */
        public Map<String, Object> readOnlySelect(String sql, int keep) {
            if (jdbc == null) {
                boolean quoted = !sqliteJsonIsExact();
                String raw = cliRunner((quoted ? ".mode quote\n.headers on\n" : "") + "PRAGMA query_only = ON;\n", sql + "\n;").trim();
                List<Map<String, Object>> rows = quoted ? quotedRows(raw) : jsonRows(raw);
                return Java8.linkedMap("rows", new ArrayList<>(rows.subList(0, Math.min(keep, rows.size()))), "count", rows.size());
            }
            lockJdbc();
            try {
                boolean sqlite = dialect() == Dialect.SQLITE, wasAuto = jdbc.getAutoCommit(), wasReadOnly = jdbc.isReadOnly();
                Object queryOnly = null; // as the app set it
                if (!sqlite && wasAuto) {
                    try { jdbc.setReadOnly(true); } catch (SQLException unsupported) { /* the rollback still undoes writes */ }
                    jdbc.setAutoCommit(false);
                }
                try (Statement st = jdbc.createStatement()) {
                    if (sqlite) {
                        try (ResultSet rs = st.executeQuery("PRAGMA query_only")) { queryOnly = rs.next() ? rs.getInt(1) : 0; }
                        st.execute("PRAGMA query_only = ON");
                    }
                    try { st.setQueryTimeout(RUNNER_SECONDS); } catch (SQLException unsupported) { /* no limit then */ }
                    List<Map<String, Object>> rows = new ArrayList<>();
                    int count = 0;
                    try (ResultSet rs = st.executeQuery(sql)) {
                        while (rs.next()) {
                            if (rows.size() < keep) rows.add(jdbcRow(rs));
                            count++;
                        }
                    }
                    return Java8.linkedMap("rows", rows, "count", count);
                } finally {
                    if (queryOnly != null) try (Statement st = jdbc.createStatement()) { st.execute("PRAGMA query_only = " + queryOnly); }
                    // Whatever happened, the app gets its connection back as it was: read-only, it could not write any more
                    if (!sqlite && wasAuto) try {
                        jdbc.rollback();
                    } finally {
                        try {
                            jdbc.setAutoCommit(true);
                        } finally {
                            try { jdbc.setReadOnly(wasReadOnly); } catch (SQLException unsupported) { /* it was never set */ }
                        }
                    }
                }
            } catch (SQLException e) {
                throw new RuntimeException("JDBC query error: " + e.getMessage(), e);
            } finally {
                jdbcLock.unlock();
            }
        }

        /** Runs a statement as it is written and says how many rows it changed. At most 30 seconds on the sqlite3 program. */
        public long statement(String sql) {
            if (jdbc == null) {
                String[] lines = cliRunner("", sql + "\n;\nSELECT changes() AS lyn_changes;").trim().split("\\r?\\n");
                List<Map<String, Object>> last = jsonRows(lines[lines.length - 1].trim());
                Object n = last.isEmpty() ? null : last.get(0).get("lyn_changes");
                return n instanceof Number ? ((Number) n).longValue() : 0L;
            }
            lockJdbc();
            try (Statement st = jdbc.createStatement()) {
                st.execute(sql);
                return Math.max(0, st.getUpdateCount());
            } catch (SQLException e) {
                throw new RuntimeException("JDBC execute error: " + e.getMessage(), e);
            } finally {
                jdbcLock.unlock();
            }
        }

        /**
         * SQL a developer typed, through the sqlite3 program: its own dot-commands are refused, and it can't run on.
         *
         * @param before what Lyn sends ahead of it, commands of the program included
         */
        private String cliRunner(String before, String sql) {
            for (String line : sql.split("\\r?\\n")) {
                if (line.startsWith(".")) throw new IllegalArgumentException("A line can't start with a dot: sqlite3 would read it as one of its own commands");
            }
            ensureWal();
            return waitForOtherTransaction(() -> {
                // A thread that was told to stop doesn't start a statement: the waits below notice only while sqlite3 still runs
                if (Thread.currentThread().isInterrupted()) throw new RuntimeException("SQLite execution was interrupted");
                Process p = null;
                try {
                    p = new ProcessBuilder(cliCommand(true, true)).redirectErrorStream(false).start();
                    final Process running = p;
                    final boolean[] stopped = { false };
                    Thread watch = new Thread(() -> {
                        try {
                            if (!running.waitFor(RUNNER_SECONDS, java.util.concurrent.TimeUnit.SECONDS)) { stopped[0] = true; running.destroyForcibly(); }
                        } catch (InterruptedException done) { /* it ended */ }
                    }, "lyn-studio-sql");
                    watch.setDaemon(true);
                    watch.start();
                    try (OutputStream os = p.getOutputStream()) {
                        // .explain off: EXPLAIN's rows as JSON too, not as the program's own table
                        os.write((".timeout " + BUSY_TIMEOUT_MS + "\n.explain off\n" + before + sql + "\n").getBytes(StandardCharsets.UTF_8));
                    } catch (IOException ended) { /* it stopped at an error: stderr says which */ }
                    final InputStream errors = p.getErrorStream();
                    final String[] stderr = { "" };
                    Thread err = new Thread(() -> {
                        try { stderr[0] = new String(Java8.readAllBytes(errors, 1024 * 1024), StandardCharsets.UTF_8); } catch (IOException ignored) { /* as far as it got */ }
                    }, "lyn-studio-sql-errors");
                    err.setDaemon(true);
                    err.start();
                    byte[] out = Java8.readAllBytes(p.getInputStream(), RUNNER_BYTES);
                    int code = p.waitFor();
                    err.join(2000);
                    watch.interrupt();
                    if (stopped[0]) throw new RuntimeException("Stopped after " + RUNNER_SECONDS + " seconds");
                    // Without the program's own line number: it counts the lines sent before the developer's
                    if (code != 0) throw new RuntimeException("SQLite error: " + stderr[0].trim().split("\\r?\\n", 2)[0]
                        .replaceFirst("^(?:Error: )?(?:(?:Parse|Runtime) error )?near line \\d+: ", ""));
                    return new String(out, StandardCharsets.UTF_8);
                } catch (Java8.TooLargeException e) {
                    throw new RuntimeException("The result is larger than " + RUNNER_BYTES / 1024 / 1024 + " MB: add a LIMIT");
                } catch (IOException e) {
                    throw new RuntimeException("SQLite execution failed: " + e.getMessage(), e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("SQLite execution was interrupted", e);
                } finally {
                    if (p != null && p.isAlive()) p.destroyForcibly();
                }
            });
        }

        public Long insertJdbc(String sql, List<Object> params) { return recorded(this, sql, params, () -> insertAndGetId(sql, params)); }

        private Long insertAndGetId(String sql, List<Object> params) {
            lockJdbc();
            try (PreparedStatement ps = jdbc.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                bindJdbc(ps, params);
                if (ps.executeUpdate() == 0) return null; // a trigger left the row out: the id would be another row's
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (keys.next()) {
                        // PostgreSQL answers the whole row: its id column may not be the first
                        Object v = dialect() == Dialect.POSTGRES ? generatedId(keys) : keys.getObject(1);
                        if (v instanceof Number) return ((Number) v).longValue();
                    }
                }
                return null;
            } catch (SQLException e) {
                throw new RuntimeException("JDBC insert error: " + e.getMessage(), e);
            } finally {
                jdbcLock.unlock();
            }
        }

        private static Object generatedId(ResultSet keys) throws SQLException {
            ResultSetMetaData md = keys.getMetaData();
            for (int i = 1; md != null && i <= md.getColumnCount(); i++) {
                if ("id".equalsIgnoreCase(md.getColumnLabel(i))) return keys.getObject(i);
            }
            return keys.getObject(1);
        }

        private void bindJdbc(PreparedStatement ps, List<Object> params) throws SQLException {
            if (params == null) return;
            for (int i = 0; i < params.size(); i++) ps.setObject(i + 1, params.get(i));
        }

        // ---- Transactions (JDBC connections) ----

        /**
         * Held for each statement on the JDBC connection, and by transaction() from BEGIN to COMMIT: every thread shares
         * the connection, so a write another request made meanwhile would join the transaction and vanish if it rolled
         * back.
         */
        private final java.util.concurrent.locks.ReentrantLock jdbcLock = new java.util.concurrent.locks.ReentrantLock();
        private static final long LOCK_WAIT_SECONDS = 30;

        private void lockJdbc() {
            try {
                if (jdbcLock.tryLock(LOCK_WAIT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)) return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted while waiting for the JDBC connection", e);
            }
            throw new RuntimeException("The JDBC connection was busy with another thread's transaction for " + LOCK_WAIT_SECONDS
                + " s (a transaction() that waits for another thread's write can't finish)");
        }

        /** Levels of transaction() open on this connection: 1 is the outermost, deeper ones are SAVEPOINTs. */
        private volatile int txDepth = 0;
        /** afterCommit() work per open transaction() level (index 0 is the outermost). */
        private final List<List<Runnable>> afterCommitLevels = new ArrayList<>();
        /** afterCommit() work from inside a transaction begun on the JDBC connection itself, run once it ends. */
        private final List<Runnable> deferred = new ArrayList<>();

        /**
         * Runs {@code work} in a transaction and returns its result: COMMIT when it returns, ROLLBACK when it throws
         * (the exception is rethrown). A nested call, or a call inside a transaction begun on the JDBC connection
         * itself, uses a SAVEPOINT. Calls on one connection are serialized, since all threads share it.
         *
         * <p>On the sqlite3 CLI driver, the transaction runs in one sqlite3 process kept open from BEGIN IMMEDIATE to
         * COMMIT; the thread that opened it sends its statements there, and other threads wait for it to end.
         */
        public <T> T transaction(Supplier<T> work) {
            if (jdbc == null) return cliTransaction(work);
            List<Runnable> committed;
            T result;
            lockJdbc();
            try {
                boolean outermost;
                Savepoint savepoint = null;
                try {
                    outermost = txDepth == 0 && jdbc.getAutoCommit();
                    if (outermost) jdbc.setAutoCommit(false);
                    else savepoint = jdbc.setSavepoint();
                } catch (SQLException e) {
                    throw new RuntimeException("JDBC transaction error: " + e.getMessage(), e);
                }
                txDepth++;
                afterCommitLevels.add(new ArrayList<Runnable>());
                try {
                    result = work.get();
                    if (outermost) jdbc.commit();
                    else releaseSavepoint(savepoint);
                } catch (RuntimeException | Error | SQLException e) {
                    try {
                        if (outermost) jdbc.rollback();
                        else jdbc.rollback(savepoint);
                    } catch (SQLException re) {
                        e.addSuppressed(re);
                    }
                    endLevel(outermost); // its afterCommit() work is dropped
                    GENERATION.incrementAndGet(); // what was read or made in it isn't there
                    if (e instanceof SQLException) throw new RuntimeException("JDBC commit error: " + e.getMessage(), e);
                    if (e instanceof Error) throw (Error) e;
                    throw (RuntimeException) e;
                }
                committed = endLevel(outermost);
                if (txDepth > 0) {
                    // A SAVEPOINT was released: its work waits for the enclosing transaction()
                    afterCommitLevels.get(afterCommitLevels.size() - 1).addAll(committed);
                    return result;
                }
            } finally {
                jdbcLock.unlock();
            }
            // Outside the lock; still deferred if a transaction begun on the connection itself is open
            for (Runnable r : committed) afterCommit(r);
            return result;
        }

        /** {@link #transaction(Supplier)} for work with no result. */
        public void transaction(Runnable work) {
            transaction(() -> { work.run(); return null; });
        }

        // ---- Transactions on the sqlite3 CLI driver: one long-lived sqlite3 process per transaction ----

        /** The open transaction's sqlite3 process (null: none); used only by the thread holding jdbcLock. */
        private volatile CliSession cliSession;

        private CliSession cliSessionFor() {
            CliSession s = cliSession;
            return s != null && jdbcLock.isHeldByCurrentThread() ? s : null;
        }

        /** A statement from another thread while a transaction is open waits for it, as on a JDBC connection. */
        private <R> R waitForOtherTransaction(Supplier<R> run) {
            if (cliSession == null) return run.get();
            lockJdbc();
            try {
                return run.get();
            } finally {
                jdbcLock.unlock();
            }
        }

        private <T> T cliTransaction(Supplier<T> work) {
            List<Runnable> committed;
            T result;
            lockJdbc();
            try {
                boolean outermost = txDepth == 0;
                String savepoint = outermost ? null : "lyn_sp_" + (txDepth + 1);
                if (outermost) {
                    ensureWal();
                    cliSession = new CliSession(cliCommand(false, true), BUSY_TIMEOUT_MS);
                    try {
                        cliSession.run("BEGIN IMMEDIATE;", "BEGIN IMMEDIATE;");
                    } catch (RuntimeException e) {
                        cliSession.close();
                        cliSession = null;
                        throw e;
                    }
                } else {
                    cliSession.run("SAVEPOINT " + savepoint + ";", "SAVEPOINT");
                }
                txDepth++;
                afterCommitLevels.add(new ArrayList<Runnable>());
                try {
                    result = work.get();
                    if (outermost) cliSession.run("COMMIT;", "COMMIT;");
                    else cliSession.run("RELEASE SAVEPOINT " + savepoint + ";", "RELEASE SAVEPOINT");
                } catch (RuntimeException | Error e) {
                    try {
                        if (outermost) cliSession.run("ROLLBACK;", "ROLLBACK;");
                        else cliSession.run("ROLLBACK TO SAVEPOINT " + savepoint + "; RELEASE SAVEPOINT " + savepoint + ";", "ROLLBACK TO SAVEPOINT");
                    } catch (RuntimeException re) {
                        e.addSuppressed(re); // closing the process rolls back what is still open
                    }
                    endLevel(outermost);
                    GENERATION.incrementAndGet();
                    throw e;
                }
                committed = endLevel(outermost);
                if (txDepth > 0) {
                    afterCommitLevels.get(afterCommitLevels.size() - 1).addAll(committed);
                    return result;
                }
            } finally {
                jdbcLock.unlock();
            }
            for (Runnable r : committed) afterCommit(r);
            return result;
        }

        private List<Runnable> endLevel(boolean outermost) {
            List<Runnable> level = afterCommitLevels.remove(afterCommitLevels.size() - 1);
            txDepth--;
            if (outermost && jdbc == null) {
                CliSession s = cliSession;
                cliSession = null;
                if (s != null) s.close();
            } else if (outermost) {
                try {
                    jdbc.setAutoCommit(true);
                } catch (SQLException e) {
                    System.err.println("[lyn] could not restore JDBC auto-commit: " + dev.lyn.util.LogText.line(e.getMessage()));
                }
            }
            return level;
        }

        private void releaseSavepoint(Savepoint savepoint) throws SQLException {
            try {
                jdbc.releaseSavepoint(savepoint);
            } catch (SQLFeatureNotSupportedException ignored) {
                // Released at COMMIT anyway
            }
        }

        /**
         * Whether a transaction is open on this connection: one begun by {@link #transaction(Supplier)} (checked
         * first: Lyn's own depth doesn't depend on what the driver reports) or on the JDBC connection directly
         * ({@code setAutoCommit(false)}). On the sqlite3 CLI driver, only transaction() opens one.
         */
        public boolean inTransaction() {
            if (txDepth > 0) return true;
            if (jdbc == null) return false;
            try {
                return !jdbc.getAutoCommit();
            } catch (SQLException e) {
                return false;
            }
        }

        /**
         * Runs {@code work} once the current transaction has committed, or now when none is open. Work registered
         * inside {@link #transaction(Supplier)} is dropped if that transaction (or the SAVEPOINT it was registered
         * in) rolls back. Inside a transaction begun on the JDBC connection itself, Lyn can't see the COMMIT: the work
         * runs once the transaction is over, however it ended, at the next afterCommit() or {@link #flushDeferred()}.
         */
        public void afterCommit(Runnable work) {
            lockJdbc();
            try {
                if (txDepth > 0) {
                    afterCommitLevels.get(afterCommitLevels.size() - 1).add(work);
                    return;
                }
                if (inTransaction()) {
                    deferred.add(work);
                    return;
                }
            } finally {
                jdbcLock.unlock();
            }
            flushDeferred();
            runAfterCommit(work);
        }

        /** Runs work afterCommit() held for a transaction begun on the JDBC connection, if it has ended. */
        public void flushDeferred() {
            List<Runnable> pending;
            lockJdbc();
            try {
                if (deferred.isEmpty() || inTransaction()) return;
                pending = new ArrayList<>(deferred);
                deferred.clear();
            } finally {
                jdbcLock.unlock();
            }
            for (Runnable r : pending) runAfterCommit(r);
        }

        private static void runAfterCommit(Runnable work) {
            try {
                work.run();
            } catch (RuntimeException e) {
                // The data is committed: a failing listener mustn't look like a failed write
                System.err.println("[lyn] afterCommit work failed: " + dev.lyn.util.LogText.line(String.valueOf(e)));
            }
        }
    }

    /**
     * One sqlite3 process kept open for a transaction: statements are written to its stdin, and each ends with a
     * marker query whose row tells where its output stops. Without -bail an error doesn't end the process, so the
     * transaction can still roll back.
     */
    static final class CliSession implements Closeable {
        private final Process process;
        private final BufferedReader out;
        private final Writer in;
        private final String marker = "lyn_end_" + Long.toHexString(new java.security.SecureRandom().nextLong());
        private int seq;

        CliSession(List<String> cmd, int busyTimeoutMs) {
            try {
                process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            } catch (IOException e) {
                throw new RuntimeException("SQLite execution failed: " + e.getMessage(), e);
            }
            out = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            in = new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8);
            run(".timeout " + busyTimeoutMs, ".timeout");
        }

        /** Runs a script; returns its JSON output, or throws the first error it printed. */
        synchronized String run(String script, String template) {
            String end = marker + "_" + (++seq);
            String endRow = "[{\"__lyn_end\":\"" + end + "\"}]";
            try {
                // The lone ';' ends a statement written without one, so the marker query is a statement of its own
                IOException unsent = null;
                try {
                    in.write(script + "\n;\nSELECT '" + end + "' AS __lyn_end;\n");
                    in.flush();
                } catch (IOException ended) { unsent = ended; /* the program is gone: what it printed says why */ }
                StringBuilder rows = new StringBuilder();
                String error = null;
                String line;
                while ((line = out.readLine()) != null) {
                    if (line.equals(endRow)) {
                        if (error != null) {
                            throw new RuntimeException("SQLite error: " + Conn.redactStderr(error) + " (SQL: " + template + ")");
                        }
                        return rows.toString();
                    }
                    if (error == null && !line.startsWith("[") && !line.startsWith("{")) error = line;
                    else if (error == null) rows.append(line).append('\n');
                }
                if (unsent != null && error == null) throw unsent;
                throw new RuntimeException("SQLite process ended in a transaction" + (error != null ? ": " + Conn.redactStderr(error) : ""));
            } catch (IOException e) {
                throw new RuntimeException("SQLite execution failed: " + e.getMessage(), e);
            }
        }

        @Override
        public void close() {
            try { in.close(); } catch (IOException ignored) {}
            try {
                if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly();
            } catch (InterruptedException e) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
    }

    public static final class Query {
        private static final Set<String> ALLOWED_OPS = Java8.setOf("=", "!=", "<>", "<", "<=", ">", ">=", "LIKE", "NOT LIKE", "IN", "NOT IN");
        private static final java.util.regex.Pattern EXPR = java.util.regex.Pattern.compile(
            "(?i)\\s*(?:(count|sum|avg|min|max)\\(\\s*([A-Za-z0-9_.*]+)\\s*\\)|([A-Za-z0-9_.*]+))(?:\\s+as\\s+([A-Za-z0-9_]+))?\\s*");
        private final Conn conn;
        private final String table;
        private List<String> cols = Java8.listOf("*");
        private final List<String> joins = new ArrayList<>();
        private String always; // what holds for every row whatever where() and orWhere() say: a model's soft deletes
        private final List<String> wheres = new ArrayList<>();
        private final List<Object> params = new ArrayList<>();
        private final List<String> groups = new ArrayList<>();
        private final List<String> havings = new ArrayList<>();
        private final List<Object> havingParams = new ArrayList<>();
        private final List<String> orders = new ArrayList<>();
        private Integer limitVal, offsetVal;
        private boolean forUpdate;

        public Query(Conn conn, String table) { this.conn = conn; this.table = table; }

        /** Columns, each with an optional alias: {@code "title"}, {@code "users.name as author"}, {@code "count(*) as total"}. */
        public Query select(String... c) { this.cols = Arrays.asList(c); return this; }

        /** A column or count/sum/avg/min/max of one, quoted; aliases only where they mean something (select). */
        private String expr(String text, boolean alias) {
            java.util.regex.Matcher m = EXPR.matcher(text == null ? "" : text);
            if (!m.matches() || (m.group(4) != null && !alias)) {
                throw new IllegalArgumentException("Invalid SQL identifier: " + LynDb.preview(String.valueOf(text)));
            }
            String fn = m.group(1);
            String sql = fn != null ? fn.toUpperCase(Locale.ROOT) + "(" + conn.quoteColumn(m.group(2)) + ")" : conn.quoteColumn(m.group(3));
            return m.group(4) == null ? sql : sql + " AS " + conn.quoteIdent(m.group(4));
        }

        // ---- Joins ----

        /** {@code table("notes").join("users", "users.id", "=", "notes.user_id")} */
        public Query join(String other, String left, String op, String right) { return addJoin("INNER JOIN", other, left, op, right); }
        public Query join(String other, String left, String right) { return join(other, left, "=", right); }
        public Query leftJoin(String other, String left, String op, String right) { return addJoin("LEFT JOIN", other, left, op, right); }
        public Query leftJoin(String other, String left, String right) { return leftJoin(other, left, "=", right); }

        private Query addJoin(String kind, String other, String left, String op, String right) {
            if (!Java8.setOf("=", "!=", "<>", "<", "<=", ">", ">=").contains(op)) {
                throw new IllegalArgumentException("Invalid join operator: " + LynDb.preview(String.valueOf(op)));
            }
            joins.add(" " + kind + " " + conn.quoteIdent(other) + " ON " + conn.quoteColumn(left) + " " + op + " " + conn.quoteColumn(right));
            return this;
        }

        // ---- Conditions ----

        /** Adds a condition; the first of a query or group has no AND/OR before it. */
        private Query cond(String glue, String sql, Collection<?> values) {
            wheres.add(wheres.isEmpty() ? sql : glue + " " + sql);
            params.addAll(values);
            return this;
        }

        public Query where(String col, Object val) { return where(col, "=", val); }
        public Query where(String col, String op, Object val) { return compare("AND", col, op, val); }

        /** OR applies to everything before it, as in SQL: use {@link #whereGroup} for parentheses. */
        public Query orWhere(String col, Object val) { return orWhere(col, "=", val); }
        public Query orWhere(String col, String op, Object val) { return compare("OR", col, op, val); }

        private Query compare(String glue, String col, String op, Object val) {
            String u = String.valueOf(op).replaceAll("^\\s+|\\s+$", "").replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
            if (!ALLOWED_OPS.contains(u)) { // (read as "=", a delete would remove other rows than meant)
                throw new IllegalArgumentException("Unknown operator \"" + LynDb.preview(String.valueOf(op)) + "\", use one of: = != <> < <= > >= LIKE, NOT LIKE, IN, NOT IN");
            }
            String c = conn.quoteColumn(col);
            if (u.endsWith("IN")) {
                Collection<?> list = val instanceof Collection<?> ? (Collection<?>) val : Collections.singletonList(val);
                if (list.isEmpty()) return cond(glue, u.equals("IN") ? "1 = 0" : "1 = 1", list);
                return cond(glue, c + " " + u + " (" + String.join(", ", Collections.nCopies(list.size(), "?")) + ")", list);
            }
            return cond(glue, c + " " + u + " ?", Collections.singletonList(val));
        }

        public Query whereIn(String col, Collection<?> values) { return where(col, "IN", values); }
        public Query whereNotIn(String col, Collection<?> values) { return where(col, "NOT IN", values); }
        public Query whereNull(String col) { return cond("AND", conn.quoteColumn(col) + " IS NULL", Collections.emptyList()); }
        public Query whereNotNull(String col) { return cond("AND", conn.quoteColumn(col) + " IS NOT NULL", Collections.emptyList()); }

        /** Conditions in parentheses: {@code .where("done", false).whereGroup(q -> q.where("a", 1).orWhere("b", 2))}. */
        public Query whereGroup(java.util.function.Consumer<Query> conditions) {
            Query g = new Query(conn, table);
            conditions.accept(g);
            return g.wheres.isEmpty() ? this : cond("AND", "(" + String.join(" ", g.wheres) + ")", g.params);
        }

        private String whereSql() {
            String own = String.join(" ", wheres);
            if (always == null) return wheres.isEmpty() ? "" : " WHERE " + own;
            // (in brackets, or an orWhere() would be beside what always holds)
            return " WHERE " + always + (wheres.isEmpty() ? "" : wheres.size() == 1 ? " AND " + own : " AND (" + own + ")");
        }

        // ---- Grouping, order, paging ----

        public Query groupBy(String... columns) {
            for (String c : columns) groups.add(conn.quoteColumn(c));
            return this;
        }

        /** {@code having("count(*)", ">", 5)} */
        public Query having(String expr, String op, Object val) {
            if (!Java8.setOf("=", "!=", "<>", "<", "<=", ">", ">=").contains(op)) {
                throw new IllegalArgumentException("Invalid having operator: " + LynDb.preview(String.valueOf(op)));
            }
            havings.add(expr(expr, false) + " " + op + " ?");
            havingParams.add(val);
            return this;
        }

        public Query orderBy(String col, String dir) {
            String d = "DESC".equalsIgnoreCase(dir) ? "DESC" : "ASC";
            orders.add(conn.quoteColumn(col) + " " + d);
            return this;
        }

        public Query limit(int n) { this.limitVal = n; return this; }
        public Query offset(int n) { this.offsetVal = n; return this; }

        /**
         * Locks the rows until the transaction ends (PostgreSQL, MySQL). SQLite has no row locks: transaction() on its
         * CLI driver already holds the one write lock.
         */
        public Query lockForUpdate() { this.forUpdate = true; return this; }

        private String fromSql() { return " FROM " + conn.quoteIdent(table) + String.join("", joins); }

        private String groupSql() {
            return (groups.isEmpty() ? "" : " GROUP BY " + String.join(", ", groups))
                + (havings.isEmpty() ? "" : " HAVING " + String.join(" AND ", havings));
        }

        private List<Object> selectParams() {
            List<Object> all = new ArrayList<>(params);
            all.addAll(havingParams);
            return all;
        }

        private String buildSelectSql() {
            List<String> qCols = new ArrayList<>();
            for (String c : cols) qCols.add(expr(c, true));
            StringBuilder sb = new StringBuilder("SELECT ").append(String.join(", ", qCols))
                .append(fromSql()).append(whereSql()).append(groupSql());
            if (!orders.isEmpty()) sb.append(" ORDER BY ").append(String.join(", ", orders));
            if (limitVal != null) sb.append(" LIMIT ").append(limitVal);
            else if (offsetVal != null && conn.dialect() == Dialect.SQLITE) sb.append(" LIMIT -1"); // OFFSET needs a LIMIT there
            else if (offsetVal != null && conn.dialect() == Dialect.MYSQL) sb.append(" LIMIT 18446744073709551615");
            if (offsetVal != null) sb.append(" OFFSET ").append(offsetVal);
            if (forUpdate && conn.dialect() != Dialect.SQLITE) sb.append(" FOR UPDATE");
            return sb.toString();
        }

        public List<Map<String, Object>> get() { return conn.query(buildSelectSql(), selectParams()); }
        public Map<String, Object> first() {
            Integer own = limitVal;
            limitVal = 1;
            try {
                List<Map<String, Object>> rows = get();
                return rows.isEmpty() ? null : rows.get(0);
            } finally {
                limitVal = own; // the query may be used again, for an update() for example
            }
        }

        /** One column's values, in row order: {@code table("notes").where("done", true).pluck("title")}. */
        public List<Object> pluck(String col) {
            cols = Java8.listOf(col);
            List<Object> out = new ArrayList<>();
            for (Map<String, Object> row : get()) out.add(row.isEmpty() ? null : row.values().iterator().next());
            return out;
        }

        /** Rows that match (groups, after groupBy). */
        public int count() {
            String sql = groups.isEmpty()
                ? "SELECT COUNT(*) AS " + conn.quoteIdent("cnt") + fromSql() + whereSql()
                : "SELECT COUNT(*) AS " + conn.quoteIdent("cnt") + " FROM (SELECT 1 AS one" + fromSql() + whereSql() + groupSql() + ") lyn_groups";
            Map<String, Object> row = conn.queryOne(sql, groups.isEmpty() ? params : selectParams());
            return (row != null && row.get("cnt") instanceof Number) ? ((Number) row.get("cnt")).intValue() : 0;
        }

        /** sum/avg of no rows is null, as in SQL. */
        public Number sum(String col) { return (Number) aggregate("sum", col); }
        public Number avg(String col) { return (Number) aggregate("avg", col); }
        public Object min(String col) { return aggregate("min", col); }
        public Object max(String col) { return aggregate("max", col); }

        private Object aggregate(String fn, String col) {
            Map<String, Object> row = conn.queryOne("SELECT " + expr(fn + "(" + col + ")", false) + " AS " + conn.quoteIdent("agg") + fromSql() + whereSql(), params);
            return row == null ? null : row.get("agg");
        }

        public boolean exists() { return count() > 0; }

        /**
         * Inserts each row, or updates the row that has the same {@code uniqueBy} values (they need a unique index):
         * {@code upsert(rows, listOf("email"), listOf("name"))}. ON CONFLICT on SQLite and PostgreSQL, ON DUPLICATE KEY
         * UPDATE on MySQL (which looks at every unique index of the table).
         */
        public void upsert(Collection<? extends Map<String, Object>> rows, Collection<String> uniqueBy, Collection<String> update) {
            if (rows.isEmpty()) return;
            if (uniqueBy.isEmpty()) throw new IllegalArgumentException("upsert needs the columns of a unique index");
            Dialect d = conn.dialect();
            if (d == Dialect.OTHER) {
                throw new UnsupportedOperationException("upsert is for SQLite, PostgreSQL and MySQL: use your database's MERGE through execute()");
            }
            List<String> keys = new ArrayList<>(rows.iterator().next().keySet());
            List<Object> vals = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                if (!r.keySet().equals(new HashSet<>(keys))) throw new IllegalArgumentException("Every upserted row needs the same columns");
                for (String k : keys) vals.add(r.get(k));
            }
            String one = "(" + String.join(", ", Collections.nCopies(keys.size(), "?")) + ")";
            StringBuilder sb = new StringBuilder("INSERT INTO ").append(conn.quoteIdent(table)).append(" (")
                .append(quoted(keys)).append(") VALUES ").append(String.join(", ", Collections.nCopies(rows.size(), one)));
            String unique = quoted(uniqueBy);
            if (d == Dialect.MYSQL) {
                String first = conn.quoteIdent(uniqueBy.iterator().next());
                sb.append(" ON DUPLICATE KEY UPDATE ").append(update.isEmpty() ? first + " = " + first
                    : update.stream().map(c -> conn.quoteIdent(c) + " = VALUES(" + conn.quoteIdent(c) + ")").collect(Collectors.joining(", ")));
            } else {
                sb.append(" ON CONFLICT (").append(unique).append(") ").append(update.isEmpty() ? "DO NOTHING"
                    : "DO UPDATE SET " + update.stream().map(c -> conn.quoteIdent(c) + " = excluded." + conn.quoteIdent(c)).collect(Collectors.joining(", ")));
            }
            conn.execute(sb.append(';').toString(), vals);
        }

        /** Updates every column that isn't in {@code uniqueBy}. */
        public void upsert(Collection<? extends Map<String, Object>> rows, Collection<String> uniqueBy) {
            if (rows.isEmpty()) return;
            List<String> update = new ArrayList<>(rows.iterator().next().keySet());
            update.removeAll(uniqueBy);
            upsert(rows, uniqueBy, update);
        }

        public void upsert(Map<String, Object> row, String... uniqueBy) {
            upsert(Collections.singletonList(row), Arrays.asList(uniqueBy));
        }

        private String quoted(Collection<String> names) {
            return names.stream().map(conn::quoteIdent).collect(Collectors.joining(", "));
        }

        /** update() and delete() would leave these out of the SQL, and change every row that the conditions match. */
        private void plainOnly(String what) {
            String part = !joins.isEmpty() ? "join()" : !groups.isEmpty() ? "groupBy()" : !havings.isEmpty() ? "having()"
                : limitVal != null ? "limit()" : offsetVal != null ? "offset()" : null;
            if (part != null) throw new IllegalStateException(what + " can't follow " + part + ", which it would ignore: read the ids of the rows first, then use whereIn(\"id\", ids)");
        }

        /** The new row's id; null when the database made none, or a trigger left the row out. */
        public Long insert(Map<String, Object> attrs) {
            List<String> keys = new ArrayList<>(attrs.keySet());
            List<String> qCols = keys.stream().map(conn::quoteIdent).collect(Collectors.toList());
            List<Object> vals = keys.stream().map(attrs::get).collect(Collectors.toList());
            String qs = String.join(", ", Collections.nCopies(keys.size(), "?"));
            String sql = "INSERT INTO " + conn.quoteIdent(table) + " (" + String.join(", ", qCols) + ") VALUES (" + qs + ");";
            if (!conn.isJdbc()) {
                Map<String, Object> row = conn.queryOne(sql + " SELECT last_insert_rowid() AS id WHERE changes() > 0;", vals);
                return (row != null && row.get("id") instanceof Number) ? ((Number) row.get("id")).longValue() : null;
            }
            return conn.insertJdbc(sql, vals);
        }

        public boolean update(Map<String, Object> attrs) {
            plainOnly("update()");
            List<Object> vals = new ArrayList<>();
            return conn.execute(updateSql(attrs, vals), vals);
        }

        /** {@link #update} that says how many rows it changed: 0 when none matched, or a trigger kept them as they were. */
        public int updateCount(Map<String, Object> attrs) {
            plainOnly("updateCount()");
            List<Object> vals = new ArrayList<>();
            return conn.change(updateSql(attrs, vals), vals);
        }

        private String updateSql(Map<String, Object> attrs, List<Object> vals) {
            List<String> keys = new ArrayList<>(attrs.keySet());
            List<String> sets = keys.stream().map(k -> conn.quoteIdent(k) + " = ?").collect(Collectors.toList());
            for (String k : keys) vals.add(attrs.get(k));
            vals.addAll(params);
            return "UPDATE " + conn.quoteIdent(table) + " SET " + String.join(", ", sets) + whereSql();
        }

        public boolean delete() {
            plainOnly("delete()");
            return conn.execute("DELETE FROM " + conn.quoteIdent(table) + whereSql(), params);
        }

        /** {@link #delete} that says how many rows it deleted: 0 when none matched, or a trigger kept them. */
        public int deleteCount() {
            plainOnly("deleteCount()");
            return conn.change("DELETE FROM " + conn.quoteIdent(table) + whereSql(), params);
        }
    }

    public static final class Model {
        private final String tableName;
        private final String liveChannel;
        private Set<String> fillable;
        private Set<String> guarded;
        private boolean unguarded;

        public Model(String tableName, String liveChannel) {
            this.tableName = tableName;
            this.liveChannel = liveChannel;
        }

        /** Columns create()/updateById() may write (an allow-list). Required unless guarded() opts out. */
        public Model fillable(String... columns) {
            this.fillable = new LinkedHashSet<>(Arrays.asList(columns));
            return this;
        }

        /**
         * Columns create()/updateById() must never write. {@code guarded()} with no columns means "everything is
         * assignable": only for models that never receive client input.
         */
        public Model guarded(String... columns) {
            this.guarded = new LinkedHashSet<>(Arrays.asList(columns));
            this.unguarded = columns.length == 0;
            return this;
        }

        private final Set<String> hidden = new LinkedHashSet<>();
        private final Map<String, Relation> relations = new LinkedHashMap<>();
        private boolean softDeletes;
        private boolean timestamps;

        /** Columns the model's rows never hold (password hashes, tokens), so they can't reach a page or JSON. */
        public Model hidden(String... columns) { hidden.addAll(Arrays.asList(columns)); return this; }

        /** destroy() sets deleted_at; query(), all() and find() leave those rows out. restore(id) brings one back. */
        public Model softDeletes() { this.softDeletes = true; return this; }

        /** create() and updateById() set created_at / updated_at (ISO-8601 UTC). */
        public Model timestamps() { this.timestamps = true; return this; }

        private static final class Relation {
            final Model model; final String localKey, otherKey; final boolean many;
            Relation(Model model, String localKey, String otherKey, boolean many) {
                this.model = model; this.localKey = localKey; this.otherKey = otherKey; this.many = many;
            }
        }

        /** {@code notes.belongsTo("user", users, "user_id")}: each note's "user" is the users row its user_id names. */
        public Model belongsTo(String name, Model other, String foreignKey) { return relate(name, new Relation(other, foreignKey, "id", false)); }
        /** {@code users.hasMany("notes", notes, "user_id")}: each user's "notes" is the list of rows pointing at it. */
        public Model hasMany(String name, Model other, String foreignKey) { return relate(name, new Relation(other, "id", foreignKey, true)); }
        public Model hasOne(String name, Model other, String foreignKey) { return relate(name, new Relation(other, "id", foreignKey, false)); }
        private Model relate(String name, Relation r) { relations.put(name, r); return this; }

        /** Rows of the table (without soft-deleted ones, whatever orWhere() says). Its get() answers plain rows: {@link #load} hides and relates. */
        public Query query() {
            Query q = LynDb.table(tableName);
            if (softDeletes) q.always = q.conn.quoteColumn("deleted_at") + " IS NULL";
            return q;
        }
        /** With soft-deleted rows. */
        public Query withTrashed() { return LynDb.table(tableName); }

        /** {@code notes.all("user", "comments.author")}: one query per relation, not one per row. */
        public List<Map<String, Object>> all(String... with) { return load(query().get(), with); }

        public Map<String, Object> find(Object id, String... with) {
            List<Map<String, Object>> rows = load(query().where("id", id).limit(1).get(), with);
            return rows.isEmpty() ? null : rows.get(0);
        }

        /** Loads relations into rows read with query(), then drops hidden columns: {@code notes.load(notes.query().limit(10).get(), "user")}. */
        public List<Map<String, Object>> load(List<Map<String, Object>> rows, String... with) {
            Map<String, List<String>> nested = new LinkedHashMap<>();
            for (String w : with) {
                int dot = w.indexOf('.');
                List<String> deeper = nested.computeIfAbsent(dot < 0 ? w : w.substring(0, dot), k -> new ArrayList<>());
                if (dot >= 0) deeper.add(w.substring(dot + 1));
            }
            for (Map.Entry<String, List<String>> e : nested.entrySet()) {
                Relation r = relations.get(e.getKey());
                if (r == null) throw new IllegalArgumentException("Model '" + tableName + "' has no relation '" + preview(e.getKey()) + "'");
                Map<String, Object> keys = new LinkedHashMap<>();
                for (Map<String, Object> row : rows) {
                    Object k = row.get(r.localKey);
                    if (k != null) keys.put(String.valueOf(k), k);
                }
                List<Map<String, Object>> found = new ArrayList<>();
                List<Object> all = new ArrayList<>(keys.values());
                for (int i = 0; i < all.size(); i += 500) {
                    found.addAll(r.model.query().whereIn(r.otherKey, all.subList(i, Math.min(all.size(), i + 500))).get());
                }
                // The key a related row is found by, read before load() drops its hidden columns
                Map<String, List<Map<String, Object>>> byKey = new HashMap<>();
                for (Map<String, Object> f : found) byKey.computeIfAbsent(String.valueOf(f.get(r.otherKey)), k -> new ArrayList<>()).add(f);
                r.model.load(found, e.getValue().toArray(new String[0]));
                for (Map<String, Object> row : rows) {
                    List<Map<String, Object>> mine = byKey.get(String.valueOf(row.get(r.localKey)));
                    if (r.many) row.put(e.getKey(), mine == null ? new ArrayList<Map<String, Object>>() : new ArrayList<>(mine));
                    else row.put(e.getKey(), mine == null ? null : mine.get(0));
                }
            }
            for (Map<String, Object> row : rows) row.keySet().removeIf(c -> containsIgnoreCase(hidden, c));
            return rows;
        }

        public Map<String, Object> create(Map<String, Object> attrs) {
            Map<String, Object> values = assignable(attrs);
            if (timestamps) {
                String now = Instant.now().toString();
                values.put("created_at", now);
                values.put("updated_at", now);
            }
            Long id = query().insert(values);
            notifyChange("create", id);
            return id != null ? find(id) : load(new ArrayList<>(Collections.singletonList(values))).get(0);
        }

        public Map<String, Object> updateById(Object id, Map<String, Object> attrs) {
            Map<String, Object> values = assignable(attrs);
            if (timestamps) values.put("updated_at", Instant.now().toString());
            query().where("id", id).update(values);
            notifyChange("update", id);
            return find(id);
        }

        /** Brings back a soft-deleted row. */
        public Map<String, Object> restore(Object id) {
            if (!softDeletes) throw new IllegalStateException("Model '" + tableName + "' has no softDeletes()");
            withTrashed().where("id", id).update(Collections.<String, Object>singletonMap("deleted_at", null));
            notifyChange("restore", id);
            return find(id);
        }

        /**
         * Mass-assignment guard: closed by default. Every key must be a plain column name, listed in fillable (when
         * set) and not guarded. Violations throw instead of being dropped, so a bug or an attack is visible.
         */
        Map<String, Object> assignable(Map<String, Object> attrs) {
            if (fillable == null && guarded == null) {
                throw new IllegalStateException("Model '" + tableName + "' has no fillable(...) columns: declare them, "
                    + "or call guarded() to allow every column (see docs/database.md, Mass assignment)");
            }
            Map<String, Object> out = new LinkedHashMap<>();
            if (attrs == null) return out;
            for (Map.Entry<String, Object> e : attrs.entrySet()) {
                String col = e.getKey();
                if (col == null || !Conn.IDENT.matcher(col).matches()) {
                    throw new dev.lyn.LynErrors.HttpError("Invalid column name for " + tableName + ": " + preview(String.valueOf(col)), 400);
                }
                if (guarded != null && !unguarded && containsIgnoreCase(guarded, col)) {
                    throw new dev.lyn.LynErrors.HttpError("Column '" + col + "' of " + tableName + " is guarded", 400);
                }
                if (fillable != null && !containsIgnoreCase(fillable, col)) {
                    throw new dev.lyn.LynErrors.HttpError("Column '" + col + "' of " + tableName + " is not fillable", 400);
                }
                out.put(col, e.getValue());
            }
            if (out.isEmpty()) throw new dev.lyn.LynErrors.HttpError("No columns to write for " + tableName, 400);
            return out;
        }

        private static boolean containsIgnoreCase(Set<String> set, String col) {
            for (String c : set) if (c.equalsIgnoreCase(col)) return true;
            return false;
        }

        public boolean destroy(Object id) {
            if (softDeletes) query().where("id", id).update(Java8.<String, Object>mapOf("deleted_at", Instant.now().toString()));
            else query().where("id", id).delete();
            notifyChange("delete", id);
            return true;
        }

        private void notifyChange(String action, Object id) {
            if (liveChannel != null && !liveChannel.isEmpty()) {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("action", action);
                p.put("id", id);
                // Not before COMMIT: subscribers would re-read a row that isn't visible yet, or that a ROLLBACK undoes
                LynDb.connection().afterCommit(() -> LiveHub.global().notify(liveChannel, p));
            }
        }
    }

    static String preview(String s) {
        String t = s.replaceAll("[\\x00-\\x1f\\x7f]", "?");
        return t.length() > 64 ? t.substring(0, 64) + "…" : t;
    }

    /**
     * A migration in the app's database/migrations/ ({@code lynk make:migration} writes one): {@code lynk migrate} runs every class that
     * implements it and hasn't run yet, in the order of their names (M20261218120000_create_notes).
     */
    public interface Migration {
        void up(Conn db);
        default void down(Conn db) { throw new UnsupportedOperationException(getClass().getSimpleName() + " has no down()"); }
    }

    public static final class Migrator {
        private final Conn conn;

        public Migrator() { this(LynDb.connection()); }
        public Migrator(Conn conn) { this.conn = conn; }

        private String table() { return conn.quoteIdent("_lyn_migrations"); }

        private void ensureTable() {
            // MySQL can't index TEXT without a length, nor H2 a CLOB; names are quoted because H2 folds bare ones to upper case
            String type = conn.dialect() == Dialect.MYSQL || conn.dialect() == Dialect.OTHER ? "VARCHAR(190)" : "TEXT";
            conn.execute("CREATE TABLE IF NOT EXISTS " + table() + " (" + conn.quoteIdent("name") + " " + type + " PRIMARY KEY, "
                + conn.quoteIdent("applied_at") + " " + type + " NOT NULL, " + conn.quoteIdent("batch") + " INTEGER);");
            // Tables made by v0.7.3 and before have no batch: what they list stays as it is, each a batch of its own
            if (!hasBatches()) conn.execute("ALTER TABLE " + table() + " ADD COLUMN " + conn.quoteIdent("batch") + " INTEGER;");
        }

        private boolean hasBatches() {
            for (String c : conn.columns("_lyn_migrations")) if (c.equalsIgnoreCase("batch")) return true;
            return false;
        }

        private void record(String name, int batch) {
            conn.execute("INSERT INTO " + table() + " (" + conn.quoteIdent("name") + ", " + conn.quoteIdent("applied_at") + ", "
                + conn.quoteIdent("batch") + ") VALUES (?, ?, ?);", Java8.<Object>listOf(name, Instant.now().toString(), batch));
        }

        private boolean isRecorded(String name) { return conn.table("_lyn_migrations").where("name", name).exists(); }

        private int nextBatch() {
            int last = 0;
            for (Integer b : batches().values()) if (b != null) last = Math.max(last, b);
            return last + 1;
        }

        /** The batch (one run of migrate) each applied migration was in; null for one recorded before batches were kept. */
        private Map<String, Integer> batches() {
            Map<String, Integer> out = new LinkedHashMap<>();
            if (!conn.hasTable("_lyn_migrations")) return out;
            boolean known = hasBatches();
            for (Map<String, Object> r : (known ? conn.table("_lyn_migrations").select("name", "batch") : conn.table("_lyn_migrations").select("name")).get()) {
                out.put(String.valueOf(r.get("name")), r.get("batch") instanceof Number ? ((Number) r.get("batch")).intValue() : null);
            }
            return out;
        }

        /** Each migration of the app and each one applied: {@code migration, status ("ran" or "pending"), batch, ran_at}. */
        public List<Map<String, Object>> status(Map<String, ? extends Migration> migrations) {
            Map<String, String> applied = applied();
            Map<String, Integer> batches = batches();
            Set<String> names = new TreeSet<>(migrations.keySet());
            names.addAll(applied.keySet());
            List<Map<String, Object>> out = new ArrayList<>();
            for (String n : names) {
                out.add(Java8.linkedMap("migration", n, "status", applied.containsKey(n) ? "ran" : "pending", "batch", batches.get(n), "ran_at", applied.get(n)));
            }
            return out;
        }

        /** Runs down() of the last batch: everything the last migrate() ran, newest first. */
        public List<String> rollbackBatch(Map<String, ? extends Migration> migrations) {
            Map<String, Integer> batches = batches();
            List<String> names = new ArrayList<>(applied().keySet());
            if (names.isEmpty()) return names;
            Integer last = batches.get(names.get(names.size() - 1));
            int steps = 0;
            for (int i = names.size() - 1; i >= 0 && last != null && last.equals(batches.get(names.get(i))); i--) steps++;
            return rollback(migrations, Math.max(1, steps));
        }

        /** Names already applied with the time, oldest first. Creates nothing. */
        public Map<String, String> applied() {
            Map<String, String> out = new LinkedHashMap<>();
            if (!conn.hasTable("_lyn_migrations")) return out;
            List<Map<String, Object>> rows = conn.table("_lyn_migrations").select("name", "applied_at").get();
            rows.sort(Comparator.comparing((Map<String, Object> r) -> instant(r.get("applied_at"))).thenComparing(r -> String.valueOf(r.get("name"))));
            for (Map<String, Object> r : rows) out.put(String.valueOf(r.get("name")), String.valueOf(r.get("applied_at")));
            return out;
        }

        private static Instant instant(Object v) {
            try { return Instant.parse(String.valueOf(v)); } catch (java.time.format.DateTimeParseException e) { return Instant.EPOCH; }
        }

        /** Raw SQL per name, in the map's order; each runs once. */
        public List<String> run(Map<String, String> migrations) {
            ensureTable();
            Set<String> applied = applied().keySet();
            int batch = nextBatch();
            List<String> ran = new ArrayList<>();
            for (Map.Entry<String, String> e : migrations.entrySet()) {
                if (applied.contains(e.getKey())) continue;
                try {
                    conn.execute(e.getValue());
                    record(e.getKey(), batch);
                } catch (RuntimeException | Error failed) {
                    throw migrationFailed(e.getKey(), failed, "Before it ran: ", ran);
                }
                ran.add(e.getKey());
            }
            return ran;
        }

        /**
         * Runs the up() of each migration that hasn't run, by name, each in a transaction with its own record: one that
         * throws (the error names it) leaves nothing behind (except on MySQL, which commits at every CREATE or ALTER) and stops the rest.
         */
        public List<String> migrate(Map<String, ? extends Migration> migrations) {
            ensureTable();
            Set<String> applied = applied().keySet();
            int batch = nextBatch();
            List<String> ran = new ArrayList<>();
            for (Map.Entry<String, ? extends Migration> e : new TreeMap<>(migrations).entrySet()) {
                if (applied.contains(e.getKey())) continue;
                boolean[] mine = { false };
                try {
                    conn.transaction(() -> {
                        if (isRecorded(e.getKey())) return; // another thread or process ran it while this one waited
                        e.getValue().up(conn);
                        record(e.getKey(), batch);
                        mine[0] = true;
                    });
                } catch (RuntimeException | Error failed) {
                    throw migrationFailed(e.getKey(), failed, "Before it ran: ", ran);
                }
                if (mine[0]) ran.add(e.getKey());
            }
            return ran;
        }

        /** Runs down() of the last {@code steps} migrations applied, newest first. */
        public List<String> rollback(Map<String, ? extends Migration> migrations, int steps) {
            List<String> names = new ArrayList<>(applied().keySet());
            Collections.reverse(names);
            List<String> back = new ArrayList<>();
            for (String name : names) {
                if (back.size() >= steps) break;
                Migration m = migrations.get(name);
                if (m == null) throw new IllegalStateException("Can't roll back " + name + ": no class in the migrations folder has this name");
                boolean[] mine = { false };
                try {
                    conn.transaction(() -> {
                        if (!isRecorded(name)) return; // rolled back by another one meanwhile
                        m.down(conn);
                        conn.table("_lyn_migrations").where("name", name).delete();
                        mine[0] = true;
                    });
                } catch (RuntimeException | Error failed) {
                    throw migrationFailed(name, failed, "Before it was rolled back: ", back);
                }
                if (mine[0]) back.add(name);
            }
            return back;
        }

        /** The error of a migration with its name, and what the same call did before it: those stay. An error's own status stays too. */
        private static RuntimeException migrationFailed(String name, Throwable e, String doneBefore, List<String> done) {
            String message = name + " failed: " + (e.getMessage() == null ? e.toString() : e.getMessage())
                + (done.isEmpty() ? "" : "\n" + doneBefore + String.join(", ", done));
            if (!(e instanceof dev.lyn.LynErrors.HttpError)) return new RuntimeException(message, e);
            RuntimeException same = new dev.lyn.LynErrors.HttpError(message, ((dev.lyn.LynErrors.HttpError) e).status);
            same.initCause(e);
            return same;
        }
    }

    /**
     * Tables written once for every database: {@code LynDb.Schema.create("notes", t -> { t.id(); t.string("title"); })}.
     * Columns are NOT NULL unless nullable().
     */
    public static final class Schema {
        private Schema() {}

        public static void create(String table, java.util.function.Consumer<Table> define) { create(connection(), table, define); }

        public static void create(Conn db, String table, java.util.function.Consumer<Table> define) {
            Table t = new Table(db, table, false);
            define.accept(t);
            List<String> parts = new ArrayList<>();
            for (Column c : t.columns) parts.add(c.sql());
            for (Column c : t.columns) if (c.refTable != null) parts.add("FOREIGN KEY (" + db.quoteIdent(c.name) + ")" + c.referencesSql());
            if (parts.isEmpty()) throw new IllegalArgumentException("Table " + table + " has no columns");
            db.execute("CREATE TABLE " + db.quoteIdent(table) + " (" + String.join(", ", parts) + ");");
            t.finish();
        }

        /** Adds (and drops) columns and indexes of a table that exists. A column added to a table with rows needs nullable() or defaultTo(). */
        public static void table(String table, java.util.function.Consumer<Table> define) { table(connection(), table, define); }

        public static void table(Conn db, String table, java.util.function.Consumer<Table> define) {
            Table t = new Table(db, table, true);
            define.accept(t);
            String alter = "ALTER TABLE " + db.quoteIdent(table) + " ";
            for (Column c : t.columns) {
                boolean inline = c.refTable != null && db.dialect() == Dialect.SQLITE; // SQLite has no ADD FOREIGN KEY
                db.execute(alter + "ADD COLUMN " + c.sql() + (inline ? c.referencesSql() : "") + ";");
                if (c.refTable != null && !inline) db.execute(alter + "ADD FOREIGN KEY (" + db.quoteIdent(c.name) + ")" + c.referencesSql() + ";");
            }
            t.finish();
            for (String c : t.dropped) db.execute(alter + "DROP COLUMN " + db.quoteIdent(c) + ";");
        }

        public static void drop(String table) { drop(connection(), table); }
        public static void drop(Conn db, String table) { db.execute("DROP TABLE IF EXISTS " + db.quoteIdent(table) + ";"); }

        public static final class Table {
            private final Conn db;
            private final String name;
            private final boolean alter;
            private final List<Column> columns = new ArrayList<>();
            private final List<String> dropped = new ArrayList<>();
            private final List<String[]> indexes = new ArrayList<>();

            private Table(Conn db, String name, boolean alter) { this.db = db; this.name = name; this.alter = alter; }

            private Column add(String col, String type) {
                Column c = new Column(this, col, type);
                columns.add(c);
                return c;
            }

            private String per(String sqlite, String postgres, String mysql, String other) {
                switch (db.dialect()) {
                    case SQLITE: return sqlite;
                    case POSTGRES: return postgres;
                    case MYSQL: return mysql;
                    default: return other;
                }
            }

            /** An auto-increment primary key called id. */
            public void id() { id("id"); }
            public void id(String col) {
                if (alter) throw new IllegalStateException("id() is for Schema.create");
                add(col, per("INTEGER PRIMARY KEY AUTOINCREMENT", "BIGSERIAL PRIMARY KEY", "BIGINT AUTO_INCREMENT PRIMARY KEY",
                    "BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY")).key = true;
            }
            public Column string(String col) { return string(col, 255); }
            public Column string(String col, int length) { return add(col, "VARCHAR(" + length + ")"); }
            public Column text(String col) { return add(col, per("TEXT", "TEXT", "TEXT", "CLOB")); }
            public Column integer(String col) { return add(col, "INTEGER"); }
            public Column bigInteger(String col) { return add(col, "BIGINT"); }
            public Column number(String col) { return add(col, per("REAL", "DOUBLE PRECISION", "DOUBLE", "DOUBLE PRECISION")); }
            public Column decimal(String col, int digits, int decimals) { return add(col, "DECIMAL(" + digits + ", " + decimals + ")"); }
            public Column bool(String col) { return add(col, per("INTEGER", "BOOLEAN", "TINYINT(1)", "BOOLEAN")); }
            /** ISO-8601 text (Instant.now().toString()), which sorts and compares the same on every database. */
            public Column timestamp(String col) { return add(col, "VARCHAR(40)"); }
            /** created_at and updated_at, as Model.timestamps() fills them. */
            public void timestamps() { timestamp("created_at").nullable(); timestamp("updated_at").nullable(); }
            /** deleted_at, for Model.softDeletes(). */
            public void softDeletes() { timestamp("deleted_at").nullable(); }
            /** A BIGINT that points at another table's id: {@code foreignId("user_id").references("users").onDelete("cascade")}. */
            public Column foreignId(String col) { return bigInteger(col); }

            public void index(String... cols) { addIndex("INDEX", cols); }
            public void unique(String... cols) { addIndex("UNIQUE INDEX", cols); }
            private void addIndex(String kind, String... cols) {
                if (cols.length == 0) throw new IllegalArgumentException("An index needs a column");
                String[] def = new String[cols.length + 1];
                def[0] = kind;
                System.arraycopy(cols, 0, def, 1, cols.length);
                indexes.add(def);
            }

            public void dropColumn(String col) {
                if (!alter) throw new IllegalStateException("dropColumn() is for Schema.table");
                dropped.add(col);
            }

            private void finish() {
                for (Column c : columns) if (c.unique) unique(c.name);
                for (String[] def : indexes) {
                    List<String> cols = Arrays.asList(def).subList(1, def.length);
                    String index = (def[0].startsWith("UNIQUE") ? "uq_" : "idx_") + name + "_" + String.join("_", cols);
                    if (index.length() > 60) index = index.substring(0, 47) + "_" + dev.lyn.compiler.FileCompiler.sha1Hex(index).substring(0, 12);
                    db.execute("CREATE " + def[0] + " " + db.quoteIdent(index) + " ON " + db.quoteIdent(name) + " ("
                        + cols.stream().map(db::quoteIdent).collect(Collectors.joining(", ")) + ");");
                }
            }
        }

        public static final class Column {
            private final Table table;
            private final String name, type;
            private boolean nullable, unique, key;
            private String defaultSql, refTable, refColumn, onDelete;

            private Column(Table table, String name, String type) { this.table = table; this.name = name; this.type = type; }

            public Column nullable() { this.nullable = true; return this; }
            public Column unique() { this.unique = true; return this; }
            public Column defaultTo(Object value) { this.defaultSql = literal(value); return this; }
            public Column references(String other) { return references(other, "id"); }
            public Column references(String other, String column) { this.refTable = other; this.refColumn = column; return this; }
            /** cascade, set null, restrict or no action. */
            public Column onDelete(String action) {
                String a = action.trim().toUpperCase(Locale.ROOT);
                if (!Java8.setOf("CASCADE", "SET NULL", "RESTRICT", "NO ACTION").contains(a)) throw new IllegalArgumentException("Unknown onDelete action: " + preview(action));
                this.onDelete = a;
                return this;
            }

            private String literal(Object v) {
                if (v == null) return "NULL";
                if (v instanceof Boolean) {
                    boolean words = table.db.dialect() == Dialect.POSTGRES || table.db.dialect() == Dialect.OTHER;
                    return words ? v.toString().toUpperCase(Locale.ROOT) : ((Boolean) v ? "1" : "0");
                }
                if (v instanceof java.math.BigDecimal) return ((java.math.BigDecimal) v).toPlainString();
                if (v instanceof Number) return v.toString();
                String s = String.valueOf(v);
                if (s.indexOf('\0') >= 0) throw new IllegalArgumentException("A default can't hold a NUL character");
                if (table.db.dialect() == Dialect.MYSQL) s = s.replace("\\", "\\\\"); // a backslash escapes there
                return "'" + s.replace("'", "''") + "'";
            }

            private String sql() {
                return table.db.quoteIdent(name) + " " + type + (defaultSql != null ? " DEFAULT " + defaultSql : "")
                    + (key || nullable ? "" : " NOT NULL");
            }

            private String referencesSql() {
                return " REFERENCES " + table.db.quoteIdent(refTable) + " (" + table.db.quoteIdent(refColumn) + ")"
                    + (onDelete != null ? " ON DELETE " + onDelete : "");
            }
        }
    }
}
