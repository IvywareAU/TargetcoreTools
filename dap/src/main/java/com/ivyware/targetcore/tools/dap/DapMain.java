package com.ivyware.targetcore.tools.dap;

import java.io.PrintStream;
import java.util.List;
import java.util.concurrent.ExecutionException;
import org.eclipse.lsp4j.debug.launch.DSPLauncher;
import org.eclipse.lsp4j.debug.services.IDebugProtocolClient;
import org.eclipse.lsp4j.jsonrpc.Launcher;

/** {@code targetcore-tools dap}: the debug adapter on stdin/stdout. Logs go to stderr. */
public final class DapMain {
    private DapMain() {}

    public static int run(List<String> args, PrintStream err) {
        var protocolOut = System.out;
        System.setOut(err); // stdout carries DAP: keep stray prints off it
        var server = new TargetcoreDebugServer(TargetcoreDebugServer.TARGETCORE, err);
        Launcher<IDebugProtocolClient> launcher = DSPLauncher.createServerLauncher(server, System.in, protocolOut);
        server.connect(launcher.getRemoteProxy());
        err.println("targetcore-dap: listening on stdio");
        try {
            launcher.startListening().get();
            return 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 1;
        } catch (ExecutionException e) {
            err.println("targetcore-dap: " + e.getCause());
            return 1;
        }
    }
}
