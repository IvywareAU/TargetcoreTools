package com.ivyware.targetcore.tools.query;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The container_check runner, with stand-in helpers (the real one is in LspCpp23DiagnosticsGateTest). */
class ContainerCheckTest {
    @Test
    void aHelperThatHangsWithItsOutputOpenFailsAtTheTimeout(@TempDir Path dir) throws Exception {
        assumeTrue(System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("windows"), "a .cmd stand-in");
        // Prints one line, then waits about 30 s with stdout still open.
        Path helper = dir.resolve("hang.cmd");
        Files.writeString(helper, "@echo started\r\n@ping -n 30 127.0.0.1 >nul\r\n");
        Path mki = dir.resolve("a.mki");
        Files.write(mki, new byte[] {1, 2, 3});

        long t0 = System.nanoTime();
        IOException e = assertThrows(IOException.class,
                () -> new ContainerCheck(helper, Duration.ofSeconds(2)).check(List.of(mki)));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(e.getMessage().contains("did not finish in 2 s"), e.getMessage());
        assertTrue(ms < 10_000, "returned after " + ms + " ms, not at the 2 s timeout");
    }
}
