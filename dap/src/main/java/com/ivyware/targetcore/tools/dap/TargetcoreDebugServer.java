package com.ivyware.targetcore.tools.dap;

import com.ivyware.targetcore.tools.debug.DebugConsole;
import com.ivyware.targetcore.tools.debug.DebugConsole.ThreadInfo;
import com.ivyware.targetcore.tools.debug.DebugLink;
import com.ivyware.targetcore.tools.debug.DebugSession;
import com.ivyware.targetcore.tools.debug.DebugSession.DebugException;
import com.ivyware.targetcore.tools.debug.DebugSession.TrafficEvent;
import com.ivyware.targetcore.tools.debug.TargetcoreDebugLink;
import com.ivyware.targetcore.tools.index.Index;
import com.ivyware.targetcore.tools.index.Indexer;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.eclipse.lsp4j.debug.Capabilities;
import org.eclipse.lsp4j.debug.ConfigurationDoneArguments;
import org.eclipse.lsp4j.debug.ContinueArguments;
import org.eclipse.lsp4j.debug.ContinueResponse;
import org.eclipse.lsp4j.debug.DisconnectArguments;
import org.eclipse.lsp4j.debug.EvaluateArguments;
import org.eclipse.lsp4j.debug.EvaluateResponse;
import org.eclipse.lsp4j.debug.InitializeRequestArguments;
import org.eclipse.lsp4j.debug.OutputEventArguments;
import org.eclipse.lsp4j.debug.OutputEventArgumentsCategory;
import org.eclipse.lsp4j.debug.PauseArguments;
import org.eclipse.lsp4j.debug.SetBreakpointsArguments;
import org.eclipse.lsp4j.debug.SetBreakpointsResponse;
import org.eclipse.lsp4j.debug.Source;
import org.eclipse.lsp4j.debug.StackTraceArguments;
import org.eclipse.lsp4j.debug.StackTraceResponse;
import org.eclipse.lsp4j.debug.TerminatedEventArguments;
import org.eclipse.lsp4j.debug.Thread;
import org.eclipse.lsp4j.debug.ThreadEventArguments;
import org.eclipse.lsp4j.debug.ThreadEventArgumentsReason;
import org.eclipse.lsp4j.debug.ThreadsResponse;
import org.eclipse.lsp4j.debug.services.IDebugProtocolClient;
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer;
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException;
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError;
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode;

/**
 * The TargetCore message debugger, D1 (observe only): DAP plumbing over {@link DebugSession}
 * and {@link DebugConsole}. Pumps are threads, the debug console runs node commands, and the
 * traffic tail arrives as output events linked to each message's definition.
 */
public final class TargetcoreDebugServer implements IDebugProtocolServer {
    /** Opens the link described by the attach arguments. */
    @FunctionalInterface
    public interface LinkFactory {
        DebugLink open(AttachArgs args, java.util.function.Consumer<String> log) throws IOException;
    }

    /** The attach configuration (launch.json). */
    public record AttachArgs(String host, int port, String address, String nodePublicKey, List<String> sourceRoots,
                             String targetcoreDllDir, String stateDir) {
        static AttachArgs of(Map<String, Object> m) {
            List<String> roots = new ArrayList<>();
            if (m.get("sourceRoots") instanceof List<?> l) l.forEach(o -> roots.add(String.valueOf(o)));
            Object port = m.get("port");
            return new AttachArgs(str(m, "host", "127.0.0.1"),
                    port instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(port)),
                    str(m, "address", null), str(m, "nodePublicKey", null), roots,
                    str(m, "targetcoreDllDir", TargetcoreDebugLink.DEFAULT_DLL_DIR.toString()),
                    str(m, "stateDir", TargetcoreDebugLink.Config.defaultStateDir().toString()));
        }

        private static String str(Map<String, Object> m, String k, String def) {
            Object v = m.get(k);
            return v == null || String.valueOf(v).isBlank() ? def : String.valueOf(v);
        }
    }

    /** The real link: TargetCore over TCP. */
    public static final LinkFactory TARGETCORE = (a, log) -> {
        if (a.address() == null) throw new IOException("attach needs \"address\", the node's debug hub address");
        if (a.nodePublicKey() == null) throw new IOException("attach needs \"nodePublicKey\", the node's debug.key.pub");
        return TargetcoreDebugLink.connect(new TargetcoreDebugLink.Config(a.host(), a.port(), a.address(),
                Path.of(a.nodePublicKey()), Path.of(a.targetcoreDllDir()), Path.of(a.stateDir())), log);
    };

    static final long REFRESH_MS = 2000;

    private final LinkFactory links;
    private final PrintStream log;
    private volatile IDebugProtocolClient client;
    private volatile DebugSession session;
    private volatile DebugConsole console;
    private volatile List<ThreadInfo> threads = List.of();
    private ScheduledExecutorService refresher;

    public TargetcoreDebugServer(LinkFactory links, PrintStream log) {
        this.links = links;
        this.log = log;
    }

    public void connect(IDebugProtocolClient client) {
        this.client = client;
    }

    @Override
    public CompletableFuture<Capabilities> initialize(InitializeRequestArguments args) {
        Capabilities caps = new Capabilities();
        caps.setSupportsConfigurationDoneRequest(true);
        caps.setSupportTerminateDebuggee(false);
        return CompletableFuture.completedFuture(caps);
    }

    @Override
    public CompletableFuture<Void> attach(Map<String, Object> raw) {
        return CompletableFuture.runAsync(() -> {
            try {
                AttachArgs a = AttachArgs.of(raw);
                Index index = a.sourceRoots().isEmpty() ? null
                        : new Indexer().index(a.sourceRoots().stream().map(Path::of).toList());
                DebugLink link = links.open(a, this::console);
                DebugSession s = new DebugSession(link, index);
                var hello = s.attach();
                session = s;
                console = new DebugConsole(s);
                console("attached to " + hello.exe() + " (pid " + hello.pid() + ", root " + hello.root()
                        + "), " + String.join(" ", s.caps()) + ". Type 'help' in the debug console.");
                client.initialized();
            } catch (IOException | DebugException | RuntimeException e) {
                throw new CompletionException(fail("attach failed: " + e.getMessage()));
            }
        });
    }

    @Override
    public CompletableFuture<Void> configurationDone(ConfigurationDoneArguments args) {
        refresher = Executors.newSingleThreadScheduledExecutor(r -> {
            java.lang.Thread t = new java.lang.Thread(r, "targetcore-dap-threads");
            t.setDaemon(true);
            return t;
        });
        refresher.scheduleWithFixedDelay(this::refreshThreads, REFRESH_MS, REFRESH_MS, TimeUnit.MILLISECONDS);
        return CompletableFuture.completedFuture(null);
    }

    private void refreshThreads() {
        DebugSession s = session;
        if (s == null) return;
        try {
            List<ThreadInfo> now = DebugConsole.threads(s.pumps());
            var d = DebugConsole.diff(threads, now);
            threads = now;
            d.started().forEach(t -> threadEvent(t, ThreadEventArgumentsReason.STARTED));
            d.exited().forEach(t -> threadEvent(t, ThreadEventArgumentsReason.EXITED));
        } catch (DebugException e) {
            log.println("targetcore-dap: refresh failed: " + e.getMessage());
        }
    }

    private void threadEvent(ThreadInfo t, String reason) {
        ThreadEventArguments e = new ThreadEventArguments();
        e.setThreadId(t.id());
        e.setReason(reason);
        client.thread(e);
    }

    @Override
    public CompletableFuture<ThreadsResponse> threads() {
        return CompletableFuture.supplyAsync(() -> {
            ThreadsResponse r = new ThreadsResponse();
            DebugSession s = session;
            if (s == null) {
                r.setThreads(new Thread[0]);
                return r;
            }
            try {
                threads = DebugConsole.threads(s.pumps());
            } catch (DebugException e) {
                log.println("targetcore-dap: threads: " + e.getMessage());
            }
            r.setThreads(threads.stream().map(t -> {
                Thread th = new Thread();
                th.setId(t.id());
                th.setName(t.name());
                return th;
            }).toArray(Thread[]::new));
            return r;
        });
    }

    @Override
    public CompletableFuture<EvaluateResponse> evaluate(EvaluateArguments args) {
        return CompletableFuture.supplyAsync(() -> {
            DebugConsole c = console;
            if (c == null) throw new CompletionException(fail("not attached"));
            try {
                EvaluateResponse r = new EvaluateResponse();
                r.setResult(c.evaluate(args.getExpression(), trafficListener()));
                r.setVariablesReference(0);
                return r;
            } catch (DebugException e) {
                throw new CompletionException(fail(e.getMessage()));
            }
        });
    }

    private DebugSession.TrafficListener trafficListener() {
        return new DebugSession.TrafficListener() {
            @Override
            public void onTraffic(TrafficEvent e) {
                DebugConsole.Line line = DebugConsole.line(e);
                OutputEventArguments o = output(line.text());
                line.source().ifPresent(loc -> {
                    Source src = new Source();
                    src.setName(loc.file().getFileName().toString());
                    src.setPath(loc.file().toString());
                    o.setSource(src);
                    o.setLine(loc.line());
                });
                client.output(o);
            }

            @Override
            public void onDropped(long count) {
                client.output(output(DebugConsole.dropped(count)));
            }
        };
    }

    @Override
    public CompletableFuture<Void> disconnect(DisconnectArguments args) {
        return CompletableFuture.runAsync(() -> {
            if (refresher != null) refresher.shutdownNow();
            DebugSession s = session;
            session = null;
            console = null;
            if (s != null) s.detach(); // the node keeps running: D1 never terminates it
            client.terminated(new TerminatedEventArguments());
        });
    }

    // ---- D2 and later --------------------------------------------------------------------

    @Override
    public CompletableFuture<Void> pause(PauseArguments args) {
        return notInD1("pause");
    }

    @Override
    public CompletableFuture<ContinueResponse> continue_(ContinueArguments args) {
        return notInD1("continue");
    }

    @Override
    public CompletableFuture<StackTraceResponse> stackTrace(StackTraceArguments args) {
        StackTraceResponse r = new StackTraceResponse();
        r.setStackFrames(new org.eclipse.lsp4j.debug.StackFrame[0]);
        r.setTotalFrames(0);
        return CompletableFuture.completedFuture(r);
    }

    @Override
    public CompletableFuture<SetBreakpointsResponse> setBreakpoints(SetBreakpointsArguments args) {
        // Accepted and reported unverified: message breakpoints arrive in D2.
        SetBreakpointsResponse r = new SetBreakpointsResponse();
        var bps = args.getBreakpoints() == null ? new org.eclipse.lsp4j.debug.SourceBreakpoint[0] : args.getBreakpoints();
        r.setBreakpoints(java.util.Arrays.stream(bps).map(b -> {
            var bp = new org.eclipse.lsp4j.debug.Breakpoint();
            bp.setVerified(false);
            bp.setMessage("message breakpoints are not supported in D1 (observe only)");
            return bp;
        }).toArray(org.eclipse.lsp4j.debug.Breakpoint[]::new));
        return CompletableFuture.completedFuture(r);
    }

    private static <T> CompletableFuture<T> notInD1(String what) {
        return CompletableFuture.failedFuture(fail(what + " is not supported in D1 (observe only)"));
    }

    private static ResponseErrorException fail(String message) {
        return new ResponseErrorException(new ResponseError(ResponseErrorCode.InvalidRequest, message, null));
    }

    private static OutputEventArguments output(String text) {
        OutputEventArguments o = new OutputEventArguments();
        o.setCategory(OutputEventArgumentsCategory.CONSOLE);
        o.setOutput(text + "\n");
        return o;
    }

    private void console(String text) {
        log.println("targetcore-dap: " + text);
        IDebugProtocolClient c = client;
        if (c != null) c.output(output(text));
    }
}
