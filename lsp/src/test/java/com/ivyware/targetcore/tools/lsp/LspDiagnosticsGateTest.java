package com.ivyware.targetcore.tools.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.ivyware.targetcore.tools.index.Index;
import com.ivyware.targetcore.tools.index.Indexer;
import com.ivyware.targetcore.tools.query.Diagnostics;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.junit.jupiter.api.Test;

/**
 * Phase 4's gate: no false warnings on either library. The real server over JSON-RPC on the
 * three corpus projects, with Targetcore and Msgcore as extra roots; every diagnostic it
 * publishes is listed, and each must be in the reviewed list below.
 */
class LspDiagnosticsGateTest {
    static final Path MSGCORE = Path.of("C:\\_Dev\\_ClaudeCode\\MSCS\\Msgcore");

    /**
     * Reviewed 11 Dec 2026. The debug hub's replies, traffic and stops are sent by the node and
     * handled by the Java adapter, outside the indexed sources: Information, worded as such, and
     * present only while Targetcore has the debug-hub branch checked out.
     */
    static final Set<String> REVIEWED = Set.of(
            "P2PeerDebug.h Information unhandled P2Pmsg_DbgReply",
            "P2PeerDebug.h Information unhandled P2Pmsg_DbgTraffic",
            "P2PeerDebug.h Information unhandled P2Pmsg_DbgStop");

    @Test
    void noFalseWarningsOnTheCorpusTargetcoreAndMsgcore() throws Exception {
        List<Path> folders = LspCorpusGateTest.CORPUS;
        List<Path> extra = List.of(LspCorpusGateTest.TARGETCORE, MSGCORE);
        for (Path p : folders) assumeTrue(Files.isDirectory(p), "corpus folder missing: " + p + " (SKIPPED, not passed)");
        for (Path p : extra) assumeTrue(Files.isDirectory(p), "library folder missing: " + p + " (SKIPPED, not passed)");

        List<String> found = new ArrayList<>();
        try (LspHarness lsp = new LspHarness(folders, extra, null)) {
            lsp.settle();
            for (Map.Entry<String, List<Diagnostic>> e : lsp.client.diagnostics.entrySet()) {
                Path file = Path.of(URI.create(e.getKey()));
                for (Diagnostic d : e.getValue()) {
                    String text = file.getFileName() + " " + d.getSeverity() + " " + d.getCode().getLeft() + " "
                            + d.getMessage().getLeft().split(" ", 2)[0];
                    found.add(text);
                    System.out.println("gate: " + file + ":" + (d.getRange().getStart().getLine() + 1) + ": "
                            + d.getSeverity() + " [" + d.getCode().getLeft() + "] " + d.getMessage().getLeft());
                }
            }
        }
        List<String> unexpected = found.stream().filter(f -> !REVIEWED.contains(f)).toList();
        assertEquals(List.of(), unexpected, "diagnostics not in the reviewed list");
        assertTrue(found.stream().noneMatch(f -> f.contains(" Warning ") || f.contains(" Error ")), found.toString());

        // The rules did run: the signature rule found and checked the handlers.
        List<Path> all = new ArrayList<>(folders);
        all.addAll(extra);
        Index index = new Indexer().index(all);
        var cov = Diagnostics.signatureCoverage(index);
        System.out.println("gate: " + index.files().size() + " files; " + cov.entries() + " map entries with a handler, "
                + cov.found() + " handlers found, " + cov.matched() + " match their macro's cast; "
                + found.size() + " diagnostics published");
        assertTrue(cov.found() >= 180, "the signature rule found too few handlers: " + cov);
        assertEquals(cov.found(), cov.matched());
    }
}
