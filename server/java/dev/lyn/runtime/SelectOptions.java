package dev.lyn.runtime;

import java.util.*;

/**
 * What {@code <select value={x}>} means in markup: HTML has no such attribute, the option itself is marked. The options
 * may come from anywhere (a map, a component, a condition), so they are marked in the rendered markup.
 */
final class SelectOptions {
    private SelectOptions() {}

    /**
     * Marks the options whose value (their text, without one) is {@code selected}, and no other one: the first of them,
     * or all for a list. As in the browser, null and false are "" and true is "1".
     */
    static String mark(String html, Object selected) {
        boolean many = selected instanceof Collection<?> || (selected != null && selected.getClass().isArray());
        Set<String> wanted = new HashSet<>();
        if (selected instanceof Collection<?>) for (Object v : (Collection<?>) selected) wanted.add(text(v));
        else if (many) for (int i = 0; i < java.lang.reflect.Array.getLength(selected); i++) wanted.add(text(java.lang.reflect.Array.get(selected, i)));
        else wanted.add(text(selected));

        StringBuilder out = new StringBuilder(html.length() + 16);
        int copied = 0;
        boolean open = true;
        for (int at = next(html, 0); at < html.length(); at = next(html, at)) {
            int end = tagEnd(html, at);
            if (!isTag(html, at, "option")) { at = end; continue; }
            int content = end;
            while (content < html.length() && !isTag(html, content, "option") && !isTag(html, content, "/option") && !isTag(html, content, "optgroup")
                && !isTag(html, content, "/optgroup") && !isTag(html, content, "/select")) {
                content = next(html, html.charAt(content) == '<' ? tagEnd(html, content) : content);
            }
            int name = at + "<option".length(), close = html.charAt(end - 1) == '>' ? end - 1 : end;
            String[] value = { null };
            out.append(html, copied, name).append(withoutSelected(html.substring(name, close), value));
            String is = value[0] != null ? value[0] : plain(html.substring(end, content));
            if (open && wanted.contains(is)) {
                out.append(" selected");
                open = many;
            }
            copied = close;
            at = content;
        }
        return out.append(html, copied, html.length()).toString();
    }

    private static String text(Object v) { return (v instanceof Boolean ? ((Boolean) v ? "1" : "") : v == null ? "" : v instanceof LynNode ? ((LynNode) v).html() : String.valueOf(v)); }

    /** Where the next tag starts, comments left out (they mark what the browser may render again); the end without one. */
    private static int next(String html, int from) {
        for (int at = html.indexOf('<', from); at >= 0; at = html.indexOf('<', at)) {
            if (!html.startsWith("<!--", at)) return at;
            int end = html.indexOf("-->", at + 4);
            if (end < 0) break;
            at = end + 3;
        }
        return html.length();
    }

    private static boolean isTag(String html, int at, String name) {
        if (at >= html.length() || html.charAt(at) != '<' || !html.regionMatches(true, at + 1, name, 0, name.length())) return false;
        int after = at + 1 + name.length();
        return after >= html.length() || " \t\r\n\f/>".indexOf(html.charAt(after)) >= 0;
    }

    /** Behind the > that ends the tag: not one in a quoted value. */
    private static int tagEnd(String html, int at) {
        char quote = 0;
        for (int i = at + 1; i < html.length(); i++) {
            char c = html.charAt(i);
            if (quote != 0) { if (c == quote) quote = 0; }
            else if (c == '"' || c == '\'') quote = c;
            else if (c == '>') return i + 1;
        }
        return html.length();
    }

    private static final java.util.regex.Pattern ATTRIBUTE = java.util.regex.Pattern.compile("\\s*([^\\s=>/]++)(?:\\s*=\\s*(?:\"([^\"]*+)\"?|'([^']*+)'?|([^\\s>]++)))?|\\s*/|\\s+");

    /** The attributes as they are written, without "selected"; the value of "value" goes to {@code value}. */
    private static String withoutSelected(String attributes, String[] value) {
        StringBuilder out = new StringBuilder();
        java.util.regex.Matcher m = ATTRIBUTE.matcher(attributes);
        for (int at = 0; at < attributes.length() && m.region(at, attributes.length()).lookingAt(); at = m.end()) {
            String name = m.group(1);
            if (name != null && name.equalsIgnoreCase("selected")) continue;
            if (name != null && name.equalsIgnoreCase("value") && value[0] == null) {
                value[0] = decoded(m.group(2) != null ? m.group(2) : m.group(3) != null ? m.group(3) : m.group(4) != null ? m.group(4) : "");
            }
            out.append(m.group());
        }
        return out.toString();
    }

    /** What the browser takes as an option's value when it has only text. */
    private static String plain(String markup) {
        StringBuilder text = new StringBuilder();
        int from = 0;
        for (int at = markup.indexOf('<'); at >= 0; at = markup.indexOf('<', from)) {
            text.append(markup, from, at);
            int comment = markup.startsWith("<!--", at) ? markup.indexOf("-->", at) : -1;
            from = comment >= 0 ? comment + 3 : tagEnd(markup, at);
        }
        return decoded(text.append(markup, from, markup.length()).toString()).trim().replaceAll("[ \\t\\r\\n\\f]+", " ");
    }

    private static final java.util.regex.Pattern ENTITY = java.util.regex.Pattern.compile("&(?:#(\\d{1,7})|#[xX]([0-9a-fA-F]{1,6})|(amp|lt|gt|quot|apos|nbsp));");
    private static final Map<String, String> NAMED = dev.lyn.util.Java8.stringMap("amp", "&", "lt", "<", "gt", ">", "quot", "\"", "apos", "'", "nbsp", "\u00a0");

    private static String decoded(String s) {
        if (s.indexOf('&') < 0) return s;
        java.util.regex.Matcher m = ENTITY.matcher(s);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            String text = NAMED.get(m.group(3));
            if (text == null) {
                int code = m.group(1) != null ? Integer.parseInt(m.group(1)) : Integer.parseInt(m.group(2), 16);
                text = Character.isValidCodePoint(code) ? new String(Character.toChars(code)) : m.group();
            }
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(text));
        }
        return m.appendTail(out).toString();
    }
}
