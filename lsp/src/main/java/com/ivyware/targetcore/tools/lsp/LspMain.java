package com.ivyware.targetcore.tools.lsp;

import java.io.PrintStream;
import java.util.List;
import org.eclipse.lsp4j.ServerCapabilities;

/** LSP front end. Phase 0: starts, reports, and exits cleanly. Wired to LSP4J in Phase 1. */
public final class LspMain {
    private LspMain() {}

    public static int run(List<String> args, PrintStream err) {
        // Touch LSP4J so a missing dependency fails here, not in Phase 1.
        var caps = new ServerCapabilities();
        err.println("targetcore-lsp: not implemented yet (Phase 1); LSP4J "
                + caps.getClass().getPackage().getName() + " present. Exiting.");
        return 0;
    }
}
