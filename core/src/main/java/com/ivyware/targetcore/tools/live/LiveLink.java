package com.ivyware.targetcore.tools.live;

import com.ivyware.targetcore.tools.debug.DebugLink;
import com.ivyware.targetcore.tools.debug.DebugModel.Hello;
import com.ivyware.targetcore.tools.debug.DebugSession;
import com.ivyware.targetcore.tools.debug.DebugSession.DebugException;
import com.ivyware.targetcore.tools.debug.DebugSession.TrafficEvent;
import com.ivyware.targetcore.tools.debug.DebugSession.TrafficListener;
import com.ivyware.targetcore.tools.index.Index;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * The language server's own attachment to a node (L3): a {@link DebugSession} that watches
 * traffic into {@link LiveStats} and polls {@code DbgPumps} for queue depths. A node takes one
 * adapter at a time (debug-hub v0 §1), so this can't run while the debugger is attached.
 * A C++23 node (kgn-attach) is polled for {@code tree} too, every {@link #TREE_EVERY} polls, for
 * the live hubs per class (PLAN-CPP23.md N3); a request the node's {@code cap} lacks is never sent,
 * so a kgn-attach 1 program (no {@code pumps}) stays attached.
 */
public final class LiveLink implements AutoCloseable {
    public static final long POLL_MS = 2000;
    /** The tree is polled on the first poll and then every this many: 10 s. */
    public static final int TREE_EVERY = 5;

    private final DebugSession session;
    private final LiveStats stats;
    private final Hello hello;
    private final ScheduledExecutorService poller;
    private final Consumer<String> log;
    private volatile Runnable onChange = () -> { };
    private volatile Runnable onLost = () -> { };
    private volatile boolean closed;
    private long seenVersion; // 0: nothing counted yet
    private int polls;

    private LiveLink(DebugSession session, LiveStats stats, Hello hello, Consumer<String> log) {
        this.session = session;
        this.stats = stats;
        this.hello = hello;
        this.log = log;
        this.poller = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "targetcore-live");
            t.setDaemon(true);
            return t;
        });
    }

    /** Attaches over {@code link}, turns the traffic tail on and starts polling. */
    public static LiveLink attach(DebugLink link, Index index, LiveStats stats, Consumer<String> log) throws DebugException {
        DebugSession s = new DebugSession(link, index);
        Hello hello;
        try {
            hello = s.attach();
            LiveLink l = new LiveLink(s, stats, hello, log);
            s.watch(true, new TrafficListener() {
                @Override
                public void onTraffic(TrafficEvent event) {
                    stats.onTraffic(event.traffic());
                }

                @Override
                public void onDropped(long count) {
                    stats.onDropped(count);
                }
            });
            l.start();
            return l;
        } catch (DebugException | RuntimeException e) {
            s.close();
            throw e;
        }
    }

    private void start() {
        poller.scheduleWithFixedDelay(this::poll, 0, POLL_MS, TimeUnit.MILLISECONDS);
    }

    private void poll() {
        if (closed) return;
        try {
            if (session.caps().contains("pumps")) stats.onPumps(session.pumps());
            if (session.caps().contains("tree") && session.isCpp23() && polls % TREE_EVERY == 0) stats.onTree(session.tree());
            polls++;
            long v = stats.version();
            if (v != seenVersion) {
                seenVersion = v;
                onChange.run();
            }
        } catch (DebugException e) {
            if (closed) return;
            log.accept("live link lost: " + e.getMessage());
            closed = true;
            poller.shutdown();
            session.close();
            onLost.run();
        } catch (RuntimeException e) {
            log.accept("live poll failed: " + e);
        }
    }

    /** Called (on the poll thread, at most every {@link #POLL_MS}) when new traffic was counted. */
    public void setOnChange(Runnable r) {
        onChange = r == null ? () -> { } : r;
    }

    /** Called once if the node stops answering. */
    public void setOnLost(Runnable r) {
        onLost = r == null ? () -> { } : r;
    }

    public Hello hello() {
        return hello;
    }

    public LiveStats stats() {
        return stats;
    }

    public boolean isClosed() {
        return closed;
    }

    /** Stops polling, then detaches ({@code DbgWatch 0}, {@code DbgBye}). The node keeps running. */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        poller.shutdown();
        try {
            poller.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        session.detach();
    }
}
