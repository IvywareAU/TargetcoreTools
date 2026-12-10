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
              help        this list""";

    private final DebugSession session;

    public DebugConsole(DebugSession session) {
        this.session = session;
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
        return switch (cmd) {
            case "", "help", "?" -> HELP;
            case "tree" -> tree(session.tree());
            case "pumps", "threads" -> pumps(session.pumps());
            case "queues" -> queues(session.pumps());
            case "held" -> session.canBreak() ? held(session.held(), session)
                    : "this node serves no breakpoints (observe only)";
            case "watch on", "watch", "watch 1" -> {
                session.watch(true, listener);
                yield "watching: traffic is shown below as it is routed";
            }
            case "watch off", "watch 0" -> {
                session.watch(false, null);
                yield "stopped watching";
            }
            default -> "unknown command '" + expression.strip() + "'\n" + HELP;
        };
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
