package com.ivyware.targetcore.tools.debug;

import com.ivyware.targetcore.tools.debug.DebugModel.Field;
import com.ivyware.targetcore.tools.debug.DebugModel.HubStat;
import com.ivyware.targetcore.tools.debug.DebugModel.Node;
import com.ivyware.targetcore.tools.debug.DebugModel.Pump;
import com.ivyware.targetcore.tools.debug.DebugModel.Snapshot;
import com.ivyware.targetcore.tools.debug.DebugModel.Traffic;
import com.ivyware.targetcore.tools.debug.DebugModel.Tree;
import com.ivyware.targetcore.tools.debug.DebugSession.DebugException;
import com.ivyware.targetcore.tools.debug.DebugSession.TrafficEvent;
import com.ivyware.targetcore.tools.index.Model.SourceLoc;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * What a debugger front end shows for a session's observing side: pump threads, console commands
 * and traffic lines (breaks and steps are {@link BreakController}'s). Front ends (DAP) only
 * convert these to their own types.
 */
public final class DebugConsole {
    /** A pump shown as a debugger thread. */
    public record ThreadInfo(int id, String name) {}

    /** A traffic line, with the source location of its message ID when known. */
    public record Line(String text, Optional<SourceLoc> source) {}

    /** Threads that appeared and disappeared between two snapshots. */
    public record ThreadDiff(List<ThreadInfo> started, List<ThreadInfo> exited) {
        public boolean isEmpty() {
            return started.isEmpty() && exited.isEmpty();
        }
    }

    public static final String HELP = """
            Commands:
              tree        hubs in the node and their links
              pumps       pump threads with queue depth, timers and dispatch counts
              queues      queue depth per hub
              held        pumps the node holds at a message, and whether it is pausing
              watch on    tail routed traffic here, with decoded fields
              watch off   stop the tail
              follow <topic|seq>
                          one message's way through the program, hop by hop, from the traffic
                          seen while watching (a topic picks its latest message)
              inject <hub> <topic> "text" [from <src>]
                          post a message with a text payload (UTF-16, as AlexTest sends) to a hub
              inject <hub> <topic> hex <bytes> [from <src>]
                          the same with a raw payload in hex
              inject again <seq|topic> [to <hub>]
                          post a message seen while watching once more, as it was, to the hub
                          that handled it (or to <hub>); the only inject a C++23 program takes
                          (legacy: needs the image, so record while watching)
              record <file>
                          record every delivered message, with its image, to a trace file
              record stop stop recording
              replay <file> [fast]
                          post a trace's messages into this node, each to the hub that handled
                          it, keeping the recorded gaps (at most 5 s) unless fast
              help        this list
            A C++23 program attached by its pipe (kgn-attach 1) serves tree and watch only: its hubs
            are the threads, and nothing can be held, edited or injected. One built with
            MSCS_ATTACH_HOLD (and _WRITE) and started with KGN_ATTACH (and KGN_ATTACH_WRITE=1) serves
            breakpoints, step, edit and inject: a held hub is parked, and the others keep running.
            Edit a held message's fields in the Variables view (Set Value).
            inject, record and replay need a node started with P2P_DEBUG_HUB_WRITE=1 (record: any v2 node).""";

    private final DebugSession session;
    /** The user's "watch on" and the front end's listener for it. */
    private volatile boolean showing;
    private volatile DebugSession.TrafficListener shown;
    private volatile TraceFile.Recorder recorder;
    private final java.util.function.LongConsumer sleeper;

    public DebugConsole(DebugSession session) {
        this(session, ms -> {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    /** @param sleeper waits between replayed messages; tests pass a recorder of the gaps */
    public DebugConsole(DebugSession session, java.util.function.LongConsumer sleeper) {
        this.session = session;
        this.sleeper = sleeper;
    }

    /** One thread per pump: {@code <hub> pump <id> [<func>] queue=<depth>}. */
    public static List<ThreadInfo> threads(Snapshot s) {
        List<ThreadInfo> out = new ArrayList<>();
        for (Pump p : s.pumps()) {
            String func = p.func().isEmpty() ? "" : " [" + p.func() + "]";
            out.add(new ThreadInfo((int) p.pumpId(),
                    p.hubAddress() + " pump " + p.pumpId() + func + " queue=" + p.depth()));
        }
        return out;
    }

    /**
     * One thread per hub, for a node without pump figures (kgn-attach 1): {@code <address>
     * [<class>]}. The thread ID is the hub's uid, which its {@code stop} records name. A hub with
     * no uid, or one an earlier hub already has, gets an ID no hub's uid uses.
     */
    public static List<ThreadInfo> threads(Tree t) {
        // Every real uid first, so a made-up ID can never take one from a hub later in the tree.
        int[] ids = new int[t.nodes().size()];
        java.util.Set<Integer> used = new java.util.HashSet<>();
        for (int i = 0; i < ids.length; i++) {
            long uid = t.nodes().get(i).uid();
            ids[i] = uid > 0 && uid <= Integer.MAX_VALUE && used.add((int) uid) ? (int) uid : -1;
        }
        int next = 1;
        List<ThreadInfo> out = new ArrayList<>();
        for (int i = 0; i < ids.length; i++) {
            Node n = t.nodes().get(i);
            int id = ids[i];
            if (id < 0) {
                do id = 1_000_000 + next++; while (used.contains(id));
                used.add(id);
            }
            out.add(new ThreadInfo(id, n.address() + (n.cls().isEmpty() ? "" : " [" + n.cls() + "]")));
        }
        return out;
    }

    /** The threads of whatever the node serves: pumps (v2) or hubs from the tree (v1). */
    public static List<ThreadInfo> threads(DebugSession session) throws DebugException {
        return session.caps().contains("pumps") ? threads(session.pumps()) : threads(session.tree());
    }

    private static String hubs(Tree t) {
        StringBuilder b = new StringBuilder(t.nodes().size() + " hubs (no pump figures from this node):\n");
        for (ThreadInfo th : threads(t)) b.append("  ").append(th.name()).append('\n');
        return b.toString().stripTrailing();
    }

    /** The {@code follow} command: one message's hops, oldest first. */
    String follow(String what) {
        if (what.isEmpty()) return "follow <topic|seq>: which message?";
        List<Traffic> chain = session.follow(what);
        if (chain.isEmpty()) {
            return "nothing seen for '" + what + "'" + (session.watchLevel() == 0 ? " (the tail is off: 'watch on' first)" : "");
        }
        Traffic first = chain.getFirst();
        Traffic last = chain.getLast();
        StringBuilder b = new StringBuilder();
        b.append(first.topic()).append(first.fields().isEmpty() ? "" : " " + first.fields().stream()
                        .map(Field::toString).collect(Collectors.joining(", ", "{", "}")))
                .append(" from ").append(first.src()).append(" to ").append(first.dst()).append(", ")
                .append(chain.stream().filter(Traffic::isHop).count()).append(" hop(s), ")
                .append(last.isDelivery() ? "handled at " + last.hub()
                        : last.action().equals("refused") ? "refused at " + last.hub() + (last.note().isEmpty() ? "" : ": " + last.note())
                        : "not delivered yet (last seen at " + last.hub() + ")")
                .append('\n');
        int w = chain.stream().mapToInt(t -> t.hub().length()).max().orElse(0);
        for (Traffic t : chain) {
            b.append(String.format("  #%-6d %-" + w + "s  %-8s%s%n", t.seq(), t.hub(), t.action(),
                    t.note().isEmpty() || t.isDelivery() ? "" : (t.action().equals("refused") ? " " : " next ") + t.note()));
        }
        return b.toString().stripTrailing();
    }

    /** Thread started/exited by pump id. A renamed thread (queue depth changed) is neither. */
    public static ThreadDiff diff(List<ThreadInfo> before, List<ThreadInfo> after) {
        var b = before.stream().collect(Collectors.toMap(ThreadInfo::id, t -> t, (x, y) -> x, LinkedHashMap::new));
        var a = after.stream().collect(Collectors.toMap(ThreadInfo::id, t -> t, (x, y) -> x, LinkedHashMap::new));
        return new ThreadDiff(a.values().stream().filter(t -> !b.containsKey(t.id())).toList(),
                b.values().stream().filter(t -> !a.containsKey(t.id())).toList());
    }

    /** {@code → <hub> <action> <topic> {fields}  (src -> dst)}. */
    public static Line line(TrafficEvent e) {
        Traffic t = e.traffic();
        StringBuilder b = new StringBuilder();
        b.append("→ ").append(t.hub()).append(' ').append(t.action()).append(' ').append(e.topicName());
        b.append(' ').append(t.fields().stream().map(Field::toString).collect(Collectors.joining(", ", "{", "}")));
        b.append("  (").append(t.src()).append(" -> ").append(t.dst());
        if (!t.note().isEmpty()) b.append(", next hop ").append(t.note());
        b.append(')');
        return new Line(b.toString(), e.definition().map(d -> d.loc()));
    }

    public static String dropped(long count) {
        return "… " + count + " traffic event(s) dropped by the node (its ring was full)";
    }

    /** Runs a console command. Traffic for {@code watch on} goes to {@code listener}. */
    public String evaluate(String expression, DebugSession.TrafficListener listener) throws DebugException {
        String cmd = expression.strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        String raw = expression.strip();
        String verb = cmd.contains(" ") ? cmd.substring(0, cmd.indexOf(' ')) : cmd;
        String rest = raw.contains(" ") ? raw.substring(raw.indexOf(' ') + 1).strip() : "";
        switch (verb) {
            case "inject" -> {
                return inject(rest);
            }
            case "record" -> {
                return record(rest, listener);
            }
            case "replay" -> {
                return replay(rest);
            }
            case "follow" -> {
                return follow(rest);
            }
            default -> { }
        }
        return switch (cmd) {
            case "", "help", "?" -> HELP;
            case "tree" -> tree(session.tree());
            case "pumps", "threads" -> session.caps().contains("pumps") ? pumps(session.pumps()) : hubs(session.tree());
            case "queues" -> session.caps().contains("pumps") ? queues(session.pumps())
                    : "this node serves no queue figures (kgn-attach " + session.hello().version() + ")";
            case "held" -> session.canBreak() ? held(session.held(), session)
                    : "this node serves no breakpoints (observe only)";
            case "watch on", "watch", "watch 1" -> {
                showing = true;
                shown = listener;
                applyWatch();
                yield "watching: traffic is shown below as it is routed";
            }
            case "watch off", "watch 0" -> {
                showing = false;
                applyWatch();
                yield recorder == null ? "stopped watching" : "stopped showing traffic (still recording)";
            }
            default -> "unknown command '" + expression.strip() + "'\n" + HELP;
        };
    }

    // ---- D3: inject, record, replay (debug-hub-v2.md) ------------------------------------

    /** Watch level from what is wanted: 2 while recording, 1 while showing, else off. */
    private synchronized void applyWatch() throws DebugException {
        // A C++23 program that can inject is watched with images while showing too: a frame is
        // the only thing it injects, so 'inject again' needs what was seen. A legacy node keeps
        // level 1 (its text and hex inject need no image).
        boolean images = session.isCpp23() && session.canInject() && session.caps().contains("image");
        int level = recorder != null ? 2 : !showing ? 0 : images ? 2 : 1;
        if (level == 0) {
            if (session.watchLevel() != 0) session.watch(0, null);
            return;
        }
        session.watch(level, new DebugSession.TrafficListener() {
            @Override
            public void onTraffic(TrafficEvent e) {
                DebugSession.TrafficListener l = shown;
                if (showing && l != null) l.onTraffic(e);
                TraceFile.Recorder r = recorder;
                if (r != null) r.add(e.traffic());
            }

            @Override
            public void onDropped(long count) {
                DebugSession.TrafficListener l = shown;
                if (showing && l != null) l.onDropped(count);
            }
        });
    }

    private static final java.util.regex.Pattern INJECT = java.util.regex.Pattern.compile(
            "(?s)(\\S+)\\s+(\\S+)\\s+(?:\"((?:[^\"\\\\]|\\\\.)*)\"|hex\\s+([0-9A-Fa-fx ]+?))(?:\\s+from\\s+(\\S+))?\\s*");

    private String inject(String args) throws DebugException {
        if (!session.canInject()) {
            return "this node does not serve inject (" + session.writeHint() + ")";
        }
        var again = AGAIN.matcher(args);
        if (again.matches()) return injectAgain(again.group(1), again.group(2));
        var m = INJECT.matcher(args);
        if (!m.matches()) return "usage: inject <hub> <topic> \"text\" [from <src>] | inject <hub> <topic> hex <bytes> [from <src>]";
        String hub = m.group(1);
        String topic = wireTopic(m.group(2));
        String src = m.group(5) == null ? "" : m.group(5);
        DebugSession.Inject msg = m.group(3) != null
                ? DebugSession.Inject.text(hub, topic, m.group(3).replace("\\\"", "\"").replace("\\\\", "\\"), src)
                : DebugSession.Inject.hex(hub, topic, m.group(4).replace(" ", ""), src);
        session.inject(List.of(msg));
        return "injected " + topic + " into " + hub + (src.isEmpty() ? "" : " from " + src);
    }

    private static final java.util.regex.Pattern AGAIN =
            java.util.regex.Pattern.compile("(?s)again\\s+(\\S+)(?:\\s+to\\s+(\\S+))?\\s*");

    /**
     * Posts a delivered message seen while watching once more, from its image: {@code what} is
     * its sequence number, or a topic (its latest delivery). It goes to the hub that handled it,
     * or to {@code hub}.
     */
    private String injectAgain(String what, String hub) throws DebugException {
        List<DebugModel.Traffic> seen = session.recentTraffic().stream()
                .filter(DebugModel.Traffic::isDelivery).toList();
        String topic = wireTopic(what);
        DebugModel.Traffic t = null;
        for (int i = seen.size() - 1; i >= 0 && t == null; i--) {
            DebugModel.Traffic x = seen.get(i);
            if (Long.toString(x.seq()).equals(what) || x.topic().equals(topic)) t = x;
        }
        if (t == null) return "no delivered message " + what + " seen while watching ('watch on' first)";
        if (t.image().isEmpty()) {
            return "message #" + t.seq() + " was seen without its image (this node serves no images, or it was over 4 KB)";
        }
        String to = hub == null ? t.hub() : hub;
        session.inject(List.of(DebugSession.Inject.image(to, t.image())));
        return "injected #" + t.seq() + " " + t.topic() + " again into " + to;
    }

    /** A {@code P2Pmsg_X} name becomes its wire literal when the index knows it. */
    private String wireTopic(String name) {
        return session.literalOf(name).orElse(name);
    }

    private synchronized String record(String args, DebugSession.TrafficListener listener) throws DebugException {
        String a = args.strip();
        if (a.isEmpty() || a.equalsIgnoreCase("stop") || a.equalsIgnoreCase("off")) {
            TraceFile.Recorder r = recorder;
            if (r == null) return a.isEmpty() ? "usage: record <file> | record stop" : "not recording";
            recorder = null;
            applyWatch();
            try {
                r.close();
            } catch (java.io.IOException e) {
                return "recording stopped, but closing " + r.file() + " failed: " + e.getMessage();
            }
            return "recorded " + r.messages() + " message(s) to " + r.file() + " (" + r.withImage()
                    + " with an image" + (r.messages() > r.withImage() ? "; the rest were over 4 KB and can't be replayed" : "") + ")";
        }
        if (recorder != null) return "already recording to " + recorder.file();
        if (!session.caps().contains("image")) return "this node does not serve message images (cap image, debug-hub v2)";
        java.nio.file.Path file = java.nio.file.Path.of(unquote(a));
        try {
            recorder = TraceFile.Recorder.open(file, session.hello().exe(), System::currentTimeMillis);
        } catch (java.io.IOException e) {
            return "cannot record to " + file + ": " + e.getMessage();
        }
        if (shown == null) shown = listener;
        try {
            applyWatch();
        } catch (DebugException e) {
            try {
                recorder.close();
            } catch (java.io.IOException ignored) {
                // reporting the watch failure
            }
            recorder = null;
            throw e;
        }
        return "recording every delivered message to " + file + "; 'record stop' to end";
    }

    private String replay(String args) throws DebugException {
        String a = args.strip();
        boolean fast = false;
        if (a.toLowerCase(Locale.ROOT).endsWith(" fast")) {
            fast = true;
            a = a.substring(0, a.length() - 5).strip();
        }
        if (a.isEmpty()) return "usage: replay <file> [fast]";
        if (!session.canInject()) return "this node does not serve inject (" + session.writeHint() + ")";
        java.nio.file.Path file = java.nio.file.Path.of(unquote(a));
        List<TraceFile.Entry> entries;
        try {
            entries = TraceFile.read(file);
        } catch (java.io.IOException e) {
            return "cannot read " + file + ": " + e.getMessage();
        }
        TraceFile.Replayed r = TraceFile.replay(session, entries, fast, sleeper);
        return "replayed " + r.posted() + " of " + r.total() + " message(s) from " + file
                + (r.skipped() > 0 ? " (" + r.skipped() + " skipped: recorded without an image)" : "");
    }

    /** Whether a recording is running (for tests and front ends). */
    public boolean isRecording() {
        return recorder != null;
    }

    /** Stops a recording, if any; for detach. */
    public void close() {
        TraceFile.Recorder r = recorder;
        recorder = null;
        if (r != null) {
            try {
                r.close();
            } catch (java.io.IOException e) {
                // detaching
            }
        }
    }

    private static String unquote(String s) {
        return s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"") ? s.substring(1, s.length() - 1) : s;
    }

    static String held(DebugModel.HeldState h, DebugSession s) {
        StringBuilder b = new StringBuilder(h.pausing() ? "pausing: every pump stops at its next message\n" : "");
        for (DebugModel.Stop x : h.held()) {
            String topic = s.definitionOf(x.topic()).map(d -> d.macroName()).orElse(x.topic());
            b.append("pump ").append(x.thread()).append(" at ").append(x.hub()).append(": ").append(topic)
                    .append(' ').append(x.fields().stream().map(Field::toString).collect(Collectors.joining(", ", "{", "}")))
                    .append("  (").append(x.reason()).append(", hold ").append(x.hold()).append(", from ")
                    .append(x.src()).append(")\n");
        }
        if (h.held().isEmpty()) b.append("no pump is held");
        return b.toString().stripTrailing();
    }

    static String tree(Tree t) {
        StringBuilder b = new StringBuilder();
        for (Node n : t.nodes()) {
            b.append("  ".repeat(Math.max(0, n.hops()))).append(n.address())
                    .append("  (").append(n.cls()).append(")\n");
        }
        b.append(t.nodes().size()).append(" hubs, ").append(t.links().size()).append(" links");
        return b.toString();
    }

    static String pumps(Snapshot s) {
        StringBuilder b = new StringBuilder(String.format("%-28s %8s %-24s %6s %6s %10s%n",
                "hub", "pump", "func", "queue", "timers", "dispatched"));
        for (Pump p : s.pumps()) {
            b.append(String.format("%-28s %8d %-24s %6d %6d %10d%n",
                    p.hubAddress(), p.pumpId(), p.func(), p.depth(), p.timers(), p.dispatched()));
        }
        return b.toString().stripTrailing();
    }

    static String queues(Snapshot s) {
        StringBuilder b = new StringBuilder(String.format("%-28s %6s %9s %9s %5s%n",
                "hub", "queue", "accepted", "throttled", "pumps"));
        for (HubStat h : s.hubs()) {
            b.append(String.format("%-28s %6d %9d %9d %5d%n",
                    h.address(), h.queDepth(), h.accepted(), h.throttled(), h.pumpsMax()));
        }
        return b.toString().stripTrailing();
    }
}
