package com.ivyware.targetcore.tools.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PrepareRenameParams;
import org.eclipse.lsp4j.ReferenceContext;
import org.eclipse.lsp4j.ReferenceParams;
import org.eclipse.lsp4j.SymbolKind;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.WorkspaceSymbol;
import org.eclipse.lsp4j.WorkspaceSymbolParams;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * PLAN-CPP23.md N1 gate, LSP side: definition, references, hover and workspace symbol on C++23
 * symbols over the real tools/web and Calculator sources, with legacy P2PeerWeb in the same
 * workspace so one wire name is one symbol across both lines.
 */
class LspCpp23GateTest {
    static final Path WEB23 = Path.of("C:\\_Dev\\_ClaudeCode\\MSCS\\_NextStep\\C++23\\tools\\web");
    static final Path CALC = Path.of("C:\\_Dev\\_ClaudeCode\\_MSCS_UseCases\\Calculator");
    static final Path LEGACY_WEB = Path.of("C:\\_Dev\\_ClaudeCode\\MSCS\\P2PeerWeb");
    static final Path VIEW = WEB23.resolve("web_view.cpp");
    static final Path WEB_HPP = WEB23.resolve("web.hpp");
    static final Path WEB_MSG_H = LEGACY_WEB.resolve("WebMsg.h");
    static final Path HUBS = CALC.resolve("src\\hub\\hubs.cpp");

    static LspHarness lsp;
    static final Map<Path, List<String>> LINES = new HashMap<>();

    @BeforeAll
    static void start() throws Exception {
        for (Path p : List.of(WEB23, CALC, LEGACY_WEB)) {
            assumeTrue(Files.isDirectory(p), "corpus folder missing: " + p + " (SKIPPED, not passed)");
        }
        lsp = new LspHarness(List.of(WEB23, CALC, LEGACY_WEB), List.of(), null);
        lsp.settle();
    }

    @AfterAll
    static void stop() throws Exception {
        if (lsp != null) lsp.close();
    }

    static List<String> lines(Path f) {
        return LINES.computeIfAbsent(f, x -> {
            try {
                return Files.readAllLines(x, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    /** The position inside {@code word} on the first non-comment line of {@code file} containing {@code word}. */
    static Position at(Path file, String word) {
        List<String> ls = lines(file);
        for (int i = 0; i < ls.size(); i++) {
            int c = ls.get(i).indexOf(word);
            if (c >= 0 && !ls.get(i).strip().startsWith("//")) return new Position(i, c + 1);
        }
        throw new AssertionError(word + " not in " + file);
    }

    static TextDocumentIdentifier doc(Path f) {
        return new TextDocumentIdentifier(f.toUri().toString());
    }

    static List<? extends Location> definition(Path f, Position p) throws Exception {
        return lsp.proxy.getTextDocumentService().definition(new DefinitionParams(doc(f), p)).get(60, TimeUnit.SECONDS).getLeft();
    }

    static List<? extends Location> references(Path f, Position p) throws Exception {
        return lsp.proxy.getTextDocumentService().references(new ReferenceParams(doc(f), p, new ReferenceContext(true)))
                .get(60, TimeUnit.SECONDS);
    }

    static Hover hover(Path f, Position p) throws Exception {
        return lsp.proxy.getTextDocumentService().hover(new HoverParams(doc(f), p)).get(60, TimeUnit.SECONDS);
    }

    static List<WorkspaceSymbol> symbols(String q) throws Exception {
        return lsp.proxy.getWorkspaceService().symbol(new WorkspaceSymbolParams(q)).get(60, TimeUnit.SECONDS).getRight()
                .stream().map(WorkspaceSymbol.class::cast).toList();
    }

    static String textAt(Location l) {
        Path f = Positions.path(l.getUri());
        String line = lines(f).get(l.getRange().getStart().getLine());
        return line.substring(l.getRange().getStart().getCharacter(), l.getRange().getEnd().getCharacter());
    }

    static String where(Location l) {
        return Positions.path(l.getUri()).getFileName() + ":" + (l.getRange().getStart().getLine() + 1);
    }

    // ---- definition -----------------------------------------------------------------------

    @Test
    void definitionOfAConstantGoesToWebHpp() throws Exception {
        var defs = definition(VIEW, at(VIEW, "msg::dispatch"));
        assertEquals(1, defs.size(), defs.toString());
        assertEquals(WEB_HPP, Positions.path(defs.getFirst().getUri()));
        assertEquals("dispatch", textAt(defs.getFirst()));
        assertTrue(lines(WEB_HPP).get(defs.getFirst().getRange().getStart().getLine()).contains("\"WebDispatch\""));
    }

    // ---- references -----------------------------------------------------------------------

    @Test
    void referencesOfAConstantCrossIntoTheLegacyLine() throws Exception {
        var refs = references(VIEW, at(VIEW, "msg::dispatch"));
        Set<String> spellings = Set.of("dispatch", "msg::dispatch", "web::msg::dispatch", "P2Pmsg_WebDispatch", "\"WebDispatch\"");
        for (Location r : refs) assertTrue(spellings.contains(textAt(r)), where(r) + " '" + textAt(r) + "'");
        assertTrue(refs.stream().anyMatch(r -> Positions.path(r.getUri()).equals(WEB_HPP)), "web.hpp definition");
        assertTrue(refs.stream().anyMatch(r -> Positions.path(r.getUri()).equals(WEB_MSG_H)), "WebMsg.h #define");
        assertTrue(refs.stream().anyMatch(r -> Positions.path(r.getUri()).equals(VIEW)), "web_view.cpp comparison");
        assertTrue(refs.stream().anyMatch(r -> Positions.path(r.getUri()).startsWith(LEGACY_WEB)
                && !Positions.path(r.getUri()).equals(WEB_MSG_H)), "legacy use sites");

        // The same set from the legacy side.
        var fromLegacy = references(WEB_MSG_H, at(WEB_MSG_H, "P2Pmsg_WebDispatch"));
        assertEquals(Set.copyOf(refs), Set.copyOf(fromLegacy));
        System.out.printf("msg::dispatch: %d references across both lines%n", refs.size());
    }

    @Test
    void referencesOfALiteralTopicListComparisonsAndSends() throws Exception {
        var refs = references(HUBS, at(HUBS, "\"key\""));
        assertTrue(refs.stream().allMatch(r -> textAt(r).equals("\"key\"")), refs.stream().map(LspCpp23GateTest::textAt).toList().toString());
        assertEquals(List.of("hubs.cpp:26", "hubs.cpp:72"), refs.stream().map(LspCpp23GateTest::where).sorted().toList());
        assertEquals(List.of(), definition(HUBS, at(HUBS, "\"key\"")), "no constant spells \"key\"");
    }

    // ---- hover ----------------------------------------------------------------------------

    @Test
    void hoverShowsTheLegacyCounterpart() throws Exception {
        Position p = at(VIEW, "msg::dispatch");
        Hover h = hover(VIEW, p);
        assertNotNull(h);
        String text = h.getContents().getRight().getValue();
        assertTrue(text.contains("wire `\"WebDispatch\"`"), text);
        assertTrue(text.contains("**Legacy counterpart**") && text.contains("`P2Pmsg_WebDispatch`") && text.contains("WebMsg.h"), text);
        assertTrue(text.contains("`view_hub::on_web`: `type == msg::dispatch`"), text);
        assertEquals("msg::dispatch".length(), h.getRange().getEnd().getCharacter() - h.getRange().getStart().getCharacter(),
                "hover range covers msg::dispatch");

        String legacy = hover(WEB_MSG_H, at(WEB_MSG_H, "P2Pmsg_WebDispatch")).getContents().getRight().getValue();
        assertTrue(legacy.contains("**C++23 line**: `web::msg::dispatch`"), legacy);
    }

    @Test
    void hoverOnACalculatorTopicListsTheDynamicComparison() throws Exception {
        String text = hover(HUBS, at(HUBS, "\"key\"")).getContents().getRight().getValue();
        assertTrue(text.contains("Literal type"), text);
        assertTrue(text.contains("`leaf_hub::handle`: `m.topic != topic_`"), text);
        assertNull(hover(HUBS, at(HUBS, "topic_)")), "topic_ is dynamic: not a symbol");
    }

    // ---- workspace symbol -----------------------------------------------------------------

    @Test
    void workspaceSymbolFindsConstantsLiteralTopicsAndHubs() throws Exception {
        List<String> dispatch = symbols("WebDispatch").stream().map(s -> s.getKind() + " " + s.getName()).sorted().toList();
        assertTrue(dispatch.contains("Constant web::msg::dispatch"), dispatch.toString());
        assertTrue(dispatch.contains("Constant P2Pmsg_WebDispatch"), dispatch.toString());
        List<String> key = symbols("memval").stream().map(s -> s.getKind() + " " + s.getName()).toList();
        assertTrue(key.contains("Constant \"memval\""), key.toString());
        List<String> hubs = symbols("hub").stream().filter(s -> s.getKind() == SymbolKind.Class).map(WorkspaceSymbol::getName).toList();
        assertTrue(hubs.containsAll(List.of("view_hub", "leaf_hub")), hubs.toString());
    }

    @Test
    void cpp23TypesAreNotRenamed() throws Exception {
        assertNull(lsp.proxy.getTextDocumentService().prepareRename(new PrepareRenameParams(doc(VIEW), at(VIEW, "msg::dispatch")))
                .get(60, TimeUnit.SECONDS));
    }
}
