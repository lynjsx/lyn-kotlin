package dev.lyn.runtime;

import java.util.*;

public final class ContextStore {
    private final Map<String, Object> values = new LinkedHashMap<>();
    private final Map<String, Object> resolved = new HashMap<>();

    /** LynContext.define(...) values computed for this request (server only, never sent to browsers). */
    public Map<String, Object> resolved() { return resolved; }

    public Object get(String key, Object def) {
        return values.containsKey(key) ? values.get(key) : def;
    }

    public Object set(String key, Object value) {
        values.put(key, value);
        return value;
    }

    public boolean has(String key) { return values.containsKey(key); }
    public Map<String, Object> all() { return new LinkedHashMap<>(values); }
}
