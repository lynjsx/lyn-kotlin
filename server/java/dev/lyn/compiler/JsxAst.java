package dev.lyn.compiler;

import java.util.List;

/** AST node types for parsed JSX inside .lynj files (Java 8+ compatible). */
public final class JsxAst {
    private JsxAst() {}

    public interface JsxNode extends java.io.Serializable {}

    public static final class Attr implements java.io.Serializable {
        private final String name;
        private final String kind; // "string", "expr", "bool"
        private final String value;
        private final int line; // of an expression's first character; 0: not known

        public Attr(String name, String kind, String value) { this(name, kind, value, 0); }

        public Attr(String name, String kind, String value, int line) {
            this.name = name;
            this.kind = kind;
            this.value = value;
            this.line = line;
        }

        public String name() { return name; }
        public String kind() { return kind; }
        public String value() { return value; }
        public int line() { return line; }
    }

    public static final class Element implements JsxNode {
        private final String tag;
        private final List<Attr> attrs;
        private final List<JsxNode> children;
        private final int line;

        public Element(String tag, List<Attr> attrs, List<JsxNode> children, int line) {
            this.tag = tag;
            this.attrs = attrs;
            this.children = children;
            this.line = line;
        }

        public String tag() { return tag; }
        public List<Attr> attrs() { return attrs; }
        public List<JsxNode> children() { return children; }
        public int line() { return line; }
    }

    public static final class Component implements JsxNode {
        private final String name;
        private final List<Attr> attrs;
        private final List<JsxNode> children;
        private final int line;

        public Component(String name, List<Attr> attrs, List<JsxNode> children, int line) {
            this.name = name;
            this.attrs = attrs;
            this.children = children;
            this.line = line;
        }

        public String name() { return name; }
        public List<Attr> attrs() { return attrs; }
        public List<JsxNode> children() { return children; }
        public int line() { return line; }
    }

    public static final class Fragment implements JsxNode {
        private final List<JsxNode> children;
        private final int line;

        public Fragment(List<JsxNode> children, int line) {
            this.children = children;
            this.line = line;
        }

        public List<JsxNode> children() { return children; }
        public int line() { return line; }
    }

    public static final class Text implements JsxNode {
        private final String text;

        public Text(String text) {
            this.text = text;
        }

        public String text() { return text; }
    }

    public static final class Expr implements JsxNode {
        private final String code;
        private final int line;

        public Expr(String code, int line) {
            this.code = code;
            this.line = line;
        }

        public String code() { return code; }
        public int line() { return line; }
    }
}
