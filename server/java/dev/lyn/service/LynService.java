package dev.lyn.service;

import dev.lyn.auth.LynAuth;
import dev.lyn.json.LynJson;
import dev.lyn.util.Java8;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Microservices RPC mesh client with HMAC-SHA256 signing (`X-Lyn-Service-Sig`) over HttpURLConnection (Java 8+). */
public final class LynService {
    public static final class Target {
        private final String baseUrl, secret, rpcPath;
        public Target(String baseUrl, String secret, String rpcPath) {
            this.baseUrl = baseUrl; this.secret = secret; this.rpcPath = rpcPath;
        }
        public String baseUrl() { return baseUrl; }
        public String secret() { return secret; }
        public String rpcPath() { return rpcPath; }
    }

    private static final Map<String, Target> REGISTRY = new ConcurrentHashMap<>();

    private static final int TIMEOUT_MS = 10_000;

    private LynService() {}

    public static void registerService(String name, String baseUrl) {
        register(name, baseUrl, null, "/_lyn/rpc");
    }

    public static void register(String name, String baseUrl, String secret) {
        register(name, baseUrl, secret, "/_lyn/rpc");
    }

    public static void register(String name, String baseUrl, String secret, String rpcPath) {
        String sec = secret != null ? secret : serviceSecret();
        REGISTRY.put(name, new Target(baseUrl.replaceAll("/+$", ""), sec, rpcPath));
    }

    /** This node's mesh secret: LYN_SERVICE_SECRET from the process environment or a .env loaded by LynEnv. */
    public static String serviceSecret() {
        String s = dev.lyn.env.LynEnv.get("LYN_SERVICE_SECRET");
        return s == null || s.isEmpty() ? null : s;
    }

    public static Map<String, String> services() {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, Target> e : REGISTRY.entrySet()) out.put(e.getKey(), e.getValue().baseUrl());
        return out;
    }

    /** This node's own name in the mesh: LYN_SERVICE, or "app". */
    public static String selfName() {
        String s = dev.lyn.env.LynEnv.get("LYN_SERVICE");
        return s == null || s.trim().isEmpty() ? "app" : s.trim();
    }

    /** The registered services as Studio lists them, by name; never their secrets. */
    public static List<Map<String, Object>> describe() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, Target> e : new TreeMap<>(REGISTRY).entrySet()) {
            Target t = e.getValue();
            String url = t.baseUrl() + t.rpcPath();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", e.getKey());
            m.put("url", url);
            m.put("urls", Collections.singletonList(url));
            m.put("replicas", 1);
            m.put("prefixes", Collections.emptyList()); // functions name their service with @Service
            m.put("timeoutSeconds", TIMEOUT_MS / 1000);
            m.put("retries", 0);
            m.put("signed", t.secret() != null && !t.secret().isEmpty());
            out.add(m);
        }
        return out;
    }

    public static String sign(String body, String secret) {
        return LynAuth.hmacHex(body, secret);
    }

    public static boolean verifySignature(String body, String providedSig, String secret) {
        if (providedSig == null || secret == null || providedSig.isEmpty() || secret.isEmpty()) return false;
        return LynAuth.secureCompare(providedSig, sign(body, secret));
    }

    /** V2 signature: HMAC over "<unix-seconds>.<body>", so a captured request can't be replayed later. */
    public static String signV2(String timestamp, String body, String secret) {
        return LynAuth.hmacHex(timestamp + "." + body, secret);
    }

    /**
     * V3 signature: HMAC over "&lt;unix-seconds&gt;.&lt;METHOD&gt;.&lt;path&gt;.&lt;body&gt;", so a captured call can't be replayed later,
     * sent to another path, or re-sent with another method. The path is the receiver's RPC path (e.g. /_lyn/rpc),
     * so a proxy prefix in the caller's base URL doesn't change it.
     */
    public static String signV3(String timestamp, String method, String path, String body, String secret) {
        return LynAuth.hmacHex(timestamp + "." + method.toUpperCase(java.util.Locale.ROOT) + "." + path + "." + body, secret);
    }

    /** Accepted signatures until their timestamp leaves the window: a captured request can't be replayed. */
    private static final Map<String, Long> SEEN = new ConcurrentHashMap<>();
    private static final int MAX_SEEN = 100_000;

    /**
     * Verifies a service request on the receiving side: X-Lyn-Service-Sig-V3 over X-Lyn-Service-Ts, the method,
     * the path and the body, with the timestamp within {@code maxSkewSeconds} of now (e.g. 300), and each signature
     * accepted only once. (V2, which doesn't cover the method and path, is no longer accepted.)
     * Prefer this to {@link #verifySignature}.
     */
    public static boolean verifyRequest(dev.lyn.http.LynRequest req, String secret, long maxSkewSeconds) {
        if (req == null || secret == null || secret.isEmpty()) return false;
        if (req.serviceVerified != null) return req.serviceVerified;
        boolean ok = checkV2(req, secret, maxSkewSeconds);
        req.serviceVerified = ok;
        return ok;
    }

    private static boolean checkV2(dev.lyn.http.LynRequest req, String secret, long maxSkewSeconds) {
        String ts = req.header("x-lyn-service-ts");
        String sig = req.header("x-lyn-service-sig-v3");
        if (ts == null || sig == null) return false;
        long t;
        try { t = Long.parseLong(ts.trim()); } catch (NumberFormatException e) { return false; }
        long now = System.currentTimeMillis() / 1000L;
        long skew = Math.max(1, maxSkewSeconds);
        if (Math.abs(now - t) > skew) return false;
        if (!LynAuth.secureCompare(sig, signV3(ts.trim(), req.method, req.path, req.rawBody(), secret))) return false;
        if (SEEN.size() > MAX_SEEN) SEEN.values().removeIf(exp -> exp < now);
        if (SEEN.size() > MAX_SEEN) return false; // flooded with fresh valid signatures: refuse rather than forget
        if (SEEN.putIfAbsent(sig.toLowerCase(java.util.Locale.ROOT), t + skew) != null) return false;
        dev.lyn.cache.LynCache.Store store = dev.lyn.cache.LynCache.store();
        if (store == null || !store.shared()) return true;
        // Several nodes behind one address: the same request must not be replayed to another of them
        try {
            return store.add("lyn:nonce:" + sig.toLowerCase(java.util.Locale.ROOT), 1, (int) Math.min(Integer.MAX_VALUE, 2 * skew + 1));
        } catch (RuntimeException e) {
            System.err.println("[lyn] service call refused: the shared cache that remembers used signatures can't be reached: "
                + dev.lyn.util.LogText.line(e.getMessage()));
            return false;
        }
    }

    /** Largest answer accepted from another node (the limit it accepts from us is 1 MiB by default). */
    private static final long MAX_RESPONSE_BYTES = 10L * 1024 * 1024;

    public static boolean has(String name) { return REGISTRY.containsKey(name); }

    /** Whether this process is that service's own node (LYN_SERVICE, as `lynk serve --split` sets it). */
    public static boolean isLocal(String name) { return name != null && name.equals(dev.lyn.env.LynEnv.get("LYN_SERVICE")); }

    /** A @Service function's RPC is sent on when the service has an address and this isn't its node. */
    public static boolean isRemote(String name) { return name != null && has(name) && !isLocal(name); }

    public static Object call(String serviceName, String fnName, List<Object> args) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("fn", fnName);
        payload.put("args", args != null ? args : Collections.emptyList());
        Java8.HttpResult res = send(serviceName, payload);
        Map<String, Object> parsed = answer(serviceName, res);
        if (failed(res, parsed)) {
            throw new RuntimeException(parsed.get("error") != null ? String.valueOf(parsed.get("error")) : "Service RPC failed (HTTP " + res.status + ")");
        }
        return parsed.get("result");
    }

    /**
     * Runs a visitor's RPC of a @Service function on its node: args as the browser sent them (a list, or an object of
     * named arguments), and the signed-in user when it is a map, inside the signed body. What the function refuses
     * (HttpError, ValidationError) is thrown here as it was there; any other failure is an unexpected error.
     */
    @SuppressWarnings("unchecked")
    public static Object forward(String serviceName, String fnName, Object args, Object user) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("fn", fnName);
        payload.put("args", args != null ? args : Collections.emptyList());
        payload.put("forwarded", true); // the node skips rate limits and middleware: they ran here, for the visitor
        if (user instanceof Map<?, ?>) payload.put("user", user);
        Java8.HttpResult res = send(serviceName, payload);
        Map<String, Object> parsed = answer(serviceName, res);
        if (!failed(res, parsed)) return parsed.get("result");
        // HttpURLConnection gives no body with a 401
        String msg = parsed.get("error") != null ? String.valueOf(parsed.get("error")) : res.status == 401 ? "Authentication required" : "HTTP " + res.status;
        boolean refused = false;
        for (String h : res.headers.keySet()) refused |= REFUSED_HEADER.equalsIgnoreCase(h);
        if (refused) throw new IllegalStateException("Service '" + serviceName + "' refused the signature of " + fnName
            + "(): both nodes need the same LYN_SERVICE_SECRET and clocks within 5 minutes");
        if (parsed.get("errors") instanceof Map<?, ?>) throw new dev.lyn.LynErrors.ValidationError(msg, (Map<String, Object>) parsed.get("errors"));
        if (res.status >= 400 && res.status < 500) throw new dev.lyn.LynErrors.HttpError(msg, res.status);
        throw new IllegalStateException("Service '" + serviceName + "' failed on " + fnName + "(): " + msg);
    }

    /** What a node answered. Something that isn't JSON is the mesh's fault, never the visitor's. */
    private static Map<String, Object> answer(String serviceName, Java8.HttpResult res) {
        try {
            return LynJson.parseObject(res.bodyString());
        } catch (RuntimeException notJson) {
            throw new IllegalStateException("Service '" + serviceName + "' answered HTTP " + res.status + " without JSON", notJson);
        }
    }

    /** On a node's 401 for a call it can't verify: this mesh's problem, never the visitor's. */
    public static final String REFUSED_HEADER = "X-Lyn-Service-Refused";

    private static boolean failed(Java8.HttpResult res, Map<String, Object> parsed) {
        return res.status < 200 || res.status >= 300 || Boolean.FALSE.equals(parsed.get("ok"));
    }

    private static final java.security.SecureRandom NONCES = new java.security.SecureRandom();

    private static Java8.HttpResult send(String serviceName, Map<String, Object> payload) {
        Target t = REGISTRY.get(serviceName);
        if (t == null) throw new IllegalArgumentException("Unknown Lyn service '" + serviceName + "'");
        // Each signature is accepted once, and the time in it is in seconds: without this, the same call made twice within
        // a second would be refused as a replay
        byte[] nonce = new byte[16];
        NONCES.nextBytes(nonce);
        payload.put("nonce", java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(nonce));
        String body = LynJson.stringify(payload);

        Map<String, String> hdrs = new LinkedHashMap<>();
        hdrs.put("Content-Type", "application/json");
        hdrs.put("Accept", "application/json");
        hdrs.put("X-Lyn-Rpc", "1");
        if (t.secret() != null && !t.secret().isEmpty()) {
            String ts = String.valueOf(System.currentTimeMillis() / 1000L);
            hdrs.put("X-Lyn-Service-Sig", sign(body, t.secret())); // legacy, body-only (other Lyn ports)
            hdrs.put("X-Lyn-Service-Ts", ts);
            hdrs.put("X-Lyn-Service-Sig-V2", signV2(ts, body, t.secret())); // older lyn-kotlin receivers
            hdrs.put("X-Lyn-Service-Sig-V3", signV3(ts, "POST", t.rpcPath(), body, t.secret()));
        }

        try {
            return Java8.httpRequest("POST", t.baseUrl() + t.rpcPath(), hdrs, body.getBytes(StandardCharsets.UTF_8), TIMEOUT_MS, MAX_RESPONSE_BYTES);
        } catch (RuntimeException re) { throw re; }
        catch (Exception e) { throw new RuntimeException(e); }
    }

    public static void reset() { REGISTRY.clear(); SEEN.clear(); }
}
