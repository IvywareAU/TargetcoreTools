package com.ivyware.targetcore.tools.debug;

import com.ivyware.targetcore.tools.debug.Records.Record;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Speaks kgn-attach, the C++23 attach agent's line protocol
 * ({@code _NextStep/C++23/libtargetcore/include/targetcore/attach.hpp}), on behalf of the
 * adapter's request/reply protocol (docs/debug-hub-v0.md §5 maps the two).
 *
 * <p>Every client is greeted with {@code hello kgn-attach 1}. When asked to, this side then sends
 * {@code hello 2}: an agent from PLAN-CPP23.md A2 answers {@code hello kgn-attach 2}, a
 * {@code cap} line and {@code end}; an older agent answers {@code error unknown command}, and the
 * link stays on version 1 (PLAN-CPP23.md A1), which serves {@code tree} and {@code watch} only.
 *
 * <ul>
 *   <li>{@code DbgHello}: answered once the version is settled: the agent's hello and its caps
 *       ({@code cap tree watch} for version 1);</li>
 *   <li>{@code DbgTree}: {@code tree}, collecting {@code node}/{@code link} until {@code end};</li>
 *   <li>{@code DbgPumps} (version 2): {@code pumps}, collecting {@code hub}/{@code pump} until
 *       {@code end};</li>
 *   <li>{@code DbgWatch 0|1|2}: {@code watch 0|1|2}, answered by {@code watching} (2: each
 *       {@code msg} also carries its frame in hex, {@code cap image});</li>
 *   <li>{@code DbgBye}: {@code bye}, answered here (the agent just drops the client);</li>
 *   <li>the control verbs (PLAN-CPP23.md A3; offered only by an agent built and started for
 *       them, {@code cap break step}, {@code cap edit inject}):
 *       {@code DbgBreak}'s {@code bp} records become one {@code break <topic>...} line,
 *       {@code DbgPause} is {@code pause}, a {@code DbgResume} record {@code continue all},
 *       {@code continue <thread>} or {@code step <thread>} is {@code resume <that record>},
 *       {@code DbgHeld} is {@code held}, {@code DbgEdit}'s {@code set} records become one
 *       {@code edit <hold> <path> <value>...} line, and each {@code DbgInject} record is one
 *       {@code inject} line, sent in turn and answered with their total;</li>
 *   <li>anything else: {@code error unknown}.</li>
 * </ul>
 *
 * A pushed {@code stop} line (a hub parked by a hold) becomes a {@code DbgStop} record; its
 * fields are the legacy record's, with the hub's uid as the thread.
 *
 * A {@code msg} line becomes a {@code DbgTraffic} record. Version 2 already carries decoded
 * fields; version 1 carries the program's own text, which becomes {@code payload:text=<text>},
 * and its {@code msg} with action {@code dropped} becomes {@code dropped <count>}.
 *
 * <p>Thread-safe: requests come from the link thread, lines from the reader thread.
 */
final class KgnAttach {
    /** The capabilities a version-1 agent serves. */
    static final List<String> V1_CAPS = List.of("tree", "watch");

    private enum Phase { GREETING, ASKING_V2, READY }

    private final Consumer<String> writeLine;
    private final BiConsumer<String, List<Record>> deliver;
    private final boolean askV2;
    private Phase phase = Phase.GREETING;
    private Record hello;
    private List<String> caps = V1_CAPS;
    private boolean helloWanted;
    private String pending;
    private final List<Record> collected = new ArrayList<>();
    /** DbgInject: the lines still to send, and how many were posted so far. */
    private final java.util.ArrayDeque<String> injectQueue = new java.util.ArrayDeque<>();
    private int injected;
    /**
     * Requests abandoned (timed out) while their command line was with the agent, oldest first.
     * The agent answers command lines in order and its answers carry no request name, so the
     * lines up to each one's final answer belong to it and are dropped.
     */
    private final java.util.ArrayDeque<String> stale = new java.util.ArrayDeque<>();

    /** Error codes the agent's control verbs use, passed through as they are (docs/debug-hub-v1.md, v2.md). */
    private static final java.util.Set<String> CODES =
            java.util.Set.of("unknown", "notheld", "nofield", "badvalue", "toolarge", "internal", "unsafe");

    /**
     * @param writeLine sends one command line to the agent (without the {@code \n})
     * @param deliver   receives each adapter-side message: its ID ({@code DbgReply} or
     *                  {@code DbgTraffic}) and its records
     * @param askV2     ask the agent for version 2 after its greeting
     */
    KgnAttach(Consumer<String> writeLine, BiConsumer<String, List<Record>> deliver, boolean askV2) {
        this.writeLine = writeLine;
        this.deliver = deliver;
        this.askV2 = askV2;
    }

    /** One adapter request. At most one is outstanding (AbstractDebugLink guarantees it). */
    synchronized void request(String request, String payload) {
        switch (request) {
            case DebugModel.HELLO -> {
                if (phase == Phase.READY) {
                    replyHello();
                } else {
                    helloWanted = true; // answered when the version is settled
                }
            }
            case DebugModel.TREE -> forward(request, "tree");
            case DebugModel.PUMPS -> {
                if (!caps.contains("pumps")) {
                    reply(request, List.of(Records.record("error", "unknown", "this agent serves no pumps (kgn-attach 1)")));
                    return;
                }
                forward(request, "pumps");
            }
            case DebugModel.WATCH -> {
                String level = payload.strip();
                boolean images = level.equals("2") && caps.contains("image");
                if (!level.equals("0") && !level.equals("1") && !images) {
                    reply(request, List.of(Records.record("error", "unknown", "this agent serves watch 0 and 1 only")));
                    return;
                }
                forward(request, "watch\t" + level);
            }
            case DebugModel.BREAK, DebugModel.PAUSE, DebugModel.RESUME, DebugModel.HELD -> {
                if (!caps.contains("break")) {
                    reply(request, List.of(Records.record("error", "unknown", "this agent serves no breakpoints")));
                    return;
                }
                List<Record> in = Records.parse(payload);
                switch (request) {
                    case DebugModel.BREAK -> forward(request, line("break",
                            in.stream().filter(r -> r.kind().equals("bp")).map(r -> r.field(0)).toList()));
                    case DebugModel.PAUSE -> forward(request, "pause");
                    case DebugModel.RESUME -> {
                        if (in.isEmpty()) {
                            reply(request, List.of(Records.record("error", "badvalue", "DbgResume needs one record")));
                            return;
                        }
                        List<String> f = new ArrayList<>();
                        f.add(in.getFirst().kind());
                        f.addAll(in.getFirst().fields());
                        forward(request, line("resume", f));
                    }
                    default -> forward(request, "held");
                }
            }
            case DebugModel.EDIT -> {
                if (!caps.contains("edit")) {
                    reply(request, List.of(Records.record("error", "unknown", "this agent serves no edits")));
                    return;
                }
                List<String> f = new ArrayList<>();
                for (Record r : Records.parse(payload)) {
                    if (r.kind().equals("set")) f.addAll(List.of(r.field(0), r.field(1), r.field(2)));
                }
                forward(request, line("edit", f));
            }
            case DebugModel.INJECT -> {
                if (!caps.contains("inject")) {
                    reply(request, List.of(Records.record("error", "unknown", "this agent serves no inject")));
                    return;
                }
                injectQueue.clear();
                injected = 0;
                for (Record r : Records.parse(payload)) {
                    if (r.kind().equals("inject")) injectQueue.add(line("inject", r.fields()));
                }
                if (injectQueue.isEmpty()) {
                    reply(request, List.of(Records.record("injected", 0)));
                    return;
                }
                forward(request, injectQueue.poll());
            }
            case DebugModel.BYE -> {
                writeLine.accept("bye");
                reply(request, List.of(Records.record("bye")));
            }
            default -> reply(request, List.of(Records.record("error", "unknown", "kgn-attach does not serve " + request)));
        }
    }

    /** A command line: the verb and its fields, escaped and tab-separated. */
    private static String line(String verb, List<String> fields) {
        StringBuilder b = new StringBuilder(verb);
        for (String f : fields) b.append('\t').append(Records.escape(f));
        return b.toString();
    }

    private void forward(String request, String line) {
        pending = request;
        collected.clear();
        writeLine.accept(line);
    }

    /**
     * The request waiting now was abandoned by the link (it timed out). Its answer, when it comes,
     * is dropped rather than taken for the next request's, and an inject's remaining lines are
     * not sent.
     */
    synchronized void abandon() {
        if (helloWanted) helloWanted = false; // answered locally: no line is out
        if (pending == null) return;
        stale.addLast(pending);
        pending = null;
        collected.clear();
        injectQueue.clear();
    }

    /** True when {@code kind} is the last line the agent sends for {@code request}'s command. */
    private static boolean ends(String request, String kind) {
        return kind.equals("error") || switch (request) {
            case DebugModel.TREE, DebugModel.PUMPS, DebugModel.HELD -> kind.equals("end");
            case DebugModel.WATCH -> kind.equals("watching");
            case DebugModel.PAUSE -> kind.equals("pausing");
            case DebugModel.BREAK -> kind.equals("armed");
            case DebugModel.RESUME -> kind.equals("resumed");
            case DebugModel.EDIT -> kind.equals("edited");
            case DebugModel.INJECT -> kind.equals("injected");
            default -> true;
        };
    }

    /** One line from the agent, without its {@code \n}. */
    synchronized void onLine(String line) {
        List<Record> parsed = Records.parse(line);
        if (parsed.isEmpty()) return;
        Record r = parsed.getFirst();
        if (phase != Phase.READY && negotiate(r)) return;
        boolean pushed = switch (r.kind()) {
            case "stop", "msg", "dropped", "pong" -> true;
            default -> false;
        };
        if (!pushed && !stale.isEmpty()) {
            // Part of an abandoned request's answer: not the request waiting now.
            if (ends(stale.peekFirst(), r.kind())) stale.pollFirst();
            return;
        }
        switch (r.kind()) {
            case "node", "link" -> {
                if (DebugModel.TREE.equals(pending)) collected.add(r);
            }
            case "hub", "pump" -> {
                if (DebugModel.PUMPS.equals(pending)) collected.add(r);
            }
            case "end" -> {
                if (DebugModel.TREE.equals(pending) || DebugModel.PUMPS.equals(pending) || DebugModel.HELD.equals(pending)) {
                    reply(pending, List.copyOf(collected));
                }
            }
            case "watching" -> {
                if (DebugModel.WATCH.equals(pending)) reply(DebugModel.WATCH, List.of(r));
            }
            case "pausing" -> {
                if (DebugModel.PAUSE.equals(pending)) reply(pending, List.of(r));
                else if (DebugModel.HELD.equals(pending)) collected.add(r);
            }
            case "held" -> {
                if (DebugModel.HELD.equals(pending)) collected.add(r);
            }
            case "armed" -> {
                if (DebugModel.BREAK.equals(pending)) reply(pending, List.of(r));
            }
            case "resumed" -> {
                if (DebugModel.RESUME.equals(pending)) reply(pending, List.of(r));
            }
            case "edited" -> {
                if (DebugModel.EDIT.equals(pending)) reply(pending, List.of(r));
            }
            case "injected" -> {
                if (DebugModel.INJECT.equals(pending)) {
                    injected += (int) r.longField(0);
                    String next = injectQueue.poll();
                    if (next != null) {
                        writeLine.accept(next);
                    } else {
                        reply(pending, List.of(Records.record("injected", injected)));
                    }
                }
            }
            case "stop" -> deliver.accept(DebugModel.STOP, List.of(r));
            case "error" -> {
                if (pending != null) {
                    String code = r.field(0);
                    String text = r.fields().size() > 1 ? String.join(": ", r.fields().subList(1, r.fields().size())) : "";
                    if (DebugModel.INJECT.equals(pending)) {
                        injectQueue.clear();
                        text = text + " (" + injected + " posted before it)";
                    }
                    reply(pending, List.of(CODES.contains(code)
                            ? Records.record("error", code, text)
                            : Records.record("error", "unknown", String.join(": ", r.fields()))));
                }
            }
            case "msg" -> deliver.accept(DebugModel.TRAFFIC, List.of(version() >= 2 ? r : traffic(r)));
            case "dropped" -> deliver.accept(DebugModel.TRAFFIC, List.of(r));
            default -> { } // pong, and record kinds a later agent adds
        }
    }

    /** The greeting and the version question. True when the line was part of them. */
    private boolean negotiate(Record r) {
        switch (phase) {
            case GREETING -> {
                if (!r.kind().equals("hello")) return false;
                hello = r;
                if (askV2) {
                    phase = Phase.ASKING_V2;
                    writeLine.accept("hello\t2");
                } else {
                    ready();
                }
                return true;
            }
            case ASKING_V2 -> {
                switch (r.kind()) {
                    case "hello" -> hello = r;
                    case "cap" -> caps = List.copyOf(r.fields());
                    case "end" -> ready();
                    case "error" -> ready(); // an agent before A2: stay on version 1
                    default -> {
                        return false; // e.g. a msg: not part of the answer
                    }
                }
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    private void ready() {
        phase = Phase.READY;
        if (version() < 2) caps = V1_CAPS;
        if (helloWanted) {
            helloWanted = false;
            replyHello();
        }
    }

    private int version() {
        return hello == null ? 1 : (int) hello.longField(1);
    }

    /** The agent closed the pipe: a request still waiting fails now rather than timing out. */
    synchronized void onClosed() {
        Record gone = Records.record("error", "gone", "the program closed the kgn-attach connection");
        if (helloWanted) {
            helloWanted = false;
            reply(DebugModel.HELLO, List.of(gone));
        }
        injectQueue.clear();
        if (pending != null) reply(pending, List.of(gone));
    }

    /** The agent's hello, or null before it arrives. */
    synchronized Record hello() {
        return hello;
    }

    private void replyHello() {
        List<Record> out = new ArrayList<>();
        out.add(hello);
        out.add(new Record("cap", caps));
        reply(DebugModel.HELLO, out);
    }

    private void reply(String request, List<Record> records) {
        List<Record> out = new ArrayList<>(records.size() + 2);
        out.add(Records.record("re", request, 1));
        out.addAll(records);
        out.add(Records.record("end"));
        if (request.equals(pending)) {
            pending = null;
            collected.clear();
        }
        deliver.accept(DebugModel.REPLY, out);
    }

    /** A version-1 {@code msg seq hub action src dst topic payload note} in the adapter's form. */
    static Record traffic(Record v1) {
        if (v1.field(2).equals("dropped")) {
            return Records.record("dropped", v1.field(7));
        }
        String payload = v1.field(6);
        String fields = payload.isEmpty() ? ""
                : "payload:text=" + payload.replace(";", "\\;").replace("=", "\\=");
        return Records.record("msg", v1.field(0), v1.field(1), v1.field(2), v1.field(3), v1.field(4),
                v1.field(5), fields, v1.field(7));
    }
}
