package com.ivyware.targetcore.tools.lsp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.ivyware.targetcore.tools.query.MessageInfo;
import com.ivyware.targetcore.tools.query.MessageInfo.Reference;
import com.ivyware.targetcore.tools.query.MessageInfo.Symbol;
import com.ivyware.targetcore.tools.workspace.Workspace;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.function.IntConsumer;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.DidChangeConfigurationParams;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DidSaveTextDocumentParams;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.InitializeResult;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.MarkupContent;
import org.eclipse.lsp4j.MarkupKind;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.MessageType;
import org.eclipse.lsp4j.ReferenceParams;
import org.eclipse.lsp4j.ServerCapabilities;
import org.eclipse.lsp4j.ServerInfo;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.SymbolKind;
import org.eclipse.lsp4j.TextDocumentPositionParams;
import org.eclipse.lsp4j.TextDocumentSyncKind;
import org.eclipse.lsp4j.WorkspaceFolder;
import org.eclipse.lsp4j.WorkspaceSymbol;
import org.eclipse.lsp4j.WorkspaceSymbolParams;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageClientAware;
import org.eclipse.lsp4j.services.LanguageServer;
import org.eclipse.lsp4j.services.TextDocumentService;
import org.eclipse.lsp4j.services.WorkspaceService;

/**
 * The TargetCore message language server: LSP plumbing over {@link Workspace} and
 * {@link MessageInfo}. It answers only on known message IDs and returns nothing elsewhere,
 * so it runs beside clangd without duplicate results.
 */
public final class TargetcoreLanguageServer implements LanguageServer, LanguageClientAware {
    static final Duration INDEX_WAIT = Duration.ofSeconds(60);
    static final int SYMBOL_LIMIT = 500;

    private final PrintStream log;
    private final IntConsumer exit;
    private volatile LanguageClient client;
    private volatile Workspace workspace;
    private volatile boolean shutdownRequested;

    /** @param exit called by the {@code exit} notification with the process exit code */
    public TargetcoreLanguageServer(PrintStream log, IntConsumer exit) {
        this.log = log;
        this.exit = exit;
    }

    @Override
    public void connect(LanguageClient client) {
        this.client = client;
    }

    @Override
    public CompletableFuture<InitializeResult> initialize(InitializeParams params) {
        List<Path> roots = new ArrayList<>();
        if (params.getWorkspaceFolders() != null) {
            for (WorkspaceFolder f : params.getWorkspaceFolders()) roots.add(Positions.path(f.getUri()));
        } else if (params.getRootUri() != null) {
            roots.add(Positions.path(params.getRootUri()));
        }
        roots.addAll(extraRoots(params.getInitializationOptions()));
        workspace = new Workspace(roots, false, this::info);
        workspace.start().exceptionally(e -> {
            info("indexing failed: " + e);
            return null;
        });

        ServerCapabilities caps = new ServerCapabilities();
        caps.setTextDocumentSync(TextDocumentSyncKind.Full);
        caps.setDefinitionProvider(true);
        caps.setReferencesProvider(true);
        caps.setHoverProvider(true);
        caps.setWorkspaceSymbolProvider(true);
        return CompletableFuture.completedFuture(
                new InitializeResult(caps, new ServerInfo("targetcore-lsp", "0.1.0")));
    }

    private static List<Path> extraRoots(Object options) {
        List<Path> out = new ArrayList<>();
        if (options instanceof JsonObject o && o.get("extraRoots") instanceof JsonArray a) {
            for (JsonElement e : a) {
                if (e.isJsonPrimitive() && !e.getAsString().isBlank()) out.add(Workspace.normalize(Path.of(e.getAsString())));
            }
        }
        return out;
    }

    @Override
    public CompletableFuture<Object> shutdown() {
        shutdownRequested = true;
        if (workspace != null) workspace.close();
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public void exit() {
        exit.accept(shutdownRequested ? 0 : 1);
    }

    @Override
    public TextDocumentService getTextDocumentService() {
        return documents;
    }

    @Override
    public WorkspaceService getWorkspaceService() {
        return workspaceService;
    }

    private void info(String message) {
        log.println("targetcore-lsp: " + message);
        LanguageClient c = client;
        if (c != null) c.logMessage(new MessageParams(MessageType.Info, message));
    }

    /** The message info over the current snapshot, or empty while the first scan has not finished. */
    private Optional<MessageInfo> info() {
        try {
            return Optional.of(new MessageInfo(workspace.index(INDEX_WAIT)));
        } catch (TimeoutException e) {
            info("index not ready after " + INDEX_WAIT.toSeconds() + " s");
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    private record At(MessageInfo info, String id, MessageInfo.Occurrence occurrence) {}

    private Optional<At> at(TextDocumentPositionParams p) {
        Path file = Positions.path(p.getTextDocument().getUri());
        return info().flatMap(mi -> mi.occurrenceAt(file, Positions.line(p.getPosition()), Positions.column(p.getPosition()))
                .map(o -> new At(mi, o.id(), o)));
    }

    private final TextDocumentService documents = new TextDocumentService() {
        @Override
        public void didOpen(DidOpenTextDocumentParams p) {
            workspace.update(Positions.path(p.getTextDocument().getUri()), p.getTextDocument().getText());
        }

        @Override
        public void didChange(DidChangeTextDocumentParams p) {
            if (p.getContentChanges().isEmpty()) return;
            // Full sync: the last change holds the whole text.
            workspace.update(Positions.path(p.getTextDocument().getUri()), p.getContentChanges().getLast().getText());
        }

        @Override
        public void didClose(DidCloseTextDocumentParams p) {
            workspace.close(Positions.path(p.getTextDocument().getUri()));
        }

        @Override
        public void didSave(DidSaveTextDocumentParams p) {
            // Buffers are already indexed through didChange.
        }

        @Override
        public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> definition(DefinitionParams p) {
            return CompletableFuture.supplyAsync(() -> {
                List<Location> out = new ArrayList<>();
                at(p).ifPresent(a -> a.info().definitions(a.id()).forEach(d -> out.add(Positions.location(d.loc(), d.macroName()))));
                return Either.forLeft(out);
            });
        }

        @Override
        public CompletableFuture<List<? extends Location>> references(ReferenceParams p) {
            return CompletableFuture.supplyAsync(() -> {
                List<Location> out = new ArrayList<>();
                boolean decl = p.getContext() == null || p.getContext().isIncludeDeclaration();
                at(p).ifPresent(a -> {
                    for (Reference r : a.info().references(a.id(), decl)) out.add(Positions.location(r.loc(), r.name()));
                });
                return out;
            });
        }

        @Override
        public CompletableFuture<Hover> hover(HoverParams p) {
            return CompletableFuture.supplyAsync(() -> at(p).map(a -> {
                Hover h = new Hover(new MarkupContent(MarkupKind.MARKDOWN, a.info().hover(a.id())));
                h.setRange(Positions.range(a.occurrence().loc(), a.id()));
                return h;
            }).orElse(null));
        }
    };

    private final WorkspaceService workspaceService = new WorkspaceService() {
        @Override
        public CompletableFuture<Either<List<? extends SymbolInformation>, List<? extends WorkspaceSymbol>>> symbol(WorkspaceSymbolParams p) {
            return CompletableFuture.supplyAsync(() -> {
                List<WorkspaceSymbol> out = new ArrayList<>();
                info().ifPresent(mi -> {
                    for (Symbol s : mi.symbols(p.getQuery() == null ? "" : p.getQuery(), SYMBOL_LIMIT)) {
                        WorkspaceSymbol ws = new WorkspaceSymbol(s.name(),
                                s.kind() == MessageInfo.SymbolKind.MESSAGE ? SymbolKind.Constant : SymbolKind.Class,
                                Either.forLeft(Positions.location(s.loc(), s.name())));
                        ws.setContainerName(s.detail());
                        out.add(ws);
                    }
                });
                return Either.forRight(out);
            });
        }

        @Override
        public void didChangeConfiguration(DidChangeConfigurationParams p) {
        }

        @Override
        public void didChangeWatchedFiles(DidChangeWatchedFilesParams p) {
            p.getChanges().forEach(c -> workspace.changedOnDisk(Positions.path(c.getUri())));
        }
    };

    /** For tests: completes when every edit sent so far is indexed. */
    public CompletableFuture<Void> flushIndex() {
        return workspace.flush();
    }
}
