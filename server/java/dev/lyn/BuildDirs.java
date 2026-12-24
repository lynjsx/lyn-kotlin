package dev.lyn;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The temp directories javac writes each build's generated sources and classes to ({@code lynk-build-*}).
 *
 * <p>A directory lives exactly as long as the build it holds: {@link LynProject} releases the previous one when a
 * newer build replaces it, a failed build releases its own at once, and a shutdown hook deletes whatever is still
 * alive when the JVM exits. ({@code File.deleteOnExit} cannot do this: it skips directories that aren't empty.)
 *
 * <p>A JVM killed outright (kill -9, a crash, an IDE's hard stop) runs no shutdown hook. Each directory therefore
 * holds an OS file lock for its whole life, and the first build in a JVM deletes the {@code lynk-build-*}
 * directories whose lock nobody holds any more: those left behind by dead processes, never one still in use.
 * The folders of Studio's Run now and of demos ({@link #temp}) are kept and swept in the same way.
 */
public final class BuildDirs {
    static final String PREFIX = "lynk-build-";
    /** The request of Studio's Run now, which the task's process reads: the server's end doesn't delete it. */
    static final String RUN_NOW = "lyn-run-now-";
    public static final String DEMO = "lyn-studio-demo-";
    static final String LOCK_FILE = ".lynk-build.lock";
    /** A directory younger than this may belong to a process that has created it but not yet locked it. */
    private static final long SWEEP_MIN_AGE_MS = 60_000L;

    /** Directories of this JVM still in use, with the channel holding each one's lock. */
    private static final Map<Path, FileChannel> LIVE = new ConcurrentHashMap<>();
    private static final AtomicBoolean SWEPT = new AtomicBoolean(false);

    static {
        Thread hook = new Thread(BuildDirs::releaseAll, "lyn-build-cleanup");
        try {
            Runtime.getRuntime().addShutdownHook(hook);
        } catch (IllegalStateException alreadyShuttingDown) {
            // nothing to register: the JVM is exiting
        }
    }

    private BuildDirs() {}

    /** Creates and locks a fresh build directory with its {@code dev/lyn/compiled} source folder. */
    static Path create(int buildId) {
        Path dir = null;
        try {
            dir = temp(PREFIX + buildId + "-");
            Files.createDirectories(dir.resolve("dev/lyn/compiled"));
            return dir;
        } catch (IOException e) {
            release(dir);
            throw new RuntimeException("Cannot create compile directory", e);
        }
    }

    /**
     * A new temporary folder that only this user can open; {@link #release} deletes it. When this process is killed before
     * that, the next one that makes such a folder does.
     */
    public static Path temp(String prefix) throws IOException {
        Path dir = Files.createTempDirectory(prefix);
        if (SWEPT.compareAndSet(false, true)) sweepAbandoned(tempRoot(), ownerOf(dir));
        try {
            FileChannel ch = FileChannel.open(dir.resolve(LOCK_FILE), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            LIVE.put(dir, ch);
            try {
                ch.lock();
            } catch (IOException | RuntimeException lockUnsupported) {
                // some filesystems have no locks: the directory is still deleted on release and at exit
            }
            return dir;
        } catch (IOException e) {
            release(dir);
            throw e;
        }
    }

    /** Unlocks and deletes a build directory. Safe to call twice. */
    public static void release(Path dir) {
        if (dir == null) return;
        FileChannel ch = LIVE.remove(dir);
        if (ch != null) {
            try { ch.close(); } catch (IOException ignored) {} // closing the channel drops its lock
        }
        deleteTree(dir);
    }

    static void releaseAll() {
        for (Path dir : LIVE.keySet()) if (!dir.getFileName().toString().startsWith(RUN_NOW)) release(dir);
    }

    static int liveCount() {
        return LIVE.size();
    }

    static boolean isLive(Path dir) {
        return LIVE.containsKey(dir);
    }

    static Path tempRoot() {
        return Paths.get(System.getProperty("java.io.tmpdir"));
    }

    /**
     * Deletes the {@code lynk-build-*} directories (and those of {@link #RUN_NOW}, {@link #DEMO}) under root that another process left behind: each holds a lock file
     * whose lock is free. Directories without one (made by older lyn-kotlin versions) are left alone, since nothing shows
     * whether they are still in use. Returns how many were deleted.
     */
    static int sweepAbandoned(Path root) {
        Path probe = null;
        try {
            probe = Files.createTempFile("lynk-owner-", ".tmp");
            return sweepAbandoned(root, ownerOf(probe));
        } catch (IOException e) {
            return 0;
        } finally {
            if (probe != null) try { Files.deleteIfExists(probe); } catch (IOException ignored) {}
        }
    }

    /**
     * Only directories owned by {@code me} are touched: the temp directory is shared, and whoever owns a directory can
     * swap its contents for symbolic links while it is being deleted (as root, that would delete files anywhere).
     */
    static int sweepAbandoned(Path root, java.nio.file.attribute.UserPrincipal me) {
        if (me == null) return 0;
        int deleted = 0;
        long cutoff = System.currentTimeMillis() - SWEEP_MIN_AGE_MS;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(root, "{" + PREFIX + "," + RUN_NOW + "," + DEMO + "}*")) {
            for (Path dir : ds) {
                // never open the lock file of this JVM's own directories: on POSIX systems closing any channel to a
                // file drops every lock this process holds on it
                if (LIVE.containsKey(dir) || !Files.isDirectory(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
                if (!me.equals(ownerOf(dir))) continue;
                Path lock = dir.resolve(LOCK_FILE);
                if (!Files.isRegularFile(lock, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
                try {
                    if (Files.getLastModifiedTime(dir).toMillis() > cutoff) continue;
                } catch (IOException e) {
                    continue;
                }
                if (lockIsFree(lock)) {
                    deleteTree(dir);
                    if (!Files.exists(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) deleted++;
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // the sweep is best effort: an unreadable temp dir must not stop a build
        }
        return deleted;
    }

    private static java.nio.file.attribute.UserPrincipal ownerOf(Path p) {
        try {
            return Files.getOwner(p, java.nio.file.LinkOption.NOFOLLOW_LINKS);
        } catch (IOException | UnsupportedOperationException e) {
            return null;
        }
    }

    private static boolean lockIsFree(Path lock) {
        try (FileChannel ch = FileChannel.open(lock, StandardOpenOption.WRITE)) {
            FileLock l = ch.tryLock();
            if (l == null) return false; // another process holds it: that build is alive
            l.release();
            return true;
        } catch (OverlappingFileLockException e) {
            return false; // held inside this JVM
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** Deletes a directory tree without following symbolic links (a link is deleted, never its target). */
    static void deleteTree(Path dir) {
        if (!Files.exists(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                    Files.deleteIfExists(d);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // best effort: whatever could not be deleted now is retried at exit or by a later sweep
        }
    }
}
