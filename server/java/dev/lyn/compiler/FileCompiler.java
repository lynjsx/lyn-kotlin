package dev.lyn.compiler;

import dev.lyn.compiler.Analyzer.Analysis;
import dev.lyn.compiler.JsEmitter.CompMeta;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** One compiled source file, and the way to the compiler ({@link HostCompiler}), which a built app doesn't have. */
public final class FileCompiler {
    private FileCompiler() {}

    public static final class CompiledFile implements java.io.Serializable {
        private final String file;
        private final String fqcn;
        private final String hash;
        private final String hostCode;
        private final Map<String, String> jsComponents;
        private final Map<String, CompMeta> meta;
        private final Analysis analysis;
        private final Set<String> serverCalls;

        /** fqcn: the JVM class with the file's functions (a Kotlin file's facade, or the name @file:JvmName gives it). */
        public CompiledFile(String file, String fqcn, String hash, String hostCode, Map<String, String> jsComponents,
                            Map<String, CompMeta> meta, Analysis analysis, Set<String> serverCalls) {
            this.file = file;
            this.fqcn = fqcn;
            this.hash = hash;
            this.hostCode = hostCode;
            this.jsComponents = jsComponents;
            this.meta = meta;
            this.analysis = analysis;
            this.serverCalls = serverCalls != null ? serverCalls : Collections.<String>emptySet();
        }

        /** The components' browser code with source maps, for the developer's own browser; not in a built app. */
        private transient Map<String, String> debugJs;
        public CompiledFile debug(Map<String, String> js) { debugJs = js; return this; }
        public String debugJs(String component) { return debugJs == null ? null : debugJs.get(component); }

        /** The same for a built app: what runs, without the text it was made from. */
        public CompiledFile withoutSource(String name) {
            List<Analyzer.CompDef> comps = new ArrayList<>();
            for (Analyzer.CompDef c : analysis.components()) comps.add(c.withoutBody());
            List<Analyzer.FnDef> fns = new ArrayList<>();
            for (Analyzer.FnDef f : analysis.functions()) fns.add(f.withoutBody());
            return new CompiledFile(name, fqcn, hash, "", jsComponents, meta,
                new Analysis(name, "", "", new ArrayList<JsxAst.JsxNode>(), new ArrayList<String>(analysis.imports()), new ArrayList<String>(), comps, fns), new java.util.TreeSet<>(serverCalls));
        }

        public String file() { return file; }
        public String fqcn() { return fqcn; }
        public String hash() { return hash; }
        /** The Kotlin that the compiler made of the file; each line of it is the same line of the source. */
        public String hostCode() { return hostCode; }
        public Map<String, String> jsComponents() { return jsComponents; }
        public Map<String, CompMeta> meta() { return meta; }
        public Analysis analysis() { return analysis; }
        /** Server functions this file's browser code calls; a project exposes only these on /_lyn/rpc. */
        public Set<String> serverCalls() { return serverCalls; }
    }

    public static Analysis analyze(String source, String file) { return HostCompiler.get().analyze(source, file); }

    public static CompiledFile compileSource(String source, String file, String className) {
        return HostCompiler.get().compileOne(source, file);
    }

    public static String sha1Hex(String input) {
        try {
            byte[] dig = MessageDigest.getInstance("SHA-1").digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(dig.length * 2);
            for (byte b : dig) sb.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
