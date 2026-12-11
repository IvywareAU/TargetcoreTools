package com.ivyware.targetcore.tools.query;

import com.ivyware.targetcore.tools.index.Index;
import com.ivyware.targetcore.tools.index.Index.TypeSite;
import com.ivyware.targetcore.tools.index.Model.TypeConstDef;
import com.ivyware.targetcore.tools.index.Model.TypeForm;
import com.ivyware.targetcore.tools.index.Model.AccessRole;
import com.ivyware.targetcore.tools.index.Model.FieldConstDef;
import com.ivyware.targetcore.tools.index.Model.FunctionDef;
import com.ivyware.targetcore.tools.index.Model.IdUse;
import com.ivyware.targetcore.tools.index.Model.MapDef;
import com.ivyware.targetcore.tools.index.Model.MapEntry;
import com.ivyware.targetcore.tools.index.Model.MessageIdDef;
import com.ivyware.targetcore.tools.index.Model.RecordAccess;
import com.ivyware.targetcore.tools.index.Model.SourceLoc;
import com.ivyware.targetcore.tools.index.Model.StructDef;
import com.ivyware.targetcore.tools.index.Model.UseKind;
import com.ivyware.targetcore.tools.query.Payload.FieldUse;
import com.ivyware.targetcore.tools.query.Payload.LinkedStruct;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Answers editor questions about message IDs over one {@link Index} snapshot. Every method is a
 * pure function of the index; only known message IDs get answers, so the editor's C++ server
 * keeps everything else.
 */
public final class MessageInfo {
    private static final Pattern PAYLOAD_NAMES = Pattern.compile(
            "(?i)payload\\s*(?:=|:)?\\s*([A-Za-z_]\\w*)");

    private final Index index;

    public MessageInfo(Index index) {
        this.index = index;
    }

    public Index index() {
        return index;
    }

    /**
     * True when the name is a message symbol this index can say something about: a legacy ID
     * ({@code P2Pmsg_X}), a C++23 constant ({@code msg::x}) or a C++23 literal type ({@code "key"}).
     */
    public boolean isKnown(String name) {
        if (isCpp23Symbol(name)) {
            String wire = index.wireOf(name);
            return wire != null && (!index.typeConstantsWithWire(wire).isEmpty() || !index.typeSitesWithWire(wire).isEmpty())
                    && (!name.startsWith("msg::") || !index.typeConstantsNamed(name).isEmpty());
        }
        return !index.definitionsOf(name).isEmpty() || !index.entriesFor(name).isEmpty();
    }

    /** True for the C++23 symbol forms: {@code msg::x} and a quoted literal type. */
    public static boolean isCpp23Symbol(String name) {
        return name.startsWith("msg::") || (name.length() >= 2 && name.startsWith("\"") && name.endsWith("\""));
    }

    /** The symbol a C++23 site names: its constant's key, or the quoted literal. */
    public static String symbolOf(TypeSite site) {
        return site.use().form() == TypeForm.CONSTANT ? site.use().ref() : "\"" + site.wire() + "\"";
    }

    /**
     * A known message symbol at a source position: the symbol, where its text starts, and the
     * text as written there ({@code P2Pmsg_X}, {@code web::msg::request}, {@code "key"}).
     */
    public record Occurrence(String id, SourceLoc loc, String text) {}

    /** The known message symbol at a 1-based line and 1-based UTF-16 column, if any. */
    public Optional<Occurrence> occurrenceAt(Path file, int line, int column) {
        for (MessageIdDef d : index.definitionsIn(file)) {
            if (covers(d.loc(), d.macroName(), line, column)) return Optional.of(new Occurrence(d.macroName(), d.loc(), d.macroName()));
        }
        for (IdUse u : index.usesIn(file)) {
            if (covers(u.loc(), u.name(), line, column) && isKnown(u.name())) return Optional.of(new Occurrence(u.name(), u.loc(), u.name()));
        }
        for (TypeConstDef c : index.typeConstantsIn(file)) {
            if (covers(c.loc(), c.name(), line, column)) return Optional.of(new Occurrence(c.key(), c.loc(), c.name()));
        }
        for (TypeSite x : index.typeSitesIn(file)) {
            if (x.wire() == null) continue; // dynamic or unresolved
            if (covers(x.use().loc(), x.use().text(), line, column)) {
                return Optional.of(new Occurrence(symbolOf(x), x.use().loc(), x.use().text()));
            }
        }
        return Optional.empty();
    }

    public Optional<String> symbolAt(Path file, int line, int column) {
        return occurrenceAt(file, line, column).map(Occurrence::id);
    }

    private static boolean covers(SourceLoc loc, String name, int line, int column) {
        return loc.line() == line && column >= loc.column() && column <= loc.column() + name.length();
    }

    public List<MessageIdDef> definitions(String name) {
        return index.definitionsOf(name);
    }

    /** Other macro names whose wire literal equals this one's: the same message on the wire. */
    public List<String> wireTwins(String name) {
        Set<String> out = new LinkedHashSet<>();
        for (MessageIdDef d : index.definitionsOf(name)) {
            if (d.wireLiteral() == null) continue;
            for (MessageIdDef t : index.definitionsWithLiteral(d.wireLiteral())) {
                if (!t.macroName().equals(name)) out.add(t.macroName());
            }
        }
        return List.copyOf(out);
    }

    public String wireLiteral(String name) {
        if (isCpp23Symbol(name)) return index.wireOf(name);
        return index.definitionsOf(name).stream().map(MessageIdDef::wireLiteral)
                .filter(l -> l != null).findFirst().orElse(null);
    }

    /**
     * Where "go to definition" leads: a legacy ID's {@code #define}s, a C++23 constant's
     * declaration, and for a literal type every constant and legacy ID with that wire name
     * (C++23 first). {@link Reference#name()} is the text at the location.
     */
    public List<Reference> definitionSites(String name) {
        List<Reference> out = new ArrayList<>();
        if (name.startsWith("msg::")) {
            for (TypeConstDef c : index.typeConstantsNamed(name)) out.add(new Reference(c.name(), RefKind.DEFINITION, c.loc(), false));
        } else if (isCpp23Symbol(name)) {
            String wire = index.wireOf(name);
            for (TypeConstDef c : index.typeConstantsWithWire(wire)) out.add(new Reference(c.name(), RefKind.DEFINITION, c.loc(), true));
            for (MessageIdDef d : index.definitionsWithLiteral(wire)) out.add(new Reference(d.macroName(), RefKind.DEFINITION, d.loc(), true));
        } else {
            for (MessageIdDef d : index.definitionsOf(name)) out.add(new Reference(d.macroName(), RefKind.DEFINITION, d.loc(), false));
        }
        return out;
    }

    /** The wire names a symbol stands for: a legacy ID's literals (normally one), else its wire. */
    private List<String> wiresOf(String name) {
        if (isCpp23Symbol(name)) {
            String w = index.wireOf(name);
            return w == null ? List.of() : List.of(w);
        }
        return index.definitionsOf(name).stream().map(MessageIdDef::wireLiteral).filter(l -> l != null).distinct().toList();
    }

    /** Legacy IDs defined with one of these wire names. */
    private List<String> legacyNamesWithWire(List<String> wires) {
        Set<String> out = new LinkedHashSet<>();
        for (String w : wires) index.definitionsWithLiteral(w).forEach(d -> out.add(d.macroName()));
        return List.copyOf(out);
    }

    /** Reference kinds: the definition, or how a use site uses the ID. */
    public enum RefKind { DEFINITION, HANDLER, SEND, COMPARE, USE }

    /** One reference; {@code sameWire} when it names a wire twin rather than the ID itself. */
    public record Reference(String name, RefKind kind, SourceLoc loc, boolean sameWire) {}

    /**
     * Every site of the symbol and of everything with the same wire name, in both dialects, sorted
     * by file and position. {@link Reference#name()} is the text at the location.
     */
    public List<Reference> references(String name, boolean includeDeclaration) {
        List<Reference> out = new ArrayList<>();
        List<String> names = new ArrayList<>();
        List<String> wires = wiresOf(name);
        if (isCpp23Symbol(name)) {
            names.addAll(legacyNamesWithWire(wires));
        } else {
            names.add(name);
            names.addAll(wireTwins(name));
        }
        for (String w : wires) {
            if (includeDeclaration) {
                for (TypeConstDef c : index.typeConstantsWithWire(w)) {
                    out.add(new Reference(c.name(), RefKind.DEFINITION, c.loc(), !c.key().equals(name)));
                }
            }
            for (TypeSite x : index.typeSitesWithWire(w)) {
                out.add(new Reference(x.use().text(), RefKind.valueOf(x.use().kind().name()), x.use().loc(),
                        !symbolOf(x).equals(name)));
            }
        }
        for (String n : names) {
            boolean twin = !n.equals(name);
            if (includeDeclaration) {
                for (MessageIdDef d : index.definitionsOf(n)) {
                    out.add(new Reference(n, RefKind.DEFINITION, d.loc(), twin));
                }
            }
            for (IdUse u : index.usesOf(n)) {
                out.add(new Reference(n, RefKind.valueOf(u.kind().name()), u.loc(), twin));
            }
        }
        out.sort(Comparator.comparing(Reference::loc));
        return out;
    }

    /** Which side of a message {@link #sites} lists. */
    public enum Side {
        /** Where it is received: map entries (legacy) and topic tests (C++23 {@code ==}/{@code !=}). */
        HANDLERS,
        /** Where it is built or sent. */
        SENDERS;

        boolean includes(RefKind k) {
            return this == HANDLERS ? k == RefKind.HANDLER || k == RefKind.COMPARE : k == RefKind.SEND;
        }
    }

    /**
     * The handlers or the senders of a message, wire twins included: {@link #references} filtered
     * by kind, for editors whose reference list cannot tell them apart (Visual Studio's Find
     * Handlers / Find Senders).
     */
    public List<Reference> sites(String name, Side side) {
        return references(name, false).stream().filter(r -> side.includes(r.kind())).toList();
    }

    /** What the message carries; see {@link Payload}. */
    public Payload payload(String name) {
        List<LinkedStruct> structs = linkedStructs(name);

        String wire = wireLiteral(name);
        Set<String> groups = new LinkedHashSet<>();
        if (wire != null) {
            Pattern w = Pattern.compile("\\b" + Pattern.quote(wire) + "\\b");
            for (FieldConstDef c : index.fieldConsts()) {
                if (!c.groupComment().isEmpty() && w.matcher(c.groupComment()).find()) groups.add(c.groupComment());
            }
        }

        // Sent: follow each send site's payload record to the writes that built it.
        Map<String, Integer> sentSites = new LinkedHashMap<>();
        Map<String, String> sentType = new LinkedHashMap<>();
        int sendSites = 0;
        int withFields = 0;
        for (IdUse u : index.usesOf(name)) {
            if (u.kind() != UseKind.SEND) continue;
            sendSites++;
            Set<String> fields = new LinkedHashSet<>();
            if (u.recordArg() != null) {
                for (RecordAccess a : index.accessesIn(u.loc().file())) {
                    if (a.role() != AccessRole.WRITE) continue;
                    boolean match = u.recordArg().identifier()
                            ? u.recordArg().text().equals(a.receiverRoot()) && a.offset() < u.offset()
                              && java.util.Objects.equals(a.function(), u.function())
                            : u.recordArg().span().contains(a.offset());
                    if (match && fields.add(a.field())) sentType.putIfAbsent(a.field(), typeOf(a.method(), a.field()));
                }
            }
            if (!fields.isEmpty()) withFields++;
            fields.forEach(f -> sentSites.merge(f, 1, Integer::sum));
        }

        // Read: the fields each handler's body reads.
        Map<String, Integer> readSites = new LinkedHashMap<>();
        Map<String, String> readType = new LinkedHashMap<>();
        Map<String, Boolean> readOnlyByShared = new LinkedHashMap<>();
        Set<String> shared = new LinkedHashSet<>();
        Set<String> seenHandlers = new LinkedHashSet<>();
        for (MapEntry e : index.entriesFor(name)) {
            MapDef map = index.mapContaining(e);
            Optional<FunctionDef> fd = resolveHandler(map, e.handler());
            if (fd.isEmpty() || !seenHandlers.add(fd.get().qualifiedName())) continue;
            long served = map.entries().stream().filter(x -> e.handler().equals(x.handler()))
                    .map(MapEntry::messageArg).distinct().count();
            boolean isShared = served > 1;
            Set<String> fields = new LinkedHashSet<>();
            for (RecordAccess a : index.accessesIn(fd.get().loc().file())) {
                if (a.role() == AccessRole.READ && fd.get().body().contains(a.offset()) && fields.add(a.field())) {
                    readType.putIfAbsent(a.field(), typeOf(a.method(), a.field()));
                }
            }
            if (isShared && !fields.isEmpty()) shared.add(fd.get().qualifiedName() + " (" + served + " messages)");
            for (String f : fields) {
                readSites.merge(f, 1, Integer::sum);
                readOnlyByShared.merge(f, isShared, Boolean::logicalAnd);
            }
        }

        return new Payload(structs, List.copyOf(groups),
                fieldUses(sentSites, sentType, Map.of()), fieldUses(readSites, readType, readOnlyByShared),
                sendSites, withFields, List.copyOf(shared));
    }

    private List<FieldUse> fieldUses(Map<String, Integer> sites, Map<String, String> types, Map<String, Boolean> mayOnly) {
        List<FieldUse> out = new ArrayList<>();
        sites.forEach((f, n) -> {
            Optional<FieldConstDef> c = index.fieldConst(f);
            String desc = c.map(FieldConstDef::comment).orElse("");
            String type = types.getOrDefault(f, "");
            if (!desc.isEmpty() && desc.startsWith(type)) desc = desc.substring(type.length()).strip();
            out.add(new FieldUse(f, c.map(FieldConstDef::wireName).orElse(f), type, desc, n,
                    mayOnly.getOrDefault(f, false)));
        });
        return out;
    }

    private String typeOf(String method, String field) {
        String m = method.toLowerCase(Locale.ROOT);
        if (m.contains("u64")) return "u64";
        if (m.contains("i64")) return "i64";
        if (m.contains("str")) return "str";
        if (m.contains("bytes")) return "bytes";
        return index.fieldConst(field).map(FieldConstDef::typeNote).orElse("");
    }

    /** {@code Class::Handler}, looked up in the map's class and then up its base chain. */
    private Optional<FunctionDef> resolveHandler(MapDef map, String handler) {
        if (handler == null) return Optional.empty();
        List<String> classes = new ArrayList<>();
        classes.add(map.className());
        classes.addAll(index.baseChain(map).classNames());
        for (String cls : classes) {
            List<FunctionDef> fds = index.functionsNamed(cls + "::" + handler);
            if (!fds.isEmpty()) return Optional.of(fds.getFirst());
        }
        return Optional.empty();
    }

    /** Structs named as the payload in the ID's comment, or whose own comment names the ID as payload. */
    private List<LinkedStruct> linkedStructs(String name) {
        Map<String, LinkedStruct> out = new LinkedHashMap<>();
        for (MessageIdDef d : index.definitionsOf(name)) {
            Matcher m = PAYLOAD_NAMES.matcher(d.docComment());
            while (m.find()) {
                for (StructDef s : index.structsNamed(m.group(1))) {
                    out.putIfAbsent(s.name() + "@" + s.loc(), new LinkedStruct(s, false));
                }
            }
        }
        Pattern id = Pattern.compile("\\b" + Pattern.quote(name) + "\\b");
        for (StructDef s : index.structs()) {
            String doc = s.docComment();
            if (doc.isEmpty() || !id.matcher(doc).find() || !doc.toLowerCase(Locale.ROOT).contains("payload")) continue;
            boolean reply = doc.toLowerCase(Locale.ROOT).contains("reply");
            out.put(s.name() + "@" + s.loc(), new LinkedStruct(s, reply));
        }
        return List.copyOf(out.values());
    }

    /** Markdown for a hover on the symbol. */
    public String hover(String name) {
        if (isCpp23Symbol(name)) return cpp23Hover(name);
        String legacy = legacyHover(name);
        List<String> wires = wiresOf(name);
        StringBuilder c = new StringBuilder();
        for (String w : wires) cpp23Sites(c, w, "C++23 line");
        return c.isEmpty() ? legacy : legacy + "\n" + c;
    }

    /** Hover for a C++23 constant or literal type, with its legacy counterpart when there is one. */
    private String cpp23Hover(String name) {
        StringBuilder b = new StringBuilder();
        String wire = index.wireOf(name);
        b.append("**").append(name).append("**");
        if (wire != null && name.startsWith("msg::")) b.append(" — wire `\"").append(wire).append("\"`");
        b.append(" (C++23)\n\n");
        if (wire == null) return b.toString();
        List<TypeConstDef> consts = name.startsWith("msg::") ? index.typeConstantsNamed(name) : index.typeConstantsWithWire(wire);
        if (consts.isEmpty()) b.append("Literal type: no `msg::` constant spells it.\n\n");
        for (TypeConstDef c : consts) {
            b.append(name.startsWith("msg::") ? "Defined" : "Constant `" + c.qualifiedName() + "`")
                    .append(name.startsWith("msg::") ? " as `" + c.qualifiedName() + "`" : "")
                    .append(" at ").append(link(c.loc())).append("\n\n");
            if (!c.docComment().isEmpty()) {
                for (String l : c.docComment().split("\n")) b.append("> ").append(l).append("  \n");
                b.append("\n");
            }
        }
        cpp23Sites(b, wire, null);

        // Dynamic comparisons on the same subject may also match this type.
        Set<String> subjects = new LinkedHashSet<>();
        for (TypeSite x : index.typeSitesWithWire(wire)) {
            if (x.use().kind() == UseKind.COMPARE) subjects.add(rootOf(x.use().loc().file()) + "\0" + x.use().subject());
        }
        List<TypeSite> dyn = index.dynamicComparisons().stream()
                .filter(x -> subjects.contains(rootOf(x.use().loc().file()) + "\0" + x.use().subject())).toList();
        if (!dyn.isEmpty()) {
            b.append("**Dynamic comparisons** (may also match; the type is known only at run time)\n\n");
            for (TypeSite x : dyn) {
                b.append("- `").append(x.use().function()).append("`: `").append(x.use().subject()).append(' ')
                        .append(x.use().op()).append(' ').append(x.use().text()).append("` — ").append(link(x.use().loc())).append("\n");
            }
            b.append("\n");
        }

        List<MessageIdDef> legacy = index.definitionsWithLiteral(wire);
        if (legacy.isEmpty()) {
            b.append("No legacy counterpart in the index.\n");
        } else {
            b.append("**Legacy counterpart**\n\n");
            Set<String> seen = new LinkedHashSet<>();
            for (MessageIdDef d : legacy) {
                b.append("- `").append(d.macroName()).append("` — ").append(link(d.loc()));
                if (seen.add(d.macroName())) {
                    int handlers = index.entriesFor(d.macroName()).size();
                    b.append(" — ").append(handlers).append(handlers == 1 ? " map entry" : " map entries");
                }
                b.append("\n");
            }
        }
        return b.toString();
    }

    private Path rootOf(Path file) {
        for (Path r : index.roots()) {
            Path abs = r.toAbsolutePath().normalize();
            if (file.startsWith(abs)) return abs;
        }
        return file.getRoot();
    }

    /** Appends the C++23 compare and send sites of a wire name; nothing when there are none. */
    private void cpp23Sites(StringBuilder b, String wire, String heading) {
        List<TypeSite> sites = index.typeSitesWithWire(wire);
        if (sites.isEmpty()) return;
        if (heading != null) {
            b.append("**").append(heading).append("**: ");
            List<String> consts = index.typeConstantsWithWire(wire).stream()
                    .map(c -> "`" + c.qualifiedName() + "` " + link(c.loc())).toList();
            b.append(consts.isEmpty() ? "literal `\"" + wire + "\"`" : String.join(", ", consts)).append("\n\n");
        }
        List<TypeSite> compares = sites.stream().filter(x -> x.use().kind() == UseKind.COMPARE).toList();
        List<TypeSite> sends = sites.stream().filter(x -> x.use().kind() == UseKind.SEND).toList();
        b.append("**Compared in (").append(compares.size()).append(")**\n\n");
        for (TypeSite x : compares) {
            b.append("- `").append(x.use().function() == null ? "(file scope)" : x.use().function()).append("`: `")
                    .append(x.use().subject()).append(' ').append(x.use().op()).append(' ').append(x.use().text())
                    .append("` — ").append(link(x.use().loc())).append("\n");
        }
        b.append("\n**Sent from (").append(sends.size()).append(")**\n\n");
        for (TypeSite x : sends) {
            b.append("- `").append(x.use().function() == null ? "(file scope)" : x.use().function()).append("` — ")
                    .append(link(x.use().loc())).append("\n");
        }
        long other = sites.size() - compares.size() - sends.size();
        if (other > 0) b.append("\nOther uses: ").append(other).append("\n");
        b.append("\n");
    }

    private String legacyHover(String name) {
        StringBuilder b = new StringBuilder();
        String wire = wireLiteral(name);
        b.append("**").append(name).append("**");
        if (wire != null) b.append(" — wire `\"").append(wire).append("\"`");
        b.append("\n\n");
        for (MessageIdDef d : index.definitionsOf(name)) {
            b.append("Defined at ").append(link(d.loc())).append("\n\n");
            if (!d.docComment().isEmpty()) {
                for (String l : d.docComment().split("\n")) b.append("> ").append(l).append("  \n");
                b.append("\n");
            }
        }

        Payload p = payload(name);
        for (LinkedStruct s : p.structs()) {
            b.append("**").append(s.reply() ? "Reply payload" : "Payload").append(": `")
                    .append(s.struct().name()).append("`**").append(s.struct().packed() ? " (packed)" : "")
                    .append(" — ").append(link(s.struct().loc())).append("\n\n```cpp\n")
                    .append(s.struct().text()).append("\n```\n\n");
        }
        for (String g : p.groupComments()) {
            b.append("**Field group**\n\n```\n").append(g).append("\n```\n\n");
        }
        if (!p.sent().isEmpty()) {
            b.append("**Fields sent** (").append(p.sendSitesWithFields()).append(" of ")
                    .append(p.sendSites()).append(" send sites)\n\n");
            fieldTable(b, p.sent(), "senders");
        }
        if (!p.read().isEmpty()) {
            b.append("**Fields read** by handlers\n\n");
            fieldTable(b, p.read(), "handlers");
            if (!p.sharedHandlers().isEmpty()) {
                b.append("_Shared handler: ").append(String.join(", ", p.sharedHandlers()))
                        .append("; its reads may belong to another message (marked \"may\")._\n\n");
            }
        }

        List<MapEntry> handlers = index.entriesFor(name);
        b.append("**Handlers (").append(handlers.size()).append(")**\n\n");
        for (MapEntry e : handlers) {
            MapDef m = index.mapContaining(e);
            b.append("- `").append(m.className()).append("::").append(e.handler()).append("`")
                    .append(e.isCatch() ? " — catch (" + e.macro() + ")" : "")
                    .append(" — ").append(link(e.loc())).append("\n");
        }
        Map<UseKind, Integer> counts = new TreeMap<>();
        for (IdUse u : index.usesOf(name)) counts.merge(u.kind(), 1, Integer::sum);
        b.append("\nSites: ").append(counts.getOrDefault(UseKind.SEND, 0)).append(" send, ")
                .append(counts.getOrDefault(UseKind.COMPARE, 0)).append(" compare, ")
                .append(counts.getOrDefault(UseKind.USE, 0)).append(" other\n");
        List<String> twins = wireTwins(name);
        if (!twins.isEmpty()) {
            b.append("\n**Same wire message**: ");
            List<String> parts = new ArrayList<>();
            for (String t : twins) {
                index.definitionsOf(t).forEach(d -> parts.add("`" + t + "` " + link(d.loc())));
            }
            b.append(String.join(", ", parts)).append("\n");
        }
        return b.toString();
    }

    private static void fieldTable(StringBuilder b, List<FieldUse> fields, String who) {
        b.append("| field | type | ").append(who).append(" | note |\n|---|---|---|---|\n");
        for (FieldUse f : fields) {
            b.append("| `").append(f.wireName()).append("` (").append(f.constName()).append(") | ")
                    .append(f.type()).append(" | ").append(f.sites()).append(f.mayOnly() ? " (may)" : "")
                    .append(" | ").append(f.description().replace("|", "\\|")).append(" |\n");
        }
        b.append("\n");
    }

    private static String link(SourceLoc loc) {
        return "[" + loc.file().getFileName() + ":" + loc.line() + "](" + loc.file().toUri() + "#L" + loc.line() + ")";
    }

    /** Symbol search results. */
    public enum SymbolKind { MESSAGE, HUB }

    public record Symbol(String name, SymbolKind kind, SourceLoc loc, String detail) {}

    /** Messages (by macro name or wire literal) and hubs (map classes) whose name contains {@code query}. */
    public List<Symbol> symbols(String query, int limit) {
        String q = query.toLowerCase(Locale.ROOT);
        List<Symbol> out = new ArrayList<>();
        for (String id : index.definedIds()) {
            for (MessageIdDef d : index.definitionsOf(id)) {
                String lit = d.wireLiteral() == null ? "" : d.wireLiteral();
                if (id.toLowerCase(Locale.ROOT).contains(q) || lit.toLowerCase(Locale.ROOT).contains(q)) {
                    out.add(new Symbol(id, SymbolKind.MESSAGE, d.loc(), lit.isEmpty() ? d.rawValue() : "\"" + lit + "\""));
                }
            }
        }
        for (MapDef m : index.maps()) {
            if (m.className().toLowerCase(Locale.ROOT).contains(q)) {
                out.add(new Symbol(m.className(), SymbolKind.HUB, m.loc(),
                        m.family().token() + " map, base " + m.baseClassName() + ", " + m.entries().size() + " entries"));
            }
        }
        // C++23: msg:: constants, literal types no constant spells, and hubs (classes that test types).
        for (TypeConstDef c : index.typeConstants()) {
            if (c.qualifiedName().toLowerCase(Locale.ROOT).contains(q) || c.wire().toLowerCase(Locale.ROOT).contains(q)) {
                out.add(new Symbol(c.qualifiedName(), SymbolKind.MESSAGE, c.loc(), "\"" + c.wire() + "\" (C++23)"));
            }
        }
        Map<String, List<TypeSite>> literalTypes = new TreeMap<>();
        Map<String, List<TypeSite>> hubs = new TreeMap<>();
        for (TypeSite x : index.typeSites()) {
            if (x.wire() != null && x.use().form() == TypeForm.LITERAL && index.typeConstantsWithWire(x.wire()).isEmpty()) {
                literalTypes.computeIfAbsent(x.wire(), k -> new ArrayList<>()).add(x);
            }
            String fn = x.use().function();
            if (x.use().kind() == UseKind.COMPARE && fn != null && fn.contains("::")) {
                hubs.computeIfAbsent(fn.substring(0, fn.lastIndexOf("::")), k -> new ArrayList<>()).add(x);
            }
        }
        literalTypes.forEach((wire, sites) -> {
            if (!wire.toLowerCase(Locale.ROOT).contains(q)) return;
            long cmp = sites.stream().filter(x -> x.use().kind() == UseKind.COMPARE).count();
            TypeSite first = sites.stream().filter(x -> x.use().kind() == UseKind.COMPARE).findFirst().orElse(sites.getFirst());
            out.add(new Symbol("\"" + wire + "\"", SymbolKind.MESSAGE, first.use().loc(),
                    "literal type (C++23): " + cmp + " compare, " + (sites.size() - cmp) + " other"));
        });
        hubs.forEach((cls, sites) -> {
            if (!cls.toLowerCase(Locale.ROOT).contains(q) || index.maps().stream().anyMatch(m -> m.className().equals(cls))) return;
            Set<String> fns = new LinkedHashSet<>();
            sites.forEach(x -> fns.add(x.use().function()));
            SourceLoc loc = fns.stream().flatMap(f -> index.functionsNamed(f).stream()).map(FunctionDef::loc)
                    .findFirst().orElse(sites.getFirst().use().loc());
            out.add(new Symbol(cls, SymbolKind.HUB, loc, "C++23 hub: " + sites.size() + " type tests in "
                    + String.join(", ", fns.stream().map(f -> f.substring(f.lastIndexOf("::") + 2)).toList())));
        });
        return out.size() > limit ? out.subList(0, limit) : out;
    }
}
