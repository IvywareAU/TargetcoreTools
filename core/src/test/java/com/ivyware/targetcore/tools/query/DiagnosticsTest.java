package com.ivyware.targetcore.tools.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.ivyware.targetcore.tools.index.CppFileScanner;
import com.ivyware.targetcore.tools.index.Index;
import com.ivyware.targetcore.tools.index.MapMacros;
import com.ivyware.targetcore.tools.index.MapMacros.Role;
import com.ivyware.targetcore.tools.index.MapMacros.Spec;
import com.ivyware.targetcore.tools.index.Model.FileScan;
import com.ivyware.targetcore.tools.index.Model.MethodDecl;
import com.ivyware.targetcore.tools.query.Diagnostics.Diagnostic;
import com.ivyware.targetcore.tools.query.Diagnostics.Severity;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Each L2 rule fires on a real defect and stays silent where docs/lsp-l2-l3.md says it must. */
class DiagnosticsTest {
    static final Path ROOT_A = Path.of("C:\\snippets\\a");
    static final Path ROOT_B = Path.of("C:\\snippets\\b");

    private static CppFileScanner scanner;

    @BeforeAll
    static void open() {
        scanner = new CppFileScanner();
    }

    @AfterAll
    static void close() {
        scanner.close();
    }

    private static FileScan scan(Path root, String name, String src) {
        return scanner.scan(root.resolve(name), src);
    }

    private static List<Diagnostic> diagnose(FileScan... scans) {
        return Diagnostics.compute(new Index(List.of(ROOT_A, ROOT_B), List.of(scans), List.of()));
    }

    private static List<String> codes(List<Diagnostic> ds) {
        return ds.stream().map(d -> d.code() + "@" + d.loc().file().getFileName() + ":" + d.loc().line()).toList();
    }

    // ---- unhandled -------------------------------------------------------------------------

    @Test
    void unhandledIsInformationAndOnlyWhenSentAndNeverReceived() {
        FileScan h = scan(ROOT_A, "Msg.h", """
                #define P2Pmsg_Sent      L"Sent"
                #define P2Pmsg_Handled   L"Handled"
                #define P2Pmsg_Compared  L"Compared"
                #define P2Pmsg_Unused    L"Unused"
                #define P2Pmsg_TwinA     L"Twin"
                """);
        FileScan b = scan(ROOT_B, "Twin.h", """
                #define P2Pmsg_TwinB     L"Twin"
                """);
        FileScan hub = scan(ROOT_A, "Hub.cpp", """
                BEGIN_P2PeerMsg_MAP(Hub, P2PeerHub)
                    ON_P2PeerMsg(P2Pmsg_Handled, OnHandled)
                    ON_P2PeerMsg(P2Pmsg_TwinB, OnTwin)
                END_P2PeerMsg_MAP()
                void Hub::Go(P2PeerMsg* m)
                {
                    Post(dest, P2Pmsg_Sent, r);
                    Post(dest, P2Pmsg_Handled, r);
                    Post(dest, P2Pmsg_Compared, r);
                    Post(dest, P2Pmsg_TwinA, r);
                    if (m->Map_MatchName(P2Pmsg_Compared)) return;
                }
                """);
        List<Diagnostic> ds = diagnose(h, b, hub);
        assertEquals(List.of("unhandled@Msg.h:1"), codes(ds), ds.toString());
        assertEquals(Severity.INFORMATION, ds.getFirst().severity());
        assertTrue(ds.getFirst().message().contains("no handler in the indexed sources"), ds.getFirst().message());
        assertEquals("P2Pmsg_Sent".length(), ds.getFirst().length());
    }

    @Test
    void frameworkVariableIdsAreNeverUnhandled() {
        FileScan tc = scan(ROOT_A, "P2PeerMsg.h", """
                static const P2PmsgID P2Pmsg_Timer = L"P2PmsgTimer";
                void P2PeerTarget::Tick() { Post(this, P2Pmsg_Timer, r); }
                """);
        assertEquals(List.of(), codes(diagnose(tc)));
    }

    @Test
    void aLiteralPeekWildcardHandlesWhatItMatches() {
        FileScan f = scan(ROOT_A, "Hub.cpp", """
                #define P2Pmsg_LanA L"LanA"
                #define P2Pmsg_WebB L"WebB"
                BEGIN_P2PeerMsg_MAP(Hub, P2PeerHub)
                    ON_P2PeerMsg_PEEK(L"Lan*", OnLan)
                END_P2PeerMsg_MAP()
                void Hub::Go() { Post(d, P2Pmsg_LanA, r); Post(d, P2Pmsg_WebB, r); }
                """);
        assertEquals(List.of("unhandled@Hub.cpp:2"), codes(diagnose(f)));
    }

    // ---- unresolved, conflict, duplicate ---------------------------------------------------

    @Test
    void unresolvedOnlyForP2PmsgNames() {
        FileScan f = scan(ROOT_A, "Hub.cpp", """
                const P2PmsgID MSG_P2PexpCtrl = L"P2PexpumpCtrl";
                BEGIN_P2PeerMsg_MAP(Hub, P2PeerHub)
                    ON_P2PeerMsg(P2Pmsg_Missing, OnMissing)
                    ON_P2PeerMsg(MSG_P2PexpCtrl, OnCtrl)
                END_P2PeerMsg_MAP()
                """);
        List<Diagnostic> ds = diagnose(f);
        assertEquals(List.of("unresolved@Hub.cpp:3"), codes(ds));
        assertEquals(Severity.ERROR, ds.getFirst().severity());
        assertEquals(18, ds.getFirst().loc().column(), "flags the argument, not the macro");
    }

    @Test
    void conflictAndDuplicateOnlyWithinOneRoot() {
        FileScan a1 = scan(ROOT_A, "A1.h", """
                #define P2Pmsg_X L"X1"
                #define P2Pmsg_Same1 L"Same"
                """);
        FileScan a2 = scan(ROOT_A, "A2.h", """
                #define P2Pmsg_X L"X2"
                #define P2Pmsg_Same2 L"Same"
                """);
        FileScan b = scan(ROOT_B, "B.h", """
                #define P2Pmsg_Y L"Y1"
                #define P2Pmsg_Same3 L"Same"
                """);
        FileScan a3 = scan(ROOT_A, "A3.h", """
                #define P2Pmsg_Y L"Y2"
                """);
        List<Diagnostic> ds = diagnose(a1, a2, b, a3);
        assertEquals(List.of("conflict@A1.h:1", "duplicate@A1.h:2", "conflict@A2.h:1", "duplicate@A2.h:2"), codes(ds), ds.toString());
        assertTrue(ds.get(1).message().contains("P2Pmsg_Same2"), ds.get(1).message());
        assertTrue(!ds.get(1).message().contains("P2Pmsg_Same3"), "a twin in another root is deliberate: " + ds.get(1).message());
    }

    // ---- signatures ------------------------------------------------------------------------

    @Test
    void scannerRecordsSignaturesWithoutNamesOrDefaults() {
        FileScan f = scan(ROOT_A, "Hub.h", """
                class Hub : public P2PeerHub {
                    virtual msgRESULT OnA(P2PeerMsg *pMsg);
                    conRESULT OnLogin(P2PeerCon* pCon, P2PaddrSTR strThat, const void * p, P2Psize_t n = 0);
                    msgRESULT OnB(P2PeerMsg* m, P2PeerMsg** out) { return TRUE; }
                    P2PeerMsg* Make(void) const;
                    int count;
                };
                msgRESULT Hub::OnC(P2PeerMsg*) { return FALSE; }
                """);
        Map<String, String> sigs = new LinkedHashMap<>();
        for (MethodDecl m : f.methods()) sigs.put(m.className() + "::" + m.name() + (m.definition() ? " def" : ""), m.signature().text());
        assertEquals(Map.of(
                "Hub::OnA", "msgRESULT (P2PeerMsg*)",
                "Hub::OnLogin", "conRESULT (P2PeerCon*, P2PaddrSTR, const void*, P2Psize_t)",
                "Hub::OnB def", "msgRESULT (P2PeerMsg*, P2PeerMsg**)",
                "Hub::Make", "P2PeerMsg* ()",
                "Hub::OnC def", "msgRESULT (P2PeerMsg*)"), sigs);
    }

    @Test
    void signatureFiresOnAWrongHandlerAndFollowsTheBaseChain() {
        FileScan h = scan(ROOT_A, "Hub.h", """
                #define P2Pmsg_A L"A"
                #define P2Pmsg_B L"B"
                #define P2Pmsg_C L"C"
                class Base : public P2PeerHub {
                    msgRESULT OnBase(P2PeerMsg* m);
                    msgRESULT OnWrong(P2PeerMsg* m, int extra);
                };
                class Hub : public Base {
                    BOOL OnA(P2PeerMsg* m);
                    msgRESULT OnB(P2PeerMsg* m);
                    msgRESULT OnB(int);
                    void OnVoid(P2PeerMsg* m);
                    conRESULT OnLogin(P2PeerCon* c, const T_ADDR* that, const void* p, unsigned int n);
                    BOOL OnCon(P2PeerMsg* m);
                };
                """);
        FileScan cpp = scan(ROOT_A, "Hub.cpp", """
                BEGIN_P2PeerMsg_MAP(Hub, Base)
                    ON_P2PeerMsg(P2Pmsg_A, OnA)
                    ON_P2PeerMsg(P2Pmsg_B, OnB)
                    ON_P2PeerMsg(P2Pmsg_C, OnBase)
                    ON_P2PeerMsg_CATCH(P2Pmsg_A, OnWrong)
                    ON_P2PeerMsg_BCAST(P2Pmsg_B, OnB)
                    ON_P2PeerMsg(P2Pmsg_C, OnVoid)
                    ON_P2PeerMsg(P2Pmsg_C, OnNowhere)
                END_P2PeerMsg_MAP()
                BEGIN_P2PeerCon_MAP(Hub, Base)
                    ON_P2PeerCon_LOGIN(L"*", OnLogin)
                    ON_P2PeerCon(L"*", OnCon)
                END_P2PeerCon_MAP()
                """);
        List<Diagnostic> ds = diagnose(h, cpp).stream().filter(d -> d.code().equals(Diagnostics.SIGNATURE)).toList();
        assertEquals(List.of("signature@Hub.cpp:5", "signature@Hub.cpp:6", "signature@Hub.cpp:7", "signature@Hub.cpp:12"),
                codes(ds), ds.toString());
        assertTrue(ds.getFirst().message().contains("Base::OnWrong is msgRESULT (P2PeerMsg*, int)"), ds.getFirst().message());
        assertTrue(ds.get(1).message().contains("casts its handler to msgRESULT (P2PeerMsg*, P2PeerMsg**)"), ds.get(1).message());
        assertEquals(Severity.WARNING, ds.getFirst().severity());
    }

    /** MapMacros' handler types are the casts in P2PmsgMaps.h, macro for macro. */
    @Test
    void handlerTypesMatchP2PmsgMapsH() throws Exception {
        Path header = Path.of("C:\\_Dev\\_ClaudeCode\\MSCS\\Targetcore\\P2PmsgMaps.h");
        assumeTrue(Files.isRegularFile(header), "no " + header + " (SKIPPED, not passed)");
        String text = Files.readString(header, StandardCharsets.ISO_8859_1);
        Map<String, String> casts = new LinkedHashMap<>();
        Pattern define = Pattern.compile("^#define\\s+(ON_\\w+)\\s*\\(");
        Pattern cast = Pattern.compile("P2P_MEMFN_CAST<(\\w+) \\(P2P_\\w+_CALL P2PeerTarget::\\*\\)\\(([^)]*)\\)");
        String macro = null;
        for (String line : text.split("\\R")) {
            Matcher d = define.matcher(line);
            if (d.find()) macro = d.group(1);
            Matcher c = cast.matcher(line);
            if (macro != null && c.find()) {
                casts.putIfAbsent(macro, c.group(1) + " (" + c.group(2).replace(",", ", ") + ")");
                macro = null;
            }
        }
        List<String> problems = new ArrayList<>();
        int entries = 0;
        for (Spec s : MapMacros.all()) {
            if (s.role() != Role.ENTRY) continue;
            entries++;
            String want = casts.get(s.name());
            String have = MapMacros.handlerType(s.name()).map(MapMacros.HandlerType::text).orElse(null);
            if (want == null || !want.equals(have)) problems.add(s.name() + ": header " + want + ", MapMacros " + have);
        }
        assertEquals(44, entries);
        assertEquals(List.of(), problems);
    }
}
