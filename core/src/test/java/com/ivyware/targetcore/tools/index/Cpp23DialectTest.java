package com.ivyware.targetcore.tools.index;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ivyware.targetcore.tools.index.Index.TypeSite;
import com.ivyware.targetcore.tools.index.Model.Dialect;
import com.ivyware.targetcore.tools.index.Model.FileScan;
import com.ivyware.targetcore.tools.index.Model.TypeForm;
import com.ivyware.targetcore.tools.query.Editing;
import com.ivyware.targetcore.tools.query.MessageInfo;
import com.ivyware.targetcore.tools.query.MessageInfo.RefKind;
import com.ivyware.targetcore.tools.query.MessageInfo.Reference;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** C++23 dialect (PLAN-CPP23.md N1) on small snippets: detection, patterns, cross-dialect symbols. */
class Cpp23DialectTest {
    static final Path ROOT = Path.of("C:\\snippets23");
    static CppFileScanner scanner;

    @BeforeAll
    static void open() {
        scanner = new CppFileScanner();
    }

    @AfterAll
    static void close() {
        scanner.close();
    }

    static FileScan scan(String rel, String src) {
        return scanner.scan(ROOT.resolve(rel), src);
    }

    static Index index(FileScan... scans) {
        return new Index(List.of(ROOT), List.of(scans), List.of());
    }

    static List<TypeSite> sites(Index idx, String file) {
        return idx.typeSitesIn(ROOT.resolve(file));
    }

    static final String MSG_HPP = """
            #pragma once
            #include <string_view>
            namespace app {
            namespace msg {
            inline constexpr std::string_view a = "AppA";  // first
            inline constexpr std::string_view b = "AppB";
            inline constexpr std::string_view x = "WebX";
            std::string_view not_constexpr = "Nope";
            }  // namespace msg
            namespace env_field {
            inline constexpr std::string_view origin = "env/origin";
            }
            }
            """;

    // ---- dialect detection ----------------------------------------------------------------

    @Test
    void dialectFollowsIncludesDirectlyThroughHeadersAndFromAnIncludeFolder() {
        Index idx = index(
                scan("src/hub/calc_hub.hpp", "#include \"targetcore/rt.hpp\"\nstruct calc_hub {};\n"),
                scan("src/hub/hubs.hpp", "#include \"hub/calc_hub.hpp\"\n"),           // src-relative
                scan("src/hub/hubs.cpp", "#include \"hub/hubs.hpp\"\n"),
                scan("src/direct.cpp", "#include <targetcore/rt.hpp>\n"),
                scan("src/plain.cpp", "#include <string>\n#include \"util.hpp\"\n"),
                scan("src/util.hpp", "int util();\n"),
                scan("legacy/Hub.cpp", "#include \"P2PeerHub.h\"\n"),
                scan("legacy/Uses.cpp", "#include \"Hub.h\"\n"),
                scan("legacy/Hub.h", "#include \"..\\\\Targetcore\\\\P2PeerHub.h\"\n"),
                scan("mixed.cpp", "#include \"targetcore/rt.hpp\"\n#include \"P2PeerHub.h\"\n"));
        assertAll(
                () -> assertEquals(Dialect.CPP23, idx.dialectOf(ROOT.resolve("src/hub/calc_hub.hpp"))),
                () -> assertEquals(Dialect.CPP23, idx.dialectOf(ROOT.resolve("src/hub/hubs.hpp"))),
                () -> assertEquals(Dialect.CPP23, idx.dialectOf(ROOT.resolve("src/hub/hubs.cpp")), "two headers deep"),
                () -> assertEquals(Dialect.CPP23, idx.dialectOf(ROOT.resolve("src/direct.cpp"))),
                () -> assertEquals(Dialect.NONE, idx.dialectOf(ROOT.resolve("src/plain.cpp"))),
                () -> assertEquals(Dialect.LEGACY, idx.dialectOf(ROOT.resolve("legacy/Hub.cpp"))),
                () -> assertEquals(Dialect.LEGACY, idx.dialectOf(ROOT.resolve("legacy/Uses.cpp")), "backslash path"),
                () -> assertEquals(Dialect.BOTH, idx.dialectOf(ROOT.resolve("mixed.cpp"))));
    }

    @Test
    void aRelativeIncludeWithDotDotCarriesTheDialectAndOtherRootsDoNot() {
        Path other = Path.of("C:\\elsewhere");
        FileScan hub = scan("src/hub/hubs.hpp", "#include <targetcore/rt.hpp>\n");
        FileScan app = scan("src/app/a.cpp", "#include \"../hub/hubs.hpp\"\n");
        // A header of the same name in another root, and a file there that includes it by name.
        FileScan otherHub = scanner.scan(other.resolve("hub/hubs.hpp"), "int x;\n");
        FileScan otherUser = scanner.scan(other.resolve("b.cpp"), "#include \"hub/hubs.hpp\"\n");
        FileScan plain = scan("src/c.cpp", "#include \"hub/hubs.hpp\"\n"); // same root: project include folder
        Index idx = new Index(List.of(ROOT, other), List.of(hub, app, otherHub, otherUser, plain), List.of());
        assertAll(
                () -> assertEquals(Dialect.CPP23, idx.dialectOf(ROOT.resolve("src/app/a.cpp")), "../hub/hubs.hpp"),
                () -> assertEquals(Dialect.CPP23, idx.dialectOf(ROOT.resolve("src/c.cpp")), "hub/hubs.hpp in the same root"),
                () -> assertEquals(Dialect.NONE, idx.dialectOf(other.resolve("b.cpp")), "its own hub/hubs.hpp, not ROOT's"));
    }

    @Test
    void topicPatternsCountOnlyInCpp23FilesButConstantsCountEverywhere() {
        String body = "void h::handle(const message& m) { if (m.topic == \"key\") {} send(d, \"mem\", p); "
                + "if (m.topic != topic_) return; if (t == msg::a) {} }\n";
        Index idx = index(scan("msg.hpp", MSG_HPP),
                scan("c23.cpp", "#include \"targetcore/rt.hpp\"\n" + body),
                scan("none.cpp", "#include \"msg.hpp\"\n" + body));
        assertEquals(List.of("COMPARE LITERAL key", "SEND LITERAL mem", "COMPARE DYNAMIC topic_", "COMPARE CONSTANT msg::a"),
                describe(sites(idx, "c23.cpp")));
        assertEquals(List.of("COMPARE CONSTANT msg::a"), describe(sites(idx, "none.cpp")),
                "a file that is neither C++23 nor legacy keeps only msg:: constants");
    }

    @Test
    void makeFrameSendsItsThirdArgument() {
        // Calculator's calc_tree.cpp: make_frame(src, dst, topic, payload). "shell" is the source
        // address, not a type, and stays a literal argument (dropped: nothing compares it).
        Index idx = index(scan("tree.cpp", "#include \"targetcore/rt.hpp\"\n"
                + "void t::press(){ auto f = make_frame(\"shell\", a, \"press\", \"\"); }\n"
                + "void h::handle(const message& m) { if (m.topic == \"press\") {} if (m.topic == \"shell\") {} }\n"));
        assertEquals(List.of("USE LITERAL shell", "SEND LITERAL press", "COMPARE LITERAL press", "COMPARE LITERAL shell"),
                describe(sites(idx, "tree.cpp")));
    }

    // ---- constants ------------------------------------------------------------------------

    @Test
    void constantsAreInlineConstexprStringViewsInANamespaceNamedMsg() {
        Index idx = index(scan("msg.hpp", MSG_HPP));
        assertEquals(List.of("app::msg::a=AppA", "app::msg::b=AppB", "app::msg::x=WebX"),
                idx.typeConstants().stream().map(c -> c.qualifiedName() + "=" + c.wire()).toList());
        assertEquals("first", idx.typeConstantsNamed("msg::a").getFirst().docComment());
        assertEquals("AppB", idx.wireOf("msg::b"));
    }

    // ---- comparisons and sends ------------------------------------------------------------

    @Test
    void comparisonsInEitherOperandOrderAndInsideCallArguments() {
        Index idx = index(scan("msg.hpp", MSG_HPP), scan("h.cpp", """
                #include "targetcore/rt.hpp"
                void hub::on_web(std::string_view type) {
                    if (msg::a == type) {}
                    if (type != msg::b) return;
                    bridge_out(root, type == msg::x);
                    if (("key") == m.topic) {}
                }
                """));
        List<TypeSite> s = sites(idx, "h.cpp");
        assertEquals(List.of("COMPARE CONSTANT msg::a", "COMPARE CONSTANT msg::b", "COMPARE CONSTANT msg::x", "COMPARE LITERAL key"),
                describe(s));
        assertEquals(List.of("==", "!=", "==", "=="), s.stream().map(x -> x.use().op()).toList());
        assertEquals(List.of("type", "type", "type", "m.topic"), s.stream().map(x -> x.use().subject()).toList());
        assertTrue(s.stream().allMatch(x -> "hub::on_web".equals(x.use().function())));
    }

    @Test
    void sendSitesAreConstantsPassedAsArgumentsIncludingBothBranchesOfATernary() {
        Index idx = index(scan("msg.hpp", MSG_HPP), scan("s.cpp", """
                #include "targetcore/rt.hpp"
                void hub::go(bool r) {
                    auto m = new_message(r ? msg::a : app::msg::b, 3);
                    relay(root, msg::x);
                    auto keep = msg::a;
                }
                """));
        List<TypeSite> s = sites(idx, "s.cpp");
        assertEquals(List.of("SEND CONSTANT msg::a", "SEND CONSTANT msg::b", "SEND CONSTANT msg::x", "USE CONSTANT msg::a"),
                describe(s));
        assertEquals("app::msg::b", s.get(1).use().text(), "the text as written, for editor ranges");
    }

    @Test
    void literalComparisonsOnlyCountAgainstADispatchSubject() {
        // web_view.cpp compares a JSON "type" against u"tree.snapshot": not a message type.
        Index idx = index(scan("msg.hpp", MSG_HPP), scan("v.cpp", """
                #include "targetcore/rt.hpp"
                void view::on_feed(const json& env) {
                    const std::u16string type = env.string_at(u"type");
                    if (type == u"snapshot.request") {}
                    if (type == u"tree.snapshot") {}
                }
                void view::on_web(std::string_view type) {
                    if (type == msg::a) {}
                    else if (type == "AppLit") {}
                    else if (type != other_) {}
                    if (count == 3) {}
                }
                """));
        assertEquals(List.of("COMPARE CONSTANT msg::a", "COMPARE LITERAL AppLit", "COMPARE DYNAMIC other_"),
                describe(sites(idx, "v.cpp")));
        assertEquals(List.of("other_"), idx.dynamicComparisons().stream().map(x -> x.use().text()).toList());
    }

    @Test
    void unknownMsgReferencesAreReportedNotDropped() {
        Index idx = index(scan("msg.hpp", MSG_HPP),
                scan("u.cpp", "#include \"targetcore/rt.hpp\"\nvoid f(std::string_view t) { if (t == msg::nope) {} }\n"));
        assertEquals(List.of("msg::nope"), idx.unresolvedTypeRefs().stream().map(x -> x.use().ref()).toList());
    }

    // ---- one symbol per wire name, across dialects ----------------------------------------

    @Test
    void constantLiteralAndLegacyIdAreOneSymbol() {
        FileScan legacyH = scan("legacy/WebMsg.h", "#define P2Pmsg_WebX L\"WebX\"  // legacy doc\n");
        FileScan legacyCpp = scan("legacy/Hub.cpp", "#include \"P2PeerHub.h\"\nvoid H::F() { PostWeb(d, P2Pmsg_WebX, r); }\n");
        FileScan msg = scan("msg.hpp", MSG_HPP);
        String line2 = "void hub::on_web(std::string_view type) { if (type == msg::x) {} }";
        String line3 = "void hub::handle(const message& m) { if (m.topic == \"WebX\") {} relay(r, msg::x); }";
        FileScan hub = scan("h.cpp", "#include \"targetcore/rt.hpp\"\n" + line2 + "\n" + line3 + "\n");
        MessageInfo info = new MessageInfo(index(legacyH, legacyCpp, msg, hub));
        Path h = ROOT.resolve("h.cpp");

        assertEquals("msg::x", info.symbolAt(h, 2, col(line2, "msg::x") + 4).orElseThrow(), "on 'msg::x'");
        assertEquals("\"WebX\"", info.symbolAt(h, 3, col(line3, "\"WebX\"") + 1).orElseThrow(), "on the literal");
        assertEquals("msg::x", info.symbolAt(h, 3, col(line3, "msg::x")).orElseThrow(), "the send site");
        assertTrue(info.symbolAt(h, 2, col(line2, "type ==")).isEmpty(), "'type' is not a message");
        assertEquals("msg::x", info.symbolAt(ROOT.resolve("msg.hpp"), 7, col(MSG_HPP.lines().toList().get(6), "x =")).orElseThrow(),
                "the constant itself");

        assertEquals(List.of("x"), info.definitionSites("msg::x").stream().map(Reference::name).toList());
        assertEquals(List.of("x", "P2Pmsg_WebX"), info.definitionSites("\"WebX\"").stream().map(Reference::name).toList(),
                "a literal leads to the constant, then the legacy ID");

        List<Reference> refs = info.references("msg::x", true);
        assertEquals(List.of("h.cpp:2 COMPARE msg::x", "h.cpp:3 COMPARE \"WebX\"", "h.cpp:3 SEND msg::x",
                        "Hub.cpp:2 SEND P2Pmsg_WebX", "WebMsg.h:1 DEFINITION P2Pmsg_WebX", "msg.hpp:7 DEFINITION x"),
                refs.stream().map(r -> r.loc().file().getFileName() + ":" + r.loc().line() + " " + r.kind() + " " + r.name()).toList());
        assertEquals(refs.stream().map(Reference::loc).toList(), info.references("P2Pmsg_WebX", true).stream().map(Reference::loc).toList(),
                "the legacy ID sees the same sites");
        assertEquals(refs.stream().map(Reference::loc).toList(), info.references("\"WebX\"", true).stream().map(Reference::loc).toList());
        assertTrue(refs.stream().filter(r -> r.kind() == RefKind.DEFINITION).count() == 2);

        String hover = info.hover("msg::x");
        assertTrue(hover.contains("wire `\"WebX\"`"), hover);
        assertTrue(hover.contains("**Legacy counterpart**") && hover.contains("`P2Pmsg_WebX`"), hover);
        assertTrue(hover.contains("`hub::on_web`: `type == msg::x`"), hover);
        String legacyHover = info.hover("P2Pmsg_WebX");
        assertTrue(legacyHover.contains("**C++23 line**: `app::msg::x`"), legacyHover);

        assertThrows(IllegalArgumentException.class, () -> new Editing(info).rename("msg::x", "P2Pmsg_WebY"));
    }

    @Test
    void literalTopicsDynamicComparisonsAndHubsInHoverAndSymbols() {
        MessageInfo info = new MessageInfo(index(scan("hubs.cpp", """
                #include "targetcore/rt.hpp"
                void alu_hub::handle(const message& m) {
                    if (m.topic == "key") {}
                    else if (m.topic == "boot") {}
                }
                void leaf_hub::handle(const message& m) {
                    if (m.topic != topic_) return;
                }
                void key_hub::handle(const message& m) {
                    if (m.topic == "press") (void)send(alu_, "key", sym_);
                }
                """)));
        String hover = info.hover("\"key\"");
        assertTrue(hover.contains("Literal type"), hover);
        assertTrue(hover.contains("**Compared in (1)**") && hover.contains("**Sent from (1)**"), hover);
        assertTrue(hover.contains("`leaf_hub::handle`: `m.topic != topic_`"), "dynamic comparison listed: " + hover);
        assertTrue(hover.contains("No legacy counterpart"), hover);

        var symbols = info.symbols("", 100);
        assertEquals(List.of("\"boot\"", "\"key\"", "\"press\""), symbols.stream()
                .filter(s -> s.kind() == MessageInfo.SymbolKind.MESSAGE).map(MessageInfo.Symbol::name).toList());
        assertEquals(List.of("alu_hub", "key_hub", "leaf_hub"), symbols.stream()
                .filter(s -> s.kind() == MessageInfo.SymbolKind.HUB).map(MessageInfo.Symbol::name).toList());
        assertFalse(info.isKnown("\"topic_\""));
    }

    /** 1-based column of {@code word} in {@code line}. */
    static int col(String line, String word) {
        int i = line.indexOf(word);
        assertTrue(i >= 0, word + " not in " + line);
        return i + 1;
    }

    static List<String> describe(List<TypeSite> sites) {
        return sites.stream().map(x -> x.use().kind() + " " + x.use().form() + " "
                + (x.use().form() == TypeForm.CONSTANT ? x.use().ref() : x.use().form() == TypeForm.LITERAL ? x.wire() : x.use().text())).toList();
    }
}
