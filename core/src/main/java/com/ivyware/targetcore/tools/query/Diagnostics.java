package com.ivyware.targetcore.tools.query;

import com.ivyware.targetcore.tools.index.CppFileScanner;
import com.ivyware.targetcore.tools.index.Index;
import com.ivyware.targetcore.tools.index.MapMacros;
import com.ivyware.targetcore.tools.index.MapMacros.EntryKind;
import com.ivyware.targetcore.tools.index.MapMacros.HandlerType;
import com.ivyware.targetcore.tools.index.Model.DefKind;
import com.ivyware.targetcore.tools.index.Model.IdUse;
import com.ivyware.targetcore.tools.index.Model.MapDef;
import com.ivyware.targetcore.tools.index.Model.MapEntry;
import com.ivyware.targetcore.tools.index.Model.MessageIdDef;
import com.ivyware.targetcore.tools.index.Model.MethodDecl;
import com.ivyware.targetcore.tools.index.Model.SourceLoc;
import com.ivyware.targetcore.tools.index.Model.TypeConstDef;
import com.ivyware.targetcore.tools.index.Model.TypeForm;
import com.ivyware.targetcore.tools.index.Model.UseKind;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * L2 warnings over one index snapshot (docs/lsp-l2-l3.md). Every rule reports only what the
 * index can prove and stays silent when it can't tell: the Phase 4 gate is "no false warnings".
 */
public final class Diagnostics {
    private Diagnostics() {}

    public enum Severity { ERROR, WARNING, INFORMATION }

    /** Rule codes, shown as the diagnostic's code. */
    public static final String UNHANDLED = "unhandled";
    public static final String UNRESOLVED = "unresolved";
    public static final String CONFLICT = "conflict";
    public static final String DUPLICATE = "duplicate";
    public static final String SIGNATURE = "signature";
    /** C++23 (PLAN-CPP23.md N2): a topic literal that spells a {@code msg::} constant's wire name. */
    public static final String LITERAL_CONSTANT = "literal-constant";
    /** C++23: a type that is sent but that nothing compares against, on either line. */
    public static final String UNCOMPARED = "uncompared";
    /** C++23: a type that is compared against but that nothing sends, on either line. */
    public static final String UNSENT = "unsent";
    /** A hub container that {@code container::validate()} rejects (see {@link ContainerCheck}). */
    public static final String CONTAINER = "container";

    /** One finding; {@code length} is the length of the flagged text at {@code loc}. */
    public record Diagnostic(SourceLoc loc, int length, Severity severity, String code, String message) {
        @Override
        public String toString() {
            return loc.file().getFileName() + ":" + loc.line() + ":" + loc.column() + " " + code + ": " + message;
        }
    }

    /** Equivalent spellings of the parameter types the entry macros cast to (P2Peer.h typedefs). */
    private static final Map<String, String> TYPE_ALIASES = Map.of(
            "const T_ADDR*", "P2PaddrSTR",
            "unsigned int", "P2Psize_t",
            "unsigned", "P2Psize_t");

    /** All findings, sorted by file and position. */
    public static List<Diagnostic> compute(Index index) {
        List<Diagnostic> out = new ArrayList<>();
        unhandled(index, out);
        unresolved(index, out);
        definitions(index, out);
        signatures(index, out);
        literalConstants(index, out);
        cpp23Traffic(index, out);
        out.sort(Comparator.comparing(Diagnostic::loc).thenComparing(Diagnostic::code));
        return out;
    }

    /** Findings grouped by file; every indexed file is present, with an empty list when clean. */
    public static Map<Path, List<Diagnostic>> byFile(Index index) {
        Map<Path, List<Diagnostic>> out = new TreeMap<>();
        index.files().forEach(f -> out.put(f.file(), new ArrayList<>()));
        for (Diagnostic d : compute(index)) out.computeIfAbsent(d.loc().file(), k -> new ArrayList<>()).add(d);
        return out;
    }

    // ---- unhandled -------------------------------------------------------------------------

    private static void unhandled(Index index, List<Diagnostic> out) {
        List<MapEntry> peeks = index.entries().stream().filter(e -> e.kind() == EntryKind.PEEK).toList();
        for (String name : index.definedIds()) {
            List<MessageIdDef> defs = index.definitionsOf(name);
            // Targetcore's own IDs (P2PmsgID variables) are framework vocabulary: applications
            // outside the index handle them.
            if (defs.stream().anyMatch(d -> d.kind() == DefKind.VARIABLE)) continue;
            Set<String> names = wireGroup(index, name);
            int sends = 0;
            boolean received = false;
            for (String n : names) {
                if (!index.entriesFor(n).isEmpty()) received = true;
                for (IdUse u : index.usesOf(n)) {
                    if (u.kind() == UseKind.SEND) sends++;
                    if (u.kind() == UseKind.HANDLER || u.kind() == UseKind.COMPARE) received = true;
                }
            }
            String literal = defs.stream().map(MessageIdDef::wireLiteral).filter(l -> l != null).findFirst().orElse(null);
            // A C++23 hub comparing against the same wire name receives it too (one wire, two lines).
            if (literal != null && !sitesOf(index, literal, UseKind.COMPARE).isEmpty()) received = true;
            if (received || sends == 0) continue;
            if (peeks.stream().anyMatch(p -> peekMatches(p, literal))) continue;
            for (MessageIdDef d : defs) {
                // Information, not a warning: a receiver may live outside the indexed sources (another
                // process or language; the debug hub's replies go to the Java adapter).
                out.add(new Diagnostic(d.loc(), name.length(), Severity.INFORMATION, UNHANDLED,
                        name + " is sent (" + sends + (sends == 1 ? " site" : " sites")
                                + ") but has no handler in the indexed sources"
                                + (names.size() > 1 ? " under any of " + names : "")
                                + "; a peer outside them may handle it"));
            }
        }
    }

    /** The name plus every macro sharing its wire literal. */
    private static Set<String> wireGroup(Index index, String name) {
        Set<String> out = new LinkedHashSet<>();
        out.add(name);
        for (MessageIdDef d : index.definitionsOf(name)) {
            if (d.wireLiteral() == null) continue;
            index.definitionsWithLiteral(d.wireLiteral()).forEach(t -> out.add(t.macroName()));
        }
        return out;
    }

    /** True when a PEEK entry's wildcard may match the literal; a non-literal wildcard may match anything. */
    private static boolean peekMatches(MapEntry peek, String literal) {
        String arg = peek.args().isEmpty() ? "" : peek.args().getFirst().strip();
        var m = Pattern.compile("^(?:L|u8|u|U)?\"(.*)\"$").matcher(arg);
        if (!m.matches()) return true;
        if (literal == null) return false;
        String glob = m.group(1);
        StringBuilder re = new StringBuilder();
        for (char c : glob.toCharArray()) {
            switch (c) {
                case '*' -> re.append(".*");
                case '?' -> re.append('.');
                default -> re.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return literal.matches(re.toString());
    }

    // ---- unresolved ------------------------------------------------------------------------

    private static void unresolved(Index index, List<Diagnostic> out) {
        for (MapEntry e : index.unresolvedEntries()) {
            if (!e.messageArg().startsWith(CppFileScanner.ID_PREFIX)) continue;
            SourceLoc loc = argLoc(index, e);
            out.add(new Diagnostic(loc, e.messageArg().length(), Severity.ERROR, UNRESOLVED,
                    e.messageArg() + " has no definition in the indexed sources"));
        }
    }

    /** Where the entry's message argument starts: its use site, else the macro. */
    private static SourceLoc argLoc(Index index, MapEntry e) {
        for (IdUse u : index.usesIn(e.loc().file())) {
            if (u.name().equals(e.messageArg()) && u.loc().line() == e.loc().line() && u.kind() == UseKind.HANDLER) {
                return u.loc();
            }
        }
        return e.loc();
    }

    // ---- conflict and duplicate ------------------------------------------------------------

    private static void definitions(Index index, List<Diagnostic> out) {
        // Conflict: one name, two values, in one root.
        for (var entry : index.conflictingDefinitions().entrySet()) {
            Map<Path, List<MessageIdDef>> byRoot = entry.getValue().stream()
                    .collect(Collectors.groupingBy(d -> rootOf(index, d.loc().file()), LinkedHashMap::new, Collectors.toList()));
            for (List<MessageIdDef> defs : byRoot.values()) {
                if (defs.stream().map(MessageIdDef::rawValue).distinct().count() < 2) continue;
                for (MessageIdDef d : defs) {
                    String others = defs.stream().filter(o -> o != d)
                            .map(o -> o.rawValue() + " at " + o.loc().file().getFileName() + ":" + o.loc().line())
                            .collect(Collectors.joining(", "));
                    out.add(new Diagnostic(d.loc(), d.macroName().length(), Severity.ERROR, CONFLICT,
                            d.macroName() + " = " + d.rawValue() + " is also defined as " + others));
                }
            }
        }
        // Duplicate: one literal, two names, in one root. Across roots it is a deliberate twin.
        for (var entry : index.duplicateWireLiterals().entrySet()) {
            Map<Path, List<MessageIdDef>> byRoot = entry.getValue().stream()
                    .collect(Collectors.groupingBy(d -> rootOf(index, d.loc().file()), LinkedHashMap::new, Collectors.toList()));
            for (List<MessageIdDef> defs : byRoot.values()) {
                if (defs.stream().map(MessageIdDef::macroName).distinct().count() < 2) continue;
                for (MessageIdDef d : defs) {
                    String others = defs.stream().filter(o -> !o.macroName().equals(d.macroName()))
                            .map(o -> o.macroName() + " (" + o.loc().file().getFileName() + ":" + o.loc().line() + ")")
                            .distinct().collect(Collectors.joining(", "));
                    out.add(new Diagnostic(d.loc(), d.macroName().length(), Severity.WARNING, DUPLICATE,
                            "wire literal \"" + entry.getKey() + "\" is also defined by " + others
                                    + ": both names are one message on the wire"));
                }
            }
        }
    }

    /** The index root holding {@code file} (the longest matching root), or the file's folder. */
    static Path rootOf(Index index, Path file) {
        Path best = null;
        for (Path r : index.roots()) {
            Path abs = r.toAbsolutePath().normalize();
            if (file.startsWith(abs) && (best == null || abs.getNameCount() > best.getNameCount())) best = abs;
        }
        return best != null ? best : file.getParent();
    }

    // ---- C++23: literal spells a constant (PLAN-CPP23.md N2) ---------------------------------

    /**
     * A topic literal at a comparison or a send ({@code send(dst, "x", ...)}) whose value is the
     * wire name of a {@code msg::} constant: the constant exists, so a typo in either goes unseen.
     * Only type sites count, never other strings (JSON keys, config keys, log text).
     */
    private static void literalConstants(Index index, List<Diagnostic> out) {
        for (Index.TypeSite s : index.typeSites()) {
            if (s.use().form() != TypeForm.LITERAL || Index.isLiteralArg(s.use())) continue;
            List<TypeConstDef> c = index.typeConstantsWithWire(s.wire());
            if (c.isEmpty()) continue;
            TypeConstDef k = c.getFirst();
            out.add(new Diagnostic(s.use().loc(), s.use().text().length(), Severity.WARNING, LITERAL_CONSTANT,
                    s.use().text() + " spells the wire name of " + k.qualifiedName() + " ("
                            + k.loc().file().getFileName() + ":" + k.loc().line() + "); use the constant"));
        }
    }

    // ---- C++23: sent but never compared, compared but never sent ---------------------------

    /** What the index knows about one wire name, on both lines. */
    private record Traffic(int sends, int compares, int otherUses) {}

    private static Traffic traffic(Index index, String wire) {
        int sends = 0, compares = 0, other = 0;
        for (Index.TypeSite s : index.typeSitesWithWire(wire)) {
            switch (s.use().kind()) {
                case SEND -> sends++;
                case COMPARE, HANDLER -> compares++;
                case USE -> other++;
            }
        }
        for (MessageIdDef d : index.definitionsWithLiteral(wire)) {
            if (!index.entriesFor(d.macroName()).isEmpty()) compares++;
            for (IdUse u : index.usesOf(d.macroName())) {
                switch (u.kind()) {
                    case SEND -> sends++;
                    case COMPARE, HANDLER -> compares++;
                    case USE -> other++;
                }
            }
        }
        for (MapEntry p : index.entries()) {
            if (p.kind() == EntryKind.PEEK && peekMatches(p, wire)) compares++;
        }
        return new Traffic(sends, compares, other);
    }

    /**
     * Information, like legacy {@code unhandled}: a peer outside the indexed sources (another
     * process, the other line, a test) may be the missing sender or receiver. Silent when a
     * type is neither sent nor compared ({@code msg::wt_datagram}, declared for later), and
     * {@code unsent} is silent when the type has any other use (stored, returned, passed on):
     * the index can't tell that it is never sent.
     */
    private static void cpp23Traffic(Index index, List<Diagnostic> out) {
        Set<String> wires = new java.util.TreeSet<>();
        index.typeSites().stream().map(Index.TypeSite::wire).filter(w -> w != null).forEach(wires::add);
        index.typeConstants().forEach(c -> wires.add(c.wire()));
        // A dynamic comparison (m.topic != topic_) may receive any type: no uncompared finding for
        // a type sent from a root that has one.
        Set<Path> dynamicRoots = new java.util.HashSet<>();
        index.dynamicComparisons().forEach(d -> dynamicRoots.add(rootOf(index, d.use().loc().file())));
        for (String wire : wires) {
            Traffic t = traffic(index, wire);
            List<TypeConstDef> consts = index.typeConstantsWithWire(wire);
            String name = consts.isEmpty() ? "\"" + wire + "\"" : consts.getFirst().key();
            boolean maybeDynamic = sitesOf(index, wire, UseKind.SEND).stream()
                    .anyMatch(s -> dynamicRoots.contains(rootOf(index, s.use().loc().file())));
            if (t.sends() > 0 && t.compares() == 0 && !maybeDynamic) {
                String msg = name + " is sent (" + t.sends() + (t.sends() == 1 ? " site" : " sites")
                        + ") but no hub in the indexed sources compares against it; a peer outside them may";
                if (!consts.isEmpty()) {
                    consts.forEach(c -> out.add(new Diagnostic(c.loc(), c.name().length(), Severity.INFORMATION, UNCOMPARED, msg)));
                } else {
                    sitesOf(index, wire, UseKind.SEND).forEach(s -> out.add(new Diagnostic(s.use().loc(),
                            s.use().text().length(), Severity.INFORMATION, UNCOMPARED, msg)));
                }
            }
            if (t.compares() > 0 && t.sends() == 0 && t.otherUses() == 0) {
                String msg = name + " is compared against (" + t.compares() + (t.compares() == 1 ? " site" : " sites")
                        + ") but nothing in the indexed sources sends it; a peer outside them may";
                if (!consts.isEmpty()) {
                    consts.forEach(c -> out.add(new Diagnostic(c.loc(), c.name().length(), Severity.INFORMATION, UNSENT, msg)));
                } else {
                    sitesOf(index, wire, UseKind.COMPARE).forEach(s -> out.add(new Diagnostic(s.use().loc(),
                            s.use().text().length(), Severity.INFORMATION, UNSENT, msg)));
                }
            }
        }
    }

    private static List<Index.TypeSite> sitesOf(Index index, String wire, UseKind kind) {
        return index.typeSitesWithWire(wire).stream().filter(s -> s.use().kind() == kind).toList();
    }

    // ---- handler signatures ----------------------------------------------------------------

    /** How much the signature rule could check: entries with a handler, and handlers found. */
    public record SignatureCoverage(int entries, int found, int matched) {}

    public static SignatureCoverage signatureCoverage(Index index) {
        int[] n = new int[3];
        forEachHandler(index, (e, want, found, decls) -> {
            n[0]++;
            if (found != null) n[1]++;
            if (found != null && decls.stream().anyMatch(d -> matches(d, want))) n[2]++;
        });
        return new SignatureCoverage(n[0], n[1], n[2]);
    }

    private interface HandlerVisitor {
        void visit(MapEntry e, HandlerType want, String foundIn, List<MethodDecl> decls);
    }

    /** Each entry with a handler: the class its name is first declared in (or null) and those declarations. */
    private static void forEachHandler(Index index, HandlerVisitor v) {
        for (MapDef map : index.maps()) {
            List<String> classes = new ArrayList<>();
            classes.add(map.className());
            classes.addAll(index.baseChain(map).classNames());
            for (MapEntry e : map.entries()) {
                if (e.handler() == null || e.handler().isEmpty()) continue;
                Optional<HandlerType> want = MapMacros.handlerType(e.macro());
                if (want.isEmpty()) continue;
                String found = null;
                List<MethodDecl> decls = List.of();
                for (String cls : classes) {
                    decls = index.methodsNamed(cls + "::" + e.handler());
                    if (!decls.isEmpty()) {
                        found = cls;
                        break;
                    }
                }
                v.visit(e, want.get(), found, decls);
            }
        }
    }

    private static void signatures(Index index, List<Diagnostic> out) {
        forEachHandler(index, (e, want, found, decls) -> {
            if (found == null) return; // not in the index: can't tell
            if (decls.stream().anyMatch(d -> matches(d, want))) return;
            MethodDecl d = decls.getFirst();
            out.add(new Diagnostic(e.loc(), e.macro().length(), Severity.WARNING, SIGNATURE,
                    e.macro() + " casts its handler to " + want.text() + ", but " + found + "::"
                            + e.handler() + " is " + d.signature().text() + " ("
                            + d.loc().file().getFileName() + ":" + d.loc().line()
                            + "); the cast compiles, the call is undefined"));
        });
    }

    static boolean matches(MethodDecl d, HandlerType want) {
        String ret = d.signature().returnType();
        if (!MapMacros.MAP_RESULT_TYPES.contains(ret) && !ret.equals(want.returnType())) return false;
        List<String> have = d.signature().paramTypes();
        if (have.size() != want.params().size()) return false;
        for (int i = 0; i < have.size(); i++) {
            if (!canonical(have.get(i)).equals(canonical(want.params().get(i)))) return false;
        }
        return true;
    }

    private static String canonical(String type) {
        String t = CppFileScanner.normalizeType(type);
        return TYPE_ALIASES.getOrDefault(t, t);
    }
}
