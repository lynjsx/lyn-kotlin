package dev.lyn.ui;

import dev.lyn.compiler.SourceFile;
import dev.lyn.LynConfig;
import dev.lyn.LynProject;
import dev.lyn.db.LynDb;
import dev.lyn.util.Java8;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Writes a page that lists, searches, sorts, creates, edits and deletes the rows of a table: {@code lynk ui:crud} and
 * Studio's CRUD generator. The page is an ordinary .lynk file with its server functions, to change as needed.
 */
public final class CrudScaffold {
    private static final Set<String> TYPES = new HashSet<>(Arrays.asList("string", "text", "int", "integer", "float", "number",
        "bool", "boolean", "email"));
    private static final Set<String> KEPT_BY_THE_TABLE = new HashSet<>(Arrays.asList("id", "created_at", "updated_at", "deleted_at"));
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final int PER_PAGE = 15, VIRTUAL_ROWS = 500, ROW_HEIGHT = 42, WINDOW = 22;

    private CrudScaffold() {}

    /** One input of the form and one column of the table. */
    public static final class Field {
        public final String name, type, label;
        public final boolean required;
        public Field(String name, String type, boolean required) {
            this.name = name;
            this.type = TYPES.contains(type) ? type : "string";
            this.required = required;
            this.label = label(name);
        }
    }

    /** What was written. */
    public static final class Result {
        public final Path path;
        public final String component, table, route, mode;
        public final List<Field> fields;
        /** The migration that makes the table; null when the table is there, or a migration for it is. */
        public final Path migration;
        Result(Path path, Path migration, String component, String table, String route, String mode, List<Field> fields) {
            this.path = path;
            this.migration = migration;
            this.component = component;
            this.table = table;
            this.route = route;
            this.mode = mode;
            this.fields = fields;
        }
    }

    /**
     * Reads {@code "title:string, price:float, notes:text:nullable"}. A field with an unknown type is a string; a name
     * keeps only its letters, digits and _; {@code id} is the table's own.
     */
    public static List<Field> parseFields(String spec) {
        List<Field> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String part : (spec == null ? "" : spec).split(",")) {
            String[] bits = part.trim().split(":");
            String name = bits[0].trim().replaceAll("[^A-Za-z0-9_]", "");
            if (name.isEmpty() || Character.isDigit(name.charAt(0)) || name.equalsIgnoreCase("id") || !seen.add(name.toLowerCase(Locale.ROOT))) continue;
            String type = bits.length > 1 ? bits[1].trim().toLowerCase(Locale.ROOT) : "string";
            boolean required = bits.length < 3 || !bits[2].trim().equalsIgnoreCase("nullable");
            out.add(new Field(name, type, required));
        }
        return out;
    }

    /**
     * Writes {@code ui/pages/<plural>.lynk} for the model {@code name}: "Book" makes the page /books over the table
     * "books". A table that the database has already is used under its own name: "news_item", or "NewsItem" for it.
     * For a table that isn't there a migration is written too, to run with {@code lynk migrate}.
     *
     * @param fields     null or empty: the table's own columns when it exists, else name and status
     * @param virtual    one scrolling list of up to 500 rows instead of a paginated table
     * @param auth       only for signed-in visitors ({@code @Auth} on the page and its server functions)
     * @param overwrite  replace a page that is there already
     */
    public static Result generate(LynProject project, String name, List<Field> fields, boolean virtual, boolean auth, boolean overwrite) {
        LynConfig cfg = project.config();
        String model = name == null ? "" : name.substring(name.lastIndexOf('.') + 1).replaceAll("[^A-Za-z0-9_]", "");
        if (model.isEmpty() || !isLetter(model.charAt(0))) throw new IllegalArgumentException("Invalid model name: '" + (name == null ? "" : name) + "'");
        String singular = Character.toUpperCase(model.charAt(0)) + model.substring(1);
        String plural = pluralize(singular);
        String table = snake(plural);
        String existing = existingTable(name.trim(), table, snake(singular));
        if (existing != null) {
            table = existing;
            plural = pascal(existing);
            singular = singularize(plural);
        }
        Map<String, Boolean> keptOff = new LinkedHashMap<>();
        List<Field> used = fields != null && !fields.isEmpty() ? fields : columnsOf(table, keptOff);
        if (used.isEmpty() && !keptOff.isEmpty()) {
            throw new IllegalArgumentException("The columns of '" + table + "' hold secrets or rights by their names (" + String.join(", ", keptOff.keySet()) + "): name the ones the page shows with --fields");
        }
        if (used.isEmpty()) used = Arrays.asList(new Field("name", "string", true), new Field("status", "string", false));

        Path dir = cfg.pagesDir() != null ? cfg.pagesDir() : cfg.uiDir.toAbsolutePath().normalize();
        String page = table.toLowerCase(Locale.ROOT);
        Path file = SourceFile.target(dir, page, cfg.extension);
        String component = plural + "Page";
        Path writing = file, migration = null;
        boolean isNew = false;
        try {
            if (!overwrite && Files.exists(file, LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(file.toString());
            UiKit.write(file, render(singular, plural, table, component, used, keptOff, virtual, auth, cfg.pagesDir() == null ? page : null), overwrite, project);
            isNew = !overwrite;
            if (existing == null && !hasMigration(cfg.migrationsDir, table)) {
                String cls = "M" + STAMP.format(ZonedDateTime.now(ZoneOffset.UTC)) + "_create_" + page;
                writing = migration = cfg.migrationsDir.resolve(cls + ".java");
                Files.createDirectories(cfg.migrationsDir);
                create(migration, migration(cls, table, used));
            }
        } catch (IOException e) {
            if (writing != file && isNew) file.toFile().delete(); // all or nothing: the next try finds no page in its way
            if (e instanceof FileAlreadyExistsException && writing == file) {
                throw new IllegalArgumentException("CRUD page already exists: " + rel(cfg, file) + " (use force to overwrite it)");
            }
            throw new IllegalStateException("Can't write " + rel(cfg, writing) + ": " + e.getMessage(), e);
        }
        return new Result(file, migration, component, table, "/" + page, virtual ? "VirtualList" : "Paginated DataTable", used);
    }

    private static void create(Path file, String source) throws IOException {
        Files.write(file, source.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }

    /** Whether a migration of the app makes the table already: it hasn't run yet, or the table was dropped since. */
    private static boolean hasMigration(Path dir, String table) throws IOException {
        if (!Files.isDirectory(dir)) return false;
        Pattern creates = Pattern.compile("(?i)Schema\\s*\\.\\s*create\\(\\s*(?:\\w+\\s*,\\s*)?\"" + table + "\"|CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?\\W{0,2}" + table + "\\b");
        try (DirectoryStream<Path> files = Files.newDirectoryStream(dir, "*.java")) {
            for (Path f : files) if (creates.matcher(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)).find()) return true;
        }
        return false;
    }

    private static String migration(String cls, String table, List<Field> fields) {
        StringBuilder columns = new StringBuilder();
        for (Field f : fields) {
            if (f.name.equalsIgnoreCase("created_at") || f.name.equalsIgnoreCase("updated_at")) continue; // timestamps() makes them
            String kind = f.type.startsWith("bool") ? "bool" : f.type.startsWith("int") ? "integer" : f.type.equals("float") || f.type.equals("number") ? "number"
                : f.type.equals("text") ? "text" : "string";
            columns.append("            t.").append(kind).append("(\"").append(f.name).append("\")").append(f.required ? "" : ".nullable()").append(";\n");
        }
        return String.join("\n",
            "package dev.lyn.compiled;",
            "",
            "import dev.lyn.db.LynDb;",
            "",
            "public final class " + cls + " implements LynDb.Migration {",
            "    @Override",
            "    public void up(LynDb.Conn db) {",
            "        LynDb.Schema.create(db, \"" + table + "\", t -> {",
            "            t.id();",
            columns + "            t.timestamps();",
            "        });",
            "    }",
            "",
            "    @Override",
            "    public void down(LynDb.Conn db) {",
            "        LynDb.Schema.drop(db, \"" + table + "\");",
            "    }",
            "}", "");
    }

    private static String rel(LynConfig cfg, Path file) {
        Path root = cfg.root.toAbsolutePath().normalize();
        return file.startsWith(root) ? root.relativize(file).toString() : file.toString();
    }

    /** The first of {@code names} the database has a table for, spelled as the table is; null when it has none of them. */
    private static String existingTable(String... names) {
        if (!LynDb.hasConnection()) return null;
        LynDb.Conn db = LynDb.connection();
        List<String> tables = db.tables();
        for (String name : names) {
            for (String t : tables) {
                if (!t.equalsIgnoreCase(name)) continue;
                if (!t.matches("[A-Za-z][A-Za-z0-9_]*")) throw new IllegalArgumentException("The table '" + t + "' can't have a generated page: its name needs letters, digits and _ only");
                String id = null;
                for (Map<String, Object> col : db.columnDetails(t)) if ("id".equals(col.get("name"))) id = String.valueOf(col.get("type"));
                if (id == null) throw new IllegalArgumentException("The table '" + t + "' has no column id, which the generated page finds its rows by");
                if (id.toLowerCase(Locale.ROOT).matches(".*(char|text|uuid|blob|binary).*")) {
                    throw new IllegalArgumentException("The ids of the table '" + t + "' are not numbers (" + id + "), which the generated page needs");
                }
                return t;
            }
        }
        return null;
    }

    private static boolean isLetter(char c) { return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z'); }

    private static final Pattern RIGHTS = Pattern.compile("(?i)(?:^|.*_)(?:salt|otp)(?:_.*|$)|roles?|is_?(?:admin|staff|superuser)|admin|.*permissions?");

    /**
     * Whether a page made from a table leaves this column out: by its name it holds a secret (a password's hash, a token: the
     * names Studio masks), or it decides who may do what (role, is_admin), which a form for everybody mustn't change.
     */
    private static boolean isKeptOff(String column) { return dev.lyn.studio.Profiler.isSensitiveKey(column) || RIGHTS.matcher(column).matches(); }

    /** The columns a page of this table shows and asks for. {@code keptOff} gets those it leaves out, and whether a new row needs them. */
    private static List<Field> columnsOf(String table, Map<String, Boolean> keptOff) {
        List<Field> out = new ArrayList<>();
        if (!LynDb.hasConnection() || !LynDb.hasTable(table)) return out;
        for (Map<String, Object> col : LynDb.connection().columnDetails(table)) {
            String name = String.valueOf(col.get("name"));
            if (Boolean.TRUE.equals(col.get("pk")) || KEPT_BY_THE_TABLE.contains(name)) continue;
            if (isKeptOff(name)) keptOff.put(name.replaceAll("[^\\w ]", "_"), !Boolean.TRUE.equals(col.get("nullable")) && col.get("default") == null);
            if (isKeptOff(name) || !name.matches("[A-Za-z_][A-Za-z0-9_]*")) continue;
            out.add(new Field(name, fieldType(String.valueOf(col.get("type"))), !Boolean.TRUE.equals(col.get("nullable"))));
        }
        return out;
    }

    private static String fieldType(String sqlType) {
        String t = sqlType.toLowerCase(Locale.ROOT);
        if (t.contains("bool") || t.equals("tinyint(1)")) return "bool";
        if (t.contains("int")) return "int";
        if (t.contains("real") || t.contains("float") || t.contains("double") || t.contains("dec") || t.contains("numeric")) return "float";
        return "string";
    }

    static String pluralize(String word) {
        String w = word.toLowerCase(Locale.ROOT);
        if (w.endsWith("y") && !w.matches(".*[aeiou]y")) return word.substring(0, word.length() - 1) + "ies";
        return w.endsWith("s") ? word : word + "s";
    }

    static String singularize(String word) {
        String w = word.toLowerCase(Locale.ROOT);
        if (w.endsWith("ies") && w.length() > 4) return word.substring(0, word.length() - 3) + "y";
        return w.endsWith("s") && !w.matches(".*(ss|us|is|news|series)") && w.length() > 2 ? word.substring(0, word.length() - 1) : word;
    }

    /** order_items as OrderItems. */
    static String pascal(String table) {
        StringBuilder out = new StringBuilder();
        for (String w : table.split("_")) if (!w.isEmpty()) out.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1));
        return out.toString();
    }

    static String snake(String name) { return name.replaceAll("(?<=[a-z0-9])([A-Z])", "_$1").toLowerCase(Locale.ROOT); }

    private static String label(String name) {
        StringBuilder out = new StringBuilder();
        for (String w : name.split("_")) {
            if (w.isEmpty()) continue;
            if (out.length() > 0) out.append(' ');
            out.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1));
        }
        return out.length() == 0 ? name : out.toString();
    }

    private static String rule(Field f) {
        String kind;
        switch (f.type) {
            case "int": case "integer": kind = "|int"; break;
            case "float": case "number": kind = "|numeric"; break;
            case "email": kind = "|email"; break;
            case "bool": case "boolean": kind = "|in:0,1,true,false"; break;
            default: kind = "";
        }
        return (f.required ? "required" : "nullable") + kind;
    }

    private static String render(String singular, String plural, String table, String component, List<Field> fields,
                                 Map<String, Boolean> keptOff, boolean virtual, boolean auth, String route) {
        StringBuilder sortable = new StringBuilder("\"id\""), columns = new StringBuilder(), rules = new StringBuilder();
        StringBuilder search = new StringBuilder(), bools = new StringBuilder(), numbers = new StringBuilder();
        for (Field f : fields) {
            sortable.append(", \"").append(f.name).append('"');
            if (columns.length() > 0) columns.append(",\n        ");
            columns.append("mapOf(\"key\", \"").append(f.name).append("\", \"label\", \"").append(f.label).append("\", \"type\", \"").append(f.type).append("\")");
            if (rules.length() > 0) rules.append(",\n        ");
            rules.append('"').append(f.name).append("\", \"").append(rule(f)).append('"');
            if (f.type.startsWith("bool")) {
                bools.append("    if (clean.containsKey(\"").append(f.name).append("\")) clean.put(\"").append(f.name)
                    .append("\", listOf(\"1\", \"true\").contains(str(clean.get(\"").append(f.name).append("\"))));\n");
            }
            boolean text = f.type.equals("string") || f.type.equals("text") || f.type.equals("email");
            // As a number, not the text of the input: PostgreSQL takes no text for a number column
            if (!text && !f.type.startsWith("bool")) {
                numbers.append("    if (truthy(clean.get(\"").append(f.name).append("\"))) clean.put(\"").append(f.name)
                    .append("\", ServerRegistry.coerce(clean.get(\"").append(f.name).append("\"), java.math.BigDecimal.class, \"").append(f.name).append("\"));\n");
            }
            if (!text && !f.required) bools.append("    if (str(clean.get(\"").append(f.name).append("\")).isEmpty()) clean.put(\"").append(f.name).append("\", null);\n");
            // A LIKE on a number is an error on PostgreSQL
            if (text) search.append(search.length() == 0 ? "q.where(" : ".orWhere(").append('"').append(f.name).append("\", \"LIKE\", like)");
        }
        List<String> left = new ArrayList<>();
        for (Map.Entry<String, Boolean> c : keptOff.entrySet()) left.add(c.getKey() + (c.getValue() ? " (can't be empty)" : ""));
        String note = left.isEmpty() ? "" : "    // Left out, as they hold secrets or rights: " + String.join(", ", left) + ".\n"
            + (keptOff.containsValue(true) ? "    // A new row needs a value for what can't be empty: set it here, as in clean.put(\"name\", value);\n" : "");
        int perPage = virtual ? VIRTUAL_ROWS : PER_PAGE;
        String reload = "var res = list" + plural + "(search, sortBy, sortDir, %s, perPage); items = get(res, \"items\"); total = get(res, \"total\"); page = get(res, \"page\"); lastPage = get(res, \"lastPage\");";
        String sort = "sortDir = eq(sortBy, %1$s) && eq(sortDir, \"asc\") ? \"desc\" : \"asc\"; sortBy = %1$s; " + String.format(reload, "1").replace("%", "%%");
        String arrow = "{eq(sortBy, %1$s) ? (eq(sortDir, \"asc\") ? \" ▲\" : \" ▼\") : \"\"}";

        String t = virtual ? VIRTUAL_BODY : TABLE_BODY;
        String page = HEAD + t + TAIL;
        page = page.replace("@SORT_ID@", String.format(sort, "\"id\"")).replace("@SORT_KEY@", String.format(sort, "get(col, \"key\")"))
            .replace("@ARROW_ID@", String.format(arrow, "\"id\"")).replace("@ARROW_KEY@", String.format(arrow, "get(col, \"key\")"))
            .replace("@RELOAD_1@", String.format(reload, "1")).replace("@RELOAD@", String.format(reload, "page"))
            .replace("@RELOAD_PREV@", String.format(reload, "Math.max(1, page - 1)"))
            .replace("@RELOAD_NEXT@", String.format(reload, "Math.min(lastPage, page + 1)"))
            .replace("@TOP_STATE@", virtual ? "    int top = state(0);\n" : "")
            .replace("@AUTH@", auth ? "@Auth\n" : "")
            .replace("@ROUTE@", route != null ? "@Route(\"/" + route + "\")\n" : "")
            .replace("@BOOLS@", numbers.append(bools)).replace("@LEFT_OUT@", note).replace("@SEARCH@", search.length() == 0 ? "" : FILTER.replace("@BY@", search))
            .replace("@OWN@", ".select(" + sortable + ")").replace("@SORTABLE@", sortable).replace("@COLUMNS@", columns).replace("@RULES@", rules)
            .replace("@PER_PAGE@", String.valueOf(perPage)).replace("@MAX_PER_PAGE@", String.valueOf(VIRTUAL_ROWS))
            .replace("@ROW@", String.valueOf(ROW_HEIGHT)).replace("@WINDOW@", String.valueOf(WINDOW))
            .replace("@SPAN@", String.valueOf(fields.size() + 2))
            .replace("@PAGE@", component).replace("@TABLE@", table).replace("@PLURAL@", plural).replace("@SINGULAR@", singular)
            .replace("@LOWER@", Character.toLowerCase(singular.charAt(0)) + singular.substring(1));
        return page;
    }

    private static final String FILTER = String.join("\n",
        "    if (!trim(search).isEmpty()) {",
        "        String like = \"%\" + trim(search) + \"%\";",
        "        found.whereGroup(q -> @BY@);",
        "        rows.whereGroup(q -> @BY@);",
        "    }",
        "");

    private static final String HEAD = String.join("\n",
        "private Map<String, String> @LOWER@Rules() {",
        "    return stringMap(",
        "        @RULES@",
        "    );",
        "}",
        "",
        "/**",
        " * One page of @TABLE@: the rows that contain the search text, sorted by a column of the table. LynJson.exact: numbers",
        " * that a browser would round are texts there, an id too, and come back as they were.",
        " */",
        "@AUTH@public Map<String, Object> list@PLURAL@(String search = \"\", String sortBy = \"id\", String sortDir = \"desc\", int page = 1, int perPage = @PER_PAGE@) {",
        "    String by = listOf(@SORTABLE@).contains(sortBy) ? sortBy : \"id\";",
        "    String dir = eq(lower(sortDir), \"asc\") ? \"ASC\" : \"DESC\";",
        "    int size = Math.max(1, Math.min(@MAX_PER_PAGE@, perPage));",
        "    LynDb.Query found = LynDb.table(\"@TABLE@\");",
        "    LynDb.Query rows = LynDb.table(\"@TABLE@\")@OWN@;",
        "@SEARCH@    int total = found.count();",
        "    int lastPage = Math.max(1, ceilDiv(total, size));",
        "    int at = Math.max(1, Math.min(lastPage, page));",
        "    return mapOf(\"items\", dev.lyn.json.LynJson.exact(rows.orderBy(by, dir).limit(size).offset((at - 1) * size).get()),",
        "        \"total\", total, \"page\", at, \"perPage\", size, \"lastPage\", lastPage);",
        "}",
        "",
        "/** Creates a row, or changes the one whose id is given. */",
        "@AUTH@@RateLimit(max = 60, per = 60)",
        "public Map<String, Object> save@SINGULAR@(Map<String, Object> input) {",
        "    Map<String, Object> clean = validate(input, @LOWER@Rules());",
        "@BOOLS@@LEFT_OUT@    if (get(input, \"id\") == null) {",
        "        Long created = LynDb.table(\"@TABLE@\").insert(clean);",
        "        if (created == null) throw new LynErrors.HttpError(\"The database didn't take this row\", 422);",
        "        return dev.lyn.json.LynJson.exact(LynDb.table(\"@TABLE@\")@OWN@.where(\"id\", created).first());",
        "    }",
        "    Object id = ServerRegistry.coerce(get(input, \"id\"), long.class, \"id\");",
        "    int changed = LynDb.table(\"@TABLE@\").where(\"id\", id).updateCount(clean);",
        "    Map<String, Object> row = LynDb.table(\"@TABLE@\")@OWN@.where(\"id\", id).first();",
        "    if (row == null) throw new LynErrors.HttpError(\"This row is gone\", 404);",
        "    if (changed == 0) throw new LynErrors.HttpError(\"The database didn't take this change\", 422);",
        "    return dev.lyn.json.LynJson.exact(row);",
        "}",
        "",
        "@AUTH@@RateLimit(max = 30, per = 60)",
        "public boolean delete@SINGULAR@(long id) {",
        "    if (LynDb.table(\"@TABLE@\").where(\"id\", id).deleteCount() == 0) throw new LynErrors.HttpError(\"This row is gone, or the database keeps it\", 404);",
        "    return true;",
        "}",
        "",
        "@ROUTE@@AUTH@public LynNode @PAGE@() {",
        "    Page.title(\"@PLURAL@\");",
        "    List<Map<String, Object>> columns = listOf(",
        "        @COLUMNS@",
        "    );",
        "    Map<String, Object> first = list@PLURAL@(\"\", \"id\", \"desc\", 1, @PER_PAGE@);",
        "    List<Map<String, Object>> items = state((List<Map<String, Object>>) get(first, \"items\"));",
        "    int total = state(toInt(get(first, \"total\")));",
        "    int page = state(toInt(get(first, \"page\")));",
        "    int lastPage = state(toInt(get(first, \"lastPage\")));",
        "    int perPage = state(@PER_PAGE@);",
        "    String search = state(\"\");",
        "    String sortBy = state(\"id\");",
        "    String sortDir = state(\"desc\");",
        "    boolean showForm = state(false);",
        "    String editingId = state(\"\");",
        "    Map<String, Object> draft = state(new LinkedHashMap<String, Object>());",
        "    String error = state(\"\");",
        "@TOP_STATE@",
        "    return (",
        "        <main style=\"max-width:1040px;margin:32px auto;padding:0 16px;font:14px/1.5 ui-sans-serif,system-ui,sans-serif\">",
        "            <section style=\"border:1px solid #e2e8f0;border-radius:10px;overflow:hidden;background:#fff;color:#0f172a\">",
        "                <div style=\"display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap;padding:14px 16px;border-bottom:1px solid #e2e8f0;background:#f8fafc\">",
        "                    <h1 style=\"margin:0;font-size:18px\">@PLURAL@</h1>",
        "                    <div style=\"display:flex;gap:8px;align-items:center;flex-wrap:wrap\">",
        "                        <input",
        "                            type=\"search\"",
        "                            value={search}",
        "                            placeholder=\"Search @PLURAL@...\"",
        "                            onInput={e -> { search = e.target.value; @RELOAD_1@ }}",
        "                            style=\"padding:6px 10px;border:1px solid #cbd5e1;border-radius:6px;font:13px inherit;min-width:200px\"",
        "                        />",
        "                        <button",
        "                            onClick={() -> { editingId = \"\"; draft = mapOf(); error = \"\"; showForm = true; }}",
        "                            style=\"padding:7px 13px;border:none;border-radius:6px;background:#10b981;color:#fff;font-weight:600;cursor:pointer\"",
        "                        >+ New @SINGULAR@</button>",
        "                    </div>",
        "                </div>",
        "",
        "                {showForm ? (",
        "                    <div style=\"padding:14px 16px;border-bottom:1px solid #e2e8f0;background:#f0fdf4\">",
        "                        <div style=\"display:flex;justify-content:space-between;align-items:center;margin-bottom:10px\">",
        "                            <strong>{truthy(editingId) ? \"Edit @SINGULAR@ #\" + editingId : \"New @SINGULAR@\"}</strong>",
        "                            <button aria-label=\"Close\" onClick={() -> { showForm = false; error = \"\"; }} style=\"background:none;border:none;cursor:pointer;color:#64748b\">✕</button>",
        "                        </div>",
        "                        {truthy(error) ? <p role=\"alert\" style=\"color:#dc2626;margin:0 0 8px;font-size:13px\">{error}</p> : null}",
        "                        <div style=\"display:grid;grid-template-columns:repeat(auto-fit,minmax(180px,1fr));gap:10px;margin-bottom:12px\">",
        "                            {map(columns, col -> (",
        "                                <label key={get(col, \"key\")} style=\"display:flex;flex-direction:column;gap:4px;font-size:12px;color:#334155\">",
        "                                    <span>{get(col, \"label\")}</span>",
        "                                    <input",
        "                                        name={get(col, \"key\")}",
        "                                        value={str(get(draft, get(col, \"key\")))}",
        "                                        onInput={e -> { draft = withKey(draft, get(col, \"key\"), e.target.value); }}",
        "                                        style=\"padding:6px 8px;border:1px solid #cbd5e1;border-radius:6px;font:13px inherit;background:#fff\"",
        "                                    />",
        "                                </label>",
        "                            ))}",
        "                        </div>",
        "                        <div style=\"display:flex;gap:8px\">",
        "                            <button",
        "                                onClick={() -> {",
        "                                    try {",
        "                                        save@SINGULAR@(truthy(editingId) ? withKey(draft, \"id\", editingId) : draft);",
        "                                        @RELOAD@",
        "                                        showForm = false;",
        "                                        error = \"\";",
        "                                    } catch (Exception err) {",
        "                                        error = err.getMessage();",
        "                                    }",
        "                                }}",
        "                                style=\"padding:7px 14px;border:none;border-radius:6px;background:#10b981;color:#fff;font-weight:600;cursor:pointer\"",
        "                            >Save</button>",
        "                            <button onClick={() -> { showForm = false; error = \"\"; }} style=\"padding:7px 12px;border:1px solid #cbd5e1;border-radius:6px;background:#fff;cursor:pointer\">Cancel</button>",
        "                        </div>",
        "                    </div>",
        "                ) : null}",
        "                {!showForm && truthy(error) ? <p role=\"alert\" style=\"color:#dc2626;margin:10px 16px;font-size:13px\">{error}</p> : null}",
        "", "");

    private static final String EDIT_AND_DELETE = String.join("\n",
        "                                        <button onClick={() -> { editingId = str(get(row, \"id\")); draft = row; error = \"\"; showForm = true; }} style=\"padding:4px 9px;border:1px solid #cbd5e1;border-radius:5px;background:#fff;cursor:pointer;margin-right:6px\">Edit</button>",
        "                                        <button onClick={() -> { error = \"\"; try { delete@SINGULAR@(str(get(row, \"id\"))); } catch (Exception err) { error = err.getMessage(); } @RELOAD@ }} style=\"padding:4px 9px;border:1px solid #fecdd3;border-radius:5px;background:#fff1f2;color:#be123c;cursor:pointer\">Delete</button>",
        "");

    private static final String TABLE_BODY = String.join("\n",
        "                <div style=\"overflow-x:auto\">",
        "                    <table style=\"width:100%;border-collapse:collapse;font-size:13px\">",
        "                        <thead>",
        "                            <tr style=\"background:#f8fafc;border-bottom:1px solid #e2e8f0\">",
        "                                <th onClick={() -> { @SORT_ID@ }} style=\"padding:10px 14px;text-align:left;cursor:pointer;color:#475569\">ID@ARROW_ID@</th>",
        "                                {map(columns, col -> (",
        "                                    <th key={get(col, \"key\")} onClick={() -> { @SORT_KEY@ }} style=\"padding:10px 14px;text-align:left;cursor:pointer;color:#475569\">{get(col, \"label\")}@ARROW_KEY@</th>",
        "                                ))}",
        "                                <th style=\"padding:10px 14px;text-align:right;color:#475569\">Actions</th>",
        "                            </tr>",
        "                        </thead>",
        "                        <tbody>",
        "                            {size(items) == 0",
        "                                ? <tr><td colspan={@SPAN@} style=\"padding:24px;text-align:center;color:#64748b\">No @PLURAL@ found.</td></tr>",
        "                                : map(items, row -> (",
        "                                    <tr key={get(row, \"id\")} style=\"border-bottom:1px solid #f1f5f9\">",
        "                                        <td style=\"padding:10px 14px;color:#64748b\">#{get(row, \"id\")}</td>",
        "                                        {map(columns, col -> (",
        "                                            <td key={get(col, \"key\")} style=\"padding:10px 14px\">{str(get(row, get(col, \"key\")))}</td>",
        "                                        ))}",
        "                                        <td style=\"padding:10px 14px;text-align:right;white-space:nowrap\">",
        EDIT_AND_DELETE + "                                        </td>",
        "                                    </tr>",
        "                                ))}",
        "                        </tbody>",
        "                    </table>",
        "                </div>",
        "",
        "                <div style=\"display:flex;align-items:center;justify-content:space-between;padding:10px 16px;border-top:1px solid #e2e8f0;background:#f8fafc;font-size:13px\">",
        "                    <span style=\"color:#64748b\">{total} total</span>",
        "                    <div style=\"display:flex;gap:8px;align-items:center\">",
        "                        <button disabled={page <= 1} onClick={() -> { @RELOAD_PREV@ }} style=\"padding:5px 10px;border:1px solid #cbd5e1;border-radius:6px;background:#fff;cursor:pointer\">Prev</button>",
        "                        <span>Page <strong>{page}</strong> / {lastPage}</span>",
        "                        <button disabled={page >= lastPage} onClick={() -> { @RELOAD_NEXT@ }} style=\"padding:5px 10px;border:1px solid #cbd5e1;border-radius:6px;background:#fff;cursor:pointer\">Next</button>",
        "                    </div>",
        "                </div>",
        "");

    private static final String VIRTUAL_BODY = String.join("\n",
        "                <div style=\"display:flex;padding:8px 14px;border-bottom:1px solid #e2e8f0;background:#f8fafc;font-weight:600;color:#475569;font-size:13px\">",
        "                    <div style=\"width:64px\">ID</div>",
        "                    {map(columns, col -> (",
        "                        <div key={get(col, \"key\")} style=\"flex:1\">{get(col, \"label\")}</div>",
        "                    ))}",
        "                    <div style=\"width:150px;text-align:right\">{total} total</div>",
        "                </div>",
        "                <div",
        "                    onScroll={e -> { top = toInt(e.target.scrollTop / @ROW@); }}",
        "                    style=\"height:420px;overflow-y:auto;position:relative\"",
        "                >",
        "                    <div style={\"height:\" + (size(items) * @ROW@) + \"px;position:relative\"}>",
        "                        <div style={\"transform:translateY(\" + (Math.max(0, top - 5) * @ROW@) + \"px)\"}>",
        "                            {map(slice(items, Math.max(0, top - 5), Math.max(0, top - 5) + @WINDOW@), row -> (",
        "                                <div key={get(row, \"id\")} style=\"height:@ROW@px;box-sizing:border-box;display:flex;align-items:center;padding:0 14px;border-bottom:1px solid #f1f5f9;font-size:13px\">",
        "                                    <div style=\"width:64px;color:#64748b\">#{get(row, \"id\")}</div>",
        "                                    {map(columns, col -> (",
        "                                        <div key={get(col, \"key\")} style=\"flex:1;overflow:hidden;text-overflow:ellipsis;white-space:nowrap\">{str(get(row, get(col, \"key\")))}</div>",
        "                                    ))}",
        "                                    <div style=\"width:150px;text-align:right\">",
        EDIT_AND_DELETE + "                                    </div>",
        "                                </div>",
        "                            ))}",
        "                        </div>",
        "                    </div>",
        "                </div>",
        "");

    private static final String TAIL = String.join("\n",
        "            </section>",
        "        </main>",
        "    );",
        "}",
        "");
}
