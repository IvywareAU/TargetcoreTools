package com.ivyware.targetcore.tools.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.ivyware.targetcore.tools.index.Index;
import com.ivyware.targetcore.tools.index.Indexer;
import com.ivyware.targetcore.tools.index.Model.UseKind;
import com.ivyware.targetcore.tools.query.ContainerCheck;
import com.ivyware.targetcore.tools.query.Diagnostics;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.junit.jupiter.api.Test;

/**
 * PLAN-CPP23.md N2's gate: "No false warnings on tools/web or Calculator; container errors match
 * {@code container::validate()}". The real server over JSON-RPC on both C++23 corpora, legacy
 * P2PeerWeb as an extra root (19 wire names are shared, so each line counts as the other's sender
 * and receiver), and a folder of container vectors.
 *
 * <p>The vectors and the helper come from _NextStep's {@code tools.container_check} ctest
 * (branch container-check): each refused vector was built in code and refused by
 * {@code validate()} there, and expected.txt records validate()'s code and detail. They are copied
 * to build/n2-container-check (see PLAN-CPP23_progress.md); the corpus is never written.
 */
class LspCpp23DiagnosticsGateTest {
    static final Path WEB = Path.of("C:\\_Dev\\_ClaudeCode\\MSCS\\_NextStep\\C++23\\tools\\web");
    static final Path CALC = Path.of("C:\\_Dev\\_ClaudeCode\\_MSCS_UseCases\\Calculator");
    static final Path P2PEERWEB = Path.of("C:\\_Dev\\_ClaudeCode\\MSCS\\P2PeerWeb");
    static final Path STAGE = Path.of("build", "n2-container-check").toAbsolutePath();
    static final Path HELPER_DIR = locate(STAGE);
    static final Path HELPER = HELPER_DIR.resolve("container_check.exe");
    static final Path VECTORS = HELPER_DIR.resolve("vectors");

    /** Gradle runs tests from the module folder; the staged files are in the repo's build/. */
    static Path locate(Path stage) {
        Path p = stage;
        if (!Files.isDirectory(p)) p = Path.of("..", "build", "n2-container-check").toAbsolutePath().normalize();
        return p;
    }

    @Test
    void noFalseWarningsOnTheCpp23CorpusAndContainerErrorsMatchValidate() throws Exception {
        for (Path p : List.of(WEB, CALC, P2PEERWEB)) assumeTrue(Files.isDirectory(p), "corpus folder missing: " + p + " (SKIPPED, not passed)");
        assumeTrue(Files.isRegularFile(HELPER), "container_check not staged at " + HELPER + " (SKIPPED, not passed)");

        // expected.txt: <file> <code|ok|notcontainer|unreadable> <detail>, validate()'s answer.
        Map<String, String[]> expected = new LinkedHashMap<>();
        for (String line : Files.readAllLines(VECTORS.resolve("expected.txt"))) {
            if (line.isBlank()) continue;
            String[] c = line.split("\t");
            expected.put(c[0], c);
        }
        long refused = expected.values().stream().filter(c -> !List.of("ok", "notcontainer", "unreadable").contains(c[1])).count();
        assertEquals(12, expected.size(), "vectors");
        assertEquals(9, refused, "refused vectors");

        // The committed Calculator container passes, by the helper itself.
        Path calcContainer = CALC.resolve("design").resolve("calculator.container.mki");
        var verdict = new ContainerCheck(HELPER).check(List.of(calcContainer)).get(calcContainer);
        System.out.println("gate: " + calcContainer + ": " + verdict.line());
        assertEquals("ok\t145\t288\ttree", verdict.line());

        Map<Path, List<Diagnostic>> got = new LinkedHashMap<>();
        System.setProperty(ContainerCheck.PROPERTY, HELPER.toString());
        try (LspHarness lsp = new LspHarness(List.of(WEB, CALC), List.of(P2PEERWEB, VECTORS), null)) {
            lsp.settle();
            // Container checks run after `initialized`, one helper run for every .mki found.
            long deadline = System.nanoTime() + 60_000_000_000L;
            while (countIn(lsp, VECTORS) < refused && System.nanoTime() < deadline) Thread.sleep(50);
            lsp.client.diagnostics.forEach((uri, d) -> got.put(Path.of(URI.create(uri)).toAbsolutePath().normalize(), d));
        } finally {
            System.clearProperty(ContainerCheck.PROPERTY);
        }

        // Outside the vectors folder: no warning or error on tools/web, Calculator (its sources and
        // its container) or P2PeerWeb. .Status answers programs outside tools/web, so its query has
        // no sender there and its page no reader: one Information each, and nothing else.
        List<String> outside = new ArrayList<>();
        got.forEach((f, ds) -> {
            for (Diagnostic d : ds) {
                String text = f + ":" + (d.getRange().getStart().getLine() + 1) + ": " + d.getSeverity() + " ["
                        + d.getCode().getLeft() + "] " + d.getMessage().getLeft();
                System.out.println("gate: " + text);
                if (!f.startsWith(VECTORS)) outside.add(text);
            }
        });
        Path webHpp = WEB.resolve("web.hpp");
        assertEquals(List.of(
                webHpp + ":130: Information [unsent] msg::status_query is compared against (1 site) but nothing in the"
                        + " indexed sources sends it; a peer outside them may",
                webHpp + ":131: Information [uncompared] msg::status_page is sent (1 site) but no hub in the indexed"
                        + " sources compares against it; a peer outside them may"),
                outside.stream().sorted().toList(), "diagnostics on the corpus");

        // Each vector: validate()'s code and detail, or nothing.
        for (String[] e : expected.values()) {
            Path f = VECTORS.resolve(e[0]).toAbsolutePath().normalize();
            List<Diagnostic> ds = got.getOrDefault(f, List.of());
            boolean refusedOne = !List.of("ok", "notcontainer", "unreadable").contains(e[1]);
            if (!refusedOne) {
                assertEquals(List.of(), ds, e[0]);
                continue;
            }
            assertEquals(1, ds.size(), e[0] + ": " + ds);
            Diagnostic d = ds.getFirst();
            assertEquals(Diagnostics.CONTAINER, d.getCode().getLeft(), e[0]);
            assertEquals(DiagnosticSeverity.Error, d.getSeverity(), e[0]);
            assertEquals(0, d.getRange().getStart().getLine(), e[0]);
            String msg = d.getMessage().getLeft();
            assertTrue(msg.startsWith("container::validate() refuses this container: " + e[1] + " (detail " + e[2] + ")"),
                    e[0] + ": " + msg);
        }

        // The message rules did run on the corpus: they had sends and comparisons to weigh.
        Index index = new Indexer().index(List.of(WEB, CALC, P2PEERWEB));
        long sends = index.typeSites().stream().filter(s -> s.use().kind() == UseKind.SEND).count();
        long compares = index.typeSites().stream().filter(s -> s.use().kind() == UseKind.COMPARE).count();
        long literalArgs = index.typeSites().stream().filter(s -> Index.isLiteralArg(s.use())).count();
        System.out.println("gate: C++23 type sites: " + sends + " sends, " + compares + " comparisons, "
                + literalArgs + " literal call arguments spelling a known type; "
                + Diagnostics.compute(index).size() + " diagnostics over " + index.files().size() + " files");
        assertEquals(53, sends);       // 37 constant + 14 literal send() + 2 make_frame() in calc_tree.cpp
        assertEquals(41, compares);    // 30 against msg:: constants + 10 literal + 1 dynamic
        assertTrue(literalArgs > 0, "no literal call arguments kept: make_frame(\"press\") should be one");
    }

    private static long countIn(LspHarness lsp, Path dir) {
        return lsp.client.diagnostics.keySet().stream()
                .filter(u -> Path.of(URI.create(u)).toAbsolutePath().normalize().startsWith(dir)).count();
    }
}
