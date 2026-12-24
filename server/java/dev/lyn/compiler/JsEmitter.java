package dev.lyn.compiler;

import java.util.List;

/** What a page has to know about a component's browser code. */
public final class JsEmitter {
    private JsEmitter() {}

    public static final class CompMeta implements java.io.Serializable {
        private final boolean interactive;
        private final List<String> modules;
        private final List<String> jvHelpers;
        private final int jsBytes;

        public CompMeta(boolean interactive, List<String> modules, List<String> jvHelpers, int jsBytes) {
            this.interactive = interactive;
            this.modules = modules;
            this.jvHelpers = jvHelpers;
            this.jsBytes = jsBytes;
        }

        public boolean interactive() { return interactive; }
        public List<String> modules() { return modules; }
        public List<String> jvHelpers() { return jvHelpers; }
        public int jsBytes() { return jsBytes; }
    }
}
