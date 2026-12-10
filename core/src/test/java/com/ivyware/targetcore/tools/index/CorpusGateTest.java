package com.ivyware.targetcore.tools.index;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.ivyware.targetcore.tools.index.Index.ChainEnd;
import com.ivyware.targetcore.tools.index.MapMacros.EntryKind;
import com.ivyware.targetcore.tools.index.Model.MapDef;
import com.ivyware.targetcore.tools.index.Model.MapEntry;
import com.ivyware.targetcore.tools.index.Model.MessageIdDef;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Phase 0 gate: the index must reproduce every number in CLAUDE.md's corpus table.
 * If a number disagrees, find the differing file; never change an expected value to pass.
 */
class CorpusGateTest {
    static final Path DSP = Path.of("C:\\_Dev\\_ClaudeCode\\MSCS\\DspChain");
    static final Path WEB = Path.of("C:\\_Dev\\_ClaudeCode\\MSCS\\P2PeerWeb");
    static final Path LAN = Path.of("C:\\_Dev\\_ClaudeCode\\_MSCS_UseCases\\P2PeerLan");

    record Expected(String project, Path root, int maps, int entries, String vocabHeader, int vocabIds, int distinctIds) {}

    /** CLAUDE.md "Test corpus" table. */
    static final List<Expected> TABLE = List.of(
            new Expected("DspChain", DSP, 3, 8, "DspMsg.h", 10, 7),
            new Expected("P2PeerWeb", WEB, 13, 45, "WebMsg.h", 26, 25),
            new Expected("P2PeerLan", LAN, 17, 105, "LanMsg.h", 53, 54));
    static final int TOTAL_MAPS = 33;
    static final int TOTAL_ENTRIES = 158;

    private static final Map<Path, Index> CACHE = new ConcurrentHashMap<>();

    static Index indexOf(Path root) {
        assumeTrue(Files.isDirectory(root), "corpus folder missing: " + root + " (test SKIPPED, not passed)");
        return CACHE.computeIfAbsent(root, r -> new Indexer().index(r));
    }

    static Stream<Arguments> table() {
        return TABLE.stream().map(e -> Arguments.of(e.project(), e));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("table")
    void corpusTableNumbers(String project, Expected exp) {
        Index idx = indexOf(exp.root());
        long vocab = idx.idDefinitions().stream()
                .filter(d -> d.loc().file().getFileName().toString().equals(exp.vocabHeader())).count();
        System.out.printf("%s: maps=%d entries=%d %s=%d distinctIds=%d%n", project, idx.maps().size(),
                idx.entries().size(), exp.vocabHeader(), vocab, idx.distinctMessageIdsUsed().size());
        String perFile = "maps/entries per file: " + perFile(idx);
        assertAll(project,
                () -> assertEquals(exp.maps(), idx.maps().size(), "maps; " + perFile),
                () -> assertEquals(exp.entries(), idx.entries().size(), "entries; " + perFile),
                () -> assertEquals(exp.vocabIds(), vocab, "P2Pmsg_ IDs in " + exp.vocabHeader()),
                () -> assertEquals(exp.distinctIds(), idx.distinctMessageIdsUsed().size(),
                        "distinct IDs used in maps: " + idx.distinctMessageIdsUsed()),
                () -> assertEquals(List.of(), idx.unresolvedEntries(), "every entry's ID resolves to a #define"),
                () -> assertEquals(List.of(), idx.unresolvedBases().stream().map(MapDef::className).toList(),
                        "every base chain reaches P2PeerHub"),
                () -> assertEquals(List.of(), idx.warnings(), "no indexer warnings"));
    }

    @Test
    void corpusTotals() {
        int maps = 0;
        int entries = 0;
        for (Expected e : TABLE) {
            Index idx = indexOf(e.root());
            maps += idx.maps().size();
            entries += idx.entries().size();
        }
        assertEquals(TOTAL_MAPS, maps, "total maps");
        assertEquals(TOTAL_ENTRIES, entries, "total entries");
    }

    @Test
    void webCatchEntryIsIndexedAsCatchHandlerOfWebDispatch() {
        Index idx = indexOf(WEB);
        Map<EntryKind, Long> kinds = idx.entries().stream()
                .collect(Collectors.groupingBy(MapEntry::kind, TreeMap::new, Collectors.counting()));
        assertEquals(Map.of(EntryKind.NORMAL, 44L, EntryKind.CATCH, 1L), kinds, "44 ON_P2PeerMsg + 1 _CATCH");

        MapEntry c = idx.entries().stream().filter(MapEntry::isCatch).findFirst().orElseThrow();
        assertEquals("ON_P2PeerMsg_CATCH", c.macro());
        assertEquals("P2Pmsg_WebDispatch", c.messageArg());
        assertEquals("OnDispatchUndeliverable", c.handler());
        assertEquals("WebStages.cpp", c.loc().file().getFileName().toString());
        assertEquals(279, c.loc().line());
        assertEquals("WebRouteHub", idx.mapContaining(c).className());

        // It is listed among the handlers of P2Pmsg_WebDispatch, and the ID resolves to WebMsg.h:36.
        assertTrue(idx.entriesFor("P2Pmsg_WebDispatch").contains(c));
        List<MessageIdDef> defs = idx.definitionsOf("P2Pmsg_WebDispatch");
        assertEquals(1, defs.size());
        assertEquals("WebMsg.h", defs.getFirst().loc().file().getFileName().toString());
        assertEquals(36, defs.getFirst().loc().line());
        assertEquals("WebDispatch", defs.getFirst().wireLiteral());
    }

    @Test
    void lanWebSessionDataResolvesOutsideLanMsgH() {
        Index idx = indexOf(LAN);
        List<MapEntry> uses = idx.entriesFor("P2Pmsg_WebSessionData_Lan");
        assertEquals(1, uses.size());
        assertEquals("LanWebHub.cpp", uses.getFirst().loc().file().getFileName().toString());
        assertEquals("LanWebDoor", idx.mapContaining(uses.getFirst()).className());

        List<MessageIdDef> defs = idx.definitionsOf("P2Pmsg_WebSessionData_Lan");
        assertEquals(1, defs.size(), "exactly one definition");
        String file = defs.getFirst().loc().file().getFileName().toString();
        assertTrue(!file.equals("LanMsg.h"), "defined outside LanMsg.h");
        assertEquals("LanWebHub.h", file);
    }

    @Test
    void baseChainsFollowMapsAndClassInheritanceToP2PeerHub() {
        Index web = indexOf(WEB);
        var route = web.baseChain(web.mapOf("WebRouteHub", MapFamily.MSG).orElseThrow());
        assertEquals(List.of("WebStageHub", "P2PeerHub"), route.classNames());
        assertEquals(ChainEnd.FRAMEWORK_ROOT, route.end());

        Index lan = indexOf(LAN);
        var client = lan.baseChain(lan.mapOf("LanWebClient", MapFamily.MSG).orElseThrow());
        assertEquals(List.of("LanShClient", "LanFsClient", "LanClient", "LanHub", "P2PeerHub"), client.classNames());
        // LanSubHub has no map of its own: its P2PeerMsgMap is LanHub's, found through the class base.
        var fs = lan.baseChain(lan.mapOf("LanFsHub", MapFamily.MSG).orElseThrow());
        assertEquals(List.of("LanSubHub", "LanHub", "P2PeerHub"), fs.classNames());
        assertEquals(null, fs.steps().getFirst().map());
        assertEquals(ChainEnd.FRAMEWORK_ROOT, fs.end());
    }

    @Test
    void excludedFoldersAreIndexedWithAll() {
        indexOf(WEB); // skips when the corpus is missing
        Index all = new Indexer(true).index(WEB);
        assertEquals(15, all.maps().size(), "13 maps + 2 in test/ (W6Limits.cpp, W7Bridge.cpp)");
    }

    private static Map<String, String> perFile(Index idx) {
        Map<String, String> out = new TreeMap<>();
        idx.maps().stream().collect(Collectors.groupingBy(m -> m.loc().file().getFileName().toString()))
                .forEach((f, ms) -> out.put(f, ms.size() + "/" + ms.stream().mapToInt(m -> m.entries().size()).sum()));
        return out;
    }
}
