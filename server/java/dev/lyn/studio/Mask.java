package dev.lyn.studio;

import dev.lyn.env.LynEnv;
import dev.lyn.util.Java8;

import java.net.URLEncoder;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Takes secrets out of what Lyn Studio and the Admin Console show or keep of an error: a driver's message can repeat the
 * address it was given, password included. It is the one place that does so.
 */
public final class Mask {
    /** Stands where a secret was. */
    public static final String TEXT = "••••••••";

    private static final int MESSAGE = 1000;
    /** More of a message than this isn't even looked at. */
    private static final int MESSAGE_BYTES = 64 << 10;

    private static final Pattern SECRET_NAME = Pattern.compile(
        "SECRET|TOKEN|PASS|PWD|KEY|CREDENTIAL|AUTH|PRIVATE|DSN|DATABASE_URL|SALT|SIGN|COOKIE|SESSION|CERT", Pattern.CASE_INSENSITIVE);
    private static final Pattern PASSWORD = Pattern.compile("(?i)\\b(password|passwd|pwd)(\\s*+=\\s*+)(?:\"[^\"]*+\"?|'[^']*+'?|[^\\s;,&)]++)");

    private Mask() {}

    /** Whether a setting of this name holds a secret. */
    public static boolean isSecretName(String name) { return SECRET_NAME.matcher(name).find(); }

    /** An error's message for a developer, without its secrets, at most 1,000 characters; its class when it has none. */
    public static String message(Throwable e) {
        String m = e.getMessage();
        return message(m == null || Java8.isBlank(m) ? e.getClass().getName() : m);
    }

    /** What {@link #secrets} leaves of an error's message, at most 1,000 characters of it. */
    public static String message(String message) {
        return cut(secrets(start(message == null ? "" : message, MESSAGE_BYTES)), MESSAGE);
    }

    /**
     * The text without the user and password of an address (up to the last @ of the word: S3cr/et@1 is a password
     * somebody has), the values of {@code password=} and the like, and the values of the secret settings of .env.
     */
    public static String secrets(String text) {
        if (text == null || text.isEmpty()) return text;
        for (String value : secretValues()) if (text.contains(value)) text = text.replace(value, TEXT);
        return credentials(text);
    }

    /** Only what the text itself shows to be a password: in an address, or after {@code password=}. No other setting's value. */
    public static String credentials(String text) {
        if (text == null) return null;
        if (text.indexOf('@') >= 0) text = addresses(text);
        return PASSWORD.matcher(text).replaceAll("$1$2" + TEXT);
    }

    private static final Pattern QUERY_PAIR = Pattern.compile("([?&;])([^=&;?#\\s]+)=([^&;#\\s]+)");

    /** The address without the values of secret names in its query: {@code /reset?token=}. In an address in it too: {@code /login?next=/reset?token=}. */
    public static String url(String url) {
        Matcher m = QUERY_PAIR.matcher(url);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            m.appendReplacement(out, Matcher.quoteReplacement(isSecretName(decoded(m.group(2))) || holdsSecret(m.group(3)) ? m.group(1) + m.group(2) + "=" + TEXT : m.group()));
        }
        return m.appendTail(out).toString();
    }

    /** Whether the value of a query is an address with a secret in its own query, however often it is encoded. */
    public static boolean holdsSecret(String value) {
        for (int i = 0; i < 4; i++) {
            for (Matcher m = QUERY_PAIR.matcher(value); m.find(); ) if (isSecretName(decoded(m.group(2)))) return true;
            String plain = decoded(value);
            if (plain.equals(value)) return false;
            value = plain;
        }
        return true; // (encoded more often than any program does: what it says isn't known)
    }

    /** Without the escapes of an address; what is none stays (a "+" too). */
    private static String decoded(String s) {
        if (s.indexOf('%') < 0) return s;
        try {
            return java.net.URLDecoder.decode(s.replaceAll("%(?![0-9A-Fa-f]{2})", "%25").replace("+", "%2B"), "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** What a shell sets to a path, not to a secret, whatever the name looks like. */
    private static final Set<String> PATHS = new HashSet<>(Arrays.asList("PWD", "OLDPWD", "SSH_AUTH_SOCK"));

    /** Whether a setting is a path of the shell's, or a file or folder that is there: the app's own is in the message of each error in its files. */
    private static boolean isPath(String name, String value) {
        if (PATHS.contains(name)) return true;
        try {
            java.nio.file.Path path = java.nio.file.Paths.get(value);
            return path.isAbsolute() && java.nio.file.Files.exists(path);
        } catch (java.nio.file.InvalidPathException none) {
            return false;
        }
    }

    private static volatile List<String> values = Collections.emptyList();
    private static volatile long valuesOf = -1;

    /** The values of .env's secret settings, as they are and as they stand in an address, the longest first. */
    private static List<String> secretValues() {
        long now = LynEnv.version();
        if (valuesOf != now) {
            values = readValues();
            valuesOf = now;
        }
        return values;
    }

    private static List<String> readValues() {
        Set<String> values = new TreeSet<>(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()));
        for (String name : LynEnv.allLoaded().keySet()) {
            String value = isSecretName(name) ? LynEnv.loadedFromFile(name) : null;
            if (value == null || value.length() < 4 || isPath(name, value)) continue; // (a shorter one is in every text)
            values.add(value);
            try {
                String encoded = URLEncoder.encode(value, "UTF-8");
                values.add(encoded);
                values.add(encoded.replace("+", "%20"));
            } catch (java.io.UnsupportedEncodingException e) {
                throw new IllegalStateException(e);
            }
        }
        return new ArrayList<>(values);
    }

    private static String addresses(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int n = text.length();
        for (int i = 0; i < n; ) {
            int from = i;
            boolean space = Character.isWhitespace(text.charAt(i));
            while (i < n && Character.isWhitespace(text.charAt(i)) == space) i++;
            out.append(space ? text.substring(from, i) : address(text.substring(from, i)));
        }
        return out.toString();
    }

    private static String address(String word) {
        int at = word.lastIndexOf('@');
        if (at < 1) return word;
        int scheme = word.lastIndexOf("://", at - 3) < 0 ? -1 : word.indexOf("://");
        if (scheme >= 0) return word.substring(0, scheme + 3) + TEXT + word.substring(at);
        // Without a scheme too, app:secret@localhost: from the first colon with something behind it. Not one after a closing
        // quote, as in {"id":7,"to":"ann@x.example"}; ann@x.example has no password and stays
        for (int colon = word.indexOf(':'); colon >= 0 && colon < at - 1; colon = word.indexOf(':', colon + 1)) {
            if (quoteEnds(word, colon)) continue;
            int user = colon;
            while (user > 0 && "\"'`(<[{=,;".indexOf(word.charAt(user - 1)) < 0) user--;
            return word.substring(0, user) + TEXT + word.substring(at);
        }
        return word;
    }

    /** Whether a quote that closes stands before {@code at}: one at the start, or after a sign ({@code dsn=':secret@host'}), opens. */
    private static boolean quoteEnds(String word, int at) {
        int i = at - 1;
        if (i < 0 || word.charAt(i) != '"' && word.charAt(i) != '\'') return false;
        while (i >= 0 && "\"'\\".indexOf(word.charAt(i)) >= 0) i--; // (also \", in JSON that is a text of other JSON)
        return i >= 0 && "(<[{=,;:`".indexOf(word.charAt(i)) < 0;
    }

    /** The start of a text of any size: at most {@code bytes} bytes of UTF-8. The rest is never looked at. */
    public static String start(String text, int bytes) {
        int end = startLength(text, bytes);
        return end == text.length() ? text : text.substring(0, end) + "…";
    }

    /** Whether {@link #start} leaves something out. */
    public static boolean isLonger(String text, int bytes) { return startLength(text, bytes) < text.length(); }

    private static int startLength(String text, int bytes) {
        int size = 0, i = 0;
        while (i < text.length()) {
            int c = text.codePointAt(i);
            size += c < 0x80 ? 1 : c < 0x800 ? 2 : c < 0x10000 ? 3 : 4;
            if (size > bytes) return i;
            i += Character.charCount(c);
        }
        return i;
    }

    /** At most {@code n} characters of a text, then … when there was more. No character is cut in half. */
    public static String cut(String text, int n) {
        if (text.length() <= n || text.codePointCount(0, text.length()) <= n) return text;
        return text.substring(0, text.offsetByCodePoints(0, n)) + "…";
    }
}
