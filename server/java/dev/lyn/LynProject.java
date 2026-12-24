package dev.lyn;

import dev.lyn.compiler.SourceFile;
import dev.lyn.AdminRegistry.AdminMeta;
import dev.lyn.LynErrors.CompileError;
import dev.lyn.LynErrors.HttpError;
import dev.lyn.compiler.Analyzer.*;
import dev.lyn.compiler.FileCompiler;
import dev.lyn.compiler.HostCompiler;
import dev.lyn.compiler.FileCompiler.CompiledFile;
import dev.lyn.compiler.JsEmitter.CompMeta;
import dev.lyn.json.LynJson;
import dev.lyn.runtime.*;
import dev.lyn.util.Java8;
import dev.lyn.util.LogText;

import java.io.*;
import java.lang.reflect.*;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Discovers, compiles (in-process via JDK ToolProvider.getSystemJavaCompiler() — Java 8 through latest!),
 * loads, hot-reloads, and routes all .lynk files in a project.
 */
public final class LynProject {
    private static final ThreadLocal<LynProject> ACTIVE = new ThreadLocal<>();
    private static final AtomicInteger BUILD_SEQ = new AtomicInteger(0);

    public static final class CompEntry {
        private final String name;
        private final Object instance;
        private final Method method;
        private final String js;
        private final CompMeta meta;
        private final String file;
        private final int line;
        private final RouteAnn route;
        private final AuthAnn auth;
        private final List<PermissionAnn> permissions;
        private final List<Param> params;
        private RateLimitAnn rateLimit;

        public CompEntry(String name, Object instance, Method method, String js, CompMeta meta,
                         String file, int line, RouteAnn route, AuthAnn auth, List<Param> params) {
            this(name, instance, method, js, meta, file, line, route, auth, Collections.<PermissionAnn>emptyList(), params);
        }

        public CompEntry(String name, Object instance, Method method, String js, CompMeta meta,
                         String file, int line, RouteAnn route, AuthAnn auth,
                         List<PermissionAnn> permissions, List<Param> params) {
            this.name = name; this.instance = instance; this.method = method; this.js = js; this.meta = meta;
            this.file = file; this.line = line; this.route = route; this.auth = auth;
            this.permissions = permissions != null ? new ArrayList<>(permissions) : Collections.<PermissionAnn>emptyList();
            this.params = params;
        }
        public String name() { return name; }
        public Object instance() { return instance; }
        public Method method() { return method; }
        public String js() { return js; }
        public CompMeta meta() { return meta; }
        public String file() { return file; }
        public int line() { return line; }
        public RouteAnn route() { return route; }
        public AuthAnn auth() { return auth; }
        public List<PermissionAnn> permissions() { return permissions; }
        public List<Param> params() { return params; }
        /** @RateLimit on a page component (null: none); enforced like on RPCs and endpoints. */
        public RateLimitAnn rateLimit() { return rateLimit; }
        public CompEntry rateLimit(RateLimitAnn limit) { this.rateLimit = limit; return this; }
        private List<String> middleware = Collections.emptyList();
        /** @Middleware names on this page or layout, outermost first. */
        public List<String> middleware() { return middleware; }
        public CompEntry middleware(List<String> names) { this.middleware = names == null ? Collections.<String>emptyList() : new ArrayList<>(names); return this; }
    }

    public static final class PageRoute {
        private final String pattern;
        private final Pattern regex;
        private final List<String> paramNames;
        private final String comp;
        private final List<String> layouts;
        private final String file;
        private final boolean explicit;

        public PageRoute(String pattern, Pattern regex, List<String> paramNames, String comp,
                         List<String> layouts, String file, boolean explicit) {
            this.pattern = pattern; this.regex = regex; this.paramNames = paramNames;
            this.comp = comp; this.layouts = layouts; this.file = file; this.explicit = explicit;
        }
        public String pattern() { return pattern; }
        public Pattern regex() { return regex; }
        public List<String> paramNames() { return paramNames; }
        public String comp() { return comp; }
        public List<String> layouts() { return layouts; }
        public String file() { return file; }
        public boolean explicit() { return explicit; }
    }

    public static final class EndpointRoute {
        private final String pattern;
        private final Pattern regex;
        private final List<String> paramNames;
        private final List<String> methods;
        private final String name;
        private final Object instance;
        private final Method method;
        private final List<Param> fnParams;
        private final AuthAnn auth;
        private final RateLimitAnn rateLimit;
        private final List<PermissionAnn> permissions;
        private final AdminMeta admin;
        private final String docSummary;
        private final String file;
        private final int line;

        public EndpointRoute(String pattern, Pattern regex, List<String> paramNames, List<String> methods,
                             String name, Object instance, Method method, List<Param> fnParams,
                             AuthAnn auth, RateLimitAnn rateLimit, String file, int line) {
            this(pattern, regex, paramNames, methods, name, instance, method, fnParams, auth, rateLimit,
                Collections.<PermissionAnn>emptyList(), null, "", file, line);
        }

        public EndpointRoute(String pattern, Pattern regex, List<String> paramNames, List<String> methods,
                             String name, Object instance, Method method, List<Param> fnParams,
                             AuthAnn auth, RateLimitAnn rateLimit, List<PermissionAnn> permissions,
                             AdminMeta admin, String docSummary, String file, int line) {
            this.pattern = pattern; this.regex = regex; this.paramNames = paramNames; this.methods = methods;
            this.name = name; this.instance = instance; this.method = method; this.fnParams = fnParams;
            this.auth = auth; this.rateLimit = rateLimit;
            this.permissions = permissions != null ? new ArrayList<>(permissions) : Collections.<PermissionAnn>emptyList();
            this.admin = admin;
            this.docSummary = docSummary == null ? "" : docSummary;
            this.file = file; this.line = line;
        }
        public String pattern() { return pattern; }
        public Pattern regex() { return regex; }
        public List<String> paramNames() { return paramNames; }
        public List<String> methods() { return methods; }
        public String name() { return name; }
        public Object instance() { return instance; }
        public Method method() { return method; }
        public List<Param> fnParams() { return fnParams; }
        public AuthAnn auth() { return auth; }
        public RateLimitAnn rateLimit() { return rateLimit; }
        public List<PermissionAnn> permissions() { return permissions; }
        public AdminMeta admin() { return admin; }
        public String docSummary() { return docSummary; }
        public String file() { return file; }
        public int line() { return line; }
        private List<String> middleware = Collections.emptyList();
        /** @Middleware names on this endpoint, outermost first. */
        public List<String> middleware() { return middleware; }
        public EndpointRoute middleware(List<String> names) { this.middleware = names == null ? Collections.<String>emptyList() : new ArrayList<>(names); return this; }
    }

    /** Admin-only .lynk function annotated with @Admin (no @Route, never exposed on public /_lyn/rpc). */
    public static final class AdminFnEntry {
        private final String name;
        private final Object instance;
        private final Method method;
        private final List<Param> params;
        private final AuthAnn auth;
        private final RateLimitAnn rateLimit;
        private final List<PermissionAnn> permissions;
        private final AdminMeta admin;
        private final String docSummary;
        private final String file;
        private final int line;

        public AdminFnEntry(String name, Object instance, Method method, List<Param> params,
                            AuthAnn auth, RateLimitAnn rateLimit, List<PermissionAnn> permissions,
                            AdminMeta admin, String docSummary, String file, int line) {
            this.name = name; this.instance = instance; this.method = method; this.params = params;
            this.auth = auth; this.rateLimit = rateLimit;
            this.permissions = permissions != null ? new ArrayList<>(permissions) : Collections.<PermissionAnn>emptyList();
            this.admin = admin; this.docSummary = docSummary == null ? "" : docSummary;
            this.file = file; this.line = line;
        }
        public String name() { return name; }
        public Object instance() { return instance; }
        public Method method() { return method; }
        public List<Param> params() { return params; }
        public AuthAnn auth() { return auth; }
        public RateLimitAnn rateLimit() { return rateLimit; }
        public List<PermissionAnn> permissions() { return permissions; }
        public AdminMeta admin() { return admin; }
        public String docSummary() { return docSummary; }
        public String file() { return file; }
        public int line() { return line; }
        private List<String> middleware = Collections.emptyList();
        /** {@code @Middleware} names, outermost first. */
        public List<String> middleware() { return middleware; }
        public AdminFnEntry middleware(List<String> names) { this.middleware = names == null ? Collections.<String>emptyList() : new ArrayList<>(names); return this; }
    }

    public static final class RenderResult {
        private final String html;
        private final int status;
        private final Map<String, String> headers;
        private final String redirectUrl;
        private final int redirectStatus;
        private final ComponentContext ctx;
        private final boolean redirectExternal;

        public RenderResult(String html, int status, Map<String, String> headers,
                            String redirectUrl, int redirectStatus, ComponentContext ctx) {
            this(html, status, headers, redirectUrl, redirectStatus, ctx, false);
        }

        public RenderResult(String html, int status, Map<String, String> headers,
                            String redirectUrl, int redirectStatus, ComponentContext ctx, boolean redirectExternal) {
            this.html = html; this.status = status; this.headers = headers;
            this.redirectUrl = redirectUrl; this.redirectStatus = redirectStatus; this.ctx = ctx;
            this.redirectExternal = redirectExternal;
        }
        /** True when the page used Page.redirectExternal (an off-site target on purpose). */
        public boolean redirectExternal() { return redirectExternal; }
        public String html() { return html; }
        public int status() { return status; }
        public Map<String, String> headers() { return headers; }
        public String redirectUrl() { return redirectUrl; }
        public int redirectStatus() { return redirectStatus; }
        public ComponentContext ctx() { return ctx; }
    }

    public static final class CheckResult {
        private final int files;
        private final List<Map<String, Object>> diagnostics;
        private final boolean ok;

        public CheckResult(int files, List<Map<String, Object>> diagnostics, boolean ok) {
            this.files = files; this.diagnostics = diagnostics; this.ok = ok;
        }
        public int files() { return files; }
        public List<Map<String, Object>> diagnostics() { return diagnostics; }
        public boolean ok() { return ok; }
    }

    public static final class Match<T> {
        private final T route;
        private final Map<String, String> params;
        public Match(T route, Map<String, String> params) { this.route = route; this.params = params; }
        public T route() { return route; }
        public Map<String, String> params() { return params; }
    }

    public static final class FragmentResult {
        private final String html;
        private final ComponentContext ctx;
        public FragmentResult(String html, ComponentContext ctx) { this.html = html; this.ctx = ctx; }
        public String html() { return html; }
        public ComponentContext ctx() { return ctx; }
    }

    private static final class CompiledPattern {
        final Pattern regex;
        final List<String> names;
        CompiledPattern(Pattern regex, List<String> names) { this.regex = regex; this.names = names; }
    }

    private static final Set<String> HMR_SKIP_DIRS = new HashSet<>(Arrays.asList(
        ".git", "node_modules", "target", "build", ".lyn-cache"
    ));
    private static final int MAX_HMR_FILES = 5000;
    private static final long RECENT_MTIME_MS = 2000L;
    private static final long MAX_RECENT_HASH_BYTES = 2L * 1024L * 1024L;

    private static final class FileDigest {
        final long mtimeMillis;
        final int mtimeNanos;
        final long size;
        final String sha1;

        FileDigest(long mtimeMillis, int mtimeNanos, long size, String sha1) {
            this.mtimeMillis = mtimeMillis;
            this.mtimeNanos = mtimeNanos;
            this.size = size;
            this.sha1 = sha1;
        }
    }

    private final LynConfig config;
    private final LiveHub liveHub = LiveHub.global();
    private volatile ServerRegistry serverReg = new ServerRegistry();
    private final Map<Path, FileDigest> hmrDigests = new ConcurrentHashMap<>();
    private volatile String lastBuiltCodeHash = null;
    private volatile boolean lastBuildFailed = false;
    private final Map<Path, CompiledFile> compiledFiles = new LinkedHashMap<>();
    /** Generated classes this project registered with LynSourceMap (replaced on every rebuild). */
    private final List<String> sourceMapped = new ArrayList<>();
    private final Map<String, CompEntry> components = new LinkedHashMap<>();
    private final List<PageRoute> pageRoutes = new ArrayList<>();
    private final List<EndpointRoute> endpoints = new ArrayList<>();
    private final List<AdminFnEntry> adminOnlyFunctions = new ArrayList<>();
    private volatile PageRoute notFoundRoute;
    private volatile String versionHash = "";
    private volatile URLClassLoader currentLoader;
    /** The temp directory holding the classes currentLoader serves (deleted when a newer build replaces it). */
    private volatile Path currentWorkDir;

    /** Set by {@link #inMemory}. */
    private Consumer<Map<String, byte[]>> classCheck;

    public LynProject(LynConfig config) {
        this.config = config;
    }

    /** What `lynk build` compiled: an app without the compiler has its classes on the class path, and this says what is in them. */
    public static final class Built implements java.io.Serializable {
        private static final long serialVersionUID = 1;
        /** Compiled files by their path in the project, with / between its parts. */
        public final TreeMap<String, CompiledFile> files = new TreeMap<>();
        public String bootstrap;
        public final ArrayList<String> migrations = new ArrayList<>();
    }

    private static volatile Built builtApp;

    /** From now on every project of this process is this one, wherever its folder is. */
    public static void useBuilt(Built app) { builtApp = app; }
    public static boolean isBuilt() { return builtApp != null; }

    private final Built prebuilt = builtApp;

    private Map<Path, CompiledFile> prebuiltFiles() {
        Map<Path, CompiledFile> out = new TreeMap<>();
        for (Map.Entry<String, CompiledFile> e : prebuilt.files.entrySet()) out.put(config.root.resolve(e.getKey()).toAbsolutePath().normalize(), e.getValue());
        return out;
    }

    /** This project as `lynk build` writes it down: without sources and without the folders of this computer. */
    public synchronized Built toBuilt() {
        Built b = new Built();
        for (dev.lyn.db.LynDb.Migration m : migrations().values()) b.migrations.add(m.getClass().getName());
        b.bootstrap = bootstrapClass();
        for (Map.Entry<Path, CompiledFile> e : compiledFiles.entrySet()) {
            String rel = config.root.relativize(e.getKey()).toString().replace('\\', '/');
            b.files.put(rel, e.getValue().withoutSource(rel));
        }
        return b;
    }

    /** Where the last build put its classes. */
    public Path classesDir() { return currentWorkDir; }

    /**
     * For code of somebody else (Studio's demos of online components): the build writes no file, runs no annotation
     * processor, and {@code check} is given the compiled classes by name before the first of them is loaded.
     */
    public LynProject inMemory(Consumer<Map<String, byte[]>> check) {
        classCheck = check;
        return this;
    }

    /** Loads the classes of a build that is in memory. */
    private static final class MemoryLoader extends URLClassLoader {
        private final Map<String, byte[]> classes;

        MemoryLoader(Map<String, byte[]> classes, ClassLoader parent) {
            super(new URL[0], parent);
            this.classes = classes;
        }

        @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
            byte[] b = classes.get(name);
            if (b == null) throw new ClassNotFoundException(name);
            return defineClass(name, b, 0, b.length);
        }
    }

    /** A class compiled from this project's app/ (or .lynk files) in the current build; null when there is none. */
    public Class<?> projectClass(String name) {
        URLClassLoader loader = currentLoader;
        if (loader == null) return null;
        try {
            return Class.forName(name, true, loader);
        } catch (ClassNotFoundException | LinkageError e) {
            return null;
        }
    }

    /**
     * The app's classes that implement LynDb.Migration, by name: what `lynk migrate` and Studio run. They are in the
     * migrations folder (lyn.json "migrations", default database/migrations) or anywhere in app/ or src/. Only these
     * are initialized; a migration needs a public no-argument constructor.
     */
    public synchronized Map<String, dev.lyn.db.LynDb.Migration> migrations() {
        if (currentLoader == null) load();
        else reloadIfChanged();
        Map<String, dev.lyn.db.LynDb.Migration> out = new TreeMap<>();
        if (currentLoader == null) return out;
        if (prebuilt != null) {
            for (String name : prebuilt.migrations) {
                try {
                    out.put(name.substring(name.lastIndexOf('.') + 1), (dev.lyn.db.LynDb.Migration) Class.forName(name, true, currentLoader).getDeclaredConstructor().newInstance());
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("Migration " + name + " can't be created: " + e, e);
                }
            }
            return out;
        }
        for (Path p : helperFiles()) {
            try {
                String name = classNameOf(p);
                if (name == null) continue;
                String simple = name.substring(name.lastIndexOf('.') + 1);
                Class<?> cls = Class.forName(name, false, currentLoader);
                if (!dev.lyn.db.LynDb.Migration.class.isAssignableFrom(cls) || cls.isInterface() || Modifier.isAbstract(cls.getModifiers())) continue;
                if (out.put(simple, (dev.lyn.db.LynDb.Migration) cls.getDeclaredConstructor().newInstance()) != null) {
                    throw new IllegalStateException("Two migrations are called " + simple);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Migration " + displayPath(p) + " can't be created: " + e, e);
            }
        }
        return out;
    }

    /**
     * Releases this project's compiled classes and deletes their temp directory. Optional: every build directory
     * still alive is also deleted when the JVM exits. The project must not render or handle requests afterwards.
     */
    public synchronized void close() {
        if (currentLoader != null) {
            try { currentLoader.close(); } catch (IOException ignored) {}
            currentLoader = null;
        }
        Path dir = currentWorkDir;
        currentWorkDir = null;
        if (dir != null) BuildDirs.release(dir);
        for (String fqcn : sourceMapped) LynSourceMap.unregister(fqcn);
        sourceMapped.clear();
    }

    /** The temp directory the live build's classes are loaded from (null before the first build or after close). */
    Path buildDir() { return currentWorkDir; }

    public static LynProject fromDir(Path dir) {
        return new LynProject(LynConfig.load(dir)).load();
    }

    /** Renders a component by name (a page's fallback, Studio's preview). */
    public static LynNode renderActiveComponent(String name, Map<String, Object> props) {
        LynProject proj = ACTIVE.get();
        if (proj == null) throw new IllegalStateException("No active LynProject while rendering <" + name + ">");
        CompEntry entry = proj.components.get(name);
        if (entry == null) throw new HttpError("Unknown component <" + name + ">", 500);
        return guarded(name, () -> invokeComponent(entry, props));
    }

    /** Calls a component's function with props by name. */
    public static LynNode invokeComponent(CompEntry entry, Map<String, Object> props) {
        try {
            Object node = HostValues.INSTANCE.call(entry.method(), entry.instance(), entry.params(), props != null ? props : Collections.<String, Object>emptyMap(), false);
            return node != null ? (LynNode) node : new LynNode("");
        } catch (InvocationTargetException ite) {
            if (ite.getCause() instanceof RuntimeException) throw (RuntimeException) ite.getCause();
            if (ite.getCause() instanceof Error) throw (Error) ite.getCause();
            throw new RuntimeException(ite.getCause());
        }
    }

    /**
     * A component inside a page. Pages and layouts are refused before rendering (LynApp); anywhere else a guarded
     * component is left out for those who may not see it, and its code doesn't run.
     */
    public static LynNode guarded(String name, java.util.function.Supplier<LynNode> render) {
        LynProject proj = ACTIVE.get();
        CompEntry entry = proj == null ? null : proj.components.get(name);
        if (entry != null) {
            if (entry.auth() != null && proj.serverReg.authStatus(entry.auth(), dev.lyn.auth.LynAuth.user()) != 0) return new LynNode("");
            for (PermissionAnn p : entry.permissions()) {
                if (p.enforce() && !Permissions.allowed(p.key())) {
                    String fb = p.fallback();
                    if (fb != null && !fb.isEmpty() && proj.components.containsKey(fb) && !fb.equals(name)) return renderActiveComponent(fb, Collections.<String, Object>emptyMap());
                    return new LynNode(fb);
                }
            }
        }
        LynNode node = render.get();
        return node != null ? node : new LynNode("");
    }

    public LynConfig config() { return config; }
    public LiveHub liveHub() { return liveHub; }
    public ServerRegistry serverRegistry() { return serverReg; }
    public Map<String, CompEntry> components() { return components; }
    public List<PageRoute> pageRoutes() { return pageRoutes; }
    public List<EndpointRoute> endpoints() { return endpoints; }
    public List<AdminFnEntry> adminOnlyFunctions() { return adminOnlyFunctions; }
    public Map<Path, CompiledFile> compiledFiles() { return compiledFiles; }
    public String versionHash() { return versionHash; }

    public synchronized LynProject load() {
        rebuild();
        return this;
    }

    /**
     * Fast stat-based HMR fingerprint for development mode. Never invokes the compiler, so editing a
     * {@code .lynk} file into a syntax or type error still produces a new {@code code} hash.
     *
     * @return map containing {@code code}, {@code css}, and {@code version} (equal to {@code code})
     */
    public Map<String, String> hmrFingerprint() {
        String code = hmrCodeFingerprint();
        String css = hmrCssFingerprint();
        Map<String, String> out = new LinkedHashMap<>();
        out.put("code", code);
        out.put("css", css);
        out.put("version", code);
        return out;
    }

    private String hmrCodeFingerprint() {
        Set<Path> files = new TreeSet<>();
        for (Path dir : config.sourceDirs()) collectByExt(dir, files, ".lynk", ".lkot", ".kt", ".java");
        for (Path p : helperFiles()) files.add(p);
        Path lynJson = config.root.resolve("lyn.json").toAbsolutePath().normalize();
        if (Files.isRegularFile(lynJson)) files.add(lynJson);
        return digestPaths(files);
    }

    /** The app's own Java classes: app/, the migrations, src/ of older projects, .java files in ui/, and the bootstrap. */
    Set<Path> helperFiles() { return helperFiles(config); }

    /** The same for a project that isn't built: the editor's check compiles a page with them. */
    public static Set<Path> helperFiles(LynConfig config) {
        Set<Path> out = new TreeSet<>();
        for (Path dir : config.javaDirs()) collectByExt(dir, out, ".kt", ".java");
        for (Path dir : config.sourceDirs()) collectByExt(dir, out, ".kt", ".java");
        Path boot = bootstrapFile(config);
        if (boot != null && Files.isRegularFile(boot)) out.add(boot);
        return out;
    }

    /** lyn.json's "bootstrap" when it is a file ("app/AppSetup.kt"); null when it is a class name or not given. */
    Path bootstrapFile() { return bootstrapFile(config); }

    private static Path bootstrapFile(LynConfig config) {
        String b = config.bootstrap == null ? "" : config.bootstrap.trim();
        return b.endsWith(".kt") || b.endsWith(".java") ? config.root.resolve(b).toAbsolutePath().normalize() : null;
    }

    /** The class lyn.json's "bootstrap" names, given as a file or as a class name; null when it names none. */
    public String bootstrapClass() {
        if (prebuilt != null) return prebuilt.bootstrap;
        Path file = bootstrapFile();
        if (file == null) return config.bootstrap == null || config.bootstrap.trim().isEmpty() ? null : config.bootstrap.trim();
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("lyn.json \"bootstrap\": no file " + displayPath(file));
        }
        try {
            return classNameOf(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The class a helper file declares: its package and its file name. Null when it has no package. */
    private static String classNameOf(Path file) throws IOException {
        String code = Java8.readString(file).replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("//[^\\n]*", " ");
        Matcher pkg = PACKAGE_DECL.matcher(code);
        String name = file.getFileName().toString(), simple = name.replaceAll("\\.(kt|java)$", "");
        // A Kotlin file without a class of its name has its functions in <Name>Kt
        if (name.endsWith(".kt") && !Pattern.compile("\\b(class|object|interface)\\s+" + Pattern.quote(simple) + "\\b").matcher(code).find()) {
            simple = Character.toUpperCase(simple.charAt(0)) + simple.substring(1) + "Kt";
        }
        return pkg.find() ? pkg.group(1).replace("`", "") + "." + simple : simple;
    }

    private String hmrCssFingerprint() {
        Set<Path> files = new TreeSet<>();
        collectByExt(config.publicDir, files, ".css");
        return digestPaths(files);
    }

    private static void collectByExt(final Path dir, final Set<Path> out, final String... exts) {
        if (dir == null || !Files.isDirectory(dir)) return;
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes attrs) {
                    if (out.size() >= MAX_HMR_FILES) return FileVisitResult.TERMINATE;
                    Path name = d.getFileName();
                    if (!d.equals(dir) && name != null && HMR_SKIP_DIRS.contains(name.toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (out.size() >= MAX_HMR_FILES) return FileVisitResult.TERMINATE;
                    if (attrs.isRegularFile()) {
                        String fn = file.getFileName().toString().toLowerCase(Locale.ROOT);
                        for (String ext : exts) {
                            if (fn.endsWith(ext)) {
                                out.add(file.toAbsolutePath().normalize());
                                break;
                            }
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {}
    }

    private String digestPaths(Set<Path> files) {
        long nowMs = System.currentTimeMillis();
        StringBuilder sb = new StringBuilder();
        for (Path p : files) {
            try {
                BasicFileAttributes attrs = Files.readAttributes(p, BasicFileAttributes.class);
                long mtMs = attrs.lastModifiedTime().toMillis();
                int mtNs = attrs.lastModifiedTime().toInstant().getNano();
                long sz = attrs.size();
                FileDigest cached = hmrDigests.get(p);
                String contentSha;
                if (cached != null && cached.mtimeMillis == mtMs && cached.mtimeNanos == mtNs
                    && cached.size == sz && Math.abs(nowMs - mtMs) > RECENT_MTIME_MS) {
                    contentSha = cached.sha1;
                } else {
                    contentSha = sz <= MAX_RECENT_HASH_BYTES ? sha1FileBytes(p) : "";
                    hmrDigests.put(p, new FileDigest(mtMs, mtNs, sz, contentSha));
                }
                sb.append(displayPath(p)).append('|').append(mtMs).append(':').append(mtNs)
                  .append('|').append(sz).append('|').append(contentSha).append('\n');
            } catch (IOException ignored) {
                sb.append(displayPath(p)).append("|missing\n");
            }
        }
        if (hmrDigests.size() > MAX_HMR_FILES) hmrDigests.clear();
        return FileCompiler.sha1Hex(sb.toString());
    }

    private static String sha1FileBytes(Path p) {
        try {
            byte[] raw = Files.readAllBytes(p);
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] dig = md.digest(raw);
            StringBuilder sb = new StringBuilder(dig.length * 2);
            for (byte b : dig) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    public synchronized boolean reloadIfChanged() {
        if (!config.hmrEnabled()) return false;
        String currentCode = hmrCodeFingerprint();
        if (!lastBuildFailed && currentCode.equals(lastBuiltCodeHash)) {
            return false;
        }
        rebuild();
        return true;
    }

    /** The project's .lynk files in its source folders, sorted. */
    List<Path> discoverFiles() {
        List<Path> files = lynkFiles(config);
        if (planned != null && !files.contains(planned)) {
            files.add(planned);
            Collections.sort(files);
        }
        return files;
    }

    /** A file as it would be, for {@link #problemWith}: the build reads this text in place of what is on disk. */
    private Path planned;
    private String plannedSource;

    /**
     * Why the project wouldn't build with {@code source} as its file {@code file}, in one line; null when it would, or
     * when no source folder holds that file. A project that doesn't build as it is hears only of mistakes in this file.
     * Nothing is written, and the running build stays as it is.
     */
    public String problemWith(Path file, String source) {
        Path at = file.toAbsolutePath().normalize();
        boolean read = false;
        for (Path dir : config.sourceDirs()) read |= at.startsWith(dir);
        if (!read) return null;
        List<Map<String, Object>> found = buildProblems(at, source);
        Map<String, Object> first = null;
        for (Map<String, Object> d : found) if (first == null && at.toString().equals(d.get("file"))) first = d;
        if (first == null && !found.isEmpty() && buildProblems(null, null).isEmpty()) first = found.get(0);
        if (first == null) return null;
        return displayPath(Paths.get(String.valueOf(first.get("file")))) + ":" + first.get("line") + ": " + String.valueOf(first.get("message")).replaceAll("\\s*\\n\\s*", " ");
    }

    private List<Map<String, Object>> buildProblems(Path file, String source) {
        LynProject other = new LynProject(config);
        other.planned = file;
        other.plannedSource = source;
        try {
            return other.problems(other::rebuild);
        } finally {
            other.close();
        }
    }

    /** The .lynk and .lkot files of a project, sorted, wherever its lyn.json says they are. */
    public static List<Path> lynkFiles(LynConfig config) {
        Set<Path> out = new TreeSet<>();
        for (Path dir : config.sourceDirs()) {
            if (!Files.isDirectory(dir)) continue;
            try (Stream<Path> s = Files.walk(dir)) {
                s.filter(p -> SourceFile.isSource(p) && Files.isRegularFile(p))
                 .forEach(p -> out.add(p.toAbsolutePath().normalize()));
            } catch (IOException e) {
                // a folder that can't be read has no files
            }
        }
        return new ArrayList<>(out);
    }

    /** The project's .lynk and .lkot files, sorted: what Studio lists. */
    public List<Path> files() { return discoverFiles(); }

    private volatile double lastBuildMs;

    /** How long the last build took, in milliseconds. */
    public double lastBuildMs() { return lastBuildMs; }

    public synchronized void rebuild() {
        long t0 = System.nanoTime();
        try {
            build();
        } finally {
            lastBuildMs = (System.nanoTime() - t0) / 1_000_000.0;
        }
    }

    private void build() {
        String codeHash = prebuilt == null ? hmrCodeFingerprint() : "built";
        List<Path> paths = prebuilt == null ? discoverFiles() : new ArrayList<>(prebuiltFiles().keySet());

        if (prebuilt == null && paths.isEmpty() && helperFiles().isEmpty()) {
            for (String fqcn : sourceMapped) LynSourceMap.unregister(fqcn);
            sourceMapped.clear();
            compiledFiles.clear();
            components.clear();
            pageRoutes.clear();
            endpoints.clear();
            adminOnlyFunctions.clear();
            notFoundRoute = null;
            ServerRegistry emptyReg = new ServerRegistry();
            emptyReg.setAuthChecker(serverReg.authChecker());
            serverReg = emptyReg;
            versionHash = BrowserRuntime.version();
            lastBuiltCodeHash = codeHash;
            lastBuildFailed = false;
            return;
        }

        int buildId = BUILD_SEQ.incrementAndGet();
        Path workDir = classCheck == null ? BuildDirs.create(buildId) : null; // null: in memory
        List<String> hashes = new ArrayList<>();
        Map<Path, CompiledFile> newCompiledFiles = new LinkedHashMap<>();
        Map<String, CompEntry> newComponents = new LinkedHashMap<>();
        List<PageRoute> newPageRoutes = new ArrayList<>();
        List<EndpointRoute> newEndpoints = new ArrayList<>();
        List<AdminFnEntry> newAdminOnly = new ArrayList<>();
        ServerRegistry newServerReg = new ServerRegistry();
        newServerReg.setAuthChecker(serverReg.authChecker());
        PageRoute[] newNotFound = new PageRoute[1];
        URLClassLoader nextLoader = null;
        boolean built = false;
        try {
            Map<String, byte[]> classes = new LinkedHashMap<>(); // in memory, by class name
            checkOneFileEach(paths);

            Map<Path, String> sources = new LinkedHashMap<>();
            for (Path p : prebuilt == null ? paths : new ArrayList<Path>()) {
                try {
                    sources.put(p, p.equals(planned) ? plannedSource : Java8.readString(p));
                } catch (IOException e) {
                    throw new RuntimeException("Failed reading " + p, e);
                }
            }
            HostCompiler compiler = prebuilt == null ? HostCompiler.get() : null;
            Map<Path, CompiledFile> compiled = compiler != null ? compiler.compile(config, sources, helperFiles(), workDir, classes) : prebuiltFiles();
            newCompiledFiles.putAll(compiled);
            for (CompiledFile cf : compiled.values()) hashes.add(cf.hash());

            // What browser code calls: only these are reachable on /_lyn/rpc (as in Lyn PHP)
            Set<String> browserCalls = new HashSet<>();
            for (CompiledFile cf : newCompiledFiles.values()) browserCalls.addAll(cf.serverCalls());
            checkGuardsCanRun(newCompiledFiles, browserCalls);
            checkRouteFunctionsNotCalled(newCompiledFiles);
            if (classCheck != null) classCheck.accept(classes);

            try {
                nextLoader = workDir == null ? new MemoryLoader(classes, LynProject.class.getClassLoader())
                    : new URLClassLoader(new URL[] { workDir.toUri().toURL() }, LynProject.class.getClassLoader());
                if (prebuilt != null) nextLoader = new URLClassLoader(new URL[0], LynProject.class.getClassLoader()); // the app's classes are on the class path

                for (Map.Entry<Path, CompiledFile> e : newCompiledFiles.entrySet()) {
                    Path path = e.getKey();
                    CompiledFile cf = e.getValue();
                    Class<?> clazz = nextLoader.loadClass(cf.fqcn());
                    Object instance = null; // Kotlin's top-level functions are static

                    for (CompDef cd : cf.analysis().components()) {
                        Method m = findMethodByName(clazz, cd.name, cd.params.size());
                        if (m == null) throw new IllegalStateException("No component " + cd.name + " in " + cf.fqcn());
                        newComponents.put(cd.name, new CompEntry(
                            cd.name, instance, m, cf.jsComponents().getOrDefault(cd.name, ""),
                            cf.meta().get(cd.name), path.toString(), cd.line, cd.route, cd.auth, cd.permissions, cd.params
                        ).rateLimit(cd.rateLimit).middleware(cd.middleware));
                        if (cd.route != null) {
                            CompiledPattern pat = compilePattern(cd.route.path());
                            newPageRoutes.add(new PageRoute(
                                cd.route.path(), pat.regex, pat.names, cd.name, layoutsForFile(path, newCompiledFiles), path.toString(), true
                            ));
                        }
                    }

                    for (FnDef fn : cf.analysis().functions()) {
                        Method m = findMethodByName(clazz, fn.name, fn.params.size());
                        if (m == null) continue;
                        if (fn.route != null) {
                            CompiledPattern pat = compilePattern(fn.route.path());
                            newEndpoints.add(new EndpointRoute(
                                fn.route.path(), pat.regex, pat.names, fn.route.methods(),
                                fn.name, instance, m, fn.params, fn.auth, fn.rateLimit,
                                fn.permissions, fn.admin, fn.docSummary, path.toString(), fn.line
                            ).middleware(fn.middleware));
                            continue; // an endpoint is reached at its route only, never through /_lyn/rpc
                        }
                        boolean called = browserCalls.contains(fn.name) && !fn.isPrivate;
                        // Admin-only @Admin function with no browser callers:
                        // keep exclusively on /_lyn/admin/api/invoke (NEVER exposed on public /_lyn/rpc!)
                        if (fn.admin != null && !called) {
                            newAdminOnly.add(new AdminFnEntry(
                                fn.name, instance, m, fn.params, fn.auth, fn.rateLimit,
                                fn.permissions, fn.admin, fn.docSummary, path.toString(), fn.line
                            ).middleware(fn.middleware));
                            continue;
                        }
                        // private/protected helpers stay server-only: never reachable through /_lyn/rpc
                        if (fn.isPrivate) continue;
                        newServerReg.register(new ServerRegistry.Entry(
                            fn.name, instance, m, path.toString(), fn.line, fn.params, fn.auth, fn.rateLimit,
                            fn.permissions, fn.admin, fn.docSummary
                        ).browser(called).middleware(fn.middleware).service(fn.service));
                    }
                }

                buildFileRoutes(paths, newCompiledFiles, newPageRoutes, newNotFound);
                newPageRoutes.sort(Comparator.comparingInt((PageRoute r) -> routeWeight(r.pattern())).thenComparing(PageRoute::pattern));
                newEndpoints.sort(Comparator.comparingInt((EndpointRoute r) -> routeWeight(r.pattern())).thenComparing(EndpointRoute::pattern));

                checkOneAddressEach(newPageRoutes, newEndpoints);

                // Atomic swap after full compilation + class loading succeeded
                for (String fqcn : sourceMapped) LynSourceMap.unregister(fqcn);
                sourceMapped.clear();
                for (Map.Entry<Path, CompiledFile> e : newCompiledFiles.entrySet()) {
                    CompiledFile cf = e.getValue();
                    LynSourceMap.register(cf.fqcn(), cf.file(), displayPath(e.getKey()), null);
                    sourceMapped.add(cf.fqcn());
                }

                if (currentLoader != null) {
                    try { currentLoader.close(); } catch (IOException ignored) {}
                }
                currentLoader = nextLoader;
                nextLoader = null;
                Path previous = currentWorkDir;
                currentWorkDir = workDir;
                compiledFiles.clear();
                compiledFiles.putAll(newCompiledFiles);
                components.clear();
                components.putAll(newComponents);
                pageRoutes.clear();
                pageRoutes.addAll(newPageRoutes);
                endpoints.clear();
                endpoints.addAll(newEndpoints);
                adminOnlyFunctions.clear();
                adminOnlyFunctions.addAll(newAdminOnly);
                notFoundRoute = newNotFound[0];
                serverReg = newServerReg;
                versionHash = FileCompiler.sha1Hex(String.join(":", hashes) + ":" + BrowserRuntime.version()).substring(0, 12);
                lastBuiltCodeHash = codeHash;
                lastBuildFailed = false;
                built = true;
                if (previous != null && !previous.equals(workDir)) BuildDirs.release(previous);
            } catch (RuntimeException re) {
                throw re;
            } catch (Exception ex) {
                throw new RuntimeException("Failed loading compiled .lynk classes: " + ex.getMessage(), ex);
            }
        } finally {
            if (!built) {
                if (nextLoader != null) {
                    try { nextLoader.close(); } catch (IOException ignored) {}
                }
                // Never poison dirty tracking on a failed build: next request will retry compiling
                lastBuildFailed = true;
                lastBuiltCodeHash = null;
                BuildDirs.release(workDir); // a failed build leaves nothing behind
            }
        }
    }

    /**
     * An @Route function is reached at its route only. Browser code calling it by name would need it on /_lyn/rpc
     * too, so that is a compile error: fetch its URL with call(...), or move the work into a plain function.
     */
    private void checkRouteFunctionsNotCalled(Map<Path, CompiledFile> compiled) {
        Set<String> browserCalls = new HashSet<>();
        Set<String> plain = new HashSet<>();
        for (CompiledFile cf : compiled.values()) {
            browserCalls.addAll(cf.serverCalls());
            for (FnDef fn : cf.analysis().functions()) if (fn.route == null && !fn.isPrivate) plain.add(fn.name);
        }
        for (CompiledFile cf : compiled.values()) {
            for (FnDef fn : cf.analysis().functions()) {
                if (fn.route == null || !browserCalls.contains(fn.name) || plain.contains(fn.name)) continue;
                throw new CompileError("Browser code calls " + fn.name + "(), which has @Route(\"" + fn.route.path() + "\"): an endpoint "
                    + "is reached at its route only, never through /_lyn/rpc. Fetch it with call(\"" + fn.route.path() + "\"), or "
                    + "put the work in a public function without @Route", cf.file(), Math.max(1, fn.line), 1);
            }
        }
    }

    /** What an unknown {@code <Name>} says: the compiler asks for it. */
    public static String unknownComponentMessage(String name, Set<String> defined) {
        String msg = "Unknown component <" + name + ">: no .lynk or .lkot file in this project defines it.";
        for (String d : defined) {
            if (d.equalsIgnoreCase(name)) return msg + " Did you mean <" + d + ">? Component names are case-sensitive.";
        }
        if (dev.lyn.ui.UiKit.find(name) != null) {
            return msg + " It is a built-in UI component: run `lynk ui:add " + name + "` to add it to ui/components/.";
        }
        return msg + " Define it as `fun " + name + "(...): LynNode` in a .lynk file under ui/, or check the spelling.";
    }

    private static final Pattern PACKAGE_DECL = Pattern.compile("(?m)^\\s*package\\s+([\\w.`]+)");

    public String displayPath(Path p) {
        Path abs = p.toAbsolutePath().normalize();
        return (abs.startsWith(config.root) ? config.root.relativize(abs) : abs).toString().replace('\\', '/');
    }

    private static String guardsOf(AuthAnn auth, List<PermissionAnn> perms, RateLimitAnn rate) {
        StringBuilder sb = new StringBuilder();
        if (auth != null) sb.append("auth ").append(auth.ability());
        if (perms != null) for (PermissionAnn p : perms) sb.append("|perm ").append(p.key()).append(p.enforce());
        if (rate != null) sb.append("|rate ").append(rate.max()).append('/').append(rate.perSeconds());
        return sb.toString();
    }

    /**
     * Guards that would be accepted but never run are compile errors: on a private function (requests can't reach it, and
     * server code calls it directly), @RateLimit on a component that is no page or layout, and names used twice where
     * which of the two guards runs would depend on chance.
     */
    private void checkGuardsCanRun(Map<Path, CompiledFile> compiled, Set<String> browserCalls) {
        List<CompileError> errors = new ArrayList<>();
        List<Path> files = new ArrayList<>(compiled.keySet());
        Collections.sort(files);
        Path pagesDir = config.pagesDir();
        Map<String, CompDef> comps = new HashMap<>();
        Map<String, String> places = new HashMap<>(); // "<Name>" or "name()" -> file:line of the first one
        Set<String> byName = new HashSet<>(browserCalls); // functions looked up by name: browsers, services, the Admin Console
        for (CompiledFile cf : compiled.values()) for (FnDef fn : cf.analysis().functions()) {
            if (fn.route == null && !fn.isPrivate && (fn.service != null || fn.admin != null || !guardsOf(fn.auth, fn.permissions, fn.rateLimit).isEmpty())) byName.add(fn.name);
        }
        for (Path p : files) {
            CompiledFile cf = compiled.get(p);
            List<CompDef> cds = cf.analysis().components();
            boolean anyRoute = false;
            for (CompDef cd : cds) anyRoute |= cd.route != null;
            for (int i = 0; i < cds.size(); i++) {
                CompDef cd = cds.get(i);
                CompDef other = comps.put(cd.name, cd);
                if (other != null && !guardsOf(other.auth, other.permissions, other.rateLimit).equals(guardsOf(cd.auth, cd.permissions, cd.rateLimit))) {
                    errors.add(new CompileError("Two components are called " + cd.name + " and have different guards (the other one is at " + places.get("<" + cd.name + ">") + "). Component names are shared by all files, so only one of them is used: rename one", cf.file(), cd.line, 1));
                } else if (other != null) {
                    errors.add(sameName("<" + cd.name + ">", "component", "", places, cf.file(), cd.line));
                }
                places.putIfAbsent("<" + cd.name + ">", displayPath(p) + ":" + cd.line);
                boolean routed = cd.route != null || (pagesDir != null && p.startsWith(pagesDir) && i == cds.size() - 1 && (!anyRoute || SourceFile.withoutExtension(p.getFileName().toString()).equals("layout")));
                if (!cd.middleware.isEmpty() && !routed) {
                    errors.add(new CompileError("@Middleware has no effect on " + cd.name + ", which is neither a page nor a layout: put it on the page", cf.file(), cd.line, 1));
                }
                if (cd.rateLimit != null && !routed) {
                    errors.add(new CompileError("@RateLimit has no effect on " + cd.name + ", which is neither a page nor a layout: put it on the page", cf.file(), cd.line, 1));
                }
            }
            Map<String, FnDef> fns = new HashMap<>();
            for (FnDef fn : cf.analysis().functions()) {
                String guards = guardsOf(fn.auth, fn.permissions, fn.rateLimit);
                if (fn.isPrivate && !fn.middleware.isEmpty() && fn.route == null && fn.admin == null) {
                    errors.add(new CompileError("@Middleware on " + fn.name + "() never runs: it is private, so only your server code calls it, and middleware runs on requests", cf.file(), fn.line, 1));
                }
                if (fn.isPrivate && !guards.isEmpty() && fn.route == null && fn.admin == null) {
                    errors.add(new CompileError("The guard on " + fn.name + "() never runs: it is private, so only your server code calls it, and guards apply to requests. Put it on the public function, or check LynAuth.can(...) inside", cf.file(), fn.line, 1));
                }
                FnDef other = fns.put(fn.name + "/" + fn.params.size(), fn);
                if (other != null && (other.isPrivate != fn.isPrivate || !guards.equals(guardsOf(other.auth, other.permissions, other.rateLimit)))) {
                    errors.add(new CompileError("Two functions are called " + fn.name + "() with " + fn.params.size() + " parameter(s) and have different guards: rename one", cf.file(), fn.line, 1));
                } else if (fn.route == null && !fn.isPrivate && byName.contains(fn.name) && places.containsKey(fn.name + "()")) {
                    errors.add(sameName(fn.name + "()", "server function", ", or make it private", places, cf.file(), fn.line));
                }
                // Endpoints are known by their URL, and a file's own code calls its own functions: those may share a name
                if (fn.route == null && !fn.isPrivate) places.putIfAbsent(fn.name + "()", displayPath(p) + ":" + fn.line);
            }
        }
        if (!errors.isEmpty()) throw errors.size() == 1 ? errors.get(0) : new LynErrors.CompileErrors(errors);
    }

    /**
     * index.lynk beside index.lkot would be two pages at one address (or two layouts, or two 404 pages) whatever their
     * components are called, and Card.lynk beside Card.lkot is a rename that left the old file behind.
     */
    private void checkOneFileEach(List<Path> paths) {
        List<CompileError> errors = new ArrayList<>();
        Map<Path, Path> first = new HashMap<>();
        for (Path p : paths) {
            Path other = first.putIfAbsent(p.resolveSibling(SourceFile.withoutExtension(p.getFileName().toString())), p);
            if (other != null) errors.add(new CompileError(displayPath(other) + " and " + displayPath(p) + " differ only in their extension, and both are read: keep one of them", p.toAbsolutePath().normalize().toString(), 1, 1));
        }
        if (!errors.isEmpty()) throw errors.size() == 1 ? errors.get(0) : new LynErrors.CompileErrors(errors);
    }

    /** Of two pages, or two endpoints with a method in common, at one address only one would ever answer. */
    private void checkOneAddressEach(List<PageRoute> pages, List<EndpointRoute> endpoints) {
        List<CompileError> errors = new ArrayList<>();
        Map<String, String[]> first = new HashMap<>();
        for (PageRoute r : pages) {
            String[] other = first.putIfAbsent(r.regex().pattern(), new String[] { r.comp(), r.file() });
            if (other != null) errors.add(new CompileError(r.comp() + " and " + other[0] + " (" + displayPath(Paths.get(other[1])) + ") are both the page at " + r.pattern() + ": give one of them another address", r.file(), 1, 1));
        }
        for (EndpointRoute r : endpoints) for (String m : r.methods()) {
            String[] other = first.putIfAbsent(m + " " + r.regex().pattern(), new String[] { r.name(), r.file() });
            if (other != null) errors.add(new CompileError(r.name() + "() and " + other[0] + "() (" + displayPath(Paths.get(other[1])) + ") both answer " + m + " " + r.pattern() + ": give one of them another address or method", r.file(), r.line(), 1));
        }
        if (!errors.isEmpty()) throw errors.size() == 1 ? errors.get(0) : new LynErrors.CompileErrors(errors);
    }

    /** Of two with one name, the one loaded last would replace the other, with its guards (a @Permission on one, none on the other). */
    private static CompileError sameName(String what, String kind, String hint, Map<String, String> places, String file, int line) {
        return new CompileError(what + " is also defined at " + places.get(what) + ". A " + kind + " is known by its name in the whole app, so one would replace the other (and its guards). Give one of them another name" + hint, file, line, 1);
    }

    private static Method findMethodByName(Class<?> cls, String name, int arity) {
        for (Method m : cls.getDeclaredMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == arity) return m;
        }
        return null;
    }

    private void buildFileRoutes(List<Path> paths, Map<Path, CompiledFile> compiled,
                                 List<PageRoute> outRoutes, PageRoute[] outNotFound) {
        Path pagesDir = config.pagesDir();
        if (pagesDir == null || (prebuilt == null && !Files.isDirectory(pagesDir))) return;

        Set<String> explicitFiles = new HashSet<>();
        for (PageRoute pr : outRoutes) if (pr.explicit()) explicitFiles.add(pr.file());

        for (Path p : paths) {
            if (!p.startsWith(pagesDir)) continue;
            String fileName = p.getFileName().toString();
            String base = SourceFile.withoutExtension(fileName);
            CompiledFile cf = compiled.get(p);
            if (cf == null || cf.analysis().components().isEmpty()) continue;
            CompDef lastComp = cf.analysis().components().get(cf.analysis().components().size() - 1);

            if (base.equals("layout")) continue;
            if (base.equals("not_found")) {
                CompiledPattern pat = compilePattern("/*path");
                outNotFound[0] = new PageRoute("/*path", pat.regex, pat.names, lastComp.name, layoutsForFile(p, compiled), p.toString(), false);
                continue;
            }
            if (explicitFiles.contains(p.toString())) continue;

            String url = fileRouteUrl(pagesDir, p);
            CompiledPattern pat = compilePattern(url);
            outRoutes.add(new PageRoute(url, pat.regex, pat.names, lastComp.name, layoutsForFile(p, compiled), p.toString(), false));
        }
    }

    /** The URL a page file under ui/pages answers at: index is its folder, [id] a parameter, [...rest] the rest. */
    static String fileRouteUrl(Path pagesDir, Path p) {
        String rel = pagesDir.relativize(p).toString().replace('\\', '/');
        String url = "/" + SourceFile.withoutExtension(rel);
        if (url.endsWith("/index")) url = url.substring(0, url.length() - 6);
        if (url.isEmpty()) url = "/";
        url = url.replaceAll("\\[\\.\\.\\.([A-Za-z_]\\w*)\\]", "*$1");
        return url.replaceAll("\\[([A-Za-z_]\\w*)\\]", ":$1");
    }

    private List<String> layoutsForFile(Path file, Map<Path, CompiledFile> compiled) {
        return layoutsForFile(file, lf -> {
            CompiledFile cf = compiled.get(lf);
            return cf == null ? null : cf.analysis().components();
        });
    }

    /** The layouts around a page file, outermost first: the last component of each layout file from ui/pages down. */
    List<String> layoutsForFile(Path file, java.util.function.Function<Path, List<CompDef>> componentsOf) {
        Path pagesDir = config.pagesDir();
        Path dir = file.getParent().normalize();
        List<String> out = new ArrayList<>();
        if (pagesDir == null || !dir.startsWith(pagesDir)) return out;

        Path rel = pagesDir.relativize(dir);
        Path cur = pagesDir;
        List<Path> checkDirs = new ArrayList<>();
        checkDirs.add(pagesDir);
        if (!rel.toString().isEmpty()) {
            for (Path seg : rel) {
                cur = cur.resolve(seg);
                checkDirs.add(cur);
            }
        }
        for (Path d : checkDirs) {
            for (String ext : SourceFile.EXTENSIONS) {
                List<CompDef> cs = componentsOf.apply(d.resolve("layout." + ext).normalize());
                if (cs != null && !cs.isEmpty()) out.add(cs.get(cs.size() - 1).name);
            }
        }
        return out;
    }

    public Match<PageRoute> matchPage(String path) {
        String p = (path.length() > 1 && path.endsWith("/")) ? path.substring(0, path.length() - 1) : path;
        for (PageRoute r : pageRoutes) {
            Matcher m = r.regex().matcher(p);
            if (m.matches()) {
                Map<String, String> params = new LinkedHashMap<>();
                for (int i = 0; i < r.paramNames().size(); i++) params.put(r.paramNames().get(i), m.group(i + 1));
                return new Match<>(r, params);
            }
        }
        return null;
    }

    /** The methods that endpoints at this address take, whatever this request's is. */
    public Set<String> methodsAt(String path) {
        Set<String> out = new TreeSet<>();
        for (EndpointRoute ep : endpoints) if (ep.regex().matcher(path).matches()) out.addAll(ep.methods());
        return out;
    }

    public Match<EndpointRoute> matchEndpoint(String method, String path) {
        String mUp = method.toUpperCase(Locale.ROOT);
        String p = (path.length() > 1 && path.endsWith("/")) ? path.substring(0, path.length() - 1) : path;
        for (EndpointRoute ep : endpoints) {
            if (!ep.methods().contains(mUp) && !ep.methods().contains("ANY")) continue;
            Matcher m = ep.regex().matcher(p);
            if (m.matches()) {
                Map<String, String> params = new LinkedHashMap<>();
                for (int i = 0; i < ep.paramNames().size(); i++) params.put(ep.paramNames().get(i), m.group(i + 1));
                return new Match<>(ep, params);
            }
        }
        return null;
    }

    public PageRoute notFoundRoute() { return notFoundRoute; }

    public RenderResult renderPage(PageRoute route, Map<String, String> params, String path,
                                   Map<String, String> query, Object user) {
        LynProject prev = ACTIVE.get();
        ACTIVE.set(this);
        try {
            ComponentContext ctx = new ComponentContext(new ContextStore(), liveHub, user);
            Page.reset(config.title, path, query, params);
            ZIndex.reset();

            String html = ComponentContext.withContext(ctx, () -> {
                Map<String, Object> props = new LinkedHashMap<String, Object>(params);
                List<String> layouts = route.layouts();
                // A layout that will show its @Permission fallback: don't render what is inside it at all, or the
                // page would still carry the state of the components that were left out
                int refused = 0;
                while (refused < layouts.size() && mayRender(layouts.get(refused))) refused++;
                boolean all = refused == layouts.size();
                String body = all ? renderActiveComponent(route.comp(), props).html() : "";
                Page.keepTitle();
                for (int i = all ? layouts.size() - 1 : refused; i >= 0; i--) {
                    String lname = layouts.get(i);
                    LynNode slot = new LynNode("<lyn-slot data-pe-slot=\"" + lname + "\">" + body + "</lyn-slot>");
                    body = renderActiveComponent(lname, Java8.<String, Object>mapOf("children", slot)).html();
                    Page.keepTitle();
                }
                return body;
            });

            Page.State snap = Page.snapshot();
            String finalHtml = injectDocument(html, ctx, snap, route.layouts());
            return new RenderResult(finalHtml, snap.status, snap.headers, snap.redirectUrl, snap.redirectStatus, ctx, snap.redirectExternal);
        } finally {
            if (prev == null) ACTIVE.remove(); else ACTIVE.set(prev);
        }
    }

    /** False when the current user lacks what the component's @Auth or @Permission asks for. */
    private boolean mayRender(String comp) {
        CompEntry entry = components.get(comp);
        if (entry == null) return true;
        if (entry.auth() != null && serverReg.authStatus(entry.auth(), dev.lyn.auth.LynAuth.user()) != 0) return false;
        if (entry.permissions() != null) {
            for (PermissionAnn p : entry.permissions()) if (p.enforce() && !Permissions.allowed(p.key())) return false;
        }
        return true;
    }

    public FragmentResult renderFragment(String compName, Map<String, Object> props, ComponentContext ctx) {
        LynProject prev = ACTIVE.get();
        ACTIVE.set(this);
        ComponentContext useCtx = ctx != null ? ctx : new ComponentContext(new ContextStore(), liveHub, null);
        try {
            String html = ComponentContext.withContext(useCtx, () -> renderActiveComponent(compName, props).html());
            return new FragmentResult(html, useCtx);
        } finally {
            if (prev == null) ACTIVE.remove(); else ACTIVE.set(prev);
        }
    }

    public String runtimeScriptsForCtx(ComponentContext ctx, Boolean spaOverride, Boolean devOverride) {
        List<String> compJs = new ArrayList<>();
        // Source maps only for a visitor at this computer, while developing: they hold the components' text
        dev.lyn.http.LynRequest req = Page.snapshot().request;
        boolean own = config.hmrEnabled() && req != null && dev.lyn.http.LocalVisitor.isLocal(req);
        for (String cname : ctx.usedComponents()) {
            CompEntry c = components.get(cname);
            if (c == null || c.js() == null || c.js().isEmpty()) continue;
            CompiledFile cf = own ? compiledFiles.get(Paths.get(c.file())) : null;
            String debug = cf == null ? null : cf.debugJs(cname);
            compJs.add(debug != null ? debug : c.js());
        }
        boolean dev = devOverride != null ? devOverride : config.hmrEnabled();
        boolean spa = spaOverride != null ? spaOverride : "spa".equals(config.navigation);
        return BrowserRuntime.runtimeTags(
            ctx.usedModules(), ctx.usedJv(), compJs,
            "/_lyn/assets", dev, spa, ctx.hasIslands(), ctx.renderStateScripts()
        );
    }

    private static volatile long permissionsWarnedAt;

    /**
     * What the page's own scripts show the visitor; null when the app has no permissions. While the database can't be read
     * that is nothing: the page is still served. The server's checks don't use this list.
     */
    private static List<String> permissionsForBrowser(Object user) {
        try {
            boolean active = Permissions.isActive();
            if (!active && user == null) return null;
            List<String> perms = Permissions.effectivePermissions(user);
            return active || !perms.isEmpty() ? perms : null;
        } catch (RuntimeException e) {
            long now = System.currentTimeMillis();
            if (now - permissionsWarnedAt > 60_000) {
                permissionsWarnedAt = now;
                System.err.println("[lyn] pages are served without permissions, which can't be read: " + LogText.line(String.valueOf(e.getMessage())));
            }
            return Collections.emptyList();
        }
    }

    private String injectDocument(String html, ComponentContext ctx, Page.State snap, List<String> layouts) {
        boolean isFullDoc = Pattern.compile("<html\\b", Pattern.CASE_INSENSITIVE).matcher(html).find();
        boolean spa = "spa".equals(config.navigation);
        boolean hmr = config.hmrEnabled();

        List<String> metas = new ArrayList<>();
        metas.add("<meta name=\"lyn-version\" content=\"" + escHtml(versionHash) + "\">");
        if (spa) metas.add("<meta name=\"lyn-navigation\" content=\"spa\">");
        if (hmr) metas.add("<meta name=\"lyn-hmr\" content=\"/_lyn/hmr\">");
        metas.add("<meta name=\"lyn-rpc\" content=\"" + escHtml(config.rpcPath) + "\">");
        if (!layouts.isEmpty()) metas.add("<meta name=\"lyn-layouts\" content=\"" + escHtml(String.join(",", layouts)) + "\">");
        // Only for browser code that asks (is_allowed(), permission=""): making the list takes the database
        List<String> perms = ctx.usedJv().contains("is_allowed") ? permissionsForBrowser(ctx.user()) : null;
        if (perms != null) metas.add("<meta name=\"lyn-permissions\" content=\"" + escHtml(LynJson.stringify(perms)) + "\">");
        metas.addAll(snap.head);
        String metaHtml = String.join("\n    ", metas);
        String scripts = runtimeScriptsForCtx(ctx, null, null);

        if (!isFullDoc) {
            String t = escHtml(snap.title != null ? snap.title : config.title);
            return "<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n"
                + "    <meta charset=\"utf-8\">\n"
                + "    <meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n"
                + "    <title>" + t + "</title>\n    " + metaHtml + "\n</head>\n<body>\n"
                + html + "\n" + scripts + "</body>\n</html>\n";
        }

        if (snap.title != null) {
            String t = escHtml(snap.title);
            if (Pattern.compile("<title>.*?</title>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(html).find()) {
                html = html.replaceFirst("(?is)<title>.*?</title>", Matcher.quoteReplacement("<title>" + t + "</title>"));
            } else {
                metaHtml = "<title>" + t + "</title>\n    " + metaHtml;
            }
        }
        html = html.replaceFirst("(?i)</head>", Matcher.quoteReplacement(metaHtml + "\n</head>"));
        if (!scripts.isEmpty()) {
            if (Pattern.compile("</body>", Pattern.CASE_INSENSITIVE).matcher(html).find()) {
                html = html.replaceFirst("(?i)</body>", Matcher.quoteReplacement(scripts + "</body>"));
            } else {
                html += "\n" + scripts;
            }
        }
        return html;
    }

    public int writeCache() {
        try {
            Files.createDirectories(config.cacheDir);
            int n = 0;
            for (CompiledFile cf : compiledFiles.values()) {
                Java8.writeString(config.cacheDir.resolve(cf.fqcn() + ".kt"), cf.hostCode());
                n++;
            }
            return n;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public void clearCache() {
        if (!Files.exists(config.cacheDir)) return;
        try (Stream<Path> s = Files.walk(config.cacheDir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    /**
     * The component graph Lyn Studio draws: every component with its props, the components it renders (and the props
     * it passes them), the pages and layouts, and the contexts each component reads or writes. Built from the
     * compiler's own analysis of each file, so it works while the project doesn't build; see {@link ComponentGraph}.
     */
    public Map<String, Object> graph() {
        return ComponentGraph.build(this);
    }

    public CheckResult checkAll() { return problemsOf(this::rebuild); }

    /**
     * What {@link #checkAll} finds, for Studio: a running build that is up to date stays, because new classes would
     * start what the app keeps in memory anew.
     */
    public CheckResult check() {
        if (config.hmrEnabled()) return problemsOf(this::reloadIfChanged);
        LynProject other = new LynProject(config);
        try {
            return other.checkAll();
        } finally {
            other.close();
        }
    }

    private CheckResult problemsOf(Runnable build) {
        List<Path> paths = discoverFiles();
        List<Map<String, Object>> diags = new ArrayList<>();
        String wrong = config.wrongTypesNotice();
        if (wrong != null) diags.add(Java8.linkedMap("file", config.root.resolve("lyn.json").toString(), "line", 1, "col", 1, "severity", "error", "message", wrong));
        diags.addAll(problems(build));
        return new CheckResult(paths.size(), diags, diags.isEmpty());
    }

    /** What the compilers say about this build. */
    private List<Map<String, Object>> problems(Runnable build) {
        List<Map<String, Object>> diags = new ArrayList<>();
        try {
            build.run();
        } catch (CompileError ce) {
            List<CompileError> all = ce instanceof LynErrors.CompileErrors ? ((LynErrors.CompileErrors) ce).errors : Collections.singletonList(ce);
            for (CompileError e : all) {
                diags.add(Java8.linkedMap("file", e.file, "line", e.line, "col", e.col, "severity", "error", "message", e.rawMessage));
            }
        } catch (Exception ex) {
            diags.add(Java8.linkedMap("file", config.uiDir.toString(), "line", 1, "col", 1, "severity", "error", "message", String.valueOf(ex.getMessage())));
        }
        return diags;
    }

    private static CompiledPattern compilePattern(String pat) {
        String p = (pat == null || pat.isEmpty()) ? "/" : pat;
        if (p.length() > 1 && p.endsWith("/")) p = p.substring(0, p.length() - 1);
        if (p.equals("/")) return new CompiledPattern(Pattern.compile("\\A/\\z"), Collections.<String>emptyList());

        String[] segs = p.substring(1).split("/", -1);
        List<String> rx = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (String seg : segs) {
            if (seg.startsWith("*")) {
                names.add(seg.substring(1));
                rx.add("(.+)");
            } else if (seg.startsWith(":")) {
                names.add(seg.substring(1));
                rx.add("([^/]+)");
            } else if (seg.startsWith("{") && seg.endsWith("}") && seg.length() > 2) {
                names.add(seg.substring(1, seg.length() - 1));
                rx.add("([^/]+)");
            } else {
                rx.add(Pattern.quote(seg));
            }
        }
        return new CompiledPattern(Pattern.compile("\\A/" + String.join("/", rx) + "\\z"), names);
    }

    private static int routeWeight(String pat) {
        if ("/".equals(pat)) return 0;
        if (pat.contains("*")) return 300;
        if (pat.contains(":")) return 200;
        return 100 - (int) pat.chars().filter(c -> c == '/').count();
    }

    public static String escHtml(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }
}
