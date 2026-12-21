package com.ivyware.targetcore.tools.live;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ivyware.targetcore.tools.debug.AlexTestNode;
import com.ivyware.targetcore.tools.debug.DebugModel;
import com.ivyware.targetcore.tools.debug.DebugModel.Node;
import com.ivyware.targetcore.tools.debug.DebugModel.Tree;
import com.ivyware.targetcore.tools.debug.FakeDebugLink;
import com.ivyware.targetcore.tools.debug.Records;
import com.ivyware.targetcore.tools.debug.Records.Record;
import com.ivyware.targetcore.tools.index.Indexer;
import com.ivyware.targetcore.tools.index.Model.ClassDecl;
import com.ivyware.targetcore.tools.query.Editing;
import com.ivyware.targetcore.tools.query.MessageInfo;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** PLAN-CPP23.md N3 over fakes: kgn-attach traffic counts, live hubs per class, and the lenses. */
class LiveCpp23Test {
    /** A kgn-attach 1 program's agent: tree and watch, no pumps; C++23. */
    static final class V1Agent extends FakeDebugLink {
        @Override
        public boolean isCpp23() {
            return true;
        }

        @Override
        protected List<Record> reply(String request, String payload) {
            return switch (request) {
                case DebugModel.HELLO -> List.of(
                        Records.record("hello", "kgn-attach", 1, 777, "C:\\calc\\calculator.exe", "calc"),
                        Records.record("cap", "tree", "watch"));
                case DebugModel.TREE -> List.of(
                        Records.record("node", 1, "calc", "calc", "calc::router_hub", 0),
                        Records.record("node", 2, "calc.alu", "alu", "calc::alu_hub", 1),
                        Records.record("node", 3, "calc.display.d0.a", "a", "calc::leaf_hub", 3),
                        Records.record("node", 4, "calc.display.d0.b", "b", "calc::leaf_hub", 3));
                default -> super.reply(request, payload);
            };
        }
    }

    @Test
    void aKgnAttachNodeIsCountedByHandleAndPolledForTreeButNeverForPumps() throws Exception {
        V1Agent link = new V1Agent();
        LiveStats stats = new LiveStats();
        LiveLink live = LiveLink.attach(link, null, stats, m -> { });
        try {
            link.push(FakeDebugLink.msg(1, "calc.keyboard", "forward", "key", "payload:str=7"),
                    FakeDebugLink.msg(2, "calc.alu", "handle", "key", "payload:str=7"));
            AlexTestNode.waitFor(() -> stats.of("key").isPresent() && stats.hasTree(), 10, "a counted key and a tree");
            LiveStats.TopicStats s = stats.of("key").orElseThrow();
            assertEquals(1, s.count(), "a forward is a hop; the handle is the delivery");
            assertEquals(List.of("calc.alu"), s.hubs());
            assertEquals(4, stats.treeHubs());
            assertEquals(2, stats.instances("leaf_hub").orElseThrow(), "unqualified name matches calc::leaf_hub");
            assertEquals(2, stats.instances("calc::leaf_hub").orElseThrow());
            assertEquals(0, stats.instances("key_hub").orElseThrow());
            Thread.sleep(LiveLink.POLL_MS + 500);
            assertFalse(live.isClosed(), "a node without pumps stays attached");
            assertTrue(link.requests.stream().noneMatch(r -> r.startsWith(DebugModel.PUMPS)), link.requests.toString());
        } finally {
            live.close();
        }
    }

    @Test
    void theTreeIsCountedPerClassAndAChangeBumpsTheVersion() {
        LiveStats stats = new LiveStats();
        assertTrue(stats.instances("x").isEmpty(), "no tree yet");
        Tree t = new Tree(List.of(new Node(1, "a", "a", "ns::x", 0), new Node(2, "b", "b", "ns::x", 1),
                new Node(3, "c", "c", "", 1)), List.of());
        long v0 = stats.version();
        stats.onTree(t);
        assertEquals(v0 + 1, stats.version());
        stats.onTree(t);
        assertEquals(v0 + 1, stats.version(), "the same tree again changes nothing");
        assertEquals(2, stats.instances("x").orElseThrow());
        assertEquals(3, stats.treeHubs());
    }

    @Test
    void hubClassesGetALiveLensAndC23SendsGetHints(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("hubs.hpp"), """
                #include "targetcore/rt.hpp"
                namespace calc {
                class calc_hub : public targetcore::hub {};
                class leaf_hub : public calc_hub {};
                struct not_a_hub {};
                }
                """);
        Files.writeString(dir.resolve("hubs.cpp"), """
                #include "targetcore/rt.hpp"
                #include "hubs.hpp"
                void calc_hub::go() {
                    send(dst, "key", payload);
                }
                """);
        AtomicLong clock = new AtomicLong(1_000_000);
        LiveStats stats = new LiveStats(clock::get);
        MessageInfo info = new MessageInfo(new Indexer().index(dir));
        Editing editing = new Editing(info);
        Path hpp = dir.resolve("hubs.hpp").toAbsolutePath().normalize();
        Path cpp = dir.resolve("hubs.cpp").toAbsolutePath().normalize();
        assertTrue(editing.hubLenses(hpp, stats).isEmpty(), "no lens before a tree is seen");

        stats.onTree(new Tree(List.of(new Node(1, "calc", "calc", "calc::calc_hub", 0),
                new Node(2, "calc.a", "a", "calc::leaf_hub", 1), new Node(3, "calc.b", "b", "calc::leaf_hub", 1)), List.of()));
        List<String> lenses = editing.hubLenses(hpp, stats).stream().map(l -> l.id() + ": " + l.title()).toList();
        assertEquals(List.of("calc_hub: 1 live hub of 3 in the tree", "leaf_hub: 2 live hubs of 3 in the tree"), lenses);
        ClassDecl plain = info.index().classNamed("not_a_hub").orElseThrow();
        assertFalse(editing.isHubClass(plain));

        assertTrue(editing.sendHints(cpp, stats).isEmpty(), "nothing seen yet");
        stats.onTraffic(new DebugModel.Traffic(1, "calc.alu", "handle", "calc.key_7", "calc.alu", "key",
                List.of(), "", "", ""));
        List<Editing.Hint> hints = editing.sendHints(cpp, stats);
        assertEquals(1, hints.size(), hints.toString());
        assertEquals("→ calc.alu", hints.getFirst().label());
        assertEquals(4, hints.getFirst().loc().line());

        String hover = editing.liveHover("\"key\"", stats, "calculator.exe, pid 1");
        assertTrue(hover.contains("Seen 1") && hover.contains("dispatched at `calc.alu`"), hover);
    }
}
