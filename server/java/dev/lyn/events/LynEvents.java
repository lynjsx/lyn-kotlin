package dev.lyn.events;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** Zero-dependency synchronous Domain Event Bus (Java 8+). */
public final class LynEvents {
    private static final class Entry {
        final Consumer<Map<String, Object>> handler;
        final boolean once;
        Entry(Consumer<Map<String, Object>> handler, boolean once) { this.handler = handler; this.once = once; }
    }

    private static final Map<String, List<Entry>> LISTENERS = new ConcurrentHashMap<>();

    private LynEvents() {}

    public static void on(String event, Consumer<Map<String, Object>> handler) {
        LISTENERS.computeIfAbsent(event, k -> new CopyOnWriteArrayList<Entry>()).add(new Entry(handler, false));
    }

    public static void once(String event, Consumer<Map<String, Object>> handler) {
        LISTENERS.computeIfAbsent(event, k -> new CopyOnWriteArrayList<Entry>()).add(new Entry(handler, true));
    }

    public static void emit(String event, Map<String, Object> payload) {
        List<Entry> list = LISTENERS.get(event);
        if (list == null || list.isEmpty()) return;
        List<Entry> copy = new ArrayList<>(list);
        list.removeIf(e -> e.once);
        Map<String, Object> safe = payload != null ? payload : Collections.<String, Object>emptyMap();
        for (Entry e : copy) e.handler.accept(safe);
    }

    public static void reset() { LISTENERS.clear(); }
}
