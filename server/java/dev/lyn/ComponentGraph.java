package dev.lyn;

import dev.lyn.LynErrors.CompileError;
import dev.lyn.compiler.Analyzer;
import dev.lyn.compiler.Analyzer.Analysis;
import dev.lyn.compiler.Analyzer.CompDef;
import dev.lyn.compiler.Analyzer.ContextVar;
import dev.lyn.compiler.Analyzer.FnDef;
import dev.lyn.compiler.Analyzer.Param;
import dev.lyn.compiler.FileCompiler;
import dev.lyn.compiler.JsxAst.*;
import dev.lyn.util.Java8;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The component graph Lyn Studio draws (GET /_lyn/studio/api/graph): every component with its props, the components
 * it renders and the props it passes them, the pages and the layouts around them, and the contexts each component
 * reads or writes: shared browser state ({@code context("cart", ...)}) and request values on the server
 * ({@code LynContext.get("plan", ...)}).
 *
 * <p>It is built from the compiler's own analysis of each .lynk file (the Analyzer: components, params, context()
 * variables, the parsed JSX) and the project's routing rules, without compiling or loading anything, so a file that
 * doesn't parse is listed under problems and the rest is still drawn. Only what the analyzer doesn't model is read
 * from the text: assignments to a context variable and LynContext calls.
 */
final class ComponentGraph {
    private static final Pattern JSX_REF = Pattern.compile("__lyn_jsx__\\((\\d+)\\)");
    private static final Pattern SERVER_CONTEXT = Pattern.compile("\\bLynContext\\s*\\.\\s*(get|has|set|define)\\s*\\(\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");

    private ComponentGraph() {}

    static Map<String, Object> build(LynProject project) {
        List<Path> paths = project.discoverFiles();
        Map<Path, Analysis> analyses = new LinkedHashMap<>();
        List<Map<String, Object>> problems = new ArrayList<>();
        for (Path p : paths) {
            String file = project.displayPath(p);
            try {
                analyses.put(p, FileCompiler.analyze(Java8.readString(p), p.toString()));
            } catch (CompileError e) {
                List<CompileError> all = e instanceof LynErrors.CompileErrors ? ((LynErrors.CompileErrors) e).errors : Collections.singletonList(e);
                for (CompileError one : all) problems.add(Java8.linkedMap("file", file, "line", one.line, "message", one.rawMessage));
            } catch (IOException | RuntimeException e) {
                problems.add(Java8.linkedMap("file", file, "line", 0, "message", String.valueOf(e.getMessage())));
            }
        }

        // Components are found by name in Lyn Kotlin: the name is the id (the first definition, as the build reports a twin)
        Set<String> defined = new HashSet<>();
        for (Analysis a : analyses.values()) for (CompDef cd : a.components()) defined.add(cd.name);

        // Pages (an @Route, or the last component of a file under ui/pages) and the layouts around them
        Map<String, String> routes = new HashMap<>();
        Map<String, List<String>> layoutsOf = new HashMap<>();
        Set<String> layouts = new HashSet<>();
        Path pagesDir = project.config().pagesDir();
        java.util.function.Function<Path, List<CompDef>> componentsOf = lf -> {
            Analysis a = analyses.get(lf);
            return a == null ? null : a.components();
        };
        for (Map.Entry<Path, Analysis> e : analyses.entrySet()) {
            Path p = e.getKey();
            List<CompDef> cds = e.getValue().components();
            boolean explicit = false;
            for (CompDef cd : cds) {
                if (cd.route == null) continue;
                explicit = true;
                routes.put(cd.name, cd.route.path());
                layoutsOf.put(cd.name, project.layoutsForFile(p, componentsOf));
            }
            if (cds.isEmpty() || pagesDir == null || !p.startsWith(pagesDir)) continue;
            String base = p.getFileName().toString();
            base = dev.lyn.compiler.SourceFile.withoutExtension(base);
            CompDef last = cds.get(cds.size() - 1);
            if (base.equals("layout")) {
                layouts.add(last.name);
            } else if (base.equals("not_found")) {
                routes.put(last.name, "/*path");
                layoutsOf.put(last.name, project.layoutsForFile(p, componentsOf));
            } else if (!explicit) {
                routes.put(last.name, LynProject.fileRouteUrl(pagesDir, p));
                layoutsOf.put(last.name, project.layoutsForFile(p, componentsOf));
            }
        }

        List<Map<String, Object>> components = new ArrayList<>();
        Map<String, Map<String, Object>> contexts = new TreeMap<>();
        for (Map.Entry<Path, Analysis> e : analyses.entrySet()) {
            Analysis a = e.getValue();
            String file = project.displayPath(e.getKey());
            String[] lines = a.rawSource().split("\n", -1);

            // Request values on the server: any function can read or set them
            for (FnDef fn : a.functions()) {
                for (String[] use : serverContextUses(declarationText(lines, fn.line, fn.bodyLine, fn.body))) {
                    useContext(contexts, "server", use[0], fn.name, use[1], null);
                }
            }

            for (CompDef cd : a.components()) {
                String text = declarationText(lines, cd.line, cd.bodyLine, cd.body);

                List<Map<String, Object>> renders = new ArrayList<>();
                Matcher m = JSX_REF.matcher(cd.body);
                while (m.find()) componentTags(a.jsxNodes().get(Integer.parseInt(m.group(1))), a.jsxNodes(), defined, renders);

                List<Map<String, Object>> uses = new ArrayList<>();
                for (ContextVar cv : cd.contextVars) {
                    String key = Analyzer.unquote(cv.keyCode());
                    String def = cv.defaultCode() == null || cv.defaultCode().trim().equals("null") ? null : cv.defaultCode().trim();
                    boolean writes = writesVariable(text, cv.name());
                    useContext(contexts, "client", key, cd.name, "read", def);
                    if (writes) useContext(contexts, "client", key, cd.name, "write", null);
                    uses.add(Java8.linkedMap("id", "client:" + key, "key", key, "kind", "client", "access", writes ? "write" : "read", "variable", cv.name()));
                }
                for (String[] use : serverContextUses(text)) {
                    useContext(contexts, "server", use[0], cd.name, use[1], null);
                    uses.add(Java8.linkedMap("id", "server:" + use[0], "key", use[0], "kind", "server", "access", use[1]));
                }

                List<Map<String, Object>> props = new ArrayList<>();
                for (Param p : cd.params) {
                    props.add(Java8.linkedMap("name", p.name(), "type", p.type() == null ? "" : p.type(),
                        "required", p.defaultExpr() == null, "default", p.defaultExpr()));
                }

                Map<String, Object> c = new LinkedHashMap<>();
                c.put("id", cd.name);
                c.put("name", cd.name);
                c.put("file", file);
                c.put("line", cd.line);
                c.put("kind", routes.containsKey(cd.name) ? "page" : layouts.contains(cd.name) ? "layout" : "component");
                c.put("route", routes.get(cd.name));
                c.put("layouts", layoutsOf.containsKey(cd.name) ? layoutsOf.get(cd.name) : Collections.emptyList());
                c.put("props", props);
                c.put("renders", renders);
                c.put("contexts", uses);
                components.add(c);
            }
        }

        // What the app's Java code (app/AppSetup and other helper classes) sets or reads for every request
        for (Path h : project.helperFiles()) {
            try {
                for (String[] use : serverContextUses(Java8.readString(h))) {
                    useContext(contexts, "server", use[0], project.displayPath(h), use[1], null);
                }
            } catch (IOException ignored) {
                // an unreadable helper adds nothing
            }
        }

        components.sort(Comparator.comparing((Map<String, Object> c) -> (String) c.get("file")).thenComparingInt(c -> (Integer) c.get("line")));
        return Java8.linkedMap("components", components, "contexts", new ArrayList<>(contexts.values()), "problems", problems);
    }

    private static void useContext(Map<String, Map<String, Object>> contexts, String kind, String key, String who, String access, String def) {
        String id = kind + ":" + key;
        Map<String, Object> ctx = contexts.get(id);
        if (ctx == null) {
            ctx = Java8.linkedMap("id", id, "key", key, "kind", kind, "default", null, "readers", new ArrayList<String>(), "writers", new ArrayList<String>());
            contexts.put(id, ctx);
        }
        if (def != null && ctx.get("default") == null) ctx.put("default", def);
        @SuppressWarnings("unchecked")
        List<String> list = (List<String>) ctx.get("write".equals(access) ? "writers" : "readers");
        if (!list.contains(who)) list.add(who);
    }

    /** A declaration's source text, JSX and handlers included: from its first line to its closing brace. */
    private static String declarationText(String[] lines, int line, int bodyLine, String body) {
        if (bodyLine <= 0 || line <= 0) return body;
        int last = bodyLine;
        for (int i = 0; i < body.length(); i++) if (body.charAt(i) == '\n') last++;
        StringBuilder sb = new StringBuilder();
        for (int i = line; i <= Math.min(last, lines.length); i++) sb.append(lines[i - 1]).append('\n');
        return sb.toString();
    }

    /** Adds every component tag in a JSX tree, nested ones (in attribute values and {...}) included. */
    private static void componentTags(JsxNode node, List<JsxNode> all, Set<String> defined, List<Map<String, Object>> out) {
        List<Attr> attrs = Collections.emptyList();
        List<JsxNode> children = Collections.emptyList();
        if (node instanceof Component) {
            Component c = (Component) node;
            attrs = c.attrs();
            children = c.children();
            List<String> props = new ArrayList<>();
            for (Attr at : attrs) if (!props.contains(at.name())) props.add(at.name());
            if (hasContent(children) && !props.contains("children")) props.add("children");
            out.add(Java8.linkedMap("component", defined.contains(c.name()) ? c.name() : null, "tag", c.name(), "props", props, "line", c.line()));
        } else if (node instanceof Element) {
            attrs = ((Element) node).attrs();
            children = ((Element) node).children();
        } else if (node instanceof Fragment) {
            children = ((Fragment) node).children();
        } else if (node instanceof Expr) {
            nestedTags(((Expr) node).code(), all, defined, out);
            return;
        }
        for (Attr at : attrs) if ("expr".equals(at.kind())) nestedTags(at.value(), all, defined, out);
        for (JsxNode child : children) componentTags(child, all, defined, out);
    }

    private static void nestedTags(String code, List<JsxNode> all, Set<String> defined, List<Map<String, Object>> out) {
        if (code == null) return;
        Matcher m = JSX_REF.matcher(code);
        while (m.find()) {
            int i = Integer.parseInt(m.group(1));
            if (i < all.size()) componentTags(all.get(i), all, defined, out);
        }
    }

    private static boolean hasContent(List<JsxNode> children) {
        for (JsxNode n : children) {
            if (!(n instanceof Text) || !((Text) n).text().trim().isEmpty()) return true;
        }
        return false;
    }

    /** Whether code assigns to the variable after declaring it (in a handler: n = n + 1, n++, s += "x"). */
    static boolean writesVariable(String code, String name) {
        String v = Pattern.quote(name);
        Matcher assign = Pattern.compile("(?<![\\w$.])" + v + "\\s*(?:<<|>>>?|[-+*/%&|^])?=(?!=)").matcher(code);
        int count = 0;
        while (assign.find()) count++;
        return count > 0 || Pattern.compile("(?<![\\w$.])" + v + "\\s*(?:\\+\\+|--)|(?:\\+\\+|--)\\s*" + v + "(?![\\w$])").matcher(code).find();
    }

    /** [key, read|write] for each LynContext.get/has (read) and set/define (write) with a literal key, once each. */
    static List<String[]> serverContextUses(String code) {
        Map<String, String[]> out = new LinkedHashMap<>();
        Matcher m = SERVER_CONTEXT.matcher(code);
        while (m.find()) {
            String access = m.group(1).equals("get") || m.group(1).equals("has") ? "read" : "write";
            out.put(m.group(2) + "|" + access, new String[] { m.group(2), access });
        }
        return new ArrayList<>(out.values());
    }
}
