package com.ivyware.targetcore.tools.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ivyware.targetcore.tools.index.MapMacros.EntryKind;
import com.ivyware.targetcore.tools.index.MapMacros.Role;
import com.ivyware.targetcore.tools.index.MapMacros.Spec;
import com.ivyware.targetcore.tools.index.Model.FileScan;
import com.ivyware.targetcore.tools.index.Model.MapDef;
import com.ivyware.targetcore.tools.index.Model.MapEntry;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Scanner behaviour on small inline sources. */
class MapMacrosTest {
    private static CppFileScanner scanner;

    @BeforeAll
    static void open() {
        scanner = new CppFileScanner();
    }

    @AfterAll
    static void close() {
        scanner.close();
    }

    private static FileScan scan(String name, String src) {
        return scanner.scan(Path.of("C:\\snippets", name), src);
    }

    private static Index index(FileScan... scans) {
        return new Index(List.of(Path.of("C:\\snippets")), List.of(scans), List.of());
    }

    @Test
    void registryCoversEveryMacroInP2PmsgMapsH() {
        // 4 families x (DECLARE, BEGIN, END) + 14 Msg + Sys + Snk + 2 Snc + 19 Con + 6 SVR + OLD_ACCEPT
        assertEquals(12 + 14 + 1 + 1 + 2 + 19 + 6 + 1, MapMacros.size());
        Set<EntryKind> kinds = EnumSet.noneOf(EntryKind.class);
        for (Spec s : MapMacros.all()) {
            if (s.role() == Role.ENTRY) kinds.add(s.kind());
        }
        assertEquals(EnumSet.allOf(EntryKind.class), kinds, "every entry kind has a macro");
    }

    @Test
    void everyEntryMacroIsIndexedInsideItsFamilyMap() {
        StringBuilder src = new StringBuilder();
        int expected = 0;
        for (MapFamily f : MapFamily.values()) {
            src.append("BEGIN_").append(f.token()).append("_MAP(Hub").append(f).append(", P2PeerHub)\n");
            for (Spec s : MapMacros.all()) {
                if (s.role() != Role.ENTRY || s.family() != f) continue;
                String args = s.argCount() == 3 ? "L\"*\", P2P_Startup, OnX" : "P2Pmsg_A, OnX";
                src.append("    ").append(s.name()).append('(').append(args).append(")\n");
                expected++;
            }
            src.append("END_").append(f.token()).append("_MAP()\n\n");
        }
        FileScan fs = scan("all.cpp", src.toString());
        assertEquals(List.of(), fs.warnings());
        assertEquals(4, fs.maps().size());
        assertEquals(expected, fs.maps().stream().mapToInt(m -> m.entries().size()).sum());
        for (MapDef m : fs.maps()) {
            for (MapEntry e : m.entries()) {
                assertEquals(m.family(), e.family(), e.macro());
                assertEquals("OnX", e.handler(), e.macro());
                if (e.family() == MapFamily.CON) {
                    assertNull(e.messageArg(), e.macro());
                    assertEquals(e.macro().endsWith("SERVICE") || e.macro().endsWith("CLIENT") ? "L\"*\"" : "P2Pmsg_A",
                            e.addressArg(), e.macro());
                } else if (e.kind() == EntryKind.PEEK) {
                    assertNull(e.messageArg());
                } else {
                    assertEquals("P2Pmsg_A", e.messageArg(), e.macro());
                }
            }
        }
    }

    @Test
    void catchVariantsAreMarkedAsCatch() {
        FileScan fs = scan("c.cpp", """
                BEGIN_P2PeerMsg_MAP(Hub, P2PeerHub)
                    ON_P2PeerMsg(P2Pmsg_A, OnA)
                    ON_P2PeerMsg_CATCH(P2Pmsg_A, OnCatch)
                    ON_P2PeerMsg_CATCH_CATCH(P2Pmsg_A, OnCatch2)
                    ON_P2PeerMsg_ACK_CATCH(P2Pmsg_A, OnAckCatch)
                    ON_P2PeerMsg_TIMER(P2Pmsg_A, OnTimer)
                END_P2PeerMsg_MAP()
                """);
        List<Boolean> catches = fs.maps().getFirst().entries().stream().map(MapEntry::isCatch).toList();
        assertEquals(List.of(false, true, true, true, false), catches);
    }

    @Test
    void macroNamesInCommentsStringsAndDefinesAreIgnored() {
        FileScan fs = scan("x.cpp", """
                // ON_P2PeerMsg(P2Pmsg_A, OnA) in a line comment
                /* BEGIN_P2PeerMsg_MAP(Fake, P2PeerHub) in a block comment */
                const char* s = "ON_P2PeerMsg(P2Pmsg_A, OnA)";
                #define MY_ENTRY ON_P2PeerMsg(P2Pmsg_A, OnA)
                #define WRAP(x) ON_P2PeerMsg(x, OnA)
                BEGIN_P2PeerMsg_MAP(Hub, P2PeerHub)
                    //  ON_P2PeerMsg_CATCH emits an unwrap step
                    ON_P2PeerMsg(P2Pmsg_B, OnB)   // ON_P2PeerMsg(P2Pmsg_C, OnC)
                END_P2PeerMsg_MAP()
                """);
        assertEquals(List.of(), fs.warnings());
        assertEquals(1, fs.maps().size());
        assertEquals(List.of("P2Pmsg_B"), fs.maps().getFirst().entries().stream().map(MapEntry::messageArg).toList());
    }

    @Test
    void multiLineEntriesAndQualifiedHandlers() {
        FileScan fs = scan("m.cpp", """
                BEGIN_P2PeerMsg_MAP(Hub,
                                    Base)
                    ON_P2PeerMsg(P2Pmsg_A,
                                 &Hub::OnA)
                    ON_P2PeerMsg ( P2Pmsg_B , /* comment */ OnB )
                END_P2PeerMsg_MAP()
                """);
        MapDef m = fs.maps().getFirst();
        assertEquals("Hub", m.className());
        assertEquals("Base", m.baseClassName());
        assertEquals(List.of("OnA", "OnB"), m.entries().stream().map(MapEntry::handler).toList());
        assertEquals(3, m.entries().getFirst().loc().line());
        assertEquals(5, m.entries().get(1).loc().line());
    }

    @Test
    void definesWithLiteralsNonLiteralsAndDuplicates() {
        FileScan a = scan("a.h", """
                #define P2Pmsg_A   L"Alpha"     // comment
                #define P2Pmsg_B   "Beta"
                #define P2Pmsg_C   P2Pmsg_A
                #define NOT_AN_ID  L"Ignored"
                """);
        FileScan b = scan("b.h", """
                #define P2Pmsg_A2  L"Alpha"
                """);
        assertEquals(List.of("Alpha", "Beta"),
                a.idDefs().stream().map(Model.MessageIdDef::wireLiteral).limit(2).toList());
        assertNull(a.idDefs().get(2).wireLiteral());
        assertEquals("P2Pmsg_A", a.idDefs().get(2).rawValue());
        assertEquals(1, a.warnings().size(), "non-literal value is reported");
        assertEquals(3, a.idDefs().size());

        Index idx = index(a, b);
        assertEquals(Set.of("Alpha"), idx.duplicateWireLiterals().keySet());
        assertEquals(List.of("P2Pmsg_A", "P2Pmsg_A2"),
                idx.duplicateWireLiterals().get("Alpha").stream().map(Model.MessageIdDef::macroName).toList());
    }

    @Test
    void unresolvedIdsAndBasesAreReportedNotThrown() {
        FileScan fs = scan("u.cpp", """
                BEGIN_P2PeerMsg_MAP(Hub, MysteryBase)
                    ON_P2PeerMsg(P2Pmsg_Nowhere, OnX)
                END_P2PeerMsg_MAP()
                """);
        Index idx = index(fs);
        assertEquals(List.of("P2Pmsg_Nowhere"), idx.unresolvedEntries().stream().map(MapEntry::messageArg).toList());
        assertEquals(List.of("Hub"), idx.unresolvedBases().stream().map(MapDef::className).toList());
    }

    @Test
    void unterminatedMapsAndStrayEntriesAreWarnings() {
        FileScan fs = scan("w.cpp", """
                ON_P2PeerMsg(P2Pmsg_A, OnStray)
                BEGIN_P2PeerMsg_MAP(First, P2PeerHub)
                    ON_P2PeerMsg(P2Pmsg_A, OnA)
                BEGIN_P2PeerMsg_MAP(Second, P2PeerHub)
                    ON_P2PeerMsg(P2Pmsg_B, OnB)
                """);
        assertEquals(2, fs.maps().size());
        assertEquals(3, fs.warnings().size(), fs.warnings().toString());
        assertTrue(fs.warnings().get(0).message().contains("outside any map"));
    }

    @Test
    void declareSitesRecordTheEnclosingClass() {
        FileScan fs = scan("h.h", """
                class LanSubHub : public LanHub
                {
                public:
                    LanSubHub();
                };
                class LanFsHub : public LanSubHub
                {
                    DECLARE_P2PeerMsg_MAP()
                public:
                    msgRESULT OnX(P2PeerMsg*);
                };
                """);
        assertEquals(1, fs.decls().size());
        assertEquals("LanFsHub", fs.decls().getFirst().className());
        assertEquals(List.of("LanHub"), fs.classes().stream().filter(c -> c.name().equals("LanSubHub"))
                .findFirst().orElseThrow().bases());
    }
}
