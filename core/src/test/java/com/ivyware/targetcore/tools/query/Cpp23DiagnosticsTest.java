package com.ivyware.targetcore.tools.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ivyware.targetcore.tools.index.CppFileScanner;
import com.ivyware.targetcore.tools.index.Index;
import com.ivyware.targetcore.tools.index.Model.FileScan;
import com.ivyware.targetcore.tools.query.Diagnostics.Diagnostic;
import com.ivyware.targetcore.tools.query.Diagnostics.Severity;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * PLAN-CPP23.md N2 message rules on snippets: each rule fires on the defect it names and stays
 * silent on the look-alikes the corpus has (the corpus itself is LspCpp23DiagnosticsGateTest's).
 */
class Cpp23DiagnosticsTest {
    static final Path ROOT = Path.of("C:\\snippets23");
    static final Path LEGACY = Path.of("C:\\snippetsLegacy");
    static CppFileScanner scanner;

    @BeforeAll
    static void open() {
        scanner = new CppFileScanner();
    }

    @AfterAll
    static void close() {
        scanner.close();
    }

    static final String MSG_HPP = """
            #pragma once
            #include <string_view>
            namespace app::msg {
            inline constexpr std::string_view a = "AppA";
            inline constexpr std::string_view b = "AppB";
            inline constexpr std::string_view later = "AppLater";
            }
            """;

    static FileScan scan(Path root, String rel, String src) {
        return scanner.scan(root.resolve(rel), src);
    }

    static FileScan hub(String body) {
        return scan(ROOT, "hub.cpp", "#include <targetcore/rt.hpp>\n#include \"msg.hpp\"\n" + body);
    }

    static List<Diagnostic> diagnose(FileScan... scans) {
        List<Path> roots = List.of(scans).stream().anyMatch(s -> s.file().startsWith(LEGACY))
                ? List.of(ROOT, LEGACY) : List.of(ROOT);
        return Diagnostics.compute(new Index(roots, List.of(scans), List.of()));
    }

    static List<String> codes(List<Diagnostic> d) {
        return d.stream().map(x -> x.loc().file().getFileName() + ":" + x.loc().line() + " " + x.code()).toList();
    }

    // ---- literal-constant ----------------------------------------------------------------

    @Test
    void aTopicLiteralSpellingAConstantIsAWarningOnlyAtComparisonsAndSends() {
        List<Diagnostic> d = diagnose(scan(ROOT, "msg.hpp", MSG_HPP), hub("""
                using namespace app;
                void h::on_message(const message& m) {
                    if (m.topic == "AppA") return;                 // 4: compare spells msg::a
                    send(dst, "AppB", payload);                    // 5: send spells msg::b
                    if (m.topic == msg::a) send(dst, msg::b, p);   // uses the constants
                    log("AppA");                                   // other string: silent
                    std::string key = "AppB";                      // other string: silent
                    if (m.topic == "other") return;
                }
                void s() { send(dst, msg::a, p); send(dst, "other", p); }
                """));
        List<Diagnostic> lc = d.stream().filter(x -> x.code().equals(Diagnostics.LITERAL_CONSTANT)).toList();
        assertEquals(List.of("hub.cpp:5 literal-constant", "hub.cpp:6 literal-constant"), codes(lc));
        assertTrue(lc.stream().allMatch(x -> x.severity() == Severity.WARNING));
        assertTrue(lc.getFirst().message().contains("app::msg::a"), lc.getFirst().message());
        assertEquals("\"AppA\"".length(), lc.getFirst().length());
    }

    @Test
    void literalsInALegacyFileAreNotTopicLiterals() {
        List<Diagnostic> d = diagnose(scan(ROOT, "msg.hpp", MSG_HPP),
                scan(ROOT, "old.cpp", "#include \"P2PeerHub.h\"\nvoid f(){ if (m.topic == \"AppA\") send(d, \"AppB\", p); }\n"));
        assertEquals(List.of(), codes(d.stream().filter(x -> x.code().equals(Diagnostics.LITERAL_CONSTANT)).toList()));
    }

    // ---- uncompared / unsent ---------------------------------------------------------------

    @Test
    void aConstantSentButNeverComparedIsInformationOnTheConstant() {
        List<Diagnostic> d = diagnose(scan(ROOT, "msg.hpp", MSG_HPP), hub("""
                void h::on_message(const envelope& e) {
                    if (type == app::msg::a) send(dst, app::msg::b, p);
                }
                void s() { send(dst, app::msg::a, p); }
                """));
        assertEquals(List.of("msg.hpp:5 uncompared"), codes(d));
        assertEquals(Severity.INFORMATION, d.getFirst().severity());
        assertTrue(d.getFirst().message().startsWith("msg::b is sent (1 site)"), d.getFirst().message());
    }

    @Test
    void aConstantComparedButNeverSentIsInformationUnlessItHasAnotherUse() {
        String compareOnly = """
                void h::on_message(const envelope& e) {
                    if (type == app::msg::a) return;
                    if (type != app::msg::b) return;
                }
                """;
        assertEquals(List.of("msg.hpp:4 unsent", "msg.hpp:5 unsent"),
                codes(diagnose(scan(ROOT, "msg.hpp", MSG_HPP), hub(compareOnly))));
        // Stored or passed on in a way the index can't call a send: silent.
        assertEquals(List.of("msg.hpp:5 unsent"), codes(diagnose(scan(ROOT, "msg.hpp", MSG_HPP),
                hub(compareOnly + "auto t = app::msg::a;\n"))));
    }

    @Test
    void aTypeNeitherSentNorComparedIsSilent() {
        // msg::later stands for tools/web's msg::wt_datagram, declared for later use.
        List<Diagnostic> d = diagnose(scan(ROOT, "msg.hpp", MSG_HPP),
                hub("void f(){ if (type == app::msg::a) send(dst, app::msg::a, p); }\n"));
        assertEquals(List.of(), codes(d)); // msg::b and msg::later: neither sent nor compared
    }

    @Test
    void aLiteralTopicSentThroughAnotherCallCountsAsAPossibleSend() {
        // Calculator: "press" is compared in hubs.cpp and built by make_frame in calc_tree.cpp.
        String compares = "void k::handle(const message& m){ if (m.topic == \"press\") return; }\n";
        assertEquals(List.of("hub.cpp:3 unsent"), codes(diagnose(hub(compares))));
        assertEquals(List.of(), codes(diagnose(hub(compares),
                scan(ROOT, "tree.cpp", "#include <targetcore/rt.hpp>\nvoid f(){ auto fr = make_frame(\"shell\", a, \"press\", \"\"); }\n"))));
    }

    @Test
    void aDynamicComparisonInTheRootMayReceiveAnySentType() {
        // Calculator: "seg" is sent to leaf hubs whose handle() tests m.topic != topic_.
        String sends = "void d::show(){ send(seg, \"seg\", \"1\"); }\n";
        assertEquals(List.of("hub.cpp:3 uncompared"), codes(diagnose(hub(sends))));
        assertEquals(List.of(), codes(diagnose(hub(sends + "void leaf::handle(const message& m){ if (m.topic != topic_) return; }\n"))));
    }

    @Test
    void theOtherLineCountsAsSenderAndReceiver() {
        String legacyHub = """
                #include "P2PeerHub.h"
                #define P2Pmsg_AppB L"AppB"
                #define P2Pmsg_Old L"Old"
                BEGIN_P2PeerMsg_MAP(Hub, P2PeerHub)
                    ON_P2PeerMsg(P2Pmsg_AppB, OnB)
                END_P2PeerMsg_MAP()
                void Hub::Go() { Post(new P2PeerMsg(P2Pmsg_Old)); }
                """;
        String cpp23 = """
                void h::on_message(const envelope& e) {
                    if (type == app::msg::a) send(dst, app::msg::b, p);
                    if (m.topic == "Old") return;
                }
                void s() { send(dst, app::msg::a, p); }
                """;
        // msg::b is handled by the legacy map; legacy P2Pmsg_Old is compared by the C++23 hub.
        List<Diagnostic> d = diagnose(scan(ROOT, "msg.hpp", MSG_HPP), hub(cpp23), scan(LEGACY, "Hub.cpp", legacyHub));
        assertEquals(List.of(), codes(d.stream().filter(x -> !x.code().equals(Diagnostics.SIGNATURE)).toList()));
    }
}
