package com.ivyware.targetcore.tools.lsp;

import java.io.PrintStream;
import java.util.List;
import java.util.concurrent.ExecutionException;
import org.eclipse.lsp4j.jsonrpc.Launcher;
import org.eclipse.lsp4j.launch.LSPLauncher;
import org.eclipse.lsp4j.services.LanguageClient;

/** {@code targetcore-tools lsp}: the language server on stdin/stdout. Logs go to stderr. */
public final class LspMain {
    private LspMain() {}

    public static int run(List<String> args, PrintStream err) {
        // stdout carries JSON-RPC: keep stray prints off it.
        var protocolOut = System.out;
        System.setOut(err);
        var server = new TargetcoreLanguageServer(err, code -> {
            err.flush();
            Runtime.getRuntime().halt(code);
        });
        Launcher<LanguageClient> launcher = LSPLauncher.createServerLauncher(server, System.in, protocolOut);
        server.connect(launcher.getRemoteProxy());
        err.println("targetcore-lsp: listening on stdio");
        try {
            launcher.startListening().get(); // returns when the client closes the stream
            return 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 1;
        } catch (ExecutionException e) {
            err.println("targetcore-lsp: " + e.getCause());
            return 1;
        }
    }
}
