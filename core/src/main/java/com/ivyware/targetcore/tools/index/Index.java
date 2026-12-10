package com.ivyware.targetcore.tools.index;

import com.ivyware.targetcore.tools.index.Model.ClassDecl;
import com.ivyware.targetcore.tools.index.Model.FileScan;
import com.ivyware.targetcore.tools.index.Model.MapDecl;
import com.ivyware.targetcore.tools.index.Model.MapDef;
import com.ivyware.targetcore.tools.index.Model.MapEntry;
import com.ivyware.targetcore.tools.index.Model.MessageIdDef;
import com.ivyware.targetcore.tools.index.Model.Warning;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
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

    Index(List<Path> roots, List<FileScan> scans, List<Warning> extraWarnings) {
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
        this.warnings = List.copyOf(w);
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
