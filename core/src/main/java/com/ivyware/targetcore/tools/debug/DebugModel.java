package com.ivyware.targetcore.tools.debug;

import com.ivyware.targetcore.tools.debug.Records.Record;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Typed views of debug-hub records (docs/debug-hub-v0.md §2, debug-hub-v1.md §3-4). */
public final class DebugModel {
    private DebugModel() {}

    /** Request wire literals. */
    public static final String HELLO = "DbgHello";
    public static final String TREE = "DbgTree";
    public static final String PUMPS = "DbgPumps";
    public static final String WATCH = "DbgWatch";
    public static final String BYE = "DbgBye";
    /** v1 requests (break and step). */
    public static final String BREAK = "DbgBreak";
    public static final String PAUSE = "DbgPause";
    public static final String RESUME = "DbgResume";
    public static final String HELD = "DbgHeld";
    /** v2 requests (debug-hub-v2.md §4, §5). */
    public static final String EDIT = "DbgEdit";
    public static final String INJECT = "DbgInject";
    /** Node-to-adapter wire literals. */
    public static final String REPLY = "DbgReply";
    public static final String TRAFFIC = "DbgTraffic";
    /** v1: node-to-adapter stops. */
    public static final String STOP = "DbgStop";

    /** The protocol name and version this adapter speaks. */
    public static final String PROTOCOL = "kgn-attach";
    public static final int VERSION = 2;
    /**
     * The versions it accepts: 2 (the legacy debug hub, debug-hub-v0..v2.md) and 1 (the C++23
     * attach agent over its pipe, through {@link PipeDebugLink}; PLAN-CPP23.md A1). A legacy link
     * accepts 2 only ({@link DebugSession#attach}).
     */
    public static final Set<Integer> VERSIONS = Set.of(1, 2);

    public record Hello(String protocol, int version, long pid, String exe, String root) {
        static Optional<Hello> of(Record r) {
            if (!r.kind().equals("hello")) return Optional.empty();
            return Optional.of(new Hello(r.field(0), (int) r.longField(1), r.longField(2), r.field(3), r.field(4)));
        }
    }

    public record Node(long uid, String address, String name, String cls, int hops) {
        static Optional<Node> of(Record r) {
            if (!r.kind().equals("node")) return Optional.empty();
            return Optional.of(new Node(r.longField(0), r.field(1), r.field(2), r.field(3), (int) r.longField(4)));
        }
    }

    public record Link(String from, String to) {
        static Optional<Link> of(Record r) {
            return r.kind().equals("link") ? Optional.of(new Link(r.field(0), r.field(1))) : Optional.empty();
        }
    }

    public record HubStat(long hubId, String address, long queDepth, long accepted, long throttled, int pumpsMax) {
        static Optional<HubStat> of(Record r) {
            if (!r.kind().equals("hub")) return Optional.empty();
            return Optional.of(new HubStat(r.longField(0), r.field(1), r.longField(2), r.longField(3),
                    r.longField(4), (int) r.longField(5)));
        }
    }

    public record Pump(long pumpId, long hubId, String hubAddress, String name, String func,
                       long depth, long timers, long dispatched) {
        static Optional<Pump> of(Record r) {
            if (!r.kind().equals("pump")) return Optional.empty();
            return Optional.of(new Pump(r.longField(0), r.longField(1), r.field(2), r.field(3), r.field(4),
                    r.longField(5), r.longField(6), r.longField(7)));
        }
    }

    /** A decoded payload field: {@code path:type=value}. */
    public record Field(String path, String type, String value) {
        @Override
        public String toString() {
            return path + "=" + value;
        }
    }

    /**
     * A {@code msg} record. {@code image} is the message's serialized image in hex under
     * {@code DbgWatch 2} (v2 §3), else "" (also when the node kept no whole image).
     */
    public record Traffic(long seq, String hub, String action, String src, String dst, String topic,
                          List<Field> fields, String rawFields, String note, String image) {
        public Traffic(long seq, String hub, String action, String src, String dst, String topic,
                       List<Field> fields, String rawFields, String note) {
            this(seq, hub, action, src, dst, topic, fields, rawFields, note, "");
        }

        static Optional<Traffic> of(Record r) {
            if (!r.kind().equals("msg")) return Optional.empty();
            return Optional.of(new Traffic(r.longField(0), r.field(1), r.field(2), r.field(3), r.field(4),
                    r.field(5), parseFields(r.field(6)), r.field(6), r.field(7), r.field(8)));
        }

        /**
         * A delivery (one per message), as opposed to a hop: {@code dispatch}/{@code inline} from
         * the legacy debug hub, {@code handle} at the destination on kgn-attach. A kgn-attach 2
         * runtime also reports {@code handle} at each router a graph send passes through (the
         * router's on_message runs and sends it on); that one is a {@link #isPassThrough() pass-through}.
         * The hub column is the hub's canonical address and a frame's destination is always an
         * exact address (patterns are never routable), so the two are compared as text.
         */
        public boolean isDelivery() {
            return action.equals("dispatch") || action.equals("inline") || (action.equals("handle") && !isPassThrough());
        }

        /** A kgn-attach 2 {@code handle} at a router on the way: its hub is not the destination. */
        public boolean isPassThrough() {
            return action.equals("handle") && !dst.isEmpty() && !hub.equals(dst);
        }

        /**
         * A hop on the way to the receiver: {@code route} from the legacy debug hub, {@code forward}
         * (down the tree) and {@code up} (to the parent) from a kgn-attach 1 program, and on
         * kgn-attach 2 a {@code send} by a router (any hub but the message's source; the note
         * names the next hop). The source's own {@code send} is the message's start, not a hop.
         */
        public boolean isHop() {
            return action.equals("route") || action.equals("forward") || action.equals("up")
                    || (action.equals("send") && !src.isEmpty() && !hub.equals(src));
        }
    }

    /**
     * A held pump (v1 §4): a {@code stop} record pushed in {@code DbgStop}, or a {@code held}
     * record in the {@code DbgHeld} reply. {@code reason} is {@code break}, {@code pause} or
     * {@code step}.
     */
    public record Stop(long hold, long thread, String hub, String action, String reason, String src,
                       String dst, String topic, List<Field> fields, String rawFields) {
        static Optional<Stop> of(Record r) {
            if (!r.kind().equals("stop") && !r.kind().equals("held")) return Optional.empty();
            return Optional.of(new Stop(r.longField(0), r.longField(1), r.field(2), r.field(3), r.field(4),
                    r.field(5), r.field(6), r.field(7), parseFields(r.field(8)), r.field(8)));
        }
    }

    /** The {@code DbgHeld} reply. */
    public record HeldState(boolean pausing, List<Stop> held) {}

    public record Dropped(long count) {
        static Optional<Dropped> of(Record r) {
            return r.kind().equals("dropped") ? Optional.of(new Dropped(r.longField(0))) : Optional.empty();
        }
    }

    public record Error(String code, String text) {
        static Optional<Error> of(Record r) {
            return r.kind().equals("error") ? Optional.of(new Error(r.field(0), r.field(1))) : Optional.empty();
        }
    }

    /** The pumps snapshot. */
    public record Snapshot(List<HubStat> hubs, List<Pump> pumps) {}

    /** The hub tree. */
    public record Tree(List<Node> nodes, List<Link> links) {}

    /** {@code cap} words of a hello reply, in the node's order. */
    static Set<String> caps(List<Record> reply) {
        Set<String> out = new java.util.LinkedHashSet<>();
        for (Record r : reply) if (r.kind().equals("cap")) out.addAll(r.fields());
        return java.util.Collections.unmodifiableSet(out);
    }

    /**
     * Splits {@code a:int32=5;b/c:wstr=x\;y} into fields. In values, {@code \;} and {@code \=}
     * stand for {@code ;} and {@code =}.
     */
    public static List<Field> parseFields(String s) {
        List<Field> out = new ArrayList<>();
        if (s.isEmpty()) return out;
        List<String> items = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length() && (s.charAt(i + 1) == ';' || s.charAt(i + 1) == '=')) {
                cur.append('\\').append(s.charAt(++i)); // keep the escape until the item is split
            } else if (c == ';') {
                items.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        items.add(cur.toString());
        for (String item : items) {
            if (item.isEmpty()) continue;
            int eq = unescapedIndex(item, '=');
            String head = eq < 0 ? item : item.substring(0, eq);
            String value = eq < 0 ? "" : item.substring(eq + 1);
            int colon = head.lastIndexOf(':');
            String path = colon < 0 ? head : head.substring(0, colon);
            String type = colon < 0 ? "" : head.substring(colon + 1);
            out.add(new Field(path, type, value.replace("\\;", ";").replace("\\=", "=")));
        }
        return out;
    }

    private static int unescapedIndex(String s, char c) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '\\') {
                i++;
            } else if (s.charAt(i) == c) {
                return i;
            }
        }
        return -1;
    }
}
