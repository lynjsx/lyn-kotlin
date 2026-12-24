package dev.lyn.studio;

import dev.lyn.BuildDirs;
import dev.lyn.LynConfig;
import dev.lyn.LynProject;
import dev.lyn.LynProject.PageRoute;
import dev.lyn.ui.UiKit;
import dev.lyn.util.Java8;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * Runs the demo of a component from the online registry, which is somebody else's code: never in the dev server's own
 * process, but in a Java process of its own, which
 * <ul>
 * <li>is in the system's own sandbox: no connection, no file written, and of the developer's files it sees only the demo's.
 *     That is sandbox-exec on macOS, where it can't start another program either, and bubblewrap (bwrap) on Linux. Where
 *     there is neither, as on Windows, the demo isn't run, and Studio says why;
 * <li>compiles it in memory and runs it only when all that its classes name is on a list ({@link DemoRules}): no files,
 *     connections, programs, threads, reflection or native code, on every system;
 * <li>gets no value of .env and no other setting of the app, only the few environment variables Java itself needs, and a
 *     temporary folder that is deleted afterwards;
 * <li>hands the page over through a pipe, and has {@value #SECONDS} seconds in all, {@value #RUN_SECONDS} of them for the
 *     demo's own code, 512 MB for its objects and 4 MB for what it writes.
 * </ul>
 * <p>Studio shows the page it makes in a sandboxed frame.
 */
public final class RemoteDemo {
    private static final int SECONDS = 60, RUN_SECONDS = 10;
    private static final long MAX_BYTES = 4L * 1024 * 1024;
    private static final int KEPT = 16;
    /** The environment variables passed on: what a Java process needs, nothing that could hold a secret. */
    private static final List<String> ENVIRONMENT = Arrays.asList("PATH", "LANG", "LC_ALL", "LC_CTYPE", "TZ", "LYN_KOTLIN_HOME",
        "SystemRoot", "SystemDrive", "windir", "PATHEXT", "ComSpec");
    /** The programs that put another one in a sandbox. By their full names: not whatever PATH finds first. */
    static final String MAC_SANDBOX = "/usr/bin/sandbox-exec", LINUX_SANDBOX = "/usr/bin/bwrap";
    static final String NO_SANDBOX = "Demos of online components aren't run on this system: they are other people's code, and it has no sandbox "
        + "that Studio can use to keep them from your files and the network. On Linux, install bubblewrap (" + LINUX_SANDBOX + "); "
        + "on Windows, use WSL. The preview shows the source, and the component can be installed all the same";
    private static final Object ONE_AT_A_TIME = new Object();
    /** The pages made last, so that opening a demo again (or twice at once) runs nothing. */
    private static final Map<String, String> PAGES = new LinkedHashMap<String, String>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> e) { return size() > KEPT; }
    };

    private RemoteDemo() {}

    /** The HTML page that shows {@code demo}, .lynk code that uses the component in {@code component}. */
    public static String page(String title, String component, String demo) {
        String key = String.join("\0", title, component, demo);
        synchronized (ONE_AT_A_TIME) {
            String page = PAGES.get(key);
            if (page == null) PAGES.put(key, page = run(title, component, demo, SECONDS * 1000L, MAX_BYTES));
            return page;
        }
    }

    private static final String NOBODY_WAITS = "Studio stopped waiting for it";

    /** The sandbox of the system {@code os}, the first of the two or the second; null when it has none. */
    static String sandbox(String os, String mac, String linux) {
        String program = os.startsWith("Mac") ? mac : os.equals("Linux") ? linux : null;
        return program != null && Files.isExecutable(Paths.get(program)) ? program : null;
    }

    static String run(String title, String component, String demo, long limitMs, long maxBytes) {
        String os = System.getProperty("os.name");
        return run(title, component, demo, limitMs, maxBytes, os, sandbox(os, MAC_SANDBOX, LINUX_SANDBOX));
    }

    static String run(String title, String component, String demo, long limitMs, long maxBytes, String os, String sandbox) {
        if (sandbox == null) throw new IllegalStateException(NO_SANDBOX);
        Path made = null, dir;
        Process p = null;
        try {
            // The real path: a compiler and a demo would see two when the temporary folder is a symlink
            made = BuildDirs.temp(BuildDirs.DEMO);
            dir = made.toRealPath();
            Path ui = Files.createDirectories(dir.resolve("ui"));
            Files.createDirectories(dir.resolve("tmp"));
            Java8.writeString(ui.resolve("component.lynk"), component);
            Java8.writeString(ui.resolve("demo.lynk"), demo);
            Java8.writeString(dir.resolve("title.txt"), title);

            String home = Paths.get(System.getProperty("java.home")).toRealPath().toString();
            p = process(command(os, sandbox, home, framework(), dir.toString()), dir).start();
            p.getOutputStream().close();
            AtomicLong room = new AtomicLong(maxBytes);
            Output page = new Output(p.getInputStream(), room), log = new Output(p.getErrorStream(), room);
            String stopped = null;
            long until = System.nanoTime() + limitMs * 1_000_000L;
            try {
                while (stopped == null && !(p.waitFor(50, TimeUnit.MILLISECONDS) && page.ended() && log.ended())) {
                    if (room.get() < 0) stopped = "it wrote more than " + maxBytes / 1024 + " KB";
                    else if (System.nanoTime() > until) stopped = "it took longer than " + limitMs / 1000 + " seconds";
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                stopped = NOBODY_WAITS;
            }
            if (stopped == null && room.get() < 0) stopped = "it wrote more than " + maxBytes / 1024 + " KB";
            if (stopped == null && p.exitValue() == TOO_LONG) stopped = "it took longer than " + RUN_SECONDS + " seconds";
            if (stopped != null) throw new IllegalStateException("The demo was stopped: " + stopped);
            if (p.exitValue() != 0) throw new IllegalStateException("The demo doesn't run: " + problem(log.text(), dir));
            return page.text();
        } catch (IOException e) {
            // Java 8 can notice the interrupt while it writes the files
            throw new IllegalStateException(Thread.currentThread().isInterrupted() ? "The demo was stopped: " + NOBODY_WAITS : "The demo could not be run: " + e.getMessage(), e);
        } finally {
            if (p != null) p.destroyForcibly();
            BuildDirs.release(made);
        }
    }

    /** A process in {@code dir}, with the environment of a demo. */
    static ProcessBuilder process(List<String> command, Path dir) {
        ProcessBuilder pb = new ProcessBuilder(command).directory(dir.toFile());
        pb.environment().clear();
        for (String name : ENVIRONMENT) if (System.getenv(name) != null) pb.environment().put(name, System.getenv(name));
        for (String name : new String[] { "HOME", "TMPDIR", "TEMP", "TMP" }) pb.environment().put(name, dir.resolve("tmp").toString());
        return pb;
    }

    /** What a process writes to one of its pipes, read as it comes until there is no room left. */
    private static final class Output extends Thread {
        private final InputStream in;
        private final AtomicLong room;
        private final ByteArrayOutputStream read = new ByteArrayOutputStream();

        Output(InputStream in, AtomicLong room) {
            super("lyn-demo-output");
            this.in = in;
            this.room = room;
            setDaemon(true);
            start();
        }

        @Override public void run() {
            byte[] some = new byte[8192];
            try {
                for (int n; (n = in.read(some)) >= 0 && room.addAndGet(-n) >= 0; ) read.write(some, 0, n);
            } catch (IOException stopped) { /* no more is read */ }
        }

        boolean ended() throws InterruptedException {
            join(1000);
            return !isAlive();
        }

        String text() { return new String(read.toByteArray(), StandardCharsets.UTF_8); }
    }

    /** The command that starts the process in {@code dir}, in {@code sandbox}, the program that the system {@code os} has for it. */
    static List<String> command(String os, String sandbox, String home, String framework, String dir) {
        List<String> out = new ArrayList<>();
        String java = Paths.get(home, "bin", "java").toString();
        // Java 8's compiler is next to the folder that is java.home there
        String jdk = home.endsWith("/jre") ? home.substring(0, home.length() - 4) : home;
        // On both no file grows, and there is no core dump
        List<String> limits = Arrays.asList("/bin/sh", "-c", "ulimit -f 0; ulimit -c 0; exec \"$@\"", "sh");
        if (os.startsWith("Mac")) {
            StringBuilder classes = new StringBuilder();
            for (String part : framework.split(File.pathSeparator)) classes.append("(subpath ").append(quoted(part)).append(") ");
            out.addAll(limits);
            out.addAll(Arrays.asList(sandbox, "-p", "(version 1)\n(allow default)\n(deny network*)\n(deny process-fork)\n(deny process-exec*)\n"
                + "(allow process-exec* (literal " + quoted(java) + "))\n(deny file-write*)\n(allow file-write* (literal \"/dev/null\"))\n(deny file-read-data)\n"
                + "(allow file-read-data (literal \"/\") (subpath \"/System\") (subpath \"/usr/lib\") (subpath \"/usr/share\") (subpath \"/dev\")\n"
                + "  (literal \"/private/etc/localtime\") (subpath \"/private/var/db/timezone\")\n"
                + "  (subpath " + quoted(jdk) + ") " + classes + "(subpath " + quoted(dir) + "))\n"));
        } else {
            // Nothing of the system is there but what is named: the programs, Java and the demo, all read-only
            out.addAll(Arrays.asList(sandbox, "--unshare-all", "--die-with-parent", "--new-session", "--proc", "/proc", "--dev", "/dev"));
            List<String> seen = new ArrayList<>(Arrays.asList("/usr", "/bin", "/lib", "/lib32", "/lib64", "/libx32", "/etc/ld.so.cache", "/etc/localtime"));
            String[] etc = new File("/etc").list((folder, name) -> name.startsWith("java")); // where Debian's JDKs have their settings
            if (etc != null) for (String name : etc) seen.add("/etc/" + name);
            seen.add(jdk);
            Collections.addAll(seen, framework.split(File.pathSeparator));
            seen.add(dir);
            for (String path : seen) out.addAll(Arrays.asList("--ro-bind-try", path, path));
            out.addAll(Arrays.asList("--chdir", dir));
            out.addAll(limits);
        }
        Collections.addAll(out, java, "-Djava.io.tmpdir=" + dir + "/tmp", "-Duser.home=" + dir + "/tmp", "-Djava.awt.headless=true", "-Dfile.encoding=UTF-8",
            "-Xmx512m", "-XX:MaxMetaspaceSize=256m", "-XX:TieredStopAtLevel=1", "-XX:-UsePerfData",
            "-XX:+DisplayVMOutputToStderr", "-cp", framework, RemoteDemo.class.getName(), dir);
        return out;
    }

    private static String quoted(String path) { return '"' + path.replace("\\", "\\\\").replace("\"", "\\\"") + '"'; }

    /** Where the classes of lyn-kotlin itself are: the demo gets those, not the app's libraries. */
    private static String framework() {
        try {
            return Paths.get(RemoteDemo.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath().toString();
        } catch (Exception insideAnotherArchive) {
            return System.getProperty("java.class.path");
        }
    }

    /** What the process said last, without the temporary folder's name. */
    private static String problem(String said, Path dir) {
        said = said.trim();
        int from = said.lastIndexOf(FAILED);
        said = from >= 0 ? said.substring(from + FAILED.length()) : said.substring(Math.max(0, said.length() - 2000));
        said = said.replace(dir + "/", "").replace(dir.toString(), "").trim();
        return said.isEmpty() ? "it said nothing" : Mask.cut(said, 4000);
    }


    // ---------------------------------------------------------------------------------------------
    // In the other process

    private static final String FAILED = "[lyn-demo] ";

    private static final int TOO_LONG = 3;

    public static void main(String[] args) {
        PrintStream page = System.out;
        System.setOut(System.err); // what the demo prints isn't its page
        endAfter(SECONDS); // the dev server that would have stopped it may be gone
        String html = render(Paths.get(args[0]), () -> endAfter(RUN_SECONDS));
        if (html != null) {
            byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
            page.write(bytes, 0, bytes.length);
        }
        page.flush();
        // halt: nothing of the demo must keep it open
        Runtime.getRuntime().halt(html == null ? 1 : 0);
    }

    private static void endAfter(int seconds) {
        Thread limit = new Thread(() -> {
            try { Thread.sleep(seconds * 1000L); } catch (InterruptedException e) { return; }
            Runtime.getRuntime().halt(TOO_LONG);
        }, "lyn-demo-limit");
        limit.setDaemon(true);
        limit.start();
    }

    /**
     * Compiles the two files in {@code dir} as an app of their own and returns the demo's page; null when it has none, and
     * why is on stderr. {@code starts} is called when its code may run, before any of it does.
     */
    static String render(Path dir, Runnable starts) {
        LynProject one = null;
        try {
            LynConfig cfg = new LynConfig(dir);
            cfg.navigation = "mpa";
            cfg.dev = false;
            cfg.title = Java8.readString(dir.resolve("title.txt"));
            one = new LynProject(cfg).inMemory(classes -> {
                DemoRules.check(classes);
                starts.run();
            }).load();
            String name = "Demo";
            if (!one.components().containsKey(name)) {
                List<String> names = UiKit.componentNames(Java8.readString(dir.resolve("ui/demo.lynk")), "demo.lynk");
                if (names.isEmpty()) throw new IllegalArgumentException("the demo's file defines no component");
                name = names.get(0);
            }
            PageRoute route = new PageRoute("/", Pattern.compile("/"), Collections.<String>emptyList(), name, Collections.<String>emptyList(), "", true);
            String html = one.renderPage(route, Collections.<String, String>emptyMap(), "/", Collections.<String, String>emptyMap(), null).html();
            return html.replaceFirst("<body(?=[ >])",
                "<body style=\"margin:0;padding:16px;background:#f8fafc;font-family:ui-sans-serif,system-ui,sans-serif\"");
        } catch (Throwable e) {
            System.err.println(FAILED + (e.getMessage() != null ? e.getMessage() : e.toString()));
            return null;
        } finally {
            if (one != null) one.close();
        }
    }
}
