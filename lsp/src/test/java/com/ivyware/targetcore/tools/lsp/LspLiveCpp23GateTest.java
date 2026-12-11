package com.ivyware.targetcore.tools.lsp;

import static com.ivyware.targetcore.tools.debug.AlexTestNode.waitFor;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.google.gson.JsonObject;
import com.ivyware.targetcore.tools.debug.CalcShell;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.eclipse.lsp4j.CodeLens;
import org.eclipse.lsp4j.CodeLensParams;
import org.eclipse.lsp4j.ExecuteCommandParams;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.InlayHintParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.junit.jupiter.api.Test;

/**
 * PLAN-CPP23.md N3 gate on a running C++23 program: the language server live-attaches to the A3
 * gate calculator by pid (its {@code \\.\pipe\kgn-attach-<pid>}), keys are pressed, and the hover
 * on Calculator's {@code "key"} topic shows them counted at calc.alu; the send of {@code "key"}
 * gets an inlay hint; the hub-class lenses add up to the 145 hubs {@code tree} lists. Then it
 * detaches and the calculator keeps running.
 *
 * <p>The calculator is the one {@code DapHoldGateTest} uses (Calculator's committed source,
 * exported to {@code build/a3-calculator/src} and built there); the index is that same source.
 */
class LspLiveCpp23GateTest {
    static final Path SRC = Path.of("C:\\_Dev\\_ClaudeCode\\MSCS\\TargetcoreTools\\build\\a3-calculator\\src");
    static final Path CALC_EXE = SRC.resolve("build\\windows-msvc-debug\\calculator.exe");
    static final int HUBS = 145;
    static final String KEYS = "12+3=";

    @Test
    void hoverHintsAndHubLensesShowTheRunningCalculator() throws Throwable {
        assumeTrue(System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows"), "Windows only (SKIPPED)");
        assumeTrue(Files.isRegularFile(CALC_EXE), "gate calculator not built: " + CALC_EXE + " (SKIPPED, not passed)");

        Path hubsCpp = SRC.resolve("src\\hub\\hubs.cpp").toAbsolutePath().normalize();
        Path hubsHpp = SRC.resolve("src\\hub\\hubs.hpp").toAbsolutePath().normalize();
        Path calcHubHpp = SRC.resolve("src\\hub\\calc_hub.hpp").toAbsolutePath().normalize();
        List<String> cpp = Files.readAllLines(hubsCpp);
        int compareLine = indexOf(cpp, "if (m.topic == \"key\") {");
        int sendLine = indexOf(cpp, "send(alu_, \"key\", symbol_)");
        TextDocumentIdentifier doc = new TextDocumentIdentifier(hubsCpp.toUri().toString());
        Position onKey = new Position(compareLine, cpp.get(compareLine).indexOf("\"key\"") + 2);

        ProcessBuilder pb = new ProcessBuilder(CALC_EXE.toString()).directory(CALC_EXE.getParent().toFile());
        pb.environment().put("KGN_ATTACH", "1");
        Process calc = pb.start();
        try (LspHarness lsp = new LspHarness(List.of(SRC), List.of(), null)) {
            long hwnd = CalcShell.waitForWindow(calc.pid(), 15);
            lsp.settle();
            assertFalse(hover(lsp, doc, onKey).contains("**Live**"), "not attached yet");
            assertTrue(lenses(lsp, hubsHpp).stream().noneMatch(t -> t.contains("live hub")), "no hub lens before attaching");

            JsonObject args = new JsonObject();
            args.addProperty("pid", calc.pid());
            Object attached = lsp.proxy.getWorkspaceService().executeCommand(
                    new ExecuteCommandParams("targetcore.live.attach", List.of(args))).get(60, TimeUnit.SECONDS);
            System.out.println("N3 gate: " + attached);
            assertTrue(String.valueOf(attached).startsWith("live: attached to calculator.exe, pid " + calc.pid()), String.valueOf(attached));

            for (char c : KEYS.toCharArray()) {
                CalcShell.postChar(hwnd, c);
                Thread.sleep(150);
            }
            // Calculator routes a key key_x -> calc.keyboard -> calc -> calc.alu. Each router's
            // handle() runs too, but a handle whose hub is not the destination is a pass-through
            // (DebugModel.Traffic.isPassThrough): one delivery per key, at calc.alu.
            // One hub, so the hover's line carries no per-hub count (Editing shows it for several).
            Pattern atAlu = Pattern.compile("(?s).*Seen " + KEYS.length() + ",.*- dispatched at `calc\\.alu`(, queue depth \\d+)?\n.*");
            waitFor(() -> atAlu.matcher(hover(lsp, doc, onKey)).matches(), 15,
                    "the hover to count " + KEYS.length() + " keys at calc.alu");
            String hover = hover(lsp, doc, onKey);
            System.out.println("N3 gate: hover on \"key\", live section:\n" + hover.substring(hover.indexOf("**Live**")));
            assertTrue(hover.contains("Seen " + KEYS.length() + ","), "one delivery per key: " + hover);
            assertTrue(!hover.contains("dispatched at `calc.keyboard`") && !hover.contains("dispatched at `calc`,"),
                    "routers are not deliveries: " + hover);

            List<String> hints = lsp.proxy.getTextDocumentService().inlayHint(new InlayHintParams(doc,
                    new Range(new Position(0, 0), new Position(cpp.size(), 0)))).get(30, TimeUnit.SECONDS).stream()
                    .map(h -> (h.getPosition().getLine() + 1) + ": " + h.getLabel().getLeft()).toList();
            System.out.println("N3 gate: inlay hints in hubs.cpp " + hints);
            assertTrue(hints.stream().anyMatch(h -> h.startsWith((sendLine + 1) + ": → ") && h.contains("calc.alu")), hints.toString());

            waitFor(() -> lenses(lsp, hubsHpp).stream().anyMatch(t -> t.contains("live hub")), 15, "hub lenses after the first tree");
            List<String> all = new ArrayList<>(lenses(lsp, calcHubHpp));
            all.addAll(lenses(lsp, hubsHpp));
            all.removeIf(t -> !t.contains("live hub"));
            System.out.println("N3 gate: hub class lenses " + all);
            int sum = 0;
            Pattern p = Pattern.compile("^(\\d+) live hubs? of (\\d+) in the tree$");
            for (String t : all) {
                Matcher m = p.matcher(t);
                assertTrue(m.matches(), t);
                assertEquals(HUBS, Integer.parseInt(m.group(2)), t);
                sum += Integer.parseInt(m.group(1));
            }
            assertEquals(HUBS, sum, "every live hub is an instance of a hub class in the index: " + all);

            Object detached = lsp.proxy.getWorkspaceService().executeCommand(
                    new ExecuteCommandParams("targetcore.live.detach", List.of())).get(30, TimeUnit.SECONDS);
            System.out.println("N3 gate: " + detached);
            assertFalse(hover(lsp, doc, onKey).contains("**Live**"));
            CalcShell.postChar(hwnd, 'C');
            Thread.sleep(500);
            assertTrue(calc.isAlive(), "calculator.exe exited after the detach");
        } finally {
            CalcShell.close(calc);
        }
    }

    private static int indexOf(List<String> lines, String text) {
        for (int i = 0; i < lines.size(); i++) if (lines.get(i).contains(text)) return i;
        throw new AssertionError("no line with " + text);
    }

    private static String hover(LspHarness lsp, TextDocumentIdentifier doc, Position p) throws Exception {
        var h = lsp.proxy.getTextDocumentService().hover(new HoverParams(doc, p)).get(30, TimeUnit.SECONDS);
        return h == null ? "" : h.getContents().getRight().getValue();
    }

    private static List<String> lenses(LspHarness lsp, Path file) throws Exception {
        List<? extends CodeLens> l = lsp.proxy.getTextDocumentService().codeLens(
                new CodeLensParams(new TextDocumentIdentifier(file.toUri().toString()))).get(30, TimeUnit.SECONDS);
        return l.stream().map(c -> c.getCommand().getTitle()).toList();
    }
}
