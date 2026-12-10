package com.ivyware.targetcore.tools.debug;

import com.ivyware.targetcore.tools.debug.Records.Record;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Typed views of debug-hub records (docs/debug-hub-v0.md §2). */
public final class DebugModel {
    private DebugModel() {}

    /** Request wire literals. */
    public static final String HELLO = "DbgHello";
    public static final String TREE = "DbgTree";
    public static final String PUMPS = "DbgPumps";
    public static final String WATCH = "DbgWatch";
    public static final String BYE = "DbgBye";
    /** Node-to-adapter wire literals. */
    public static final String REPLY = "DbgReply";
    public static final String TRAFFIC = "DbgTraffic";

    /** The protocol name and version this adapter speaks. */
    public static final String PROTOCOL = "kgn-attach";
    public static final int VERSION = 2;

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

    public record Traffic(long seq, String hub, String action, String src, String dst, String topic,
                          List<Field> fields, String rawFields, String note) {
        static Optional<Traffic> of(Record r) {
            if (!r.kind().equals("msg")) return Optional.empty();
            return Optional.of(new Traffic(r.longField(0), r.field(1), r.field(2), r.field(3), r.field(4),
                    r.field(5), parseFields(r.field(6)), r.field(6), r.field(7)));
        }
    }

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

    /** {@code cap} words of a hello reply. */
    static Set<String> caps(List<Record> reply) {
        return reply.stream().filter(r -> r.kind().equals("cap")).flatMap(r -> r.fields().stream())
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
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
