package com.ivyware.targetcore.tools.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * PLAN.md Phase 6 step 2: {@code targetcore/sites}, the request behind Visual Studio's Find
 * Handlers / Find Senders, over the real corpus and through JSON-RPC as the VSIX sends it. The
 * two sides split VS Code's reference list (no site in both, none outside it).
 */
class LspSitesGateTest {
    static final Path LEGACY_WEB = LspCpp23GateTest.LEGACY_WEB;
    static final Path WEB23 = LspCpp23GateTest.WEB23;
    static final Path CALC = LspCpp23GateTest.CALC;
    static final Path HUBS = LspCpp23GateTest.HUBS;

    static LspHarness lsp;

    @BeforeAll
    static void start() throws Exception {
        for (Path p : List.of(WEB23, CALC, LEGACY_WEB)) {
            assumeTrue(Files.isDirectory(p), "corpus folder missing: " + p + " (SKIPPED, not passed)");
        }
        lsp = new LspHarness(List.of(WEB23, CALC, LEGACY_WEB), List.of(), null);
        lsp.settle();
        LspCpp23GateTest.lsp = lsp; // its helpers (at, references) use this harness
    }

    @AfterAll
    static void stop() throws Exception {
        if (lsp != null) lsp.close();
    }

    record SiteAt(String where, String kind, boolean sameWire) {}

    static JsonObject sites(Path f, Position p, String kind) throws Exception {
        JsonObject params = new JsonObject();
        JsonObject doc = new JsonObject();
        doc.addProperty("uri", f.toUri().toString());
        params.add("textDocument", doc);
        JsonObject pos = new JsonObject();
        pos.addProperty("line", p.getLine());
        pos.addProperty("character", p.getCharacter());
        params.add("position", pos);
        params.addProperty("kind", kind);
        return lsp.remote.sites(params).get(60, TimeUnit.SECONDS);
    }

    static List<SiteAt> list(JsonObject result) {
        List<SiteAt> out = new ArrayList<>();
        for (JsonElement e : result.getAsJsonArray("sites")) {
            JsonObject s = e.getAsJsonObject();
            JsonObject loc = s.getAsJsonObject("location");
            String file = Path.of(java.net.URI.create(loc.get("uri").getAsString())).getFileName().toString();
            int line = loc.getAsJsonObject("range").getAsJsonObject("start").get("line").getAsInt() + 1;
            out.add(new SiteAt(file + ":" + line, s.get("kind").getAsString(), s.get("sameWire").getAsBoolean()));
        }
        return out;
    }

    static Set<String> where(List<SiteAt> sites) {
        Set<String> out = new HashSet<>();
        sites.forEach(s -> out.add(s.where()));
        return out;
    }

    static Set<String> referenceSet(Path f, Position p) throws Exception {
        Set<String> out = new HashSet<>();
        for (Location l : LspCpp23GateTest.references(f, p)) {
            out.add(Path.of(java.net.URI.create(l.getUri())).getFileName() + ":" + (l.getRange().getStart().getLine() + 1));
        }
        return out;
    }

    @Test
    void calculatorKeyHasOneHandlerAndOneSender() throws Exception {
        Position p = LspCpp23GateTest.at(HUBS, "\"key\"");
        JsonObject h = sites(HUBS, p, "handlers");
        JsonObject s = sites(HUBS, p, "senders");
        System.out.println("sites gate: key handlers " + list(h) + ", senders " + list(s));
        assertEquals(List.of(new SiteAt("hubs.cpp:72", "compare", false)), list(h));
        assertEquals(List.of(new SiteAt("hubs.cpp:26", "send", false)), list(s));
    }

    @Test
    void webDispatchSplitsItsReferencesAcrossBothLines() throws Exception {
        Path echo = LEGACY_WEB.resolve("WebEchoHub.cpp");
        Position p = LspCpp23GateTest.at(echo, "P2Pmsg_WebDispatch");
        JsonObject hr = sites(echo, p, "handlers");
        JsonObject sr = sites(echo, p, "senders");
        assertEquals("P2Pmsg_WebDispatch", hr.get("symbol").getAsString());
        List<SiteAt> h = list(hr);
        List<SiteAt> s = list(sr);
        System.out.println("sites gate: P2Pmsg_WebDispatch " + h.size() + " handler(s) " + h + "\n  "
                + s.size() + " sender(s) " + s);

        assertTrue(where(h).containsAll(Set.of("WebEchoHub.cpp:12", "WebStages.cpp:279", "WebViewHub.cpp:21")), h.toString());
        assertTrue(where(s).contains("WebStageHub.cpp:441"), s.toString());
        assertTrue(h.stream().allMatch(x -> x.kind().equals("handler") || x.kind().equals("compare")), h.toString());
        assertTrue(s.stream().allMatch(x -> x.kind().equals("send")), s.toString());
        assertTrue(h.stream().anyMatch(x -> x.sameWire() && x.kind().equals("compare")),
                "tools/web's msg::dispatch tests are the same wire: " + h);

        Set<String> both = new HashSet<>(where(h));
        both.retainAll(where(s));
        assertTrue(both.isEmpty(), "a site on both sides: " + both);
        Set<String> refs = referenceSet(echo, p);
        assertTrue(refs.containsAll(where(h)) && refs.containsAll(where(s)), "every site is a reference VS Code shows");
    }

    @Test
    void offAMessageThereIsNothing() throws Exception {
        JsonObject r = sites(HUBS, new Position(0, 0), "handlers");
        assertTrue(r.get("symbol") == null || r.get("symbol").isJsonNull());
        assertFalse(r.getAsJsonArray("sites").iterator().hasNext());
    }

    @Test
    void anUnknownKindIsRefused() {
        ExecutionException e = assertThrows(ExecutionException.class,
                () -> sites(HUBS, LspCpp23GateTest.at(HUBS, "\"key\""), "callers"));
        assertTrue(e.getCause().getMessage().contains("handlers or senders"), e.getCause().getMessage());
    }
}
