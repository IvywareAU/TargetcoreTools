package com.ivyware.targetcore.tools.lsp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.InitializeResult;
import org.eclipse.lsp4j.InitializedParams;
import org.eclipse.lsp4j.MessageActionItem;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.ShowMessageRequestParams;
import org.eclipse.lsp4j.WorkspaceFolder;
import org.eclipse.lsp4j.WorkspaceSymbolParams;
import org.eclipse.lsp4j.launch.LSPLauncher;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageServer;

/** The real server over JSON-RPC pipes, with a client that records what the server pushes. */
final class LspHarness implements AutoCloseable {
    final TargetcoreLanguageServer server;
    final LanguageServer proxy;
    /** The same proxy, typed with the server's own requests ({@code targetcore/...}). */
    final Server remote;

    /** LanguageServer plus the requests only this server answers. */
    interface Server extends LanguageServer {
        @org.eclipse.lsp4j.jsonrpc.services.JsonRequest("targetcore/sites")
        CompletableFuture<com.google.gson.JsonObject> sites(com.google.gson.JsonObject params);
    }
    final RecordingClient client = new RecordingClient();
    final InitializeResult init;

    LspHarness(List<Path> folders, List<Path> extraRoots, TargetcoreLanguageServer.LinkOpener links) throws Exception {
        var serverIn = new PipedInputStream(1 << 20);
        var clientOut = new PipedOutputStream(serverIn);
        var clientIn = new PipedInputStream(1 << 20);
        var serverOut = new PipedOutputStream(clientIn);
        server = links == null ? new TargetcoreLanguageServer(System.err, code -> { })
                               : new TargetcoreLanguageServer(System.err, code -> { }, links);
        var sl = LSPLauncher.createServerLauncher(server, serverIn, serverOut);
        server.connect(sl.getRemoteProxy());
        sl.startListening();
        var cl = org.eclipse.lsp4j.jsonrpc.Launcher.createLauncher(client, Server.class, clientIn, clientOut);
        cl.startListening();
        remote = cl.getRemoteProxy();
        proxy = remote;

        InitializeParams p = new InitializeParams();
        p.setWorkspaceFolders(folders.stream()
                .map(f -> new WorkspaceFolder(f.toUri().toString(), f.getFileName().toString())).toList());
        JsonObject options = new JsonObject();
        JsonArray extra = new JsonArray();
        extraRoots.forEach(r -> extra.add(r.toString()));
        options.add("extraRoots", extra);
        p.setInitializationOptions(options);
        init = proxy.initialize(p).get(30, TimeUnit.SECONDS);
        proxy.initialized(new InitializedParams());
    }

    /**
     * Waits until every edit so far is indexed and every notification the server sent before
     * that has reached the client (a request's reply comes after them on the same stream).
     */
    void settle() throws Exception {
        // A round trip first: the server handles messages in order, so the edits sent before it
        // have reached the workspace when its reply comes back.
        proxy.getWorkspaceService().symbol(new WorkspaceSymbolParams("")).get(60, TimeUnit.SECONDS);
        server.flushIndex().get(120, TimeUnit.SECONDS);
        proxy.getWorkspaceService().symbol(new WorkspaceSymbolParams("")).get(60, TimeUnit.SECONDS);
    }

    @Override
    public void close() throws Exception {
        proxy.shutdown().get(15, TimeUnit.SECONDS);
    }

    static final class RecordingClient implements LanguageClient {
        final Map<String, List<Diagnostic>> diagnostics = new ConcurrentHashMap<>();
        final AtomicInteger publishCount = new AtomicInteger();
        final List<String> messages = new CopyOnWriteArrayList<>();
        final AtomicInteger lensRefreshes = new AtomicInteger();
        final AtomicInteger hintRefreshes = new AtomicInteger();

        @Override public void telemetryEvent(Object object) { }

        @Override
        public void publishDiagnostics(PublishDiagnosticsParams p) {
            publishCount.incrementAndGet();
            if (p.getDiagnostics().isEmpty()) diagnostics.remove(p.getUri());
            else diagnostics.put(p.getUri(), List.copyOf(p.getDiagnostics()));
        }

        @Override
        public void showMessage(MessageParams m) {
            messages.add(m.getMessage());
        }

        @Override
        public CompletableFuture<MessageActionItem> showMessageRequest(ShowMessageRequestParams p) {
            return CompletableFuture.completedFuture(null);
        }

        @Override public void logMessage(MessageParams message) { }

        @Override
        public CompletableFuture<Void> refreshCodeLenses() {
            lensRefreshes.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> refreshInlayHints() {
            hintRefreshes.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        }
    }
}
