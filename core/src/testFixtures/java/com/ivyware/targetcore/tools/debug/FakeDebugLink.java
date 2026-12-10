package com.ivyware.targetcore.tools.debug;

import com.ivyware.targetcore.tools.debug.Records.Record;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * An in-memory node speaking debug-hub v0: canned replies to every request, split into parts
 * like a real node, and traffic pushed on demand. Records the requests it saw.
 */
public class FakeDebugLink extends AbstractDebugLink {
    public final List<String> requests = new CopyOnWriteArrayList<>();
    public volatile boolean closed;
    /** Records per reply part; small so tests exercise reassembly. */
    public int partSize = 3;

    @Override
    protected void send(String request, String payload) {
        requests.add(payload.isEmpty() ? request : request + " " + payload);
        List<Record> body = reply(request, payload);
        int n = Math.max(1, (body.size() + partSize - 1) / partSize);
        for (int i = 0; i < n; i++) {
            List<Record> part = new ArrayList<>();
            part.add(Records.record("re", request, i + 1));
            part.addAll(body.subList(i * partSize, Math.min(body.size(), (i + 1) * partSize)));
            part.add(Records.record(i == n - 1 ? "end" : "more"));
            received(DebugModel.REPLY, Records.formatUtf8(part));
        }
    }

    /** The node's reply records for a request. Override to change the node. */
    protected List<Record> reply(String request, String payload) {
        return switch (request) {
            case DebugModel.HELLO -> List.of(
                    Records.record("hello", "kgn-attach", 2, 4242, "C:\\nodes\\LanNode.exe", "Lan"),
                    Records.record("cap", "tree", "pumps", "watch", "decode"));
            case DebugModel.TREE -> List.of(
                    Records.record("node", 1, "Lan", "Lan", "LanNode", 0),
                    Records.record("node", 2, "Lan.P", "P", "LanSubHub", 1),
                    Records.record("node", 3, "Lan.P.Web", "Web", "LanWebHub", 2),
                    Records.record("link", "Lan", "Lan.P"),
                    Records.record("link", "Lan.P", "Lan.P.Web"));
            case DebugModel.PUMPS -> List.of(
                    Records.record("hub", 100, "Lan", 3, 120, 0, 15),
                    Records.record("hub", 200, "Lan.P.Web", 0, 8, 0, 15),
                    Records.record("pump", 100, 100, "Lan", "Lan", "P2PeerHub::RunHub", 3, 0, 1200),
                    Records.record("pump", 101, 100, "Lan", "Lan#2", "P2PeerTarget::RunPump", 0, 1, 40),
                    Records.record("pump", 200, 200, "Lan.P.Web", "Web", "P2PeerHub::RunHub", 0, 0, 8),
                    Records.record("pump", 300, 300, "Lan.Debug", "Debug", "P2PeerDebug", 0, 0, 5));
            case DebugModel.WATCH -> List.of(Records.record("watching", payload));
            case DebugModel.BYE -> List.of(Records.record("bye"));
            default -> List.of(Records.record("error", "unknown", request));
        };
    }

    /** Pushes one traffic batch, as the node would while watching. */
    public void push(Record... records) {
        received(DebugModel.TRAFFIC, Records.formatUtf8(List.of(records)));
    }

    /** A {@code msg} record. */
    public static Record msg(long seq, String hub, String action, String topic, String fields) {
        return Records.record("msg", seq, hub, action, "Lan.Client", hub, topic, fields, "");
    }

    @Override
    protected void closeTransport() {
        closed = true;
    }
}
