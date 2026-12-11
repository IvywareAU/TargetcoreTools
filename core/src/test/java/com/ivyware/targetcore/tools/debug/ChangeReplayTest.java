package com.ivyware.targetcore.tools.debug;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ivyware.targetcore.tools.debug.BreakController.Request;
import com.ivyware.targetcore.tools.debug.BreakController.StopEvent;
import com.ivyware.targetcore.tools.debug.DebugModel.Stop;
import com.ivyware.targetcore.tools.debug.DebugSession.DebugException;
import com.ivyware.targetcore.tools.debug.Records.Record;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** D3 in the adapter, over the fake node: edit a held message, inject, record and replay. */
class ChangeReplayTest {
    @TempDir Path tmp;

    private static final DebugSession.TrafficListener IGNORE = new DebugSession.TrafficListener() {
        @Override
        public void onTraffic(DebugSession.TrafficEvent event) { }

        @Override
        public void onDropped(long count) { }
    };

    @Test
    void wireValuesForBlobsAndText() {
        assertEquals("680069000000", BreakController.wireValue("blob", "\"hi\""), "UTF-16LE with its NUL");
        assertEquals("0a0b", BreakController.wireValue("blob", "0x0a0b"));
        assertEquals("0a0b", BreakController.wireValue("blob", "0a 0b"));
        assertEquals("67006100740065002d0031000000", BreakController.wireValue("blob", "14 bytes 67006100740065002d0031000000"),
                "the value as the Variables view shows it, which VS puts in the edit box");
        assertEquals("say \"x\"", BreakController.wireValue("wstr", "\"say \\\"x\\\"\""));
        assertEquals("42", BreakController.wireValue("int32", " 42 "));
    }

    @Test
    void editAHeldMessage() throws Exception {
        FakeDebugLink link = new FakeDebugLink();
        DebugSession session = new DebugSession(link, null);
        session.attach();
        assertTrue(session.canEdit() && session.canInject());
        List<StopEvent> stops = new CopyOnWriteArrayList<>();
        try (BreakController c = new BreakController(session, null, new BreakController.Listener() {
            @Override
            public void stopped(StopEvent e) {
                stops.add(e);
            }

            @Override
            public void problem(String text) { }
        })) {
            c.setBreakpoints(List.of(new Request("LanHello", null, null)));
            link.pushStop(FakeDebugLink.stop(7, 100, "Lan", "break", "LanHello", "corr:int32=1;@raw:blob=4 bytes 61006200"));
            AlexTestNode.waitFor(() -> c.held(100).isPresent(), 5, "the stop");

            Stop n = c.edit(100, "corr", "42");
            assertEquals("corr:int32=42;@raw:blob=4 bytes 61006200", n.rawFields());
            assertEquals("42", n.fields().getFirst().value());
            assertTrue(link.requests.contains("DbgEdit set\t7\tcorr\t42\n"), link.requests.toString());
            assertEquals(n, c.held(100).orElseThrow(), "the held stop now shows the edit");

            n = c.edit(100, "@raw", "\"hi\"");
            assertTrue(n.rawFields().endsWith("@raw:blob=6 bytes 680069000000"), n.rawFields());

            DebugException e = assertThrows(DebugException.class, () -> c.edit(100, "nope", "1"));
            assertTrue(e.getMessage().contains("nofield"), e.getMessage());
            e = assertThrows(DebugException.class, () -> c.edit(100, "corr", "abc"));
            assertTrue(e.getMessage().contains("badvalue"), e.getMessage());
            e = assertThrows(DebugException.class, () -> c.edit(200, "corr", "1"));
            assertTrue(e.getMessage().contains("not held"), e.getMessage());

            link.writes = false; // a node started without P2P_DEBUG_HUB_WRITE
            DebugSession plain = new DebugSession(link, null);
            plain.attach();
            assertTrue(!plain.canEdit() && !plain.canInject());
        }
    }

    @Test
    void injectFromTheConsole() throws Exception {
        FakeDebugLink link = new FakeDebugLink();
        DebugSession session = new DebugSession(link, null);
        session.attach();
        DebugConsole console = new DebugConsole(session);
        assertEquals("injected LanHello into Lan.P.Web from Lan.Client",
                console.evaluate("inject Lan.P.Web LanHello \"hi \\\"there\\\"\" from Lan.Client", IGNORE));
        assertEquals("injected LanBye into Lan", console.evaluate("inject Lan LanBye hex 0a 0B", IGNORE));
        assertEquals(List.of("inject\ttext\tLan.P.Web\tLan.Client\t\tLanHello\thi \"there\"", "inject\thex\tLan\t\t\tLanBye\t0a0B"),
                link.injected.stream().map(Record::toString).toList());
        assertTrue(console.evaluate("inject Lan", IGNORE).startsWith("usage: inject"));

        link.writes = false;
        DebugSession plain = new DebugSession(link, null);
        plain.attach();
        assertTrue(new DebugConsole(plain).evaluate("inject Lan LanBye hex 00", IGNORE).contains("P2P_DEBUG_HUB_WRITE=1"));
    }

    @Test
    void injectAgainRepostsAMessageSeenWhileWatching() throws Exception {
        FakeDebugLink legacy = new FakeDebugLink();
        DebugSession lan = new DebugSession(legacy, null);
        lan.attach();
        new DebugConsole(lan).evaluate("watch on", IGNORE);
        assertEquals("DbgWatch 1", legacy.requests.getLast(), "a legacy node is watched without images");

        FakeDebugLink link = new FakeDebugLink() {
            @Override
            public boolean isCpp23() {
                return true;  // a C++23 agent with the same caps
            }
        };
        DebugSession session = new DebugSession(link, null);
        session.attach();
        DebugConsole console = new DebugConsole(session);
        assertTrue(console.evaluate("inject again LanHello", IGNORE).startsWith("no delivered message LanHello"));
        console.evaluate("watch on", IGNORE);
        assertEquals("DbgWatch 2", link.requests.getLast(), "a C++23 program that injects is watched with images");
        link.push(FakeDebugLink.msg(1, "Lan.P", "route", "LanHello", "", "aa"),
                FakeDebugLink.msg(2, "Lan.P.Web", "dispatch", "LanHello", "corr:int32=1", "0102"),
                FakeDebugLink.msg(3, "Lan", "inline", "LanBye", "", ""));
        AlexTestNode.waitFor(() -> session.recentTraffic().size() == 3, 5, "three records seen");
        assertEquals("injected #2 LanHello again into Lan.P.Web", console.evaluate("inject again LanHello", IGNORE));
        assertEquals("injected #2 LanHello again into Lan", console.evaluate("inject again 2 to Lan", IGNORE));
        assertTrue(console.evaluate("inject again LanBye", IGNORE).contains("without its image"));
        assertEquals(List.of("inject\timage\tLan.P.Web\t\t\t\t0102", "inject\timage\tLan\t\t\t\t0102"),
                link.injected.stream().map(Record::toString).toList());
    }

    @Test
    void recordThenReplay() throws Exception {
        FakeDebugLink link = new FakeDebugLink();
        DebugSession session = new DebugSession(link, null);
        session.attach();
        List<Long> gaps = new ArrayList<>();
        DebugConsole console = new DebugConsole(session, gaps::add);
        List<String> shown = new CopyOnWriteArrayList<>();
        DebugSession.TrafficListener show = new DebugSession.TrafficListener() {
            @Override
            public void onTraffic(DebugSession.TrafficEvent e) {
                shown.add(e.traffic().topic());
            }

            @Override
            public void onDropped(long count) { }
        };

        Path trace = tmp.resolve("sub").resolve("lan.trace");
        assertTrue(console.evaluate("record " + trace, show).startsWith("recording every delivered message to"));
        assertEquals("DbgWatch 2", link.requests.getLast());
        assertTrue(console.isRecording());
        link.push(FakeDebugLink.msg(1, "Lan.P", "route", "LanHello", "", "aa"),
                FakeDebugLink.msg(2, "Lan.P.Web", "dispatch", "LanHello", "corr:int32=1", "0102"),
                FakeDebugLink.msg(3, "Lan", "inline", "LanBye", "", ""),
                FakeDebugLink.msg(4, "Lan.P.Web", "dispatch", "LanHello", "corr:int32=2", "0304"));
        AlexTestNode.waitFor(() -> {
            List<TraceFile.Entry> es = TraceFile.read(trace);
            return es.size() == 3;
        }, 5, "three deliveries in the trace");
        assertEquals(List.of(), shown, "recording alone shows nothing");

        // watch on while recording: shown too; watch off keeps recording
        console.evaluate("watch on", show);
        link.push(FakeDebugLink.msg(5, "Lan", "dispatch", "LanPing", "", "05"));
        AlexTestNode.waitFor(() -> shown.contains("LanPing"), 5, "the shown line");
        assertEquals("DbgWatch 2", link.requests.getLast(), "still level 2 while recording");
        assertEquals("stopped showing traffic (still recording)", console.evaluate("watch off", show));
        String done = console.evaluate("record stop", show);
        assertEquals("recorded 4 message(s) to " + trace + " (3 with an image; the rest were over 4 KB and can't be replayed)", done);
        assertEquals("DbgWatch 0", link.requests.getLast());

        List<TraceFile.Entry> entries = TraceFile.read(trace);
        assertEquals(List.of("Lan.P.Web LanHello 0102", "Lan LanBye ", "Lan.P.Web LanHello 0304", "Lan LanPing 05"),
                entries.stream().map(e -> e.hub() + " " + e.topic() + " " + e.image()).toList());
        assertEquals("corr:int32=1", entries.getFirst().fields());

        String replayed = console.evaluate("replay \"" + trace + "\"", show);
        assertEquals("replayed 3 of 4 message(s) from " + trace + " (1 skipped: recorded without an image)", replayed);
        assertEquals(List.of("inject\timage\tLan.P.Web\t\t\t\t0102", "inject\timage\tLan.P.Web\t\t\t\t0304",
                        "inject\timage\tLan\t\t\t\t05"),
                link.injected.stream().map(Record::toString).toList());
        // One sleep per positive gap between replayed messages: two recorded in the same
        // millisecond (messages 2 and 4 arrive in one batch) have none.
        List<Long> at = entries.stream().filter(TraceFile.Entry::replayable).map(TraceFile.Entry::atMs).toList();
        long positive = java.util.stream.IntStream.range(1, at.size()).filter(i -> at.get(i) > at.get(i - 1)).count();
        assertTrue(positive >= 1, "message 5 was recorded after a wait: " + at);
        assertEquals(positive, gaps.size(), "a sleep before each message recorded later than the one before: " + at);
        assertTrue(gaps.stream().allMatch(g -> g >= 0 && g <= TraceFile.MAX_GAP_MS), gaps.toString());

        link.injected.clear();
        gaps.clear();
        console.evaluate("replay " + trace + " fast", show);
        assertEquals(3, link.injected.size());
        assertEquals(List.of(), gaps, "fast: no gaps");
        assertTrue(console.evaluate("replay " + tmp.resolve("none.trace"), show).startsWith("cannot read"));
        Files.writeString(tmp.resolve("bad.trace"), "not\ta\ttrace\n");
        assertTrue(console.evaluate("replay " + tmp.resolve("bad.trace"), show).contains("is not a trace"));
        assertEquals("not recording", console.evaluate("record stop", show));
    }
}
