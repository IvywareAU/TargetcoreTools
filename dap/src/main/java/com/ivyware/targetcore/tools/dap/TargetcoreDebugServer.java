package com.ivyware.targetcore.tools.dap;

import com.ivyware.targetcore.tools.debug.AttachArgs;
import com.ivyware.targetcore.tools.debug.BreakController;
import com.ivyware.targetcore.tools.debug.BreakController.StopEvent;
import com.ivyware.targetcore.tools.debug.BreakController.Var;
import com.ivyware.targetcore.tools.debug.DebugConsole;
import com.ivyware.targetcore.tools.debug.DebugConsole.ThreadInfo;
import com.ivyware.targetcore.tools.debug.DebugLink;
import com.ivyware.targetcore.tools.debug.DebugModel;
import com.ivyware.targetcore.tools.debug.DebugModel.Stop;
import com.ivyware.targetcore.tools.debug.DebugSession;
import com.ivyware.targetcore.tools.debug.DebugSession.DebugException;
import com.ivyware.targetcore.tools.debug.DebugSession.TrafficEvent;
import com.ivyware.targetcore.tools.debug.HopStack.Frame;
import com.ivyware.targetcore.tools.debug.MessageBreakpoint;
import com.ivyware.targetcore.tools.debug.TargetcoreDebugLink;
import com.ivyware.targetcore.tools.index.Index;
import com.ivyware.targetcore.tools.index.Indexer;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.lsp4j.debug.Breakpoint;
import org.eclipse.lsp4j.debug.Capabilities;
import org.eclipse.lsp4j.debug.ConfigurationDoneArguments;
import org.eclipse.lsp4j.debug.ContinueArguments;
import org.eclipse.lsp4j.debug.ContinueResponse;
import org.eclipse.lsp4j.debug.DisconnectArguments;
import org.eclipse.lsp4j.debug.EvaluateArguments;
import org.eclipse.lsp4j.debug.EvaluateResponse;
import org.eclipse.lsp4j.debug.FunctionBreakpoint;
import org.eclipse.lsp4j.debug.InitializeRequestArguments;
import org.eclipse.lsp4j.debug.NextArguments;
import org.eclipse.lsp4j.debug.OutputEventArguments;
import org.eclipse.lsp4j.debug.OutputEventArgumentsCategory;
import org.eclipse.lsp4j.debug.PauseArguments;
import org.eclipse.lsp4j.debug.Scope;
import org.eclipse.lsp4j.debug.ScopesArguments;
import org.eclipse.lsp4j.debug.ScopesResponse;
import org.eclipse.lsp4j.debug.SetExpressionArguments;
import org.eclipse.lsp4j.debug.SetExpressionResponse;
import org.eclipse.lsp4j.debug.SetVariableArguments;
import org.eclipse.lsp4j.debug.SetVariableResponse;
import org.eclipse.lsp4j.debug.SetFunctionBreakpointsArguments;
import org.eclipse.lsp4j.debug.SetFunctionBreakpointsResponse;
import org.eclipse.lsp4j.debug.SetBreakpointsArguments;
import org.eclipse.lsp4j.debug.SetBreakpointsResponse;
import org.eclipse.lsp4j.debug.Source;
import org.eclipse.lsp4j.debug.StackFrame;
import org.eclipse.lsp4j.debug.StackTraceArguments;
import org.eclipse.lsp4j.debug.StackTraceResponse;
import org.eclipse.lsp4j.debug.StepInArguments;
import org.eclipse.lsp4j.debug.StepOutArguments;
import org.eclipse.lsp4j.debug.StoppedEventArguments;
import org.eclipse.lsp4j.debug.StoppedEventArgumentsReason;
import org.eclipse.lsp4j.debug.TerminatedEventArguments;
import org.eclipse.lsp4j.debug.Thread;
import org.eclipse.lsp4j.debug.ProcessEventArguments;
import org.eclipse.lsp4j.debug.ProcessEventArgumentsStartMethod;
import org.eclipse.lsp4j.debug.ThreadEventArguments;
import org.eclipse.lsp4j.debug.ThreadEventArgumentsReason;
import org.eclipse.lsp4j.debug.ThreadsResponse;
import org.eclipse.lsp4j.debug.Variable;
import org.eclipse.lsp4j.debug.VariablesArguments;
import org.eclipse.lsp4j.debug.VariablesResponse;
import org.eclipse.lsp4j.debug.services.IDebugProtocolClient;
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer;
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException;
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError;
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode;

/**
 * The TargetCore message debugger: DAP plumbing over {@link DebugSession}, {@link DebugConsole}
 * (D1: pumps are threads, the debug console runs node commands, the traffic tail arrives as
 * output events linked to each message's definition) and {@link BreakController} (D2: function
 * breakpoints on messages, pause, continue, step one message, the hop stack and the held
 * message's fields as variables).
 */
public final class TargetcoreDebugServer implements IDebugProtocolServer {
    /** Opens the link described by the attach arguments. */
    @FunctionalInterface
    public interface LinkFactory {
        DebugLink open(AttachArgs args, java.util.function.Consumer<String> log) throws IOException;
    }

    /** The real link: TargetCore over TCP. */
    public static final LinkFactory TARGETCORE = (a, log) -> a.open(log);

    static final long REFRESH_MS = 2000;

    private final LinkFactory links;
    private final PrintStream log;
    private volatile IDebugProtocolClient client;
    private volatile DebugSession session;
    private volatile DebugConsole console;
    private volatile List<ThreadInfo> threads = List.of();
    private volatile BreakController breaks;
    private volatile Index index;
    private ScheduledExecutorService refresher;
    /** Frame and variable handles, valid until the next resume (DAP's rule). */
    private final Map<Integer, Long> frameThreads = new ConcurrentHashMap<>();
    private final Map<Integer, List<Var>> varRefs = new ConcurrentHashMap<>();
    /** For refs under the Fields scope: the held pump and the path prefix of their variables. */
    private record FieldRef(long thread, String prefix) {}
    private final Map<Integer, FieldRef> fieldRefs = new ConcurrentHashMap<>();
    private final AtomicInteger nextRef = new AtomicInteger(1);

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
        caps.setSupportsFunctionBreakpoints(true);
        caps.setSupportsConditionalBreakpoints(true);
        caps.setSupportsHitConditionalBreakpoints(true);
        caps.setSupportsSetVariable(true);
        caps.setSupportsSetExpression(true); // Visual Studio edits Watch values with setExpression
        return CompletableFuture.completedFuture(caps);
    }

    /**
     * The adapter only attaches. Visual Studio's Debug Adapter Host may send the session's JSON as a
     * launch request, so a launch is the same attach.
     */
    @Override
    public CompletableFuture<Void> launch(Map<String, Object> raw) {
        return attach(raw);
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
                this.index = index;
                session = s;
                console = new DebugConsole(s);
                if (s.canBreak()) breaks = new BreakController(s, index, breakListener());
                console("attached to " + hello.exe() + " (pid " + hello.pid() + ", root " + hello.root()
                        + ", " + a.target() + ", kgn-attach " + hello.version() + "), " + String.join(" ", s.caps()) + ". Type 'help' in the debug console."
                        + (s.canBreak() ? " Message breakpoints: add a function breakpoint P2Pmsg_X or P2Pmsg_X@hub.address."
                                        : " This node serves no breakpoints (observe only)."));
                client.process(processEvent(hello));
                client.initialized();
            } catch (IOException | DebugException | RuntimeException e) {
                throw new CompletionException(fail("attach failed: " + e.getMessage()));
            }
        });
    }

    /**
     * The attached program as a DAP {@code process} event. VS Code ignores it; Visual Studio's Debug
     * Adapter Host shows a session with none as process "[N/A]" with no threads.
     */
    static ProcessEventArguments processEvent(DebugModel.Hello hello) {
        ProcessEventArguments p = new ProcessEventArguments();
        String exe = hello.exe();
        int slash = Math.max(exe.lastIndexOf('\\'), exe.lastIndexOf('/'));
        p.setName(exe.isEmpty() ? "TargetCore node" : exe.substring(slash + 1));
        if (hello.pid() > 0 && hello.pid() <= Integer.MAX_VALUE) p.setSystemProcessId((int) hello.pid());
        p.setIsLocalProcess(true);
        p.setStartMethod(ProcessEventArgumentsStartMethod.ATTACH);
        return p;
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
            List<ThreadInfo> now = DebugConsole.threads(s);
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
                threads = DebugConsole.threads(s);
            } catch (DebugException e) {
                log.println("targetcore-dap: threads: " + e.getMessage());
            }
            // In id order, which is the tree's order: the node lists them from a map.
            r.setThreads(threads.stream().sorted(java.util.Comparator.comparingInt(ThreadInfo::id)).map(t -> {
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
        if (!isConsole(args.getContext())) return evaluateField(args);
        if (!"repl".equals(args.getContext()) && heldField(args).isPresent()) return evaluateField(args);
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

    /**
     * The debug console sends {@code repl} (VS Code) or nothing. Every other context (watch, hover,
     * clipboard, variables: Visual Studio re-evaluates watches at each stop and hovers any
     * identifier) names a field of the held message and never runs a console command.
     */
    static boolean isConsole(String context) {
        return context == null || context.isEmpty() || context.equals("repl");
    }

    /**
     * The field of the held message that an expression names, in the frame's thread. Visual Studio
     * sends no context when a Locals value is opened for editing (an evaluate of the variable's
     * name), so with no context a field name reads the field and anything else runs as a command.
     */
    private java.util.Optional<com.ivyware.targetcore.tools.debug.DebugModel.Field> heldField(EvaluateArguments args) {
        BreakController b = breaks;
        Long thread = args.getFrameId() == null ? null : frameThreads.get(args.getFrameId());
        if (b == null || thread == null || args.getExpression() == null) return java.util.Optional.empty();
        return b.field(thread, args.getExpression());
    }

    private CompletableFuture<EvaluateResponse> evaluateField(EvaluateArguments args) {
        return CompletableFuture.supplyAsync(() -> {
            var f = heldField(args);
            if (f.isEmpty()) throw new CompletionException(fail(args.getExpression() + " is not a field of the held message"));
            EvaluateResponse r = new EvaluateResponse();
            r.setResult(f.get().value());
            if (!f.get().type().isEmpty()) r.setType(f.get().type());
            r.setVariablesReference(0);
            return r;
        });
    }

    /** A Watch value edited in Visual Studio: the same edit as setVariable, by field path. */
    @Override
    public CompletableFuture<SetExpressionResponse> setExpression(SetExpressionArguments args) {
        return CompletableFuture.supplyAsync(() -> {
            BreakController b = breaks;
            Long thread = args.getFrameId() == null ? null : frameThreads.get(args.getFrameId());
            if (b == null || thread == null || b.field(thread, args.getExpression()).isEmpty()) {
                throw new CompletionException(fail("only a held message's fields can be set"));
            }
            String path = BreakController.fieldPath(args.getExpression());
            try {
                Stop n = b.edit(thread, path, args.getValue());
                SetExpressionResponse r = new SetExpressionResponse();
                n.fields().stream().filter(f -> f.path().equals(path)).findFirst().ifPresentOrElse(f -> {
                    r.setValue(f.value());
                    r.setType(f.type());
                }, () -> r.setValue(args.getValue()));
                return r;
            } catch (DebugException e) {
                throw new CompletionException(fail("set " + path + ": " + e.getMessage()));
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
                    o.setSource(source(loc.file()));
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
            BreakController b = breaks;
            DebugConsole c = console;
            session = null;
            console = null;
            breaks = null;
            if (c != null) c.close(); // ends a recording (D3)
            if (b != null) b.close();
            // The node keeps running: the adapter never terminates it. DbgBye clears the breakpoints
            // and resumes every held pump (debug-hub-v1 §2).
            if (s != null) s.detach();
            client.terminated(new TerminatedEventArguments());
        });
    }

    // ---- D2: break and step ----------------------------------------------------------------

    private BreakController.Listener breakListener() {
        return new BreakController.Listener() {
            @Override
            public void stopped(StopEvent e) {
                StoppedEventArguments a = new StoppedEventArguments();
                a.setReason(switch (e.reason()) {
                    case BREAKPOINT -> StoppedEventArgumentsReason.FUNCTION_BREAKPOINT;
                    case STEP -> StoppedEventArgumentsReason.STEP;
                    case PAUSE -> StoppedEventArgumentsReason.PAUSE;
                });
                a.setThreadId((int) e.thread());
                a.setDescription(e.description());
                a.setText(e.description());
                if (!e.breakpoints().isEmpty()) a.setHitBreakpointIds(e.breakpoints().toArray(Integer[]::new));
                a.setAllThreadsStopped(false);
                client.stopped(a);
                console("stopped: " + e.description());
            }

            @Override
            public void problem(String text) {
                console(text);
            }
        };
    }

    private BreakController requireBreaks() {
        BreakController b = breaks;
        if (b == null) {
            throw new CompletionException(fail(session == null ? "not attached"
                    : "this node serves no breakpoints: build it with P2P_DEBUG_HUB and leave P2P_DEBUG_HUB_HOLD unset"));
        }
        return b;
    }

    @Override
    public CompletableFuture<SetFunctionBreakpointsResponse> setFunctionBreakpoints(SetFunctionBreakpointsArguments args) {
        return CompletableFuture.supplyAsync(() -> {
            FunctionBreakpoint[] in = args.getBreakpoints() == null ? new FunctionBreakpoint[0] : args.getBreakpoints();
            SetFunctionBreakpointsResponse r = new SetFunctionBreakpointsResponse();
            BreakController b = breaks;
            if (b == null) {
                r.setBreakpoints(java.util.Arrays.stream(in).map(f -> unverified(session == null ? "not attached"
                        : "this node serves no breakpoints (observe only)")).toArray(Breakpoint[]::new));
                return r;
            }
            try {
                List<MessageBreakpoint> bps = b.setBreakpoints(java.util.Arrays.stream(in)
                        .map(f -> new BreakController.Request(f.getName(), f.getCondition(), f.getHitCondition()))
                        .toList());
                r.setBreakpoints(bps.stream().map(this::breakpoint).toArray(Breakpoint[]::new));
                return r;
            } catch (DebugException e) {
                throw new CompletionException(fail("breakpoints: " + e.getMessage()));
            }
        });
    }

    private Breakpoint breakpoint(MessageBreakpoint m) {
        Breakpoint bp = new Breakpoint();
        bp.setId(m.id());
        bp.setVerified(m.verified());
        if (!m.verified()) {
            bp.setMessage(m.error().orElse("unverified"));
            return bp;
        }
        bp.setMessage("breaks on wire topic \"" + m.topic() + "\"" + m.hub().map(h -> " at " + h).orElse(""));
        m.definition().ifPresent(d -> {
            bp.setSource(source(d.loc().file()));
            bp.setLine(d.loc().line());
        });
        return bp;
    }

    private static Breakpoint unverified(String why) {
        Breakpoint bp = new Breakpoint();
        bp.setVerified(false);
        bp.setMessage(why);
        return bp;
    }

    @Override
    public CompletableFuture<SetBreakpointsResponse> setBreakpoints(SetBreakpointsArguments args) {
        // Line breakpoints belong to the native debugger running beside this one.
        SetBreakpointsResponse r = new SetBreakpointsResponse();
        var bps = args.getBreakpoints() == null ? new org.eclipse.lsp4j.debug.SourceBreakpoint[0] : args.getBreakpoints();
        r.setBreakpoints(java.util.Arrays.stream(bps)
                .map(b -> unverified("the message debugger breaks on messages: add a function breakpoint "
                        + "P2Pmsg_X or P2Pmsg_X@hub.address (line breakpoints are the native debugger's)"))
                .toArray(Breakpoint[]::new));
        return CompletableFuture.completedFuture(r);
    }

    @Override
    public CompletableFuture<Void> pause(PauseArguments args) {
        return CompletableFuture.runAsync(() -> {
            BreakController b = requireBreaks();
            try {
                b.pause();
            } catch (DebugException e) {
                throw new CompletionException(fail("pause: " + e.getMessage()));
            }
            // DAP wants a stopped event for a pause. Pumps stop as their next message arrives (each
            // then reports its own stop); until then the requested thread shows as waiting.
            StoppedEventArguments a = new StoppedEventArguments();
            a.setReason(StoppedEventArgumentsReason.PAUSE);
            int thread = args.getThreadId() > 0 ? args.getThreadId()
                    : threads.stream().findFirst().map(ThreadInfo::id).orElse(0);
            a.setThreadId(thread);
            a.setAllThreadsStopped(true);
            a.setDescription("paused: each pump stops at its next message");
            client.stopped(a);
        });
    }

    @Override
    public CompletableFuture<ContinueResponse> continue_(ContinueArguments args) {
        return CompletableFuture.supplyAsync(() -> {
            BreakController b = requireBreaks();
            resetHandles();
            try {
                b.continueAll();
            } catch (DebugException e) {
                throw new CompletionException(fail("continue: " + e.getMessage()));
            }
            ContinueResponse r = new ContinueResponse();
            r.setAllThreadsContinued(true);
            return r;
        });
    }

    @Override
    public CompletableFuture<Void> next(NextArguments args) {
        return step(args.getThreadId());
    }

    @Override
    public CompletableFuture<Void> stepIn(StepInArguments args) {
        return step(args.getThreadId());
    }

    /** Step out: deliver the held message and let this pump run on. */
    @Override
    public CompletableFuture<Void> stepOut(StepOutArguments args) {
        return CompletableFuture.runAsync(() -> {
            BreakController b = requireBreaks();
            resetHandles();
            try {
                b.continueThread(args.getThreadId());
            } catch (DebugException e) {
                throw new CompletionException(fail("step out: " + e.getMessage()));
            }
        });
    }

    private CompletableFuture<Void> step(int thread) {
        return CompletableFuture.runAsync(() -> {
            BreakController b = requireBreaks();
            resetHandles();
            try {
                b.step(thread);
            } catch (DebugException e) {
                throw new CompletionException(fail("step: " + e.getMessage()));
            }
        });
    }

    private void resetHandles() {
        frameThreads.clear();
        varRefs.clear();
        fieldRefs.clear();
    }

    @Override
    public CompletableFuture<StackTraceResponse> stackTrace(StackTraceArguments args) {
        return CompletableFuture.supplyAsync(() -> {
            StackTraceResponse r = new StackTraceResponse();
            BreakController b = breaks;
            if (b == null) {
                r.setStackFrames(new StackFrame[0]);
                r.setTotalFrames(0);
                return r;
            }
            long thread = args.getThreadId();
            String pumpName = threads.stream().filter(t -> t.id() == thread).map(ThreadInfo::name).findFirst()
                    .orElse("pump " + thread);
            List<Frame> frames = b.frames(thread, pumpName);
            List<StackFrame> out = new ArrayList<>();
            for (Frame f : frames) {
                StackFrame sf = new StackFrame();
                int id = nextRef.getAndIncrement();
                frameThreads.put(id, thread);
                sf.setId(id);
                sf.setName(f.name());
                f.source().ifPresent(loc -> {
                    sf.setSource(source(loc.file()));
                    sf.setLine(loc.line());
                    sf.setColumn(Math.max(1, loc.column()));
                });
                if (f.source().isEmpty()) sf.setPresentationHint(org.eclipse.lsp4j.debug.StackFramePresentationHint.LABEL);
                out.add(sf);
            }
            r.setStackFrames(out.toArray(StackFrame[]::new));
            r.setTotalFrames(out.size());
            return r;
        });
    }

    @Override
    public CompletableFuture<ScopesResponse> scopes(ScopesArguments args) {
        return CompletableFuture.supplyAsync(() -> {
            ScopesResponse r = new ScopesResponse();
            Long thread = frameThreads.get(args.getFrameId());
            BreakController b = breaks;
            Optional<Stop> s = thread == null || b == null ? Optional.empty() : b.held(thread);
            if (s.isEmpty()) {
                r.setScopes(new Scope[0]);
                return r;
            }
            List<Var> fields = BreakController.fieldVars(s.get());
            Scope fieldScope = scope("Fields", fields, false);
            fieldRefs.put(fieldScope.getVariablesReference(), new FieldRef(thread, ""));
            r.setScopes(new Scope[] {
                    fieldScope,
                    scope("Message", BreakController.messageVars(s.get(), index), false)});
            return r;
        });
    }

    private Scope scope(String name, List<Var> vars, boolean expensive) {
        Scope sc = new Scope();
        sc.setName(name);
        sc.setVariablesReference(ref(vars));
        sc.setNamedVariables(vars.size());
        sc.setExpensive(expensive);
        return sc;
    }

    private int ref(List<Var> vars) {
        int id = nextRef.getAndIncrement();
        varRefs.put(id, vars);
        return id;
    }

    @Override
    public CompletableFuture<VariablesResponse> variables(VariablesArguments args) {
        return CompletableFuture.supplyAsync(() -> {
            VariablesResponse r = new VariablesResponse();
            List<Var> vars = varRefs.getOrDefault(args.getVariablesReference(), List.of());
            FieldRef parent = fieldRefs.get(args.getVariablesReference());
            r.setVariables(vars.stream().map(v -> {
                Variable out = new Variable();
                out.setName(v.name());
                out.setValue(v.value());
                if (!v.type().isEmpty()) out.setType(v.type());
                int child = v.children().isEmpty() ? 0 : ref(v.children());
                if (child != 0 && parent != null) fieldRefs.put(child, new FieldRef(parent.thread(), parent.prefix() + v.name() + "/"));
                out.setVariablesReference(child);
                return out;
            }).toArray(Variable[]::new));
            return r;
        });
    }

    /** D3: a field of a held message is edited before its handler runs (debug-hub-v2 §4). */
    @Override
    public CompletableFuture<SetVariableResponse> setVariable(SetVariableArguments args) {
        return CompletableFuture.supplyAsync(() -> {
            BreakController b = breaks;
            FieldRef at = fieldRefs.get(args.getVariablesReference());
            if (b == null || at == null) throw new CompletionException(fail("only a held message's fields can be set"));
            String path = at.prefix() + args.getName();
            try {
                Stop n = b.edit(at.thread(), path, args.getValue());
                SetVariableResponse r = new SetVariableResponse();
                n.fields().stream().filter(f -> f.path().equals(path)).findFirst().ifPresentOrElse(f -> {
                    r.setValue(f.value());
                    r.setType(f.type());
                }, () -> r.setValue(args.getValue()));
                return r;
            } catch (DebugException e) {
                throw new CompletionException(fail("set " + path + ": " + e.getMessage()));
            }
        });
    }

    private static Source source(Path file) {
        Source src = new Source();
        src.setName(file.getFileName().toString());
        src.setPath(file.toString());
        return src;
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
