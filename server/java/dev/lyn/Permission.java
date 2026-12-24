package dev.lyn;

import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares and optionally enforces a granular Permission Object on a Lyn Kotlin component,
 * page component, HTTP endpoint (@Route), or server function (RPC).
 *
 * Repeatable: multiple @Permission annotations may be stacked on the same method.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
@Repeatable(PermissionList.class)
public @interface Permission {
    /** Permission object key, e.g. "tasks.delete" or "tasks.edit|tasks.manage". */
    String value();

    /** Human-readable display label shown in /_lyn/admin Access Control. */
    String label() default "";

    /** Category / group name shown in /_lyn/admin Access Control. */
    String group() default "";

    /** Short explanation shown in /_lyn/admin Access Control. */
    String description() default "";

    /** Optional fallback HTML rendered when a component is denied. */
    String fallback() default "";

    /** Whether to automatically enforce access (set false to only register for discovery). */
    boolean enforce() default true;
}
