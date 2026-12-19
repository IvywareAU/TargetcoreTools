package com.ivyware.targetcore.tools.index;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.ivyware.targetcore.tools.index.Index.TypeSite;
import com.ivyware.targetcore.tools.index.Model.MessageIdDef;
import com.ivyware.targetcore.tools.index.Model.TypeConstDef;
import com.ivyware.targetcore.tools.index.Model.TypeForm;
import com.ivyware.targetcore.tools.index.Model.UseKind;
import com.ivyware.targetcore.tools.query.MessageInfo;
import com.ivyware.targetcore.tools.query.MessageInfo.RefKind;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;

/**
 * PLAN-CPP23.md N1 gate: the index must reproduce every number in CLAUDE.md's C++23 corpus table.
 * If a number disagrees, find the differing file; never change an expected value to pass.
 */
class Cpp23CorpusGateTest {
    static final Path WEB23 = Path.of("C:\\_Dev\\_ClaudeCode\\MSCS\\_NextStep\\C++23\\tools\\web");
    static final Path CALC = Path.of("C:\\_Dev\\_ClaudeCode\\_MSCS_UseCases\\Calculator");
    static final Path LEGACY_WEB = CorpusGateTest.WEB;

    private static final Map<List<Path>, Index> CACHE = new ConcurrentHashMap<>();

    static Index indexOf(Path... roots) {
        for (Path r : roots) assumeTrue(Files.isDirectory(r), "corpus folder missing: " + r + " (test SKIPPED, not passed)");
        return CACHE.computeIfAbsent(List.of(roots), r -> new Indexer().index(r));
    }

    static List<TypeSite> compares(Index idx, TypeForm form) {
        return idx.typeSites().stream()
                .filter(x -> x.use().kind() == UseKind.COMPARE && x.use().form() == form).toList();
    }

    static Map<String, Integer> perFile(List<TypeSite> sites, Path root) {
        Map<String, Integer> out = new TreeMap<>();
        sites.forEach(x -> out.merge(root.relativize(x.use().loc().file()).toString(), 1, Integer::sum));
        return out;
    }

    // ---- tools/web ------------------------------------------------------------------------

    @Test
    void toolsWebNumbers() {
        Index idx = indexOf(WEB23);
        long cpp = idx.files().stream().filter(f -> f.file().getFileName().toString().endsWith(".cpp")).count();
        List<TypeConstDef> consts = idx.typeConstants();
        List<TypeSite> cmp = compares(idx, TypeForm.CONSTANT);
        long eq = cmp.stream().filter(x -> x.use().op().equals("==")).count();
        Set<String> distinct = new TreeSet<>();
        cmp.forEach(x -> distinct.add(x.use().ref()));
        Set<String> neverCompared = new TreeSet<>();
        consts.forEach(c -> { if (!distinct.contains(c.key())) neverCompared.add(c.key()); });
        System.out.printf("tools/web: .cpp=%d constants=%d comparisons=%d (%d ==, %d !=) %s distinct=%d never=%s%n",
                cpp, consts.size(), cmp.size(), eq, cmp.size() - eq, perFile(cmp, WEB23), distinct.size(), neverCompared);
        assertAll("tools/web",
                () -> assertEquals(35, cpp, ".cpp files"),
                () -> assertEquals(26, consts.size(), "msg:: constants"),
                () -> assertTrue(consts.stream().allMatch(c -> c.loc().file().getFileName().toString().equals("web.hpp")
                        && c.namespacePath().equals("web::msg")), "all constants are web::msg in web.hpp"),
                () -> assertEquals(30, cmp.size(), "comparisons against msg:: constants"),
                () -> assertEquals(22, eq, "== comparisons"),
                () -> assertEquals(8, cmp.size() - eq, "!= comparisons"),
                () -> assertEquals(Map.of("web_hubs.cpp", 11, "web_view.cpp", 6, "web_gate.cpp", 5, "web_sess.cpp", 5,
                        "web_acme_hub.cpp", 1, "web_cert.cpp", 1, "web_status_hub.cpp", 1), perFile(cmp, WEB23), "comparisons per file"),
                () -> assertEquals(24, distinct.size(), "distinct types compared"),
                () -> assertEquals(Set.of("msg::status_page", "msg::wt_datagram"), neverCompared,
                        "never compared: status_page (its reader is outside tools/web) and wt_datagram"),
                () -> assertEquals(List.of(), idx.unresolvedTypeRefs().stream().map(x -> x.use().text() + " at " + x.use().loc()).toList(),
                        "every msg:: reference resolves"),
                () -> assertEquals(List.of(), idx.dynamicComparisons().stream().map(x -> x.use().text() + " at " + x.use().loc()).toList(),
                        "tools/web has no dynamic comparisons"),
                () -> assertEquals(List.of(), compares(idx, TypeForm.LITERAL).stream().map(x -> x.use().text() + " at " + x.use().loc()).toList(),
                        "tools/web compares no literal types (web_view's u\"tree.snapshot\" is JSON, not a message)"),
                () -> assertEquals(List.of(), idx.warnings(), "no indexer warnings"));
    }

    // ---- Calculator -----------------------------------------------------------------------

    @Test
    void calculatorNumbers() {
        Index idx = indexOf(CALC);
        List<TypeSite> lit = compares(idx, TypeForm.LITERAL);
        Set<String> topics = new TreeSet<>();
        lit.forEach(x -> topics.add(x.wire()));
        List<TypeSite> dyn = idx.dynamicComparisons();
        System.out.printf("Calculator: literal comparisons=%d %s topics=%s dynamic=%s%n", lit.size(), perFile(lit, CALC), topics,
                dyn.stream().map(x -> x.use().subject() + " " + x.use().op() + " " + x.use().text() + " in " + x.use().function()).toList());
        assertAll("Calculator",
                () -> assertEquals(10, lit.size(), "literal topic comparisons"),
                () -> assertEquals(Map.of("src\\hub\\hubs.cpp", 10), perFile(lit, CALC), "all in src/hub/hubs.cpp"),
                () -> assertEquals(new TreeSet<>(List.of("ann", "boot", "display", "error", "glyph", "key", "mem", "memval", "press")),
                        topics, "9 topics"),
                () -> assertEquals(1, dyn.size(), "one dynamic comparison"),
                () -> assertEquals("topic_", dyn.getFirst().use().text()),
                () -> assertEquals("m.topic", dyn.getFirst().use().subject()),
                () -> assertEquals("!=", dyn.getFirst().use().op()),
                () -> assertEquals("leaf_hub::handle", dyn.getFirst().use().function()),
                () -> assertEquals(CALC.resolve("src\\hub\\hubs.cpp"), dyn.getFirst().use().loc().file()),
                () -> assertEquals(null, dyn.getFirst().wire(), "dynamic: no guessed wire name"),
                () -> assertEquals(List.of(), compares(idx, TypeForm.CONSTANT), "Calculator has no msg:: constants"),
                () -> assertEquals(List.of(), idx.warnings(), "no indexer warnings"));
    }

    // ---- one index across dialects --------------------------------------------------------

    /** tools/web names that also exist in P2PeerWeb's WebMsg.h (checked 11 Dec 2026). */
    static final List<String> SHARED = List.of("access", "credit", "data", "dispatch", "frame_in", "frame_out", "open",
            "peer_ctl", "peer_data", "render", "request", "response", "session_data", "session_down", "session_up",
            "status", "status_reply", "view_down", "view_up");
    static final List<String> NOT_SHARED = List.of("acme_challenge", "acme_tick", "cert_check", "site_closing",
            "status_page", "status_query", "wt_datagram");

    @Test
    void the19SharedWebNamesLinkToTheirP2PeerWebDefinitions() {
        Index idx = indexOf(WEB23, LEGACY_WEB);
        MessageInfo info = new MessageInfo(idx);
        assertEquals(19, SHARED.size());
        assertEquals(26, SHARED.size() + NOT_SHARED.size());
        int linked = 0;
        for (String n : SHARED) {
            String key = "msg::" + n;
            String wire = idx.wireOf(key);
            List<MessageIdDef> legacy = idx.definitionsWithLiteral(wire);
            assertEquals(List.of("P2Pmsg_" + wire), legacy.stream().map(MessageIdDef::macroName).distinct().toList(), key);
            assertTrue(legacy.stream().allMatch(d -> d.loc().file().equals(LEGACY_WEB.resolve("WebMsg.h"))), key + " -> WebMsg.h");
            // References from either side reach the other's definition.
            assertTrue(info.references(key, true).stream().anyMatch(r -> r.kind() == RefKind.DEFINITION
                    && r.loc().equals(legacy.getFirst().loc())), key + " references include the WebMsg.h #define");
            assertTrue(info.references("P2Pmsg_" + wire, true).stream().anyMatch(r -> r.kind() == RefKind.DEFINITION
                    && r.loc().equals(idx.typeConstantsNamed(key).getFirst().loc())), "P2Pmsg_" + wire + " references include web.hpp");
            assertTrue(info.hover(key).contains("`P2Pmsg_" + wire + "`"), key + " hover shows the legacy counterpart");
            linked++;
        }
        for (String n : NOT_SHARED) {
            assertEquals(List.of(), idx.definitionsWithLiteral(idx.wireOf("msg::" + n)), "msg::" + n + " has no legacy counterpart");
            assertTrue(info.hover("msg::" + n).contains("No legacy counterpart"));
        }
        System.out.println("shared web names linked to P2PeerWeb: " + linked);
        assertEquals(19, linked);
    }

    @Test
    void legacyCorpusHasNoCpp23Sites() {
        for (Path root : List.of(CorpusGateTest.DSP, CorpusGateTest.WEB, CorpusGateTest.LAN)) {
            Index idx = indexOf(root);
            assertAll(root.toString(),
                    () -> assertEquals(List.of(), idx.typeConstants(), "no msg:: constants"),
                    () -> assertEquals(List.of(), idx.typeSites().stream().map(x -> x.use().text() + " at " + x.use().loc()).toList(),
                            "no C++23 type sites"),
                    () -> assertTrue(idx.dialects().values().stream().noneMatch(Model.Dialect::cpp23), "no C++23 files"));
        }
    }
}
