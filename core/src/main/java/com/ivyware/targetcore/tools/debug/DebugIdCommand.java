package com.ivyware.targetcore.tools.debug;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;

/**
 * {@code debug-id [--dll-dir <folder>] [--state-dir <folder>]}: creates the adapter's key if
 * needed and prints the line a node's debug {@code allow.txt} needs to let this adapter attach.
 */
public final class DebugIdCommand {
    private DebugIdCommand() {}

    public static int run(List<String> args, PrintStream out, PrintStream err) {
        Path dll = TargetcoreDebugLink.DEFAULT_DLL_DIR;
        Path state = TargetcoreDebugLink.Config.defaultStateDir();
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (a.equals("--dll-dir") && i + 1 < args.size()) {
                dll = Path.of(args.get(++i));
            } else if (a.equals("--state-dir") && i + 1 < args.size()) {
                state = Path.of(args.get(++i));
            } else {
                err.println("usage: debug-id [--dll-dir <folder with Targetcore.dll>] [--state-dir <folder>]");
                return 2;
            }
        }
        try {
            TargetcoreDebugLink.initNative(dll);
            var id = TargetcoreDebugLink.identity(state);
            out.println("adapter key : " + id.key());
            out.println("fingerprint : " + id.fingerprint());
            out.println("Add this line to the node's P2P_DEBUG_HUB_SEC\\allow.txt:");
            out.println(id.allowLine());
            return 0;
        } catch (IOException | RuntimeException e) {
            err.println("debug-id: " + e.getMessage());
            return 1;
        }
    }
}
