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
import java.util.concurrent.TimeUnit;
import org.eclipse.lsp4j.debug.ConfigurationDoneArguments;
import org.eclipse.lsp4j.debug.DisconnectArguments;
import org.eclipse.lsp4j.debug.EvaluateArguments;
import org.eclipse.lsp4j.debug.InitializeRequestArguments;
import org.eclipse.lsp4j.debug.OutputEventArguments;
import org.eclipse.lsp4j.debug.PauseArguments;
import org.eclipse.lsp4j.debug.TerminatedEventArguments;
import org.eclipse.lsp4j.debug.Thread;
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

        @Override public void initialized() { initialized.countDown(); }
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
        dap.attach(Map.of("port", 7790, "address", "Lan.Debug", "sourceRoots", List.of(LAN.toString())))
                .get(60, TimeUnit.SECONDS);
        assertTrue(client.initialized.await(5, TimeUnit.SECONDS));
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

        // D2 requests are refused, not faked.
        ExecutionException pause = assertThrows(ExecutionException.class,
                () -> dap.pause(new PauseArguments()).get(5, TimeUnit.SECONDS));
        assertTrue(pause.getCause().getMessage().contains("not supported in D1"));

        // Disconnect detaches; the node is told and the link closed; the node is not terminated.
        dap.disconnect(new DisconnectArguments()).get(10, TimeUnit.SECONDS);
        assertTrue(client.terminated.await(5, TimeUnit.SECONDS));
        // DbgPumps also comes from the 2 s thread refresh, so it is checked by count, not position.
        assertEquals(List.of("DbgHello", "DbgTree", "DbgWatch 1", "DbgWatch 0", "DbgBye"),
                node.requests.stream().filter(r -> !r.equals("DbgPumps")).toList());
        assertTrue(node.requests.stream().filter(r -> r.equals("DbgPumps")).count() >= 3, node.requests.toString());
        assertEquals("DbgBye", node.requests.getLast());
        assertTrue(node.closed);
    }

    private static String eval(IDebugProtocolServer dap, String expr) throws Exception {
        EvaluateArguments a = new EvaluateArguments();
        a.setExpression(expr);
        a.setContext("repl");
        return dap.evaluate(a).get(10, TimeUnit.SECONDS).getResult();
    }
}
