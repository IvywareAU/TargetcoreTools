package com.ivyware.targetcore.tools.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ivyware.targetcore.tools.debug.DebugModel.HubStat;
import com.ivyware.targetcore.tools.debug.DebugModel.Snapshot;
import com.ivyware.targetcore.tools.debug.DebugModel.Traffic;
import com.ivyware.targetcore.tools.index.Indexer;
import com.ivyware.targetcore.tools.live.LiveStats;
import com.ivyware.targetcore.tools.query.Editing.Completion;
import com.ivyware.targetcore.tools.query.Editing.Edit;
import com.ivyware.targetcore.tools.query.Editing.Lens;
import com.ivyware.targetcore.tools.query.Editing.RenameResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Completion, rename, lenses and the live answers, over a small project on disk. */
class EditingTest {
    @TempDir
    static Path dir;
    static Path root;
    static MessageInfo info;
    static Editing editing;

    static final String HEADER = """
            // Lan vocabulary
            #define P2Pmsg_LanHello   L"LanHello"   // client -> node
            #define P2Pmsg_LanBye     L"LanBye"
            #define P2Pmsg_WebData    L"WebData"
            """;
    static final String HUB = """
            #include "LanMsg.h"
            BEGIN_P2PeerMsg_MAP(LanHub, P2PeerHub)
                ON_P2PeerMsg(P2Pmsg_LanHello, OnHello)
                ON_P2PeerMsg_CATCH(P2Pmsg_LanBye, OnHello)
                ON_P2PeerMsg(P2Pmsg_LanBye, OnBye)
            END_P2PeerMsg_MAP()

            msgRESULT LanHub::OnHello(P2PeerMsg* pMsg)
            {
                Post(dest, P2Pmsg_LanBye, r);
                return TRUE;
            }

            msgRESULT LanHub::OnBye(P2PeerMsg* pMsg) { return TRUE; }

            void LanHub::Start()
            {
                Post(dest, P2Pmsg_LanHello, r);
                Post(dest, P2Pmsg_LanHello, r2);
            }
            """;
    static final String TEST = """
            // a test the indexer skips: P2Pmsg_LanHello still has to be renamed here
            TEST(Lan, Hello) { Post(d, P2Pmsg_LanHello, r); auto x = P2Pmsg_LanHelloAck; }
            """;

    @BeforeAll
    static void build() throws Exception {
        root = dir.resolve("Lan");
        Files.createDirectories(root.resolve("test"));
        Files.createDirectories(root.resolve("build"));
        Files.writeString(root.resolve("LanMsg.h"), HEADER);
        Files.writeString(root.resolve("LanHub.cpp"), HUB);
        Files.writeString(root.resolve("test").resolve("LanTest.cpp"), TEST);
        Files.writeString(root.resolve("build").resolve("gen.cpp"), "auto y = P2Pmsg_LanHello;\n");
        info = new MessageInfo(new Indexer().index(root));
        editing = new Editing(info);
    }

    private static Path hub() {
        return root.resolve("LanHub.cpp").toAbsolutePath().normalize();
    }

    @Test
    void completionAnswersOnlyForMessageIds() {
        List<String> ids = editing.completions("    Post(dest, P2Pmsg_Lan", 26).stream().map(Completion::id).toList();
        assertEquals(List.of("P2Pmsg_LanBye", "P2Pmsg_LanHello"), ids);
        Completion hello = editing.completions("    Post(dest, P2Pmsg_LanH", 27).getFirst();
        assertEquals("\"LanHello\" · 1 handler", hello.detail());
        assertEquals("Lan vocabulary\nclient -> node", hello.documentation(), "the ID's doc comment, as in hover");
        assertEquals(16, hello.replaceFromColumn(), "replaces the typed word");
        assertEquals(List.of(), editing.completions("    Post(dest, Lan", 19), "other words are clangd's");
        assertEquals(List.of(), editing.completions("    int P2P", 12), "P2P alone is not enough");
        // Inside a map entry's first argument any part of the name matches.
        List<String> inEntry = editing.completions("    ON_P2PeerMsg(Hel", 21).stream().map(Completion::id).toList();
        assertEquals(List.of("P2Pmsg_LanHello"), inEntry);
        assertEquals(3, editing.completions("    ON_P2PeerMsg(", 18).size());
    }

    @Test
    void renameCoversDefinitionUsesAndTestFoldersButNotBuildOutput() {
        RenameResult r = editing.rename("P2Pmsg_LanHello", "P2Pmsg_LanGreet");
        List<String> sites = new ArrayList<>();
        r.edits().forEach((f, es) -> es.forEach(e -> sites.add(root.relativize(f) + ":" + e.loc().line() + ":" + e.loc().column())));
        assertEquals(List.of("LanHub.cpp:18:16", "LanHub.cpp:19:16", "LanHub.cpp:3:18", "LanMsg.h:2:9", "test\\LanTest.cpp:2:28"),
                sites.stream().sorted().toList(), "not the comment in LanTest.cpp, not build/");
        for (List<Edit> es : r.edits().values()) {
            for (Edit e : es) {
                assertEquals("P2Pmsg_LanHello".length(), e.length());
                assertEquals("P2Pmsg_LanGreet", e.newText());
            }
        }
        assertEquals(List.of("1 more in test/ or examples/ folders, which the index skips"), r.notes());
    }

    @Test
    void renameRejectsUnusableNames() {
        assertThrows(IllegalArgumentException.class, () -> editing.rename("P2Pmsg_LanHello", "P2Pmsg_LanBye"));
        assertThrows(IllegalArgumentException.class, () -> editing.rename("P2Pmsg_LanHello", "LanGreet"));
        assertThrows(IllegalArgumentException.class, () -> editing.rename("P2Pmsg_LanHello", "P2Pmsg Lan"));
        assertThrows(IllegalArgumentException.class, () -> editing.rename("P2Pmsg_Nope", "P2Pmsg_Yes"));
    }

    @Test
    void lensesSitOnHandlerDefinitions() {
        List<String> lenses = editing.lenses(hub(), null).stream().map(l -> l.loc().line() + " " + l.title()).toList();
        assertEquals(List.of(
                "8 P2Pmsg_LanHello: 2 senders, 1 handler",
                "8 P2Pmsg_LanBye (catch): 1 sender, 2 handlers",
                "14 P2Pmsg_LanBye: 1 sender, 2 handlers"), lenses);
        assertEquals(List.of(), editing.lenses(root.resolve("LanMsg.h").toAbsolutePath().normalize(), null));
    }

    @Test
    void liveFiguresAppearInLensesHoverAndHints() {
        AtomicLong now = new AtomicLong(100_000);
        LiveStats live = new LiveStats(now::get);
        assertEquals(List.of(), editing.sendHints(hub(), live), "nothing seen yet");
        assertTrue(editing.liveHover("P2Pmsg_LanHello", live, "LanNode.exe, pid 7").contains("Not seen since attaching."));
        for (int i = 0; i < 4; i++) {
            live.onTraffic(traffic(i, "Lan.Hub", "route", "LanHello"));
            live.onTraffic(traffic(i, "Lan.Node", "dispatch", "LanHello"));
            now.addAndGet(1000);
        }
        live.onTraffic(traffic(9, "Lan.Other", "inline", "LanHello"));
        live.onPumps(new Snapshot(List.of(new HubStat(1, "Lan.Node", 3, 10, 0, 4)), List.of()));
        now.addAndGet(2000);

        String hover = editing.liveHover("P2Pmsg_LanHello", live, "LanNode.exe, pid 7");
        assertTrue(hover.contains("**Live** (LanNode.exe, pid 7)"), hover);
        assertTrue(hover.contains("Seen 5, last 2 s ago, 0.5/s over the last 10 s"), hover);
        assertTrue(hover.contains("- dispatched at `Lan.Node`, queue depth 3"), hover);
        assertTrue(hover.contains("- dispatched at `Lan.Node`, queue depth 3, 4 times\n"), "deliveries per hub: " + hover);
        assertTrue(hover.contains("- dispatched at `Lan.Other`, 1 time\n"), hover);

        List<Lens> lenses = editing.lenses(hub(), live);
        assertEquals("P2Pmsg_LanHello: 2 senders, 1 handler · 5 seen, 0.5/s", lenses.getFirst().title());
        assertEquals("P2Pmsg_LanBye (catch): 1 sender, 2 handlers", lenses.get(1).title(), "not seen: no live part");

        List<String> hints = editing.sendHints(hub(), live).stream()
                .map(h -> h.loc().line() + ":" + h.loc().column() + " " + h.label()).toList();
        assertEquals(List.of("18:31 → Lan.Node, Lan.Other", "19:31 → Lan.Node, Lan.Other"), hints);

        now.addAndGet(60_000);
        assertTrue(editing.liveHover("P2Pmsg_LanHello", live, "x").contains("last 1 min ago, 0.0/s"));
    }

    private static Traffic traffic(long seq, String hub, String action, String topic) {
        return new Traffic(seq, hub, action, "Lan.Client", hub, topic, List.of(), "", "");
    }
}
