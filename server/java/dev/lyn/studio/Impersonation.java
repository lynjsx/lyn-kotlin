package dev.lyn.studio;

import dev.lyn.auth.LynAuth;
import dev.lyn.http.LynRequest;

import java.security.SecureRandom;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Studio's "sign in as": the developer's browser gets a cookie with a random token, and this process remembers which
 * user it stands for. LynApp honours it only while Studio is on. It ends with the process, with "Stop", and when the
 * app signs somebody in or out.
 */
public final class Impersonation {
    public static final String COOKIE = "lyn_impersonate";
    private static final int MAX = 50;
    private static final Pattern IN_COOKIE = Pattern.compile("(?:^|;\\s*)" + COOKIE + "=([0-9a-f]{32})(?:;|$)");
    private static final SecureRandom RNG = new SecureRandom();
    /** The newest last; the oldest is dropped when there are too many. */
    private static final Map<String, Map<String, Object>> USERS = new LinkedHashMap<>();

    private Impersonation() {}

    /** Puts the user this browser acts as into {@code req}, before the app's middleware runs. */
    public static void apply(LynRequest req) {
        String token = token(req);
        Map<String, Object> user = null;
        if (token != null) synchronized (USERS) { user = USERS.get(token); }
        if (user == null) return;
        req.impersonated = new LinkedHashMap<>(user);
        req.impersonator = req.user;
        req.user = req.impersonated;
    }

    /** Starts acting as {@code user}, or as nobody else when it is null, and returns the Set-Cookie value. */
    public static String set(LynRequest req, Map<String, Object> user) {
        end(req);
        String secure = req.secure ? "; Secure" : "";
        if (user == null) return COOKIE + "=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0" + secure;
        byte[] raw = new byte[16];
        RNG.nextBytes(raw);
        StringBuilder token = new StringBuilder();
        for (byte b : raw) token.append(String.format("%02x", b));
        Map<String, Object> kept = LynAuth.stripPassword(user);
        synchronized (USERS) {
            USERS.put(token.toString(), kept);
            while (USERS.size() > MAX) USERS.remove(USERS.keySet().iterator().next());
        }
        if (req.impersonated == null) req.impersonator = req.user;
        req.impersonated = new LinkedHashMap<>(kept);
        req.user = req.impersonated;
        return COOKIE + "=" + token + "; Path=/; HttpOnly; SameSite=Lax" + secure;
    }

    /** Forgets what the browser's cookie stood for, and gives the request its own user back. */
    public static void end(LynRequest req) {
        if (req == null) return;
        String token = token(req);
        if (token != null) synchronized (USERS) { USERS.remove(token); }
        if (req.impersonated == null) return;
        if (req.user == req.impersonated) req.user = req.impersonator;
        req.impersonated = null;
        req.impersonator = null;
    }

    /** The id of the user behind the impersonation: null for a visitor who wasn't signed in. */
    public static Object impersonatorId(LynRequest req) {
        if (req == null || req.impersonated == null || !(req.impersonator instanceof Map<?, ?>)) return null;
        return LynAuth.idOf((Map<?, ?>) req.impersonator);
    }

    private static String token(LynRequest req) {
        String cookie = req.header("cookie");
        if (cookie == null) return null;
        Matcher m = IN_COOKIE.matcher(cookie);
        return m.find() ? m.group(1) : null;
    }
}
