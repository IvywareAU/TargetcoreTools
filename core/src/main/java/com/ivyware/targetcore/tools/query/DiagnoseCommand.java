package com.ivyware.targetcore.tools.query;

import com.ivyware.targetcore.tools.index.Index;
import com.ivyware.targetcore.tools.index.Indexer;
import com.ivyware.targetcore.tools.query.Diagnostics.Diagnostic;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** {@code diagnose <folder>...}: prints the LSP's L2 warnings for a hand check. */
public final class DiagnoseCommand {
    private DiagnoseCommand() {}

    public static int run(List<String> args, PrintStream out, PrintStream err) {
        List<Path> roots = new ArrayList<>();
        for (String a : args) {
            if (a.startsWith("-")) {
                err.println("diagnose: unknown option " + a);
                return 2;
            }
            Path p = Path.of(a);
            if (!Files.isDirectory(p)) {
                err.println("diagnose: not a folder: " + p);
                return 2;
            }
            roots.add(p);
        }
        if (roots.isEmpty()) {
            err.println("usage: diagnose <folder>...");
            return 2;
        }
        Index index = new Indexer(false).index(roots);
        List<Diagnostic> all = Diagnostics.compute(index);
        Map<String, Integer> byCode = new TreeMap<>();
        for (Diagnostic d : all) {
            byCode.merge(d.code(), 1, Integer::sum);
            out.println(d.loc().file() + ":" + d.loc().line() + ":" + d.loc().column() + ": "
                    + d.severity().name().toLowerCase(java.util.Locale.ROOT) + " [" + d.code() + "] " + d.message());
        }
        var cov = Diagnostics.signatureCoverage(index);
        out.println("handler signatures: " + cov.entries() + " entries with a handler, " + cov.found()
                + " handlers found in the index, " + cov.matched() + " match their macro's cast");
        out.println(all.size() + " diagnostics in " + index.files().size() + " files " + byCode);
        return 0;
    }
}
