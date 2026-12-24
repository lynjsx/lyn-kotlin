package dev.lyn.runtime;

import java.util.*;

/** Semantic z-index layer stack manager matching Lyn PHP, Rails, Go & Perl (Java 8+). */
public final class ZIndex {
    private static final Map<String, Integer> LAYERS;
    static {
        Map<String, Integer> m = new LinkedHashMap<>();
        m.put("base", 0);
        m.put("dropdown", 1000);
        m.put("sticky", 1100);
        m.put("overlay", 1200);
        m.put("modal", 1300);
        m.put("popover", 1400);
        m.put("toast", 1500);
        m.put("tooltip", 1600);
        LAYERS = Collections.unmodifiableMap(m);
    }

    private static final ThreadLocal<Map<String, Integer>> COUNTERS = ThreadLocal.withInitial(HashMap::new);

    private ZIndex() {}

    public static void reset() { COUNTERS.get().clear(); }

    public static int layer(String name, int offset) {
        return LAYERS.getOrDefault(name == null ? "base" : name, 0) + offset;
    }

    public static int next(String name) {
        String key = name == null ? "modal" : name;
        Map<String, Integer> map = COUNTERS.get();
        int cur = map.getOrDefault(key, layer(key, 0));
        int nxt = cur + 1;
        map.put(key, nxt);
        return nxt;
    }

    public static void release(String name, int val) {
        String key = name == null ? "modal" : name;
        Map<String, Integer> map = COUNTERS.get();
        if (map.getOrDefault(key, -1) == val) {
            map.put(key, Math.max(layer(key, 0), val - 1));
        }
    }
}
