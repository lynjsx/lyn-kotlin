package dev.lyn.runtime;

import dev.lyn.compiler.FileCompiler;

import java.util.*;

/** Thread-safe realtime LiveHub backing `live()`, ETag 304 polling, and SSE streams (Java 8+). */
public final class LiveHub {
    public static final class Event {
        private final long id;
        private final String channel;
        private final Object payload;
        private final long ts;

        public Event(long id, String channel, Object payload, long ts) {
            this.id = id;
            this.channel = channel;
            this.payload = payload;
            this.ts = ts;
        }

        public long id() { return id; }
        public String channel() { return channel; }
        public Object payload() { return payload; }
        public long ts() { return ts; }
    }

    private static volatile LiveHub GLOBAL = new LiveHub();

    public static LiveHub global() { return GLOBAL; }
    public static void resetGlobal() {
        GLOBAL.shareThrough(null);
        GLOBAL = new LiveHub();
    }

    /**
     * The newest number given. A number is one more than the last one and at least the clock's milliseconds, so those of a
     * new process are higher than what open pages saw of the one before it: they ignore a number they have passed.
     */
    private long cursor = System.currentTimeMillis();
    /** Up to this number events may be missing here: from before this hub, or pushed out by newer ones. */
    private long gone = cursor;
    private final int maxEvents;
    private final LinkedList<Event> events = new LinkedList<>();
    private final Set<String> allowed = new LinkedHashSet<>();
    private boolean allowAll = true;
    private volatile java.util.function.BiPredicate<String, Object> authorizer;

    public LiveHub() { this(500); }
    public LiveHub(int maxEvents) { this.maxEvents = maxEvents; }

    public synchronized LiveHub allow(String... channels) {
        this.allowAll = false;
        this.allowed.addAll(Arrays.asList(channels));
        return this;
    }

    /**
     * Framework channels that list other users' data (every queued job): never subscribable over /_lyn/live
     * unless the app names them in allow(...) explicitly, even when every other channel is open.
     */
    public static final Set<String> RESERVED = Collections.unmodifiableSet(new HashSet<>(Arrays.asList("jobs")));

    public synchronized boolean isAllowed(String channel) {
        if (RESERVED.contains(channel)) return allowed.contains(channel);
        if (allowAll || allowed.contains(channel)) return true;
        int idx = channel.indexOf(':');
        if (idx > 0) {
            String prefix = channel.substring(0, idx);
            return allowed.contains(prefix) || allowed.contains(prefix + ":*");
        }
        return false;
    }

    /**
     * Per-user channel authorization for /_lyn/live subscriptions, e.g.
     * {@code hub.authorize((ch, user) -> !ch.startsWith("user:") || ch.equals("user:" + idOf(user)))}.
     */
    public LiveHub authorize(java.util.function.BiPredicate<String, Object> check) {
        this.authorizer = check;
        return this;
    }

    public boolean isAuthorized(String channel, Object user) {
        java.util.function.BiPredicate<String, Object> a = authorizer;
        return a == null || a.test(channel, user);
    }

    // ---- Several processes: events through a shared cache store ----

    /** (Other names than in lyn-kotlin 0.7.3 and before, whose events don't say which one came before them.) */
    private static final String LAST = "lyn:live:last", EVENT = "lyn:live:event:";
    private static final int KEEP_SECONDS = 300;
    private static final long POLL_MS = 200;
    private volatile dev.lyn.cache.LynCache.Store shared;
    private Thread puller;
    /** Guards pull(): never held together with a render or a notify on this hub, which a slow store would stall. */
    private final Object pullLock = new Object();
    /** The number of the last event read from the store. */
    private long pulled;
    /** Numbers of this process's events after that one which its visitors have already, as the store couldn't be read. */
    private final Set<Long> given = new HashSet<>();
    private long warnedAt;

    /**
     * Sends every event through a store all nodes use (RedisStore, or a FileStore directory on one machine), so a
     * notify in one process reaches visitors of the others: {@code LiveHub.global().shareThrough(LynCache.store())} in
     * AppSetup. A thread reads new events five times a second. Null stops it. A store that can't be reached yet doesn't
     * stop the app: events stay in this process until it can.
     */
    public LiveHub shareThrough(dev.lyn.cache.LynCache.Store store) {
        if (store != null && !store.shared()) {
            throw new IllegalArgumentException("shareThrough needs a store several processes share (RedisStore or FileStore), not " + store.getClass().getSimpleName());
        }
        Thread old;
        synchronized (pullLock) {
            old = puller;
            puller = null;
            shared = store;
            if (store != null) {
                // What is there already was before this process. When that can't be asked, all that is found later counts as
                // new: hearing of a change twice does no harm, and another node's clock may be behind this one's
                pulled = 0;
                given.clear();
                try {
                    pulled = lastOf(store);
                } catch (RuntimeException e) {
                    warnShared(e);
                }
                Thread t = new Thread(() -> {
                    while (shared == store) {
                        try { pull(); } catch (RuntimeException e) { warnShared(e); }
                        try { Thread.sleep(POLL_MS); } catch (InterruptedException stop) { return; }
                    }
                }, "lyn-live-shared");
                t.setDaemon(true);
                t.start();
                puller = t;
            }
        }
        if (old != null) old.interrupt();
        return this;
    }

    private static long lastOf(dev.lyn.cache.LynCache.Store store) { return number(store.get(LAST)); }

    private static long number(Object v) { return v instanceof Number ? ((Number) v).longValue() : 0L; }

    /** An event of the shared store, and the number of the one before it. */
    private static final class Stored {
        final Event event;
        final long prev;
        Stored(Event event, long prev) { this.event = event; this.prev = prev; }
    }

    /** Null when the store hasn't it (any more). */
    private static Stored stored(dev.lyn.cache.LynCache.Store store, long number) {
        Object raw = store.get(EVENT + number);
        if (!(raw instanceof Map<?, ?>)) return null;
        Map<?, ?> m = (Map<?, ?>) raw;
        return new Stored(new Event(number, String.valueOf(m.get("channel")), m.get("payload"), number(m.get("ts"))), number(m.get("prev")));
    }

    /** Reads the events other processes (and this one) added since the last one read, and adds them in their order. */
    private void pull() {
        synchronized (pullLock) {
            dev.lyn.cache.LynCache.Store store = shared;
            if (store == null) return;
            long last = lastOf(store), n = last;
            if (last <= pulled) return; // (a store that was emptied has none: the next event's number is higher all the same)
            LinkedList<Event> found = new LinkedList<>();
            while (n > pulled && found.size() < maxEvents) {
                Stored s = stored(store, n);
                if (s == null) break;
                found.addFirst(s.event);
                n = s.prev;
            }
            synchronized (this) {
                if (n != pulled) gone = ++cursor; // some of them are lost: pages are told so
                for (Event ev : found) if (!given.contains(ev.id())) add(ev.id(), ev.channel(), ev.payload(), ev.ts());
            }
            given.clear();
            pulled = last;
        }
    }

    private void warnShared(RuntimeException e) {
        long now = System.currentTimeMillis();
        if (now - warnedAt < 60_000L) return;
        warnedAt = now;
        System.err.println("[lyn] live events aren't shared: the cache store can't be reached: " + dev.lyn.util.LogText.line(e.getMessage()));
    }

    /** Adds an event as number {@code id}, or as the next one when this hub is already there: numbers never go back. */
    private synchronized Event add(long id, String channel, Object payload, long ts) {
        cursor = Math.max(cursor + 1, id);
        Event ev = new Event(cursor, channel, payload, ts);
        events.addLast(ev);
        while (events.size() > maxEvents) gone = Math.max(gone, events.removeFirst().id());
        return ev;
    }

    public Event notify(String channel, Object payload) {
        try {
            return publish(channel, payload);
        } catch (RuntimeException e) {
            warnShared(e); // this process's visitors still get it
            return notifyLocal(channel, payload);
        }
    }

    /** As {@link #notify}, but when the shared store can't be written it throws, and nobody gets the event. */
    public Event publish(String channel, Object payload) {
        dev.lyn.cache.LynCache.Store store = shared;
        if (store == null) return notifyLocal(channel, payload);
        long now = System.currentTimeMillis();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("channel", channel);
        m.put("payload", payload);
        m.put("ts", now);
        long n = store.append(LAST, EVENT, Math.max(now, cursor() + 1), m, KEEP_SECONDS);
        try {
            pull();
        } catch (RuntimeException e) {
            // The store has it, but can't be read just now, and may come back empty: this process's visitors get it at once
            warnShared(e);
            synchronized (pullLock) {
                if (pulled < n && shared == store) {
                    given.add(n);
                    notifyLocal(channel, payload);
                }
            }
        }
        return new Event(n, channel, payload, now);
    }

    private Event notifyLocal(String channel, Object payload) {
        long now = System.currentTimeMillis();
        return add(now, channel, payload, now);
    }

    /** The number of the newest event. At least the clock's milliseconds of the moment this hub was made. */
    public synchronized long cursor() { return cursor; }

    /** What a page is told that asks for the events after a number. */
    public static final class News {
        /** The number to ask with next. */
        public final long cursor;
        public final List<Map<String, Object>> events;
        News(long cursor, List<Map<String, Object>> events) { this.cursor = cursor; this.events = events; }
    }

    /**
     * The events after {@code after} on these channels, and the newest number, both of the same moment. A page that asks
     * with a number from before this process (or from before the oldest event it kept) may have missed some: for each
     * channel without an event it gets one without a payload, so that it asks for its values again.
     */
    public synchronized News news(long after, List<String> channels) {
        List<Map<String, Object>> found = since(after, channels);
        if (after > 0 && after < gone) {
            Set<Object> told = new HashSet<>();
            for (Map<String, Object> ev : found) told.add(ev.get("channel"));
            for (String ch : channels) if (told.add(ch)) found.add(toMap(new Event(cursor, ch, null, System.currentTimeMillis())));
        }
        return new News(cursor, found);
    }

    private static Map<String, Object> toMap(Event ev) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ev.id());
        m.put("channel", ev.channel());
        m.put("payload", ev.payload());
        m.put("ts", ev.ts());
        return m;
    }

    public synchronized List<Map<String, Object>> since(long afterCursor, List<String> channels) {
        List<Map<String, Object>> out = new ArrayList<>();
        // No channels requested: no events. Never fall back to "every channel" (that would bypass allow()/authorize()).
        if (channels == null || channels.isEmpty()) return out;
        Set<String> want = new HashSet<String>(channels);
        for (Event ev : events) if (ev.id() > afterCursor && want.contains(ev.channel())) out.add(toMap(ev));
        return out;
    }

    public String etagFor(List<String> channels) { return etagFor(channels, cursor()); }

    /** The ETag of an answer that goes up to {@code cursor}. */
    public static String etagFor(List<String> channels, long cursor) {
        List<String> sorted = new ArrayList<>(channels == null ? Collections.<String>emptyList() : channels);
        Collections.sort(sorted);
        String key = String.join(",", sorted) + ":" + cursor;
        return "\"" + FileCompiler.sha1Hex(key).substring(0, 16) + "\"";
    }

    /** @deprecated Lyn Studio doesn't use it any more: {@link #cursor}, {@link #registered} and {@link #recent} say the same. */
    @Deprecated
    public synchronized Map<String, Object> stats() {
        Set<String> channels = new TreeSet<>();
        for (Event ev : events) channels.add(ev.channel());
        List<Map<String, Object>> newest = new ArrayList<>();
        for (Event ev : recent(20)) newest.add(toMap(ev));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cursor", cursor);
        out.put("channels", new ArrayList<>(channels));
        out.put("events", newest);
        return out;
    }

    /** The shared store events go through, or null when they stay in this process. */
    public dev.lyn.cache.LynCache.Store sharedStore() { return shared; }

    /** The channels and patterns ({@code orders:*}) given to {@link #allow}, in their order. */
    public synchronized List<String> registered() { return new ArrayList<>(allowed); }

    /** Whether the name stands for many channels: {@code orders:*}, as {@link #allow} reads it. */
    public static boolean isPattern(String name) {
        int colon = name.indexOf(':');
        return colon > 0 && name.substring(colon).equals(":*");
    }

    /** The events in this process's memory, newest first. */
    public synchronized List<Event> inMemory() {
        List<Event> out = new ArrayList<>(events);
        Collections.reverse(out);
        return out;
    }

    /**
     * The newest {@code limit} events that are kept, newest first: of this process, or with {@link #shareThrough} what the
     * shared store still has of all of them (so also of the time before this process started).
     */
    public List<Event> recent(int limit) {
        dev.lyn.cache.LynCache.Store store = shared;
        if (store == null) {
            List<Event> all = inMemory();
            return all.size() > limit ? new ArrayList<>(all.subList(0, limit)) : all;
        }
        List<Event> out = new ArrayList<>();
        long give = System.nanoTime() + RECENT_NANOS;
        for (long n = lastOf(store); n > 0 && out.size() < limit; ) {
            if (System.nanoTime() - give > 0) throw new IllegalStateException("the shared store takes longer than 5 seconds to list its events");
            Stored s = stored(store, n);
            if (s == null) break; // they expire in the order they came: the older ones are gone too
            out.add(s.event);
            n = s.prev;
        }
        return out;
    }

    static long RECENT_NANOS = 5_000_000_000L; // (a variable for tests)
}
