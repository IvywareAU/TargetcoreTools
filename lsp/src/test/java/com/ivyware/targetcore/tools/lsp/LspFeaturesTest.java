package com.ivyware.targetcore.tools.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.ivyware.targetcore.tools.debug.FakeDebugLink;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.eclipse.lsp4j.CodeLens;
import org.eclipse.lsp4j.CodeLensParams;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.ExecuteCommandParams;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.InlayHint;
import org.eclipse.lsp4j.InlayHintParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PrepareRenameParams;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.RenameParams;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** L2 and L3 over JSON-RPC on a small project, with the fake node for the live link. */
class LspFeaturesTest {
    @TempDir
    static Path dir;
    static Path root;
    static Path header;
    static Path hub;
    static LspHarness lsp;
    static final FakeDebugLink LINK = new FakeDebugLink();

    static final String HEADER = """
            #define P2Pmsg_WebData   L"WebData"
            #define P2Pmsg_WebPing   L"WebPing"
            #define P2Pmsg_WebLost   L"WebLost"
            class WebHub : public P2PeerHub {
                msgRESULT OnData(P2PeerMsg* pMsg);
                msgRESULT OnPing(P2PeerMsg* pMsg, int extra);
            };
            """;
    static final String HUB = """
            #include "WebMsg.h"
            BEGIN_P2PeerMsg_MAP(WebHub, P2PeerHub)
                ON_P2PeerMsg(P2Pmsg_WebData, OnData)
                ON_P2PeerMsg(P2Pmsg_WebPing, OnPing)
            END_P2PeerMsg_MAP()

            msgRESULT WebHub::OnData(P2PeerMsg* pMsg)
            {
                Post(dest, P2Pmsg_WebPing, r);
                Post(dest, P2Pmsg_WebLost, r);
                return TRUE;
            }
            """;

    @BeforeAll
    static void start() throws Exception {
        root = dir.resolve("Web").toAbsolutePath().normalize();
        Files.createDirectories(root);
        header = root.resolve("WebMsg.h");
        hub = root.resolve("WebHub.cpp");
        Files.writeString(header, HEADER);
        Files.writeString(hub, HUB);
        lsp = new LspHarness(List.of(root), List.of(), (args, log) -> LINK);
        lsp.settle();
    }

    @AfterAll
    static void stop() throws Exception {
        if (lsp != null) lsp.close();
    }

    private static TextDocumentIdentifier doc(Path f) {
        return new TextDocumentIdentifier(f.toUri().toString());
    }

    private static List<String> diags(Path f) {
        List<String> out = new ArrayList<>();
        for (Diagnostic d : lsp.client.diagnostics.getOrDefault(f.toUri().toString(), List.of())) {
            out.add((d.getRange().getStart().getLine() + 1) + ":" + (d.getRange().getStart().getCharacter() + 1)
                    + " " + d.getSeverity() + " " + d.getCode().getLeft());
        }
        return out;
    }

    @Test
    void capabilities() {
        var caps = lsp.init.getCapabilities();
        assertTrue(caps.getRenameProvider().getRight().getPrepareProvider());
        assertTrue(caps.getInlayHintProvider().getLeft());
        assertEquals(List.of("targetcore.live.attach", "targetcore.live.detach", "targetcore.live.status"),
                caps.getExecuteCommandProvider().getCommands());
    }

    @Test
    void diagnosticsArePublishedAndClearedOnEdit() throws Exception {
        assertEquals(List.of("4:5 Warning signature"), diags(hub));
        assertEquals(List.of("3:9 Information unhandled"), diags(header));
        String msg = lsp.client.diagnostics.get(hub.toUri().toString()).getFirst().getMessage().getLeft();
        assertTrue(msg.contains("WebHub::OnPing is msgRESULT (P2PeerMsg*, int)"), msg);

        // Fix the handler in an editor buffer: the warning goes away without a save.
        String fixed = HEADER.replace("OnPing(P2PeerMsg* pMsg, int extra)", "OnPing(P2PeerMsg* pMsg)");
        lsp.proxy.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(header.toUri().toString(), "cpp", 1, HEADER)));
        lsp.proxy.getTextDocumentService().didChange(new DidChangeTextDocumentParams(
                new VersionedTextDocumentIdentifier(header.toUri().toString(), 2), List.of(new TextDocumentContentChangeEvent(fixed))));
        lsp.settle();
        assertEquals(List.of(), diags(hub));
        assertEquals(List.of("3:9 Information unhandled"), diags(header));
        // Put it back for the other tests.
        lsp.proxy.getTextDocumentService().didChange(new DidChangeTextDocumentParams(
                new VersionedTextDocumentIdentifier(header.toUri().toString(), 3), List.of(new TextDocumentContentChangeEvent(HEADER))));
        lsp.settle();
        assertEquals(List.of("4:5 Warning signature"), diags(hub));
    }

    @Test
    void completionOnlyForMessageIds() throws Exception {
        // Line 10: "    Post(dest, P2Pmsg_WebLost, r);" -- complete after "P2Pmsg_Web".
        var items = lsp.proxy.getTextDocumentService().completion(new CompletionParams(doc(hub), new Position(9, 15 + 10)))
                .get(30, TimeUnit.SECONDS).getLeft();
        assertEquals(List.of("P2Pmsg_WebData", "P2Pmsg_WebLost", "P2Pmsg_WebPing"), items.stream().map(CompletionItem::getLabel).toList());
        TextEdit edit = items.getFirst().getTextEdit().getLeft();
        assertEquals(new Range(new Position(9, 15), new Position(9, 25)), edit.getRange());
        var none = lsp.proxy.getTextDocumentService().completion(new CompletionParams(doc(hub), new Position(9, 8)))
                .get(30, TimeUnit.SECONDS).getLeft();
        assertEquals(List.of(), none, "on 'Post' the C++ server answers");
    }

    @Test
    void renameAcrossFiles() throws Exception {
        Position onUse = new Position(8, 20); // P2Pmsg_WebPing in OnData
        var prep = lsp.proxy.getTextDocumentService().prepareRename(new PrepareRenameParams(doc(hub), onUse)).get(30, TimeUnit.SECONDS);
        assertEquals("P2Pmsg_WebPing", prep.getSecond().getPlaceholder());
        assertEquals(new Range(new Position(8, 15), new Position(8, 29)), prep.getSecond().getRange());
        assertNull(lsp.proxy.getTextDocumentService().prepareRename(new PrepareRenameParams(doc(hub), new Position(8, 6))).get(30, TimeUnit.SECONDS));

        WorkspaceEdit we = lsp.proxy.getTextDocumentService().rename(new RenameParams(doc(hub), onUse, "P2Pmsg_WebPong")).get(30, TimeUnit.SECONDS);
        Map<String, List<TextEdit>> changes = we.getChanges();
        assertEquals(List.of(new Range(new Position(1, 8), new Position(1, 22))),
                changes.get(header.toUri().toString()).stream().map(TextEdit::getRange).toList());
        assertEquals(2, changes.get(hub.toUri().toString()).size());
        assertTrue(changes.values().stream().flatMap(List::stream).allMatch(e -> e.getNewText().equals("P2Pmsg_WebPong")));

        ExecutionException e = assertThrows(ExecutionException.class, () -> lsp.proxy.getTextDocumentService()
                .rename(new RenameParams(doc(hub), onUse, "P2Pmsg_WebData")).get(30, TimeUnit.SECONDS));
        assertTrue(e.getCause().getMessage().contains("already a message ID"), e.getCause().getMessage());
    }

    @Test
    void lensesAndLiveFigures() throws Exception {
        List<String> titles = lenses();
        assertEquals(List.of("7 P2Pmsg_WebData: 0 senders, 1 handler"), titles);
        CodeLens lens = lsp.proxy.getTextDocumentService().codeLens(new CodeLensParams(doc(hub))).get(30, TimeUnit.SECONDS).getFirst();
        assertEquals("targetcore.showReferences", lens.getCommand().getCommand());
        assertEquals(3, lens.getCommand().getArguments().size());
        assertEquals(List.of(), hints(), "no hints until attached");

        // Attach through the fake node and feed it traffic.
        JsonObject args = new JsonObject();
        args.addProperty("port", 7790);
        args.addProperty("address", "Web.Debug");
        args.addProperty("nodePublicKey", "unused-by-the-fake");
        Object r = lsp.proxy.getWorkspaceService().executeCommand(
                new ExecuteCommandParams("targetcore.live.attach", List.of(args))).get(30, TimeUnit.SECONDS);
        assertTrue(String.valueOf(r).startsWith("live: attached to LanNode.exe, pid 4242"), String.valueOf(r));
        assertTrue(LINK.requests.contains("DbgWatch 1"));
        LINK.push(FakeDebugLink.msg(1, "Lan.P.Web", "dispatch", "WebPing", ""),
                FakeDebugLink.msg(2, "Lan.P.Web", "dispatch", "WebData", ""),
                FakeDebugLink.msg(3, "Lan.P.Web", "dispatch", "WebData", ""));
        long deadline = System.currentTimeMillis() + 10_000;
        while (lsp.client.lensRefreshes.get() < 2 && System.currentTimeMillis() < deadline) Thread.sleep(50);
        assertTrue(lsp.client.lensRefreshes.get() >= 2, "lenses refreshed on attach and on traffic");

        assertEquals(List.of("7 P2Pmsg_WebData: 0 senders, 1 handler · 2 seen, 0.2/s"), lenses());
        assertEquals(List.of("9:30 → Lan.P.Web"), hints(), "only the send of a message the node dispatched");
        String hover = lsp.proxy.getTextDocumentService().hover(new HoverParams(doc(hub), new Position(2, 20)))
                .get(30, TimeUnit.SECONDS).getContents().getRight().getValue();
        assertTrue(hover.contains("**Live** (LanNode.exe, pid 4242)"), hover);
        assertTrue(hover.contains("Seen 2"), hover);
        assertTrue(hover.contains("- dispatched at `Lan.P.Web`, queue depth 0"), hover);

        assertEquals("attached to LanNode.exe, pid 4242", lsp.proxy.getWorkspaceService().executeCommand(
                new ExecuteCommandParams("targetcore.live.status", List.of())).get(30, TimeUnit.SECONDS));
        assertEquals("detached from LanNode.exe, pid 4242", lsp.proxy.getWorkspaceService().executeCommand(
                new ExecuteCommandParams("targetcore.live.detach", List.of())).get(30, TimeUnit.SECONDS));
        assertTrue(LINK.requests.contains("DbgBye") && LINK.closed);
        assertEquals(List.of(), hints());
        String after = lsp.proxy.getTextDocumentService().hover(new HoverParams(doc(hub), new Position(2, 20)))
                .get(30, TimeUnit.SECONDS).getContents().getRight().getValue();
        assertTrue(!after.contains("**Live**"), after);
    }

    private static List<String> lenses() throws Exception {
        return lsp.proxy.getTextDocumentService().codeLens(new CodeLensParams(doc(hub))).get(30, TimeUnit.SECONDS).stream()
                .map(l -> (l.getRange().getStart().getLine() + 1) + " " + l.getCommand().getTitle()).toList();
    }

    private static List<String> hints() throws Exception {
        List<InlayHint> hs = lsp.proxy.getTextDocumentService().inlayHint(new InlayHintParams(doc(hub),
                new Range(new Position(0, 0), new Position(20, 0)))).get(30, TimeUnit.SECONDS);
        return hs.stream().map(h -> (h.getPosition().getLine() + 1) + ":" + (h.getPosition().getCharacter() + 1)
                + " " + h.getLabel().getLeft()).toList();
    }
}
