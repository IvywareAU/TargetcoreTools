package com.ivyware.targetcore.tools.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ivyware.targetcore.tools.index.CppFileScanner;
import com.ivyware.targetcore.tools.index.Index;
import com.ivyware.targetcore.tools.index.Model.DefKind;
import com.ivyware.targetcore.tools.index.Model.IdUse;
import com.ivyware.targetcore.tools.index.Model.MessageIdDef;
import com.ivyware.targetcore.tools.index.Model.UseKind;
import com.ivyware.targetcore.tools.query.MessageInfo.RefKind;
import com.ivyware.targetcore.tools.query.MessageInfo.Reference;
import com.ivyware.targetcore.tools.query.MessageInfo.SymbolKind;
import com.ivyware.targetcore.tools.query.Payload.FieldUse;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Use classification, definitions, wire twins, payload derivation and symbols on small sources. */
class MessageInfoTest {
    static final Path ROOT = Path.of("C:\\snippets");
    static final Path HEADER = ROOT.resolve("msg.h");
    static final Path HUB = ROOT.resolve("hub.cpp");

    static final String HEADER_SRC = """
            // Credit return. (payload CreditMsg)
            #define P2Pmsg_Credit L"Credit"
            #define P2Pmsg_Hello  L"Hello"   // client -> node
            #define P2Pmsg_Hello2 L"Hello"
            #define P2Pmsg_Data   L"Data"

            // ---- Field names
            #define LANF_CORR "corr"   // u64
            // Hello
            #define LANF_VER  "ver"    // u64  protocol version
            #define LANF_NAME "name"   // str  who

            #pragma pack(push, 1)
            // P2Pmsg_Data reply payload.
            struct DataReply
            {
                uint32_t n;   // count
            };
            struct CreditMsg { uint32_t nCredits; };
            #pragma pack(pop)

            // Framework broadcast.
            static
            const P2PmsgID P2Pmsg_BCast = L"P2PmsgBCast";
            """;

    static final String HUB_SRC = """
            BEGIN_P2PeerMsg_MAP(Hub, P2PeerHub)
                ON_P2PeerMsg(P2Pmsg_Hello, OnHello)
                ON_P2PeerMsg(P2Pmsg_Data, OnAny)
                ON_P2PeerMsg(P2Pmsg_Credit, OnAny)
            END_P2PeerMsg_MAP()

            msgRESULT Hub::OnHello(P2PeerMsg* pMsg)
            {
                lan::Rec in;
                uint64_t v = in.U64Or(LANF_VER, 0);
                std::string n = in.StrOr(LANF_NAME);
                return 0;
            }

            msgRESULT Hub::OnAny(P2PeerMsg* pMsg)
            {
                lan::Rec in;
                in.U64Or(LANF_CORR, 0);
                if (id == P2Pmsg_Data) return 1;
                return pMsg->Map_MatchName(P2Pmsg_Credit) ? 1 : 0;
            }

            void Hub::Send()
            {
                lan::Rec h;
                h.U64(LANF_CORR, 1)
                 .U64(LANF_VER, 2);
                PostLan(dest, P2Pmsg_Hello, h, pri);
                posts.push_back({dest, P2Pmsg_Hello, lan::Rec().Str(LANF_NAME, s), pri});
                P2PmsgID topic = x ? P2Pmsg_Data : P2Pmsg_BCast;
                lan::Rec r = lan::Rec().U64(LANF_CORR, 3);
                Post(dest, P2Pmsg_Data, r);
            }
            """;

    static MessageInfo info;

    @BeforeAll
    static void build() {
        try (CppFileScanner s = new CppFileScanner()) {
            info = new MessageInfo(new Index(List.of(ROOT),
                    List.of(s.scan(HEADER, HEADER_SRC), s.scan(HUB, HUB_SRC)), List.of()));
        }
    }

    private static Map<UseKind, Long> kinds(String id) {
        return info.index().usesOf(id).stream().collect(Collectors.groupingBy(IdUse::kind, Collectors.counting()));
    }

    @Test
    void usesAreClassifiedBySyntax() {
        assertEquals(Map.of(UseKind.HANDLER, 1L, UseKind.SEND, 2L), kinds("P2Pmsg_Hello"));
        assertEquals(Map.of(UseKind.HANDLER, 1L, UseKind.COMPARE, 1L, UseKind.USE, 1L, UseKind.SEND, 1L), kinds("P2Pmsg_Data"));
        assertEquals(Map.of(UseKind.HANDLER, 1L, UseKind.COMPARE, 1L), kinds("P2Pmsg_Credit"), "Map_MatchName is a name test");
        assertEquals(Map.of(UseKind.USE, 1L), kinds("P2Pmsg_BCast"));
        assertEquals(0, info.index().warnings().size(), info.index().warnings().toString());
    }

    @Test
    void frameworkVariableIdsAreDefinitions() {
        List<MessageIdDef> defs = info.definitions("P2Pmsg_BCast");
        assertEquals(1, defs.size());
        MessageIdDef d = defs.getFirst();
        assertEquals(DefKind.VARIABLE, d.kind());
        assertEquals("P2PmsgBCast", d.wireLiteral());
        assertEquals(24, d.loc().line());
        assertEquals("Framework broadcast.", d.docComment());
        assertEquals(DefKind.DEFINE, info.definitions("P2Pmsg_Hello").getFirst().kind());
        assertEquals("client -> node", info.definitions("P2Pmsg_Hello").getFirst().docComment());
    }

    @Test
    void referencesIncludeWireTwins() {
        assertEquals(List.of("P2Pmsg_Hello2"), info.wireTwins("P2Pmsg_Hello"));
        List<Reference> refs = info.references("P2Pmsg_Hello", true);
        assertEquals(5, refs.size(), refs.toString()); // 2 defs + handler + 2 sends
        Reference twin = refs.stream().filter(Reference::sameWire).findFirst().orElseThrow();
        assertEquals("P2Pmsg_Hello2", twin.name());
        assertEquals(RefKind.DEFINITION, twin.kind());
        assertEquals(3, info.references("P2Pmsg_Hello", false).size());
    }

    @Test
    void structsAreLinkedFromEitherComment() {
        Payload credit = info.payload("P2Pmsg_Credit");
        assertEquals(List.of("CreditMsg"), credit.structs().stream().map(s -> s.struct().name()).toList());
        assertFalse(credit.structs().getFirst().reply());
        assertTrue(credit.structs().getFirst().struct().packed());

        Payload data = info.payload("P2Pmsg_Data");
        assertEquals(List.of("DataReply"), data.structs().stream().map(s -> s.struct().name()).toList());
        assertTrue(data.structs().getFirst().reply());
        assertEquals("count", data.structs().getFirst().struct().fields().getFirst().comment());
    }

    @Test
    void recordFieldsAreDerivedFromSendersAndHandlers() {
        Payload hello = info.payload("P2Pmsg_Hello");
        assertEquals(2, hello.sendSites());
        assertEquals(2, hello.sendSitesWithFields());
        assertEquals(List.of("LANF_CORR", "LANF_VER", "LANF_NAME"), hello.sent().stream().map(FieldUse::constName).toList());
        FieldUse ver = hello.sent().get(1);
        assertEquals("ver", ver.wireName());
        assertEquals("u64", ver.type());
        assertEquals("protocol version", ver.description());
        assertEquals(List.of("LANF_VER", "LANF_NAME"), hello.read().stream().map(FieldUse::constName).toList());
        assertTrue(hello.read().stream().noneMatch(FieldUse::mayOnly));
        assertEquals(List.of("Hello"), hello.groupComments());
        assertEquals(List.of(), hello.sharedHandlers());

        Payload data = info.payload("P2Pmsg_Data");
        assertEquals(List.of("LANF_CORR"), data.sent().stream().map(FieldUse::constName).toList(),
                "a temporary chain is followed to the variable it initializes");
        assertEquals(List.of("LANF_CORR"), data.read().stream().map(FieldUse::constName).toList());
        assertTrue(data.read().getFirst().mayOnly(), "OnAny serves two messages");
        assertEquals(List.of("Hub::OnAny (2 messages)"), data.sharedHandlers());
    }

    @Test
    void onlyMessageIdsAnswer() {
        // Line 28: `    PostLan(dest, P2Pmsg_Hello, h, pri);`
        assertEquals("P2Pmsg_Hello", info.symbolAt(HUB, 28, 19).orElseThrow());
        assertEquals("P2Pmsg_Hello", info.symbolAt(HUB, 28, 30).orElseThrow(), "end of the identifier");
        assertTrue(info.symbolAt(HUB, 28, 6).isEmpty(), "PostLan is not a message");
        assertTrue(info.symbolAt(HUB, 28, 33).isEmpty(), "h is not a message");
        assertEquals("P2Pmsg_Hello", info.symbolAt(HEADER, 3, 10).orElseThrow(), "the definition itself");
        String hover = info.hover("P2Pmsg_Hello");
        assertTrue(hover.contains("wire `\"Hello\"`"), hover);
        assertTrue(hover.contains("Fields sent"), hover);
        assertTrue(hover.contains("`Hub::OnHello`"), hover);
        assertTrue(hover.contains("P2Pmsg_Hello2"), hover);
    }

    @Test
    void symbolSearchFindsMessagesAndHubs() {
        var hits = info.symbols("hell", 100);
        assertEquals(List.of("P2Pmsg_Hello", "P2Pmsg_Hello2"), hits.stream().map(MessageInfo.Symbol::name).toList());
        var hubs = info.symbols("hub", 100);
        assertEquals(1, hubs.size());
        assertEquals(SymbolKind.HUB, hubs.getFirst().kind());
        assertEquals(List.of("P2Pmsg_BCast"), info.symbols("P2PmsgBCast", 100).stream().map(MessageInfo.Symbol::name).toList(),
                "the wire literal matches too");
    }
}
