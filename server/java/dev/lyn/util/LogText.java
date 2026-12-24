package dev.lyn.util;

/**
 * Text from a request, an exception or a mail, made safe to write to a log: it can't start a line that looks like one
 * of the framework's own, and can't send escape sequences to the terminal the log is read in.
 */
public final class LogText {
    private LogText() {}

    /** One line: every control character (line breaks included) is written as {@code \\uXXXX}. */
    public static String line(String s) {
        return clean(s, false);
    }

    /** Several lines (a stack trace): line breaks and tabs stay, each line is indented, other controls are escaped. */
    public static String block(String s) {
        String body = clean(s, true);
        int end = body.length();
        while (end > 0 && body.charAt(end - 1) == '\n') end--;
        return "  " + body.substring(0, end).replace("\n", "\n  ");
    }

    public static String stackTrace(Throwable err) {
        java.io.StringWriter sw = new java.io.StringWriter();
        err.printStackTrace(new java.io.PrintWriter(sw));
        return block(sw.toString());
    }

    private static String clean(String s, boolean multiline) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (multiline && c == '\r' && i + 1 < s.length() && s.charAt(i + 1) == '\n') continue; // Windows line ends
            if (multiline && (c == '\n' || c == '\t')) sb.append(c);
            else if (c < 0x20 || (c >= 0x7f && c < 0xa0) || c == ' ' || c == ' ') sb.append(String.format("\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.toString();
    }
}
