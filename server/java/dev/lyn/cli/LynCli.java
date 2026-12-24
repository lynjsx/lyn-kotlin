package dev.lyn.cli;

import dev.lyn.compiler.SourceFile;
import dev.lyn.*;
import dev.lyn.LynProject.*;
import dev.lyn.compiler.FileCompiler;
import dev.lyn.db.LynDb;
import dev.lyn.http.*;
import dev.lyn.json.LynJson;
import dev.lyn.queue.LynQueue;
import dev.lyn.runtime.ServerRegistry;
import dev.lyn.studio.Activity;
import dev.lyn.schedule.LynSchedule;
import dev.lyn.service.LynService;
import dev.lyn.ui.CrudScaffold;
import dev.lyn.ui.RemoteRegistry;
import dev.lyn.ui.UiKit;
import dev.lyn.util.Java8;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/**
 * Full-stack Lyn Kotlin CLI (`lynj`) supporting Java 8 through latest JDK.
 */
public final class LynCli {
    public static void main(String[] args) {
        int code = run(args, System.out, System.err);
        if (code != 0) System.exit(code);
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        if (args == null || args.length == 0) {
            printHelp(out);
            return 0;
        }
        String cmd = args[0];
        String[] rest = Arrays.copyOfRange(args, 1, args.length);
        try {
            if ("help".equals(cmd) || "-h".equals(cmd) || "--help".equals(cmd)) { printHelp(out); return 0; }
            if ("version".equals(cmd) || "-v".equals(cmd) || "--version".equals(cmd)) {
                out.println("lyn-kotlin " + LynConfig.VERSION + " (Java " + System.getProperty("java.version") + ")");
                return 0;
            }
            if ("serve".equals(cmd) || "dev".equals(cmd)) return cmdServe(rest, out, err);
            if ("check".equals(cmd)) return cmdCheck(rest, out, err);
            if ("list".equals(cmd) || "routes".equals(cmd)) return cmdList(rest, out, err);
            if ("cache".equals(cmd)) return cmdCache(rest, out, err);
            if ("clear".equals(cmd)) return cmdClear(rest, out, err);
            if ("queue:work".equals(cmd)) return cmdQueueWork(rest, out, err);
            if ("schedule:run".equals(cmd)) return cmdScheduleRun(rest, out, err);
            if ("schedule:work".equals(cmd)) return cmdScheduleWork(rest, out, err);
            if ("split:plan".equals(cmd)) return cmdSplitPlan(rest, out, err);
            if ("migrate".equals(cmd) || cmd.startsWith("migrate:")) return cmdMigrate(cmd, rest, out, err);
            if ("ui:list".equals(cmd)) return cmdUiList(rest, out, err);
            if ("ui:add".equals(cmd)) return cmdUiAdd(rest, out, err);
            if ("ui:crud".equals(cmd)) return cmdUiCrud(rest, out, err);
            if ("ui:export".equals(cmd)) return cmdUiExport(rest, out, err);
            if ("ui:install".equals(cmd)) return cmdUiInstall(rest, out, err);
            
            err.println("Unknown command: " + cmd);
            printHelp(err);
            return 1;
        } catch (Throwable ex) {
            err.println("Error: " + reason(ex));
            return 1;
        }
    }

    /** What went wrong in words: a file system error's own message is only the path. */
    private static String reason(Throwable ex) {
        if (ex instanceof java.nio.file.AccessDeniedException) return "no permission to write " + ex.getMessage();
        if (ex instanceof java.nio.file.FileAlreadyExistsException) return ex.getMessage() + " is a file, not a folder";
        if (ex instanceof java.nio.file.NoSuchFileException) return "no such file: " + ex.getMessage();
        return ex.getMessage() != null ? ex.getMessage() : ex.toString();
    }

    /** lynk migrate | migrate:rollback [--step=N] | migrate:status, each [dir] [--connection=name]. */
    static int cmdMigrate(String cmd, String[] args, PrintStream out, PrintStream err) {
        Path dir = Paths.get(".");
        String conn = "default";
        int step = 1;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.equals("--step") && i + 1 < args.length) a = "--step=" + args[++i];
            if (a.equals("--connection") && i + 1 < args.length) a = "--connection=" + args[++i];
            if (a.startsWith("--step=")) step = Integer.parseInt(a.substring(7));
            else if (a.startsWith("--connection=")) conn = a.substring(13);
            else if (!a.startsWith("-")) dir = Paths.get(a);
        }
        if (!"migrate".equals(cmd) && !"migrate:rollback".equals(cmd) && !"migrate:status".equals(cmd)) {
            err.println("Unknown command " + cmd + ": migrate, migrate:rollback or migrate:status");
            return 1;
        }
        if (step < 1) { err.println("--step takes a number from 1"); return 1; }
        LynApp app = loadApp(dir, err);
        if (app == null) return 1;
        if (!LynDb.hasConnection(conn)) {
            err.println("No database connection '" + conn + "': set \"database\" in lyn.json, or call LynDb.connect(...) or LynDb.register(...) in app/AppSetup.kt");
            return 1;
        }
        Map<String, LynDb.Migration> all = app.project().migrations();
        String where = app.project().displayPath(app.config().migrationsDir);
        LynDb.Migrator migrator = new LynDb.Migrator(LynDb.connection(conn));
        if ("migrate:status".equals(cmd)) {
            Map<String, String> done = migrator.applied();
            Set<String> names = new TreeSet<>(all.keySet());
            names.addAll(done.keySet());
            for (String n : names) out.println((done.containsKey(n) ? "applied  " : "pending  ") + n + (all.containsKey(n) ? "" : "  (no class in " + where + "/)"));
            if (names.isEmpty()) out.println("No migrations in " + where + "/ (lynk make:migration create_notes writes one)");
            return 0;
        }
        boolean back = "migrate:rollback".equals(cmd);
        List<String> ran = back ? migrator.rollback(all, step) : migrator.migrate(all);
        for (String n : ran) out.println((back ? "Rolled back " : "Migrated ") + n);
        if (ran.isEmpty()) out.println(back ? "Nothing to roll back" : "Nothing to migrate");
        return 0;
    }

    private static int portNumber(String text, String from) {
        int port = -1;
        try { port = Integer.parseInt(text.trim()); } catch (NumberFormatException notANumber) { /* below */ }
        if (port < 0 || port > 65535) throw new IllegalArgumentException(from + ": '" + text + "' is not a port (a number up to 65535)");
        return port;
    }

    private static int cmdServe(String[] args, PrintStream out, PrintStream err) throws Exception {
        Path dir = Paths.get(".");
        String host = null;
        int port = -1;
        boolean forceProd = false;
        boolean serviceOnly = false;
        boolean noWorker = false;
        String splitSpec = null;
        int splitPort = 0;

        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.equals("--port") && i + 1 < args.length) port = portNumber(args[++i], "--port");
            else if (a.startsWith("--port=")) port = portNumber(a.substring(7), "--port");
            else if (a.equals("--host") && i + 1 < args.length) host = args[++i];
            else if (a.startsWith("--host=")) host = a.substring(7);
            else if (a.equals("--prod")) forceProd = true;
            else if (a.equals("--service")) serviceOnly = true;
            else if (a.equals("--no-worker")) noWorker = true;
            else if (a.equals("--split")) {
                boolean spec = i + 1 < args.length && !args[i + 1].startsWith("-") && (args[i + 1].contains("=") || !Files.isDirectory(Paths.get(args[i + 1])));
                splitSpec = spec ? args[++i] : "*";
            }
            else if (a.startsWith("--split-port=")) splitPort = portNumber(a.substring(13), "--split-port");
            else if (a.startsWith("--split=")) splitSpec = a.substring(8);
            else if (!a.startsWith("-")) dir = Paths.get(a);
        }

        if (forceProd) LynConfig.markProduction(); // before load(): --prod means production everywhere (secrets, Studio)
        LynConfig cfg = LynConfig.load(dir);
        if (port < 0) port = portNumber(String.valueOf(cfg.port), "lyn.json \"port\"");
        if (host == null) host = cfg.host;
        if (forceProd) {
            cfg.dev = false;
            cfg.studio = false; // Studio is a development tool: never served by --prod
            if (!dev.lyn.auth.LynAuth.hasSecret()) {
                err.println("WARNING: neither APP_KEY nor LYN_APP_SECRET is set: signing or reading sessions will fail in production.");
            }
        }
        if (serviceOnly) cfg.serviceOnly = true;
        if (cfg.serviceOnly && LynService.serviceSecret() == null) {
            err.println("A service node (--service / \"service_only\": true) needs LYN_SERVICE_SECRET to verify callers.");
            return 1;
        }

        LynApp app = new LynApp(cfg);
        // --split=billing=http://...: a service that runs elsewhere. --split=billing, or --split alone (every @Service of
        // the app): started here as child `lynk serve --service` processes, stopped with this one
        final List<Process> children = Collections.synchronizedList(new ArrayList<Process>());
        if (splitSpec != null && !Java8.isBlank(splitSpec)) {
            Set<String> start = new LinkedHashSet<>();
            for (String entry : splitSpec.split(",")) {
                entry = entry.trim();
                int eq = entry.indexOf('=');
                if (eq > 0) LynService.registerService(entry.substring(0, eq).trim(), entry.substring(eq + 1).trim());
                else if (entry.equals("*")) start.addAll(servicesOf(app.project()).keySet());
                else if (!entry.isEmpty()) start.add(entry);
            }
            for (String name : start) {
                if (!servicesOf(app.project()).containsKey(name)) {
                    err.println("--split: no function has @Service(\"" + name + "\"). Services here: " + servicesOf(app.project()).keySet());
                    return 1;
                }
            }
            if (!start.isEmpty()) {
                Thread stop = new Thread(() -> stopAll(children));
                Runtime.getRuntime().addShutdownHook(stop); // also when this process is stopped while they start
                try {
                    startServices(cfg, start, splitPort, forceProd, children, out, err);
                } catch (Exception e) {
                    stopAll(children);
                    err.println("Could not start the split services: " + e.getMessage());
                    return 1;
                }
            } else if (splitSpec.equals("*")) {
                out.println("  --split: the app has no @Service(\"...\") functions, running as one process");
            }
            out.println("  Split services: " + LynService.services());
        }
        if ("1".equals(System.getenv("LYN_SPLIT_CHILD"))) exitWithParent();

        DevServer server = new DevServer(app, host, port, true);
        String other = otherServer(host, port);
        if (other != null) err.println(other);
        try {
            server.start();
        } catch (IOException | RuntimeException e) {
            stopAll(children);
            if (!(e instanceof java.net.BindException)) throw e;
            err.println("Can't listen on " + host + ":" + port + " (" + e.getMessage() + "): another program may have it."
                + " Use --port=" + (port < 65535 ? port + 1 : 8080) + ", or \"port\" in lyn.json.");
            return 1;
        }
        out.println("Lyn Kotlin " + LynConfig.VERSION + " serving " + cfg.root + " (Java " + System.getProperty("java.version") + ")");
        out.println("  App:    " + server.baseUrl() + "/");
        if (cfg.studioEnabled()) {
            out.println("  Studio:        " + server.localUrl() + "/_lyn/studio" + (cfg.studioRemote ? "" : " (loopback clients only)"));
        }
        if (app.adminPanel() != null) {
            out.println("  Lyn Admin UI:  " + server.localUrl() + app.adminPanel().prefix());
        }
        if (cfg.hmrEnabled()) {
            out.println("  HMR:           " + server.baseUrl() + "/_lyn/hmr (SSE push + poll fallback)");
        }
        if (cfg.dev && !LynApp.isLoopback(host)) {
            err.println("WARNING: dev mode (hot reload, Studio, detailed errors) on non-loopback host " + host + "; use --prod to deploy.");
        }
        out.println("  Health: " + server.baseUrl() + "/_lyn/health");
        Thread worker = null;
        if (cfg.queueWorker && !noWorker) {
            worker = startQueueWorker(500, err);
            out.println("  Queue:  worker running in this process (" + (LynQueue.manager().storageDir() != null
                ? LynQueue.manager().storageDir() : "in memory") + "; --no-worker to leave it to lynk queue:work)");
        }

        final Thread workerThread = worker;
        Thread hook = new Thread(() -> {
            if (workerThread != null) workerThread.interrupt();
            server.stop();
            stopAll(children);
        });
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            Thread.currentThread().join();
        } catch (InterruptedException stop) {
            // Embedded use (tests, tools): interrupting the thread that runs serve stops the server and its worker
            hook.run();
            try { Runtime.getRuntime().removeShutdownHook(hook); } catch (IllegalStateException ignored) {}
        }
        return 0;
    }

    /** The app's @Service functions per service name. */
    static Map<String, List<String>> servicesOf(LynProject proj) {
        Map<String, List<String>> out = new TreeMap<>();
        for (ServerRegistry.Entry e : proj.serverRegistry().all()) {
            if (e.service() != null) out.computeIfAbsent(e.service(), k -> new ArrayList<>()).add(e.name());
        }
        return out;
    }

    /** lynk split:plan [dir] [--json]: which functions --split moves to which process. */
    private static int cmdSplitPlan(String[] args, PrintStream out, PrintStream err) {
        Path dir = Paths.get(".");
        boolean json = false;
        for (String a : args) {
            if (a.equals("--json")) json = true;
            else if (!a.startsWith("-")) dir = Paths.get(a);
        }
        LynProject proj = LynProject.fromDir(dir);
        Map<String, List<String>> plan = servicesOf(proj);
        if (json) {
            out.println(LynJson.stringify(Java8.linkedMap("services", plan)));
            return 0;
        }
        if (plan.isEmpty()) out.println("No @Service(\"...\") functions: everything runs in one process");
        for (Map.Entry<String, List<String>> e : plan.entrySet()) {
            out.println(e.getKey() + ":");
            for (String fn : e.getValue()) {
                out.println("  " + fn + "()" + (proj.serverRegistry().get(fn).browser() ? "" : "  (LynService.call only)"));
            }
        }
        if (!plan.isEmpty()) out.println("Start them all with lynk serve " + dir + " --split");
        return 0;
    }

    /**
     * Starts `lynk serve --service` for each service on 127.0.0.1 (ports from basePort up, or free ones), gives them
     * each other's address and a shared LYN_SERVICE_SECRET (made up when unset), and registers them with LynService
     * once they answer.
     */
    private static void startServices(LynConfig cfg, Set<String> names, int basePort, boolean prod, List<Process> children,
                                      PrintStream out, PrintStream err) throws Exception {
        String secret = LynService.serviceSecret();
        if (secret == null) {
            byte[] b = new byte[32];
            new java.security.SecureRandom().nextBytes(b);
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format("%02x", x));
            secret = sb.toString();
        }
        Map<String, String> urls = new LinkedHashMap<>();
        int next = basePort;
        for (String name : names) {
            int port = next > 0 ? next++ : 0;
            if (port == 0) {
                try (java.net.ServerSocket s = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) { port = s.getLocalPort(); }
            }
            urls.put(name, "http://127.0.0.1:" + port);
        }
        Map<String, Process> byName = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : urls.entrySet()) {
            List<String> cmd = new ArrayList<>(Arrays.asList(
                Paths.get(System.getProperty("java.home"), "bin", "java").toString(), "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"),
                "-cp", System.getProperty("java.class.path"), "dev.lyn.kotlin.cli.MainKt", "serve", cfg.root.toString(), "--service", "--no-worker", "--host", "127.0.0.1",
                "--port", e.getValue().substring(e.getValue().lastIndexOf(':') + 1)));
            if (prod) cmd.add("--prod");
            List<String> others = new ArrayList<>();
            for (Map.Entry<String, String> o : urls.entrySet()) if (!o.getKey().equals(e.getKey())) others.add(o.getKey() + "=" + o.getValue());
            if (!others.isEmpty()) cmd.add("--split=" + String.join(",", others));
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
            pb.environment().put("LYN_SERVICE", e.getKey());
            pb.environment().put("LYN_SERVICE_SECRET", secret);
            pb.environment().put("LYN_SPLIT_CHILD", "1"); // its stdin closes when this process ends, however it ends
            Process p = pb.start();
            children.add(p);
            byName.put(e.getKey(), p);
            Thread log = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                    for (String line; (line = r.readLine()) != null; ) out.println("[" + e.getKey() + "] " + line);
                } catch (IOException closed) { /* the process ended */ }
            }, "lyn-service-" + e.getKey());
            log.setDaemon(true);
            log.start();
        }
        for (Map.Entry<String, String> e : urls.entrySet()) {
            waitUntilUp(e.getValue(), byName.get(e.getKey()));
            LynService.register(e.getKey(), e.getValue(), secret);
            out.println("  Service " + e.getKey() + " -> " + e.getValue());
        }
    }

    private static void waitUntilUp(String url, Process p) throws Exception {
        long until = System.currentTimeMillis() + 120_000L;
        while (System.currentTimeMillis() < until) {
            if (!p.isAlive()) throw new IllegalStateException("the service process at " + url + " exited (" + p.exitValue() + ")");
            try {
                if (Java8.httpRequest("GET", url + "/_lyn/health", Collections.<String, String>emptyMap(), null, 2000, 64 * 1024).status < 500) return;
            } catch (IOException | RuntimeException notYet) { /* still starting */ }
            Thread.sleep(150);
        }
        throw new IllegalStateException("the service at " + url + " did not answer within 120 s");
    }

    private static void stopAll(List<Process> children) {
        synchronized (children) {
            for (Process p : children) p.destroy();
            children.clear();
        }
    }

    /**
     * What to say when another program answers at this port of this computer already. One that listens on all addresses
     * (0.0.0.0) isn't in the way of a server on 127.0.0.1 on macOS and Windows, nor is one on ::1, but "localhost" may lead to it.
     */
    public static String otherServer(String host, int port) {
        if (port <= 0 || !LynApp.isLoopback(host)) return null;
        for (String address : new String[] { "127.0.0.1", "::1" }) {
            try (java.net.Socket s = new java.net.Socket()) {
                s.connect(new java.net.InetSocketAddress(address, port), 300);
                return "WARNING: another program answers at port " + port + " already, and http://localhost:" + port + " may lead to it. Use another --port.";
            } catch (IOException nobodyThere) { /* as it should be */ }
        }
        return null;
    }

    /** A --split child ends with the process that started it, even when that one was killed: its stdin closes. */
    private static void exitWithParent() {
        Thread t = new Thread(() -> {
            try { while (System.in.read() >= 0) { /* nothing is sent */ } } catch (IOException gone) { /* same */ }
            System.exit(0);
        }, "lyn-split-parent");
        t.setDaemon(true);
        t.start();
    }

    private static int cmdCheck(String[] args, PrintStream out, PrintStream err) {
        Path dir = Paths.get(".");
        String format = "text";
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.equals("--format") && i + 1 < args.length) format = args[++i];
            else if (a.startsWith("--format=")) format = a.substring(9);
            else if (!a.startsWith("-")) dir = Paths.get(a);
        }

        LynProject proj = new LynProject(LynConfig.load(dir));
        CheckResult res = proj.checkAll();

        if ("json".equals(format)) {
            out.println(LynJson.stringify(Java8.linkedMap(
                "ok", res.ok(), "files", res.files(), "diagnostics", res.diagnostics()
            )));
        } else if ("github".equals(format)) {
            for (Map<String, Object> d : res.diagnostics()) {
                out.println("::error file=" + d.get("file") + ",line=" + d.get("line") + ",col=" + d.get("col") + "::" + d.get("message"));
            }
        } else {
            if (res.ok()) {
                out.println("OK: " + res.files() + " source files compiled cleanly (" + proj.components().size()
                    + " components, " + proj.pageRoutes().size() + " pages, " + proj.endpoints().size() + " endpoints)");
            } else {
                for (Map<String, Object> d : res.diagnostics()) {
                    err.println(d.get("file") + ":" + d.get("line") + ":" + d.get("col") + ": " + d.get("message"));
                }
            }
        }
        return res.ok() ? 0 : 1;
    }

    private static int cmdList(String[] args, PrintStream out, PrintStream err) {
        Path dir = Paths.get(".");
        boolean json = false;
        for (String a : args) {
            if (a.equals("--json")) json = true;
            else if (!a.startsWith("-")) dir = Paths.get(a);
        }

        LynProject proj = LynProject.fromDir(dir);
        if (json) {
            List<Map<String, Object>> pages = new ArrayList<>();
            for (PageRoute r : proj.pageRoutes()) {
                pages.add(Java8.linkedMap("pattern", r.pattern(), "component", r.comp(), "file", r.file()));
            }
            List<Map<String, Object>> eps = new ArrayList<>();
            for (EndpointRoute e : proj.endpoints()) {
                eps.add(Java8.linkedMap("methods", e.methods(), "pattern", e.pattern(), "name", e.name()));
            }
            List<String> rpcs = new ArrayList<>();
            List<String> mesh = new ArrayList<>();
            for (ServerRegistry.Entry fn : proj.serverRegistry().all()) (fn.browser() ? rpcs : mesh).add(fn.name());

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("pages", pages);
            data.put("endpoints", eps);
            data.put("components", new ArrayList<>(proj.components().keySet()));
            data.put("serverFunctions", rpcs);
            data.put("meshFunctions", mesh);
            out.println(LynJson.stringify(data));
            return 0;
        }

        out.println("Pages (" + proj.pageRoutes().size() + "):");
        for (PageRoute r : proj.pageRoutes()) out.printf("  GET   %-24s -> %s%n", r.pattern(), r.comp());
        out.println("Endpoints (" + proj.endpoints().size() + "):");
        for (EndpointRoute e : proj.endpoints()) out.printf("  %-5s %-24s -> %s()%n", String.join(",", e.methods()), e.pattern(), e.name());
        List<ServerRegistry.Entry> rpcs = proj.serverRegistry().browserCalled();
        out.println("Server Functions (" + rpcs.size() + "):");
        for (ServerRegistry.Entry fn : rpcs) out.println("  RPC   " + fn.name() + "()");
        List<ServerRegistry.Entry> mesh = new ArrayList<>(proj.serverRegistry().all());
        mesh.removeAll(rpcs);
        if (!mesh.isEmpty()) {
            out.println("Mesh-only functions (" + mesh.size() + ", signed LynService.call only):");
            for (ServerRegistry.Entry fn : mesh) out.println("  MESH  " + fn.name() + "()");
        }
        return 0;
    }

    private static int cmdCache(String[] args, PrintStream out, PrintStream err) {
        Path dir = args.length > 0 ? Paths.get(args[0]) : Paths.get(".");
        LynProject proj = LynProject.fromDir(dir);
        int n = proj.writeCache();
        out.println("Cached " + n + " compiled source files to " + proj.config().cacheDir);
        return 0;
    }

    private static int cmdClear(String[] args, PrintStream out, PrintStream err) {
        Path dir = args.length > 0 ? Paths.get(args[0]) : Paths.get(".");
        LynProject proj = new LynProject(LynConfig.load(dir));
        proj.clearCache();
        out.println("Cleared cache at " + proj.config().cacheDir);
        return 0;
    }

    /**
     * Loads the project in dir the way `serve` does, so its bootstrap (app/AppSetup.configure) runs: that is where
     * LynQueue.define(...), LynQueue.useDirectory(...) and LynSchedule tasks live. Null when dir holds no project.
     */
    static LynApp loadApp(Path dir, PrintStream err) {
        LynConfig cfg = LynConfig.load(dir);
        if (!Files.isRegularFile(cfg.root.resolve("lyn.json")) && !Files.isDirectory(cfg.uiDir)) {
            err.println("No Lyn project in " + cfg.root.toAbsolutePath().normalize() + " (no lyn.json or ui/): only jobs and tasks "
                + "defined in this process run. Pass the project folder: lynk queue:work <dir>");
            return null;
        }
        return new LynApp(cfg);
    }

    /** As {@link #loadApp}, for a command that sends mail or runs tasks: Studio lists them, where {@link Activity} may keep them. */
    private static void loadWorker(Path dir, PrintStream err) {
        Activity.keepIn(LynConfig.load(dir).cacheDir);
        loadApp(dir, err);
    }

    /** A daemon thread working the queue every pollMs, as `lynk serve` runs it; interrupt it to stop. */
    public static Thread startQueueWorker(long pollMs, PrintStream err) {
        Thread t = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    LynQueue.workOnce();
                } catch (Throwable e) {
                    err.println("[lyn] queue worker: " + dev.lyn.util.LogText.line(String.valueOf(e)));
                }
                try { Thread.sleep(pollMs); } catch (InterruptedException ie) { break; }
            }
        }, "lyn-queue-worker");
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static int cmdQueueWork(String[] args, PrintStream out, PrintStream err) {
        String queueDir = null;
        Path dir = Paths.get(".");
        boolean once = false;
        long sleepMs = 500;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.equals("--dir") && i + 1 < args.length) queueDir = args[++i];
            else if (a.startsWith("--dir=")) queueDir = a.substring(6);
            else if (a.equals("--once")) once = true;
            else if (a.startsWith("--sleep=")) sleepMs = Math.max(10, Long.parseLong(a.substring(8)));
            else if (!a.startsWith("-")) dir = Paths.get(a);
        }
        loadWorker(dir, err);
        if (queueDir != null) LynQueue.useDirectory(Paths.get(queueDir));
        else if (LynQueue.manager().storageDir() == null) LynQueue.useDirectory(Paths.get(".lyn-queue"));
        Path where = LynQueue.manager().storageDir();
        out.println("Working jobs in " + where + " (handlers: " + String.join(", ", LynQueue.manager().handlerNames()) + ")");
        int processed = LynQueue.workOnce();
        out.println("Processed " + processed + " job(s) from " + where);
        if (!once) {
            while (!Thread.currentThread().isInterrupted()) {
                try { Thread.sleep(sleepMs); } catch (InterruptedException ie) { break; }
                int n = LynQueue.workOnce();
                if (n > 0) out.println("Processed " + n + " job(s)");
            }
        }
        return 0;
    }

    private static int cmdScheduleRun(String[] args, PrintStream out, PrintStream err) {
        Path dir = Paths.get(".");
        String studio = null;
        for (String a : args) {
            if (a.startsWith("--studio=")) studio = a.substring(9); // Studio's Run now
            else if (!a.startsWith("-")) dir = Paths.get(a);
        }
        if (studio != null) {
            Path app = dir;
            try {
                return dev.lyn.StudioActivity.runOne(Paths.get(studio), LynConfig.load(app).cacheDir, () -> loadWorker(app, err));
            } catch (IOException e) {
                err.println("--studio: " + e);
                return 1;
            }
        }
        loadWorker(dir, err);
        List<String> ran = LynSchedule.runDue();
        out.println("Ran " + ran.size() + " due scheduled task(s)");
        return 0;
    }

    /** Loads the app once, then runs its due tasks at the start of every minute (each minute in its own thread). */
    private static int cmdScheduleWork(String[] args, PrintStream out, PrintStream err) {
        Path dir = Paths.get(".");
        for (String a : args) if (!a.startsWith("-")) dir = Paths.get(a);
        loadWorker(dir, err);
        out.println("Running " + LynSchedule.tasks().size() + " scheduled task(s) every minute (Ctrl+C to stop)");
        while (!Thread.currentThread().isInterrupted()) {
            long now = System.currentTimeMillis();
            try { Thread.sleep(60_000L - now % 60_000L + 50); } catch (InterruptedException ie) { break; }
            java.time.ZonedDateTime tick = java.time.ZonedDateTime.now();
            Thread t = new Thread(() -> {
                try {
                    List<String> ran = LynSchedule.runDue(tick);
                    if (!ran.isEmpty()) out.println("[" + tick.toLocalTime().withNano(0) + "] ran " + String.join(", ", ran));
                } catch (Throwable e) {
                    err.println("[lyn] scheduled task failed: " + dev.lyn.util.LogText.line(String.valueOf(e)));
                }
            }, "lyn-schedule-" + tick.toLocalTime().withNano(0));
            t.setDaemon(true);
            t.start();
        }
        return 0;
    }

    // --- Pre-built UI components (dev.lyn.ui.UiKit) ---

    /** Splits arguments into positionals and --flag / --key=value options. */
    private static Map<String, String> uiFlags(String[] args, List<String> positional) {
        Map<String, String> flags = new LinkedHashMap<>();
        for (String a : args) {
            if (a.startsWith("--")) {
                int eq = a.indexOf('=');
                if (eq > 2) flags.put(a.substring(2, eq), a.substring(eq + 1));
                else flags.put(a.substring(2), "true");
            } else {
                positional.add(a);
            }
        }
        return flags;
    }

    /** The project in dir, which gets the component: into lyn.json's "components" folder, when it still builds with it. */
    private static LynProject uiProject(String dir) { return new LynProject(LynConfig.load(Paths.get(dir != null ? dir : "."))); }

    private static int cmdUiList(String[] args, PrintStream out, PrintStream err) {
        out.println("Pre-built Lyn UI components:");
        out.println();
        for (UiKit.Entry e : UiKit.catalog().values()) {
            out.println(String.format("  %-13s v%-6s %s", e.name, e.version, e.description));
            out.println(String.format("  %-21s Tags: %s", "", String.join(", ", e.tags)));
            out.println();
        }
        out.println("Add one to your project:   lynk ui:add <Component> [dir]   (or --all)");
        out.println("Install one from GitHub:   lynk ui:add owner/repo:path/to/Name.lynk [dir]");
        out.println("Export your own to share:  lynk ui:export <file.lynk> [--out=dist/ui/Name.lyn-ui.json]");
        out.println("Install a shared bundle:   lynk ui:install <bundle.lyn-ui.json> [dir]");
        return 0;
    }

    private static int cmdUiAdd(String[] args, PrintStream out, PrintStream err) {
        List<String> pos = new ArrayList<>();
        Map<String, String> flags = uiFlags(args, pos);
        boolean all = flags.containsKey("all");
        if (pos.isEmpty() && !all) {
            err.println("Usage: lynk ui:add <Component> [dir] [--force]   |   lynk ui:add --all [dir] [--force]   |   lynk ui:add owner/repo:path [dir] [--branch=main] [--force]");
            err.println("Components: " + String.join(", ", UiKit.catalog().keySet()));
            return 1;
        }
        if (!all && pos.get(0).matches("[^/:]+/[^/:]+:.+")) return uiAddRemote(pos, flags, out);
        List<String> names = all ? new ArrayList<>(UiKit.catalog().keySet()) : Collections.singletonList(pos.get(0));
        String dir = all ? (pos.isEmpty() ? null : pos.get(0)) : (pos.size() > 1 ? pos.get(1) : null);
        LynProject project = uiProject(dir);
        for (String n : names) {
            Path p = UiKit.add(n, project.config().componentsDir(), flags.containsKey("force"), project);
            out.println("Added UI component: " + p);
        }
        out.println("Use it from any page, e.g. <" + UiKit.find(names.get(0)).name + " ... />");
        return 0;
    }

    /** lynk ui:add owner/repo:path: the file at the commit --branch points at now, recorded in lyn-ui.lock.json. */
    private static int uiAddRemote(List<String> pos, Map<String, String> flags, PrintStream out) {
        String repo = pos.get(0).substring(0, pos.get(0).indexOf(':')), file = pos.get(0).substring(pos.get(0).indexOf(':') + 1);
        LynProject project = uiProject(pos.size() > 1 ? pos.get(1) : null);
        RemoteRegistry.Installed got = RemoteRegistry.installPinned(file, project.config().componentsDir(), repo,
            flags.containsKey("branch") ? flags.get("branch") : RemoteRegistry.DEFAULT_BRANCH, null, flags.containsKey("force"), project);
        out.println("Added UI component: " + got.path);
        out.println("  From " + got.repo + " at commit " + got.commit + " (recorded in " + got.lockFile + "). It runs in your app: read it first.");
        return 0;
    }

    /** lynk ui:crud Book: ui/pages/books.lynk over the table "books". */
    private static int cmdUiCrud(String[] args, PrintStream out, PrintStream err) {
        List<String> pos = new ArrayList<>();
        Map<String, String> flags = uiFlags(args, pos);
        if (pos.isEmpty()) {
            err.println("Usage: lynk ui:crud <Model> [dir] [--fields=title:string,price:float,notes:text:nullable] [--virtual] [--auth] [--force]");
            return 1;
        }
        LynApp app = loadApp(Paths.get(pos.size() > 1 ? pos.get(1) : "."), err); // its database says which columns there are
        if (app == null) return 1;
        CrudScaffold.Result made = CrudScaffold.generate(app.project(), pos.get(0), CrudScaffold.parseFields(flags.get("fields")),
            flags.containsKey("virtual"), flags.containsKey("auth"), flags.containsKey("force"));
        List<String> fields = new ArrayList<>();
        for (CrudScaffold.Field f : made.fields) fields.add(f.name);
        out.println("Created " + made.path);
        out.println("  " + made.route + ": " + made.mode + " over the table \"" + made.table + "\" (" + String.join(", ", fields) + ")");
        if (made.migration != null) {
            out.println("Created " + made.migration);
            out.println("  The table isn't there yet: make it with lynk migrate" + (pos.size() > 1 ? " " + pos.get(1) : ""));
        }
        return 0;
    }

    private static int cmdUiExport(String[] args, PrintStream out, PrintStream err) {
        List<String> pos = new ArrayList<>();
        Map<String, String> flags = uiFlags(args, pos);
        if (pos.isEmpty()) {
            err.println("Usage: lynk ui:export <file.lynk> [--out=path.lyn-ui.json] [--name=..] [--version=1.0.0] [--author=..] [--description=..] [--tags=a,b]");
            return 1;
        }
        Path file = Paths.get(pos.get(0));
        String name = flags.containsKey("name") ? flags.get("name") : SourceFile.withoutExtension(file.getFileName().toString());
        Path outFile = flags.containsKey("out") ? Paths.get(flags.get("out")) : Paths.get("dist", "ui", name + ".lyn-ui.json");
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("name", name);
        for (String k : Arrays.asList("version", "author", "description", "license")) if (flags.containsKey(k)) meta.put(k, flags.get(k));
        if (flags.containsKey("tags")) {
            List<Object> tags = new ArrayList<>();
            for (String t : flags.get("tags").split(",")) if (!t.trim().isEmpty()) tags.add(t.trim());
            meta.put("tags", tags);
        }
        Map<String, Object> bundle = UiKit.export(file, outFile, meta);
        out.println("Exported shareable UI bundle: " + outFile);
        out.println("  Components: " + String.join(", ", (List<String>) castList(bundle.get("components"))));
        return 0;
    }

    @SuppressWarnings("unchecked")
    private static List<String> castList(Object o) { return (List<String>) o; }

    private static int cmdUiInstall(String[] args, PrintStream out, PrintStream err) {
        List<String> pos = new ArrayList<>();
        Map<String, String> flags = uiFlags(args, pos);
        if (pos.isEmpty()) {
            err.println("Usage: lynk ui:install <bundle.lyn-ui.json> [dir] [--force]");
            return 1;
        }
        LynProject project = uiProject(pos.size() > 1 ? pos.get(1) : null);
        Path p = UiKit.install(pos.get(0), project.config().componentsDir(), flags.containsKey("force"), project);
        out.println("Installed UI component: " + p);
        return 0;
    }

    private static void printHelp(PrintStream out) {
        out.println(String.join("\n",
            "lyn-kotlin (lynj) " + LynConfig.VERSION + " — Zero-dependency full-stack JSX-in-Java 8+ framework",
            "",
            "Usage:",
            "  lynk new <name> [--ext=ljava]         Scaffold a new project (--ext: its source files' extension)",
            "  lynk serve [dir] [--port 8080] [--host 127.0.0.1] [--prod] [--service] [--no-worker] [--split=svc=url,...]",
            "  lynk check [dir] [--format text|json|github]",
            "  lynk list [dir] [--json]              List pages, endpoints & server RPCs",
            "  lynk compile <file.lynk> [--js]       Print compiled Java SSR or JS island code",
            "  lynk cache [dir]                      Pre-emit compiled Java sources to cacheDir",
            "  lynk clear [dir]                      Remove compiled cache",
            "  lynk queue:work [dir] [--dir .lyn-queue] [--once]   Run the app's queued jobs (loads app/AppSetup)",
            "  lynk schedule:run [dir]               Run the app's due LynSchedule tasks once (loads app/AppSetup)",
            "  lynk schedule:work [dir]              Keep running the app's tasks every minute",
            "  lynk make:page users/[id]             Write a starter file (also make:component, make:endpoint,",
            "                                        make:job, make:middleware, make:migration; --dir app;",
            "                                        never overwrites)",
            "  lynk split:plan [dir] [--json]        Show which @Service functions --split moves to their own process",
            "  lynk migrate [dir]                    Run the classes of database/migrations/ that haven't run",
            "  lynk migrate:rollback [dir] [--step=1]  Undo the last ones (also migrate:status; --connection=name)",
            "  lynk ui:list                          List the pre-built UI components",
            "  lynk ui:add <Component>|--all [dir] [--force]   Copy one into ui/components/",
            "  lynk ui:add <owner/repo>:<path> [dir] [--branch=main] [--force]   Install one from GitHub, pinned to its commit",
            "  lynk ui:crud <Model> [dir] [--fields=title:string,price:float] [--virtual] [--auth] [--force]",
            "                                        Write a page that lists, edits and deletes a table's rows",
            "  lynk ui:export <file.lynk> [--out=..]  Package a component as a .lyn-ui.json bundle",
            "  lynk ui:install <bundle.lyn-ui.json> [dir] [--force]",
            "  lynk lsp                              Start stdio LSP 3.17 language server",
            "  lynk version                          Show lyn-kotlin & JDK versions"
        ));
    }
}
