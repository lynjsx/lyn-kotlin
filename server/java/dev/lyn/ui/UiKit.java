package dev.lyn.ui;

import dev.lyn.compiler.SourceFile;
import dev.lyn.LynProject;
import dev.lyn.compiler.Analyzer.CompDef;
import dev.lyn.compiler.FileCompiler;
import dev.lyn.compiler.FileCompiler.CompiledFile;
import dev.lyn.json.LynJson;
import dev.lyn.util.Java8;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.*;

/**
 * Pre-built UI components and shareable component bundles ({@code lynk ui:list}, {@code ui:add}, {@code ui:export},
 * {@code ui:install}).
 *
 * <p>The built-in components (DataTable, VirtualList, Pagination, CrudPanel) ship inside lyn-kotlin as {@code .lynk}
 * sources. {@link #add} copies one into a project, by default {@code ui/components/}, where it becomes the project's
 * own code: edit it freely. Component names are global in a project, so a copy is used as {@code <DataTable ... />}
 * from any page.
 *
 * <p>A bundle ({@code Name.lyn-ui.json}, schema {@value #SCHEMA}) carries one {@code .lynk} file and its metadata,
 * to share a component on GitHub or elsewhere. Bundles made by Lyn for PHP hold PHP source and are refused.
 */
public final class UiKit {
    public static final String SCHEMA = "lyn-ui/v1";
    /** The language field of a lyn-kotlin bundle (Lyn for PHP bundles have none). */
    public static final String LANGUAGE = "lynk";
    private static final String RESOURCE_DIR = "/dev/lyn/ui/components/";

    private UiKit() {}

    /** One built-in component. */
    public static final class Entry {
        public final String name, version, category, description;
        public final List<String> tags;

        Entry(String name, String version, String category, String description, String... tags) {
            this.name = name;
            this.version = version;
            this.category = category;
            this.description = description;
            this.tags = Collections.unmodifiableList(Arrays.asList(tags));
        }

        /** The component's .lynk source. */
        public String source() {
            return readBuiltIn(name);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("version", version);
            m.put("category", category);
            m.put("description", description);
            m.put("tags", tags);
            return m;
        }
    }

    private static final Map<String, Entry> CATALOG;

    static {
        Map<String, Entry> m = new LinkedHashMap<>();
        m.put("DataTable", new Entry("DataTable", "1.0.0", "Data",
            "Advanced data table with live search, column sorting, row selection, per-page selector, and pagination.",
            "table", "list", "sort", "search", "pagination"));
        m.put("Pagination", new Entry("Pagination", "1.0.0", "Navigation",
            "Windowed page navigation bar with ellipsis, Prev/Next, and item range summary.",
            "pagination", "navigation", "ssr", "spa"));
        m.put("VirtualList", new Entry("VirtualList", "1.0.0", "Data",
            "High-performance virtualized list rendering only visible rows (+ overscan) for 10,000+ items.",
            "virtual", "list", "performance", "scroll"));
        m.put("CrudPanel", new Entry("CrudPanel", "1.0.0", "CRUD",
            "Interactive CRUD panel with search, pagination, inline Create/Edit form with validation, and Delete.",
            "crud", "table", "form", "admin"));
        CATALOG = Collections.unmodifiableMap(m);
    }

    /** The built-in components, in catalog order. */
    public static Map<String, Entry> catalog() {
        return CATALOG;
    }

    /** A built-in component by name, any case. */
    public static Entry find(String name) {
        if (name == null) return null;
        for (Entry e : CATALOG.values()) if (e.name.equalsIgnoreCase(name.trim())) return e;
        return null;
    }

    /** The components directory of a project: {@code <ui>/components}. */
    public static Path componentsDir(Path uiDir) {
        return uiDir.resolve("components");
    }

    /** Copies a built-in component into destDir and returns its path. */
    public static Path add(String component, Path destDir, boolean overwrite) { return add(component, destDir, overwrite, null); }

    /** The same after checking that {@code project} builds with it (null: no check). */
    public static Path add(String component, Path destDir, boolean overwrite, LynProject project) {
        Entry e = find(component);
        if (e == null) {
            throw new IllegalArgumentException("Unknown UI component '" + component + "'. Available: "
                + String.join(", ", CATALOG.keySet()));
        }
        return writeComponent(e.name, e.source(), destDir, overwrite, project);
    }

    /**
     * Packages a component's file as a shareable bundle after checking that it compiles and defines a component. Writes it
     * to outFile unless that is null. meta may set name, version, description, author, license and tags.
     */
    public static Map<String, Object> export(Path lynkFile, Path outFile, Map<String, Object> meta) {
        if (!Files.isRegularFile(lynkFile)) throw new IllegalArgumentException("Component file not found: " + lynkFile);
        Map<String, Object> m = meta != null ? meta : Collections.<String, Object>emptyMap();
        String source = read(lynkFile);
        List<String> components = componentNames(source, lynkFile.getFileName().toString());
        if (components.isEmpty()) {
            throw new IllegalArgumentException("No components found in " + lynkFile + " (a component is a Capitalized method returning JSX)");
        }
        String base = SourceFile.withoutExtension(lynkFile.getFileName().toString());
        String name = sanitizeName(m.get("name") != null ? String.valueOf(m.get("name")) : base);

        Map<String, Object> bundle = new LinkedHashMap<>();
        bundle.put("schema", SCHEMA);
        bundle.put("language", LANGUAGE);
        bundle.put("name", name);
        bundle.put("version", str(m.get("version"), "1.0.0"));
        bundle.put("description", str(m.get("description"), "Shareable Lyn UI component (" + name + ")"));
        bundle.put("author", str(m.get("author"), ""));
        bundle.put("license", str(m.get("license"), "MIT"));
        Object tags = m.get("tags");
        bundle.put("tags", tags instanceof List<?> ? new ArrayList<Object>((List<?>) tags) : Java8.listOf("lyn-ui"));
        bundle.put("components", components);
        bundle.put("source", source);

        if (outFile != null) {
            try {
                Path parent = outFile.toAbsolutePath().getParent();
                if (parent != null) Files.createDirectories(parent);
                Java8.writeString(outFile, pretty(bundle, "") + "\n");
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return bundle;
    }

    /** Installs a bundle (a file path or the JSON itself) into destDir after checking it compiles. */
    public static Path install(String pathOrJson, Path destDir, boolean overwrite) { return install(pathOrJson, destDir, overwrite, null); }

    /** The same after checking that {@code project} builds with it (null: only the component by itself). */
    public static Path install(String pathOrJson, Path destDir, boolean overwrite, LynProject project) {
        String raw = pathOrJson;
        try {
            Path p = Paths.get(pathOrJson);
            if (Files.isRegularFile(p)) raw = read(p);
        } catch (RuntimeException notAPath) {
            // JSON text is not a valid path on every platform
        }
        return installText(raw, destDir, overwrite, project);
    }

    /** {@link #install} for the bundle's JSON itself: what comes from a browser or GitHub is never taken for a path. */
    public static Path installText(String raw, Path destDir, boolean overwrite) { return installText(raw, destDir, overwrite, null); }

    /** The same after checking that {@code project} builds with it (null: only the component by itself). */
    public static Path installText(String raw, Path destDir, boolean overwrite, LynProject project) {
        Object parsed;
        try {
            parsed = LynJson.parse(raw);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Invalid .lyn-ui.json bundle: " + e.getMessage());
        }
        if (!(parsed instanceof Map<?, ?>) || !SCHEMA.equals(((Map<?, ?>) parsed).get("schema"))) {
            throw new IllegalArgumentException("Unsupported UI bundle schema (expected " + SCHEMA + ")");
        }
        Map<?, ?> bundle = (Map<?, ?>) parsed;
        if (!LANGUAGE.equals(bundle.get("language"))) {
            throw new IllegalArgumentException("This bundle holds a Lyn for PHP (.lyn) component, not a lyn-kotlin (.lynk) one");
        }
        String name = sanitizeName(String.valueOf(bundle.get("name")));
        Object src = bundle.get("source");
        if (!(src instanceof String) || ((String) src).trim().isEmpty()) {
            throw new IllegalArgumentException("UI bundle is missing component source");
        }
        if (componentNames((String) src, name + ".lynk").isEmpty()) {
            throw new IllegalArgumentException("UI bundle '" + name + "' defines no component");
        }
        return writeComponent(name, (String) src, destDir, overwrite, project);
    }

    /** Writes a component's source to destDir after checking that it compiles. */
    static Path installSource(String name, String source, Path destDir, boolean overwrite, LynProject project) {
        String safe = sanitizeName(name);
        if (componentNames(source, safe + ".lynk").isEmpty()) throw new IllegalArgumentException(safe + " defines no component");
        return writeComponent(safe, source, destDir, overwrite, project);
    }

    /** Component names a source defines; throws the compiler's error when it does not compile. */
    public static List<String> componentNames(String source, String fileName) {
        CompiledFile cf = FileCompiler.compileSource(source, fileName, "UiKitCheck");
        List<String> names = new ArrayList<>();
        for (CompDef c : cf.analysis().components()) names.add(c.name);
        return names;
    }

    private static Path writeComponent(String name, String source, Path destDir, boolean overwrite, LynProject project) {
        String safe = sanitizeName(name);
        Path path = SourceFile.target(destDir, safe, project == null ? SourceFile.DEFAULT : project.config().extension);
        try {
            if (!overwrite && Files.exists(path, LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(path.toString());
            write(path, source, overwrite, project);
            return path;
        } catch (FileAlreadyExistsException e) {
            throw new IllegalStateException("Component already exists: " + path + " (pass --force to overwrite)");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Writes a source file for {@code project}, unless the project wouldn't build with it: one component or page with a
     * mistake, or with the name of another, would take every page of the app down. Never through a symbolic link, which
     * would change a file outside the folder it goes to.
     */
    static void write(Path path, String source, boolean overwrite, LynProject project) throws IOException {
        if (Files.isSymbolicLink(path)) throw new IllegalStateException(path + " is a symbolic link; not writing through it");
        String problem = project == null ? null : project.problemWith(path, source);
        if (problem != null) throw new IllegalArgumentException("Not written, because the app would no longer build: " + problem);
        if (path.getParent() != null) Files.createDirectories(path.getParent());
        if (overwrite) Java8.writeString(path, source);
        else Files.write(path, source.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE); // also of two at once only one
    }

    /** A component name usable as a file name: letters, digits and underscores, starting with a letter. */
    static String sanitizeName(String name) {
        String n = name == null ? "" : name;
        if (n.contains("/") || n.contains("\\") || n.contains("..")) {
            throw new IllegalArgumentException("Invalid component name: '" + n + "'");
        }
        String clean = n.replaceAll("[^A-Za-z0-9_]", "");
        if (clean.isEmpty() || !Character.isLetter(clean.charAt(0))) {
            throw new IllegalArgumentException("Invalid component name: '" + n + "'");
        }
        return Character.toUpperCase(clean.charAt(0)) + clean.substring(1);
    }

    /** Reads a built-in component from the classpath (the JAR), or from the source tree when running from it. */
    static String readBuiltIn(String name) {
        try (InputStream in = UiKit.class.getResourceAsStream(RESOURCE_DIR + name + ".lynk")) {
            if (in != null) return new String(Java8.readAllBytes(in), StandardCharsets.UTF_8);
        } catch (IOException ignored) {}
        for (Path dir : sourceDirs()) {
            Path p = dir.resolve(name + ".lynk");
            if (Files.isRegularFile(p)) return read(p);
        }
        throw new IllegalStateException("Built-in component " + name + " is missing from this lyn-kotlin build");
    }

    private static List<Path> sourceDirs() {
        String rel = "src/main/resources" + RESOURCE_DIR;
        List<Path> out = new ArrayList<>();
        out.add(Paths.get(rel).toAbsolutePath().normalize());
        String home = System.getenv("LYN_KOTLIN_HOME");
        if (home != null && !home.trim().isEmpty()) out.add(Paths.get(home, rel));
        try {
            Path loc = Paths.get(UiKit.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Path cur = Files.isDirectory(loc) ? loc : loc.getParent();
            for (int i = 0; i < 5 && cur != null; i++) {
                out.add(cur.resolve(rel));
                cur = cur.getParent();
            }
        } catch (Exception ignored) {}
        return out;
    }

    private static String read(Path p) {
        try {
            return Java8.readString(p);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** JSON with two-space indentation, so bundles read well on GitHub. */
    static String pretty(Object v, String indent) {
        String in = indent + "  ";
        if (v instanceof Map<?, ?>) {
            Map<?, ?> m = (Map<?, ?>) v;
            if (m.isEmpty()) return "{}";
            StringBuilder sb = new StringBuilder("{\n");
            Iterator<? extends Map.Entry<?, ?>> it = m.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<?, ?> e = it.next();
                sb.append(in).append(LynJson.quote(String.valueOf(e.getKey()))).append(": ").append(pretty(e.getValue(), in));
                sb.append(it.hasNext() ? ",\n" : "\n");
            }
            return sb.append(indent).append('}').toString();
        }
        if (v instanceof Collection<?>) {
            Collection<?> c = (Collection<?>) v;
            if (c.isEmpty()) return "[]";
            StringBuilder sb = new StringBuilder("[\n");
            Iterator<?> it = c.iterator();
            while (it.hasNext()) {
                sb.append(in).append(pretty(it.next(), in));
                sb.append(it.hasNext() ? ",\n" : "\n");
            }
            return sb.append(indent).append(']').toString();
        }
        return LynJson.stringify(v);
    }

    private static String str(Object v, String def) {
        return v == null || String.valueOf(v).trim().isEmpty() ? def : String.valueOf(v);
    }
}
