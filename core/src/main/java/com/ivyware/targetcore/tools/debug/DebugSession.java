package com.ivyware.targetcore.tools.debug;

import com.ivyware.targetcore.tools.debug.DebugModel.Dropped;
import com.ivyware.targetcore.tools.debug.DebugModel.Hello;
import com.ivyware.targetcore.tools.debug.DebugModel.HubStat;
import com.ivyware.targetcore.tools.debug.DebugModel.Link;
import com.ivyware.targetcore.tools.debug.DebugModel.Node;
import com.ivyware.targetcore.tools.debug.DebugModel.Pump;
import com.ivyware.targetcore.tools.debug.DebugModel.Snapshot;
import com.ivyware.targetcore.tools.debug.DebugModel.Traffic;
import com.ivyware.targetcore.tools.debug.DebugModel.Tree;
import com.ivyware.targetcore.tools.debug.Records.Record;
import com.ivyware.targetcore.tools.index.Index;
import com.ivyware.targetcore.tools.index.Model.MessageIdDef;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * An observe-only session with one node's debug hub: attach, snapshots, traffic, detach.
 * Traffic topics (wire literals) are mapped to the {@code P2Pmsg_} definitions of an optional
 * source index, so the editor can show the macro name and jump to it.
 */
public final class DebugSession implements AutoCloseable {
    public static final Duration REQUEST_TIMEOUT = DebugLink.REQUEST_TIMEOUT;

    /** One traffic record, with the definition of its topic when the index knows it. */
    public record TrafficEvent(Traffic traffic, Optional<MessageIdDef> definition) {
        /** The macro name if known, else the wire literal. */
        public String topicName() {
            return definition.map(MessageIdDef::macroName).orElse(traffic.topic());
        }
    }

    /** What the session reports while watching. */
    public interface TrafficListener {
        void onTraffic(TrafficEvent event);

        void onDropped(long count);
    }

    private final DebugLink link;
    private final Index index;
    private Hello hello;
    private Set<String> caps = Set.of();
    private volatile boolean watching;

    /** @param index source index for topic names, or null */
    public DebugSession(DebugLink link, Index index) {
        this.link = link;
        this.index = index;
    }

    /** Sends {@code DbgHello} and checks the protocol and version. */
    public Hello attach() throws DebugException {
        List<Record> reply = call(DebugModel.HELLO, "");
        hello = reply.stream().map(Hello::of).flatMap(Optional::stream).findFirst()
                .orElseThrow(() -> new DebugException("no hello in reply: " + reply));
        if (!hello.protocol().equals(DebugModel.PROTOCOL) || hello.version() != DebugModel.VERSION) {
            throw new DebugException("node speaks " + hello.protocol() + " " + hello.version()
                    + ", this adapter speaks " + DebugModel.PROTOCOL + " " + DebugModel.VERSION);
        }
        caps = DebugModel.caps(reply);
        return hello;
    }

    public Hello hello() {
        return hello;
    }

    public Set<String> caps() {
        return caps;
    }

    public Tree tree() throws DebugException {
        requireCap("tree");
        List<Record> reply = call(DebugModel.TREE, "");
        return new Tree(reply.stream().map(Node::of).flatMap(Optional::stream).toList(),
                reply.stream().map(Link::of).flatMap(Optional::stream).toList());
    }

    public Snapshot pumps() throws DebugException {
        requireCap("pumps");
        List<Record> reply = call(DebugModel.PUMPS, "");
        return new Snapshot(reply.stream().map(HubStat::of).flatMap(Optional::stream).toList(),
                reply.stream().map(Pump::of).flatMap(Optional::stream).toList());
    }

    /** Turns the traffic tail on or off. While on, every batch is reported to {@code listener}. */
    public void watch(boolean on, TrafficListener listener) throws DebugException {
        requireCap("watch");
        if (on) {
            link.setTrafficListener(records -> deliver(records, listener));
        }
        List<Record> reply = call(DebugModel.WATCH, on ? "1" : "0");
        boolean now = reply.stream().anyMatch(r -> r.kind().equals("watching") && r.field(0).equals("1"));
        if (now != on) throw new DebugException("node replied " + reply + " to watch " + (on ? 1 : 0));
        watching = on;
        if (!on) link.setTrafficListener(null);
    }

    public boolean isWatching() {
        return watching;
    }

    private void deliver(List<Record> records, TrafficListener listener) {
        for (Record r : records) {
            Traffic.of(r).ifPresent(t -> listener.onTraffic(new TrafficEvent(t, definitionOf(t.topic()))));
            Dropped.of(r).ifPresent(d -> listener.onDropped(d.count()));
        }
    }

    /** The {@code P2Pmsg_} definition whose wire literal is {@code topic}, if the index has one. */
    public Optional<MessageIdDef> definitionOf(String topic) {
        if (index == null) return Optional.empty();
        List<MessageIdDef> defs = index.definitionsWithLiteral(topic);
        return defs.isEmpty() ? Optional.empty() : Optional.of(defs.getFirst());
    }

    /**
     * Ends the session: {@code DbgBye} (best effort, bounded wait), then closes the link. The
     * node keeps running.
     */
    public void detach() {
        try {
            if (watching) watch(false, null);
        } catch (DebugException e) {
            // the node or link is already gone; closing is all that is left
        }
        try {
            link.request(DebugModel.BYE, "").get(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            // best effort
        } finally {
            watching = false;
            link.close();
        }
    }

    @Override
    public void close() {
        detach();
    }

    private void requireCap(String cap) throws DebugException {
        if (hello == null) throw new DebugException("not attached");
        if (!caps.contains(cap)) throw new DebugException("the node does not serve '" + cap + "' (cap " + caps + ")");
    }

    private List<Record> call(String request, String payload) throws DebugException {
        try {
            // The link times the request out itself (and forgets it); the extra second is a backstop.
            List<Record> reply = link.request(request, payload)
                    .get(REQUEST_TIMEOUT.toMillis() + 1000, TimeUnit.MILLISECONDS);
            List<String> errors = new ArrayList<>();
            reply.stream().map(DebugModel.Error::of).flatMap(Optional::stream)
                    .forEach(e -> errors.add(e.code() + ": " + e.text()));
            if (!errors.isEmpty()) throw new DebugException(request + " failed: " + String.join("; ", errors));
            return reply;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DebugException(request + " interrupted");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof TimeoutException) {
                throw new DebugException(request + ": no reply in " + REQUEST_TIMEOUT.toSeconds() + " s");
            }
            throw new DebugException(request + " failed: " + e.getCause().getMessage());
        } catch (TimeoutException e) {
            throw new DebugException(request + ": no reply in " + REQUEST_TIMEOUT.toSeconds() + " s");
        }
    }

    /** A request failed, timed out, or the node said no. */
    public static final class DebugException extends Exception {
        private static final long serialVersionUID = 1L;

        public DebugException(String message) {
            super(message);
        }
    }
}
