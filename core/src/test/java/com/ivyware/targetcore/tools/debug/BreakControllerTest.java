package com.ivyware.targetcore.tools.debug;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.ivyware.targetcore.tools.debug.BreakController.Reason;
import com.ivyware.targetcore.tools.debug.BreakController.Request;
import com.ivyware.targetcore.tools.debug.BreakController.StopEvent;
import com.ivyware.targetcore.tools.debug.BreakController.Var;
import com.ivyware.targetcore.tools.debug.Condition.ParseException;
import com.ivyware.targetcore.tools.debug.DebugModel.Stop;
import com.ivyware.targetcore.tools.debug.DebugSession.DebugException;
import com.ivyware.targetcore.tools.debug.HopStack.Frame;
import com.ivyware.targetcore.tools.debug.HopStack.Kind;
import com.ivyware.targetcore.tools.index.Index;
import com.ivyware.targetcore.tools.index.Indexer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Break and step (D2) in the adapter: conditions, breakpoints, the controller over a fake node, hop stacks. */
class BreakControllerTest {
    static final Path LAN = Path.of("C:\\_Dev\\_ClaudeCode\\_MSCS_UseCases\\P2PeerLan");
    static Index lan;

    @BeforeAll
    static void index() throws Exception {
        if (Files.isDirectory(LAN)) lan = new Indexer().index(List.of(LAN));
    }

    private static void requireLan() {
        assumeTrue(lan != null, "corpus folder missing: " + LAN + " (SKIPPED, not passed)");
    }

    /** A route record: the message Lan.Client -> Lan.P.Web passing {@code hub} on its way to {@code next}. */
    private static Records.Record route(long seq, String hub, String topic, String next) {
        return Records.record("msg", seq, hub, "route", "Lan.Client", "Lan.P.Web", topic, "", next);
    }

    private static Stop stop(String hub, String reason, String topic, String fields) {
        return Stop.of(FakeDebugLink.stop(1, 100, hub, reason, topic, fields)).orElseThrow();
    }

    // ---- conditions ----------------------------------------------------------------------------

    @Test
    void conditionsCompareNumbersStringsAndNames() throws Exception {
        Stop s = stop("Lan", "break", "LanHello", "corr:uint64=7;claim:bstr=gui-B;h/ver:uint64=3;ok:bool=true;z:int32=0");
        var v = MessageBreakpoint.values(s);
        assertTrue(Condition.parse("corr == 7").test(v));
        assertTrue(Condition.parse("corr > 6.5 && corr <= 7").test(v));
        assertTrue(Condition.parse("corr == 0x7").test(v));
        assertFalse(Condition.parse("corr != 7").test(v));
        assertTrue(Condition.parse("claim == \"gui-B\"").test(v));
        assertTrue(Condition.parse("claim contains 'gui'").test(v));
        assertTrue(Condition.parse("h/ver == 3 && h.ver >= 3").test(v), "nested paths by / or .");
        assertTrue(Condition.parse("ok").test(v));
        assertFalse(Condition.parse("z").test(v), "0 is false");
        assertTrue(Condition.parse("!z || missing").test(v));
        assertFalse(Condition.parse("missing == 1").test(v), "a missing field equals nothing");
        assertTrue(Condition.parse("missing != 1").test(v));
        assertFalse(Condition.parse("missing < 1").test(v));
        assertTrue(Condition.parse("src == 'Lan.Client' && hub == 'Lan' && topic == 'LanHello'").test(v));
        assertTrue(Condition.parse("(corr == 1 || corr == 7) && !(claim == 'x')").test(v));
        assertTrue(Condition.parse("ok == true").test(v));

        for (String bad : new String[] {"corr ==", "(corr == 7", "'open", "corr == 7 )", "#"}) {
            assertThrows(ParseException.class, () -> Condition.parse(bad), bad);
        }
    }

    // ---- breakpoint specs ----------------------------------------------------------------------

    @Test
    void breakpointNamesResolveThroughTheIndex() {
        requireLan();
        MessageBreakpoint b = MessageBreakpoint.parse(1, "P2Pmsg_LanHello", null, null, lan);
        assertTrue(b.verified(), b.toString());
        assertEquals("LanHello", b.topic());
        assertTrue(b.definition().orElseThrow().loc().file().endsWith("LanMsg.h"));
        assertEquals(Optional.empty(), b.hub());

        b = MessageBreakpoint.parse(2, " P2Pmsg_LanHello @ Lan.P.Web ", "corr == 7", "== 2", lan);
        assertTrue(b.verified(), b.toString());
        assertEquals(Optional.of("Lan.P.Web"), b.hub());

        b = MessageBreakpoint.parse(3, "LanHello", null, null, lan);
        assertEquals("LanHello", b.topic());
        assertEquals("P2Pmsg_LanHello", b.definition().orElseThrow().macroName(), "a literal finds its definition too");
        assertEquals("Custom", MessageBreakpoint.parse(4, "L\"Custom\"", null, null, lan).topic());
        assertEquals("Custom", MessageBreakpoint.parse(5, "\"Custom\"", null, null, null).topic());

        assertTrue(MessageBreakpoint.parse(6, "P2Pmsg_NoSuch", null, null, lan).error().orElseThrow().contains("not defined"));
        assertTrue(MessageBreakpoint.parse(7, "P2Pmsg_LanHello", null, null, null).error().orElseThrow().contains("no source index"));
        assertTrue(MessageBreakpoint.parse(8, "LanHello@", null, null, lan).error().isPresent());
        assertTrue(MessageBreakpoint.parse(9, "", null, null, lan).error().isPresent());
        assertTrue(MessageBreakpoint.parse(10, "LanHello", "corr ==", null, lan).error().orElseThrow().startsWith("condition:"));
        assertTrue(MessageBreakpoint.parse(11, "LanHello", null, "often", lan).error().orElseThrow().startsWith("hit condition"));
        assertTrue(MessageBreakpoint.parse(12, "LanHello", null, "0", lan).error().isPresent());
    }

    @Test
    void hitConditionsCountQualifyingHitsOnly() {
        Stop yes = stop("Lan", "break", "T", "n:int32=1");
        Stop no = stop("Lan", "break", "T", "n:int32=0");
        MessageBreakpoint eq2 = MessageBreakpoint.parse(1, "T", "n == 1", "== 2", null);
        assertFalse(eq2.hit(no));
        assertFalse(eq2.hit(yes));
        assertFalse(eq2.hit(no), "a stop failing the condition is not a hit");
        assertTrue(eq2.hit(yes));
        assertFalse(eq2.hit(yes));
        MessageBreakpoint every3 = MessageBreakpoint.parse(2, "T", null, "%3", null);
        assertEquals(List.of(false, false, true, false, false, true),
                java.util.stream.IntStream.range(0, 6).mapToObj(i -> every3.hit(yes)).toList());
        MessageBreakpoint from2 = MessageBreakpoint.parse(3, "T", null, "2", null);
        assertEquals(List.of(false, true, true), java.util.stream.IntStream.range(0, 3).mapToObj(i -> from2.hit(yes)).toList());
        MessageBreakpoint hub = MessageBreakpoint.parse(4, "T@Lan.P", null, null, null);
        assertFalse(hub.hit(yes));
        assertTrue(hub.hit(stop("Lan.P", "break", "T", "")));
        assertFalse(hub.hit(stop("Lan.P", "break", "U", "")), "another topic");
    }

    // ---- the controller over a fake node ---------------------------------------------------------

    static final class Events implements BreakController.Listener {
        final LinkedBlockingQueue<StopEvent> stops = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<String> problems = new LinkedBlockingQueue<>();

        @Override
        public void stopped(StopEvent e) {
            stops.add(e);
        }

        @Override
        public void problem(String text) {
            problems.add(text);
        }

        StopEvent next() throws InterruptedException {
            StopEvent e = stops.poll(5, TimeUnit.SECONDS);
            if (e == null) throw new AssertionError("no stop event");
            return e;
        }
    }

    private static void awaitRequest(FakeDebugLink node, String request) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!node.requests.contains(request)) {
            if (System.nanoTime() > deadline) throw new AssertionError("no request '" + request + "' in " + node.requests);
            Thread.sleep(20);
        }
    }

    @Test
    void breakpointsFilterOnHubConditionAndHitsThenStepPauseAndContinue() throws Exception {
        requireLan();
        FakeDebugLink node = new FakeDebugLink();
        DebugSession session = new DebugSession(node, lan);
        session.attach();
        Events ev = new Events();
        try (BreakController c = new BreakController(session, lan, ev)) {
            List<MessageBreakpoint> bps = c.setBreakpoints(List.of(
                    new Request("P2Pmsg_LanHello@Lan", "corr == 7", null),
                    new Request("P2Pmsg_NoSuch", null, null),
                    new Request("P2Pmsg_LanPeerList", null, "== 2")));
            assertEquals(List.of(true, false, true), bps.stream().map(MessageBreakpoint::verified).toList());
            assertEquals(List.of("LanHello", "LanPeerList"), node.breakTopics, "only verified topics reach the node");

            // Wrong hub, then a failing condition: both let through, nothing shown.
            node.pushStop(FakeDebugLink.stop(1, 200, "Lan.P.Web", "break", "LanHello", "corr:uint64=7"));
            awaitRequest(node, "DbgResume continue\t200\n");
            node.pushStop(FakeDebugLink.stop(2, 100, "Lan", "break", "LanHello", "corr:uint64=8"));
            awaitRequest(node, "DbgResume continue\t100\n");
            // The first LanPeerList is hit 1 of "== 2": through as well.
            node.pushStop(FakeDebugLink.stop(3, 101, "Lan", "break", "LanPeerList", ""));
            awaitRequest(node, "DbgResume continue\t101\n");
            assertTrue(ev.stops.isEmpty(), ev.stops.toString());

            // A qualifying stop is shown.
            node.pushStop(FakeDebugLink.stop(4, 100, "Lan", "break", "LanHello", "corr:uint64=7;claim:bstr=gui-B"));
            StopEvent e = ev.next();
            assertEquals(Reason.BREAKPOINT, e.reason());
            assertEquals(100, e.thread());
            assertEquals(List.of(bps.getFirst().id()), e.breakpoints());
            assertEquals("P2Pmsg_LanHello at Lan (breakpoint P2Pmsg_LanHello@Lan)", e.description());
            assertEquals(Map.of(100L, e.stop()), c.heldPumps());

            // Its hop stack: LanNode's handler, the hub, the origin.
            List<Frame> frames = c.frames(100, "Lan pump 100");
            assertEquals(List.of(Kind.HANDLER, Kind.HUB, Kind.ORIGIN), frames.stream().map(Frame::kind).toList());
            assertTrue(frames.get(0).name().startsWith("LanNode::OnLanHello  [ON_P2PeerMsg(P2Pmsg_LanHello)]"), frames.get(0).name());
            assertTrue(frames.get(0).source().orElseThrow().file().endsWith("LanNode.cpp"));
            assertEquals(1111, frames.get(0).source().orElseThrow().line());
            assertEquals("P2Pmsg_LanHello held at Lan (dispatch, pump 100)", frames.get(1).name());
            assertEquals("Lan.Client (origin)", frames.get(2).name());
            assertEquals(Kind.WAITING, c.frames(555, "Lan pump 555").getFirst().kind(), "a pump that holds nothing");

            // The second LanPeerList qualifies (hit 2 of "== 2"), on another pump.
            node.pushStop(FakeDebugLink.stop(5, 101, "Lan", "break", "LanPeerList", ""));
            assertEquals(Reason.BREAKPOINT, ev.next().reason());
            assertEquals(2, c.heldPumps().size());
            String held = new DebugConsole(session).evaluate("held", null);
            assertTrue(held.contains("pump 100 at Lan: P2Pmsg_LanHello {corr=7, claim=gui-B}  (break, hold 4, from Lan.Client)")
                    && held.contains("pump 101 at Lan: P2Pmsg_LanPeerList {}  (break, hold 5"), held);

            // Step pump 100: the node is told; the next stop on it is a step, even if the node says break.
            c.step(100);
            assertTrue(node.requests.contains("DbgResume step\t100\n"), node.requests.toString());
            assertFalse(c.held(100).isPresent());
            assertThrows(DebugException.class, () -> c.step(100), "nothing held to step");
            node.pushStop(FakeDebugLink.stop(6, 100, "Lan", "break", "LanPeerSeen", ""));
            StopEvent stepped = ev.next();
            assertEquals(Reason.STEP, stepped.reason());
            assertEquals("P2Pmsg_LanPeerSeen at Lan (step)", stepped.description());

            // Continue all releases both; nothing is held after.
            c.continueAll();
            assertTrue(node.requests.contains("DbgResume continue\tall\n"));
            assertEquals(Map.of(), c.heldPumps());

            // Pause: the next stop is shown as a pause.
            c.pause();
            assertTrue(c.isPausing());
            node.pushStop(FakeDebugLink.stop(7, 200, "Lan.P.Web", "pause", "LanDirList", ""));
            assertEquals(Reason.PAUSE, ev.next().reason());
            c.continueAll();
            assertFalse(c.isPausing());

            // Clearing every breakpoint tells the node.
            c.setBreakpoints(List.of());
            assertEquals(List.of(), node.breakTopics);
            assertTrue(ev.problems.isEmpty(), ev.problems.toString());
        }
    }

    @Test
    void hopStackFollowsTheBaseChainAndTheRoutesSeen() throws Exception {
        requireLan();
        FakeDebugLink node = new FakeDebugLink();
        DebugSession session = new DebugSession(node, lan);
        session.attach();
        session.watch(true, new DebugSession.TrafficListener() {
            @Override public void onTraffic(DebugSession.TrafficEvent event) { }
            @Override public void onDropped(long count) { }
        });
        node.push(route(1, "Lan", "LanHello", "Lan.P"),
                route(2, "Lan.P", "LanHello", "Lan.P.Web"),
                route(3, "Lan", "LanOther", "Lan.P"));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (session.recentRoutes().size() < 3 && System.nanoTime() < deadline) Thread.sleep(20);

        Events ev = new Events();
        try (BreakController c = new BreakController(session, lan, ev)) {
            c.setBreakpoints(List.of(new Request("P2Pmsg_LanHello", null, null)));
            node.pushStop(FakeDebugLink.stop(1, 200, "Lan.P.Web", "break", "LanHello", ""));
            ev.next();
            List<Frame> f = c.frames(200, "Lan.P.Web pump 200");
            assertEquals(List.of(Kind.HANDLER, Kind.HUB, Kind.ROUTE, Kind.ROUTE, Kind.ORIGIN),
                    f.stream().map(Frame::kind).toList(), f.toString());
            // LanWebHub's map has no LanHello; LanSubHub has no map; LanHub's does.
            assertTrue(f.get(0).name().startsWith("LanHub::OnLanIgnore"), f.get(0).name());
            assertEquals("routed by Lan.P to Lan.P.Web", f.get(2).name());
            assertEquals("routed by Lan to Lan.P", f.get(3).name());
        }
    }

    @Test
    void fieldsBecomeAVariableTree() {
        Stop s = stop("Lan", "break", "LanHello", "a/b:int32=1;a/c:wstr=x;d:bool=true;e:item=;e/f:uint8=2");
        List<Var> vars = BreakController.fieldVars(s);
        assertEquals(List.of("a", "d", "e"), vars.stream().map(Var::name).toList());
        Var a = vars.getFirst();
        assertEquals("{2 fields}", a.value());
        assertEquals(List.of(new Var("b", "1", "int32", List.of()), new Var("c", "x", "wstr", List.of())), a.children());
        assertEquals(new Var("d", "true", "bool", List.of()), vars.get(1));
        assertEquals("f", vars.get(2).children().getFirst().name());

        List<Var> msg = BreakController.messageVars(s, null);
        assertEquals("LanHello", msg.getFirst().value());
        assertEquals(List.of("topic", "src", "dst", "hub", "action", "reason", "hold", "pump"),
                msg.stream().map(Var::name).toList());
    }

    @Test
    void aV0NodeServesNoBreakpoints() throws Exception {
        FakeDebugLink node = new FakeDebugLink();
        node.breaks = false;
        DebugSession session = new DebugSession(node, null);
        session.attach();
        assertFalse(session.canBreak());
        DebugException e = assertThrows(DebugException.class, () -> session.setBreakTopics(List.of("X")));
        assertTrue(e.getMessage().contains("does not serve 'break'"), e.getMessage());
    }
    @Test
    void aCpp23BreakpointNamesAMsgConstantOrABareTopic() {
        var scanner = new com.ivyware.targetcore.tools.index.CppFileScanner();
        try {
            java.nio.file.Path root = java.nio.file.Path.of("C:\\snippets23");
            var web = new com.ivyware.targetcore.tools.index.Index(List.of(root), List.of(scanner.scan(root.resolve("web.hpp"), """
                    namespace web { namespace msg {
                    inline constexpr std::string_view dispatch = "WebDispatch";
                    } }
                    """)), List.of());
            MessageBreakpoint b = MessageBreakpoint.parse(1, "msg::dispatch@Root.Web", null, null, web);
            assertTrue(b.verified(), b.error().orElse(""));
            assertEquals("WebDispatch", b.topic());
            assertEquals("Root.Web", b.hub().orElseThrow());
            assertEquals("WebDispatch", MessageBreakpoint.parse(2, "web::msg::dispatch", null, null, web).topic());
            MessageBreakpoint none = MessageBreakpoint.parse(3, "msg::nothing", null, null, web);
            assertTrue(!none.verified() && none.error().orElseThrow().contains("not a msg:: constant"), none.error().orElse(""));
            MessageBreakpoint key = MessageBreakpoint.parse(4, "key@calc.alu", null, null, web);
            assertEquals("key", key.topic(), "Calculator's bare topics are wire names as written");
            assertEquals("calc.alu", key.hub().orElseThrow());
        } finally {
            scanner.close();
        }
    }
}
