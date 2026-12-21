package com.ivyware.targetcore.tools.debug;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.ivyware.targetcore.tools.debug.DebugSession.DebugException;
import com.ivyware.targetcore.tools.debug.DebugSession.TrafficEvent;
import com.ivyware.targetcore.tools.debug.Records.Record;
import com.ivyware.targetcore.tools.index.Indexer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** DebugSession over a fake node. */
class DebugSessionTest {
    static final Path LAN = Path.of("C:\\_Dev\\_ClaudeCode\\_MSCS_UseCases\\P2PeerLan");

    @Test
    void attachSnapshotsAndDetach() throws Exception {
        FakeDebugLink link = new FakeDebugLink();
        DebugSession s = new DebugSession(link, null);
        var hello = s.attach();
        assertEquals("Lan", hello.root());
        var tree = s.tree();
        assertEquals(3, tree.nodes().size());
        assertEquals(2, tree.links().size());
        var snap = s.pumps();
        assertEquals(4, snap.pumps().size(), "six records split across three parts");
        assertEquals(2, snap.hubs().size());
        s.detach();
        assertEquals(List.of("DbgHello", "DbgTree", "DbgPumps", "DbgBye"), link.requests);
        assertTrue(link.closed);
    }

    @Test
    void refusesAnotherProtocolVersionAndMissingCapabilities() throws Exception {
        // Version 1 (a C++23 program's pipe, PLAN-CPP23.md A1) and 2 are accepted; others are not.
        for (Object[] bad : new Object[][] {{"kgn-attach", 3}, {"other-protocol", 2}}) {
            FakeDebugLink link = new FakeDebugLink() {
                @Override
                protected List<Record> reply(String request, String payload) {
                    return request.equals(DebugModel.HELLO)
                            ? List.of(Records.record("hello", bad[0], bad[1], 1, "x", "y"))
                            : super.reply(request, payload);
                }
            };
            DebugException e = assertThrows(DebugException.class, () -> new DebugSession(link, null).attach());
            assertTrue(e.getMessage().contains(bad[0] + " " + bad[1]), e.getMessage());
        }
        // Version 1 only from a C++23 program's agent: a legacy debug hub that says 1 is refused.
        for (boolean cpp23 : new boolean[] {true, false}) {
            FakeDebugLink v1 = new FakeDebugLink() {
                @Override
                protected List<Record> reply(String request, String payload) {
                    return request.equals(DebugModel.HELLO)
                            ? List.of(Records.record("hello", "kgn-attach", 1, 1, "x", "y"), Records.record("cap", "tree", "watch"))
                            : super.reply(request, payload);
                }

                @Override
                public boolean isCpp23() {
                    return cpp23;
                }
            };
            if (cpp23) {
                assertEquals(1, new DebugSession(v1, null).attach().version());
            } else {
                DebugException e = assertThrows(DebugException.class, () -> new DebugSession(v1, null).attach());
                assertTrue(e.getMessage().contains("kgn-attach 1"), e.getMessage());
            }
        }

        FakeDebugLink noPumps = new FakeDebugLink() {
            @Override
            protected List<Record> reply(String request, String payload) {
                return request.equals(DebugModel.HELLO)
                        ? List.of(Records.record("hello", "kgn-attach", 2, 1, "x", "y"), Records.record("cap", "tree"))
                        : super.reply(request, payload);
            }
        };
        DebugSession s = new DebugSession(noPumps, null);
        s.attach();
        assertThrows(DebugException.class, s::pumps);
        assertEquals(List.of("DbgHello"), noPumps.requests, "no request for a capability the node lacks");
    }

    @Test
    void nodeErrorsSurfaceAsExceptions() throws Exception {
        FakeDebugLink busy = new FakeDebugLink() {
            @Override
            protected List<Record> reply(String request, String payload) {
                return request.equals(DebugModel.TREE)
                        ? List.of(Records.record("error", "busy", "try later"))
                        : super.reply(request, payload);
            }
        };
        DebugSession s = new DebugSession(busy, null);
        s.attach();
        DebugException e = assertThrows(DebugException.class, s::tree);
        assertTrue(e.getMessage().contains("busy: try later"), e.getMessage());
    }

    @Test
    void trafficTopicsMapToSourceDefinitions() throws Exception {
        assumeTrue(Files.isDirectory(LAN), "corpus folder missing: " + LAN + " (SKIPPED, not passed)");
        var index = new Indexer().index(LAN);
        FakeDebugLink link = new FakeDebugLink();
        DebugSession s = new DebugSession(link, index);
        s.attach();
        List<TrafficEvent> events = new CopyOnWriteArrayList<>();
        List<Long> dropped = new CopyOnWriteArrayList<>();
        CountDownLatch done = new CountDownLatch(3);
        s.watch(true, new DebugSession.TrafficListener() {
            @Override public void onTraffic(TrafficEvent e) { events.add(e); done.countDown(); }
            @Override public void onDropped(long count) { dropped.add(count); done.countDown(); }
        });
        link.push(FakeDebugLink.msg(1, "Lan", "dispatch", "LanHello", "corr:uint64=1;ver:uint64=3"),
                FakeDebugLink.msg(2, "Lan", "inline", "NotInTheSource", ""),
                Records.record("dropped", 4));
        assertTrue(done.await(5, TimeUnit.SECONDS));

        TrafficEvent hello = events.get(0);
        assertEquals("P2Pmsg_LanHello", hello.topicName());
        assertEquals("LanMsg.h", hello.definition().orElseThrow().loc().file().getFileName().toString());
        assertEquals("3", hello.traffic().fields().get(1).value());
        assertEquals("NotInTheSource", events.get(1).topicName(), "unknown topics keep the wire literal");
        assertEquals(List.of(4L), dropped);

        s.detach();
        assertEquals(List.of("DbgHello", "DbgWatch 1", "DbgWatch 0", "DbgBye"), link.requests);
    }
}
