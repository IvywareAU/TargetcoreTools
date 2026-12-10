package com.ivyware.targetcore.tools.debug;

import com.ivyware.targetcore.tools.debug.Records.Record;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * An in-memory node speaking debug-hub v0 and v1: canned replies to every request, split into
 * parts like a real node, and traffic and stops pushed on demand. Records the requests it saw.
 * {@link #breaks} = false makes it a v0 node (no {@code cap break step}).
 */
public class FakeDebugLink extends AbstractDebugLink {
    public final List<String> requests = new CopyOnWriteArrayList<>();
    public volatile boolean closed;
    /** Records per reply part; small so tests exercise reassembly. */
    public int partSize = 3;
    /** Serve v1 (break, step). */
    public volatile boolean breaks = true;
    /** What the v1 requests left behind, for assertions. */
    public final List<String> breakTopics = new CopyOnWriteArrayList<>();
    public final List<Record> held = new CopyOnWriteArrayList<>();
    public volatile boolean pausing;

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
                    breaks ? Records.record("cap", "tree", "pumps", "watch", "decode", "break", "step")
                           : Records.record("cap", "tree", "pumps", "watch", "decode"));
            case DebugModel.BREAK -> {
                breakTopics.clear();
                Records.parse(payload).stream().filter(r -> r.kind().equals("bp")).forEach(r -> breakTopics.add(r.field(0)));
                yield List.of(Records.record("armed", breakTopics.size()));
            }
            case DebugModel.PAUSE -> {
                pausing = true;
                yield List.of(Records.record("pausing", 1));
            }
            case DebugModel.RESUME -> {
                Record r = Records.parse(payload).getFirst();
                int n;
                if (r.kind().equals("continue") && r.field(0).equals("all")) {
                    pausing = false;
                    n = held.size();
                    held.clear();
                } else {
                    n = held.removeIf(h -> h.field(1).equals(r.field(0))) ? 1 : 0;
                    if (r.kind().equals("step") && n == 0) yield List.of(Records.record("error", "unknown", "not held"));
                }
                yield List.of(Records.record("resumed", n));
            }
            case DebugModel.HELD -> {
                List<Record> out = new ArrayList<>();
                out.add(Records.record("pausing", pausing ? 1 : 0));
                held.forEach(h -> out.add(new Record("held", h.fields())));
                yield out;
            }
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

    /** Pushes stops, as the node would when pumps stop; each is also held until resumed. */
    public void pushStop(Record... stops) {
        held.addAll(List.of(stops));
        received(DebugModel.STOP, Records.formatUtf8(List.of(stops)));
    }

    /** A {@code stop} record. */
    public static Record stop(long hold, long thread, String hub, String reason, String topic, String fields) {
        return Records.record("stop", hold, thread, hub, "dispatch", reason, "Lan.Client", hub, topic, fields);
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
