package com.ivyware.targetcore.tools.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.InitializedParams;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.MessageActionItem;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.ReferenceContext;
import org.eclipse.lsp4j.ReferenceParams;
import org.eclipse.lsp4j.ShowMessageRequestParams;
import org.eclipse.lsp4j.SymbolKind;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.WorkspaceFolder;
import org.eclipse.lsp4j.WorkspaceSymbol;
import org.eclipse.lsp4j.WorkspaceSymbolParams;
import org.eclipse.lsp4j.launch.LSPLauncher;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Phase 1 automated gate: the real server, over JSON-RPC, on the three corpus projects with
 * Targetcore as an extra root. The daily-use half of the gate is a human judgement.
 */
class LspCorpusGateTest {
    static final Path DSP = Path.of("C:\\_Dev\\_ClaudeCode\\MSCS\\DspChain");
    static final Path WEB = Path.of("C:\\_Dev\\_ClaudeCode\\MSCS\\P2PeerWeb");
    static final Path LAN = Path.of("C:\\_Dev\\_ClaudeCode\\_MSCS_UseCases\\P2PeerLan");
    static final Path TARGETCORE = Path.of("C:\\_Dev\\_ClaudeCode\\MSCS\\Targetcore");
    static final List<Path> CORPUS = List.of(DSP, WEB, LAN);

    static TargetcoreLanguageServer server;
    static LanguageServer proxy;
    static final Map<Path, List<String>> LINES = new HashMap<>();

    @BeforeAll
    static void start() throws Exception {
        for (Path p : List.of(DSP, WEB, LAN, TARGETCORE)) {
            assumeTrue(Files.isDirectory(p), "corpus folder missing: " + p + " (SKIPPED, not passed)");
        }
        var serverIn = new PipedInputStream(1 << 20);
        var clientOut = new PipedOutputStream(serverIn);
        var clientIn = new PipedInputStream(1 << 20);
        var serverOut = new PipedOutputStream(clientIn);

        server = new TargetcoreLanguageServer(System.err, code -> { });
        var serverLauncher = LSPLauncher.createServerLauncher(server, serverIn, serverOut);
        server.connect(serverLauncher.getRemoteProxy());
        serverLauncher.startListening();
        var clientLauncher = LSPLauncher.createClientLauncher(new QuietClient(), clientIn, clientOut);
        clientLauncher.startListening();
        proxy = clientLauncher.getRemoteProxy();

        InitializeParams init = new InitializeParams();
        init.setWorkspaceFolders(CORPUS.stream()
                .map(p -> new WorkspaceFolder(p.toUri().toString(), p.getFileName().toString())).toList());
        JsonObject options = new JsonObject();
        JsonArray extra = new JsonArray();
        extra.add(TARGETCORE.toString());
        options.add("extraRoots", extra);
        init.setInitializationOptions(options);
        var result = proxy.initialize(init).get(30, TimeUnit.SECONDS);
        assertTrue(result.getCapabilities().getHoverProvider().getLeft());
        proxy.initialized(new InitializedParams());
    }

    @AfterAll
    static void stop() throws Exception {
        if (proxy != null) proxy.shutdown().get(10, TimeUnit.SECONDS);
    }

    // ---- helpers ------------------------------------------------------------------------

    static List<String> lines(Path file) {
        return LINES.computeIfAbsent(file.toAbsolutePath().normalize(), f -> {
            try {
                return Files.readAllLines(f, StandardCharsets.UTF_8);
            } catch (IOException e) {
                try {
                    return Files.readAllLines(f, java.nio.charset.Charset.forName("windows-1252"));
                } catch (IOException e2) {
                    throw new UncheckedIOException(e2);
                }
            }
        });
    }

    /** The position of {@code word} on 1-based {@code line} of {@code file}. */
    static Position at(Path file, int line, String word) {
        String text = lines(file).get(line - 1);
        int col = text.indexOf(word);
        assertTrue(col >= 0, "'" + word + "' not on " + file + ":" + line + ": " + text);
        return new Position(line - 1, col + 1);
    }

    /** The first 1-based line of {@code file} containing {@code word}. */
    static int lineOf(Path file, String word) {
        List<String> ls = lines(file);
        for (int i = 0; i < ls.size(); i++) {
            if (ls.get(i).contains(word) && !ls.get(i).strip().startsWith("//")) return i + 1;
        }
        throw new AssertionError(word + " not in " + file);
    }

    /**
     * Waits until every notification sent so far is indexed: a request round trip proves the
     * server has dispatched them (JSON-RPC messages are handled in order), then the index flushes.
     */
    static void sync() throws Exception {
        symbols("sync").size();
        server.flushIndex().get(30, TimeUnit.SECONDS);
    }

    static TextDocumentIdentifier doc(Path file) {
        return new TextDocumentIdentifier(file.toUri().toString());
    }

    static List<? extends Location> definition(Path file, Position p) throws Exception {
        return proxy.getTextDocumentService().definition(new DefinitionParams(doc(file), p))
                .get(60, TimeUnit.SECONDS).getLeft();
    }

    static List<? extends Location> references(Path file, Position p) throws Exception {
        return proxy.getTextDocumentService()
                .references(new ReferenceParams(doc(file), p, new ReferenceContext(true)))
                .get(60, TimeUnit.SECONDS);
    }

    static Hover hover(Path file, Position p) throws Exception {
        return proxy.getTextDocumentService().hover(new HoverParams(doc(file), p)).get(60, TimeUnit.SECONDS);
    }

    static String hoverText(Path file, Position p) throws Exception {
        Hover h = hover(file, p);
        assertNotNull(h, "no hover at " + file + ":" + (p.getLine() + 1));
        return h.getContents().getRight().getValue();
    }

    static List<WorkspaceSymbol> symbols(String q) throws Exception {
        return proxy.getWorkspaceService().symbol(new WorkspaceSymbolParams(q)).get(60, TimeUnit.SECONDS).getRight()
                .stream().map(WorkspaceSymbol.class::cast).toList();
    }

    static String where(Location l) {
        Path f = Positions.path(l.getUri());
        return f.getFileName() + ":" + (l.getRange().getStart().getLine() + 1);
    }

    static String textAt(Location l) {
        Path f = Positions.path(l.getUri());
        String line = lines(f).get(l.getRange().getStart().getLine());
        return line.substring(l.getRange().getStart().getCharacter(), l.getRange().getEnd().getCharacter());
    }

    // ---- definition ---------------------------------------------------------------------

    @Test
    void definitionFromASendSite() throws Exception {
        Path f = WEB.resolve("WebStageHub.cpp");
        var defs = definition(f, at(f, 441, "P2Pmsg_WebDispatch"));
        assertEquals(List.of("WebMsg.h:36"), defs.stream().map(LspCorpusGateTest::where).toList());
        assertEquals("P2Pmsg_WebDispatch", textAt(defs.getFirst()));
    }

    @Test
    void frameworkIdsResolveIntoTargetcore() throws Exception {
        Path f = WEB.resolve("WebSessionHub.cpp");
        int line = lineOf(f, "P2Pmsg_BCast");
        var defs = definition(f, at(f, line, "P2Pmsg_BCast"));
        assertEquals(List.of("P2PeerMsg.h:649"), defs.stream().map(LspCorpusGateTest::where).toList());
        assertTrue(Positions.path(defs.getFirst().getUri()).startsWith(TARGETCORE));
    }

    // ---- references ---------------------------------------------------------------------

    @Test
    void referencesListHandlersSendersAndTheDefinition() throws Exception {
        Path f = WEB.resolve("WebMsg.h");
        var refs = references(f, at(f, 36, "P2Pmsg_WebDispatch"));
        Set<String> where = refs.stream().map(LspCorpusGateTest::where).collect(Collectors.toSet());
        for (String expected : List.of("WebMsg.h:36", "WebEchoHub.cpp:12", "WebViewHub.cpp:21",
                "WebStages.cpp:279", "WebStageHub.cpp:441")) {
            assertTrue(where.contains(expected), expected + " missing from " + where);
        }
    }

    @Test
    void referencesFollowTheWireLiteralAcrossProjects() throws Exception {
        Path f = LAN.resolve("LanWebHub.cpp");
        var refs = references(f, at(f, 226, "P2Pmsg_WebSessionData_Lan"));
        Set<String> where = refs.stream().map(LspCorpusGateTest::where).collect(Collectors.toSet());
        assertTrue(where.contains("LanWebHub.h:53"), where.toString());
        assertTrue(where.contains("WebMsg.h:148"), "P2PeerWeb's P2Pmsg_WebSessionData shares the wire literal: " + where);
        assertTrue(refs.stream().anyMatch(l -> textAt(l).equals("P2Pmsg_WebSessionData")));
    }

    // ---- hover --------------------------------------------------------------------------

    @Test
    void hoverShowsLinkedStruct() throws Exception {
        Path f = DSP.resolve("DspStageHub.cpp");
        String h = hoverText(f, at(f, 315, "P2Pmsg_AudioCredit"));
        assertTrue(h.contains("DspCreditMsg") && h.contains("nCredits"), h);
        assertTrue(h.contains("\"DspAudioCredit\""), h);
    }

    @Test
    void hoverShowsFieldsSentFromCode() throws Exception {
        Path f = LAN.resolve("LanClient.cpp");
        String h = hoverText(f, at(f, 114, "P2Pmsg_LanHello"));
        String sent = h.substring(h.indexOf("**Fields sent**"), h.indexOf("**Fields read**"));
        for (String field : List.of("LANF_CORR", "LANF_VER", "LANF_CLAIM", "LANF_OS", "LANF_CAPS")) {
            assertTrue(sent.contains(field), field + " missing from:\n" + sent);
        }
        assertTrue(h.contains("LanHello / LanHelloAck"), "field group comment");
        assertTrue(h.contains("`LanNode::OnLanHello`"), h);
    }

    @Test
    void hoverShowsFieldsReadByHandlers() throws Exception {
        Path f = LAN.resolve("LanMsg.h");
        String h = hoverText(f, at(f, 104, "P2Pmsg_LanHelloAck"));
        String read = h.substring(h.indexOf("**Fields read**"));
        for (String field : List.of("LANF_CODE", "LANF_TEXT", "LANF_VER", "LANF_NODE", "LANF_ROOTS")) {
            assertTrue(read.contains(field), field + " missing from:\n" + read);
        }
    }

    @Test
    void hoverMarksSharedHandlers() throws Exception {
        Path f = LAN.resolve("LanFsHub.cpp");
        String h = hoverText(f, at(f, 408, "P2Pmsg_LanXferChunk"));
        assertTrue(h.contains("Shared handler") && h.contains("OnLanXfer (5 messages)"), h);
    }

    // ---- symbols ------------------------------------------------------------------------

    @Test
    void workspaceSymbolsFindMessagesAndHubs() throws Exception {
        List<String> names = symbols("LanHello").stream().map(WorkspaceSymbol::getName).toList();
        assertTrue(names.containsAll(List.of("P2Pmsg_LanHello", "P2Pmsg_LanHelloAck")), names.toString());
        var hub = symbols("WebRouteHub");
        assertEquals(1, hub.size(), hub.toString());
        assertEquals(SymbolKind.Class, hub.getFirst().getKind());
        assertEquals("WebStages.cpp:274", where(hub.getFirst().getLocation().getLeft()));
    }

    // ---- stays out of clangd's way ------------------------------------------------------

    @Test
    void nonMessageSymbolsGetNothing() throws Exception {
        Path f = LAN.resolve("LanClient.cpp");
        Position postLan = at(f, 114, "PostLan");
        assertNull(hover(f, postLan));
        assertTrue(definition(f, postLan).isEmpty());
        assertTrue(references(f, postLan).isEmpty());
        Position local = at(f, 108, " h;"); // `lan::Rec h;`
        local.setCharacter(local.getCharacter() + 1);
        assertNull(hover(f, local));
        Position comment = new Position(0, 2);
        assertNull(hover(f, comment));
    }

    // ---- editor buffers -----------------------------------------------------------------

    @Test
    void openBuffersAreIndexedAndDroppedOnClose() throws Exception {
        Path scratch = Path.of("C:\\targetcore-tools-test\\Scratch.cpp"); // never written to disk
        String uri = scratch.toUri().toString();
        proxy.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(uri, "cpp", 1, "void F() { PostLan(dest, P2Pmsg_LanHello, h, pri); }\n")));
        sync();
        Path f = LAN.resolve("LanMsg.h");
        Position def = at(f, 103, "P2Pmsg_LanHello");
        assertTrue(references(f, def).stream().anyMatch(l -> l.getUri().equals(uri)), "buffer use is a reference");
        assertEquals(List.of("LanMsg.h:103"), definition(scratch, new Position(0, 30)).stream().map(LspCorpusGateTest::where).toList());

        proxy.getTextDocumentService().didClose(new DidCloseTextDocumentParams(new TextDocumentIdentifier(uri)));
        sync();
        assertTrue(references(f, def).stream().noneMatch(l -> l.getUri().equals(uri)), "closed buffer is gone");
    }

    // ---- the "no wrong references" sweep ------------------------------------------------

    @Test
    void everyReferenceOfEveryCorpusIdNamesThatMessage() throws Exception {
        // Wire literal per ID, from symbol details ("\"Wire\"").
        Map<String, String> literal = new HashMap<>();
        List<WorkspaceSymbol> corpusIds = new ArrayList<>();
        for (WorkspaceSymbol s : symbols("")) {
            if (s.getKind() != SymbolKind.Constant) continue;
            literal.put(s.getName(), s.getContainerName());
            Path p = Positions.path(s.getLocation().getLeft().getUri());
            if (CORPUS.stream().anyMatch(p::startsWith)) corpusIds.add(s);
        }
        assertTrue(corpusIds.size() >= 89, "corpus IDs: " + corpusIds.size());

        int checked = 0;
        List<String> wrong = new ArrayList<>();
        Set<String> seenIds = new HashSet<>();
        for (WorkspaceSymbol s : corpusIds) {
            if (!seenIds.add(s.getName())) continue;
            Location def = s.getLocation().getLeft();
            Path file = Positions.path(def.getUri());
            var refs = references(file, def.getRange().getStart());
            assertTrue(refs.stream().anyMatch(r -> r.equals(def)), s.getName() + ": its definition is a reference");
            for (Location r : refs) {
                String text = textAt(r);
                boolean ok = text.equals(s.getName())
                        || (literal.containsKey(text) && literal.get(text).equals(literal.get(s.getName())));
                if (!ok) wrong.add(s.getName() + " -> " + where(r) + " '" + text + "'");
                checked++;
            }
        }
        System.out.printf("no-wrong-references sweep: %d IDs, %d references checked, %d wrong%n",
                seenIds.size(), checked, wrong.size());
        assertEquals(List.of(), wrong);
    }

    /** A client that ignores server notifications. */
    static final class QuietClient implements LanguageClient {
        @Override public void telemetryEvent(Object object) { }
        @Override public void publishDiagnostics(PublishDiagnosticsParams diagnostics) { }
        @Override public void showMessage(MessageParams messageParams) { }
        @Override public CompletableFuture<MessageActionItem> showMessageRequest(ShowMessageRequestParams p) {
            return CompletableFuture.completedFuture(null);
        }
        @Override public void logMessage(MessageParams message) { }
    }
}
