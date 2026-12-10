package com.ivyware.targetcore.tools.debug;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.ivyware.targetcore.tools.debug.DebugModel.Traffic;
import com.ivyware.targetcore.tools.debug.DebugSession.TrafficEvent;
import com.ivyware.targetcore.tools.debug.Records.Record;
import com.targetcore.ArmResult;
import com.targetcore.P2PMsg;
import com.targetcore.P2PeerConWsa;
import com.targetcore.P2PeerHub;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The Panama path end to end, without the flagged Targetcore build: a Java "node" debug hub
 * (a plain P2PeerHub answering the v0 requests from its sink) and the real adapter link, both
 * authenticated, over loopback TCP, through the real Targetcore.dll.
 */
class TargetcoreLinkSmokeTest {
    static final String NODE = "SmokeNode.Debug";

    @TempDir
    Path dir;

    @Test
    void attachSnapshotWatchDetachOverAnAuthenticatedLink() throws Exception {
        Path dllDir = TargetcoreDebugLink.DEFAULT_DLL_DIR;
        assumeTrue(Files.isRegularFile(dllDir.resolve("Targetcore.dll")),
                "no Targetcore.dll in " + dllDir + " (SKIPPED, not passed)");
        TargetcoreDebugLink.initNative(dllDir);

        Path state = dir.resolve("adapter");
        var me = TargetcoreDebugLink.identity(state);
        assertEquals(128, me.publicPoint().length());

        // ---- the node side ----
        Path nodeKey = dir.resolve("debug.key");
        Path allow = dir.resolve("allow.txt");
        int port = freePortBelow32768();
        List<String> nodeSaw = new CopyOnWriteArrayList<>();
        List<String> log = new ArrayList<>();
        P2PeerHub node = P2PeerHub.ofUtf8(NODE);
        assertTrue(node.provisionAuth(nodeKey.toString()).ok());
        Files.writeString(allow, me.allowLine() + "\n", StandardCharsets.UTF_8);
        node.setAllowList(allow.toString());
        node.requireRevocation(false);
        node.requireSeal(false);
        assertEquals(ArmResult.OK, node.authArm());
        node.setSink((src, dst, msgId, data) -> {
            nodeSaw.add(msgId);
            String payload = new String(data, StandardCharsets.UTF_8);
            for (byte[] part : answer(msgId, payload)) reply(node, src, DebugModel.REPLY, part);
            if (msgId.equals(DebugModel.WATCH) && payload.equals("1")) {
                reply(node, src, DebugModel.TRAFFIC, Records.formatUtf8(List.of(
                        Records.record("msg", 1, "Smoke.App", "dispatch", "Smoke.Client", "Smoke.App", "LanHello",
                                "ver:uint64=3;claim:bstr=gui\\;B", ""),
                        Records.record("dropped", 2))));
            }
            return true;
        });
        boolean nodeUp = node.spawnHub() != 0;
        try {
        assertTrue(nodeUp, "node hub starts");
        P2PeerConWsa service = P2PeerConWsa.serviceFactoryUtf8(TargetcoreDebugLink.ADAPTER_ADDRESS, port);
        assertTrue(node.postConnection(service, 0), "node listens on " + port);

        // ---- the adapter side ----
        var cfg = new TargetcoreDebugLink.Config("127.0.0.1", port, NODE, Path.of(nodeKey + ".pub"), dllDir, state);
        try (DebugSession session = new DebugSession(TargetcoreDebugLink.connect(cfg, log::add), null)) {
            var hello = session.attach();
            assertEquals(4242, hello.pid());
            assertTrue(session.caps().containsAll(List.of("tree", "pumps", "watch", "decode")));

            var tree = session.tree();
            assertEquals(1500, tree.nodes().size(), "three reply parts reassembled");
            assertEquals("Smoke.App.N1499", tree.nodes().getLast().address());

            var pumps = session.pumps();
            assertEquals(1, pumps.pumps().size());
            assertEquals(7, pumps.pumps().getFirst().depth());

            List<TrafficEvent> events = new CopyOnWriteArrayList<>();
            List<Long> dropped = new CopyOnWriteArrayList<>();
            CountDownLatch got = new CountDownLatch(2);
            session.watch(true, new DebugSession.TrafficListener() {
                @Override public void onTraffic(TrafficEvent e) { events.add(e); got.countDown(); }
                @Override public void onDropped(long count) { dropped.add(count); got.countDown(); }
            });
            assertTrue(got.await(10, TimeUnit.SECONDS), "traffic arrived");
            Traffic t = events.getFirst().traffic();
            assertEquals("LanHello", t.topic());
            assertEquals("gui;B", t.fields().get(1).value());
            assertEquals(List.of(2L), dropped);
        }
        } finally {
            if (nodeUp) node.closeHub();
            node.clearSink();
            node.close();
        }
        // The first DbgHello is connect()'s: the link counts as up only once the node answers.
        assertEquals(List.of("DbgHello", "DbgHello", "DbgTree", "DbgPumps", "DbgWatch", "DbgWatch", "DbgBye"), nodeSaw,
                "connect waits for an answer; detach turns watching off and says bye");
        assertTrue(log.getFirst().contains("dialing " + NODE));
    }

    /** Targetcore_c.h takes the port as a signed short: an ephemeral port above 32767 asserts. */
    static int freePortBelow32768() throws java.io.IOException {
        for (int p = 20000 + (int) (ProcessHandle.current().pid() % 5000); p < 32768; p++) {
            try (ServerSocket s = new ServerSocket(p)) {
                return s.getLocalPort();
            } catch (java.io.IOException taken) {
                // next
            }
        }
        throw new java.io.IOException("no free port below 32768");
    }

    private static void reply(P2PeerHub node, String to, String msgId, byte[] payload) {
        node.postMessage(P2PMsg.ofUtf8(NODE, to, msgId, payload));
    }

    /** The v0 replies of a tiny node; DbgTree is big enough to need three parts. */
    private static List<byte[]> answer(String request, String payload) {
        List<Record> body = switch (request) {
            case DebugModel.HELLO -> List.of(
                    Records.record("hello", "kgn-attach", 2, 4242, "C:\\smoke\\node.exe", "Smoke"),
                    Records.record("cap", "tree", "pumps", "watch", "decode"));
            case DebugModel.TREE -> {
                List<Record> nodes = new ArrayList<>();
                for (int i = 0; i < 1500; i++) {
                    nodes.add(Records.record("node", i, "Smoke.App.N" + i, "N" + i, "SmokeHub", 1));
                }
                yield nodes;
            }
            case DebugModel.PUMPS -> List.of(
                    Records.record("hub", 100, "Smoke.App", 7, 12, 0, 15),
                    Records.record("pump", 101, 100, "Smoke.App", "App", "P2PeerHub::RunHub", 7, 0, 345));
            case DebugModel.WATCH -> List.of(Records.record("watching", payload));
            case DebugModel.BYE -> List.of(Records.record("bye"));
            default -> List.of(Records.record("error", "unknown", request));
        };
        // Parts of at most 500 records each: re <request> <n> ... more|end.
        List<byte[]> parts = new ArrayList<>();
        int per = 500;
        int n = Math.max(1, (body.size() + per - 1) / per);
        for (int i = 0; i < n; i++) {
            List<Record> part = new ArrayList<>();
            part.add(Records.record("re", request, i + 1));
            part.addAll(body.subList(i * per, Math.min(body.size(), (i + 1) * per)));
            part.add(Records.record(i == n - 1 ? "end" : "more"));
            parts.add(Records.formatUtf8(part));
        }
        return parts;
    }
}
