package com.ivyware.targetcore.tools.live;

import com.ivyware.targetcore.tools.debug.DebugModel.HubStat;
import com.ivyware.targetcore.tools.debug.DebugModel.Snapshot;
import com.ivyware.targetcore.tools.debug.DebugModel.Traffic;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Live figures per wire topic from a node's traffic tail (L3): how many were seen, when last,
 * the rate over the last {@link #RATE_WINDOW}, and the hubs that dispatched them, with each
 * hub's queue depth from the last {@code DbgPumps}. Thread-safe.
 */
public final class LiveStats {
    public static final Duration RATE_WINDOW = Duration.ofSeconds(10);

    /** One topic's figures; {@code hubs} are the dispatching hubs, in first-seen order. */
    public record TopicStats(String topic, long count, long lastSeenMillis, double ratePerSecond, List<String> hubs) {}

    private static final class Counter {
        long count;
        long last;
        final Deque<Long> recent = new ArrayDeque<>();
        final Set<String> hubs = new LinkedHashSet<>();
    }

    private final LongSupplier clock;
    private final Map<String, Counter> topics = new ConcurrentHashMap<>();
    private volatile Map<String, Long> queueDepth = Map.of();
    private final java.util.concurrent.atomic.AtomicLong dropped = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong version = new java.util.concurrent.atomic.AtomicLong();

    public LiveStats() {
        this(System::currentTimeMillis);
    }

    /** @param clock milliseconds, for tests */
    public LiveStats(LongSupplier clock) {
        this.clock = clock;
    }

    /** Counts one traffic record. Each message is counted once: at the hub that dispatched it. */
    public void onTraffic(Traffic t) {
        boolean dispatched = t.action().equals("dispatch") || t.action().equals("inline");
        if (!dispatched) return; // a route record is a hop of a message that is dispatched later
        Counter c = topics.computeIfAbsent(t.topic(), k -> new Counter());
        long now = clock.getAsLong();
        synchronized (c) {
            c.count++;
            c.last = now;
            c.recent.addLast(now);
            trim(c, now);
            c.hubs.add(t.hub());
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
                    c.recent.size() / (double) RATE_WINDOW.toSeconds(), List.copyOf(c.hubs)));
        }
    }

    /** The hub's queue depth at the last poll, or empty if the hub was not in it. */
    public Optional<Long> queueDepth(String hub) {
        return Optional.ofNullable(queueDepth.get(hub));
    }

    public long dropped() {
        return dropped.get();
    }

    /** Changes each time a message is counted; for cheap "anything new?" checks. */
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
