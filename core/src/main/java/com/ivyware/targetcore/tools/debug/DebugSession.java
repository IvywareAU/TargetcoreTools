package com.ivyware.targetcore.tools.debug;

import com.ivyware.targetcore.tools.debug.DebugModel.Dropped;
import com.ivyware.targetcore.tools.debug.DebugModel.HeldState;
import com.ivyware.targetcore.tools.debug.DebugModel.Hello;
import com.ivyware.targetcore.tools.debug.DebugModel.HubStat;
import com.ivyware.targetcore.tools.debug.DebugModel.Link;
import com.ivyware.targetcore.tools.debug.DebugModel.Node;
import com.ivyware.targetcore.tools.debug.DebugModel.Pump;
import com.ivyware.targetcore.tools.debug.DebugModel.Snapshot;
import com.ivyware.targetcore.tools.debug.DebugModel.Stop;
import com.ivyware.targetcore.tools.debug.DebugModel.Traffic;
import com.ivyware.targetcore.tools.debug.DebugModel.Tree;
import com.ivyware.targetcore.tools.debug.Records.Record;
import com.ivyware.targetcore.tools.index.Index;
import com.ivyware.targetcore.tools.index.Model.MessageIdDef;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * A session with one node's debug hub: attach, snapshots, traffic, detach (v0), and the v1
 * break-and-step requests.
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

    /** How many {@code route} records are kept for hop stacks (v1 §5). */
    static final int ROUTE_HISTORY = 512;
    /** How many traffic records of any action are kept for {@link #follow}. */
    static final int TRAFFIC_HISTORY = 4096;

    private final DebugLink link;
    private final Deque<Traffic> routes = new ArrayDeque<>();
    private final Deque<Traffic> recent = new ArrayDeque<>();
    private final Index index;
    private Hello hello;
    private Set<String> caps = Set.of();
    private volatile boolean watching;
    private volatile int watchLevel;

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
        // Version 1 is the C++23 attach agent's own; a legacy debug hub must speak version 2, the
        // grammar this adapter reads its pumps, holds and stops in.
        Set<Integer> versions = link.isCpp23() ? DebugModel.VERSIONS : Set.of(DebugModel.VERSION);
        if (!hello.protocol().equals(DebugModel.PROTOCOL) || !versions.contains(hello.version())) {
            throw new DebugException("node speaks " + hello.protocol() + " " + hello.version()
                    + ", this adapter speaks " + DebugModel.PROTOCOL + " " + versions);
        }
        caps = DebugModel.caps(reply);
        return hello;
    }

    public Hello hello() {
        return hello;
    }

    /** True for a C++23 program's attach agent (see {@link DebugLink#isCpp23}). */
    public boolean isCpp23() {
        return link.isCpp23();
    }

    /** How to start a node so that it serves edit and inject, for messages. */
    public String writeHint() {
        return isCpp23()
                ? "build libtargetcore with MSCS_ATTACH_HOLD and MSCS_ATTACH_WRITE, and start the program with KGN_ATTACH and KGN_ATTACH_WRITE=1"
                : "start it with P2P_DEBUG_HUB_WRITE=1";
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
        watch(on ? 1 : 0, listener);
    }

    /**
     * {@code DbgWatch <level>}: 0 off, 1 the tail, 2 the tail with each message's image (v2 §3,
     * needs {@code cap image}).
     */
    public void watch(int level, TrafficListener listener) throws DebugException {
        requireCap("watch");
        if (level == 2) requireCap("image");
        if (level < 0 || level > 2) throw new DebugException("watch level is 0, 1 or 2");
        if (level > 0) {
            link.setTrafficListener(records -> deliver(records, listener));
        }
        List<Record> reply = call(DebugModel.WATCH, Integer.toString(level));
        boolean now = reply.stream().anyMatch(r -> r.kind().equals("watching") && r.field(0).equals(Integer.toString(level)));
        if (!now) throw new DebugException("node replied " + reply + " to watch " + level);
        watching = level > 0;
        watchLevel = level;
        if (level == 0) link.setTrafficListener(null);
    }

    /** The current watch level (0 when not watching). */
    public int watchLevel() {
        return watching ? watchLevel : 0;
    }

    /** The wire literal of a {@code P2Pmsg_} name, from the index. */
    public Optional<String> literalOf(String name) {
        if (index == null) return Optional.empty();
        return index.definitionsOf(name).stream().map(MessageIdDef::wireLiteral).filter(l -> l != null).findFirst();
    }

    /** True when the node serves {@code DbgEdit} (v2: {@code cap edit}). */
    public boolean canEdit() {
        return caps.contains("edit");
    }

    /** True when the node serves {@code DbgInject} (v2: {@code cap inject}). */
    public boolean canInject() {
        return caps.contains("inject");
    }

    /**
     * Edits a held message (v2 §4): every {@code path -> value} applies, or none does. Returns
     * the edited message's {@code fields} text.
     */
    public String edit(long hold, List<Map.Entry<String, String>> edits) throws DebugException {
        requireCap("edit");
        if (edits.isEmpty()) throw new DebugException("nothing to edit");
        String payload = Records.format(edits.stream()
                .map(e -> Records.record("set", hold, e.getKey(), e.getValue())).toList());
        for (Record r : call(DebugModel.EDIT, payload)) {
            if (r.kind().equals("edited")) return r.field(1);
        }
        throw new DebugException("DbgEdit: no 'edited' record in the reply");
    }

    /** One message to inject (v2 §5); empty strings take the node's defaults. */
    public record Inject(String kind, String hub, String src, String dst, String topic, String data) {
        public static Inject image(String hub, String hex) {
            return new Inject("image", hub, "", "", "", hex);
        }

        public static Inject text(String hub, String topic, String text, String src) {
            return new Inject("text", hub, src, "", topic, text);
        }

        public static Inject hex(String hub, String topic, String hex, String src) {
            return new Inject("hex", hub, src, "", topic, hex);
        }
    }

    /** Posts messages into the node in order (v2 §5). Returns how many were posted. */
    public int inject(List<Inject> messages) throws DebugException {
        requireCap("inject");
        String payload = Records.format(messages.stream()
                .map(m -> Records.record("inject", m.kind(), m.hub(), m.src(), m.dst(), m.topic(), m.data())).toList());
        return (int) single(call(DebugModel.INJECT, payload), "injected");
    }

    public boolean isWatching() {
        return watching;
    }

    private void deliver(List<Record> records, TrafficListener listener) {
        for (Record r : records) {
            Traffic.of(r).ifPresent(t -> {
                if (t.isHop()) remember(t);
                synchronized (recent) {
                    recent.addLast(t);
                    while (recent.size() > TRAFFIC_HISTORY) recent.removeFirst();
                }
                listener.onTraffic(new TrafficEvent(t, definitionOf(t.topic())));
            });
            Dropped.of(r).ifPresent(d -> listener.onDropped(d.count()));
        }
    }

    private void remember(Traffic t) {
        synchronized (routes) {
            routes.addLast(t);
            while (routes.size() > ROUTE_HISTORY) routes.removeFirst();
        }
    }

    /** Every traffic record seen while watching, oldest first (at most {@link #TRAFFIC_HISTORY}). */
    public List<Traffic> recentTraffic() {
        synchronized (recent) {
            return List.copyOf(recent);
        }
    }

    /**
     * One message's way through the program, from the traffic seen while watching: its send (or
     * the first record seen of it), each hop, and its delivery or refusal. {@code what} is a
     * sequence number or a topic; a topic picks the latest message with that topic. The message
     * is told apart by source, destination, topic and payload: kgn-attach 1 carries no message ID,
     * so two identical messages in flight at once would interleave. Empty when nothing matches.
     */
    public List<Traffic> follow(String what) {
        List<Traffic> all = recentTraffic();
        int anchor = -1;
        if (what.matches("\\d+")) {
            long seq = Long.parseLong(what);
            for (int i = 0; i < all.size(); i++) if (all.get(i).seq() == seq) anchor = i;
        } else {
            for (int i = all.size() - 1; i >= 0 && anchor < 0; i--) {
                Traffic t = all.get(i);
                if (t.topic().equals(what) && isOrigin(t)) anchor = i;
            }
            for (int i = all.size() - 1; i >= 0 && anchor < 0; i--) if (all.get(i).topic().equals(what)) anchor = i;
        }
        if (anchor < 0) return List.of();
        Traffic a = all.get(anchor);
        int start = anchor;
        if (!isOrigin(a)) {
            // Walk back to the first record of this message (its source's send, or the earliest
            // record seen: a kgn-attach 2 hub that posts straight to its parent has no send).
            for (int i = anchor - 1; i >= 0; i--) {
                Traffic t = all.get(i);
                if (!sameMessage(t, a)) continue;
                if (t.isDelivery() || t.action().equals("refused")) break; // an earlier message like it
                start = i;
                if (isOrigin(t)) break;
            }
        }
        List<Traffic> out = new ArrayList<>();
        for (int i = start; i < all.size(); i++) {
            Traffic t = all.get(i);
            if (!sameMessage(t, a)) continue;
            out.add(t);
            if (t.isDelivery() || t.action().equals("refused")) break;
        }
        return out;
    }

    /** The source's own send: where a message starts (a router's send is a hop). */
    private static boolean isOrigin(Traffic t) {
        return t.action().equals("send") && !t.isHop();
    }

    private static boolean sameMessage(Traffic x, Traffic y) {
        return x.topic().equals(y.topic()) && x.src().equals(y.src()) && x.dst().equals(y.dst())
                && (x.rawFields().equals(y.rawFields()) || isPayloadOf(x, y) || isPayloadOf(y, x));
    }

    /**
     * Whether {@code own} is a program's own event for the message the runtime reports as
     * {@code decoded}. A program publishes the payload alone, which a kgn-attach 2 agent sends as
     * {@code payload:text=7} (nothing for an empty payload); the runtime's record has every field
     * of the image: {@code topic:string=key;payload:string=7}.
     */
    private static boolean isPayloadOf(Traffic own, Traffic decoded) {
        String payload;
        if (own.rawFields().isEmpty()) {
            payload = "";
        } else if (own.fields().size() == 1 && own.fields().getFirst().path().equals("payload")
                && own.fields().getFirst().type().equals("text")) {
            payload = own.fields().getFirst().value();
        } else {
            return false;
        }
        return decoded.fields().stream().anyMatch(f -> f.path().equals("payload") && f.value().equals(payload));
    }

    /** The {@code route} records seen while watching, oldest first (at most {@link #ROUTE_HISTORY}). */
    public List<Traffic> recentRoutes() {
        synchronized (routes) {
            return List.copyOf(routes);
        }
    }

    // ---- v1: break and step (docs/debug-hub-v1.md) -------------------------------------------

    /** Whether the node serves holds ({@code cap break step}). */
    public boolean canBreak() {
        return caps.contains("break") && caps.contains("step");
    }

    /**
     * Receives every stop the node pushes. Called on the link thread: the listener must not wait
     * there for a request's reply.
     */
    public void setStopListener(Consumer<Stop> listener) {
        link.setStopListener(listener == null ? null
                : records -> records.stream().map(Stop::of).flatMap(Optional::stream).forEach(listener));
    }

    /** Replaces the node's breakpoint set with {@code topics} (wire literals). Returns how many are armed. */
    public int setBreakTopics(Collection<String> topics) throws DebugException {
        requireCap("break");
        String payload = Records.format(topics.stream().distinct().map(t -> Records.record("bp", t)).toList());
        return (int) single(call(DebugModel.BREAK, payload), "armed");
    }

    /** Every pump that may be held stops at its next dispatch. */
    public void pause() throws DebugException {
        requireCap("break");
        single(call(DebugModel.PAUSE, ""), "pausing");
    }

    /** Clears pause and pending steps and resumes every held pump. Returns how many resumed. */
    public int continueAll() throws DebugException {
        return resume("continue", "all");
    }

    /** Resumes one pump (0 or 1 resumed: a pump that is not held is a no-op). */
    public int continueThread(long thread) throws DebugException {
        return resume("continue", Long.toString(thread));
    }

    /** Dispatches the pump's held message and stops it at its next one. */
    public int step(long thread) throws DebugException {
        requireCap("step");
        return resume("step", Long.toString(thread));
    }

    private int resume(String mode, String thread) throws DebugException {
        requireCap("break");
        return (int) single(call(DebugModel.RESUME, Records.format(List.of(Records.record(mode, thread)))), "resumed");
    }

    /** The node's held pumps and whether pause is set. */
    public HeldState held() throws DebugException {
        requireCap("break");
        List<Record> reply = call(DebugModel.HELD, "");
        boolean pausing = reply.stream().anyMatch(r -> r.kind().equals("pausing") && r.field(0).equals("1"));
        return new HeldState(pausing, reply.stream().map(Stop::of).flatMap(Optional::stream).toList());
    }

    private static long single(List<Record> reply, String kind) throws DebugException {
        return reply.stream().filter(r -> r.kind().equals(kind)).findFirst()
                .orElseThrow(() -> new DebugException("expected '" + kind + "' in reply " + reply)).longField(0);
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
