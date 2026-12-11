package com.ivyware.targetcore.tools.index;

import com.ivyware.targetcore.tools.index.Index.BaseChain;
import com.ivyware.targetcore.tools.index.Index.ChainEnd;
import com.ivyware.targetcore.tools.index.MapMacros.EntryKind;
import com.ivyware.targetcore.tools.index.Model.MapDef;
import com.ivyware.targetcore.tools.index.Model.MapEntry;
import com.ivyware.targetcore.tools.index.Model.MessageIdDef;
import com.ivyware.targetcore.tools.index.Model.Warning;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** {@code index <folder>... [--all]}: prints a summary of the index for a hand check. */
public final class IndexCommand {
    private IndexCommand() {}

    public static int run(List<String> args, PrintStream out, PrintStream err) {
        boolean all = false;
        List<Path> roots = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (a.equals("--all")) {
                all = true;
            } else if (a.equals("--extra") && i + 1 < args.size()) {
                roots.add(Path.of(args.get(++i)));
            } else if (a.startsWith("-")) {
                err.println("index: unknown option " + a);
                return usage(err);
            } else {
                roots.add(Path.of(a));
            }
        }
        if (roots.isEmpty()) {
            return usage(err);
        }
        for (Path r : roots) {
            if (!Files.isDirectory(r)) {
                err.println("index: not a folder: " + r);
                return 2;
            }
        }
        long t0 = System.nanoTime();
        Index index = new Indexer(all).index(roots);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        print(index, all, ms, out);
        return 0;
    }

    private static int usage(PrintStream err) {
        err.println("usage: index <folder>... [--extra <folder>]... [--all]   (--all also scans "
                + String.join(", ", new java.util.TreeSet<>(Indexer.DEFAULT_EXCLUDES)) + ")");
        return 2;
    }

    static void print(Index index, boolean all, long ms, PrintStream out) {
        out.println("Index of " + index.roots() + (all ? " (all folders)" : " (test/examples/build folders skipped)"));
        out.printf("  files scanned: %d in %d ms; with tree-sitter syntax errors: %d (expected: map macros parse as ERROR)%n",
                index.files().size(), ms, index.filesWithSyntaxErrors().size());

        out.println();
        out.println("Maps:");
        for (MapFamily fam : MapFamily.values()) {
            List<MapDef> maps = index.maps().stream().filter(m -> m.family() == fam).toList();
            if (maps.isEmpty()) continue;
            out.printf("  %s (%d)%n", fam.token(), maps.size());
            for (MapDef m : maps) {
                BaseChain chain = index.baseChain(m);
                String tail = switch (chain.end()) {
                    case FRAMEWORK_ROOT -> "";
                    case UNRESOLVED -> "  [base unresolved]";
                    case CYCLE -> "  [base cycle]";
                };
                out.printf("    %-22s -> %-50s %3d entries  %s%s%n", m.className(),
                        String.join(" -> ", chain.classNames()), m.entries().size(), rel(index, m.loc().file()) + ":" + m.loc().line(), tail);
            }
        }

        out.println();
        Map<EntryKind, Integer> byKind = new EnumMap<>(EntryKind.class);
        for (MapEntry e : index.entries()) byKind.merge(e.kind(), 1, Integer::sum);
        out.printf("Totals: %d maps, %d entries %s%n", index.maps().size(), index.entries().size(), byKind);
        out.printf("        %d DECLARE sites, %d P2Pmsg_ definitions, %d distinct IDs used in maps%n",
                index.declarations().size(), index.idDefinitions().size(), index.distinctMessageIdsUsed().size());
        Map<String, Integer> defsPerFile = new TreeMap<>();
        for (MessageIdDef d : index.idDefinitions()) defsPerFile.merge(rel(index, d.loc().file()), 1, Integer::sum);
        defsPerFile.forEach((f, n) -> out.printf("        %4d  %s%n", n, f));

        List<String> definedNotUsed = index.idDefinitions().stream().map(MessageIdDef::macroName).distinct()
                .filter(n -> index.entriesFor(n).isEmpty()).sorted().toList();
        out.printf("        defined but never handled in a map: %d %s%n", definedNotUsed.size(), definedNotUsed);

        out.println();
        List<MapEntry> unresolved = index.unresolvedEntries();
        out.println("Unresolved IDs: " + unresolved.size());
        for (MapEntry e : unresolved) {
            out.printf("  %s in %s at %s:%d%n", e.messageArg(), index.mapContaining(e).className(),
                    rel(index, e.loc().file()), e.loc().line());
        }
        var dups = index.duplicateWireLiterals();
        out.println("Duplicate wire literals: " + dups.size());
        dups.forEach((lit, defs) -> {
            out.printf("  \"%s\":%n", lit);
            defs.forEach(d -> out.printf("    %s at %s:%d%n", d.macroName(), rel(index, d.loc().file()), d.loc().line()));
        });
        var conflicts = index.conflictingDefinitions();
        out.println("Conflicting definitions: " + conflicts.size());
        conflicts.forEach((name, defs) -> defs.forEach(d ->
                out.printf("  %s = %s at %s:%d%n", name, d.rawValue(), rel(index, d.loc().file()), d.loc().line())));
        List<MapDef> badBases = index.unresolvedBases();
        out.println("Unresolved base chains: " + badBases.size());
        for (MapDef m : badBases) {
            BaseChain c = index.baseChain(m);
            out.printf("  %s: chain %s ends at %s (%s)%n", m.className(), c.classNames(), c.lastClass(),
                    c.end() == ChainEnd.CYCLE ? "cycle" : "no map or class found");
        }
        printCpp23(index, out);
        List<Warning> warnings = index.warnings();
        out.println("Warnings: " + warnings.size());
        for (Warning w : warnings) {
            out.printf("  %s:%d: %s%n", rel(index, w.loc().file()), w.loc().line(), w.message());
        }
    }

    /** The C++23 dialect: file dialects, msg:: constants, comparisons, sends and dynamic tests. */
    static void printCpp23(Index index, PrintStream out) {
        Map<Model.Dialect, Integer> byDialect = new EnumMap<>(Model.Dialect.class);
        index.dialects().values().forEach(d -> byDialect.merge(d, 1, Integer::sum));
        out.println("C++23 dialect:");
        out.println("  files by dialect: " + byDialect);
        if (index.typeConstants().isEmpty() && index.typeSites().isEmpty()) {
            out.println("  no msg:: constants or type sites");
            return;
        }
        Map<String, Integer> constsPerFile = new TreeMap<>();
        index.typeConstants().forEach(c -> constsPerFile.merge(rel(index, c.loc().file()), 1, Integer::sum));
        out.printf("  msg:: constants: %d %s%n", index.typeConstants().size(), constsPerFile);
        List<Index.TypeSite> compares = index.typeSites().stream()
                .filter(x -> x.use().kind() == Model.UseKind.COMPARE && x.use().form() != Model.TypeForm.DYNAMIC).toList();
        for (Model.TypeForm form : List.of(Model.TypeForm.CONSTANT, Model.TypeForm.LITERAL)) {
            List<Index.TypeSite> c = compares.stream().filter(x -> x.use().form() == form).toList();
            if (c.isEmpty()) continue;
            long eq = c.stream().filter(x -> x.use().op().equals("==")).count();
            Map<String, Integer> perFile = new TreeMap<>();
            c.forEach(x -> perFile.merge(rel(index, x.use().loc().file()), 1, Integer::sum));
            java.util.Set<String> types = new java.util.TreeSet<>();
            c.forEach(x -> types.add(form == Model.TypeForm.CONSTANT ? x.use().ref() : x.wire()));
            out.printf("  comparisons against %s: %d (%d ==, %d !=) in %d files %s%n",
                    form == Model.TypeForm.CONSTANT ? "msg:: constants" : "literals", c.size(), eq, c.size() - eq,
                    perFile.size(), perFile);
            out.printf("    distinct types: %d %s%n", types.size(), types);
        }
        List<String> neverCompared = index.typeConstants().stream().map(Model.TypeConstDef::key)
                .filter(k -> compares.stream().noneMatch(x -> x.use().ref().equals(k))).distinct().sorted().toList();
        out.printf("  constants never compared: %d %s%n", neverCompared.size(), neverCompared);
        Map<String, Integer> sends = new TreeMap<>();
        index.typeSites().stream().filter(x -> x.use().kind() == Model.UseKind.SEND)
                .forEach(x -> sends.merge(x.use().form().name().toLowerCase(java.util.Locale.ROOT), 1, Integer::sum));
        out.println("  send sites: " + sends);
        List<Index.TypeSite> dyn = index.dynamicComparisons();
        out.println("  dynamic comparisons: " + dyn.size());
        dyn.forEach(x -> out.printf("    %s %s %s in %s at %s:%d%n", x.use().subject(), x.use().op(), x.use().text(),
                x.use().function(), rel(index, x.use().loc().file()), x.use().loc().line()));
        List<Index.TypeSite> unresolved = index.unresolvedTypeRefs();
        out.println("  unresolved msg:: references: " + unresolved.size());
        unresolved.forEach(x -> out.printf("    %s at %s:%d%n", x.use().text(), rel(index, x.use().loc().file()), x.use().loc().line()));
        long shared = index.typeConstants().stream().filter(c -> !index.definitionsWithLiteral(c.wire()).isEmpty()).count();
        out.printf("  constants with a legacy counterpart in this index: %d%n", shared);
    }

    private static String rel(Index index, Path file) {
        for (Path r : index.roots()) {
            Path abs = r.toAbsolutePath().normalize();
            if (file.startsWith(abs)) return abs.relativize(file).toString();
        }
        return file.toString();
    }
}
