package dev.lyn.http;

import com.sun.net.httpserver.*;
import dev.lyn.json.LynJson;
import dev.lyn.util.Java8;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Zero-dependency HTTP/1.1 server powered by JDK's built-in com.sun.net.httpserver.HttpServer (Java 8+). */
public final class DevServer {
    /** Requests handled at once, slow clients included ({@code -Dlyn.http.threads}). */
    private static final int MAX_THREADS = Math.max(4, Integer.getInteger("lyn.http.threads", 200));
    private static final int MAX_HMR_CLIENTS = 64;
    private static final long HMR_POLL_MS = 150L;
    private static final long HMR_HEARTBEAT_MS = 15_000L;

    private final LynApp app;
    private final String host;
    private final int port;
    private final boolean quiet;
    private HttpServer server;
    private ExecutorService executor;
    private ExecutorService hmrExecutor;
    private volatile boolean running;
    private final Set<HttpExchange> activeSse = Collections.newSetFromMap(new ConcurrentHashMap<HttpExchange, Boolean>());

    public DevServer(LynApp app, String host, int port) {
        this(app, host, port, true);
    }

    public DevServer(LynApp app, String host, int port, boolean quiet) {
        this.app = app;
        this.host = host == null ? "127.0.0.1" : host;
        this.port = port;
        this.quiet = quiet;
    }

    public DevServer start() throws IOException {
        // Bound how long a client may take to send its request (slowloris); operators can override it.
        if (System.getProperty("sun.net.httpserver.maxReqTime") == null) {
            System.setProperty("sun.net.httpserver.maxReqTime", "30");
        }
        // And how long it may take to read the answer: without it a client that stops reading keeps its thread for good.
        if (System.getProperty("sun.net.httpserver.maxRspTime") == null) {
            System.setProperty("sun.net.httpserver.maxRspTime", "600");
        }
        server = HttpServer.create(new InetSocketAddress(host, port), 128);
        server.createContext("/", this::handleExchange);
        AtomicInteger seq = new AtomicInteger();
        // The JDK server reads each request (and writes each answer) on a pool thread, so a thread per CPU meant a
        // handful of slow clients could occupy all of them. Idle threads end after 30 s.
        ThreadPoolExecutor pool = new ThreadPoolExecutor(MAX_THREADS, MAX_THREADS, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "lyn-http-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        pool.allowCoreThreadTimeOut(true);
        executor = pool;
        AtomicInteger hmrSeq = new AtomicInteger();
        hmrExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "lyn-hmr-" + hmrSeq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        running = true;
        // Studio's lists of sent mail and task runs, for this process and those of queue:work and schedule:work
        if (app.config().studioEnabled() && !dev.lyn.studio.Activity.inTestRun()) {
            dev.lyn.studio.Activity.keepIn(app.config().cacheDir);
            dev.lyn.studio.Activity kept = new dev.lyn.studio.Activity(app.config().cacheDir);
            kept.renew();
            kept.prune();
        }
        server.setExecutor(executor);
        server.start();
        if (!quiet && !LynApp.isLoopback(this.host)) {
            if (app.config().dev) {
                System.out.println("WARNING: dev mode is listening on " + this.host + " (not loopback): use --prod for public deployments.");
            }
        }
        if (!quiet) {
            System.out.println("Lyn Kotlin dev server listening on " + baseUrl());
            System.out.println("Lyn Studio available at        " + localUrl() + "/_lyn/studio");
            if (app.adminPanel() != null) {
                System.out.println("Lyn Admin UI:                  " + localUrl() + app.adminPanel().prefix());
            }
        }
        return this;
    }

    public int actualPort() {
        return server != null ? server.getAddress().getPort() : port;
    }

    public String baseUrl() {
        return "http://" + host + ":" + actualPort();
    }

    /** Where Studio and the Admin Console are open to the developer: also when the server listens on every address. */
    public String localUrl() {
        return host.equals("0.0.0.0") || host.equals("::") || host.equals("[::]") ? "http://localhost:" + actualPort() : baseUrl();
    }

    public void stop() {
        running = false;
        for (HttpExchange ex : activeSse) {
            try { ex.close(); } catch (Exception ignored) {}
        }
        activeSse.clear();
        if (hmrExecutor != null) hmrExecutor.shutdownNow();
        if (server != null) server.stop(0);
        if (executor != null) executor.shutdownNow();
    }

    private void handleExchange(HttpExchange ex) throws IOException {
        boolean handedOff = false;
        try {
            Map<String, String> hdrs = new LinkedHashMap<>();
            for (Map.Entry<String, List<String>> e : ex.getRequestHeaders().entrySet()) {
                if (e.getValue() != null && !e.getValue().isEmpty()) {
                    String name = e.getKey().toLowerCase(Locale.ROOT);
                    hdrs.put(name, String.join(name.equals("cookie") ? "; " : ", ", e.getValue()));
                }
            }
            if (!hasClearLength(ex.getRequestHeaders())) {
                badRequest(ex, "Ambiguous request length");
                return;
            }
            java.net.URI target = ex.getRequestURI();
            // Absolute-form ("GET http://other/admin") is for proxies, and "//other/admin" must not route as "/admin"
            if (target.getScheme() != null) {
                badRequest(ex, "Bad request target");
                return;
            }
            String path = target.getRawAuthority() != null
                ? "//" + target.getAuthority() + (target.getPath() == null ? "" : target.getPath())
                : target.getPath();
            String qs = target.getRawQuery();
            long max = app.config().bodyLimitFor(path, ex.getRequestHeaders().getFirst("Content-Type"));
            String cl = ex.getRequestHeaders().getFirst("Content-Length");
            byte[] body;
            try {
                if (max > 0 && cl != null && Long.parseLong(cl.trim()) > max) throw new Java8.TooLargeException(max);
                body = Java8.readAllBytes(ex.getRequestBody(), max);
                // (newer JDKs say so themselves) The visitor went away in the middle: half a request is not the request
                if (cl != null && body.length < Long.parseLong(cl.trim())) throw new IOException("The request body ended early");
            } catch (Java8.TooLargeException | NumberFormatException tooLarge) {
                byte[] msg = "{\"ok\":false,\"error\":\"Request body too large\"}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                endConnection(ex);
                ex.sendResponseHeaders(tooLarge instanceof NumberFormatException ? 400 : 413, msg.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(msg); }
                return;
            }
            String ip = ex.getRemoteAddress() != null && ex.getRemoteAddress().getAddress() != null
                ? ex.getRemoteAddress().getAddress().getHostAddress() : null;

            LynRequest req = new LynRequest(ex.getRequestMethod(), path, qs, hdrs, body, ip, null);
            String accept = req.header("accept");
            if ("GET".equals(req.method) && "/_lyn/hmr".equals(req.path)
                && accept != null && accept.toLowerCase(Locale.ROOT).contains("text/event-stream")
                && app.hmrAllowed(req)
                && running && hmrExecutor != null && !hmrExecutor.isShutdown()
                && activeSse.size() < MAX_HMR_CLIENTS) {
                try {
                    hmrExecutor.execute(() -> streamHmr(ex));
                    handedOff = true;
                    return;
                } catch (RejectedExecutionException ignored) {
                    // Server stopping: fall back to standard response
                }
            }

            LynResponse res = app.handle(req);

            Headers outHdrs = ex.getResponseHeaders();
            for (Map.Entry<String, String> e : res.headers.entrySet()) outHdrs.set(e.getKey(), e.getValue());
            if (res.status == 304 || res.status == 204) {
                ex.sendResponseHeaders(res.status, -1);
            } else {
                ex.sendResponseHeaders(res.status, res.bodyBytes.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(res.bodyBytes);
                }
            }
        } finally {
            if (!handedOff) ex.close();
        }
    }

    /**
     * False when a proxy in front could disagree with the JDK about where this request ends (request smuggling):
     * Content-Length together with Transfer-Encoding, several lengths, or one that isn't plain digits.
     */
    private static boolean hasClearLength(Headers h) {
        List<String> lengths = h.get("Content-Length");
        List<String> codings = h.get("Transfer-Encoding");
        if (codings != null && (lengths != null || codings.size() != 1 || !codings.get(0).trim().equalsIgnoreCase("chunked"))) return false;
        if (lengths == null) return true;
        if (lengths.size() != 1) return false;
        String v = lengths.get(0).trim();
        if (v.isEmpty() || v.length() > 18) return false;
        for (int i = 0; i < v.length(); i++) if (v.charAt(i) < '0' || v.charAt(i) > '9') return false;
        return true;
    }

    /**
     * Closes the connection after this response: what follows a refused request must not be read as another one. The
     * header is enough on current JDKs. JDK 8's server sends it and then reads on, unless its own flag is set too.
     */
    private static void endConnection(HttpExchange ex) {
        ex.getResponseHeaders().set("Connection", "close");
        if (!System.getProperty("java.specification.version", "").startsWith("1.")) return;
        try {
            java.lang.reflect.Field impl = ex.getClass().getDeclaredField("impl");
            impl.setAccessible(true);
            Object exchange = impl.get(ex);
            java.lang.reflect.Field close = exchange.getClass().getDeclaredField("close");
            close.setAccessible(true);
            close.setBoolean(exchange, true);
        } catch (ReflectiveOperationException | RuntimeException otherServer) {
            // Not the JDK's own server: it has the header
        }
    }

    private static void badRequest(HttpExchange ex, String text) throws IOException {
        byte[] msg = text.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        endConnection(ex);
        ex.sendResponseHeaders(400, msg.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(msg); }
    }

    private void streamHmr(HttpExchange ex) {
        activeSse.add(ex);
        try {
            if (!running) return;
            Headers outHdrs = ex.getResponseHeaders();
            outHdrs.set("Content-Type", "text/event-stream; charset=utf-8");
            outHdrs.set("Cache-Control", "no-store");
            outHdrs.set("Connection", "keep-alive");
            outHdrs.set("X-Accel-Buffering", "no");
            outHdrs.set("X-Content-Type-Options", "nosniff");
            outHdrs.set("X-Frame-Options", "SAMEORIGIN");
            outHdrs.set("Referrer-Policy", "strict-origin-when-cross-origin");
            outHdrs.set("Cross-Origin-Opener-Policy", "same-origin");
            ex.sendResponseHeaders(200, 0);
            OutputStream os = ex.getResponseBody();

            Map<String, String> last = app.project().hmrFingerprint();
            writeSseEvent(os, last);
            long lastWrite = System.currentTimeMillis();

            while (running && !Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(HMR_POLL_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (!running) break;
                Map<String, String> cur = app.project().hmrFingerprint();
                if (!cur.equals(last)) {
                    last = cur;
                    writeSseEvent(os, cur);
                    lastWrite = System.currentTimeMillis();
                } else if (System.currentTimeMillis() - lastWrite >= HMR_HEARTBEAT_MS) {
                    os.write(": keepalive\n\n".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    lastWrite = System.currentTimeMillis();
                }
            }
        } catch (IOException ignored) {
            // Client disconnected or server shutting down
        } finally {
            activeSse.remove(ex);
            try { ex.close(); } catch (Exception ignored) {}
        }
    }

    private static void writeSseEvent(OutputStream os, Map<String, String> fp) throws IOException {
        String event = "data: " + LynJson.stringify(fp) + "\n\n";
        os.write(event.getBytes(StandardCharsets.UTF_8));
        os.flush();
    }
}
