package com.ivyware.targetcore.tools.debug;

import com.ivyware.targetcore.tools.debug.Condition.ParseException;
import com.ivyware.targetcore.tools.debug.DebugModel.Field;
import com.ivyware.targetcore.tools.debug.DebugModel.Stop;
import com.ivyware.targetcore.tools.index.Index;
import com.ivyware.targetcore.tools.index.Model.MessageIdDef;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A message breakpoint (docs/debug-hub-v1.md §5): a function breakpoint named
 * {@code <message>[@<hub address>]}, with an optional condition and hit condition.
 *
 * <ul>
 *   <li>{@code <message>} is a {@code P2Pmsg_} name or a C++23 {@code msg::} constant the index
 *       knows (it stands for its wire literal), or a wire literal written as is or quoted
 *       ({@code "LanHello"}, {@code L"LanHello"}, Calculator's {@code key}).
 *   <li>{@code @<hub>} limits it to dispatches on that hub's pumps (exact address).
 *   <li>The hit condition is {@code N} or {@code >= N} (from the Nth qualifying hit on),
 *       {@code > N}, {@code == N} (only the Nth), or {@code % N} (every Nth).
 * </ul>
 */
public final class MessageBreakpoint {
    private static final Pattern HIT = Pattern.compile("\\s*(>=|==|>|%)?\\s*(\\d+)\\s*");

    private final int id;
    private final String name;
    private final String topic;
    private final String hub;
    private final Condition condition;
    private final String hitOp;
    private final long hitN;
    private final MessageIdDef definition;
    private final String error;
    private long hits;

    private MessageBreakpoint(int id, String name, String topic, String hub, Condition condition, String hitOp,
                              long hitN, MessageIdDef definition, String error) {
        this.id = id;
        this.name = name;
        this.topic = topic;
        this.hub = hub;
        this.condition = condition;
        this.hitOp = hitOp;
        this.hitN = hitN;
        this.definition = definition;
        this.error = error;
    }

    /** Parses a breakpoint. One that does not parse or resolve is returned unverified, with its error. */
    public static MessageBreakpoint parse(int id, String name, String condition, String hitCondition, Index index) {
        String n = name == null ? "" : name.strip();
        String message = n, hub = null;
        int at = n.lastIndexOf('@');
        if (at >= 0) {
            message = n.substring(0, at).strip();
            hub = n.substring(at + 1).strip();
            if (hub.isEmpty()) return failed(id, n, "no hub address after '@'");
        }
        if (message.isEmpty()) return failed(id, n, "a message breakpoint is P2Pmsg_X or a wire literal, optionally @hub.address");

        String topic;
        MessageIdDef def = null;
        if (message.startsWith("L\"") && message.endsWith("\"") && message.length() >= 3) {
            topic = message.substring(2, message.length() - 1);
        } else if (message.startsWith("\"") && message.endsWith("\"") && message.length() >= 2) {
            topic = message.substring(1, message.length() - 1);
        } else if (message.startsWith("P2Pmsg_")) {
            List<MessageIdDef> defs = index == null ? List.of() : index.definitionsOf(message);
            Optional<MessageIdDef> withLiteral = defs.stream().filter(d -> d.wireLiteral() != null).findFirst();
            if (withLiteral.isEmpty()) {
                return failed(id, n, index == null
                        ? message + ": no source index (set \"sourceRoots\"), so write the wire literal instead"
                        : message + " is not defined in the indexed sources (or has no literal value)");
            }
            def = withLiteral.get();
            topic = def.wireLiteral();
        } else if (message.contains("msg::")) {
            String key = message.substring(message.lastIndexOf("msg::")); // web::msg::dispatch -> msg::dispatch
            String wire = index == null ? null : index.wireOf(key);
            if (wire == null) {
                return failed(id, n, index == null
                        ? message + ": no source index (set \"sourceRoots\"), so write the wire name instead"
                        : message + " is not a msg:: constant in the indexed sources");
            }
            topic = wire;
        } else {
            topic = message;
        }
        if (topic.isEmpty()) return failed(id, n, "empty wire literal");
        if (def == null && index != null) {
            List<MessageIdDef> defs = index.definitionsWithLiteral(topic);
            if (!defs.isEmpty()) def = defs.getFirst();
        }

        Condition cond = null;
        if (condition != null && !condition.isBlank()) {
            try {
                cond = Condition.parse(condition);
            } catch (ParseException e) {
                return failed(id, n, e.getMessage());
            }
        }
        String op = null;
        long hitN = 0;
        if (hitCondition != null && !hitCondition.isBlank()) {
            Matcher m = HIT.matcher(hitCondition);
            if (!m.matches() || Long.parseLong(m.group(2)) <= 0) {
                return failed(id, n, "hit condition: write N, >= N, > N, == N or % N (N > 0)");
            }
            op = m.group(1) == null ? ">=" : m.group(1);
            hitN = Long.parseLong(m.group(2));
        }
        return new MessageBreakpoint(id, n, topic, hub, cond, op, hitN, def, null);
    }

    private static MessageBreakpoint failed(int id, String name, String error) {
        return new MessageBreakpoint(id, name, null, null, null, null, 0, null, error);
    }

    public int id() {
        return id;
    }

    public String name() {
        return name;
    }

    public boolean verified() {
        return error == null;
    }

    /** Why the breakpoint is unverified, or empty. */
    public Optional<String> error() {
        return Optional.ofNullable(error);
    }

    /** The wire literal the node matches (null when unverified). */
    public String topic() {
        return topic;
    }

    public Optional<String> hub() {
        return Optional.ofNullable(hub);
    }

    /** Where the message ID is defined, when the index knows it. */
    public Optional<MessageIdDef> definition() {
        return Optional.ofNullable(definition);
    }

    public long hits() {
        return hits;
    }

    /**
     * Whether {@code stop} qualifies: its topic and hub match, the condition holds, and then the
     * hit condition (counting this hit). A stop that fails the topic, hub or condition is not a hit.
     */
    public synchronized boolean hit(Stop stop) {
        if (!verified() || !stop.topic().equals(topic)) return false;
        if (hub != null && !stop.hub().equals(hub)) return false;
        if (condition != null && !condition.test(values(stop))) return false;
        hits++;
        if (hitOp == null) return true;
        return switch (hitOp) {
            case ">=" -> hits >= hitN;
            case ">" -> hits > hitN;
            case "==" -> hits == hitN;
            case "%" -> hits % hitN == 0;
            default -> true;
        };
    }

    /** Names a condition can use: the fields by path ('/' or '.'), plus topic, src, dst, hub, action. */
    static Condition.Values values(Stop stop) {
        return name -> {
            switch (name) {
                case "topic": return Optional.of(stop.topic());
                case "src": return Optional.of(stop.src());
                case "dst": return Optional.of(stop.dst());
                case "hub": return Optional.of(stop.hub());
                case "action": return Optional.of(stop.action());
                default: break;
            }
            for (Field f : stop.fields()) {
                if (f.path().equals(name)) return Optional.of(f.value());
            }
            String slashed = name.replace('.', '/');
            for (Field f : stop.fields()) {
                if (f.path().equals(slashed)) return Optional.of(f.value());
            }
            return Optional.empty();
        };
    }

    @Override
    public String toString() {
        return name + (verified() ? " -> " + topic : " (unverified: " + error + ")");
    }
}
