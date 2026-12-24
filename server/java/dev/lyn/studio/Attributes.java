package dev.lyn.studio;

import dev.lyn.AdminRegistry.AdminMeta;
import dev.lyn.LynProject.CompEntry;
import dev.lyn.LynProject.EndpointRoute;
import dev.lyn.compiler.Analyzer.AuthAnn;
import dev.lyn.compiler.Analyzer.Param;
import dev.lyn.compiler.Analyzer.PermissionAnn;
import dev.lyn.compiler.Analyzer.RateLimitAnn;
import dev.lyn.runtime.ServerRegistry;

import java.util.ArrayList;
import java.util.List;

/** The annotations of pages, endpoints and server functions as Studio and the Admin Console show them. */
public final class Attributes {
    private Attributes() {}

    public static List<String> of(CompEntry component) {
        if (component == null) return new ArrayList<>();
        return of(component.auth(), component.rateLimit(), component.middleware(), null, component.permissions());
    }

    public static List<String> of(EndpointRoute ep) { return of(ep.auth(), ep.rateLimit(), ep.middleware(), ep.admin(), ep.permissions()); }

    public static List<String> of(ServerRegistry.Entry fn) { return of(fn.auth(), fn.rateLimit(), fn.middleware(), fn.admin(), fn.permissions()); }

    public static List<String> of(AuthAnn auth, RateLimitAnn limit, List<String> middleware, AdminMeta admin, List<PermissionAnn> permissions) {
        List<String> out = new ArrayList<>();
        if (auth != null) out.add(auth.ability() == null || auth.ability().isEmpty() ? "@Auth" : "@Auth(\"" + auth.ability() + "\")");
        if (limit != null) out.add("@RateLimit(" + limit.max() + "/" + limit.perSeconds() + "s)");
        if (middleware != null) {
            for (String name : middleware) out.add(name.endsWith(".class") ? "@Middleware(" + name + ")" : "@Middleware(\"" + name + "\")");
        }
        if (admin != null && !admin.hidden) out.add("@Admin(" + admin.group + ":" + admin.type + ")");
        if (permissions != null) for (PermissionAnn p : permissions) out.add("@Permission(\"" + p.key() + "\")");
        return out;
    }

    /** Only signed-in visitors, or those with a permission, get through. */
    public static boolean isProtected(AuthAnn auth, List<PermissionAnn> permissions) {
        if (auth != null) return true;
        if (permissions != null) for (PermissionAnn p : permissions) if (p.enforce()) return true;
        return false;
    }

    /** {@code saveTask(title: String, priority: Int)}. */
    public static String signature(String name, List<Param> params) {
        StringBuilder out = new StringBuilder(name).append('(');
        for (Param p : params) {
            if (out.charAt(out.length() - 1) != '(') out.append(", ");
            out.append(p.name()).append(": ").append(p.type());
        }
        return out.append(')').toString();
    }
}
