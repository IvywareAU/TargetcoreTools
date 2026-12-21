package com.ivyware.targetcore.tools.debug;

import com.ivyware.targetcore.tools.debug.DebugModel.Stop;
import com.ivyware.targetcore.tools.debug.DebugModel.Traffic;
import com.ivyware.targetcore.tools.index.Index;
import com.ivyware.targetcore.tools.index.Index.TypeSite;
import com.ivyware.targetcore.tools.index.MapFamily;
import com.ivyware.targetcore.tools.index.Model.ClassDecl;
import com.ivyware.targetcore.tools.index.Model.IdUse;
import com.ivyware.targetcore.tools.index.Model.MapDef;
import com.ivyware.targetcore.tools.index.Model.MapEntry;
import com.ivyware.targetcore.tools.index.Model.MessageIdDef;
import com.ivyware.targetcore.tools.index.Model.SourceLoc;
import com.ivyware.targetcore.tools.index.Model.TypeForm;
import com.ivyware.targetcore.tools.index.Model.TypeUse;
import com.ivyware.targetcore.tools.index.Model.UseKind;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The hop stack of a held message (docs/debug-hub-v1.md §5), top first: the handler the hub's
 * map chain gives the message, the hub that holds it, each route hop seen in the traffic tail,
 * and the origin.
 */
public final class HopStack {
    private HopStack() {}

    /** What a frame stands for. */
    public enum Kind { HANDLER, HUB, ROUTE, ORIGIN, WAITING }

    /** One frame. {@code source} is where an editor should jump, when known. */
    public record Frame(Kind kind, String name, Optional<SourceLoc> source) {}

    /**
     * Builds the stack.
     *
     * @param hubClass the C++ class of the holding hub (from the hub tree), or null
     * @param routes   route records from the traffic tail, oldest first
     */
    public static List<Frame> of(Stop stop, String hubClass, List<Traffic> routes, Index index) {
        List<Frame> frames = new ArrayList<>();
        String topicName = topicName(stop.topic(), index);
        frames.add(handler(stop.topic(), hubClass, index)
                .or(() -> cpp23Handler(stop.topic(), hubClass, index))
                .orElseGet(() -> new Frame(Kind.HANDLER,
                (hubClass == null ? stop.hub() : hubClass) + ": no map entry for " + topicName
                        + (index == null ? " (no source index)" : " in the index (a virtual handler, or sources not indexed)"),
                Optional.empty())));
        Optional<SourceLoc> def = definition(stop.topic(), index).map(MessageIdDef::loc);
        frames.add(new Frame(Kind.HUB, topicName + " held at " + stop.hub() + " (" + stop.action() + ", pump "
                + stop.thread() + ")", def));
        // Routes for this message, newest first: the hops it took on its way to this hub.
        List<Frame> hops = new ArrayList<>();
        for (Traffic t : routes) {
            if (t.topic().equals(stop.topic()) && t.src().equals(stop.src()) && t.dst().equals(stop.dst())) {
                hops.addFirst(new Frame(Kind.ROUTE, "routed by " + t.hub() + (t.note().isEmpty() ? "" : " to " + t.note()), def));
            }
        }
        // Repeated sends leave several routes per hop; keep the most recent of each hub.
        Set<String> seenHubs = new HashSet<>();
        for (Frame f : hops) if (seenHubs.add(f.name())) frames.add(f);
        frames.add(new Frame(Kind.ORIGIN, (stop.src().isEmpty() ? "(unknown sender)" : stop.src()) + " (origin)",
                sendSite(stop.topic(), index)));
        return frames;
    }

    /**
     * The single frame of a pump that is paused but holds no message yet. The pump's name is the
     * thread's own name, so the frame does not repeat it (Visual Studio shows both side by side).
     */
    public static List<Frame> waiting(String pumpName) {
        return List.of(new Frame(Kind.WAITING, "waiting: no message held yet; it stops at its next message",
                Optional.empty()));
    }

    /** {@code P2Pmsg_X} when the index knows the literal, else the literal. */
    public static String topicName(String topic, Index index) {
        return definition(topic, index).map(MessageIdDef::macroName).orElse(topic);
    }

    static Optional<MessageIdDef> definition(String topic, Index index) {
        if (index == null) return Optional.empty();
        List<MessageIdDef> defs = index.definitionsWithLiteral(topic);
        return defs.isEmpty() ? Optional.empty() : Optional.of(defs.getFirst());
    }

    /**
     * The handler: the first map entry for the topic in the hub class's map, then up its base
     * chain. A class with no map of its own starts at its nearest base class that has one.
     */
    static Optional<Frame> handler(String topic, String hubClass, Index index) {
        if (index == null) return Optional.empty();
        Set<String> macros = new HashSet<>();
        index.definitionsWithLiteral(topic).forEach(d -> macros.add(d.macroName()));
        if (macros.isEmpty()) return Optional.empty();

        if (hubClass != null) {
            Optional<MapDef> start = Optional.empty();
            Set<String> seen = new HashSet<>();
            for (String c = simpleName(hubClass); c != null && seen.add(c); ) {
                start = index.mapOf(c, MapFamily.MSG);
                if (start.isPresent()) break;
                c = index.classNamed(c).map(ClassDecl::bases).filter(b -> !b.isEmpty())
                        .map(b -> simpleName(b.getFirst())).orElse(null);
            }
            if (start.isPresent()) {
                List<MapDef> maps = new ArrayList<>();
                maps.add(start.get());
                index.baseChain(start.get()).steps().forEach(s -> {
                    if (s.map() != null) maps.add(s.map());
                });
                for (MapDef m : maps) {
                    for (MapEntry e : m.entries()) {
                        if (e.messageArg() != null && macros.contains(e.messageArg())) {
                            return Optional.of(new Frame(Kind.HANDLER, m.className() + "::" + e.handler()
                                    + "  [" + e.macro() + "(" + e.messageArg() + ")]", Optional.of(e.loc())));
                        }
                    }
                }
            }
        }
        // A framework root table (P2PeerTarget.cpp): entries outside any map, kept as handler uses.
        for (String macro : macros) {
            for (IdUse u : index.usesOf(macro)) {
                if (u.kind() == UseKind.HANDLER && u.loc().file().getFileName().toString().equals("P2PeerTarget.cpp")) {
                    return Optional.of(new Frame(Kind.HANDLER, "P2PeerTarget root table: " + macro
                            + (u.function() == null ? "" : " in " + u.function()), Optional.of(u.loc())));
                }
            }
        }
        return Optional.empty();
    }

    /**
     * The handler of a C++23 hub, which has no map: the test of the topic in the hub class's own
     * functions, then its bases'. An {@code ==} test wins over a {@code !=} early return; failing
     * both, a comparison against a member ({@code m.topic != topic_}) is shown as dynamic.
     */
    static Optional<Frame> cpp23Handler(String topic, String hubClass, Index index) {
        if (index == null || hubClass == null) return Optional.empty();
        List<TypeSite> literal = index.typeSitesWithWire(topic).stream()
                .filter(s -> s.use().kind() == UseKind.COMPARE).toList();
        List<TypeSite> dynamic = index.dynamicComparisons();
        Set<String> seen = new HashSet<>();
        for (String c = simpleName(hubClass); c != null && seen.add(c); ) {
            String cls = c;
            Optional<TypeSite> hit = inClass(literal, cls, "==").or(() -> inClass(literal, cls, "!="))
                    .or(() -> inClass(dynamic, cls, null));
            if (hit.isPresent()) {
                TypeUse u = hit.get().use();
                String test = u.subject() + " " + u.op() + " " + u.text()
                        + (u.form() == TypeForm.DYNAMIC ? ", dynamic" : "");
                return Optional.of(new Frame(Kind.HANDLER, u.function() + "  [" + test + "]", Optional.of(u.loc())));
            }
            c = index.classNamed(c).map(ClassDecl::bases).filter(b -> !b.isEmpty())
                    .map(b -> simpleName(b.getFirst())).orElse(null);
        }
        return Optional.empty();
    }

    private static Optional<TypeSite> inClass(List<TypeSite> sites, String cls, String op) {
        return sites.stream()
                .filter(s -> op == null || op.equals(s.use().op()))
                .filter(s -> s.use().function() != null && s.use().function().contains("::")
                        && simpleName(s.use().function().substring(0, s.use().function().lastIndexOf("::"))).equals(cls))
                .findFirst();
    }

    /** The send site of the message when the index has exactly one; with several, none is "the" origin. */
    static Optional<SourceLoc> sendSite(String topic, Index index) {
        if (index == null) return Optional.empty();
        List<SourceLoc> sends = new ArrayList<>();
        for (MessageIdDef d : index.definitionsWithLiteral(topic)) {
            for (IdUse u : index.usesOf(d.macroName())) {
                if (u.kind() == UseKind.SEND) sends.add(u.loc());
            }
        }
        for (TypeSite s : index.typeSitesWithWire(topic)) {
            if (s.use().kind() == UseKind.SEND) sends.add(s.use().loc());
        }
        return sends.size() == 1 ? Optional.of(sends.getFirst()) : Optional.empty();
    }

    static String simpleName(String type) {
        String s = type.strip();
        for (String p : new String[] {"public ", "protected ", "private ", "virtual ", "class ", "struct "}) {
            if (s.startsWith(p)) s = s.substring(p.length()).strip();
        }
        int lt = s.indexOf('<');
        if (lt >= 0) s = s.substring(0, lt);
        int colons = s.lastIndexOf("::");
        return colons >= 0 ? s.substring(colons + 2) : s;
    }
}
