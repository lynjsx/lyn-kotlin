package dev.lyn;

import java.util.*;

/**
 * Configures display metadata (icon, tab order, description) for group tabs in `/_lyn/admin`.
 *
 * Example:
 * <pre>
 * AdminGroups.group("Dashboard", "dashboard", 1, "Real-time KPIs and breakdowns");
 * AdminGroups.group("Users", "users", 2, "Manage accounts, roles, and CSV import");
 * </pre>
 */
public final class AdminGroups {
    public static final class GroupMeta {
        private final String name;
        private final String icon;
        private final int order;
        private final String description;

        public GroupMeta(String name, String icon, int order, String description) {
            this.name = name;
            this.icon = icon == null ? "" : icon;
            this.order = order;
            this.description = description == null ? "" : description;
        }

        public String name() { return name; }
        public String icon() { return icon; }
        public int order() { return order; }
        public String description() { return description; }
    }

    private static final Map<String, GroupMeta> GROUPS = new LinkedHashMap<>();

    private AdminGroups() {}

    public static synchronized void group(String name) {
        group(name, "", 100, "");
    }

    public static synchronized void group(String name, String icon, int order) {
        group(name, icon, order, "");
    }

    public static synchronized void group(String name, String icon, int order, String description) {
        String clean = name == null ? "" : name.trim();
        if (clean.isEmpty()) {
            throw new IllegalArgumentException("Admin group name cannot be empty");
        }
        GROUPS.put(clean.toLowerCase(Locale.ROOT), new GroupMeta(clean, icon, order, description));
    }

    public static synchronized Map<String, GroupMeta> groups() {
        return new LinkedHashMap<>(GROUPS);
    }

    public static synchronized void reset() {
        GROUPS.clear();
    }
}
