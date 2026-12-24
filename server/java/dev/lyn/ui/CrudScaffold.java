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
                writing = migration = cfg.migrationsDir.resolve(cls + ".kt");
                Files.createDirectories(cfg.migrationsDir);
                create(migration, migration(packageOf(cfg), cls, table, used));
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

    /** The package of the migrations, by their folder: database.migrations. */
    private static String packageOf(LynConfig cfg) {
        List<String> parts = new ArrayList<>();
        for (Path p : cfg.root.toAbsolutePath().normalize().relativize(cfg.migrationsDir.toAbsolutePath().normalize())) parts.add(p.toString().replaceAll("\\W", "_"));
        return String.join(".", parts);
    }

    private static void create(Path file, String source) throws IOException {
        Files.write(file, source.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }

    /** Whether a migration of the app makes the table already: it hasn't run yet, or the table was dropped since. */
    private static boolean hasMigration(Path dir, String table) throws IOException {
        if (!Files.isDirectory(dir)) return false;
        Pattern creates = Pattern.compile("(?i)(?:createTable|Schema\\s*\\.\\s*create)\\(\\s*(?:\\w+\\s*,\\s*)?\"" + table + "\"|CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?\\W{0,2}" + table + "\\b");
        try (DirectoryStream<Path> files = Files.newDirectoryStream(dir, "*.{kt,java}")) {
            for (Path f : files) if (creates.matcher(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)).find()) return true;
        }
        return false;
    }

    private static String migration(String pkg, String cls, String table, List<Field> fields) {
        StringBuilder columns = new StringBuilder();
        for (Field f : fields) {
            if (f.name.equalsIgnoreCase("created_at") || f.name.equalsIgnoreCase("updated_at")) continue; // timestamps() makes them
            String kind = f.type.startsWith("bool") ? "bool" : f.type.startsWith("int") ? "integer" : f.type.equals("float") || f.type.equals("number") ? "number"
                : f.type.equals("text") ? "text" : "string";
            columns.append("            ").append(kind).append("(\"").append(f.name).append("\")").append(f.required ? "" : ".nullable()").append("\n");
        }
        return "package " + pkg + "\n\nimport dev.lyn.kotlin.*\n\nclass " + cls + " : Migration {\n    override fun up(db: Connection) {\n        db.createTable(\"" + table + "\") {\n            id()\n"
            + columns + "            timestamps()\n        }\n    }\n\n    override fun down(db: Connection) {\n        db.dropTable(\"" + table + "\")\n    }\n}\n";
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
            case "int": case "integer": kind = "|integer"; break;
            case "float": case "number": kind = "|numeric"; break;
            case "email": kind = "|email"; break;
            case "bool": case "boolean": return "in:true,false";
            default: kind = "";
        }
        return (f.required ? "required" : "nullable") + kind;
    }

    private static final Set<String> KEYWORDS = new HashSet<>(Arrays.asList("as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if", "in", "interface", "is",
        "null", "object", "package", "return", "super", "this", "throw", "true", "try", "typealias", "typeof", "val", "var", "when", "while"));

    private static String property(Field f) { return KEYWORDS.contains(f.name) ? "`" + f.name + "`" : f.name; }

    private static String render(String singular, String plural, String table, String component, List<Field> fields,
                                 Map<String, Boolean> keptOff, boolean virtual, boolean auth, String route) {
        List<String> props = new ArrayList<>(), from = new ArrayList<>(), to = new ArrayList<>(), rules = new ArrayList<>(), headings = new ArrayList<>(), draft = new ArrayList<>();
        List<String> sortable = new ArrayList<>(Collections.singletonList("\"id\"")), columns = new ArrayList<>(Collections.singletonList("id")), like = new ArrayList<>(), inputs = new ArrayList<>(), cells = new ArrayList<>();
        for (Field f : fields) {
            String key = "\"" + f.name + "\"", p = property(f), type, read, write, text;
            String none = f.required ? "" : " if (r[" + key + "] == null) null else";
            if (f.type.startsWith("bool")) {
                type = "Boolean"; read = " r.bool(" + key + ")"; write = "input[" + key + "] == \"true\""; text = "row." + p + ".toString()";
            } else if (f.type.startsWith("int")) {
                type = "Long"; read = none + " r.long(" + key + ")"; write = "input[" + key + "]?.trim()?.toLongOrNull()"; text = "row." + p + (f.required ? ".toString()" : "?.toString() ?: \"\"");
            } else if (f.type.equals("float") || f.type.equals("number")) {
                type = "Double"; read = none + " r.double(" + key + ")"; write = "input[" + key + "]?.trim()?.toDoubleOrNull()"; text = "row." + p + (f.required ? ".toString()" : "?.toString() ?: \"\"");
            } else {
                type = "String"; read = f.required ? " r.text(" + key + ")" : " r.textOrNull(" + key + ")"; write = f.required ? "input[" + key + "].orEmpty().trim()" : "input[" + key + "]?.trim()?.ifEmpty { null }";
                text = "row." + p + (f.required ? "" : " ?: \"\"");
                like.add(f.name + " LIKE ?");
            }
            if (!f.required && !type.equals("Boolean")) type += "?";
            props.add(", val " + p + ": " + type);
            from.add("," + read);
            to.add(key + " to (" + write + ")");
            rules.add(key + " to \"" + rule(f) + "\"");
            headings.add(key + " to \"" + f.label + "\"");
            draft.add(key + " to (" + text + ")");
            sortable.add(key);
            columns.add(f.name);
            String look = " style=\"display:flex;flex-direction:column;gap:4px;font-size:12px;color:#334155\"", pad = "                            ";
            String input = type.equals("Boolean")
                ? "<input type=\"checkbox\" checked={draft[" + key + "] == \"true\"} onChange={{ e -> draft = draft + (" + key + " to e.target.checked.toString()) }} />"
                : (f.type.equals("text") ? "<textarea rows=\"3\"" : "<input type=\"" + (f.type.equals("email") ? "email" : "text") + "\"") + " value={draft[" + key + "] ?: \"\"} onInput={{ e -> draft = draft + (" + key + " to e.target.value) }} style={field} />";
            inputs.add(pad + "<label" + look + "><span>" + f.label + "</span>" + input + "{problems[" + key + "]?.let { <small style=\"color:#dc2626\">{it}</small> }}</label>");
            cells.add("{row." + p + (type.startsWith("String") ? "" : type.equals("Boolean") ? ".let { if (it) \"yes\" else \"\" }" : "") + "}");
        }
        List<String> left = new ArrayList<>();
        for (Map.Entry<String, Boolean> c : keptOff.entrySet()) left.add(c.getKey() + (c.getValue() ? " (can't be empty)" : ""));
        String note = left.isEmpty() ? "" : "    // Left out, as they hold secrets or rights: " + String.join(", ", left) + ".\n"
            + (keptOff.containsValue(true) ? "    // A new row needs a value for what can't be empty: add it to the list below\n" : "");
        StringBuilder words = new StringBuilder();
        for (int i = 0; i < like.size(); i++) words.append(", words");
        String guard = auth ? "@Auth" : "@Public";
        String[] parts = UiKit.resource("crud.lynk").split("(?m)^//@@ .*\\R", -1);
        return parts[0].replace("@BODY@\n", virtual ? parts[2] : parts[1])
            .replace("@TOP_STATE@", virtual ? "    var top by state(0)\n" : "").replace("@ROUTE@", route != null ? "@Page(\"/" + route + "\")\n" : "")
            .replace("@PAGE_GUARD@", auth ? "@Auth\n" : "").replace("@GUARD@", guard).replace("@LEFT_OUT@", note)
            .replace("@PROPS@", String.join("", props)).replace("@FROM_ROW@", String.join("", from)).replace("@TO_ROW@", String.join(",\n        ", to))
            .replace("@RULES@", String.join(",\n    ", rules)).replace("@HEADINGS@", String.join(", ", headings)).replace("@DRAFT@", String.join(", ", draft))
            .replace("@WHERE@", like.isEmpty() ? "\"1 = 1\"" : "\"(" + String.join(" OR ", like) + ")\"").replace("@WORDS@", words).replace("@SORTABLE@", String.join(", ", sortable))
            .replace("@COLUMNS_SQL@", String.join(", ", columns)).replace("@INPUTS@", String.join("\n", inputs))
            .replace("@CELLS_TD@", "<td style={cell}>" + String.join("</td><td style={cell}>", cells) + "</td>").replace("@CELLS_SPAN@", "<span>" + String.join("</span><span>", cells) + "</span>")
            .replace("@PER_PAGE@", String.valueOf(virtual ? VIRTUAL_ROWS : PER_PAGE)).replace("@ROW@", String.valueOf(ROW_HEIGHT)).replace("@WINDOW@", String.valueOf(WINDOW))
            .replace("@SPAN@", String.valueOf(fields.size() + 2)).replace("@PAGE@", component).replace("@TABLE@", table).replace("@PLURAL@", plural).replace("@SINGULAR@", singular)
            .replace("@LOWER@", Character.toLowerCase(singular.charAt(0)) + singular.substring(1));
    }
}
