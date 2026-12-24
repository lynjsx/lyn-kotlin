package dev.lyn;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks an HTTP endpoint (@Route), server function (RPC), or admin-only .lynk function for
 * discovery by the built-in `/_lyn/admin` console, with grouping and typed UI rendering.
 *
 * Example:
 * <pre>
 * &#64;Admin(group = "Users", type = Admin.TABLE, title = "All Users", columns = {"id", "name", "role"})
 * &#64;Route("/api/admin/users")
 * public Map&lt;String, Object&gt; listAdminUsers(String role = "") { ... }
 * </pre>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Admin {
    String TABLE = "table";
    String STATS = "stats";
    String FORM = "form";
    String ACTION = "action";
    String LOG = "log";
    String DETAIL = "detail";
    String CHART = "chart";
    String IMPORT = "import";
    String CUSTOM = "custom";

    String group() default "General";
    String type() default ACTION;
    String title() default "";
    String description() default "";
    String icon() default "";
    int order() default 100;
    int groupOrder() default Integer.MIN_VALUE;
    String ability() default "";
    Field[] fields() default {};
    String[] columns() default {};
    String confirm() default "";
    boolean danger() default false;
    /** Optional auto-load override: "" (auto default by type), "true", or "false". */
    String autoLoad() default "";
    String submitLabel() default "";
    boolean hidden() default false;

    /** Per-parameter UI override inside @Admin(fields = { @Admin.Field(...) }). */
    @Retention(RetentionPolicy.RUNTIME)
    @Target({})
    @interface Field {
        String name();
        String type() default "";
        String label() default "";
        /** Select options: either "value" or "value=Label". */
        String[] options() default {};
        String placeholder() default "";
        String help() default "";
        String defaultValue() default "";
        /** Optional required override: "" (infer), "true", or "false". */
        String required() default "";
        String min() default "";
        String max() default "";
        String step() default "";
        int rows() default 3;
    }
}
