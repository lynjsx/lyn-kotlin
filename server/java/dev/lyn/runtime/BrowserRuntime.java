package dev.lyn.runtime;

import dev.lyn.json.LynJson;
import dev.lyn.util.Java8;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Loads prebuilt runtime/dist/*.js (from filesystem or JAR classpath) and emits tree-shaken tags (Java 8+). */
public final class BrowserRuntime {
    private static final List<String> MODULE_ORDER = Java8.listOf(
        "blocks", "kotlin", "components", "context", "server", "live", "call", "nav", "hmr"
    );

    private static volatile Path distDir;
    private static volatile Map<String, Object> manifest;
    private static final Map<String, String> ASSET_CACHE = new ConcurrentHashMap<>();

    private BrowserRuntime() {}

    public static void setDistDir(Path dir) {
        distDir = dir;
        manifest = null;
        ASSET_CACHE.clear();
    }

    private static String loadDistFile(String fileName) {
        Path dir = resolveDistDir();
        if (dir != null) {
            Path p = dir.resolve(fileName);
            if (Files.isRegularFile(p)) {
                try { return Java8.readString(p); }
                catch (IOException ignored) {}
            }
        }
        try (InputStream in = BrowserRuntime.class.getResourceAsStream("/dev/lyn/runtime/dist/" + fileName)) {
            if (in != null) return new String(Java8.readAllBytes(in), StandardCharsets.UTF_8);
        } catch (IOException ignored) {}
        return null;
    }

    public static Path resolveDistDir() {
        if (distDir != null && Files.isDirectory(distDir)) return distDir;
        List<Path> cands = new ArrayList<>();
        cands.add(Paths.get("runtime/dist").toAbsolutePath().normalize());
        String home = System.getenv("LYN_KOTLIN_HOME");
        if (home != null && !Java8.isBlank(home)) cands.add(Paths.get(home, "runtime/dist"));
        try {
            Path loc = Paths.get(BrowserRuntime.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Path cur = Files.isDirectory(loc) ? loc : loc.getParent();
            for (int i = 0; i < 5 && cur != null; i++) {
                cands.add(cur.resolve("runtime/dist"));
                cur = cur.getParent();
            }
        } catch (Exception ignored) {}
        for (Path c : cands) {
            if (Files.isRegularFile(c.resolve("lyn.js"))) {
                distDir = c;
                return c;
            }
        }
        return null;
    }

    public static String version() {
        Map<String, Object> m = manifest();
        Object v = m.get("version");
        return v != null ? String.valueOf(v) : "dev";
    }

    public static Map<String, Object> manifest() {
        if (manifest == null) {
            String raw = loadDistFile("manifest.json");
            manifest = raw != null ? LynJson.parseObject(raw) : Java8.<String, Object>mapOf("version", "dev");
        }
        return manifest;
    }

    public static String assetJs(String name) {
        String clean = name.replaceAll("[^a-zA-Z0-9_-]", "");
        String js = ASSET_CACHE.get(clean);
        if (js != null) return js;
        js = loadDistFile(clean + ".js");
        // Only files that exist are kept: the name comes from the URL, and there is no end to names that don't
        if (js == null) return "";
        ASSET_CACHE.put(clean, js);
        return js;
    }

    public static String runtimeTags(List<String> modules, List<String> usedJv, String compJs,
                                     String assetBase, boolean dev, boolean spa, boolean hasIslands, String stateHtml) {
        return runtimeTags(modules, usedJv, compJs == null || compJs.isEmpty()
            ? Collections.<String>emptyList() : Collections.singletonList(compJs), assetBase, dev, spa, hasIslands, stateHtml);
    }

    /**
     * Like the String form, with each component's code in a script of its own: code one component got wrong
     * (a SyntaxError, say) then stops that component only, and the other islands on the page still work.
     */
    public static String runtimeTags(List<String> modules, List<String> usedJv, List<String> compScripts,
                                     String assetBase, boolean dev, boolean spa, boolean hasIslands, String stateHtml) {
        boolean anyComp = false;
        for (String c : compScripts) if (c != null && !c.isEmpty()) anyComp = true;
        if (!hasIslands && !spa && !dev && !anyComp) {
            return "";
        }
        String base = assetBase != null ? assetBase : "/_lyn/assets";
        String v = version();
        StringBuilder sb = new StringBuilder();
        sb.append("<script src=\"").append(base).append("/lyn.js?v=").append(v).append("\" data-lyn-runtime></script>\n");

        Set<String> mods = new HashSet<>(modules != null ? modules : Collections.<String>emptyList());
        if (dev) {
            // Load all runtime modules in dev mode so adding live()/call()/context()/state() during HMR works without a full reload
            mods.addAll(MODULE_ORDER);
        } else if (spa) {
            mods.add("nav");
        }

        for (String m : MODULE_ORDER) {
            if (mods.contains(m)) {
                sb.append("<script src=\"").append(base).append('/').append(m).append(".js?v=").append(v).append("\" data-lyn-runtime></script>\n");
            }
        }

        for (String c : compScripts) {
            if (c == null || c.isEmpty()) continue;
            sb.append("<script data-lyn-components>\n").append(escapeInlineScript(c)).append("\n</script>\n");
        }
        if (stateHtml != null && !stateHtml.isEmpty()) sb.append(stateHtml);
        return sb.toString();
    }

    private static final java.util.regex.Pattern SCRIPT_CLOSE = java.util.regex.Pattern.compile("</(script)", java.util.regex.Pattern.CASE_INSENSITIVE);

    /** Makes JS safe inside an inline <script>: no closing tag in any letter case and no "<!--" (script-data escape states). */
    public static String escapeInlineScript(String js) {
        if (js == null) return "";
        return SCRIPT_CLOSE.matcher(js).replaceAll("<\\\\/$1").replace("<!--", "<\\!--");
    }
}
