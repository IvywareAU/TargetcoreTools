package com.ivyware.targetcore.tools.debug;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.ivyware.targetcore.tools.debug.HopStack.Frame;
import com.ivyware.targetcore.tools.index.Index;
import com.ivyware.targetcore.tools.index.Indexer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The hop stack of a message held by a C++23 hub, which has no message map: the handler frame is
 * the topic test in the hub class's {@code handle}, against Calculator's own sources (read-only).
 */
class HopStackCpp23Test {
    static final Path CALC = Path.of("C:\\_Dev\\_ClaudeCode\\_MSCS_UseCases\\Calculator");
    static final Path HUBS = CALC.resolve("src\\hub\\hubs.cpp");
    static Index index;

    @BeforeAll
    static void indexCalculator() {
        assumeTrue(Files.isDirectory(CALC), "Calculator missing: " + CALC + " (test SKIPPED, not passed)");
        index = new Indexer().index(List.of(CALC));
    }

    static DebugModel.Stop stop(String hub, String src, String topic) {
        return new DebugModel.Stop(1, 32, hub, "handle", "break", src, hub, topic, List.of(), "");
    }

    @Test
    void keyAtTheAluStopsInAluHubHandle() {
        List<Frame> frames = HopStack.of(stop("calc.alu", "calc.keyboard.key_1", "key"), "calc::alu_hub", List.of(), index);
        Frame handler = frames.getFirst();
        Frame origin = frames.getLast();
        assertAll(
                () -> assertEquals("alu_hub::handle  [m.topic == \"key\"]", handler.name()),
                () -> assertEquals(HUBS, handler.source().orElseThrow().file()),
                () -> assertEquals(72, handler.source().orElseThrow().line()),
                () -> assertEquals("calc.keyboard.key_1 (origin)", origin.name()),
                () -> assertEquals(HUBS, origin.source().orElseThrow().file(), "the one send of key, in key_hub::handle"),
                () -> assertEquals(26, origin.source().orElseThrow().line()));
    }

    @Test
    void aLeafHubShowsItsDynamicTest() {
        Frame handler = HopStack.of(stop("calc.indicator.digit_00.seg_00_a", "calc.indicator.digit_00", "seg"),
                "calc::leaf_hub", List.of(), index).getFirst();
        assertAll(
                () -> assertEquals("leaf_hub::handle  [m.topic != topic_, dynamic]", handler.name()),
                () -> assertEquals(216 + 1, handler.source().orElseThrow().line()));
    }

    @Test
    void aWaitingPumpDoesNotRepeatItsName() {
        assertEquals("waiting: no message held yet; it stops at its next message",
                HopStack.waiting("calc.alu pump 32").getFirst().name());
    }
}
