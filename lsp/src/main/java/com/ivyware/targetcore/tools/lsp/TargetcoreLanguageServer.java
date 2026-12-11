package com.ivyware.targetcore.tools.lsp;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.ivyware.targetcore.tools.debug.AttachArgs;
import com.ivyware.targetcore.tools.debug.DebugLink;
import com.ivyware.targetcore.tools.debug.DebugSession.DebugException;
import com.ivyware.targetcore.tools.index.Index;
import com.ivyware.targetcore.tools.live.LiveLink;
import com.ivyware.targetcore.tools.live.LiveStats;
import com.ivyware.targetcore.tools.query.ContainerCheck;
import com.ivyware.targetcore.tools.query.Diagnostics;
import com.ivyware.targetcore.tools.query.Diagnostics.Diagnostic;
import com.ivyware.targetcore.tools.query.Editing;
import com.ivyware.targetcore.tools.query.MessageInfo;
import com.ivyware.targetcore.tools.query.MessageInfo.Reference;
import com.ivyware.targetcore.tools.query.MessageInfo.Symbol;
import com.ivyware.targetcore.tools.workspace.Workspace;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import org.eclipse.lsp4j.CodeLens;
import org.eclipse.lsp4j.CodeLensOptions;
import org.eclipse.lsp4j.CodeLensParams;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionItemKind;
import org.eclipse.lsp4j.CompletionList;
import org.eclipse.lsp4j.CompletionOptions;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.ExecuteCommandOptions;
import org.eclipse.lsp4j.ExecuteCommandParams;
import org.eclipse.lsp4j.InitializedParams;
import org.eclipse.lsp4j.InlayHint;
import org.eclipse.lsp4j.InlayHintParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PrepareRenameDefaultBehavior;
import org.eclipse.lsp4j.PrepareRenameParams;
import org.eclipse.lsp4j.PrepareRenameResult;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.RenameOptions;
import org.eclipse.lsp4j.RenameParams;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException;
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest;
import org.eclipse.lsp4j.jsonrpc.messages.Either3;
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError;
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode;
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
 * The TargetCore message language server: LSP plumbing over {@link Workspace}, {@link MessageInfo},
 * {@link Diagnostics}, {@link Editing} and, when attached to a node, {@link LiveLink}. It answers
 * only on known message IDs and returns nothing elsewhere, so it runs beside clangd without
 * duplicate results.
 */
public final class TargetcoreLanguageServer implements LanguageServer, LanguageClientAware {
    static final Duration INDEX_WAIT = Duration.ofSeconds(60);
    static final int SYMBOL_LIMIT = 500;
    static final String SOURCE = "targetcore";
    /** Server commands (workspace/executeCommand). */
    public static final String LIVE_ATTACH = "targetcore.live.attach";
    public static final String LIVE_DETACH = "targetcore.live.detach";
    public static final String LIVE_STATUS = "targetcore.live.status";
    /** A client-side command the code lenses invoke (the VS Code extension implements it). */
    public static final String SHOW_REFERENCES = "targetcore.showReferences";

    /** Opens the debug link for a live attach; tests pass a fake. */
    @FunctionalInterface
    public interface LinkOpener {
        DebugLink open(AttachArgs args, Consumer<String> log) throws IOException;
    }

    private final PrintStream log;
    private final IntConsumer exit;
    private volatile LanguageClient client;
    private volatile Workspace workspace;
    private volatile boolean shutdownRequested;
    private final LinkOpener links;
    private final CompletableFuture<Void> clientReady = new CompletableFuture<>();
    /** Diagnostics last published, per file (index thread only). */
    private final Map<Path, List<Diagnostic>> published = new HashMap<>();
    private volatile LiveLink live;
    private volatile long lastRefresh;
    /** N2: the container_check helper, or null when none is configured. */
    private volatile ContainerCheck containers;
    /**
     * Runs container checks one at a time, in the order they were asked for: two checks of one
     * file (saved broken, then fixed) never finish out of order and publish the older verdict last.
     */
    private final java.util.concurrent.ExecutorService containerRuns = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "targetcore-container-check");
        t.setDaemon(true);
        return t;
    });
    /** Container diagnostics last published, per .mki file (guarded by itself). */
    private final Map<Path, List<Diagnostic>> containerPublished = new HashMap<>();

    /** @param exit called by the {@code exit} notification with the process exit code */
    public TargetcoreLanguageServer(PrintStream log, IntConsumer exit) {
        this(log, exit, (a, l) -> a.open(l));
    }

    public TargetcoreLanguageServer(PrintStream log, IntConsumer exit, LinkOpener links) {
        this.log = log;
        this.exit = exit;
        this.links = links;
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
        workspace.setIndexListener(index -> clientReady.thenRun(() -> publishDiagnostics(index)));
        workspace.start().exceptionally(e -> {
            info("indexing failed: " + e);
            return null;
        });
        String helper = params.getInitializationOptions() instanceof JsonObject o && o.get("containerCheck") != null
                && o.get("containerCheck").isJsonPrimitive() ? o.get("containerCheck").getAsString() : null;
        containers = ContainerCheck.configured(helper).orElse(null);
        clientReady.thenRunAsync(() -> {
            if (containers == null) {
                info("container checks off: no container_check helper (" + ContainerCheck.PROPERTY + ")");
            } else {
                checkContainers(ContainerCheck.find(roots));
            }
        }, containerRuns);

        ServerCapabilities caps = new ServerCapabilities();
        caps.setTextDocumentSync(TextDocumentSyncKind.Full);
        caps.setDefinitionProvider(true);
        caps.setReferencesProvider(true);
        caps.setHoverProvider(true);
        caps.setWorkspaceSymbolProvider(true);
        caps.setCompletionProvider(new CompletionOptions(false, List.of("_")));
        caps.setRenameProvider(new RenameOptions(true));
        caps.setCodeLensProvider(new CodeLensOptions(false));
        caps.setInlayHintProvider(true);
        caps.setExecuteCommandProvider(new ExecuteCommandOptions(List.of(LIVE_ATTACH, LIVE_DETACH, LIVE_STATUS)));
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
    public void initialized(InitializedParams params) {
        clientReady.complete(null);
    }

    @Override
    public CompletableFuture<Object> shutdown() {
        shutdownRequested = true;
        LiveLink l = live;
        live = null;
        if (l != null) l.close();
        if (workspace != null) workspace.close();
        containerRuns.shutdownNow();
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
            Path f = Positions.path(p.getTextDocument().getUri());
            if (ContainerCheck.isImage(f)) {
                checkContainersAsync(List.of(f));
                return;
            }
            workspace.update(Positions.path(p.getTextDocument().getUri()), p.getTextDocument().getText());
        }

        @Override
        public void didChange(DidChangeTextDocumentParams p) {
            if (p.getContentChanges().isEmpty() || ContainerCheck.isImage(Positions.path(p.getTextDocument().getUri()))) return;
            // Full sync: the last change holds the whole text.
            workspace.update(Positions.path(p.getTextDocument().getUri()), p.getContentChanges().getLast().getText());
        }

        @Override
        public void didClose(DidCloseTextDocumentParams p) {
            workspace.close(Positions.path(p.getTextDocument().getUri()));
        }

        @Override
        public void didSave(DidSaveTextDocumentParams p) {
            // Buffers are already indexed through didChange. A container is checked as saved.
            Path f = Positions.path(p.getTextDocument().getUri());
            if (ContainerCheck.isImage(f)) checkContainersAsync(List.of(f));
        }

        @Override
        public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> definition(DefinitionParams p) {
            return CompletableFuture.supplyAsync(() -> {
                List<Location> out = new ArrayList<>();
                at(p).ifPresent(a -> a.info().definitionSites(a.id()).forEach(d -> out.add(Positions.location(d.loc(), d.name()))));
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
                String text = a.info().hover(a.id());
                LiveLink l = live;
                if (l != null) text += new Editing(a.info()).liveHover(a.id(), l.stats(), nodeLabel(l));
                Hover h = new Hover(new MarkupContent(MarkupKind.MARKDOWN, text));
                h.setRange(Positions.range(a.occurrence().loc(), a.occurrence().text()));
                return h;
            }).orElse(null));
        }

        @Override
        public CompletableFuture<Either<List<CompletionItem>, CompletionList>> completion(CompletionParams p) {
            return CompletableFuture.supplyAsync(() -> {
                List<CompletionItem> out = new ArrayList<>();
                Path file = Positions.path(p.getTextDocument().getUri());
                Position pos = p.getPosition();
                Optional<String> line = workspace.text(file).map(t -> lineOf(t, pos.getLine()));
                if (line.isEmpty()) return Either.forLeft(out);
                info().ifPresent(mi -> {
                    for (Editing.Completion c : new Editing(mi).completions(line.get(), Positions.column(pos))) {
                        CompletionItem item = new CompletionItem(c.id());
                        item.setKind(CompletionItemKind.Constant);
                        item.setDetail(c.detail());
                        if (!c.documentation().isEmpty()) item.setDocumentation(c.documentation());
                        item.setTextEdit(Either.forLeft(new TextEdit(new Range(
                                new Position(pos.getLine(), c.replaceFromColumn() - 1), pos), c.id())));
                        out.add(item);
                    }
                });
                return Either.forLeft(out);
            });
        }

        @Override
        public CompletableFuture<Either3<Range, PrepareRenameResult, PrepareRenameDefaultBehavior>> prepareRename(PrepareRenameParams p) {
            return CompletableFuture.supplyAsync(() -> at(p)
                    .filter(a -> !MessageInfo.isCpp23Symbol(a.id())) // C++23 types are not renamed (N1)
                    .map(a -> Either3.<Range, PrepareRenameResult, PrepareRenameDefaultBehavior>forSecond(
                            new PrepareRenameResult(Positions.range(a.occurrence().loc(), a.id()), a.id())))
                    .orElse(null));
        }

        @Override
        public CompletableFuture<WorkspaceEdit> rename(RenameParams p) {
            return CompletableFuture.supplyAsync(() -> {
                Optional<At> a = at(p);
                if (a.isEmpty()) return null;
                Editing.RenameResult r;
                try {
                    r = new Editing(a.get().info()).rename(a.get().id(), p.getNewName());
                } catch (IllegalArgumentException e) {
                    throw new ResponseErrorException(new ResponseError(ResponseErrorCode.InvalidParams, e.getMessage(), null));
                }
                Map<String, List<TextEdit>> changes = new LinkedHashMap<>();
                r.edits().forEach((file, edits) -> changes.put(Positions.uri(file), edits.stream()
                        .map(e -> new TextEdit(Positions.range(e.loc(), "x".repeat(e.length())), e.newText())).toList()));
                if (!r.notes().isEmpty()) {
                    LanguageClient c = client;
                    if (c != null) c.showMessage(new MessageParams(MessageType.Info,
                            "Rename " + a.get().id() + ": " + String.join("; ", r.notes())));
                }
                return new WorkspaceEdit(changes);
            });
        }

        @Override
        public CompletableFuture<List<? extends CodeLens>> codeLens(CodeLensParams p) {
            return CompletableFuture.supplyAsync(() -> {
                List<CodeLens> out = new ArrayList<>();
                Path file = Positions.path(p.getTextDocument().getUri());
                LiveLink l = live;
                info().ifPresent(mi -> {
                    for (Editing.Lens lens : new Editing(mi).lenses(file, l == null ? null : l.stats())) {
                        Range range = Positions.range(lens.loc(), "");
                        List<Location> refs = mi.references(lens.id(), false).stream()
                                .map(r -> Positions.location(r.loc(), r.name())).toList();
                        Command cmd = new Command(lens.title(), SHOW_REFERENCES,
                                List.of(Positions.uri(file), range.getStart(), refs));
                        out.add(new CodeLens(range, cmd, null));
                    }
                    // C++23 hub classes: live hubs per class (a label; the command does nothing).
                    for (Editing.Lens lens : new Editing(mi).hubLenses(file, l == null ? null : l.stats())) {
                        out.add(new CodeLens(Positions.range(lens.loc(), ""), new Command(lens.title(), ""), null));
                    }
                });
                return out;
            });
        }

        @Override
        public CompletableFuture<List<InlayHint>> inlayHint(InlayHintParams p) {
            return CompletableFuture.supplyAsync(() -> {
                List<InlayHint> out = new ArrayList<>();
                LiveLink l = live;
                if (l == null) return out;
                Path file = Positions.path(p.getTextDocument().getUri());
                Range want = p.getRange();
                info().ifPresent(mi -> {
                    for (Editing.Hint h : new Editing(mi).sendHints(file, l.stats())) {
                        int line = h.loc().line() - 1;
                        if (want != null && (line < want.getStart().getLine() || line > want.getEnd().getLine())) continue;
                        InlayHint hint = new InlayHint(new Position(line, h.loc().column() - 1), Either.forLeft(h.label()));
                        hint.setPaddingLeft(true);
                        hint.setTooltip("Hubs the attached node dispatched this message at");
                        out.add(hint);
                    }
                });
                return out;
            });
        }
    };

    private static String lineOf(String text, int line0) {
        int start = 0;
        for (int i = 0; i < line0; i++) {
            int nl = text.indexOf('\n', start);
            if (nl < 0) return "";
            start = nl + 1;
        }
        int end = text.indexOf('\n', start);
        String l = end < 0 ? text.substring(start) : text.substring(start, end);
        return l.endsWith("\r") ? l.substring(0, l.length() - 1) : l;
    }

    // ---- diagnostics -----------------------------------------------------------------------

    /**
     * Publishes the files whose diagnostics changed since the last snapshot. Runs on the index
     * thread, or once on the thread that delivers {@code initialized}.
     */
    private synchronized void publishDiagnostics(Index index) {
        LanguageClient c = client;
        if (c == null) return;
        Map<Path, List<Diagnostic>> now = Diagnostics.byFile(index);
        Map<Path, List<Diagnostic>> changed = new LinkedHashMap<>();
        now.forEach((f, d) -> {
            if (!d.equals(published.getOrDefault(f, List.of()))) changed.put(f, d);
        });
        for (Path f : List.copyOf(published.keySet())) {
            if (!now.containsKey(f)) changed.put(f, List.of());
        }
        changed.forEach((f, d) -> {
            if (d.isEmpty()) published.remove(f);
            else published.put(f, d);
            c.publishDiagnostics(new PublishDiagnosticsParams(Positions.uri(f), d.stream().map(TargetcoreLanguageServer::toLsp).toList()));
        });
    }

    private void checkContainersAsync(List<Path> files) {
        if (containers == null) return;
        try {
            containerRuns.execute(() -> checkContainers(files));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // shutting down
        }
    }

    /** Runs container_check over the files and publishes each one whose verdict changed. */
    private void checkContainers(List<Path> files) {
        ContainerCheck cc = containers;
        LanguageClient c = client;
        if (cc == null || c == null || files.isEmpty()) return;
        Map<Path, ContainerCheck.Verdict> verdicts;
        try {
            verdicts = cc.check(files);
        } catch (java.io.IOException e) {
            info("container_check failed: " + e.getMessage());
            return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        synchronized (containerPublished) {
            for (Path f : files) {
                ContainerCheck.Verdict v = verdicts.get(f);
                List<Diagnostic> d = v == null ? List.of() : ContainerCheck.diagnostic(f, v).map(List::of).orElse(List.of());
                if (d.equals(containerPublished.getOrDefault(f, List.of()))) continue;
                if (d.isEmpty()) containerPublished.remove(f);
                else containerPublished.put(f, d);
                c.publishDiagnostics(new PublishDiagnosticsParams(Positions.uri(f), d.stream().map(TargetcoreLanguageServer::toLsp).toList()));
            }
        }
        info("container_check: " + verdicts.size() + " file(s), " + verdicts.values().stream().filter(ContainerCheck.Verdict::refused).count() + " refused");
    }

    static org.eclipse.lsp4j.Diagnostic toLsp(Diagnostic d) {
        var out = new org.eclipse.lsp4j.Diagnostic(Positions.range(d.loc(), "x".repeat(d.length())), d.message(),
                switch (d.severity()) {
                    case ERROR -> DiagnosticSeverity.Error;
                    case WARNING -> DiagnosticSeverity.Warning;
                    case INFORMATION -> DiagnosticSeverity.Information;
                }, SOURCE);
        out.setCode(d.code());
        return out;
    }

    // ---- live link (L3) --------------------------------------------------------------------

    private static String nodeLabel(LiveLink l) {
        String exe = l.hello().exe();
        int slash = Math.max(exe.lastIndexOf('\\'), exe.lastIndexOf('/'));
        return exe.substring(slash + 1) + ", pid " + l.hello().pid();
    }

    private Object executeCommand(ExecuteCommandParams p) {
        switch (p.getCommand()) {
            case LIVE_ATTACH -> {
                if (live != null && !live.isClosed()) return "already attached to " + nodeLabel(live);
                Map<String, Object> raw = new HashMap<>();
                if (p.getArguments() != null && !p.getArguments().isEmpty()) {
                    Object a = p.getArguments().getFirst();
                    if (a instanceof JsonObject o) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> m = new Gson().fromJson(o, Map.class);
                        raw.putAll(m);
                    } else if (a instanceof Map<?, ?> m) {
                        m.forEach((k, v) -> raw.put(String.valueOf(k), v));
                    }
                }
                try {
                    AttachArgs args = AttachArgs.of(raw);
                    Index index = workspace.index(INDEX_WAIT);
                    LiveLink l = LiveLink.attach(links.open(args, this::info), index, new LiveStats(), this::info);
                    l.setOnChange(this::refreshLive);
                    l.setOnLost(() -> {
                        live = null;
                        refreshLive(true);
                        LanguageClient c = client;
                        if (c != null) c.showMessage(new MessageParams(MessageType.Warning, "TargetCore live link lost"));
                    });
                    live = l;
                    String msg = "live: attached to " + nodeLabel(l) + " (" + args.target() + ")";
                    info(msg);
                    refreshLive(true);
                    return msg;
                } catch (IOException | DebugException | IllegalArgumentException | TimeoutException e) {
                    throw new ResponseErrorException(new ResponseError(ResponseErrorCode.RequestFailed,
                            "live attach failed: " + e.getMessage(), null));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new ResponseErrorException(new ResponseError(ResponseErrorCode.RequestFailed, "interrupted", null));
                }
            }
            case LIVE_DETACH -> {
                LiveLink l = live;
                live = null;
                if (l == null) return "not attached";
                l.close();
                refreshLive(true);
                info("live: detached from " + nodeLabel(l));
                return "detached from " + nodeLabel(l);
            }
            case LIVE_STATUS -> {
                LiveLink l = live;
                return l == null ? "not attached" : "attached to " + nodeLabel(l);
            }
            default -> throw new ResponseErrorException(new ResponseError(ResponseErrorCode.InvalidParams,
                    "unknown command " + p.getCommand(), null));
        }
    }

    /** Asks the client to re-pull lenses and inlay hints, at most once a second. */
    private void refreshLive() {
        refreshLive(false);
    }

    private void refreshLive(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastRefresh < 1000) return;
        lastRefresh = now;
        LanguageClient c = client;
        if (c == null) return;
        try {
            c.refreshCodeLenses();
            c.refreshInlayHints();
        } catch (RuntimeException e) {
            // the client may not support refresh; it re-pulls on the next edit
        }
    }

    /** For tests: the live link, if attached. */
    public LiveLink live() {
        return live;
    }

    /** {@code targetcore/sites} parameters: a position on a message symbol and the side wanted. */
    public static final class SitesParams extends TextDocumentPositionParams {
        /** {@code handlers} or {@code senders}. */
        public String kind;
    }

    /** One handler or sender: where it is, the text there, and whether it names a wire twin. */
    public static final class Site {
        public Location location;
        public String name;
        public String kind;
        public boolean sameWire;
    }

    /** {@code targetcore/sites} result: the symbol at the position and its sites (empty off a message). */
    public static final class SitesResult {
        public String symbol;
        public List<Site> sites = new ArrayList<>();
    }

    /**
     * {@code targetcore/sites}: the handlers or the senders of the message at a position. Visual
     * Studio's extension asks it for Find Handlers / Find Senders, since a reference list does not
     * say which is which.
     */
    @JsonRequest("targetcore/sites")
    public CompletableFuture<SitesResult> sites(SitesParams p) {
        return CompletableFuture.supplyAsync(() -> {
            MessageInfo.Side side;
            try {
                side = MessageInfo.Side.valueOf(String.valueOf(p.kind).toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new ResponseErrorException(new ResponseError(ResponseErrorCode.InvalidParams,
                        "kind is handlers or senders, not " + p.kind, null));
            }
            SitesResult out = new SitesResult();
            at(p).ifPresent(a -> {
                out.symbol = a.id();
                for (Reference r : a.info().sites(a.id(), side)) {
                    Site s = new Site();
                    s.location = Positions.location(r.loc(), r.name());
                    s.name = r.name();
                    s.kind = r.kind().name().toLowerCase(java.util.Locale.ROOT);
                    s.sameWire = r.sameWire();
                    out.sites.add(s);
                }
            });
            return out;
        });
    }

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
        public CompletableFuture<Object> executeCommand(ExecuteCommandParams p) {
            return CompletableFuture.supplyAsync(() -> TargetcoreLanguageServer.this.executeCommand(p));
        }

        @Override
        public void didChangeConfiguration(DidChangeConfigurationParams p) {
        }

        @Override
        public void didChangeWatchedFiles(DidChangeWatchedFilesParams p) {
            List<Path> images = new ArrayList<>();
            p.getChanges().forEach(c -> {
                Path f = Positions.path(c.getUri());
                if (ContainerCheck.isImage(f)) images.add(f);
                else workspace.changedOnDisk(f);
            });
            if (!images.isEmpty()) checkContainersAsync(images);
        }
    };

    /** For tests: completes when every edit sent so far is indexed. */
    public CompletableFuture<Void> flushIndex() {
        return workspace.flush();
    }
}
