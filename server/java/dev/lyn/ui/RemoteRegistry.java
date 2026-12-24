package dev.lyn.ui;

import dev.lyn.compiler.SourceFile;
import dev.lyn.LynConfig;
import dev.lyn.LynProject;
import dev.lyn.json.LynJson;
import dev.lyn.util.Java8;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The components of a GitHub repository (by default {@value #DEFAULT_REPO}) for Lyn Studio's Online Explorer and
 * {@code lynk ui:add owner/repo:path}. A library keeps each component in a folder of its own:
 *
 * <pre>
 * components/&lt;Category&gt;/&lt;Name&gt;/component/&lt;Name&gt;.lynk   demo/Demo.lynk   docs/README.md   faq/FAQ.md
 * </pre>
 *
 * and lists them in {@code registry.json} at its root; without one the folders are read from GitHub's file tree.
 *
 * <p>A branch moves, so what was looked at may not be what gets installed. Every call turns the branch into a commit
 * first and reads all files at that commit; {@link #installPinned} records it with the files' sha256 in
 * {@value #LOCK_FILE} at the project's root, and a file that no longer matches its commit's record is refused.
 * Owner, repository, branch and paths are checked, only GitHub is asked, redirects aren't followed, and a component
 * must compile before it is written.
 */
public final class RemoteRegistry {
    public static final String DEFAULT_REPO = "lynjsx/kotlin-components";
    public static final String DEFAULT_BRANCH = "main";
    public static final String LOCK_FILE = "lyn-ui.lock.json";
    private static final String BUNDLE = ".lyn-ui.json";
    /** The most bytes read of one file or listing: a component is a few KB. */
    private static final long MAX_BYTES = 5L * 1024 * 1024;
    private static final long CACHE_MS = 5 * 60_000L, COMMIT_MS = 60_000L;
    private static final Pattern REPO = Pattern.compile("(?!\\.\\.?/)[A-Za-z0-9_.-]+/(?!\\.\\.?$)[A-Za-z0-9_.-]+");
    private static final Pattern BRANCH = Pattern.compile("[A-Za-z0-9_./-]+");
    private static final Pattern COMMIT = Pattern.compile("[0-9a-fA-F]{40}|[0-9a-fA-F]{64}");
    private static final Pattern IMAGE = Pattern.compile(".*\\.(?:svg|png|jpe?g|webp)", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern WEBSITE = Pattern.compile("https?://[A-Za-z0-9.-]+(?::\\d+)?(?:[/?#][^\\s<>\"']*)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern IN_CATEGORY = Pattern.compile("components/([A-Za-z0-9_-]+)/([A-Za-z0-9_-]+)/(component|demo|docs|faq|preview)/(.+)");
    private static final Pattern IN_FOLDER = Pattern.compile("(?:components/)?([A-Za-z0-9_-]+)/(component|demo|docs|faq|preview)/(.+)");

    /** An HTTP answer: what {@link #setFetcher} returns in tests. */
    public static final class Answer {
        public final int status;
        public final byte[] body;
        public Answer(int status, byte[] body) { this.status = status; this.body = body == null ? new byte[0] : body; }
        public Answer(int status, String body) { this(status, body.getBytes(StandardCharsets.UTF_8)); }
        String text() { return new String(body, StandardCharsets.UTF_8); }
    }

    /** A file read at a commit. */
    public static final class Preview {
        public final String repo, branch, commit, url, file, kind, source, sha256;
        /** The bundle's fields, for a .lyn-ui.json file. */
        public final Map<String, Object> bundle;
        private final String raw;
        Preview(String repo, String branch, String commit, String url, String file, String kind, String source, Map<String, Object> bundle, String sha256, String raw) {
            this.repo = repo; this.branch = branch; this.commit = commit; this.url = url; this.file = file;
            this.kind = kind; this.source = source; this.bundle = bundle; this.sha256 = sha256; this.raw = raw;
        }
        public Map<String, Object> toMap() {
            return Java8.linkedMap("file", file, "kind", kind, "source", source, "bundle", bundle,
                "repo", repo, "branch", branch, "commit", commit, "url", url, "sha256", sha256);
        }
    }

    /** An installed component: its file, the commit it came from and the sha256 of the installed file. */
    public static final class Installed {
        public final Path path, lockFile;
        public final String repo, branch, commit, file, sha256;
        Installed(Path path, Path lockFile, Preview p, String branch, String sha256) {
            this.path = path; this.lockFile = lockFile; this.repo = p.repo; this.branch = branch;
            this.commit = p.commit; this.file = p.file; this.sha256 = sha256;
        }
    }

    private static final class Resolved {
        final String commit;
        final long at;
        Resolved(String commit, long at) { this.commit = commit; this.at = at; }
    }

    private static final Map<String, Resolved> COMMITS = new ConcurrentHashMap<>();
    private static volatile Function<String, Answer> fetcher;

    private RemoteRegistry() {}

    /** Replaces the HTTP GET, for tests; null puts GitHub back. */
    public static void setFetcher(Function<String, Answer> get) {
        fetcher = get;
        COMMITS.clear();
    }

    /**
     * The components of a repository: repo, branch, commit, source, empty, cached, categories, tags and items. Kept in
     * {@code cacheDir} for five minutes (null: not kept) unless {@code refresh}.
     */
    public static Map<String, Object> list(String repo, String branch, Path cacheDir, boolean refresh) {
        repo = checkRepo(repo);
        branch = checkBranch(branch);
        Path cache = cacheDir == null ? null : cacheDir.resolve("remote-ui-" + sha256((repo + "@" + branch).getBytes(StandardCharsets.UTF_8)) + ".json");
        if (!refresh && cache != null) {
            try {
                long age = System.currentTimeMillis() - Files.getLastModifiedTime(cache).toMillis();
                if (age >= 0 && age < CACHE_MS) {
                    Map<String, Object> known = LynJson.parseObject(Java8.readString(cache));
                    if (known.get("items") instanceof List<?>) {
                        known.put("cached", true);
                        return known;
                    }
                }
            } catch (IOException | RuntimeException none) { /* read it again */ }
        }
        Map<String, Object> result = read(repo, branch);
        if (cache != null) {
            try {
                Files.createDirectories(cacheDir);
                Java8.writePrivate(cache, LynJson.stringify(result));
            } catch (IOException e) { /* the next call asks GitHub again */ }
        }
        return result;
    }

    private static Map<String, Object> read(String repo, String branch) {
        String commit = resolveCommit(repo, branch);
        if (commit == null) return result(repo, branch, "github", new ArrayList<>(), null); // no such branch, or nothing committed yet
        Answer registry = fetch(rawUrl(repo, commit, "registry.json"));
        if (registry.status == 200) {
            List<?> entries = null;
            try {
                Object data = LynJson.parse(registry.text());
                if (data instanceof Map<?, ?> && ((Map<?, ?>) data).get("components") instanceof List<?>) entries = (List<?>) ((Map<?, ?>) data).get("components");
                else if (data instanceof List<?>) entries = (List<?>) data;
            } catch (RuntimeException notJson) { /* the file tree then */ }
            if (entries != null) return result(repo, branch, "registry.json", fromRegistry(repo, commit, entries), commit);
        }
        Answer tree = fetch("https://api.github.com/repos/" + repo + "/git/trees/" + commit + "?recursive=1");
        if (tree.status == 404 || tree.status == 409) return result(repo, branch, "github", new ArrayList<>(), commit);
        if (tree.status != 200) throw new IllegalStateException("Could not read GitHub repository " + repo + " (HTTP " + tree.status + limited(tree) + ")");
        Map<String, Object> files;
        try { files = LynJson.parseObject(tree.text()); }
        catch (RuntimeException notJson) { throw new IllegalStateException("Could not read GitHub repository " + repo + " (its answer is not JSON)"); }
        return result(repo, branch, "github-tree", fromTree(repo, commit, files), commit);
    }

    private static List<Map<String, Object>> fromRegistry(String repo, String commit, List<?> entries) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (Object o : entries) {
            if (!(o instanceof Map<?, ?>)) continue;
            Map<?, ?> e = (Map<?, ?>) o;
            String file = path(e.get("file"));
            if (file == null || !isComponent(file)) continue;
            Map<?, ?> by = e.get("contributor") instanceof Map<?, ?> ? (Map<?, ?>) e.get("contributor") : Collections.emptyMap();
            String website = first("", by.get("website"), e.get("website")).trim();
            List<String> tags = new ArrayList<>();
            if (e.get("tags") instanceof List<?>) for (Object t : (List<?>) e.get("tags")) if (!first("", t).isEmpty()) tags.add(first("", t));
            items.add(item(repo, commit, first(baseName(file), e.get("name")), first("1.0.0", e.get("version")), first("", e.get("description")),
                first("General", e.get("category")), first(owner(repo), by.get("name"), e.get("author")),
                WEBSITE.matcher(website).matches() ? website : null, first("", by.get("date"), e.get("contributedAt"), e.get("date")), tags,
                file, asset(e.get("demo")), asset(e.get("docs")), asset(e.get("faq")), image(e.get("image"))));
        }
        return items;
    }

    private static List<Map<String, Object>> fromTree(String repo, String commit, Map<String, Object> tree) {
        Map<String, Map<String, String>> found = new LinkedHashMap<>();
        List<String> alone = new ArrayList<>();
        Object nodes = tree.get("tree");
        for (Object o : nodes instanceof List<?> ? (List<?>) nodes : Collections.emptyList()) {
            if (!(o instanceof Map<?, ?>) || !"blob".equals(((Map<?, ?>) o).get("type"))) continue;
            String path = String.valueOf(((Map<?, ?>) o).get("path"));
            Matcher in = IN_CATEGORY.matcher(path), flat = IN_FOLDER.matcher(path);
            String category, name, part;
            if (in.matches()) { category = words(in.group(1)); name = in.group(2); part = in.group(3); }
            else if (flat.matches()) { category = "Components"; name = flat.group(1); part = flat.group(2); }
            else {
                if (isComponent(path)) alone.add(path);
                continue;
            }
            Map<String, String> c = found.computeIfAbsent(category + "/" + name, k -> new LinkedHashMap<>(Java8.stringMap("name", name, "category", category)));
            boolean fits = part.equals("component") ? isComponent(path) : part.equals("preview") ? image(path) != null : asset(path) != null;
            if (fits) c.putIfAbsent(part, path);
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, String> c : found.values()) {
            String file = c.get("component");
            if (file == null) continue;
            Set<String> tags = new LinkedHashSet<>(Arrays.asList(c.get("category").toLowerCase(Locale.ROOT), file.endsWith(BUNDLE) ? "bundle" : "lyn"));
            for (String part : new String[] { "demo", "docs", "faq" }) if (c.get(part) != null) tags.add(part);
            items.add(item(repo, commit, c.get("name"), "1.0.0", "Component package from " + repo, c.get("category"), owner(repo),
                "https://github.com/" + owner(repo), "", new ArrayList<>(tags), file, c.get("demo"), c.get("docs"), c.get("faq"), c.get("preview")));
        }
        for (String file : alone) {
            String[] dirs = file.split("/");
            String category = dirs.length < 2 ? "General" : words(dirs[dirs.length - 2]);
            items.add(item(repo, commit, baseName(file), "1.0.0", "Component from " + repo + " (" + file + ")", category, owner(repo), null, "",
                Java8.listOf(category.toLowerCase(Locale.ROOT), file.endsWith(BUNDLE) ? "bundle" : "lyn"), file, null, null, null, null));
        }
        return items;
    }

    private static Map<String, Object> item(String repo, String commit, String name, String version, String description, String category,
                                            String author, String website, String contributedAt, List<String> tags,
                                            String file, String demo, String docs, String faq, String image) {
        return Java8.linkedMap("name", name, "version", version, "description", description, "category", category, "author", author,
            "website", website, "contributedAt", contributedAt, "tags", tags, "file", file, "demo", demo, "docs", docs, "faq", faq,
            "image", image, "imageUrl", image == null ? null : rawUrl(repo, commit, image), "kind", file.endsWith(BUNDLE) ? "bundle" : "lyn");
    }

    private static Map<String, Object> result(String repo, String branch, String source, List<Map<String, Object>> items, String commit) {
        Set<String> categories = new TreeSet<>(), tags = new TreeSet<>();
        for (Map<String, Object> i : items) {
            if (!String.valueOf(i.get("category")).isEmpty()) categories.add(String.valueOf(i.get("category")));
            for (Object t : (List<?>) i.get("tags")) if (!Java8.isBlank(String.valueOf(t))) tags.add(String.valueOf(t).trim().toLowerCase(Locale.ROOT));
        }
        return Java8.linkedMap("repo", repo, "branch", branch, "commit", commit, "source", source, "empty", items.isEmpty(), "cached", false,
            "categories", new ArrayList<>(categories), "tags", new ArrayList<>(tags), "items", items);
    }

    /** Reads a component, demo or document. {@code branch} may be a commit. */
    public static Preview preview(String file, String repo, String branch) {
        repo = checkRepo(repo);
        branch = checkBranch(branch);
        String path = asset(file);
        if (path == null) throw new IllegalArgumentException("Invalid remote component file path: '" + file + "'");
        String commit = resolveCommit(repo, branch);
        if (commit == null) throw new IllegalArgumentException(repo + " has no branch or commit '" + branch + "'");
        String url = rawUrl(repo, commit, path);
        Answer a = fetch(url);
        if (a.status >= 500) {
            // GitHub's file server is down for a moment: its API has the same file
            Answer api = fetch("https://api.github.com/repos/" + repo + "/contents/" + encodePath(path) + "?ref=" + commit);
            try {
                Object content = api.status == 200 ? LynJson.parseObject(api.text()).get("content") : null;
                if (content instanceof String) a = new Answer(200, Base64.getMimeDecoder().decode((String) content));
            } catch (RuntimeException junk) { /* the first answer stands */ }
        }
        if (a.status != 200) throw new IllegalStateException("Could not fetch " + path + " from " + repo + " (HTTP " + a.status + limited(a) + ")");
        String text = a.text(), hash = sha256(a.body);
        if (path.endsWith(BUNDLE)) {
            Map<String, Object> bundle = null;
            try { bundle = LynJson.parseObject(text); } catch (RuntimeException notJson) { /* shown as it is */ }
            Object source = bundle == null ? null : bundle.get("source");
            return new Preview(repo, branch, commit, url, path, "bundle", source instanceof String ? (String) source : text, bundle, hash, text);
        }
        return new Preview(repo, branch, commit, url, path, path.endsWith(".md") ? "markdown" : "lyn", text, null, hash, text);
    }

    private static String limited(Answer a) { return a.status == 403 || a.status == 429 ? ": GitHub limits requests, try again later" : ""; }

    /** The commit a branch points at (a commit is returned as it is), or null when the repository has no such branch. */
    static String resolveCommit(String repo, String branch) {
        if (COMMIT.matcher(branch).matches()) return branch.toLowerCase(Locale.ROOT);
        String key = repo + "@" + branch;
        Resolved known = COMMITS.get(key);
        if (known != null && System.currentTimeMillis() - known.at < COMMIT_MS) return known.commit;
        Answer a = fetch("https://api.github.com/repos/" + repo + "/commits/" + branch);
        if (a.status == 404 || a.status == 409 || a.status == 422) return null;
        if (a.status >= 300 && a.status < 400) throw new IllegalStateException(repo + " has moved on GitHub: use its current owner/name");
        Object sha = null;
        if (a.status == 200) try { sha = LynJson.parseObject(a.text()).get("sha"); } catch (RuntimeException notJson) { /* below */ }
        if (!(sha instanceof String) || !COMMIT.matcher((String) sha).matches()) {
            // Not falling back to the branch name: nothing would say then which code was installed
            throw new IllegalStateException("Could not find the commit of " + repo + "@" + branch + " (HTTP " + a.status + limited(a) + ")");
        }
        String commit = ((String) sha).toLowerCase(Locale.ROOT);
        if (COMMITS.size() > 500) COMMITS.clear();
        COMMITS.put(key, new Resolved(commit, System.currentTimeMillis()));
        return commit;
    }

    /**
     * Fetches a component, checks that it compiles, writes it to {@code destDir} and records it in the project's lock
     * file. {@code commit} (null: where the branch points now) is the one the user looked at. A file whose commit is in
     * the lock file with another sha256 was changed on the way: nothing is written.
     */
    public static Installed installPinned(String file, Path destDir, String repo, String branch, String commit, boolean overwrite) {
        return installPinned(file, destDir, repo, branch, commit, overwrite, null);
    }

    /** The same after checking that {@code project} builds with it (null: only the component by itself). */
    public static Installed installPinned(String file, Path destDir, String repo, String branch, String commit, boolean overwrite, LynProject project) {
        String path = path(file);
        if (path == null || !isComponent(path)) throw new IllegalArgumentException("Only .lynk, .lkot or .lyn-ui.json component files can be installed: '" + file + "'");
        if (commit != null && !COMMIT.matcher(commit).matches()) throw new IllegalArgumentException("Not a commit: '" + commit + "'");
        branch = checkBranch(branch);
        Preview p = preview(path, repo, commit != null ? commit : branch);
        return write(p, path, destDir, branch, overwrite, project);
    }

    /** One at a time: each install reads the lock file and writes it back. */
    private static synchronized Installed write(Preview p, String path, Path destDir, String branch, boolean overwrite, LynProject project) {
        Path lockFile = projectRoot(destDir).resolve(LOCK_FILE);
        Map<String, Object> components = readLock(lockFile);
        for (Object o : components.values()) {
            if (!(o instanceof Map<?, ?>)) continue;
            Map<?, ?> e = (Map<?, ?>) o;
            if (p.repo.equals(e.get("repo")) && path.equals(e.get("file")) && p.commit.equals(e.get("commit")) && !p.sha256.equals(e.get("sourceSha256"))) {
                throw new IllegalStateException(path + " from " + p.repo + "@" + p.commit + " doesn't match the sha256 in " + lockFile + ": the download was changed on the way, nothing was installed");
            }
        }
        Path written;
        if (p.kind.equals("bundle")) written = UiKit.installText(p.raw, destDir, overwrite, project);
        else written = UiKit.installSource(baseName(path), p.source, destDir, overwrite, project);
        try {
            String hash = sha256(Files.readAllBytes(written)), key = lockKey(lockFile, written);
            for (String e : SourceFile.EXTENSIONS) components.remove(SourceFile.withoutExtension(key) + "." + e); // (the file may have been renamed since)
            components.put(key, Java8.linkedMap("repo", p.repo, "branch", branch, "commit", p.commit, "file", path, "url", p.url,
                "sourceSha256", p.sha256, "sha256", hash, "installedAt", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString()));
            Java8.writeString(lockFile, UiKit.pretty(Java8.linkedMap("lockfileVersion", 1, "components", new TreeMap<>(components)), "") + "\n");
            return new Installed(written, lockFile, p, branch, hash);
        } catch (IOException e) {
            throw new UncheckedIOException("Installed " + written + ", but could not write " + lockFile, e);
        }
    }

    private static Map<String, Object> readLock(Path lockFile) {
        if (!Files.exists(lockFile)) return new LinkedHashMap<>();
        Object components = null;
        try { components = LynJson.parseObject(Java8.readString(lockFile)).get("components"); } catch (IOException | RuntimeException unreadable) { /* below */ }
        // Never written over when it can't be read: it is the record of what was installed
        if (!(components instanceof Map<?, ?>)) throw new IllegalStateException(lockFile + " is not a Lyn UI lock file");
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : ((Map<?, ?>) components).entrySet()) out.put(String.valueOf(e.getKey()), e.getValue());
        return out;
    }

    private static String lockKey(Path lockFile, Path path) {
        Path base = lockFile.toAbsolutePath().normalize().getParent(), full = path.toAbsolutePath().normalize();
        return (full.startsWith(base) ? base.relativize(full) : full).toString().replace('\\', '/');
    }

    /** The nearest folder at or above {@code dir} with a lyn.json, else {@code dir}. */
    private static Path projectRoot(Path dir) {
        for (Path p = dir.toAbsolutePath().normalize(); p != null; p = p.getParent()) if (Files.isRegularFile(p.resolve("lyn.json"))) return p;
        return dir;
    }

    static String checkRepo(String repo) {
        String r = repo == null ? "" : repo.trim();
        if (!REPO.matcher(r).matches()) throw new IllegalArgumentException("Invalid GitHub repository '" + r + "' (expected owner/repo)");
        return r;
    }

    static String checkBranch(String branch) {
        String b = branch == null ? "" : branch.trim();
        if (b.contains("..") || !BRANCH.matcher(b).matches()) throw new IllegalArgumentException("Invalid branch name: '" + b + "'");
        return b;
    }

    /** A relative path without .. in it, or null. */
    private static String path(Object v) {
        if (!(v instanceof String)) return null;
        String f = ((String) v).trim().replaceFirst("^/+", "");
        return f.isEmpty() || f.contains("..") || f.contains("\\") ? null : f;
    }

    private static boolean isComponent(String file) { return path(file) != null && (SourceFile.isSource(file) || file.endsWith(BUNDLE)); }

    private static String asset(Object v) {
        String f = path(v);
        return f != null && (isComponent(f) || f.endsWith(".md")) ? f : null;
    }

    private static String image(Object v) {
        String f = path(v);
        return f != null && IMAGE.matcher(f).matches() ? f : null;
    }

    private static String owner(String repo) { return repo.substring(0, repo.indexOf('/')); }

    private static String baseName(String file) {
        String n = file.substring(file.lastIndexOf('/') + 1);
        return n.endsWith(BUNDLE) ? n.substring(0, n.length() - BUNDLE.length()) : SourceFile.withoutExtension(n);
    }

    private static String words(String s) {
        StringBuilder out = new StringBuilder();
        for (String w : s.split("[-_]+")) if (!w.isEmpty()) out.append(out.length() > 0 ? " " : "").append(Character.toUpperCase(w.charAt(0))).append(w.substring(1));
        return out.toString();
    }

    /** The first of a registry's values that says something: what isn't text or a number is as if it weren't there. */
    private static String first(String def, Object... values) {
        for (Object v : values) if ((v instanceof String || v instanceof Number) && !Java8.isBlank(String.valueOf(v))) return String.valueOf(v);
        return def;
    }

    /** A file's address: its name encoded, so that a ? or # in it can't end the path and name another file. */
    private static String rawUrl(String repo, String commit, String file) {
        return "https://raw.githubusercontent.com/" + repo + "/" + commit + "/" + encodePath(file);
    }

    private static String encodePath(String file) {
        StringBuilder out = new StringBuilder();
        try {
            for (String seg : file.split("/", -1)) out.append(out.length() > 0 ? "/" : "").append(URLEncoder.encode(seg, "UTF-8").replace("+", "%20"));
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
        return out.toString();
    }

    static String sha256(byte[] bytes) {
        try {
            StringBuilder out = new StringBuilder(64);
            for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) out.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
            return out.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Answer fetch(String url) {
        Function<String, Answer> test = fetcher;
        return test != null ? test.apply(url) : download(url);
    }

    /** One GET, tried three times when the server is down for a moment or can't be reached. */
    static Answer download(String url) {
        Answer last = new Answer(503, "");
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                Java8.HttpResult r = Java8.httpRequest("GET", url, Java8.stringMap("User-Agent", "lyn-studio/" + LynConfig.VERSION,
                    "Accept", "application/vnd.github+json"), null, 8000, MAX_BYTES);
                last = new Answer(r.status, r.body);
                if (r.status != 502 && r.status != 503 && r.status != 504) return last;
            } catch (Java8.TooLargeException e) {
                throw new IllegalStateException(url + " is larger than " + MAX_BYTES / 1024 / 1024 + " MB");
            } catch (IOException e) {
                if (attempt == 3) throw new IllegalStateException("Could not reach GitHub (" + url + "): " + e.getMessage(), e);
            }
            try {
                Thread.sleep(150L * attempt);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return last;
            }
        }
        return last;
    }
}
