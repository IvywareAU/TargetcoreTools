package com.ivyware.targetcore.tools.dap;

import java.io.PrintStream;
import java.util.List;
import org.eclipse.lsp4j.debug.Capabilities;

/** DAP front end. Phase 0: starts, reports, and exits cleanly. Wired to LSP4J-debug in Phase 2. */
public final class DapMain {
    private DapMain() {}

    public static int run(List<String> args, PrintStream err) {
        // Touch LSP4J-debug so a missing dependency fails here, not in Phase 2.
        var caps = new Capabilities();
        err.println("targetcore-dap: not implemented yet (Phase 2); LSP4J-debug "
                + caps.getClass().getPackage().getName() + " present. Exiting.");
        return 0;
    }
}
