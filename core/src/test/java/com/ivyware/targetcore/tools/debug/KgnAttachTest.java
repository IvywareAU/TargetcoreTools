package com.ivyware.targetcore.tools.debug;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ivyware.targetcore.tools.debug.DebugConsole.ThreadInfo;
import com.ivyware.targetcore.tools.debug.DebugModel.Traffic;
import com.ivyware.targetcore.tools.debug.DebugSession.DebugException;
import com.ivyware.targetcore.tools.debug.DebugSession.TrafficEvent;
import com.ivyware.targetcore.tools.debug.Records.Record;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** PLAN-CPP23.md A1 and A2: kgn-attach spoken for the adapter, without a pipe. */
class KgnAttachTest {
    static final String HELLO = "hello\tkgn-attach\t1\t19284\tC:\\\\calc\\\\calculator.exe\tcalc";

    /** Records each message the translator delivers, as text. */
    static final class Sink {
        final List<String> lines = new ArrayList<>();
        final List<String> out = new ArrayList<>();
        final KgnAttach v1;

        Sink() {
            this(false);
        }

        Sink(boolean askV2) {
            v1 = new KgnAttach(lines::add, (id, recs) -> out.add(id + " " + recs), askV2);
        }
    }

    @Test
    void helloIsAnsweredFromTheConnectLineWithTheV1Caps() {
        Sink s = new Sink();
        s.v1.request(DebugModel.HELLO, "");
        assertEquals(List.of(), s.out, "nothing until the agent's hello arrives");
        s.v1.onLine(HELLO);
        assertEquals(List.of("DbgReply [re\tDbgHello\t1, hello\tkgn-attach\t1\t19284\tC:\\calc\\calculator.exe\tcalc, cap\ttree\twatch, end]"),
                s.out);
        assertEquals(List.of(), s.lines, "hello sends nothing to the agent");

        s.out.clear();
        s.v1.request(DebugModel.HELLO, "");
        assertEquals(1, s.out.size(), "a later hello is answered at once");
    }

    @Test
    void treeWatchAndByeTranslateToV1Commands() {
        Sink s = new Sink();
        s.v1.onLine(HELLO);
        s.v1.request(DebugModel.TREE, "");
        s.v1.onLine("node\t1\tcalc\tcalc\tcalc::router_hub\t0");
        s.v1.onLine("link\tcalc\tcalc.alu");
        s.v1.onLine("end");
        s.v1.request(DebugModel.WATCH, "1");
        s.v1.onLine("watching\t1");
        s.v1.request(DebugModel.BYE, "");
        assertEquals(List.of("tree", "watch\t1", "bye"), s.lines);
        assertEquals(List.of(
                "DbgReply [re\tDbgTree\t1, node\t1\tcalc\tcalc\tcalc::router_hub\t0, link\tcalc\tcalc.alu, end]",
                "DbgReply [re\tDbgWatch\t1, watching\t1, end]",
                "DbgReply [re\tDbgBye\t1, bye, end]"), s.out);
    }

    @Test
    void requestsV1DoesNotServeAreRefusedWithoutReachingTheAgent() {
        Sink s = new Sink();
        s.v1.onLine(HELLO);
        s.v1.request(DebugModel.PUMPS, "");
        s.v1.request(DebugModel.WATCH, "2");
        assertEquals(List.of(), s.lines);
        assertEquals(2, s.out.size());
        assertTrue(s.out.get(0).startsWith("DbgReply [re\tDbgPumps\t1, error\tunknown\t"), s.out.get(0));
        assertTrue(s.out.get(1).startsWith("DbgReply [re\tDbgWatch\t1, error\tunknown\t"), s.out.get(1));
    }

    @Test
    void agentErrorsAndAClosedPipeFailTheWaitingRequest() {
        Sink s = new Sink();
        s.v1.request(DebugModel.TREE, "");
        s.v1.onLine("error\tunknown command\ttree");
        s.v1.request(DebugModel.WATCH, "1");
        s.v1.onClosed();
        assertEquals(List.of("DbgReply [re\tDbgTree\t1, error\tunknown\tunknown command: tree, end]",
                "DbgReply [re\tDbgWatch\t1, error\tgone\tthe program closed the kgn-attach connection, end]"), s.out);
    }

    @Test
    void msgLinesBecomeTrafficWithTheTextPayloadAsOneField() {
        Sink s = new Sink();
        s.v1.onLine("msg\t2\tcalc.keyboard.key_7\tsend\tcalc.keyboard.key_7\tcalc.alu\tkey\t7\tcalc.keyboard");
        s.v1.onLine("msg\t9\tcalc.mem\thandle\tcalc.alu\tcalc.mem\tmem\tstore:a=b;c\t");
        s.v1.onLine("msg\t0\t\tdropped\t\t\t\t\t17");
        s.v1.onLine("pong");
        assertEquals(List.of(
                "DbgTraffic [msg\t2\tcalc.keyboard.key_7\tsend\tcalc.keyboard.key_7\tcalc.alu\tkey\tpayload:text=7\tcalc.keyboard]",
                "DbgTraffic [msg\t9\tcalc.mem\thandle\tcalc.alu\tcalc.mem\tmem\tpayload:text=store:a\\=b\\;c\t]",
                "DbgTraffic [dropped\t17]"), s.out);
        Traffic t = Traffic.of(Records.parse(Records.format(List.of(KgnAttach.traffic(
                Records.parse("msg\t9\td\thandle\ts\td\tmem\tstore:a=b;c\t").getFirst())))).getFirst()).orElseThrow();
        assertEquals("store:a=b;c", t.fields().getFirst().value(), "the payload survives the field escapes");
        assertTrue(t.isDelivery(), "a handle at its destination");
    }

    // ---- version 2 (A2) ---------------------------------------------------------------------

    static final String HELLO_2 = "hello\tkgn-attach\t2\t4242\t/opt/webd\t";

    @Test
    void versionTwoIsAskedForAndItsCapsAreTheAgents() {
        Sink s = new Sink(true);
        s.v1.request(DebugModel.HELLO, "");
        s.v1.onLine(HELLO);
        assertEquals(List.of("hello\t2"), s.lines, "asked right after the greeting");
        assertEquals(List.of(), s.out, "hello waits for the answer");
        s.v1.onLine(HELLO_2);
        s.v1.onLine("cap\ttree\tpumps\twatch\tdecode");
        s.v1.onLine("end");
        assertEquals(List.of("DbgReply [re\tDbgHello\t1, hello\tkgn-attach\t2\t4242\t/opt/webd\t, cap\ttree\tpumps\twatch\tdecode, end]"),
                s.out);

        s.out.clear();
        s.v1.request(DebugModel.PUMPS, "");
        s.v1.onLine("hub\t2\troot.a\t0\t0\t0\t1");
        s.v1.onLine("pump\t2\t2\troot.a\tworker 0\tweb::gate\t0\t0\t0");
        s.v1.onLine("end");
        assertEquals(List.of("DbgReply [re\tDbgPumps\t1, hub\t2\troot.a\t0\t0\t0\t1, pump\t2\t2\troot.a\tworker 0\tweb::gate\t0\t0\t0, end]"),
                s.out);

        s.out.clear();
        s.v1.onLine("msg\t7\troot.a\thandle\tgw\troot.a\tWebRequest\tpath:string=/x\t");
        s.v1.onLine("dropped\t3");
        assertEquals(List.of("DbgTraffic [msg\t7\troot.a\thandle\tgw\troot.a\tWebRequest\tpath:string=/x\t]",
                "DbgTraffic [dropped\t3]"), s.out, "version 2 records pass through as they are");
    }

    @Test
    void anAgentBeforeA2RefusesVersionTwoAndTheLinkStaysOnOne() {
        Sink s = new Sink(true);
        s.v1.onLine(HELLO);
        s.v1.onLine("error\tunknown command\thello");
        s.v1.request(DebugModel.HELLO, "");
        assertEquals(List.of("DbgReply [re\tDbgHello\t1, hello\tkgn-attach\t1\t19284\tC:\\calc\\calculator.exe\tcalc, cap\ttree\twatch, end]"),
                s.out);
        s.out.clear();
        s.v1.request(DebugModel.PUMPS, "");
        assertTrue(s.out.getFirst().startsWith("DbgReply [re\tDbgPumps\t1, error\tunknown\t"), s.out.getFirst());
        assertEquals(List.of("hello\t2"), s.lines, "pumps never reaches a v1 agent");
    }

    @Test
    void aProgramThatExitsBeforeAnsweringFailsTheHelloAtOnce() {
        Sink s = new Sink(true);
        s.v1.request(DebugModel.HELLO, "");
        s.v1.onClosed();
        assertTrue(s.out.getFirst().startsWith("DbgReply [re\tDbgHello\t1, error\tgone\t"), s.out.toString());
    }

    // ---- a whole session over v1, against a scripted agent -------------------------------

    /** An agent that answers v1 commands from a script; its pushes go through the same translator. */
    static final class ScriptedLink extends AbstractDebugLink {
        final KgnAttach v1;
        final List<String> tree;
        final List<String> commands = new CopyOnWriteArrayList<>();

        ScriptedLink(List<String> tree) {
            this(tree, false);
        }

        /** {@code v2}: the agent grants {@code hello 2}, so its {@code msg} fields arrive as sent. */
        ScriptedLink(List<String> tree, boolean v2) {
            this.tree = tree;
            v1 = new KgnAttach(this::agent, (id, recs) -> received(id, Records.formatUtf8(recs)), v2);
            v1.onLine(HELLO);
        }

        private void agent(String line) {
            commands.add(line);
            switch (line) {
                case "tree" -> {
                    tree.forEach(v1::onLine);
                    v1.onLine("end");
                }
                case "hello\t2" -> {
                    v1.onLine("hello\tkgn-attach\t2\t19284\tC:\\\\calc\\\\calculator.exe\tcalc");
                    v1.onLine("cap\ttree\twatch\tdecode");
                    v1.onLine("end");
                }
                case "watch\t1" -> v1.onLine("watching\t1");
                case "watch\t0" -> v1.onLine("watching\t0");
                default -> { }
            }
        }

        void push(String line) {
            v1.onLine(line);
        }

        @Override
        protected void send(String request, String payload) {
            v1.request(request, payload);
        }

        @Override
        protected void closeTransport() { }

        @Override
        public boolean isCpp23() {
            return true; // a C++23 program's agent, as KgnAttachLink says
        }
    }

    static final List<String> TREE = List.of(
            "node\t1\tcalc\tcalc\tcalc::router_hub\t0",
            "node\t32\tcalc.alu\tcalc.alu\tcalc::alu_hub\t1",
            "node\t2\tcalc.keyboard\tcalc.keyboard\tcalc::router_hub\t1",
            "node\t3\tcalc.keyboard.key_7\tcalc.keyboard.key_7\tcalc::key_hub\t2",
            "link\tcalc\tcalc.alu", "link\tcalc\tcalc.keyboard", "link\tcalc.keyboard\tcalc.keyboard.key_7");

    /** The trace calculator.exe published for one '7' key press (11 Dec 2026), first five records. */
    static final List<String> KEY_7 = List.of(
            "msg\t1\tcalc.keyboard.key_7\thandle\tshell\tcalc.keyboard.key_7\tpress\t\t",
            "msg\t2\tcalc.keyboard.key_7\tsend\tcalc.keyboard.key_7\tcalc.alu\tkey\t7\tcalc.keyboard",
            "msg\t3\tcalc.keyboard\tforward\tcalc.keyboard.key_7\tcalc.alu\tkey\t7\tcalc",
            "msg\t4\tcalc\tforward\tcalc.keyboard.key_7\tcalc.alu\tkey\t7\tcalc.alu",
            "msg\t5\tcalc.alu\thandle\tcalc.keyboard.key_7\tcalc.alu\tkey\t7\t",
            "msg\t6\tcalc.alu\tsend\tcalc.alu\tcalc.indicator\tdisplay\t7\tcalc");

    @Test
    void aSessionOverV1SeesHubsAsThreadsAndFollowsAKeyPress() throws Exception {
        ScriptedLink link = new ScriptedLink(TREE);
        DebugSession s = new DebugSession(link, null);
        var hello = s.attach();
        assertEquals(1, hello.version());
        assertEquals(19284, hello.pid());
        assertEquals("C:\\calc\\calculator.exe", hello.exe());
        assertEquals(java.util.Set.of("tree", "watch"), s.caps());
        assertTrue(!s.canBreak() && !s.canEdit() && !s.canInject());

        List<ThreadInfo> threads = DebugConsole.threads(s);
        assertEquals(List.of(new ThreadInfo(1, "calc [calc::router_hub]"), new ThreadInfo(32, "calc.alu [calc::alu_hub]"),
                new ThreadInfo(2, "calc.keyboard [calc::router_hub]"), new ThreadInfo(3, "calc.keyboard.key_7 [calc::key_hub]")), threads);
        assertThrows(DebugException.class, s::pumps, "v1 serves no pumps");

        DebugConsole console = new DebugConsole(s);
        List<TrafficEvent> seen = new CopyOnWriteArrayList<>();
        Consumer<TrafficEvent> add = seen::add;
        DebugSession.TrafficListener listener = new DebugSession.TrafficListener() {
            @Override public void onTraffic(TrafficEvent e) { add.accept(e); }
            @Override public void onDropped(long count) { }
        };
        assertTrue(console.evaluate("watch on", listener).startsWith("watching"));
        KEY_7.forEach(link::push);
        long deadline = System.currentTimeMillis() + 5000;
        while (seen.size() < KEY_7.size() && System.currentTimeMillis() < deadline) Thread.sleep(10);
        assertEquals(KEY_7.size(), seen.size());

        List<Traffic> chain = s.follow("key");
        assertEquals(List.of("calc.keyboard.key_7 send", "calc.keyboard forward", "calc forward", "calc.alu handle"),
                chain.stream().map(t -> t.hub() + " " + t.action()).toList());
        assertEquals(chain, s.follow("4"), "following from a hop finds the same message");
        assertEquals(2, s.recentRoutes().size(), "forward hops are remembered for hop stacks");

        String followed = console.evaluate("follow key", listener);
        assertTrue(followed.startsWith("key {payload=7} from calc.keyboard.key_7 to calc.alu, 2 hop(s), handled at calc.alu"), followed);
        assertTrue(followed.contains("#3      calc.keyboard        forward  next calc"), followed);
        assertTrue(console.evaluate("follow nope", listener).startsWith("nothing seen for 'nope'"));
        assertTrue(console.evaluate("threads", listener).startsWith("4 hubs"));
        assertTrue(console.evaluate("queues", listener).contains("kgn-attach 1"));

        s.detach();
        assertEquals(List.of("tree", "watch\t1", "tree", "watch\t0", "bye"), link.commands, "detach stops the tail, then says bye");
    }

    /**
     * Key 7 as the A3 calculator's runtime reports it (kgn-attach 2, captured 11 Dec 2026): every
     * hub on the route posts, handles and, if it is a router, sends on. The key hub posts straight
     * to its parent, so there is no source send.
     */
    static final List<String> KEY_7_V2 = List.of(
            "msg\t3\tcalc.keyboard\tpost\tcalc.keyboard.key_7\tcalc.alu\tkey\ttopic:string=key;payload:string=7\t",
            "msg\t4\tcalc.keyboard\thandle\tcalc.keyboard.key_7\tcalc.alu\tkey\ttopic:string=key;payload:string=7\t",
            "msg\t5\tcalc.keyboard\tsend\tcalc.keyboard.key_7\tcalc.alu\tkey\ttopic:string=key;payload:string=7\tcalc",
            "msg\t6\tcalc\tpost\tcalc.keyboard.key_7\tcalc.alu\tkey\ttopic:string=key;payload:string=7\t",
            "msg\t7\tcalc\thandle\tcalc.keyboard.key_7\tcalc.alu\tkey\ttopic:string=key;payload:string=7\t",
            "msg\t8\tcalc\tsend\tcalc.keyboard.key_7\tcalc.alu\tkey\ttopic:string=key;payload:string=7\tcalc.alu",
            "msg\t9\tcalc.alu\tpost\tcalc.keyboard.key_7\tcalc.alu\tkey\ttopic:string=key;payload:string=7\t",
            "msg\t10\tcalc.alu\thandle\tcalc.keyboard.key_7\tcalc.alu\tkey\ttopic:string=key;payload:string=7\t",
            "msg\t11\tcalc.alu\tsend\tcalc.alu\tcalc.indicator\tdisplay\ttopic:string=display;payload:string=7\tcalc");

    @Test
    void aKgnAttach2GraphSendIsFollowedThroughEveryRouter() throws Exception {
        ScriptedLink link = new ScriptedLink(TREE);
        DebugSession s = new DebugSession(link, null);
        s.attach();
        DebugConsole console = new DebugConsole(s);
        List<TrafficEvent> seen = new CopyOnWriteArrayList<>();
        DebugSession.TrafficListener listener = new DebugSession.TrafficListener() {
            @Override public void onTraffic(TrafficEvent e) { seen.add(e); }
            @Override public void onDropped(long count) { }
        };
        console.evaluate("watch on", listener);
        KEY_7_V2.forEach(link::push);
        long deadline = System.currentTimeMillis() + 5000;
        while (seen.size() < KEY_7_V2.size() && System.currentTimeMillis() < deadline) Thread.sleep(10);
        assertEquals(KEY_7_V2.size(), seen.size());

        List<Traffic> all = s.recentTraffic();
        assertEquals(List.of(10L), all.stream().filter(Traffic::isDelivery).map(Traffic::seq).toList(),
                "only the handle at the destination is a delivery");
        assertEquals(List.of(4L, 7L), all.stream().filter(Traffic::isPassThrough).map(Traffic::seq).toList());
        assertEquals(List.of(5L, 8L), all.stream().filter(Traffic::isHop).map(Traffic::seq).toList(),
                "a router's send is a hop; the alu's own send of display is a new message's start");

        List<Long> chain = s.follow("key").stream().map(Traffic::seq).toList();
        assertEquals(List.of(3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L), chain);
        assertEquals(chain, s.follow("5").stream().map(Traffic::seq).toList(), "from a router's send");
        assertEquals(chain, s.follow("7").stream().map(Traffic::seq).toList(), "from a pass-through");
        String followed = console.evaluate("follow key", listener);
        assertTrue(followed.contains(" from calc.keyboard.key_7 to calc.alu, 2 hop(s), handled at calc.alu\n"), followed);
        assertTrue(followed.contains("#5      calc.keyboard  send     next calc"), followed);

        // The hop stack of a message held at calc.alu: the two routers, newest first.
        var stop = new DebugModel.Stop(1, 32, "calc.alu", "handle", "break", "calc.keyboard.key_7", "calc.alu", "key",
                List.of(), "");
        List<String> frames = HopStack.of(stop, "calc::alu_hub", s.recentRoutes(), null).stream().map(HopStack.Frame::name).toList();
        assertEquals(List.of("routed by calc to calc.alu", "routed by calc.keyboard to calc"),
                frames.stream().filter(f -> f.startsWith("routed by")).toList(), frames.toString());
        s.detach();
    }

    /**
     * Calculator served by its own agent (its commit 3c53711), key 7, at kgn-attach 2: the key
     * hub's send and the root's refusal are the program's own events, the rest the runtime's.
     */
    @Test
    void aProgramsOwnEventsAndTheRuntimesAreOneMessage() throws Exception {
        ScriptedLink link = new ScriptedLink(TREE, true);
        DebugSession s = new DebugSession(link, null);
        s.attach();
        DebugConsole console = new DebugConsole(s);
        List<TrafficEvent> seen = new CopyOnWriteArrayList<>();
        DebugSession.TrafficListener listener = new DebugSession.TrafficListener() {
            @Override public void onTraffic(TrafficEvent e) { seen.add(e); }
            @Override public void onDropped(long count) { }
        };
        console.evaluate("watch on", listener);
        String key = "\tcalc.keyboard.key_7\tcalc.alu\tkey\t";
        String image = "topic:string=key;payload:string=";
        List<String> records = List.of(
                "msg\t1\tcalc.keyboard.key_7\tsend" + key + "payload:text=7\tcalc.keyboard",
                "msg\t2\tcalc.keyboard\tpost" + key + image + "7\t",
                "msg\t3\tcalc.keyboard\thandle" + key + image + "7\t",
                "msg\t4\tcalc.keyboard\tsend" + key + image + "7\tcalc",
                // Another key's message in between, told apart by its payload.
                "msg\t5\tcalc.keyboard\tpost" + key + image + "8\t",
                "msg\t6\tcalc\tpost" + key + image + "7\t",
                "msg\t7\tcalc\thandle" + key + image + "7\t",
                "msg\t8\tcalc\tsend" + key + image + "7\tcalc.alu",
                "msg\t9\tcalc.alu\tpost" + key + image + "7\t",
                "msg\t10\tcalc.alu\thandle" + key + image + "7\t",
                // An empty payload is published as no field at all; the refusal is the program's.
                "msg\t11\tcalc.keyboard.key_7\tsend\tcalc.keyboard.key_7\tcalc.nowhere\tlost\t\tcalc.keyboard",
                "msg\t12\tcalc.keyboard\tpost\tcalc.keyboard.key_7\tcalc.nowhere\tlost\ttopic:string=lost;payload:string=\t",
                "msg\t13\tcalc\trefused\tcalc.keyboard.key_7\tcalc.nowhere\tlost\t\tno_route");
        records.forEach(link::push);
        long deadline = System.currentTimeMillis() + 5000;
        while (seen.size() < records.size() && System.currentTimeMillis() < deadline) Thread.sleep(10);
        assertEquals(records.size(), seen.size());

        List<Long> chain = List.of(1L, 2L, 3L, 4L, 6L, 7L, 8L, 9L, 10L);
        assertEquals(chain, s.follow("key").stream().map(Traffic::seq).toList());
        assertEquals(chain, s.follow("9").stream().map(Traffic::seq).toList(), "from a runtime record");
        String followed = console.evaluate("follow key", listener);
        assertTrue(followed.contains(", 2 hop(s), handled at calc.alu\n"), followed);
        assertEquals(List.of(11L, 12L, 13L), s.follow("lost").stream().map(Traffic::seq).toList());
        assertTrue(console.evaluate("follow lost", listener).contains("refused at calc: no_route"));
        s.detach();
    }

    // ---- A3: the control verbs (break, pause, resume, held, edit, inject, watch 2) ----------

    static final String STOP = "stop\t1\t1000000032\tcalc.alu\thandle\tbreak\tcalc.keyboard.key_7\tcalc.alu\tkey"
            + "\ttopic:string=key;payload:string=7";

    /** A v2 agent that serves {@code caps}, with the negotiation done and forgotten. */
    static Sink v2(String caps) {
        Sink s = new Sink(true);
        s.v1.onLine(HELLO);
        s.v1.onLine("hello\tkgn-attach\t2\t19284\tC:\\\\calc\\\\calculator.exe\tcalc");
        s.v1.onLine("cap\t" + caps);
        s.v1.onLine("end");
        s.lines.clear();
        s.out.clear();
        return s;
    }

    static final String ALL_CAPS = "tree\tpumps\twatch\tdecode\timage\tbreak\tstep\tedit\tinject";

    @Test
    void aHubWithoutAUidNeverTakesTheUidOfAHubLaterInTheTree() {
        // The first hub has no uid; the third has the uid a made-up ID would start from.
        var t = new DebugModel.Tree(List.of(
                new DebugModel.Node(0, "calc", "calc", "", 0),
                new DebugModel.Node(7, "calc.a", "a", "", 1),
                new DebugModel.Node(1_000_001, "calc.b", "b", "", 1),
                new DebugModel.Node(7, "calc.c", "c", "", 1)), List.of());
        List<Integer> ids = DebugConsole.threads(t).stream().map(ThreadInfo::id).toList();
        assertEquals(1_000_001, ids.get(2), "calc.b keeps its uid: its stop records name it");
        assertEquals(7, ids.get(1));
        assertEquals(4, new java.util.HashSet<>(ids).size(), "all distinct: " + ids);
    }

    @Test
    void aLateAnswerToAnAbandonedRequestIsNotTakenForTheNextOnes() {
        Sink s = v2(ALL_CAPS);
        s.v1.request(DebugModel.TREE, "");
        s.v1.abandon(); // the link timed it out
        s.v1.request(DebugModel.WATCH, "1");
        s.v1.onLine("node\t1\tcalc\tcalc\tcalc::router_hub\t0"); // the tree's answer, late
        s.v1.onLine(STOP);                                          // a push still gets through
        s.v1.onLine("error\tinternal\ttree failed");             // ...and its final line
        assertEquals(1, s.out.size(), s.out.toString());
        assertTrue(s.out.getFirst().startsWith("DbgStop "), s.out.toString());
        s.v1.onLine("watching\t1");
        assertEquals("DbgReply [re\tDbgWatch\t1, watching\t1, end]", s.out.getLast());
    }

    @Test
    void anAbandonedInjectSendsNoMoreLines() {
        Sink s = v2(ALL_CAPS);
        s.v1.request(DebugModel.INJECT, Records.format(List.of(
                Records.record("inject", "calc.alu", "key", "1"), Records.record("inject", "calc.alu", "key", "2"),
                Records.record("inject", "calc.alu", "key", "3"))));
        assertEquals(1, s.lines.size(), s.lines.toString());
        s.v1.abandon();
        s.v1.onLine("injected\t1"); // late: the first line's answer
        assertEquals(1, s.lines.size(), "lines 2 and 3 are not sent after the request failed: " + s.lines);
        assertEquals(List.of(), s.out);
        s.v1.request(DebugModel.HELD, "");
        s.v1.onLine("end");
        assertEquals("DbgReply [re\tDbgHeld\t1, end]", s.out.getLast());
    }

    @Test
    void breakPauseStopHeldStepAndEditTranslateToTheAgentsLines() {
        Sink s = v2(ALL_CAPS);
        s.v1.request(DebugModel.BREAK, Records.format(List.of(Records.record("bp", "key"), Records.record("bp", "display"))));
        s.v1.onLine("armed\t2");
        s.v1.request(DebugModel.PAUSE, "");
        s.v1.onLine("pausing\t1");
        s.v1.onLine(STOP);
        s.v1.request(DebugModel.HELD, "");
        s.v1.onLine("pausing\t1");
        s.v1.onLine(STOP.replaceFirst("^stop", "held"));
        s.v1.onLine("end");
        s.v1.request(DebugModel.RESUME, Records.format(List.of(Records.record("step", "1000000032"))));
        s.v1.onLine("resumed\t1");
        s.v1.request(DebugModel.EDIT, Records.format(List.of(Records.record("set", 1, "payload", "8"),
                Records.record("set", 1, "topic", "key"))));
        s.v1.onLine("edited\t1\ttopic:string=key;payload:string=8");
        s.v1.request(DebugModel.RESUME, Records.format(List.of(Records.record("continue", "all"))));
        s.v1.onLine("resumed\t0");
        s.v1.request(DebugModel.WATCH, "2");
        s.v1.onLine("watching\t2");

        assertEquals(List.of("break\tkey\tdisplay", "pause", "held", "resume\tstep\t1000000032",
                "edit\t1\tpayload\t8\t1\ttopic\tkey", "resume\tcontinue\tall", "watch\t2"), s.lines);
        assertEquals(List.of(
                "DbgReply [re\tDbgBreak\t1, armed\t2, end]",
                "DbgReply [re\tDbgPause\t1, pausing\t1, end]",
                "DbgStop [" + STOP + "]",
                "DbgReply [re\tDbgHeld\t1, pausing\t1, " + STOP.replaceFirst("^stop", "held") + ", end]",
                "DbgReply [re\tDbgResume\t1, resumed\t1, end]",
                "DbgReply [re\tDbgEdit\t1, edited\t1\ttopic:string=key;payload:string=8, end]",
                "DbgReply [re\tDbgResume\t1, resumed\t0, end]",
                "DbgReply [re\tDbgWatch\t1, watching\t2, end]"), s.out);

        DebugModel.Stop stop = DebugModel.Stop.of(Records.parse(STOP).getFirst()).orElseThrow();
        assertEquals(1000000032L, stop.thread(), "the thread is the hub's uid, as in pumps");
        assertEquals("key", stop.topic());
        assertEquals("7", stop.fields().stream().filter(f -> f.path().equals("payload")).findFirst().orElseThrow().value());
    }

    @Test
    void injectSendsOneLinePerRecordAndAnswersWithTheTotal() {
        Sink s = v2(ALL_CAPS);
        s.v1.request(DebugModel.INJECT, Records.format(List.of(
                Records.record("inject", "image", "calc.alu", "", "", "", "0a0b"),
                Records.record("inject", "image", "", "", "", "", "0c0d"))));
        assertEquals(List.of("inject\timage\tcalc.alu\t\t\t\t0a0b"), s.lines, "the second waits for the first's answer");
        s.v1.onLine("injected\t1");
        assertEquals("inject\timage\t\t\t\t\t0c0d", s.lines.get(1));
        s.v1.onLine("injected\t1");
        assertEquals(List.of("DbgReply [re\tDbgInject\t1, injected\t2, end]"), s.out);

        s.out.clear();
        s.lines.clear();
        s.v1.request(DebugModel.INJECT, Records.format(List.of(
                Records.record("inject", "image", "calc.alu", "", "", "", "0a0b"),
                Records.record("inject", "image", "calc.nowhere", "", "", "", "0a0b"),
                Records.record("inject", "image", "calc.alu", "", "", "", "0a0b"))));
        s.v1.onLine("injected\t1");
        s.v1.onLine("error\tbadvalue\tno hub calc.nowhere in this process");
        assertEquals(2, s.lines.size(), "a record that fails stops the request");
        assertEquals(List.of("DbgReply [re\tDbgInject\t1, error\tbadvalue\tno hub calc.nowhere in this process (1 posted before it), end]"),
                s.out);
    }

    @Test
    void errorCodesPassThroughAndUnservedVerbsNeverReachTheAgent() {
        Sink s = v2(ALL_CAPS);
        s.v1.request(DebugModel.EDIT, Records.format(List.of(Records.record("set", 9, "payload", "8"))));
        s.v1.onLine("error\tnotheld\tno hold 9");
        s.v1.request(DebugModel.RESUME, Records.format(List.of(Records.record("step", "5"))));
        s.v1.onLine("error\tunknown command\tresume");
        assertEquals(List.of(
                "DbgReply [re\tDbgEdit\t1, error\tnotheld\tno hold 9, end]",
                "DbgReply [re\tDbgResume\t1, error\tunknown\tunknown command: resume, end]"), s.out);

        Sink observe = v2("tree\tpumps\twatch\tdecode\timage");  // built without MSCS_ATTACH_HOLD
        observe.v1.request(DebugModel.BREAK, Records.format(List.of(Records.record("bp", "key"))));
        observe.v1.request(DebugModel.PAUSE, "");
        observe.v1.request(DebugModel.EDIT, Records.format(List.of(Records.record("set", 1, "payload", "8"))));
        observe.v1.request(DebugModel.INJECT, Records.format(List.of(Records.record("inject", "image", "", "", "", "", "00"))));
        assertEquals(List.of(), observe.lines);
        assertEquals(4, observe.out.size());
        observe.out.forEach(o -> assertTrue(o.contains(", error\tunknown\t"), o));

        Sink v1 = new Sink();
        v1.v1.onLine(HELLO);
        v1.v1.request(DebugModel.BREAK, "");
        v1.v1.request(DebugModel.WATCH, "2");
        assertEquals(List.of(), v1.lines, "a kgn-attach 1 agent gets neither");
    }

    @Test
    void aSessionOverKgnAttachIsCpp23AndSendsUtf8ForAQuotedBlob() throws Exception {
        AbstractDebugLink plain = new AbstractDebugLink() {
            @Override protected void send(String request, String payload) { }
            @Override protected void closeTransport() { }
        };
        assertTrue(!plain.isCpp23(), "a link that is not a kgn-attach link is legacy");
        KgnAttachLink kgn = new KgnAttachLink(null) {
            @Override public String target() { return "test"; }
            @Override protected void writeBytes(byte[] line) { }
            @Override protected void closeTransport() { }
        };
        assertTrue(kgn.isCpp23());
        assertTrue(new DebugSession(kgn, null).isCpp23());
        assertTrue(new DebugSession(kgn, null).writeHint().contains("KGN_ATTACH_WRITE=1"));
        assertEquals("6869", BreakController.wireValue("blob", "\"hi\"", true), "C++23: UTF-8, no NUL");
        assertEquals("680069000000", BreakController.wireValue("blob", "\"hi\"", false), "legacy: UTF-16LE with its NUL");
        assertEquals("8", BreakController.wireValue("string", "8", true));
        assertEquals("a b", BreakController.wireValue("string", "\"a b\"", true));
    }
}
