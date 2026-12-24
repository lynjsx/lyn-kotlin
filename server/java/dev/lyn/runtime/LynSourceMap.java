package dev.lyn.runtime;

import dev.lyn.compiler.SourceFile;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Maps generated classes ({@code dev.lyn.compiled.F_...}) back to their .lynk files, so stack traces and errors name
 * the line you wrote: {@code at dev.lyn.compiled.F_1_1_6ca81547.boom(ui/api/fns.lynk:5)} instead of
 * {@code (F_1_1_6ca81547.java:27)}. LynProject registers every class it compiles (Java 8+).
 */
public final class LynSourceMap {
    private static final class Entry {
        final String file;
        final String displayName;
        final int[] lines;

        Entry(String file, String displayName, int[] lines) {
            this.file = file;
            this.displayName = displayName;
            this.lines = lines;
        }
    }

    private static final Map<String, Entry> BY_CLASS = new ConcurrentHashMap<>();

    private LynSourceMap() {}

    /**
     * @param fqcn        generated class, e.g. dev.lyn.compiled.F_1_1_6ca81547
     * @param file        absolute .lynk path
     * @param displayName what stack traces show, e.g. ui/api/fns.lynk
     * @param lines       lines[g] = .lynk line of generated line g (0: framework code)
     */
    public static void register(String fqcn, String file, String displayName, int[] lines) {
        BY_CLASS.put(fqcn, new Entry(file, displayName, lines == null ? new int[0] : lines));
    }

    public static void unregister(String fqcn) { BY_CLASS.remove(fqcn); }

    private static Entry entryFor(String className) {
        if (className == null) return null;
        Entry e = BY_CLASS.get(className);
        if (e == null) {
            int dollar = className.indexOf('$'); // anonymous/inner classes of a generated class
            if (dollar > 0) e = BY_CLASS.get(className.substring(0, dollar));
        }
        return e;
    }

    /** The .lynk line for a generated class and line, or 0 when unknown or framework code. */
    public static int sourceLine(String className, int generatedLine) {
        Entry e = entryFor(className);
        return e == null ? 0 : e.lines.length == 0 ? generatedLine : generatedLine > 0 && generatedLine < e.lines.length ? e.lines[generatedLine] : 0;
    }

    /** The absolute .lynk path a generated class came from, or null. */
    public static String sourceFile(String className) {
        Entry e = entryFor(className);
        return e == null ? null : e.file;
    }

    /** A frame of a generated class rewritten to its .lynk file and line; any other frame unchanged. */
    public static StackTraceElement map(StackTraceElement f) {
        if (f == null || f.getFileName() == null || !f.getFileName().endsWith(".kt")) return f;
        Entry e = entryFor(f.getClassName());
        if (e == null) return f;
        int g = f.getLineNumber();
        int src = e.lines.length == 0 ? g : g > 0 && g < e.lines.length ? e.lines[g] : 0; // no table: the lines are the same
        if (src <= 0) return f;
        return new StackTraceElement(f.getClassName(), f.getMethodName(), e.displayName, src);
    }

    /**
     * Rewrites the stack traces of {@code t}, its causes and suppressed exceptions in place, so any logger that
     * prints it shows .lynk locations. Safe to call more than once. Returns {@code t}.
     */
    public static <T extends Throwable> T apply(T t) {
        apply(t, Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>()));
        return t;
    }

    private static void apply(Throwable t, Set<Throwable> seen) {
        if (t == null || !seen.add(t) || BY_CLASS.isEmpty()) return;
        StackTraceElement[] st = t.getStackTrace();
        boolean changed = false;
        for (int i = 0; i < st.length; i++) {
            StackTraceElement m = map(st[i]);
            if (m != st[i]) { st[i] = m; changed = true; }
        }
        if (changed) t.setStackTrace(st);
        apply(t.getCause(), seen);
        for (Throwable s : t.getSuppressed()) apply(s, seen);
    }

    /** The innermost location in a source file (.lynk, .lkot) in {@code t}'s causal chain, e.g. "ui/api/fns.lynk:5 in boom()", or null. */
    public static String location(Throwable t) {
        String found = null;
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        for (Throwable c = t; c != null && seen.add(c); c = c.getCause()) {
            for (StackTraceElement f : c.getStackTrace()) {
                StackTraceElement m = map(f);
                if (m.getFileName() != null && SourceFile.isSource(m.getFileName())) {
                    found = m.getFileName() + ":" + m.getLineNumber() + " in " + displayMethod(m.getMethodName()) + "()";
                    break;
                }
            }
        }
        return found;
    }

    /** lambda$boom$0 → boom: the user's method, not the compiler's synthetic name. */
    private static String displayMethod(String name) {
        if (name != null && name.startsWith("lambda$")) {
            String[] parts = name.split("\\$");
            if (parts.length >= 2 && !parts[1].isEmpty()) return parts[1];
        }
        return name;
    }

    static int size() { return BY_CLASS.size(); }
}
