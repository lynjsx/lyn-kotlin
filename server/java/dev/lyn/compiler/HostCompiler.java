package dev.lyn.compiler;

import dev.lyn.LynConfig;
import dev.lyn.compiler.Analyzer.Analysis;
import dev.lyn.compiler.FileCompiler.CompiledFile;

import java.nio.file.Path;
import java.util.Collection;
import java.util.Map;
import java.util.ServiceLoader;

/** The compiler of the language this server runs: found with ServiceLoader, and absent in a built app. */
public interface HostCompiler {
    /** Components, functions and guards of one file, without a look at the others. */
    Analysis analyze(String source, String file);

    /** One file on its own, as the UI kit's check needs it. */
    CompiledFile compileOne(String source, String file);

    /**
     * The whole project. sources: the text of each source file by path; helpers: the app's own Kotlin and Java files.
     * The classes go to outDir, or into {@code memory} by name when outDir is null.
     */
    Map<Path, CompiledFile> compile(LynConfig config, Map<Path, String> sources, Collection<Path> helpers, Path outDir, Map<String, byte[]> memory);

    static HostCompiler find() {
        for (HostCompiler c : ServiceLoader.load(HostCompiler.class, HostCompiler.class.getClassLoader())) return c;
        return null;
    }

    static HostCompiler get() {
        HostCompiler c = find();
        if (c == null) throw new IllegalStateException("This app was built without the compiler: it runs what `lynk build` made. Change the sources and build again");
        return c;
    }

}
