package dev.lyn.testing;

import dev.lyn.LynConfig;
import dev.lyn.http.*;
import dev.lyn.json.LynJson;
import dev.lyn.util.Java8;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

/**
 * In-process fluent HTTP, RPC, LiveHub, and multipart test harness for Lyn Kotlin apps (Java 8+).
 */
public final class LynAppTester {
    private final LynApp app;
    private Object actingUser;
    private final Map<String, String> defaultHeaders = new LinkedHashMap<>();
    private String remoteAddr = "127.0.0.1";

    public LynAppTester(LynApp app) {
        this.app = app;
    }

    public static LynAppTester fromDir(Path dir) {
        return new LynAppTester(LynApp.fromDir(dir));
    }

    public static LynAppTester of(LynConfig config) {
        return new LynAppTester(new LynApp(config));
    }

    public LynApp app() { return app; }

    public LynAppTester actingAs(Object user) {
        this.actingUser = user;
        return this;
    }

    public LynAppTester guest() {
        this.actingUser = null;
        return this;
    }

    public LynAppTester withHeader(String name, String value) {
        defaultHeaders.put(name, value);
        return this;
    }

    public LynAppTester fromIp(String ip) {
        this.remoteAddr = ip;
        return this;
    }

    public Result get(String pathAndQuery) {
        return request("GET", pathAndQuery, Collections.<String, String>emptyMap(), new byte[0]);
    }

    public Result get(String pathAndQuery, Map<String, String> headers) {
        return request("GET", pathAndQuery, headers, new byte[0]);
    }

    public Result post(String pathAndQuery, byte[] body, String contentType) {
        Map<String, String> h = new LinkedHashMap<>();
        if (contentType != null) h.put("Content-Type", contentType);
        return request("POST", pathAndQuery, h, body);
    }

    public Result postJson(String pathAndQuery, Object payload) {
        byte[] bytes = LynJson.stringify(payload).getBytes(StandardCharsets.UTF_8);
        return request("POST", pathAndQuery, Java8.mapOf("Content-Type", "application/json"), bytes);
    }

    /** Calls a server function the way the browser runtime does (JSON body + X-Lyn-Rpc header). */
    public Result rpc(String fn, Object... args) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("fn", fn);
        payload.put("args", Arrays.asList(args));
        return rpcRequest(payload);
    }

    public Result rpcBatch(List<Map<String, Object>> calls) {
        return rpcRequest(Java8.linkedMap("batch", calls));
    }

    private Result rpcRequest(Object payload) {
        byte[] bytes = LynJson.stringify(payload).getBytes(StandardCharsets.UTF_8);
        return request("POST", app.config().rpcPath,
            Java8.mapOf("Content-Type", "application/json", "X-Lyn-Rpc", "1"), bytes);
    }

    /** POSTs JSON to a Lyn Studio API the way the Studio UI does (X-Lyn-Studio header). */
    public Result studioPost(String pathAndQuery, Object payload) {
        byte[] bytes = LynJson.stringify(payload).getBytes(StandardCharsets.UTF_8);
        return request("POST", pathAndQuery, Java8.mapOf("Content-Type", "application/json", "X-Lyn-Studio", "1"), bytes);
    }

    public Result postMultipart(String pathAndQuery, Map<String, String> fields, String fileField,
                                String filename, String contentType, byte[] fileBytes) {
        String boundary = "----LynTestBoundary" + System.nanoTime();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            if (fields != null) {
                for (Map.Entry<String, String> e : fields.entrySet()) {
                    out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
                    out.write(("Content-Disposition: form-data; name=\"" + e.getKey() + "\"\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                    out.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                    out.write("\r\n".getBytes(StandardCharsets.UTF_8));
                }
            }
            out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(("Content-Disposition: form-data; name=\"" + fileField + "\"; filename=\"" + filename + "\"\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(("Content-Type: " + (contentType != null ? contentType : "application/octet-stream") + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(fileBytes);
            out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return request("POST", pathAndQuery,
            Java8.mapOf("Content-Type", "multipart/form-data; boundary=" + boundary), out.toByteArray());
    }

    public Result request(String method, String pathAndQuery, Map<String, String> extraHeaders, byte[] body) {
        String path = pathAndQuery;
        String query = "";
        int q = pathAndQuery.indexOf('?');
        if (q >= 0) {
            path = pathAndQuery.substring(0, q);
            query = pathAndQuery.substring(q + 1);
        }
        Map<String, String> hdrs = new LinkedHashMap<>(defaultHeaders);
        if (extraHeaders != null) hdrs.putAll(extraHeaders);

        LynRequest req = new LynRequest(method, path, query, hdrs, body, remoteAddr, actingUser);
        LynResponse res = app.handle(req);
        return new Result(res);
    }

    public static final class Result {
        private final LynResponse response;

        public Result(LynResponse response) {
            this.response = response;
        }

        public LynResponse response() { return response; }
        public int status() { return response.status; }
        public String body() { return response.bodyString(); }
        public String header(String name) { return response.header(name); }
        public Object json() { return LynJson.parse(body()); }

        @SuppressWarnings("unchecked")
        public Map<String, Object> jsonMap() {
            Object v = json();
            return v instanceof Map<?, ?> ? (Map<String, Object>) v : Collections.<String, Object>emptyMap();
        }

        public Result assertOk() {
            return assertStatus(200);
        }

        public Result assertStatus(int expected) {
            if (response.status != expected) {
                throw new AssertionError("Expected HTTP " + expected + " but got " + response.status + "\nBody: " + body());
            }
            return this;
        }

        public Result assertSee(String text) {
            if (!body().contains(text)) {
                throw new AssertionError("Expected response body to contain: " + text + "\nActual: " + body());
            }
            return this;
        }

        public Result assertDontSee(String text) {
            if (body().contains(text)) {
                throw new AssertionError("Expected response body NOT to contain: " + text);
            }
            return this;
        }

        public Result assertHeader(String name, String expectedSubstring) {
            String v = header(name);
            if (v == null || !v.contains(expectedSubstring)) {
                throw new AssertionError("Expected header " + name + " to contain '" + expectedSubstring + "', got: " + v);
            }
            return this;
        }

        public Result assertJsonPath(String dotPath, Object expected) {
            Object cur = json();
            for (String part : dotPath.split("\\.")) {
                if (cur instanceof Map<?, ?>) {
                    cur = ((Map<?, ?>) cur).get(part);
                } else if (cur instanceof List<?>) {
                    cur = ((List<?>) cur).get(Integer.parseInt(part));
                } else {
                    throw new AssertionError("Cannot traverse '" + part + "' in path '" + dotPath + "' (value=" + cur + ")");
                }
            }
            if (!Objects.equals(String.valueOf(expected), String.valueOf(cur))) {
                throw new AssertionError("JSON path '" + dotPath + "' expected '" + expected + "' but got '" + cur + "'");
            }
            return this;
        }
    }
}
