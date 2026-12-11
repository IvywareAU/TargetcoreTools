package com.ivyware.targetcore.tools.debug;

import com.ivyware.targetcore.tools.debug.DebugModel.Field;
import com.ivyware.targetcore.tools.debug.DebugModel.HeldState;
import com.ivyware.targetcore.tools.debug.DebugModel.Node;
import com.ivyware.targetcore.tools.debug.DebugModel.Stop;
import com.ivyware.targetcore.tools.debug.DebugSession.DebugException;
import com.ivyware.targetcore.tools.debug.HopStack.Frame;
import com.ivyware.targetcore.tools.index.Index;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Break and step (D2) over a {@link DebugSession}: message breakpoints with hub filters,
 * conditions and hit counts (evaluated here, docs/debug-hub-v1.md §5), pause, continue, step,
 * and what a debugger shows for a held pump: its hop stack and the message's variables.
 * Front ends (DAP) only convert these to their own types.
 */
public final class BreakController implements AutoCloseable {
    /** Why a pump is shown as stopped. */
    public enum Reason { BREAKPOINT, STEP, PAUSE }

    /** A pump the editor should show as stopped. */
    public record StopEvent(long thread, Reason reason, List<Integer> breakpoints, String description, Stop stop) {}

    public interface Listener {
        void stopped(StopEvent event);

        /** A stop that qualified for nothing could not be resumed, or similar: worth a console line. */
        void problem(String text);
    }

    /** One breakpoint as the editor gives it. */
    public record Request(String name, String condition, String hitCondition) {}

    /** A variable: a leaf has no children. */
    public record Var(String name, String value, String type, List<Var> children) {}

    private final DebugSession session;
    private final Index index;
    private final Listener listener;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "targetcore-break");
        t.setDaemon(true);
        return t;
    });
    private volatile List<MessageBreakpoint> breakpoints = List.of();
    private final Map<Long, Stop> held = new ConcurrentHashMap<>();
    private final Set<Long> stepping = ConcurrentHashMap.newKeySet();
    private volatile boolean pausing;
    private volatile Map<String, String> hubClasses = Map.of();
    private int nextId = 1;

    public BreakController(DebugSession session, Index index, Listener listener) {
        this.session = session;
        this.index = index;
        this.listener = listener;
        session.setStopListener(this::onStop);
    }

    /** Replaces every breakpoint. Returns them in request order, each verified or not. */
    public synchronized List<MessageBreakpoint> setBreakpoints(List<Request> requests) throws DebugException {
        List<MessageBreakpoint> bps = new ArrayList<>();
        for (Request r : requests) {
            bps.add(MessageBreakpoint.parse(nextId++, r.name(), r.condition(), r.hitCondition(), index));
        }
        List<String> topics = bps.stream().filter(MessageBreakpoint::verified).map(MessageBreakpoint::topic)
                .distinct().toList();
        if (!topics.isEmpty() || !breakpoints.isEmpty()) session.setBreakTopics(topics);
        breakpoints = List.copyOf(bps);
        return breakpoints;
    }

    public List<MessageBreakpoint> breakpoints() {
        return breakpoints;
    }

    /** Called on the link thread for every stop the node pushes. */
    private void onStop(Stop s) {
        List<Integer> hit = new ArrayList<>();
        if (s.reason().equals("break")) {
            for (MessageBreakpoint b : breakpoints) if (b.hit(s)) hit.add(b.id());
        }
        boolean wasStepping = stepping.remove(s.thread());
        Reason reason;
        if (!hit.isEmpty()) {
            reason = Reason.BREAKPOINT;
        } else if (wasStepping || s.reason().equals("step")) {
            reason = Reason.STEP;
        } else if (pausing || s.reason().equals("pause")) {
            reason = Reason.PAUSE;
        } else {
            // A breakpoint topic whose hub, condition or hit count says no: let it through. Not on
            // this thread: the reply to DbgResume arrives on it.
            worker.execute(() -> {
                try {
                    session.continueThread(s.thread());
                } catch (DebugException e) {
                    listener.problem("could not resume pump " + s.thread() + " after a non-qualifying stop: "
                            + e.getMessage());
                }
            });
            return;
        }
        held.put(s.thread(), s);
        listener.stopped(new StopEvent(s.thread(), reason, hit, describe(s, reason, hit), s));
    }

    private String describe(Stop s, Reason reason, List<Integer> hit) {
        String what = HopStack.topicName(s.topic(), index) + " at " + s.hub();
        return switch (reason) {
            case BREAKPOINT -> what + " (breakpoint " + breakpoints.stream().filter(b -> hit.contains(b.id()))
                    .map(MessageBreakpoint::name).findFirst().orElse("?") + ")";
            case STEP -> what + " (step)";
            case PAUSE -> what + " (paused)";
        };
    }

    /** Every pump that may be held stops at its next message. */
    public void pause() throws DebugException {
        session.pause();
        pausing = true;
    }

    public boolean isPausing() {
        return pausing;
    }

    /** Resumes everything: clears pause and steps, keeps the breakpoints. */
    public void continueAll() throws DebugException {
        pausing = false;
        stepping.clear();
        Map<Long, Stop> before = new HashMap<>(held);
        session.continueAll();
        // Every stop known before the request was released by it; one reported meanwhile is still held.
        before.forEach((thread, stop) -> held.remove(thread, stop));
    }

    /** Resumes one pump. */
    public void continueThread(long thread) throws DebugException {
        stepping.remove(thread);
        Stop s = held.remove(thread);
        try {
            session.continueThread(thread);
        } catch (DebugException e) {
            if (s != null) held.putIfAbsent(thread, s);
            throw e;
        }
    }

    /** Delivers the pump's held message and stops the pump at its next one. */
    public void step(long thread) throws DebugException {
        Stop s = held.get(thread);
        if (s == null) throw new DebugException("pump " + thread + " holds no message to step");
        stepping.add(thread);
        held.remove(thread, s);
        try {
            session.step(thread);
        } catch (DebugException e) {
            stepping.remove(thread);
            held.putIfAbsent(thread, s);
            throw e;
        }
    }

    /** Asks the node what it holds and adopts it (for a stop the adapter missed). */
    public HeldState refresh() throws DebugException {
        HeldState h = session.held();
        pausing = h.pausing();
        held.clear();
        h.held().forEach(s -> held.put(s.thread(), s));
        return h;
    }

    public Optional<Stop> held(long thread) {
        return Optional.ofNullable(held.get(thread));
    }

    public Map<Long, Stop> heldPumps() {
        return Map.copyOf(held);
    }

    /** The hop stack of the pump's held message, or a single "waiting" frame. */
    public List<Frame> frames(long thread, String pumpName) {
        Stop s = held.get(thread);
        if (s == null) return HopStack.waiting(pumpName);
        return HopStack.of(s, hubClass(s.hub()), session.recentRoutes(), index);
    }

    /** The class of a hub, from the hub tree (asked again when a hub is new). */
    private String hubClass(String address) {
        String c = hubClasses.get(address);
        if (c != null) return c;
        try {
            Map<String, String> m = new HashMap<>();
            for (Node n : session.tree().nodes()) m.put(n.address(), n.cls());
            hubClasses = Map.copyOf(m);
        } catch (DebugException e) {
            listener.problem("hub tree: " + e.getMessage());
        }
        return hubClasses.get(address);
    }

    /**
     * Edits one field of the pump's held message (v2 §4) and returns the stop as it is now. The
     * node checks the value against the field's type; for a blob, a quoted string is sent as
     * UTF-16 with its NUL (the form AlexTest-style senders use), anything else as hex.
     */
    public Stop edit(long thread, String path, String value) throws DebugException {
        Stop s = held.get(thread);
        if (s == null) throw new DebugException("pump " + thread + " is not held");
        if (!session.canEdit()) {
            throw new DebugException("this node does not serve edits (" + session.writeHint() + ")");
        }
        String type = s.fields().stream().filter(f -> f.path().equals(path)).map(Field::type).findFirst().orElse("");
        String fields = session.edit(s.hold(), List.of(Map.entry(path, wireValue(type, value, session.isCpp23()))));
        Stop n = new Stop(s.hold(), s.thread(), s.hub(), s.action(), s.reason(), s.src(), s.dst(), s.topic(),
                DebugModel.parseFields(fields), fields);
        held.replace(thread, s, n);
        return n;
    }

    /**
     * The field of the pump's held message that {@code expression} names, for a Watch window or a
     * hover (Visual Studio): a field path as the Fields scope shows it ({@code payload},
     * {@code a/b}), with {@code .} accepted for {@code /}. Empty when nothing is held there or no
     * field has that path.
     */
    public Optional<Field> field(long thread, String expression) {
        Stop s = held.get(thread);
        if (s == null || expression == null) return Optional.empty();
        String path = fieldPath(expression);
        return s.fields().stream().filter(f -> f.path().equals(path)).findFirst();
    }

    /** A watch expression as a field path: trimmed, {@code .} read as {@code /}. */
    public static String fieldPath(String expression) {
        return expression.strip().replace('.', '/');
    }

    /** The value as DbgEdit takes it for a cell of {@code type}, from a legacy node. */
    static String wireValue(String type, String value) {
        return wireValue(type, value, false);
    }

    /**
     * The value as DbgEdit takes it for a cell of {@code type}. A quoted string for a blob is
     * UTF-16 with its NUL on a legacy node (what AlexTest-style senders put there) and plain
     * UTF-8 in a C++23 msgkernel image, whose text cells are UTF-8 strings.
     */
    static String wireValue(String type, String value, boolean cpp23) {
        String v = value.strip();
        boolean quoted = v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"");
        String text = quoted ? v.substring(1, v.length() - 1).replace("\\\"", "\"").replace("\\\\", "\\") : v;
        if (type.equals("blob")) {
            if (quoted) {
                byte[] b = cpp23 ? text.getBytes(java.nio.charset.StandardCharsets.UTF_8)
                        : (text + "\0").getBytes(java.nio.charset.StandardCharsets.UTF_16LE);
                return java.util.HexFormat.of().formatHex(b);
            }
            // The value as the Variables view shows it ("14 bytes 6700..."): Visual Studio and VS
            // Code fill the edit box with it, so an unchanged or hex-edited value must go back.
            String hex = v.replaceFirst("^\\d+ bytes\\s+", "");
            hex = hex.startsWith("0x") || hex.startsWith("0X") ? hex.substring(2) : hex;
            return hex.replace(" ", "");
        }
        return text;
    }

    /** The "Message" scope: what the node says about the held message. */
    public static List<Var> messageVars(Stop s, Index index) {
        String name = HopStack.topicName(s.topic(), index);
        return List.of(
                new Var("topic", name.equals(s.topic()) ? s.topic() : name + "  (\"" + s.topic() + "\")", "topic", List.of()),
                new Var("src", s.src(), "address", List.of()),
                new Var("dst", s.dst(), "address", List.of()),
                new Var("hub", s.hub(), "address", List.of()),
                new Var("action", s.action(), "", List.of()),
                new Var("reason", s.reason(), "", List.of()),
                new Var("hold", Long.toString(s.hold()), "", List.of()),
                new Var("pump", Long.toString(s.thread()), "", List.of()));
    }

    /**
     * The "Fields" scope: the decoded payload as a tree, nested items split on '/'. An item that
     * has a value of its own and children shows both.
     */
    public static List<Var> fieldVars(Stop s) {
        final class N {
            final String name;
            String value = "";
            String type = "";
            final Map<String, N> kids = new LinkedHashMap<>();

            N(String name) {
                this.name = name;
            }

            Var var() {
                List<Var> c = kids.values().stream().map(N::var).toList();
                String v = value.isEmpty() && !c.isEmpty() ? "{" + c.size() + " fields}" : value;
                return new Var(name, v, type, c);
            }
        }
        N root = new N("");
        for (Field f : s.fields()) {
            N n = root;
            for (String part : f.path().split("/", -1)) {
                n = n.kids.computeIfAbsent(part, N::new);
            }
            n.value = f.value();
            n.type = f.type();
        }
        return root.kids.values().stream().map(N::var).toList();
    }

    @Override
    public void close() {
        session.setStopListener(null);
        worker.shutdownNow();
        held.clear();
        stepping.clear();
    }
}
