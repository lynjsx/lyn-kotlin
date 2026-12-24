package dev.lyn;

import dev.lyn.http.LynRequest;
import dev.lyn.util.Java8;

import java.util.*;

/**
 * Programmatic registration of Java handlers/lambdas for `/_lyn/admin`, plus shared `@Admin` type helpers.
 *
 * Example:
 * <pre>
 * AdminRegistry.register(
 *     AdminRegistry.item("flush_cache", (args, req) -> mapOf("flushed", args.get("prefix")))
 *         .group("Maintenance").type(Admin.ACTION).title("Flush Cache").danger(true)
 *         .param("prefix", "String", "all", false)
 * );
 * </pre>
 */
public final class AdminRegistry {
    public static final List<String> TYPES = Java8.listOf(
        Admin.TABLE, Admin.STATS, Admin.FORM, Admin.ACTION,
        Admin.LOG, Admin.DETAIL, Admin.CHART, Admin.IMPORT, Admin.CUSTOM
    );

    @FunctionalInterface
    public interface Handler {
        Object invoke(Map<String, Object> args, LynRequest request) throws Exception;
    }

    @FunctionalInterface
    public interface SimpleHandler {
        Object invoke(Map<String, Object> args) throws Exception;
    }

    public static final class ParamSpec {
        public final String name;
        public final String javaType;
        public final Object defaultValue;
        public final boolean required;
        public final boolean nullable;

        public ParamSpec(String name, String javaType, Object defaultValue, boolean required, boolean nullable) {
            this.name = name;
            this.javaType = javaType == null || javaType.isEmpty() ? "String" : javaType;
            this.defaultValue = defaultValue;
            this.required = required;
            this.nullable = nullable;
        }
    }

    public static final class AdminMeta implements java.io.Serializable {
        public final String group;
        public final String type;
        public final String title;
        public final String description;
        public final String icon;
        public final int order;
        public final Integer groupOrder;
        public final String ability;
        public final Map<String, Map<String, Object>> fields;
        public final List<String> columns;
        public final String confirm;
        public final boolean danger;
        public final Boolean autoLoad;
        public final String submitLabel;
        public final boolean hidden;

        public AdminMeta(String group, String type, String title, String description, String icon,
                         int order, Integer groupOrder, String ability,
                         Map<String, Map<String, Object>> fields, List<String> columns,
                         String confirm, boolean danger, Boolean autoLoad, String submitLabel, boolean hidden) {
            String cleanGroup = group == null ? "" : group.trim();
            this.group = cleanGroup.isEmpty() ? "General" : cleanGroup;
            this.type = validateType(type);
            this.title = title != null && !title.trim().isEmpty() ? title.trim() : null;
            this.description = description == null ? "" : description.trim();
            this.icon = icon == null ? "" : icon.trim();
            this.order = order;
            this.groupOrder = groupOrder;
            this.ability = ability != null && !ability.trim().isEmpty() ? ability.trim() : null;
            this.fields = fields != null ? fields : Collections.<String, Map<String, Object>>emptyMap();
            this.columns = columns != null ? columns : Collections.<String>emptyList();
            this.confirm = confirm != null && !confirm.trim().isEmpty() ? confirm.trim() : null;
            this.danger = danger;
            this.autoLoad = autoLoad;
            this.submitLabel = submitLabel != null && !submitLabel.trim().isEmpty() ? submitLabel.trim() : null;
            this.hidden = hidden;
        }

        public static String validateType(String type) {
            String norm = type == null ? Admin.ACTION : type.trim().toLowerCase(Locale.ROOT);
            if (!TYPES.contains(norm)) {
                throw new IllegalArgumentException(
                    "Invalid @Admin type '" + type + "'. Expected one of: " + String.join(", ", TYPES)
                );
            }
            return norm;
        }
    }

    public static final class RegisteredItem {
        private final String id;
        private final Handler handler;
        private final AdminMeta meta;
        private final List<ParamSpec> params;
        private final String source;

        public RegisteredItem(String id, Handler handler, AdminMeta meta, List<ParamSpec> params, String source) {
            this.id = id;
            this.handler = handler;
            this.meta = meta;
            this.params = params != null ? params : Collections.<ParamSpec>emptyList();
            this.source = source == null ? "" : source;
        }

        public String id() { return id; }
        public Handler handler() { return handler; }
        public AdminMeta meta() { return meta; }
        public List<ParamSpec> params() { return params; }
        public String source() { return source; }
    }

    public static final class ItemBuilder {
        private final String id;
        private final Handler handler;
        private String group = "General";
        private String type = Admin.ACTION;
        private String title;
        private String description = "";
        private String icon = "";
        private int order = 100;
        private Integer groupOrder;
        private String ability;
        private final Map<String, Map<String, Object>> fields = new LinkedHashMap<>();
        private final List<String> columns = new ArrayList<>();
        private String confirm;
        private boolean danger;
        private Boolean autoLoad;
        private String submitLabel;
        private final List<ParamSpec> params = new ArrayList<>();
        private String source = "";

        public ItemBuilder(String id, Handler handler) {
            String clean = id == null ? "" : id.trim();
            if (clean.isEmpty()) throw new IllegalArgumentException("Admin item id cannot be empty");
            if (handler == null) throw new IllegalArgumentException("Admin item handler cannot be null");
            this.id = clean;
            this.handler = handler;
        }

        public ItemBuilder group(String group) { this.group = group; return this; }
        public ItemBuilder type(String type) { this.type = AdminMeta.validateType(type); return this; }
        public ItemBuilder title(String title) { this.title = title; return this; }
        public ItemBuilder description(String description) { this.description = description; return this; }
        public ItemBuilder icon(String icon) { this.icon = icon; return this; }
        public ItemBuilder order(int order) { this.order = order; return this; }
        public ItemBuilder groupOrder(int groupOrder) { this.groupOrder = groupOrder; return this; }
        public ItemBuilder ability(String ability) { this.ability = ability; return this; }
        public ItemBuilder confirm(String confirm) { this.confirm = confirm; return this; }
        public ItemBuilder danger(boolean danger) { this.danger = danger; return this; }
        public ItemBuilder autoLoad(boolean autoLoad) { this.autoLoad = autoLoad; return this; }
        public ItemBuilder submitLabel(String submitLabel) { this.submitLabel = submitLabel; return this; }
        public ItemBuilder columns(String... cols) {
            this.columns.clear();
            if (cols != null) this.columns.addAll(Arrays.asList(cols));
            return this;
        }
        public ItemBuilder field(String name, Map<String, Object> spec) {
            if (name != null && spec != null) this.fields.put(name, new LinkedHashMap<>(spec));
            return this;
        }
        public ItemBuilder param(String name, String javaType, Object defaultValue, boolean required) {
            this.params.add(new ParamSpec(name, javaType, defaultValue, required, !required));
            return this;
        }
        public ItemBuilder source(String source) { this.source = source; return this; }

        public RegisteredItem build() {
            return new RegisteredItem(
                id,
                handler,
                new AdminMeta(group, type, title, description, icon, order, groupOrder, ability,
                    new LinkedHashMap<>(fields), new ArrayList<>(columns), confirm, danger, autoLoad, submitLabel, false),
                new ArrayList<>(params),
                source
            );
        }
    }

    private static final Map<String, RegisteredItem> REGISTERED = new LinkedHashMap<>();

    private AdminRegistry() {}

    public static ItemBuilder item(String id, Handler handler) {
        return new ItemBuilder(id, handler);
    }

    public static ItemBuilder item(String id, SimpleHandler handler) {
        return new ItemBuilder(id, (args, req) -> handler.invoke(args));
    }

    public static synchronized void register(ItemBuilder builder) {
        register(builder.build());
    }

    public static synchronized void register(RegisteredItem item) {
        if (item == null) throw new IllegalArgumentException("RegisteredItem cannot be null");
        REGISTERED.put(item.id(), item);
    }

    public static synchronized void register(String id, SimpleHandler handler, String group, String type, String title) {
        register(item(id, handler).group(group).type(type).title(title));
    }

    public static synchronized void register(String id, Handler handler, String group, String type, String title,
                                             String description, boolean danger, String confirm) {
        register(item(id, handler).group(group).type(type).title(title).description(description).danger(danger).confirm(confirm));
    }

    public static void group(String name, String icon, int order, String description) {
        AdminGroups.group(name, icon, order, description);
    }

    public static synchronized Map<String, RegisteredItem> registered() {
        return new LinkedHashMap<>(REGISTERED);
    }

    public static synchronized void reset() {
        REGISTERED.clear();
        AdminGroups.reset();
    }

    public static boolean defaultAutoLoad(String type) {
        return Admin.TABLE.equals(type) || Admin.STATS.equals(type) || Admin.LOG.equals(type)
            || Admin.DETAIL.equals(type) || Admin.CHART.equals(type);
    }
}
