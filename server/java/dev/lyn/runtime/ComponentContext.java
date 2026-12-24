package dev.lyn.runtime;

import dev.lyn.json.LynJson;

import java.util.*;
import java.util.function.Supplier;

/** Per-request island registry tracking state, props, live channels, and tree-shaken JS modules (Java 8+). */
public final class ComponentContext {
    public static final class Island {
        private final String id;
        private final String comp;
        private final Map<String, Object> state;
        private final Map<String, Object> props;
        private final Map<String, Object> live;

        public Island(String id, String comp, Map<String, Object> state, Map<String, Object> props, Map<String, Object> live) {
            this.id = id;
            this.comp = comp;
            this.state = state;
            this.props = props;
            this.live = live;
        }

        public String id() { return id; }
        public String comp() { return comp; }
        public Map<String, Object> state() { return state; }
        public Map<String, Object> props() { return props; }
        public Map<String, Object> live() { return live; }
    }

    private static final ThreadLocal<ComponentContext> CURRENT = new ThreadLocal<>();

    public static ComponentContext current() { return CURRENT.get(); }

    public static <T> T withContext(ComponentContext ctx, Supplier<T> action) {
        ComponentContext prev = CURRENT.get();
        CURRENT.set(ctx);
        try {
            return action.get();
        } finally {
            if (prev == null) CURRENT.remove();
            else CURRENT.set(prev);
        }
    }

    private int idSeq = 0;
    private final List<Island> islands = new ArrayList<>();
    private final Set<String> usedComps = new LinkedHashSet<>();
    private final Set<String> usedModules = new LinkedHashSet<>();
    private final Set<String> usedJv = new LinkedHashSet<>();
    private final ContextStore contextStore;
    private final LiveHub liveHub;
    private final Object user;
    private final long liveCursor;

    public ComponentContext(ContextStore contextStore, LiveHub liveHub, Object user) {
        this.contextStore = contextStore != null ? contextStore : new ContextStore();
        this.liveHub = liveHub != null ? liveHub : LiveHub.global();
        this.user = user;
        this.liveCursor = this.liveHub.cursor();
    }

    public ComponentContext() { this(null, null, null); }

    public String nextIslandId() { return "i" + (++idSeq); }
    public ContextStore contextStore() { return contextStore; }
    public LiveHub liveHub() { return liveHub; }
    /** The number of the newest live event when the page began, before any of its values was read: what changes from then on reaches it. */
    public long liveCursor() { return liveCursor; }
    public Object user() { return user; }

    public void registerIsland(String id, String comp, Map<String, Object> state,
                               Map<String, Object> props, Map<String, Object> live,
                               List<String> modules, List<String> jvHelpers) {
        usedComps.add(comp);
        if (modules != null) usedModules.addAll(modules);
        if (jvHelpers != null) usedJv.addAll(jvHelpers);
        islands.add(new Island(
            id, comp,
            state != null ? state : Collections.<String, Object>emptyMap(),
            props != null ? props : Collections.<String, Object>emptyMap(),
            live != null ? live : Collections.<String, Object>emptyMap()
        ));
    }

    public boolean hasIslands() { return !islands.isEmpty(); }
    public List<String> usedComponents() { return new ArrayList<>(usedComps); }
    public List<String> usedModules() { return new ArrayList<>(usedModules); }
    public List<String> usedJv() { return new ArrayList<>(usedJv); }
    public List<Island> islands() { return islands; }

    /**
     * JSON safe inside a <script type="application/json"> element: '<', '>', '&', U+2028 and U+2029 become \\uXXXX
     * escapes (identical value for JSON.parse), so no closing tag or "<!--" escape state can ever appear.
     */
    public static String jsonForScript(String json) {
        StringBuilder sb = new StringBuilder(json.length() + 16);
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            switch (c) {
                case '<': sb.append("\\u003c"); break;
                case '>': sb.append("\\u003e"); break;
                case '&': sb.append("\\u0026"); break;
                case '\u2028': sb.append("\\u2028"); break;
                case '\u2029': sb.append("\\u2029"); break;
                default: sb.append(c);
            }
        }
        return sb.toString();
    }

    public String renderStateScripts() {
        StringBuilder sb = new StringBuilder();
        for (Island isl : islands) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("state", isl.state());
            payload.put("props", isl.props());
            if (!isl.live().isEmpty()) payload.put("live", isl.live());
            String json = jsonForScript(LynJson.stringify(payload));
            sb.append("<script type=\"application/json\" data-pe-state=\"")
              .append(isl.id()).append("\">").append(json).append("</script>\n");
        }
        return sb.toString();
    }
}
