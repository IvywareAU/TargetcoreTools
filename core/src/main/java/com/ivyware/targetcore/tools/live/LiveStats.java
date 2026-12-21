package com.ivyware.targetcore.tools.live;

import com.ivyware.targetcore.tools.debug.DebugModel.HubStat;
import com.ivyware.targetcore.tools.debug.DebugModel.Node;
import com.ivyware.targetcore.tools.debug.DebugModel.Snapshot;
import com.ivyware.targetcore.tools.debug.DebugModel.Traffic;
import com.ivyware.targetcore.tools.debug.DebugModel.Tree;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Live figures per wire topic from a node's traffic tail (L3): how many were seen, when last,
 * the rate over the last {@link #RATE_WINDOW}, and the hubs that dispatched them, with each
 * hub's queue depth from the last {@code DbgPumps}; and, from a C++23 node's {@code tree} (N3),
 * how many live hubs each class has. Thread-safe.
 */
public final class LiveStats {
    public static final Duration RATE_WINDOW = Duration.ofSeconds(10);

    /**
     * One topic's figures; {@code hubs} are the dispatching hubs, in first-seen order, and
     * {@code perHub} how many deliveries each had. On a C++23 node a message routed through
     * router hubs is delivered (and counted) at each of them.
     */
    public record TopicStats(String topic, long count, long lastSeenMillis, double ratePerSecond, List<String> hubs,
                             Map<String, Long> perHub) {
        public TopicStats(String topic, long count, long lastSeenMillis, double ratePerSecond, List<String> hubs) {
            this(topic, count, lastSeenMillis, ratePerSecond, hubs, Map.of());
        }
    }

    private static final class Counter {
        long count;
        long last;
        final Deque<Long> recent = new ArrayDeque<>();
        final Map<String, Long> hubs = new LinkedHashMap<>();
    }

    private final LongSupplier clock;
    private final Map<String, Counter> topics = new ConcurrentHashMap<>();
    private volatile Map<String, Long> queueDepth = Map.of();
    private volatile Map<String, Integer> classes = null; // null: no tree seen yet
    private volatile int treeHubs;
    private final java.util.concurrent.atomic.AtomicLong dropped = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong version = new java.util.concurrent.atomic.AtomicLong();

    public LiveStats() {
        this(System::currentTimeMillis);
    }

    /** @param clock milliseconds, for tests */
    public LiveStats(LongSupplier clock) {
        this.clock = clock;
    }

    /**
     * Counts one traffic record. Each message is counted once: at the hub that dispatched it
     * ({@code dispatch}/{@code inline} on the legacy debug hub, {@code handle} on kgn-attach).
     */
    public void onTraffic(Traffic t) {
        if (!t.isDelivery()) return; // a route/forward record is a hop of a message delivered later
        Counter c = topics.computeIfAbsent(t.topic(), k -> new Counter());
        long now = clock.getAsLong();
        synchronized (c) {
            c.count++;
            c.last = now;
            c.recent.addLast(now);
            trim(c, now);
            c.hubs.merge(t.hub(), 1L, Long::sum);
        }
        version.incrementAndGet();
    }

    public void onDropped(long count) {
        dropped.addAndGet(count);
    }

    /** Records each hub's queue depth from a {@code DbgPumps} snapshot. */
    public void onPumps(Snapshot s) {
        Map<String, Long> q = new LinkedHashMap<>();
        for (HubStat h : s.hubs()) q.put(h.address(), h.queDepth());
        queueDepth = Map.copyOf(q);
    }

    /** Records how many hubs of each class a {@code tree} reply lists. */
    public void onTree(Tree t) {
        Map<String, Integer> n = new LinkedHashMap<>();
        for (Node node : t.nodes()) {
            if (node.cls() == null || node.cls().isEmpty()) continue;
            n.merge(node.cls(), 1, Integer::sum);
        }
        Map<String, Integer> now = Map.copyOf(n);
        boolean changed = !now.equals(classes) || treeHubs != t.nodes().size();
        treeHubs = t.nodes().size();
        classes = now;
        if (changed) version.incrementAndGet();
    }

    /** True once a {@code tree} reply was counted. */
    public boolean hasTree() {
        return classes != null;
    }

    /** Hubs in the last {@code tree} reply. */
    public int treeHubs() {
        return treeHubs;
    }

    /**
     * Live hubs of the class named {@code className}: the node reports qualified names
     * ({@code calc::leaf_hub}), the index unqualified ones, so a name matches its last segment
     * too. Empty when no tree was seen.
     */
    public Optional<Integer> instances(String className) {
        Map<String, Integer> c = classes;
        if (c == null) return Optional.empty();
        int n = 0;
        for (var e : c.entrySet()) {
            String cls = e.getKey();
            String last = cls.contains("::") ? cls.substring(cls.lastIndexOf("::") + 2) : cls;
            if (cls.equals(className) || last.equals(className)) n += e.getValue();
        }
        return Optional.of(n);
    }

    /** Live class names and their hub counts, from the last tree. */
    public Map<String, Integer> classCounts() {
        Map<String, Integer> c = classes;
        return c == null ? Map.of() : c;
    }

    private void trim(Counter c, long now) {
        long cut = now - RATE_WINDOW.toMillis();
        while (!c.recent.isEmpty() && c.recent.peekFirst() < cut) c.recent.removeFirst();
    }

    public Optional<TopicStats> of(String topic) {
        if (topic == null) return Optional.empty();
        Counter c = topics.get(topic);
        if (c == null) return Optional.empty();
        long now = clock.getAsLong();
        synchronized (c) {
            trim(c, now);
            return Optional.of(new TopicStats(topic, c.count, c.last,
                    c.recent.size() / (double) RATE_WINDOW.toSeconds(), List.copyOf(c.hubs.keySet()),
                    Map.copyOf(c.hubs)));
        }
    }

    /** The hub's queue depth at the last poll, or empty if the hub was not in it. */
    public Optional<Long> queueDepth(String hub) {
        return Optional.ofNullable(queueDepth.get(hub));
    }

    public long dropped() {
        return dropped.get();
    }

    /** Changes each time a message is counted or the tree changes; for cheap "anything new?" checks. */
    public long version() {
        return version.get();
    }

    public long now() {
        return clock.getAsLong();
    }

    /** "3 s ago", "2 min ago". */
    public static String ago(long millis) {
        long s = Math.max(0, millis) / 1000;
        if (s < 60) return s + " s ago";
        if (s < 3600) return s / 60 + " min ago";
        return s / 3600 + " h ago";
    }
}
