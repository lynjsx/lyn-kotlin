package dev.lyn.compiler;

import dev.lyn.AdminRegistry.AdminMeta;
import dev.lyn.compiler.JsxAst.JsxNode;

import java.util.*;

/** What the compiler knows about a source file: its components, functions and their guards. The compiler itself is Kotlin (dev.lyn.kotlin.compiler). */
public final class Analyzer {
    private Analyzer() {}

    public static final class RouteAnn implements java.io.Serializable {
        private final String path;
        private final List<String> methods;
        public RouteAnn(String path, List<String> methods) { this.path = path; this.methods = methods; }
        public String path() { return path; }
        public List<String> methods() { return methods; }
    }

    public static final class AuthAnn implements java.io.Serializable {
        private final String ability;
        public AuthAnn(String ability) { this.ability = ability; }
        public String ability() { return ability; }
    }

    public static final class RateLimitAnn implements java.io.Serializable {
        private final int max;
        private final int perSeconds;
        public RateLimitAnn(int max, int perSeconds) { this.max = max; this.perSeconds = perSeconds; }
        public int max() { return max; }
        public int perSeconds() { return perSeconds; }
    }

    public static final class PermissionAnn implements java.io.Serializable {
        private final String key;
        private final String label;
        private final String group;
        private final String description;
        private final String fallback;
        private final boolean enforce;

        public PermissionAnn(String key, String label, String group, String description, String fallback, boolean enforce) {
            String clean = key == null ? "" : key.trim();
            if (clean.isEmpty()) throw new IllegalArgumentException("@Permission key cannot be empty");
            this.key = clean;
            this.label = label == null ? "" : label.trim();
            this.group = group == null ? "" : group.trim();
            this.description = description == null ? "" : description.trim();
            this.fallback = fallback == null ? "" : fallback;
            this.enforce = enforce;
        }

        public String key() { return key; }
        public String label() { return label; }
        public String group() { return group; }
        public String description() { return description; }
        public String fallback() { return fallback; }
        public boolean enforce() { return enforce; }
    }

    public static final class Param implements java.io.Serializable {
        private final String type;
        private final String name;
        private final String defaultExpr;
        public Param(String type, String name, String defaultExpr) { this.type = type; this.name = name; this.defaultExpr = defaultExpr; }
        public String type() { return type; }
        public String name() { return name; }
        public String defaultExpr() { return defaultExpr; }
    }

    public static final class StateVar implements java.io.Serializable {
        private final String name;
        private final String initCode;
        public StateVar(String name, String initCode) { this.name = name; this.initCode = initCode; }
        public String name() { return name; }
        public String initCode() { return initCode; }
    }

    public static final class ContextVar implements java.io.Serializable {
        private final String name;
        private final String keyCode;
        private final String defaultCode;
        public ContextVar(String name, String keyCode, String defaultCode) { this.name = name; this.keyCode = keyCode; this.defaultCode = defaultCode; }
        public String name() { return name; }
        public String keyCode() { return keyCode; }
        public String defaultCode() { return defaultCode; }
    }

    public static final class LiveVar implements java.io.Serializable {
        private final String name;
        private final String channelCode;
        private final String initCode;
        public LiveVar(String name, String channelCode, String initCode) { this.name = name; this.channelCode = channelCode; this.initCode = initCode; }
        public String name() { return name; }
        public String channelCode() { return channelCode; }
        public String initCode() { return initCode; }
    }

    public static final class CallSpec implements java.io.Serializable {
        private final String varName;
        private final String targetCode;
        private final Map<String, String> options;
        private final boolean isCallback;
        public CallSpec(String varName, String targetCode, Map<String, String> options, boolean isCallback) {
            this.varName = varName; this.targetCode = targetCode; this.options = options; this.isCallback = isCallback;
        }
        public String varName() { return varName; }
        public String targetCode() { return targetCode; }
        public Map<String, String> options() { return options; }
        public boolean isCallback() { return isCallback; }
    }

    public static final class PageBinding implements java.io.Serializable {
        private final String kind;
        private final String exprCode;
        public PageBinding(String kind, String exprCode) { this.kind = kind; this.exprCode = exprCode; }
        public String kind() { return kind; }
        public String exprCode() { return exprCode; }
    }

    public static final class CompDef implements java.io.Serializable {
        CompDef withoutBody() {
            CompDef d = new CompDef(name, params, "", new ArrayList<String>(), line, route, auth, rateLimit, permissions);
            d.isInteractive = isInteractive;
            d.usesServer = usesServer;
            d.usesNav = usesNav;
            d.usesPagePath = usesPagePath;
            d.middleware = new ArrayList<>(middleware);
            return d;
        }

        /** Source line of the body's opening brace: body line k (0-based) is source line bodyLine + k (0: not known). */
        public int bodyLine;
        public final String name;
        public final List<Param> params;
        public final String body;
        public final List<String> stmts;
        public final int line;
        public final RouteAnn route;
        public final AuthAnn auth;
        public final RateLimitAnn rateLimit;
        public final List<PermissionAnn> permissions;
        public final List<StateVar> stateVars = new ArrayList<>();
        public final List<ContextVar> contextVars = new ArrayList<>();
        public final List<LiveVar> liveVars = new ArrayList<>();
        public final List<CallSpec> callSpecs = new ArrayList<>();
        public boolean usesPagePath;
        public boolean usesNav;
        public boolean isInteractive;
        public boolean usesServer;
        /** @Middleware names on this component (a page or layout), outermost first. */
        public List<String> middleware = new ArrayList<>();

        public CompDef(String name, List<Param> params, String body, List<String> stmts, int line,
                       RouteAnn route, AuthAnn auth, RateLimitAnn rateLimit) {
            this(name, params, body, stmts, line, route, auth, rateLimit, Collections.<PermissionAnn>emptyList());
        }

        public CompDef(String name, List<Param> params, String body, List<String> stmts, int line,
                       RouteAnn route, AuthAnn auth, RateLimitAnn rateLimit, List<PermissionAnn> permissions) {
            this.name = name;
            this.params = params;
            this.body = body;
            this.stmts = stmts;
            this.line = line;
            this.route = route;
            this.auth = auth;
            this.rateLimit = rateLimit;
            this.permissions = permissions != null ? new ArrayList<>(permissions) : Collections.<PermissionAnn>emptyList();
        }
    }

    public static final class FnDef implements java.io.Serializable {
        FnDef withoutBody() {
            FnDef f = new FnDef(returnType, name, params, "", line, route, auth, rateLimit, permissions, admin, admin == null ? "" : docSummary); // Lyn Admin shows it
            f.isPrivate = isPrivate;
            f.calledFromHandlers = calledFromHandlers;
            f.middleware = new ArrayList<>(middleware);
            f.service = service;
            return f;
        }

        /** Source line of the body's opening brace: body line k (0-based) is source line bodyLine + k. */
        public int bodyLine;
        public final String returnType;
        public final String name;
        public final List<Param> params;
        public final String body;
        public final int line;
        public final RouteAnn route;
        public final AuthAnn auth;
        public final RateLimitAnn rateLimit;
        public final List<PermissionAnn> permissions;
        public final AdminMeta admin;
        public final String docSummary;
        public boolean calledFromHandlers;
        /** Declared private/protected: callable from server code only, never registered as an RPC. */
        public boolean isPrivate;
        /** @Middleware names on this function (an endpoint or server function), outermost first. */
        public List<String> middleware = new ArrayList<>();
        /** @Service name: which service's process runs this function under --split (null: the one that is asked). */
        public String service;

        public FnDef(String returnType, String name, List<Param> params, String body, int line,
                     RouteAnn route, AuthAnn auth, RateLimitAnn rateLimit) {
            this(returnType, name, params, body, line, route, auth, rateLimit, Collections.<PermissionAnn>emptyList(), null, "");
        }

        public FnDef(String returnType, String name, List<Param> params, String body, int line,
                     RouteAnn route, AuthAnn auth, RateLimitAnn rateLimit,
                     List<PermissionAnn> permissions, AdminMeta admin, String docSummary) {
            this.returnType = returnType;
            this.name = name;
            this.params = params;
            this.body = body;
            this.line = line;
            this.route = route;
            this.auth = auth;
            this.rateLimit = rateLimit;
            this.permissions = permissions != null ? new ArrayList<>(permissions) : Collections.<PermissionAnn>emptyList();
            this.admin = admin;
            this.docSummary = docSummary == null ? "" : docSummary;
        }
    }

    public static final class Analysis implements java.io.Serializable {
        private final String file;
        private final String rawSource;
        private final String javaSource;
        private final List<JsxNode> jsxNodes;
        private final List<String> imports;
        private final List<String> fields;
        private final List<CompDef> components;
        private final List<FnDef> functions;

        public Analysis(String file, String rawSource, String javaSource, List<JsxNode> jsxNodes,
                        List<String> imports, List<String> fields, List<CompDef> components, List<FnDef> functions) {
            this.file = file;
            this.rawSource = rawSource;
            this.javaSource = javaSource;
            this.jsxNodes = jsxNodes;
            this.imports = imports;
            this.fields = fields;
            this.components = components;
            this.functions = functions;
        }

        public String file() { return file; }
        public String rawSource() { return rawSource; }
        public String javaSource() { return javaSource; }
        public List<JsxNode> jsxNodes() { return jsxNodes; }
        public List<String> imports() { return imports; }
        public List<String> fields() { return fields; }
        public List<CompDef> components() { return components; }
        public List<FnDef> functions() { return functions; }
    }

    public static String unquote(String s) {
        if (s == null) return "";
        String t = s.trim();
        if (t.length() >= 2 && ((t.startsWith("\"") && t.endsWith("\"")) || (t.startsWith("'") && t.endsWith("'")))) {
            return t.substring(1, t.length() - 1);
        }
        return t;
    }
}
