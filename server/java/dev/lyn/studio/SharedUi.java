package dev.lyn.studio;

import dev.lyn.LynProject;
import dev.lyn.json.LynJson;
import dev.lyn.util.Java8;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lyn Studio's and the Admin Console's pages: the same files in every Lyn port (lyn-php's {@code src/Dev/ui/}), kept
 * unchanged in {@code dev/lyn/studio/ui/}. Never edit a copy here: lyn-php's file is changed and copied again. Only
 * their placeholders are filled, in one pass, so a value that contains another placeholder's name is left alone. What
 * differs between ports comes from the API: see {@link PortInfo}.
 */
public final class SharedUi {
    private static final String DIR = "/dev/lyn/studio/ui/";
    private static final Pattern PLACEHOLDER = Pattern.compile("__[A-Z]+(?:_[A-Z]+)*__");
    private static final Map<String, String> FILES = new ConcurrentHashMap<>();

    private SharedUi() {}

    /** A shared file as it is: studio.html, studio-graph.js, admin.html, admin-login.html or admin-forbidden.html. */
    public static String file(String name) {
        return FILES.computeIfAbsent(name, n -> resource(DIR + n));
    }

    static String resource(String path) {
        try (InputStream in = SharedUi.class.getResourceAsStream(path)) {
            if (in == null) throw new IllegalStateException("lyn-kotlin is missing its resource " + path);
            return new String(Java8.readAllBytes(in), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Replaces the placeholders that {@code values} names, each where it stands; anything else stays as it is. */
    public static String fill(String template, Map<String, String> values) {
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder out = new StringBuilder(template.length() + 1024);
        int from = 0;
        while (m.find()) {
            String value = values.get(m.group());
            if (value == null) continue;
            out.append(template, from, m.start()).append(value);
            from = m.end();
        }
        return out.append(template, from, template.length()).toString();
    }

    /** JSON that can stand in a &lt;script&gt;: {@code < > & ' "} inside strings are written as \u003C and so on. */
    public static String scriptJson(Object value) {
        String json = LynJson.stringify(value);
        StringBuilder out = new StringBuilder(json.length() + 16);
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) {
                char next = json.charAt(++i);
                if (next == '"') out.append("\\u0022");
                else out.append(c).append(next);
            } else if (c == '<') out.append("\\u003C");
            else if (c == '>') out.append("\\u003E");
            else if (c == '&') out.append("\\u0026");
            else if (c == '\'') out.append("\\u0027");
            else if (c == '\u2028') out.append("\\u2028");
            else if (c == '\u2029') out.append("\\u2029");
            else out.append(c);
        }
        return out.toString();
    }

    public static String studioPage() {
        return fill(file("studio.html"), Java8.stringMap("__STUDIO_GRAPH_JS__", file("studio-graph.js")));
    }

    public static String adminPage(String title, String prefix) {
        return fill(file("admin.html"), Java8.stringMap(
            "__BASE_JSON__", scriptJson(prefix),
            "__ADMIN_TITLE__", LynProject.escHtml(title),
            "__ADMIN_PREFIX__", LynProject.escHtml(prefix)));
    }

    /**
     * @param devAccounts     the quick sign-in list ({@code id, name, email, role}); empty anywhere but on a developer's localhost
     * @param openAtLocalhost for the developer at another name (myapp.test): says where the quick sign-in works
     */
    public static String adminLoginPage(String title, String prefix, String studioUrl, List<Map<String, Object>> devAccounts, boolean openAtLocalhost) {
        Map<String, Object> login = Java8.linkedMap("studioUrl", studioUrl, "devAccounts", devAccounts);
        if (openAtLocalhost) login.put("openAtLocalhost", true);
        return fill(file("admin-login.html"), Java8.stringMap(
            "__BASE_JSON__", scriptJson(prefix),
            "__ADMIN_TITLE__", LynProject.escHtml(title),
            "__ADMIN_PREFIX__", LynProject.escHtml(prefix),
            "__LOGIN_JSON__", scriptJson(login)));
    }

    public static String adminForbiddenPage(String title, String prefix, String reason) {
        return fill(file("admin-forbidden.html"), Java8.stringMap(
            "__BASE_JSON__", scriptJson(prefix),
            "__ADMIN_TITLE__", LynProject.escHtml(title),
            "__REASON__", LynProject.escHtml(reason)));
    }
}
