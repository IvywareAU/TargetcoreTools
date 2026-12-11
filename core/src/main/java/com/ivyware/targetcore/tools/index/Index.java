package com.ivyware.targetcore.tools.index;

import com.ivyware.targetcore.tools.index.Model.ClassDecl;
import com.ivyware.targetcore.tools.index.Model.Dialect;
import com.ivyware.targetcore.tools.index.Model.Include;
import com.ivyware.targetcore.tools.index.Model.TypeConstDef;
import com.ivyware.targetcore.tools.index.Model.TypeForm;
import com.ivyware.targetcore.tools.index.Model.TypeUse;
import com.ivyware.targetcore.tools.index.Model.FieldConstDef;
import com.ivyware.targetcore.tools.index.Model.FileScan;
import com.ivyware.targetcore.tools.index.Model.FunctionDef;
import com.ivyware.targetcore.tools.index.Model.IdUse;
import com.ivyware.targetcore.tools.index.Model.MapDecl;
import com.ivyware.targetcore.tools.index.Model.MapDef;
import com.ivyware.targetcore.tools.index.Model.MapEntry;
import com.ivyware.targetcore.tools.index.Model.MessageIdDef;
import com.ivyware.targetcore.tools.index.Model.MethodDecl;
import com.ivyware.targetcore.tools.index.Model.RecordAccess;
import com.ivyware.targetcore.tools.index.Model.StructDef;
import com.ivyware.targetcore.tools.index.Model.Warning;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * The message index of one or more source trees: maps, entries, P2Pmsg_ definitions and the
 * links between them. Immutable once built.
 */
public final class Index {
    /** Framework classes whose maps live in Targetcore; a base chain that reaches one is complete. */
    public static final Set<String> FRAMEWORK_ROOTS = Set.of("P2PeerHub", "P2PeerTarget");

    private final List<Path> roots;
    private final List<FileScan> files;
    private final List<MapDef> maps;
    private final List<MapEntry> entries;
    private final List<MessageIdDef> idDefs;
    private final List<MapDecl> decls;
    private final List<ClassDecl> classes;
    private final List<Warning> warnings;
    private final Map<String, List<MessageIdDef>> defsByName;
    private final Map<String, List<MapEntry>> entriesByMessage;
    private final Map<MapFamily, Map<String, MapDef>> mapsByClass;
    private final Map<String, ClassDecl> classesByName;
    private final Map<MapEntry, MapDef> mapOfEntry = new IdentityHashMap<>();
    private final List<IdUse> uses;
    private final Map<String, List<IdUse>> usesByName;
    private final Map<Path, List<IdUse>> usesByFile;
    private final Map<Path, List<MessageIdDef>> defsByFile;
    private final Map<String, List<MessageIdDef>> defsByLiteral;
    private final Map<String, List<FunctionDef>> functionsByName;
    private final Map<String, List<StructDef>> structsByName;
    private final Map<String, FieldConstDef> fieldConstsByName;
    private final List<FieldConstDef> fieldConsts;
    private final Map<Path, List<RecordAccess>> accessesByFile;
    private final Map<String, List<MethodDecl>> methodsByName;
    private final Map<Path, Dialect> dialects;
    private final List<TypeConstDef> typeConsts;
    private final Map<String, List<TypeConstDef>> typeConstsByKey;
    private final Map<String, List<TypeConstDef>> typeConstsByWire;
    private final Map<Path, List<TypeConstDef>> typeConstsByFile;
    private final List<TypeSite> typeSites;
    private final Map<String, List<TypeSite>> typeSitesByWire;
    private final Map<Path, List<TypeSite>> typeSitesByFile;

    /** The include whose presence makes a file C++23. */
    public static final String CPP23_MARKER = "targetcore/rt.hpp";
    /** The include whose presence makes a file legacy. */
    public static final String LEGACY_MARKER = "P2PeerHub.h";

    /**
     * A C++23 type site with its wire name: a constant's literal, or the literal itself. {@code wire}
     * is null for a DYNAMIC comparison and for a {@code msg::X} with no constant in the index.
     */
    public record TypeSite(TypeUse use, String wire) {
        public boolean unresolved() {
            return wire == null && use.form() == TypeForm.CONSTANT;
        }
    }

    /** Builds an index from per-file scans. {@code extraWarnings} are added to the scans' own. */
    public Index(List<Path> roots, List<FileScan> scans, List<Warning> extraWarnings) {
        this.roots = List.copyOf(roots);
        this.files = List.copyOf(scans);
        List<MapDef> m = new ArrayList<>();
        List<MessageIdDef> d = new ArrayList<>();
        List<MapDecl> dc = new ArrayList<>();
        List<ClassDecl> cl = new ArrayList<>();
        List<Warning> w = new ArrayList<>(extraWarnings);
        for (FileScan f : scans) {
            m.addAll(f.maps());
            d.addAll(f.idDefs());
            dc.addAll(f.decls());
            cl.addAll(f.classes());
            w.addAll(f.warnings());
        }
        this.maps = List.copyOf(m);
        this.entries = maps.stream().flatMap(x -> x.entries().stream()).toList();
        maps.forEach(x -> x.entries().forEach(e -> mapOfEntry.put(e, x)));
        this.idDefs = List.copyOf(d);
        this.decls = List.copyOf(dc);
        this.classes = List.copyOf(cl);

        this.defsByName = idDefs.stream().collect(Collectors.groupingBy(
                MessageIdDef::macroName, TreeMap::new, Collectors.toUnmodifiableList()));
        this.entriesByMessage = entries.stream().filter(e -> e.messageArg() != null).collect(
                Collectors.groupingBy(MapEntry::messageArg, TreeMap::new, Collectors.toUnmodifiableList()));
        Map<MapFamily, Map<String, MapDef>> byClass = new LinkedHashMap<>();
        for (MapDef x : maps) {
            MapDef prev = byClass.computeIfAbsent(x.family(), k -> new LinkedHashMap<>()).putIfAbsent(x.className(), x);
            if (prev != null) {
                w.add(new Warning(x.loc(), x.family().token() + " map for " + x.className()
                        + " is defined twice (first at " + prev.loc() + ")"));
            }
        }
        this.mapsByClass = byClass;
        Map<String, ClassDecl> cls = new LinkedHashMap<>();
        for (ClassDecl c : classes) {
            cls.putIfAbsent(c.name(), c);
        }
        this.classesByName = cls;
        List<Warning> warnings = w;

        List<IdUse> us = new ArrayList<>();
        Map<Path, List<IdUse>> ubf = new LinkedHashMap<>();
        Map<Path, List<MessageIdDef>> dbf = new LinkedHashMap<>();
        Map<String, List<FunctionDef>> fbn = new LinkedHashMap<>();
        Map<String, List<StructDef>> sbn = new LinkedHashMap<>();
        Map<String, FieldConstDef> fc = new LinkedHashMap<>();
        Map<Path, List<RecordAccess>> abf = new LinkedHashMap<>();
        Map<String, List<MethodDecl>> mbn = new LinkedHashMap<>();
        for (FileScan f : scans) {
            us.addAll(f.uses());
            if (!f.uses().isEmpty()) ubf.put(f.file(), f.uses());
            if (!f.idDefs().isEmpty()) dbf.put(f.file(), f.idDefs());
            if (!f.accesses().isEmpty()) abf.put(f.file(), f.accesses());
            for (FunctionDef fd : f.functions()) fbn.computeIfAbsent(fd.qualifiedName(), k -> new ArrayList<>()).add(fd);
            for (StructDef sd : f.structs()) sbn.computeIfAbsent(sd.name(), k -> new ArrayList<>()).add(sd);
            for (FieldConstDef c : f.fieldConsts()) fc.putIfAbsent(c.name(), c);
            for (MethodDecl md : f.methods()) {
                String q = md.className() == null ? md.name() : md.className() + "::" + md.name();
                mbn.computeIfAbsent(q, k -> new ArrayList<>()).add(md);
            }
        }
        this.uses = List.copyOf(us);
        this.usesByName = uses.stream().collect(Collectors.groupingBy(
                IdUse::name, TreeMap::new, Collectors.toUnmodifiableList()));
        this.usesByFile = ubf;
        this.defsByFile = dbf;
        this.defsByLiteral = idDefs.stream().filter(x -> x.wireLiteral() != null).collect(Collectors.groupingBy(
                MessageIdDef::wireLiteral, TreeMap::new, Collectors.toUnmodifiableList()));
        this.functionsByName = fbn;
        this.structsByName = sbn;
        this.fieldConstsByName = fc;
        this.fieldConsts = List.copyOf(fc.values());
        this.accessesByFile = abf;
        this.methodsByName = mbn;

        // ---- C++23 line -------------------------------------------------------------------------
        this.dialects = dialects(this.roots, scans);
        this.typeConsts = scans.stream().flatMap(f -> f.typeConsts().stream()).toList();
        this.typeConstsByKey = typeConsts.stream().collect(Collectors.groupingBy(
                TypeConstDef::key, TreeMap::new, Collectors.toUnmodifiableList()));
        this.typeConstsByWire = typeConsts.stream().collect(Collectors.groupingBy(
                TypeConstDef::wire, TreeMap::new, Collectors.toUnmodifiableList()));
        this.typeConstsByFile = typeConsts.stream().collect(Collectors.groupingBy(
                c -> c.loc().file(), LinkedHashMap::new, Collectors.toUnmodifiableList()));
        List<Warning> tw = new ArrayList<>();
        typeConstsByKey.forEach((key, defs) -> {
            if (defs.stream().map(TypeConstDef::wire).distinct().count() > 1) {
                tw.add(new Warning(defs.get(1).loc(), key + " is defined with different wire names: "
                        + defs.stream().map(x -> "\"" + x.wire() + "\" at " + x.loc()).toList()));
            }
        });
        List<TypeSite> sites = new ArrayList<>();
        for (FileScan f : scans) {
            boolean cpp23 = dialectOf(f.file()).cpp23();
            for (TypeUse u : f.typeUses()) {
                if (u.cpp23Only() && !cpp23) continue;
                String wire = switch (u.form()) {
                    case CONSTANT -> {
                        List<TypeConstDef> c = typeConstsByKey.getOrDefault(u.ref(), List.of());
                        yield c.isEmpty() ? null : c.getFirst().wire();
                    }
                    case LITERAL -> u.ref();
                    case DYNAMIC -> null;
                };
                sites.add(new TypeSite(u, wire));
            }
        }
        // A literal call argument (LITERAL USE) counts only when it spells a known type: a constant's
        // wire name or a literal type that is compared or sent elsewhere.
        Set<String> known = new java.util.HashSet<>(typeConstsByWire.keySet());
        sites.stream().filter(x -> x.wire() != null && !isLiteralArg(x.use())).forEach(x -> known.add(x.wire()));
        sites.removeIf(x -> isLiteralArg(x.use()) && !known.contains(x.wire()));
        this.typeSites = List.copyOf(sites);
        this.typeSitesByWire = typeSites.stream().filter(x -> x.wire() != null).collect(Collectors.groupingBy(
                TypeSite::wire, TreeMap::new, Collectors.toUnmodifiableList()));
        this.typeSitesByFile = typeSites.stream().collect(Collectors.groupingBy(
                x -> x.use().loc().file(), LinkedHashMap::new, Collectors.toUnmodifiableList()));
        if (!tw.isEmpty()) {
            List<Warning> all = new ArrayList<>(warnings);
            all.addAll(tw);
            this.warnings = List.copyOf(all);
        } else {
            this.warnings = List.copyOf(warnings);
        }
    }

    /**
     * Each file's dialect: it includes {@link #CPP23_MARKER} or {@link #LEGACY_MARKER} itself, or
     * through an indexed header. {@code #include "a/b.hpp"} resolves against the including file's
     * folder first ({@code "../hub/hubs.hpp"} included); failing that, to every scanned file in the
     * same root whose path ends in {@code a/b.hpp}, which covers a project include folder
     * ({@code src/}). A header outside the index counts by its include text only.
     */
    private static Map<Path, Dialect> dialects(List<Path> roots, List<FileScan> scans) {
        Map<Path, String> norm = new LinkedHashMap<>();
        Map<String, Path> byNorm = new java.util.HashMap<>();
        Map<Path, Path> rootOf = new java.util.HashMap<>();
        for (FileScan f : scans) {
            String n = normalized(f.file());
            norm.put(f.file(), n);
            byNorm.putIfAbsent(n, f.file());
            Path abs = f.file().toAbsolutePath().normalize();
            roots.stream().map(r -> r.toAbsolutePath().normalize()).filter(abs::startsWith)
                    .max(java.util.Comparator.comparingInt(Path::getNameCount))
                    .ifPresent(r -> rootOf.put(f.file(), r));
        }
        Map<Path, Set<Path>> edges = new LinkedHashMap<>();
        Map<Path, boolean[]> marks = new LinkedHashMap<>(); // [cpp23, legacy]
        for (FileScan f : scans) {
            boolean[] m = new boolean[2];
            Set<Path> to = new java.util.LinkedHashSet<>();
            for (Include inc : f.includes()) {
                String p = inc.path().replace('\\', '/');
                String lower = p.toLowerCase(Locale.ROOT);
                if (lower.equals(CPP23_MARKER) || lower.endsWith("/" + CPP23_MARKER)) m[0] = true;
                String base = lower.substring(lower.lastIndexOf('/') + 1);
                if (base.equals(LEGACY_MARKER.toLowerCase(Locale.ROOT))) m[1] = true;
                Path here = null;
                try {
                    Path dir = f.file().toAbsolutePath().getParent();
                    if (dir != null) here = byNorm.get(normalized(dir.resolve(p).normalize()));
                } catch (java.nio.file.InvalidPathException e) {
                    // not a path on this system: fall back to the suffix
                }
                if (here != null) {
                    if (!here.equals(f.file())) to.add(here);
                    continue;
                }
                // Leading ./ and ../ say nothing about where a project include folder is.
                String suffix = "/" + lower.replaceFirst("^((\\.\\.?)/)+", "");
                Path root = rootOf.get(f.file());
                norm.forEach((file, n) -> {
                    if (!file.equals(f.file()) && n.endsWith(suffix) && java.util.Objects.equals(rootOf.get(file), root)) {
                        to.add(file);
                    }
                });
            }
            marks.put(f.file(), m);
            edges.put(f.file(), to);
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            for (var e : edges.entrySet()) {
                boolean[] m = marks.get(e.getKey());
                for (Path t : e.getValue()) {
                    boolean[] tm = marks.get(t);
                    if (tm[0] && !m[0]) { m[0] = true; changed = true; }
                    if (tm[1] && !m[1]) { m[1] = true; changed = true; }
                }
            }
        }
        Map<Path, Dialect> out = new LinkedHashMap<>();
        marks.forEach((f, m) -> out.put(f, m[0] && m[1] ? Dialect.BOTH : m[0] ? Dialect.CPP23 : m[1] ? Dialect.LEGACY : Dialect.NONE));
        return out;
    }

    /** A string literal passed to a call that is not a recognised send: a possible send or a stored type. */
    public static boolean isLiteralArg(TypeUse u) {
        return u.form() == TypeForm.LITERAL && u.kind() == Model.UseKind.USE;
    }

    /** The file's dialect; NONE for a file that is not in the index. */
    public Dialect dialectOf(Path file) {
        return dialects.getOrDefault(file, Dialect.NONE);
    }

    public Map<Path, Dialect> dialects() { return dialects; }

    /** A path as dialect resolution compares it: absolute, normalized, '/' separators, lower case. */
    private static String normalized(Path p) {
        String s = p.toAbsolutePath().normalize().toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        return s.startsWith("/") ? s : "/" + s;
    }

    /** C++23 message type constants ({@code namespace msg}), in file order. */
    public List<TypeConstDef> typeConstants() { return typeConsts; }

    /** Constants named {@code key} ({@code msg::dispatch}). */
    public List<TypeConstDef> typeConstantsNamed(String key) {
        return typeConstsByKey.getOrDefault(key, List.of());
    }

    public List<TypeConstDef> typeConstantsWithWire(String wire) {
        return typeConstsByWire.getOrDefault(wire, List.of());
    }

    public List<TypeConstDef> typeConstantsIn(Path file) {
        return typeConstsByFile.getOrDefault(file, List.of());
    }

    /** C++23 type sites that count: constants anywhere, the C++23-only patterns in C++23 files. */
    public List<TypeSite> typeSites() { return typeSites; }

    public List<TypeSite> typeSitesWithWire(String wire) {
        return typeSitesByWire.getOrDefault(wire, List.of());
    }

    public List<TypeSite> typeSitesIn(Path file) {
        return typeSitesByFile.getOrDefault(file, List.of());
    }

    /** Comparisons against something that is neither a constant nor a literal. */
    public List<TypeSite> dynamicComparisons() {
        return typeSites.stream().filter(x -> x.use().form() == TypeForm.DYNAMIC).toList();
    }

    /** {@code msg::X} references with no constant in the index. */
    public List<TypeSite> unresolvedTypeRefs() {
        return typeSites.stream().filter(TypeSite::unresolved).toList();
    }

    /**
     * The wire name of a message symbol in any dialect: a legacy ID ({@code P2Pmsg_X}), a C++23
     * constant ({@code msg::x}) or a literal type written with quotes ({@code "key"}). Null when unknown.
     */
    public String wireOf(String symbol) {
        if (symbol.length() >= 2 && symbol.startsWith("\"") && symbol.endsWith("\"")) {
            return symbol.substring(1, symbol.length() - 1);
        }
        if (symbol.startsWith("msg::")) {
            return typeConstantsNamed(symbol).stream().map(TypeConstDef::wire).findFirst().orElse(null);
        }
        return definitionsOf(symbol).stream().map(MessageIdDef::wireLiteral).filter(l -> l != null).findFirst().orElse(null);
    }

    /** Declarations and definitions of {@code Class::name} (or a free function's name). */
    public List<MethodDecl> methodsNamed(String qualifiedName) {
        return methodsByName.getOrDefault(qualifiedName, List.of());
    }

    /** Non-definition occurrences of {@code P2Pmsg_} identifiers, all kinds. */
    public List<IdUse> uses() { return uses; }

    public List<IdUse> usesOf(String name) {
        return usesByName.getOrDefault(name, List.of());
    }

    public List<IdUse> usesIn(Path file) {
        return usesByFile.getOrDefault(file, List.of());
    }

    public List<MessageIdDef> definitionsIn(Path file) {
        return defsByFile.getOrDefault(file, List.of());
    }

    /** Definitions whose wire literal is {@code literal}, possibly under several macro names. */
    public List<MessageIdDef> definitionsWithLiteral(String literal) {
        return defsByLiteral.getOrDefault(literal, List.of());
    }

    /** All message ID names that have a definition, sorted. */
    public Set<String> definedIds() {
        return defsByName.keySet();
    }

    public List<FunctionDef> functionsNamed(String qualifiedName) {
        return functionsByName.getOrDefault(qualifiedName, List.of());
    }

    public List<StructDef> structsNamed(String name) {
        return structsByName.getOrDefault(name, List.of());
    }

    public List<StructDef> structs() {
        return structsByName.values().stream().flatMap(List::stream).toList();
    }

    public Optional<FieldConstDef> fieldConst(String name) {
        return Optional.ofNullable(fieldConstsByName.get(name));
    }

    public List<FieldConstDef> fieldConsts() {
        return fieldConsts;
    }

    public List<RecordAccess> accessesIn(Path file) {
        return accessesByFile.getOrDefault(file, List.of());
    }

    public List<Path> roots() { return roots; }
    public List<FileScan> files() { return files; }
    public List<MapDef> maps() { return maps; }
    public List<MapEntry> entries() { return entries; }
    public List<MessageIdDef> idDefinitions() { return idDefs; }
    public List<MapDecl> declarations() { return decls; }
    public List<ClassDecl> classes() { return classes; }
    public List<Warning> warnings() { return warnings; }

    public List<MessageIdDef> definitionsOf(String macroName) {
        return defsByName.getOrDefault(macroName, List.of());
    }

    /** Entries whose message argument is {@code macroName} (catch entries included). */
    public List<MapEntry> entriesFor(String macroName) {
        return entriesByMessage.getOrDefault(macroName, List.of());
    }

    public Optional<MapDef> mapOf(String className, MapFamily family) {
        return Optional.ofNullable(mapsByClass.getOrDefault(family, Map.of()).get(className));
    }

    public MapDef mapContaining(MapEntry entry) {
        return mapOfEntry.get(entry);
    }

    public Optional<ClassDecl> classNamed(String name) {
        return Optional.ofNullable(classesByName.get(name));
    }

    /** Message IDs named by map entries (entries whose first argument is a message). */
    public Set<String> distinctMessageIdsUsed() {
        return entries.stream().map(MapEntry::messageArg).filter(a -> a != null)
                .collect(Collectors.toCollection(TreeSet::new));
    }

    /** Entries whose message argument is an identifier with no {@code #define} in the index. */
    public List<MapEntry> unresolvedEntries() {
        return entries.stream()
                .filter(e -> e.messageArg() != null && isIdentifier(e.messageArg()))
                .filter(e -> definitionsOf(e.messageArg()).isEmpty())
                .toList();
    }

    /** Wire literals defined by more than one macro name; the wire identity is the literal. */
    public Map<String, List<MessageIdDef>> duplicateWireLiterals() {
        Map<String, List<MessageIdDef>> out = new TreeMap<>();
        idDefs.stream().filter(x -> x.wireLiteral() != null)
                .collect(Collectors.groupingBy(MessageIdDef::wireLiteral))
                .forEach((lit, defs) -> {
                    if (defs.stream().map(MessageIdDef::macroName).distinct().count() > 1) {
                        out.put(lit, defs.stream().sorted(Comparator.comparing(MessageIdDef::loc)).toList());
                    }
                });
        return out;
    }

    /** Macro names defined more than once with different literals. */
    public Map<String, List<MessageIdDef>> conflictingDefinitions() {
        Map<String, List<MessageIdDef>> out = new TreeMap<>();
        defsByName.forEach((name, defs) -> {
            if (defs.stream().map(MessageIdDef::rawValue).distinct().count() > 1) {
                out.put(name, defs);
            }
        });
        return out;
    }

    /** How a base chain ended. */
    public enum ChainEnd { FRAMEWORK_ROOT, UNRESOLVED, CYCLE }

    /**
     * One step of a base chain. {@code map} is the class's own map, or null when the class has no
     * map of this family and the chain continues through its first C++ base class.
     */
    public record ChainStep(String className, MapDef map) {}

    public record BaseChain(List<ChainStep> steps, String lastClass, ChainEnd end) {
        /** The class names after the starting map, e.g. [WebStageHub, P2PeerHub]. */
        public List<String> classNames() {
            List<String> names = new ArrayList<>(steps.stream().map(ChainStep::className).toList());
            if (end != ChainEnd.CYCLE && (names.isEmpty() || !names.getLast().equals(lastClass))) {
                names.add(lastClass);
            }
            return names;
        }
    }

    /**
     * The maps searched after {@code map}: each map's base class, following C++ inheritance
     * through classes without a map of the same family, up to a framework root.
     */
    public BaseChain baseChain(MapDef map) {
        List<ChainStep> steps = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        seen.add(map.className());
        String name = map.baseClassName();
        while (true) {
            if (!seen.add(name)) {
                return new BaseChain(steps, name, ChainEnd.CYCLE);
            }
            Optional<MapDef> next = mapOf(name, map.family());
            if (next.isPresent()) {
                steps.add(new ChainStep(name, next.get()));
                name = next.get().baseClassName();
                continue;
            }
            if (FRAMEWORK_ROOTS.contains(name)) {
                return new BaseChain(steps, name, ChainEnd.FRAMEWORK_ROOT);
            }
            Optional<ClassDecl> cls = classNamed(name);
            if (cls.isPresent() && !cls.get().bases().isEmpty()) {
                steps.add(new ChainStep(name, null));
                name = simpleName(cls.get().bases().getFirst());
                continue;
            }
            return new BaseChain(steps, name, ChainEnd.UNRESOLVED);
        }
    }

    /** Maps whose base chain ends neither at a framework root nor in a map in the index. */
    public List<MapDef> unresolvedBases() {
        return maps.stream().filter(x -> baseChain(x).end() != ChainEnd.FRAMEWORK_ROOT).toList();
    }

    public List<FileScan> filesWithSyntaxErrors() {
        return files.stream().filter(FileScan::hasSyntaxErrors).toList();
    }

    static boolean isIdentifier(String s) {
        return s.matches("[A-Za-z_][A-Za-z_0-9]*");
    }

    private static String simpleName(String type) {
        String s = type;
        int lt = s.indexOf('<');
        if (lt >= 0) s = s.substring(0, lt);
        int colons = s.lastIndexOf("::");
        return colons >= 0 ? s.substring(colons + 2) : s;
    }
}
