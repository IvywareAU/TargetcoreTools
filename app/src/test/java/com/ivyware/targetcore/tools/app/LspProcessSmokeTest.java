package com.ivyware.targetcore.tools.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.InitializedParams;
import org.eclipse.lsp4j.MessageActionItem;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.ShowMessageRequestParams;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.WorkspaceFolder;
import org.eclipse.lsp4j.launch.LSPLauncher;
import org.eclipse.lsp4j.services.LanguageClient;
import org.junit.jupiter.api.Test;

/** End to end: `java -jar targetcore-tools.jar lsp` as a child process, driven over stdio. */
class LspProcessSmokeTest {
    static final Path LAN = Path.of("C:\\_Dev\\_ClaudeCode\\_MSCS_UseCases\\P2PeerLan");

    @Test
    void initializeHoverShutdownExit() throws Exception {
        assumeTrue(Files.isDirectory(LAN), "corpus folder missing: " + LAN + " (SKIPPED, not passed)");
        Path jar = Path.of(System.getProperty("targetcore.jar"));
        assertTrue(Files.isRegularFile(jar), jar.toString());
        String java = ProcessHandle.current().info().command().orElse("java");
        Process p = new ProcessBuilder(java, "--enable-native-access=ALL-UNNAMED", "-jar", jar.toString(), "lsp")
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            var launcher = LSPLauncher.createClientLauncher(new QuietClient(), p.getInputStream(), p.getOutputStream());
            launcher.startListening();
            var server = launcher.getRemoteProxy();
            InitializeParams init = new InitializeParams();
            init.setWorkspaceFolders(List.of(new WorkspaceFolder(LAN.toUri().toString(), "P2PeerLan")));
            var result = server.initialize(init).get(60, TimeUnit.SECONDS);
            assertEquals("targetcore-lsp", result.getServerInfo().getName());
            server.initialized(new InitializedParams());

            Path file = LAN.resolve("LanClient.cpp");
            String line = Files.readAllLines(file).get(113);
            var hover = server.getTextDocumentService().hover(new HoverParams(
                    new TextDocumentIdentifier(file.toUri().toString()),
                    new Position(113, line.indexOf("P2Pmsg_LanHello") + 2))).get(60, TimeUnit.SECONDS);
            String md = hover.getContents().getRight().getValue();
            System.out.println("---- hover on P2Pmsg_LanHello (LanClient.cpp:114) ----\n" + md);
            assertTrue(md.contains("LANF_CLAIM"), md);

            server.shutdown().get(10, TimeUnit.SECONDS);
            server.exit();
            assertTrue(p.waitFor(10, TimeUnit.SECONDS), "server did not exit");
            assertEquals(0, p.exitValue(), "exit after shutdown is 0");
        } finally {
            p.destroyForcibly();
        }
    }

    static final class QuietClient implements LanguageClient {
        @Override public void telemetryEvent(Object object) { }
        @Override public void publishDiagnostics(PublishDiagnosticsParams diagnostics) { }
        @Override public void showMessage(MessageParams messageParams) { }
        @Override public CompletableFuture<MessageActionItem> showMessageRequest(ShowMessageRequestParams p) {
            return CompletableFuture.completedFuture(null);
        }
        @Override public void logMessage(MessageParams message) { }
    }
}
