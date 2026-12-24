package dev.lyn.compiler;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The two extensions of Lyn's source files: {@code .lynk} and {@code .lkot}. They mean the same everywhere; lyn.json's
 * "extension" only says which one the generators give a new file.
 */
public final class SourceFile {
    /** Without the dot; the first is the default. */
    public static final List<String> EXTENSIONS = Collections.unmodifiableList(Arrays.asList("lynk", "lkot"));
    public static final String DEFAULT = "lynk";

    private SourceFile() {}

    /** Whether the name is a source file's: exactly one of the two extensions with a name before it ({@code .lkot} has none). */
    public static boolean isSource(String fileName) { return !extensionOf(fileName).isEmpty(); }

    public static boolean isSource(Path file) { return file.getFileName() != null && isSource(file.getFileName().toString()); }

    /** The extension with its dot, or "" for a file that is no source. */
    public static String extensionOf(String fileName) {
        String name = fileName.substring(Math.max(fileName.lastIndexOf('/'), fileName.lastIndexOf('\\')) + 1);
        for (String e : EXTENSIONS) if (name.endsWith("." + e) && name.length() > e.length() + 1) return "." + e;
        return "";
    }

    /** The name or path without a source file's extension; any other name stays as it is. */
    public static String withoutExtension(String fileName) {
        return fileName.substring(0, fileName.length() - extensionOf(fileName).length());
    }

    /**
     * Where a generator writes {@code name} in {@code dir}: the file that is there with either extension, so a component
     * never gets a second file beside its first; else a new one with {@code extension}.
     */
    public static Path target(Path dir, String name, String extension) {
        for (String e : EXTENSIONS) {
            Path p = dir.resolve(name + "." + e);
            if (Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return p;
        }
        return dir.resolve(name + "." + extension);
    }

    /** The value of {@code --ext}, without a dot; {@link IllegalArgumentException} for anything but the two. */
    public static String checked(String typed) {
        if (!EXTENSIONS.contains(typed)) {
            throw new IllegalArgumentException("Unknown extension '" + dev.lyn.util.LogText.line(String.valueOf(typed))
                + "': Lyn's source files end in ." + String.join(" or .", EXTENSIONS));
        }
        return typed;
    }
}
