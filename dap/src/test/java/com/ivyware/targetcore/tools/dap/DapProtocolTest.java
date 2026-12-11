package com.ivyware.targetcore.tools.dap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.ivyware.targetcore.tools.debug.FakeDebugLink;
import com.ivyware.targetcore.tools.debug.Records;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.eclipse.lsp4j.debug.ConfigurationDoneArguments;
import org.eclipse.lsp4j.debug.ContinueArguments;
import org.eclipse.lsp4j.debug.DisconnectArguments;
import org.eclipse.lsp4j.debug.EvaluateArguments;
import org.eclipse.lsp4j.debug.FunctionBreakpoint;
import org.eclipse.lsp4j.debug.InitializeRequestArguments;
import org.eclipse.lsp4j.debug.NextArguments;
import org.eclipse.lsp4j.debug.OutputEventArguments;
import org.eclipse.lsp4j.debug.PauseArguments;
import org.eclipse.lsp4j.debug.Scope;
import org.eclipse.lsp4j.debug.ScopesArguments;
import org.eclipse.lsp4j.debug.SetFunctionBreakpointsArguments;
import org.eclipse.lsp4j.debug.StackFrame;
import org.eclipse.lsp4j.debug.StackTraceArguments;
import org.eclipse.lsp4j.debug.StoppedEventArguments;
import org.eclipse.lsp4j.debug.TerminatedEventArguments;
import org.eclipse.lsp4j.debug.Thread;
import org.eclipse.lsp4j.debug.Variable;
import org.eclipse.lsp4j.debug.VariablesArguments;
import org.eclipse.lsp4j.debug.launch.DSPLauncher;
import org.eclipse.lsp4j.debug.services.IDebugProtocolClient;
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer;
import org.junit.jupiter.api.Test;

/** The debug adapter over real DAP JSON-RPC, attached to a fake node. */
class DapProtocolTest {
    static final Path LAN = Path.of("C:\\_Dev\\_ClaudeCode\\_MSCS_UseCases\\P2PeerLan");

    static final class Client implements IDebugProtocolClient {
        final List<OutputEventArguments> output = new CopyOnWriteArrayList<>();
        final CountDownLatch initialized = new CountDownLatch(1);
        final CountDownLatch terminated = new CountDownLatch(1);
        volatile CountDownLatch outputs = new CountDownLatch(0);
        final LinkedBlockingQueue<StoppedEventArguments> stopped = new LinkedBlockingQueue<>();

        final List<org.eclipse.lsp4j.debug.ProcessEventArguments> processes = new CopyOnWriteArrayList<>();

        @Override public void initialized() { initialized.countDown(); }
        @Override public void process(org.eclipse.lsp4j.debug.ProcessEventArguments args) { processes.add(args); }
        @Override public void stopped(StoppedEventArguments args) { stopped.add(args); }

        StoppedEventArguments nextStop() throws InterruptedException {
            StoppedEventArguments e = stopped.poll(10, TimeUnit.SECONDS);
            if (e == null) throw new AssertionError("no stopped event");
            return e;
        }
        @Override public void output(OutputEventArguments args) { output.add(args); outputs.countDown(); }
        @Override public void terminated(TerminatedEventArguments args) { terminated.countDown(); }
    }

    @Test
    void attachThreadsConsoleTrafficAndDisconnect() throws Exception {
        assumeTrue(Files.isDirectory(LAN), "corpus folder missing: " + LAN + " (SKIPPED, not passed)");
        FakeDebugLink node = new FakeDebugLink();

        var serverIn = new PipedInputStream(1 << 20);
        var clientOut = new PipedOutputStream(serverIn);
        var clientIn = new PipedInputStream(1 << 20);
        var serverOut = new PipedOutputStream(clientIn);
        var server = new TargetcoreDebugServer((args, log) -> {
            assertEquals(7790, args.port());
            assertEquals("Lan.Debug", args.address());
            return node;
        }, System.err);
        var sl = DSPLauncher.createServerLauncher(server, serverIn, serverOut);
        server.connect(sl.getRemoteProxy());
        sl.startListening();
        Client client = new Client();
        var cl = DSPLauncher.createClientLauncher(client, clientIn, clientOut);
        cl.startListening();
        IDebugProtocolServer dap = cl.getRemoteProxy();

        var caps = dap.initialize(new InitializeRequestArguments()).get(10, TimeUnit.SECONDS);
        assertTrue(caps.getSupportsConfigurationDoneRequest());
        assertTrue(caps.getSupportsFunctionBreakpoints());
        assertTrue(caps.getSupportsConditionalBreakpoints());
        assertTrue(caps.getSupportsHitConditionalBreakpoints());
        dap.attach(Map.of("port", 7790, "address", "Lan.Debug", "sourceRoots", List.of(LAN.toString())))
                .get(60, TimeUnit.SECONDS);
        assertTrue(client.initialized.await(5, TimeUnit.SECONDS));
        // Visual Studio's Debug Adapter Host needs a process event, or the session has no process and no threads.
        assertEquals(1, client.processes.size(), "process event before initialized");
        assertEquals("LanNode.exe", client.processes.getFirst().getName());
        assertEquals(4242, client.processes.getFirst().getSystemProcessId());
        assertEquals("attach", client.processes.getFirst().getStartMethod().toString().toLowerCase(java.util.Locale.ROOT));
        assertTrue(client.output.getFirst().getOutput().contains("attached to C:\\nodes\\LanNode.exe (pid 4242"));
        dap.configurationDone(new ConfigurationDoneArguments()).get(5, TimeUnit.SECONDS);

        // Pumps are threads.
        Thread[] threads = dap.threads().get(10, TimeUnit.SECONDS).getThreads();
        assertEquals(List.of(100, 101, 200, 300), Arrays.stream(threads).map(Thread::getId).toList());
        assertEquals("Lan pump 100 [P2PeerHub::RunHub] queue=3", threads[0].getName());

        // Console commands.
        String pumps = eval(dap, "pumps");
        assertTrue(pumps.contains("P2PeerTarget::RunPump") && pumps.contains("1200"), pumps);
        String queues = eval(dap, "queues");
        assertTrue(queues.contains("Lan.P.Web"), queues);
        String tree = eval(dap, "tree");
        assertTrue(tree.contains("    Lan.P.Web  (LanWebHub)") && tree.contains("3 hubs, 2 links"), tree);
        assertTrue(eval(dap, "nonsense").startsWith("unknown command 'nonsense'"));

        // The traffic tail: decoded fields, linked to the message's definition.
        assertTrue(eval(dap, "watch on").startsWith("watching"));
        int before = client.output.size();
        client.outputs = new CountDownLatch(2);
        node.push(FakeDebugLink.msg(1, "Lan", "dispatch", "LanHello", "corr:uint64=7;claim:bstr=gui-B"),
                Records.record("dropped", 3));
        assertTrue(client.outputs.await(5, TimeUnit.SECONDS));
        OutputEventArguments line = client.output.get(before);
        assertEquals("→ Lan dispatch P2Pmsg_LanHello {corr=7, claim=gui-B}  (Lan.Client -> Lan)\n", line.getOutput());
        assertTrue(line.getSource().getPath().endsWith("LanMsg.h"));
        assertEquals(103, line.getLine());
        assertTrue(client.output.get(before + 1).getOutput().contains("3 traffic event(s) dropped"));

        // D2: a message breakpoint, a stop, its hop stack and fields, a step, continue, pause.
        var fba = new SetFunctionBreakpointsArguments();
        FunctionBreakpoint hello = new FunctionBreakpoint();
        hello.setName("P2Pmsg_LanHello");
        hello.setCondition("corr == 7");
        FunctionBreakpoint nope = new FunctionBreakpoint();
        nope.setName("P2Pmsg_NoSuch");
        fba.setBreakpoints(new FunctionBreakpoint[] {hello, nope});
        var bps = dap.setFunctionBreakpoints(fba).get(30, TimeUnit.SECONDS).getBreakpoints();
        assertTrue(bps[0].isVerified(), bps[0].getMessage());
        assertTrue(bps[0].getSource().getPath().endsWith("LanMsg.h"));
        assertEquals(103, bps[0].getLine());
        assertFalse(bps[1].isVerified());
        assertTrue(bps[1].getMessage().contains("not defined"), bps[1].getMessage());
        assertEquals(List.of("LanHello"), node.breakTopics);

        // corr == 8 fails the condition: the adapter lets it through. A pump holds one message at a time.
        node.pushStop(FakeDebugLink.stop(1, 100, "Lan", "break", "LanHello", "corr:uint64=8"));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!node.requests.contains("DbgResume continue\t100\n")) {
            assertTrue(System.nanoTime() < deadline, "corr == 8 was not let through: " + node.requests);
            java.lang.Thread.sleep(20);
        }
        node.pushStop(FakeDebugLink.stop(2, 100, "Lan", "break", "LanHello", "corr:uint64=7;h/ver:uint64=3"));
        StoppedEventArguments st = client.nextStop();
        assertEquals("function breakpoint", st.getReason());
        assertEquals(100, st.getThreadId());
        assertEquals(List.of(bps[0].getId()), Arrays.asList(st.getHitBreakpointIds()));

        var sta = new StackTraceArguments();
        sta.setThreadId(100);
        StackFrame[] frames = dap.stackTrace(sta).get(30, TimeUnit.SECONDS).getStackFrames();
        assertEquals(3, frames.length, Arrays.toString(frames));
        assertTrue(frames[0].getName().startsWith("LanNode::OnLanHello"), frames[0].getName());
        assertTrue(frames[0].getSource().getPath().endsWith("LanNode.cpp"));
        assertEquals("Lan.Client (origin)", frames[2].getName());

        var sa = new ScopesArguments();
        sa.setFrameId(frames[0].getId());
        Scope[] scopes = dap.scopes(sa).get(10, TimeUnit.SECONDS).getScopes();
        assertEquals(List.of("Fields", "Message"), Arrays.stream(scopes).map(Scope::getName).toList());
        Variable[] fields = vars(dap, scopes[0].getVariablesReference());
        assertEquals(List.of("corr=7", "h={1 fields}"), Arrays.stream(fields).map(v -> v.getName() + "=" + v.getValue()).toList());
        assertEquals("ver=3", Arrays.stream(vars(dap, fields[1].getVariablesReference()))
                .map(v -> v.getName() + "=" + v.getValue()).findFirst().orElseThrow());
        Variable[] msg = vars(dap, scopes[1].getVariablesReference());
        assertEquals("P2Pmsg_LanHello  (\"LanHello\")", msg[0].getValue());

        // Visual Studio: a Watch or a hover names a field of the held message (never a console
        // command), and a Watch value is edited with setExpression.
        assertEquals("3", evaluate(dap, frames[0].getId(), "watch", "h.ver"));
        assertEquals("7", evaluate(dap, frames[0].getId(), "hover", "corr"));
        var bad = assertThrows(java.util.concurrent.ExecutionException.class,
                () -> evaluate(dap, frames[0].getId(), "watch", "inject image Lan Lan.Client Lan LanHello 00"));
        assertTrue(bad.getMessage().contains("is not a field of the held message"), bad.getMessage());
        var se = new org.eclipse.lsp4j.debug.SetExpressionArguments();
        se.setFrameId(frames[0].getId());
        se.setExpression("corr");
        se.setValue("9");
        assertEquals("9", dap.setExpression(se).get(10, TimeUnit.SECONDS).getValue());
        assertEquals("9", evaluate(dap, frames[0].getId(), "watch", "corr"));
        assertTrue(node.requests.stream().anyMatch(r -> r.startsWith("DbgEdit")), node.requests.toString());

        var na = new NextArguments();
        na.setThreadId(100);
        dap.next(na).get(10, TimeUnit.SECONDS);
        assertTrue(node.requests.contains("DbgResume step\t100\n"));
        node.pushStop(FakeDebugLink.stop(3, 100, "Lan", "step", "LanPeerSeen", ""));
        assertEquals("step", client.nextStop().getReason());

        var ca = new ContinueArguments();
        ca.setThreadId(100);
        assertTrue(dap.continue_(ca).get(10, TimeUnit.SECONDS).getAllThreadsContinued());
        assertTrue(node.requests.contains("DbgResume continue\tall\n"));

        dap.pause(new PauseArguments()).get(10, TimeUnit.SECONDS);
        StoppedEventArguments p = client.nextStop();
        assertEquals("pause", p.getReason());
        assertTrue(p.getAllThreadsStopped());
        sta.setThreadId(101);
        assertTrue(dap.stackTrace(sta).get(10, TimeUnit.SECONDS).getStackFrames()[0].getName()
                .contains("no message held yet"), "a paused pump with nothing held waits");
        dap.continue_(ca).get(10, TimeUnit.SECONDS);

        // Disconnect detaches; the node is told and the link closed; the node is not terminated.
        dap.disconnect(new DisconnectArguments()).get(10, TimeUnit.SECONDS);
        assertTrue(client.terminated.await(5, TimeUnit.SECONDS));
        // DbgPumps also comes from the 2 s thread refresh, so it is checked by count, not position.
        // DbgTree also comes from the hop stack (the hub's class), so it is left out like DbgPumps.
        assertEquals(List.of("DbgHello", "DbgWatch 1", "DbgBreak bp\tLanHello\n", "DbgResume continue\t100\n",
                        "DbgResume step\t100\n", "DbgResume continue\tall\n", "DbgPause", "DbgResume continue\tall\n",
                        "DbgWatch 0", "DbgBye"),
                node.requests.stream().filter(r -> !r.equals("DbgPumps") && !r.equals("DbgTree") && !r.startsWith("DbgEdit")).toList());
        assertTrue(node.requests.stream().filter(r -> r.equals("DbgPumps")).count() >= 3, node.requests.toString());
        assertEquals("DbgBye", node.requests.getLast());
        assertTrue(node.closed);
    }

    @Test
    void aV0NodeServesNoBreakpoints() throws Exception {
        FakeDebugLink node = new FakeDebugLink();
        node.breaks = false;
        var serverIn = new PipedInputStream(1 << 20);
        var clientOut = new PipedOutputStream(serverIn);
        var clientIn = new PipedInputStream(1 << 20);
        var serverOut = new PipedOutputStream(clientIn);
        var server = new TargetcoreDebugServer((args, log) -> node, System.err);
        var sl = DSPLauncher.createServerLauncher(server, serverIn, serverOut);
        server.connect(sl.getRemoteProxy());
        sl.startListening();
        Client client = new Client();
        var cl = DSPLauncher.createClientLauncher(client, clientIn, clientOut);
        cl.startListening();
        IDebugProtocolServer dap = cl.getRemoteProxy();
        dap.initialize(new InitializeRequestArguments()).get(10, TimeUnit.SECONDS);
        dap.attach(Map.of("port", 7790, "address", "Lan.Debug")).get(30, TimeUnit.SECONDS);
        assertTrue(client.output.getFirst().getOutput().contains("serves no breakpoints"));

        var fba = new SetFunctionBreakpointsArguments();
        FunctionBreakpoint b = new FunctionBreakpoint();
        b.setName("LanHello");
        fba.setBreakpoints(new FunctionBreakpoint[] {b});
        var bps = dap.setFunctionBreakpoints(fba).get(10, TimeUnit.SECONDS).getBreakpoints();
        assertFalse(bps[0].isVerified());
        ExecutionException pause = assertThrows(ExecutionException.class,
                () -> dap.pause(new PauseArguments()).get(5, TimeUnit.SECONDS));
        assertTrue(pause.getCause().getMessage().contains("serves no breakpoints"));
        assertFalse(node.requests.stream().anyMatch(r -> r.startsWith("DbgBreak") || r.startsWith("DbgPause")));
        dap.disconnect(new DisconnectArguments()).get(10, TimeUnit.SECONDS);
    }

    private static Variable[] vars(IDebugProtocolServer dap, int ref) throws Exception {
        var va = new VariablesArguments();
        va.setVariablesReference(ref);
        return dap.variables(va).get(10, TimeUnit.SECONDS).getVariables();
    }

    private static String eval(IDebugProtocolServer dap, String expr) throws Exception {
        EvaluateArguments a = new EvaluateArguments();
        a.setExpression(expr);
        a.setContext("repl");
        return dap.evaluate(a).get(10, TimeUnit.SECONDS).getResult();
    }

    private static String evaluate(IDebugProtocolServer dap, int frame, String context, String expression) throws Exception {
        var ea = new org.eclipse.lsp4j.debug.EvaluateArguments();
        ea.setFrameId(frame);
        ea.setContext(context);
        ea.setExpression(expression);
        return dap.evaluate(ea).get(10, TimeUnit.SECONDS).getResult();
    }
}
