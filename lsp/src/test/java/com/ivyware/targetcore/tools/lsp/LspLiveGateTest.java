package com.ivyware.targetcore.tools.lsp;

import static com.ivyware.targetcore.tools.debug.AlexTestNode.DEBUG_PORT;
import static com.ivyware.targetcore.tools.debug.AlexTestNode.FLAGGED;
import static com.ivyware.targetcore.tools.debug.AlexTestNode.NODE_DEBUG_ADDRESS;
import static com.ivyware.targetcore.tools.debug.AlexTestNode.NODE_PORT;
import static com.ivyware.targetcore.tools.debug.AlexTestNode.UNFLAGGED;
import static com.ivyware.targetcore.tools.debug.AlexTestNode.listening;
import static com.ivyware.targetcore.tools.debug.AlexTestNode.waitFor;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.google.gson.JsonObject;
import com.ivyware.targetcore.tools.debug.AlexTestNode;
import com.ivyware.targetcore.tools.debug.TargetcoreDebugLink;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.eclipse.lsp4j.ExecuteCommandParams;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.InlayHintParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * L3 on a running node: the language server attaches to AlexTest (Targetcore built with
 * P2P_DEBUG_HUB), messages are sent, and the hover and inlay hints on AlexTest.cpp's send of
 * P2Pmsg_BCast show them; then it detaches and the node keeps working.
 */
class LspLiveGateTest {
    static final Path ALEX_SRC = Path.of("C:\\_Dev\\_ClaudeCode\\MSCS\\_Targetcore_UseExamples\\DirectExamples\\AlexTest");
    static final int SENT = 5;

    @TempDir Path tmp;

    @Test
    void hoverAndHintsShowLiveTrafficThenDetach() throws Exception {
        assumeTrue(Files.isRegularFile(AlexTestNode.ALEX.resolve("AlexTest.exe")), "no AlexTest.exe (SKIPPED, not passed)");
        assumeTrue(Files.isRegularFile(FLAGGED.resolve("Targetcore.dll")), "no flagged Targetcore.dll (SKIPPED, not passed)");
        assumeTrue(Files.isRegularFile(ALEX_SRC.resolve("AlexTest.cpp")), "no AlexTest.cpp (SKIPPED, not passed)");
        if (listening(NODE_PORT) || listening(DEBUG_PORT)) {
            fail("port " + NODE_PORT + " or " + DEBUG_PORT + " is already in use: stop the other AlexTest or node first");
        }
        Path source = ALEX_SRC.resolve("AlexTest.cpp").toAbsolutePath().normalize();
        int sendLine = lineOf(source, "            P2Pmsg_BCast,"); // the client's PostP2PeerMsg payload ID
        TextDocumentIdentifier doc = new TextDocumentIdentifier(source.toUri().toString());
        Position onId = new Position(sendLine - 1, 14);

        Path stateDir = tmp.resolve("adapter");
        Path sec = tmp.resolve("sec");
        Files.createDirectories(sec);
        TargetcoreDebugLink.initNative(UNFLAGGED);
        Files.writeString(sec.resolve("allow.txt"), TargetcoreDebugLink.identity(stateDir).allowLine() + "\n");

        try (AlexTestNode node = AlexTestNode.start(tmp.resolve("node"), FLAGGED, sec);
             LspHarness lsp = new LspHarness(List.of(ALEX_SRC), List.of(LspCorpusGateTest.TARGETCORE), null)) {
            Path nodePub = sec.resolve("debug.key.pub");
            waitFor(() -> Files.isRegularFile(nodePub) && listening(DEBUG_PORT), 15, "the node's debug hub; stderr:\n" + node.stderr());
            lsp.settle();
            assertFalse(hover(lsp, doc, onId).contains("**Live**"), "not attached yet");

            JsonObject args = new JsonObject();
            args.addProperty("port", DEBUG_PORT);
            args.addProperty("address", NODE_DEBUG_ADDRESS);
            args.addProperty("nodePublicKey", nodePub.toString());
            args.addProperty("targetcoreDllDir", UNFLAGGED.toString());
            args.addProperty("stateDir", stateDir.toString());
            Object attached = lsp.proxy.getWorkspaceService().executeCommand(
                    new ExecuteCommandParams("targetcore.live.attach", List.of(args))).get(60, TimeUnit.SECONDS);
            System.out.println("gate: " + attached);
            assertTrue(String.valueOf(attached).startsWith("live: attached to AlexTest.exe"), String.valueOf(attached));
            assertTrue(hover(lsp, doc, onId).contains("Not seen since attaching."));

            for (int i = 1; i <= SENT; i++) {
                String text = "live-" + i;
                assertEquals(0, AlexTestNode.send(text), "AlexTest send " + text);
                waitFor(() -> node.received(text), 10, "the node to handle " + text);
            }
            waitFor(() -> hover(lsp, doc, onId).contains("Seen " + SENT + ","), 15, "the hover to count " + SENT + " messages");
            String hover = hover(lsp, doc, onId);
            System.out.println("gate: hover live section:\n" + hover.substring(hover.indexOf("**Live**")));
            assertTrue(hover.contains("- dispatched at `AlexTest.Server`"), hover);
            assertTrue(hover.matches("(?s).*dispatched at `AlexTest.Server`, queue depth \\d+.*"), "queue depth from DbgPumps: " + hover);

            List<String> hints = lsp.proxy.getTextDocumentService().inlayHint(new InlayHintParams(doc,
                    new Range(new Position(0, 0), new Position(400, 0)))).get(30, TimeUnit.SECONDS).stream()
                    .map(h -> (h.getPosition().getLine() + 1) + ": " + h.getLabel().getLeft()).toList();
            System.out.println("gate: inlay hints " + hints);
            assertTrue(hints.contains(sendLine + ": → AlexTest.Server"), hints.toString());

            Object detached = lsp.proxy.getWorkspaceService().executeCommand(
                    new ExecuteCommandParams("targetcore.live.detach", List.of())).get(30, TimeUnit.SECONDS);
            assertEquals("detached from AlexTest.exe, pid " + pidOf(String.valueOf(attached)), detached);
            assertFalse(hover(lsp, doc, onId).contains("**Live**"));

            // The node keeps working with nobody attached.
            assertEquals(0, AlexTestNode.send("live-after"));
            waitFor(() -> node.received("live-after"), 10, "the node to handle live-after");
            assertEquals(SENT + 1, node.receivedCount());
            assertTrue(node.alive());
            assertEquals(0, node.stop(), "node exit code");
        }
    }

    private static String hover(LspHarness lsp, TextDocumentIdentifier doc, Position p) throws Exception {
        var h = lsp.proxy.getTextDocumentService().hover(new HoverParams(doc, p)).get(30, TimeUnit.SECONDS);
        return h == null ? "" : h.getContents().getRight().getValue();
    }

    private static int lineOf(Path file, String text) throws Exception {
        List<String> lines = Files.readAllLines(file, java.nio.charset.StandardCharsets.UTF_8);
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).equals(text)) return i + 1;
        }
        throw new AssertionError("no line '" + text + "' in " + file);
    }

    private static String pidOf(String attached) {
        int at = attached.indexOf("pid ");
        return attached.substring(at + 4, attached.indexOf(' ', at + 4));
    }
}
