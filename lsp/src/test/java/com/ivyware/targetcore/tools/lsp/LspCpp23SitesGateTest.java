package com.ivyware.targetcore.tools.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * PLAN-CPP23.md V2, the editor part: what Visual Studio's extension asks the jar (hover,
 * {@code targetcore/sites} for Find Handlers / Find Senders) on the C++23 corpus, as JSON-RPC, against
 * the numbers in CLAUDE.md's C++23 corpus table. Every constant in web.hpp's {@code namespace msg}
 * and every literal topic test in Calculator's hubs.cpp is asked; nothing is sampled.
 */
class LspCpp23SitesGateTest {
    static final Path WEB23 = LspCpp23GateTest.WEB23;
    static final Path WEB_HPP = LspCpp23GateTest.WEB_HPP;
    static final Path CALC = LspCpp23GateTest.CALC;
    static final Path HUBS = LspCpp23GateTest.HUBS;
    static final Path LEGACY_WEB = LspCpp23GateTest.LEGACY_WEB;

    static LspHarness lsp;

    @BeforeAll
    static void start() throws Exception {
        for (Path p : List.of(WEB23, CALC, LEGACY_WEB)) {
            assumeTrue(Files.isDirectory(p), "corpus folder missing: " + p + " (SKIPPED, not passed)");
        }
        lsp = new LspHarness(List.of(WEB23, CALC, LEGACY_WEB), List.of(), null);
        lsp.settle();
        LspCpp23GateTest.lsp = lsp; // its helpers (at, hover, references) use this harness
    }

    @AfterAll
    static void stop() throws Exception {
        if (lsp != null) lsp.close();
    }

    /** A site; line and column are 1-based. Two sites can share a line ({@code if (m.topic == "boot") send(.., "boot", ..)}). */
    record SiteAt(String file, int line, int column, String kind, boolean sameWire) {
        String where() {
            return file + ":" + line + ":" + column;
        }
    }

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
            Path file = Path.of(URI.create(loc.get("uri").getAsString()));
            JsonObject start = loc.getAsJsonObject("range").getAsJsonObject("start");
            out.add(new SiteAt(file.toString(), start.get("line").getAsInt() + 1, start.get("character").getAsInt() + 1,
                    s.get("kind").getAsString(), s.get("sameWire").getAsBoolean()));
        }
        return out;
    }

    static Set<String> referenceSet(Path f, Position p) throws Exception {
        Set<String> out = new HashSet<>();
        for (Location l : LspCpp23GateTest.references(f, p)) {
            out.add(Path.of(URI.create(l.getUri())) + ":" + (l.getRange().getStart().getLine() + 1)
                    + ":" + (l.getRange().getStart().getCharacter() + 1));
        }
        return out;
    }

    /** Handlers and senders are disjoint, and both are among the references VS Code lists. */
    static void splitsReferences(String what, Path f, Position p, List<SiteAt> h, List<SiteAt> s) throws Exception {
        Set<String> hw = new HashSet<>(), sw = new HashSet<>();
        h.forEach(x -> hw.add(x.where()));
        s.forEach(x -> sw.add(x.where()));
        Set<String> both = new HashSet<>(hw);
        both.retainAll(sw);
        assertTrue(both.isEmpty(), what + ": a site on both sides: " + both);
        Set<String> refs = referenceSet(f, p);
        assertTrue(refs.containsAll(hw), what + ": a handler VS Code's references do not list: " + hw + " vs " + refs);
        assertTrue(refs.containsAll(sw), what + ": a sender VS Code's references do not list: " + sw + " vs " + refs);
        assertTrue(h.stream().allMatch(x -> x.kind().equals("compare") || x.kind().equals("handler")), what + " " + h);
        assertTrue(s.stream().allMatch(x -> x.kind().equals("send")), what + " " + s);
    }

    // ---- Calculator: bare topic literals ----------------------------------------------------

    static final Pattern LITERAL_TEST = Pattern.compile("m\\.topic\\s*(==|!=)\\s*(\"(\\w+)\")");

    @Test
    void everyCalculatorTopicTestIsFoundAsAHandlerAndNothingElse() throws Exception {
        List<String> lines = LspCpp23GateTest.lines(HUBS);
        Map<String, List<Integer>> tests = new TreeMap<>(); // topic -> its test lines (1-based), from the source
        Map<String, Position> firstAt = new LinkedHashMap<>();
        int dynamicLine = -1;
        for (int i = 0; i < lines.size(); i++) {
            Matcher m = LITERAL_TEST.matcher(lines.get(i));
            while (m.find()) {
                tests.computeIfAbsent(m.group(3), k -> new ArrayList<>()).add(i + 1);
                firstAt.putIfAbsent(m.group(3), new Position(i, m.start(2) + 1));
            }
            if (lines.get(i).contains("m.topic != topic_")) dynamicLine = i + 1;
        }
        assertEquals(10, tests.values().stream().mapToInt(List::size).sum(), "literal topic comparisons in hubs.cpp: " + tests);
        assertEquals(new TreeSet<>(List.of("ann", "boot", "display", "error", "glyph", "key", "mem", "memval", "press")),
                tests.keySet(), "topics compared in hubs.cpp");
        assertTrue(dynamicLine > 0, "the dynamic comparison m.topic != topic_");

        int handlerTotal = 0;
        for (Map.Entry<String, Position> t : firstAt.entrySet()) {
            String topic = t.getKey();
            JsonObject hr = sites(HUBS, t.getValue(), "handlers");
            JsonObject sr = sites(HUBS, t.getValue(), "senders");
            assertNotNull(hr.get("symbol"), "no symbol on \"" + topic + "\"");
            List<SiteAt> h = list(hr), s = list(sr);
            System.out.println("V2 editor gate: \"" + topic + "\" handlers " + h.stream().map(SiteAt::where).map(LspCpp23SitesGateTest::shortly).toList()
                    + ", senders " + s.stream().map(SiteAt::where).map(LspCpp23SitesGateTest::shortly).toList());
            List<Integer> inHubs = h.stream().filter(x -> Path.of(x.file()).equals(HUBS)).map(SiteAt::line).sorted().toList();
            assertEquals(tests.get(topic), inHubs, "Find Handlers on \"" + topic + "\" in hubs.cpp");
            assertFalse(inHubs.contains(dynamicLine), "the dynamic topic_ test is listed under \"" + topic + "\"");
            assertTrue(h.stream().allMatch(x -> x.kind().equals("compare")), h.toString());
            splitsReferences("\"" + topic + "\"", HUBS, t.getValue(), h, s);
            handlerTotal += inHubs.size();
        }
        assertEquals(10, handlerTotal, "Find Handlers over the 9 topics: the 10 literal comparisons");
    }

    @Test
    void aCalculatorTopicHasAHoverAndKeyIsSentFromTheKeyHub() throws Exception {
        Position p = LspCpp23GateTest.at(HUBS, "m.topic == \"key\"");
        p = new Position(p.getLine(), LspCpp23GateTest.lines(HUBS).get(p.getLine()).indexOf("\"key\"") + 1);
        Hover h = LspCpp23GateTest.hover(HUBS, p);
        assertNotNull(h, "no hover on \"key\"");
        String text = h.getContents().getRight().getValue();
        System.out.println("V2 editor gate: hover on \"key\":\n" + text);
        assertTrue(text.contains("Literal type"), text);
        List<SiteAt> s = list(sites(HUBS, p, "senders"));
        assertEquals(List.of("hubs.cpp:26"), s.stream().map(x -> Path.of(x.file()).getFileName() + ":" + x.line()).toList(),
                "Find Senders on \"key\": key_hub's send(alu_, \"key\", symbol_)");
    }

    @Test
    void pressAndBootAreSentFromOutsideTheTreeByMakeFrame() throws Exception {
        // calc_tree.cpp builds these two frames with make_frame(src, dst, "topic", payload) and
        // delivers them itself; "boot" is also forwarded by the root's send() in hubs.cpp.
        for (var t : List.of(Map.entry("press", List.of("calc_tree.cpp:119")),
                             Map.entry("boot", List.of("calc_tree.cpp:108", "hubs.cpp:17")))) {
            Position p = LspCpp23GateTest.at(HUBS, "m.topic == \"" + t.getKey() + "\"");
            p = new Position(p.getLine(), LspCpp23GateTest.lines(HUBS).get(p.getLine()).indexOf("\"" + t.getKey() + "\"") + 1);
            List<String> s = list(sites(HUBS, p, "senders")).stream()
                    .map(x -> Path.of(x.file()).getFileName() + ":" + x.line()).sorted().toList();
            System.out.println("Find Senders on \"" + t.getKey() + "\": " + s);
            assertEquals(t.getValue(), s, "Find Senders on \"" + t.getKey() + "\"");
        }
    }

    // ---- Error List: what an edit in the open hubs.cpp publishes (in memory; nothing on disk) ----

    @Test
    void aTopicTestNothingSendsTypedIntoHubsCppIsPublishedAndGoesAwayWhenUndone() throws Exception {
        String uri = HUBS.toUri().toString();
        List<String> lines = new ArrayList<>(LspCpp23GateTest.lines(HUBS));
        String original = String.join("\n", lines) + "\n";
        int keyHub = lines.indexOf(lines.stream().filter(l -> l.contains("if (m.topic == \"press\")")).findFirst().orElseThrow());
        // A send would not do: N2 silences "sent but never compared" here, since leaf_hub's
        // m.topic != topic_ may match any topic. A test of a topic nothing sends is "unsent".
        lines.add(keyHub + 1, "    if (m.topic == \"v2probe\") return;");
        String probed = String.join("\n", lines) + "\n";

        assertTrue(lsp.client.diagnostics.getOrDefault(uri, List.of()).isEmpty(), "hubs.cpp has findings before the edit: "
                + lsp.client.diagnostics.get(uri));
        var td = new org.eclipse.lsp4j.TextDocumentItem(uri, "cpp", 1, original);
        lsp.proxy.getTextDocumentService().didOpen(new org.eclipse.lsp4j.DidOpenTextDocumentParams(td));
        var id = new org.eclipse.lsp4j.VersionedTextDocumentIdentifier(uri, 2);
        lsp.proxy.getTextDocumentService().didChange(new org.eclipse.lsp4j.DidChangeTextDocumentParams(id,
                List.of(new org.eclipse.lsp4j.TextDocumentContentChangeEvent(probed))));
        lsp.settle();
        List<org.eclipse.lsp4j.Diagnostic> d = lsp.client.diagnostics.getOrDefault(uri, List.of());
        System.out.println("V2 editor gate: hubs.cpp with the probe: " + d.stream()
                .map(x -> (x.getRange().getStart().getLine() + 1) + " " + x.getSeverity() + " " + x.getCode().get() + ": " + text(x)).toList());
        assertTrue(d.stream().anyMatch(x -> text(x).contains("v2probe") && x.getRange().getStart().getLine() == keyHub + 1),
                "no finding on the probe line " + (keyHub + 2) + ": " + d);

        id = new org.eclipse.lsp4j.VersionedTextDocumentIdentifier(uri, 3);
        lsp.proxy.getTextDocumentService().didChange(new org.eclipse.lsp4j.DidChangeTextDocumentParams(id,
                List.of(new org.eclipse.lsp4j.TextDocumentContentChangeEvent(original))));
        lsp.settle();
        assertTrue(lsp.client.diagnostics.getOrDefault(uri, List.of()).isEmpty(), "the finding stays after the undo: "
                + lsp.client.diagnostics.get(uri));
        lsp.proxy.getTextDocumentService().didClose(new org.eclipse.lsp4j.DidCloseTextDocumentParams(
                new org.eclipse.lsp4j.TextDocumentIdentifier(uri)));
    }

    static String text(org.eclipse.lsp4j.Diagnostic d) {
        var m = d.getMessage();
        return m.isLeft() ? m.getLeft() : m.getRight().getValue();
    }

    // ---- tools/web: msg:: constants ---------------------------------------------------------

    static final Pattern CONSTANT = Pattern.compile("inline constexpr std::string_view (\\w+) = \"");

    @Test
    void everyWebConstantIsAskedAndTheirHandlersAreThe30Comparisons() throws Exception {
        List<String> lines = LspCpp23GateTest.lines(WEB_HPP);
        int open = -1, close = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (open < 0 && lines.get(i).startsWith("namespace msg {")) open = i;
            if (open >= 0 && close < 0 && lines.get(i).startsWith("}  // namespace msg")) close = i;
        }
        assertTrue(open >= 0 && close > open, "namespace msg in web.hpp");
        Map<String, Position> constants = new LinkedHashMap<>();
        for (int i = open; i < close; i++) {
            Matcher m = CONSTANT.matcher(lines.get(i));
            if (m.find()) constants.put(m.group(1), new Position(i, m.start(1) + 1));
        }
        assertEquals(26, constants.size(), "msg:: constants in web.hpp: " + constants.keySet());

        Set<String> compares = new TreeSet<>();
        Map<String, Integer> perFile = new TreeMap<>();
        Set<String> covered = new TreeSet<>();
        for (Map.Entry<String, Position> c : constants.entrySet()) {
            JsonObject hr = sites(WEB_HPP, c.getValue(), "handlers");
            JsonObject sr = sites(WEB_HPP, c.getValue(), "senders");
            assertEquals("msg::" + c.getKey(), shortSymbol(hr), "the symbol under " + c.getKey());
            List<SiteAt> h = list(hr), s = list(sr);
            splitsReferences("msg::" + c.getKey(), WEB_HPP, c.getValue(), h, s);
            List<SiteAt> own = h.stream().filter(x -> x.kind().equals("compare") && !x.sameWire()
                    && Path.of(x.file()).startsWith(WEB23)).toList();
            for (SiteAt x : own) {
                assertTrue(compares.add(x.where()), "a comparison listed under two constants: " + x.where());
                perFile.merge(Path.of(x.file()).getFileName().toString(), 1, Integer::sum);
            }
            if (!own.isEmpty()) covered.add(c.getKey());
            if (c.getKey().equals("dispatch")) {
                System.out.println("V2 editor gate: msg::dispatch handlers " + h.stream().map(x -> shortly(x.where()) + (x.sameWire() ? " (twin)" : "")).toList()
                        + ", senders " + s.stream().map(x -> shortly(x.where())).toList());
                assertTrue(h.stream().anyMatch(x -> x.sameWire() && x.kind().equals("handler")),
                        "msg::dispatch: the legacy P2Pmsg_WebDispatch map entries are listed as twins: " + h);
            }
        }
        System.out.println("V2 editor gate: tools/web comparisons by file " + perFile + ", " + covered.size() + " constants compared");
        assertEquals(30, compares.size(), "Find Handlers over the 26 constants: the 30 comparisons");
        assertEquals(Map.of("web_hubs.cpp", 11, "web_view.cpp", 6, "web_gate.cpp", 5, "web_sess.cpp", 5,
                "web_acme_hub.cpp", 1, "web_cert.cpp", 1, "web_status_hub.cpp", 1), perFile);
        assertEquals(24, covered.size(), "distinct types compared");
        assertFalse(covered.contains("status_page"), "msg::status_page is read outside tools/web");
        assertFalse(covered.contains("wt_datagram"), "msg::wt_datagram is never compared");
    }

    static String shortSymbol(JsonObject r) {
        String s = r.get("symbol").getAsString();
        int i = s.lastIndexOf("msg::");
        return i >= 0 ? s.substring(i) : s;
    }

    /** "hubs.cpp:17" from a full path:line:column. */
    static String shortly(String where) {
        String noCol = where.substring(0, where.lastIndexOf(':'));
        return Path.of(noCol.substring(0, noCol.lastIndexOf(':'))).getFileName() + noCol.substring(noCol.lastIndexOf(':'));
    }
}
