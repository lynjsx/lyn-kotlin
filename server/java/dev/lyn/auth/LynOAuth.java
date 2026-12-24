package dev.lyn.auth;

import dev.lyn.LynErrors.HttpError;
import dev.lyn.http.LynRequest;
import dev.lyn.http.LynResponse;
import dev.lyn.json.LynJson;
import dev.lyn.util.Java8;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * OAuth 2.0 / OpenID sign-in with PKCE, start to finish, with no library: {@link Provider#redirect} sends the visitor
 * to the provider (state and code verifier kept in a signed, 10-minute cookie), {@link Provider#callback} checks the
 * state, exchanges the code for a token and fetches the profile.
 *
 * <pre>
 * static final LynOAuth.Provider GITHUB = LynOAuth.github(LynEnv.require("GITHUB_ID"), LynEnv.require("GITHUB_SECRET"),
 *     "https://app.example/auth/github/callback");
 * &#64;Route("/auth/github") public LynResponse github(LynRequest req) { return GITHUB.redirect(req); }
 * &#64;Route("/auth/github/callback") public LynResponse back(LynRequest req) {
 *     Map&lt;String, Object&gt; p = GITHUB.callback(req);       // id, email, name, avatar, raw
 *     LynDb.table("users").upsert(Java8.mapOf("github_id", p.get("id"), "name", p.get("name")), "github_id");
 *     Map&lt;String, Object&gt; user = LynDb.table("users").where("github_id", p.get("id")).select("id", "name").first();
 *     return LynAuth.startSession(LynResponse.redirect("/", 303), user, req);
 * }
 * </pre>
 * Sign in the app's own user: the profile's id is an account number at the provider.
 */
public final class LynOAuth {
    private LynOAuth() {}

    /** The cookie holding state and code verifier between redirect() and callback(). */
    public static final String STATE_COOKIE = "lyn_oauth";
    private static final String PURPOSE = "oauth-state";

    public static final class Provider {
        final String name, authorizeUrl, tokenUrl, userInfoUrl, scope, clientId, clientSecret, redirectUri;

        Provider(String name, String authorizeUrl, String tokenUrl, String userInfoUrl, String scope,
                 String clientId, String clientSecret, String redirectUri) {
            this.name = name;
            this.authorizeUrl = authorizeUrl;
            this.tokenUrl = tokenUrl;
            this.userInfoUrl = userInfoUrl;
            this.scope = scope;
            this.clientId = clientId;
            this.clientSecret = clientSecret;
            this.redirectUri = redirectUri;
        }

        public String name() { return name; }

        /** The same provider at other URLs (a self-hosted GitLab, or a local fake in tests). */
        public Provider withUrls(String authorizeUrl, String tokenUrl, String userInfoUrl) {
            return new Provider(name, authorizeUrl, tokenUrl, userInfoUrl, scope, clientId, clientSecret, redirectUri);
        }

        public Provider withScope(String scope) {
            return new Provider(name, authorizeUrl, tokenUrl, userInfoUrl, scope, clientId, clientSecret, redirectUri);
        }

        /** A 302 to the provider's sign-in page; sets the state cookie. */
        public LynResponse redirect(LynRequest req) {
            LynAuth.PkcePair pkce = LynAuth.pkcePair();
            byte[] b = new byte[16];
            new java.security.SecureRandom().nextBytes(b);
            String state = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
            String cookie = LynAuth.signToken(PURPOSE, Java8.linkedMap("p", name, "s", state, "v", pkce.verifier()), 600);
            LynResponse res = LynResponse.redirect(LynAuth.oauthAuthorizeUrl(authorizeUrl, clientId, redirectUri, scope, state, pkce.challenge()), 302);
            res.headers.put("Set-Cookie", LynAuth.sessionCookie(STATE_COOKIE, cookie, 600, req != null && req.secure));
            return res;
        }

        /**
         * Handles the provider's redirect back: checks state against the cookie, exchanges the code (with the PKCE
         * verifier and the client secret) and returns the profile: id, email, name, avatar, provider, raw. A
         * mismatch, a denial or a failed exchange is an HttpError (400 or 502). {@code email} is an address the provider
         * verified, else null; one it gave without verifying is {@code unverifiedEmail}: fine to show or prefill, never to
         * find an account by.
         */
        public Map<String, Object> callback(LynRequest req) {
            if (req.query("error") != null) throw new HttpError("Sign-in was cancelled at " + name, 400);
            String code = req.query("code"), state = req.query("state");
            Map<String, Object> saved = LynAuth.verifyToken(PURPOSE, cookie(req, STATE_COOKIE));
            if (code == null || state == null || saved == null || !name.equals(saved.get("p"))
                || !LynAuth.secureCompare(state, String.valueOf(saved.get("s")))) {
                throw new HttpError("Sign-in could not be verified (state mismatch or expired): start again", 400);
            }
            Map<String, String> form = new LinkedHashMap<>();
            form.put("grant_type", "authorization_code");
            form.put("code", code);
            form.put("redirect_uri", redirectUri);
            form.put("client_id", clientId);
            if (clientSecret != null) form.put("client_secret", clientSecret);
            form.put("code_verifier", String.valueOf(saved.get("v")));
            Map<String, Object> tok = http("POST", tokenUrl, null, formBody(form));
            Object access = tok.get("access_token");
            if (!(access instanceof String)) throw new HttpError(name + " gave no access token", 502);
            Map<String, Object> raw = http("GET", userInfoUrl, (String) access, null);
            if (name.equals("github") && raw.get("email") == null && userInfoUrl.endsWith("/user")) {
                raw = new LinkedHashMap<>(raw);
                raw.put("email", githubPrimaryEmail(userInfoUrl.substring(0, userInfoUrl.length() - 5) + "/user/emails", (String) access));
            }
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("provider", name);
            p.put("id", profileId(name, raw.get("sub") != null ? raw.get("sub") : raw.get("id")));
            Object email = first(raw, "email");
            // GitHub shows verified addresses only. Microsoft doesn't say whether somebody confirmed the address
            boolean verified = email != null && (name.equals("github")
                || (!name.equals("microsoft") && "true".equals(String.valueOf(first(raw, "email_verified", "verified")))));
            p.put("email", verified ? email : null);
            p.put("unverifiedEmail", verified ? null : email);
            p.put("name", first(raw, "name", "login", "username"));
            p.put("avatar", first(raw, "picture", "avatar_url"));
            p.put("raw", raw);
            return p;
        }
    }

    public static Provider github(String clientId, String clientSecret, String redirectUri) {
        return new Provider("github", "https://github.com/login/oauth/authorize", "https://github.com/login/oauth/access_token",
            "https://api.github.com/user", "read:user user:email", clientId, clientSecret, redirectUri);
    }

    public static Provider google(String clientId, String clientSecret, String redirectUri) {
        return new Provider("google", "https://accounts.google.com/o/oauth2/v2/auth", "https://oauth2.googleapis.com/token",
            "https://openidconnect.googleapis.com/v1/userinfo", "openid email profile", clientId, clientSecret, redirectUri);
    }

    public static Provider microsoft(String clientId, String clientSecret, String redirectUri) {
        return new Provider("microsoft", "https://login.microsoftonline.com/common/oauth2/v2.0/authorize",
            "https://login.microsoftonline.com/common/oauth2/v2.0/token", "https://graph.microsoft.com/oidc/userinfo",
            "openid email profile", clientId, clientSecret, redirectUri);
    }

    /** Any OAuth 2.0 / OpenID Connect provider. */
    public static Provider custom(String name, String authorizeUrl, String tokenUrl, String userInfoUrl, String scope,
                                  String clientId, String clientSecret, String redirectUri) {
        return new Provider(name, authorizeUrl, tokenUrl, userInfoUrl, scope, clientId, clientSecret, redirectUri);
    }

    /** The account's id as text. "false" or "{}" would be one id for everybody whose profile has no real one. */
    private static String profileId(String provider, Object id) {
        String text = id instanceof String ? (String) id : id instanceof Number ? dev.lyn.json.LynJson.stringify(id) : "";
        if (Java8.isBlank(text)) throw new HttpError(provider + " profile has no id", 502);
        return text;
    }

    private static Object first(Map<String, Object> m, String... keys) {
        for (String k : keys) if (m.get(k) != null && !String.valueOf(m.get(k)).isEmpty()) return m.get(k);
        return null;
    }

    private static String cookie(LynRequest req, String name) {
        String h = req.header("cookie");
        if (h == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?:^|;\\s*)" + name + "=([^;]+)").matcher(h);
        return m.find() ? m.group(1) : null;
    }

    private static String formBody(Map<String, String> form) {
        StringBuilder sb = new StringBuilder();
        try {
            for (Map.Entry<String, String> e : form.entrySet()) {
                if (sb.length() > 0) sb.append('&');
                sb.append(URLEncoder.encode(e.getKey(), "UTF-8")).append('=').append(URLEncoder.encode(e.getValue(), "UTF-8"));
            }
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
        return sb.toString();
    }

    private static String githubPrimaryEmail(String url, String token) {
        try {
            Object list = LynJson.parse(new String(request("GET", url, token, null), StandardCharsets.UTF_8));
            if (list instanceof List<?>) {
                for (Object o : (List<?>) list) {
                    if (o instanceof Map<?, ?> && Boolean.TRUE.equals(((Map<?, ?>) o).get("primary"))
                        && Boolean.TRUE.equals(((Map<?, ?>) o).get("verified"))) {
                        return String.valueOf(((Map<?, ?>) o).get("email"));
                    }
                }
            }
        } catch (RuntimeException ignored) {}
        return null;
    }

    private static Map<String, Object> http(String method, String url, String bearer, String form) {
        byte[] body = request(method, url, bearer, form);
        String text = new String(body, StandardCharsets.UTF_8).trim();
        try {
            return LynJson.parseObject(text);
        } catch (RuntimeException e) {
            // Some providers answer the token request form-encoded unless asked otherwise
            Map<String, Object> out = new LinkedHashMap<>();
            for (String pair : text.split("&")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                try {
                    out.put(java.net.URLDecoder.decode(pair.substring(0, eq), "UTF-8"), java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
                } catch (UnsupportedEncodingException ignored) {}
            }
            if (out.isEmpty()) throw new HttpError("Unreadable answer from the sign-in provider", 502);
            return out;
        }
    }

    private static byte[] request(String method, String url, String bearer, String form) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(10_000);
            c.setReadTimeout(20_000);
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod(method);
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("User-Agent", "lyn-kotlin");
            if (bearer != null) c.setRequestProperty("Authorization", "Bearer " + bearer);
            if (form != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                try (OutputStream os = c.getOutputStream()) { os.write(form.getBytes(StandardCharsets.UTF_8)); }
            }
            int status = c.getResponseCode();
            InputStream in = status >= 200 && status < 300 ? c.getInputStream() : c.getErrorStream();
            byte[] body = in == null ? new byte[0] : Java8.readAllBytes(in);
            if (status < 200 || status >= 300) throw new HttpError("The sign-in provider refused the request (HTTP " + status + ")", 502);
            return body;
        } catch (IOException e) {
            throw new HttpError("The sign-in provider could not be reached", 502);
        }
    }
}
