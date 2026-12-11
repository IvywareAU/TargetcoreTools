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
                Records.parse("msg\t9\th\thandle\ts\td\tmem\tstore:a=b;c\t").getFirst())))).getFirst()).orElseThrow();
        assertEquals("store:a=b;c", t.fields().getFirst().value(), "the payload survives the field escapes");
        assertTrue(t.isDelivery());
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
        final KgnAttach v1 = new KgnAttach(this::agent, (id, recs) -> received(id, Records.formatUtf8(recs)), false);
        final List<String> tree;
        final List<String> commands = new CopyOnWriteArrayList<>();

        ScriptedLink(List<String> tree) {
            this.tree = tree;
            v1.onLine(HELLO);
        }

        private void agent(String line) {
            commands.add(line);
            switch (line) {
                case "tree" -> {
                    tree.forEach(v1::onLine);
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
}
