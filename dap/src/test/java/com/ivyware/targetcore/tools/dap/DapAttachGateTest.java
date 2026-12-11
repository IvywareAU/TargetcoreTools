package com.ivyware.targetcore.tools.dap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.ivyware.targetcore.tools.debug.AlexTestNode;
import com.ivyware.targetcore.tools.debug.TargetcoreDebugLink;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.eclipse.lsp4j.debug.ConfigurationDoneArguments;
import org.eclipse.lsp4j.debug.DisconnectArguments;
import org.eclipse.lsp4j.debug.EvaluateArguments;
import org.eclipse.lsp4j.debug.InitializeRequestArguments;
import org.eclipse.lsp4j.debug.OutputEventArguments;
import org.eclipse.lsp4j.debug.Thread;
import org.eclipse.lsp4j.debug.launch.DSPLauncher;
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Phase 2's gate: the adapter attaches to and detaches from a running TCP node without
 * disturbing it. The node is AlexTest (a TCP server on 7777, hub AlexTest.Server) beside the
 * Targetcore.dll built with P2P_DEBUG_HUB; the adapter is the real DAP server over the real
 * Panama link. A second test runs the same node on the unflagged DLL: the debug port refuses.
 */
class DapAttachGateTest {
    static final Path ALEX = AlexTestNode.ALEX;
    static final Path FLAGGED = AlexTestNode.FLAGGED;
    static final Path UNFLAGGED = AlexTestNode.UNFLAGGED;
    static final Path TARGETCORE_SRC = AlexTestNode.TARGETCORE_SRC;
    static final int NODE_PORT = AlexTestNode.NODE_PORT;
    static final int DEBUG_PORT = AlexTestNode.DEBUG_PORT;
    static final int CYCLES = 10;
    static final String NODE_DEBUG_ADDRESS = AlexTestNode.NODE_DEBUG_ADDRESS;
    /** "gate-" as AlexTest sends it (UTF-16LE), as the node renders the raw payload in hex. */
    static final String GATE_HEX = HexFormat.of().formatHex("gate-".getBytes(StandardCharsets.UTF_16LE));

    @TempDir Path tmp;

    @Test
    void attachDetachTenTimesWhileTrafficFlows() throws Exception {
        requireInputs(FLAGGED);
        Path stateDir = tmp.resolve("adapter");
        Path sec = tmp.resolve("sec");
        Files.createDirectories(sec);
        TargetcoreDebugLink.initNative(UNFLAGGED);
        var me = TargetcoreDebugLink.identity(stateDir);
        Files.writeString(sec.resolve("allow.txt"), me.allowLine() + "\n");

        try (AlexTestNode node = AlexTestNode.start(tmp.resolve("node"), FLAGGED, sec)) {
            Path nodePub = sec.resolve("debug.key.pub");
            waitFor(() -> Files.isRegularFile(nodePub) && listening(DEBUG_PORT), 15, "the node's debug hub to listen on "
                    + DEBUG_PORT + "; node stderr:\n" + node.stderr());

            try (Sender sender = Sender.start()) {
                List<String> perCycle = new ArrayList<>();
                for (int cycle = 1; cycle <= CYCLES; cycle++) {
                    // The first cycle indexes Targetcore, so traffic lines link to P2Pmsg_ definitions.
                    List<String> roots = cycle == 1 ? List.of(TARGETCORE_SRC.toString()) : List.of();
                    perCycle.add(cycle(cycle, nodePub, stateDir, roots, node));                    assertTrue(node.alive(), "node exited after detach " + cycle);
                }
                System.out.println("gate: per-cycle traffic samples:\n  " + String.join("\n  ", perCycle));

                sender.stopAndWait();
                assertTrue(sender.sent().size() >= CYCLES, "too few sends: " + sender.sent());
                assertEquals(List.of(), sender.failures(), "AlexTest send failures");
                for (String text : sender.sent()) {
                    waitFor(() -> node.received(text), 10, "the node to print " + text);
                }
                assertEquals(sender.sent().size(), node.receivedCount(), "messages the node printed");
                System.out.println("gate: " + sender.sent().size() + " messages sent, "
                        + node.receivedCount() + " received by the node, across " + CYCLES + " attach/detach cycles");
            }
            assertTrue(node.alive(), "node exited");
            assertFalse(node.stderr().contains("P2P_DEBUG_HUB: not started"), node.stderr());
            assertEquals(0, node.stop(), "node exit code");
        }
    }

    /** One attach, threads, watch on, traffic, watch off, disconnect. Returns a sample traffic line. */
    private String cycle(int n, Path nodePub, Path stateDir, List<String> roots, AlexTestNode node) throws Exception {
        try (Adapter a = Adapter.open()) {
            a.dap.initialize(new InitializeRequestArguments()).get(10, TimeUnit.SECONDS);
            a.dap.attach(attachArgs(nodePub, stateDir, roots)).get(60, TimeUnit.SECONDS);
            assertTrue(a.client.initialized.await(5, TimeUnit.SECONDS), "cycle " + n + ": no initialized event");
            assertTrue(a.text().contains("attached to ") && a.text().contains("AlexTest.exe"), a.text());
            a.dap.configurationDone(new ConfigurationDoneArguments()).get(5, TimeUnit.SECONDS);

            Thread[] threads = a.dap.threads().get(10, TimeUnit.SECONDS).getThreads();
            List<String> names = Arrays.stream(threads).map(Thread::getName).toList();
            assertTrue(names.stream().anyMatch(s -> s.startsWith("AlexTest.Server pump ")),
                    "cycle " + n + ": no AlexTest.Server pump in " + names);

            assertTrue(eval(a.dap, "watch on").startsWith("watching"));
            int receivedBefore = node.receivedCount();
            // A message sent while watching shows up with its payload decoded in the node.
            String line = waitForLine(a, l -> l.startsWith("→ AlexTest.Server ") && l.toLowerCase().contains(GATE_HEX), 20);
            if (line == null) {
                fail("cycle " + n + ": no AlexTest.Server traffic carrying a gate message; node printed "
                        + (node.receivedCount() - receivedBefore) + " message(s) meanwhile; adapter output:\n" + a.text()
                        + "\nnode stderr:\n" + node.stderr());
            }
            if (n == 1) {
                OutputEventArguments o = a.lineEvent(line);
                assertTrue(line.contains("P2Pmsg_BCast"), line);
                assertTrue(o.getSource() != null && o.getSource().getPath().endsWith("P2PeerMsg.h"), line);
            }
            assertEquals("stopped watching", eval(a.dap, "watch off"));

            a.dap.disconnect(new DisconnectArguments()).get(15, TimeUnit.SECONDS);
            assertTrue(a.client.terminated.await(5, TimeUnit.SECONDS), "cycle " + n + ": no terminated event");
            assertFalse(a.text().contains("dropped by the node"), "cycle " + n + ": events dropped:\n" + a.text());
            return "cycle " + n + ": " + line.strip();
        }
    }

    @Test
    void unflaggedNodeRefusesTheDebugPortAndKeepsWorking() throws Exception {
        requireInputs(UNFLAGGED);
        Path stateDir = tmp.resolve("adapter");
        Path sec = tmp.resolve("sec");
        Files.createDirectories(sec);
        TargetcoreDebugLink.initNative(UNFLAGGED);
        var me = TargetcoreDebugLink.identity(stateDir);
        Files.writeString(sec.resolve("allow.txt"), me.allowLine() + "\n");

        try (AlexTestNode node = AlexTestNode.start(tmp.resolve("node"), UNFLAGGED, sec)) {
            send("gate-unflagged-1");
            waitFor(() -> node.received("gate-unflagged-1"), 10, "the node to print gate-unflagged-1");

            assertFalse(listening(DEBUG_PORT), "something listens on " + DEBUG_PORT + " with the unflagged DLL");
            assertFalse(Files.exists(sec.resolve("debug.key")), "the unflagged node created a debug key");

            // The adapter dials and gives up with its hint; any valid key will do as the node's.
            try (Adapter a = Adapter.open()) {
                a.dap.initialize(new InitializeRequestArguments()).get(10, TimeUnit.SECONDS);
                Path anyPub = Path.of(me.key() + ".pub");
                ExecutionException e = assertThrows(ExecutionException.class,
                        () -> a.dap.attach(attachArgs(anyPub, stateDir, List.of())).get(60, TimeUnit.SECONDS));
                String why = e.getCause().getMessage();
                assertTrue(why.contains("attach failed: no authenticated link to " + NODE_DEBUG_ADDRESS), why);
                System.out.println("gate (unflagged): " + why.lines().findFirst().orElse(why));
            }

            send("gate-unflagged-2");
            waitFor(() -> node.received("gate-unflagged-2"), 10, "the node to print gate-unflagged-2");
            assertEquals(2, node.receivedCount());
            assertTrue(node.alive());
            assertEquals(0, node.stop(), "node exit code");
        }
    }

    // ---- helpers ---------------------------------------------------------------------------

    private static void requireInputs(Path dllDir) {
        assumeTrue(Files.isRegularFile(ALEX.resolve("AlexTest.exe")), "no AlexTest.exe in " + ALEX + " (SKIPPED, not passed)");
        assumeTrue(Files.isRegularFile(dllDir.resolve("Targetcore.dll")), "no Targetcore.dll in " + dllDir + " (SKIPPED, not passed)");
        if (listening(NODE_PORT) || listening(DEBUG_PORT)) {
            fail("port " + NODE_PORT + " or " + DEBUG_PORT + " is already in use: stop the other AlexTest or node first");
        }
    }

    private static Map<String, Object> attachArgs(Path nodePub, Path stateDir, List<String> roots) {
        Map<String, Object> m = new HashMap<>();
        m.put("host", "127.0.0.1");
        m.put("port", DEBUG_PORT);
        m.put("address", NODE_DEBUG_ADDRESS);
        m.put("nodePublicKey", nodePub.toString());
        m.put("sourceRoots", roots);
        m.put("targetcoreDllDir", UNFLAGGED.toString());
        m.put("stateDir", stateDir.toString());
        return m;
    }

    static boolean listening(int port) {
        return AlexTestNode.listening(port);
    }

    static void waitFor(AlexTestNode.Check c, int seconds, String what) throws Exception {
        AlexTestNode.waitFor(c, seconds, what);
    }

    private static String waitForLine(Adapter a, java.util.function.Predicate<String> p, int seconds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            for (OutputEventArguments o : a.client.output) {
                if (p.test(o.getOutput())) return o.getOutput();
            }
            java.lang.Thread.sleep(100);
        }
        return null;
    }

    private static String eval(IDebugProtocolServer dap, String expr) throws Exception {
        EvaluateArguments a = new EvaluateArguments();
        a.setExpression(expr);
        a.setContext("repl");
        return dap.evaluate(a).get(10, TimeUnit.SECONDS).getResult();
    }

    static int send(String text) throws Exception {
        return AlexTestNode.send(text);
    }

    /** Sends gate-1, gate-2, ... one AlexTest client process at a time until stopped. */
    static final class Sender implements AutoCloseable {
        final AtomicBoolean stop = new AtomicBoolean();
        final List<String> sent = new CopyOnWriteArrayList<>();
        final List<String> failures = new CopyOnWriteArrayList<>();
        final java.lang.Thread thread;

        private Sender() {
            thread = new java.lang.Thread(() -> {
                for (int i = 1; !stop.get(); i++) {
                    String text = "gate-" + i;
                    try {
                        int code = send(text);
                        if (code == 0) sent.add(text);
                        else failures.add(text + " exit " + code);
                    } catch (Exception e) {
                        failures.add(text + " " + e);
                    }
                }
            }, "alextest-sender");
            thread.setDaemon(true);
        }

        static Sender start() {
            Sender s = new Sender();
            s.thread.start();
            return s;
        }

        void stopAndWait() throws InterruptedException {
            stop.set(true);
            thread.join(60_000);
        }

        List<String> sent() {
            return sent;
        }

        List<String> failures() {
            return failures;
        }

        @Override
        public void close() throws InterruptedException {
            stopAndWait();
        }
    }

    /** One DAP client and one adapter, as VS Code runs them for one debug session. */
    static final class Adapter implements AutoCloseable {
        final DapProtocolTest.Client client = new DapProtocolTest.Client();
        final IDebugProtocolServer dap;
        private final List<AutoCloseable> streams = new ArrayList<>();

        private Adapter() throws IOException {
            // java.nio pipes, not java.io's PipedInputStream: that one throws "Write end dead" when
            // its buffer is empty and the thread that last wrote has ended. The adapter writes output
            // events from the kgn-attach reader thread, which ends at a detach; if its "closed" line
            // was the last write, the client's listener died before the disconnect reply came, and
            // the cycle timed out (DapPipeGateTest, about half the runs on 11 Dec 2026).
            java.nio.channels.Pipe toServer = java.nio.channels.Pipe.open();
            java.nio.channels.Pipe toClient = java.nio.channels.Pipe.open();
            var serverIn = java.nio.channels.Channels.newInputStream(toServer.source());
            var clientOut = java.nio.channels.Channels.newOutputStream(toServer.sink());
            var clientIn = java.nio.channels.Channels.newInputStream(toClient.source());
            var serverOut = java.nio.channels.Channels.newOutputStream(toClient.sink());
            streams.addAll(List.of(clientOut, serverOut, serverIn, clientIn));
            var server = new TargetcoreDebugServer(TargetcoreDebugServer.TARGETCORE, System.out);
            var sl = DSPLauncher.createServerLauncher(server, serverIn, serverOut);
            server.connect(sl.getRemoteProxy());
            sl.startListening();
            var cl = DSPLauncher.createClientLauncher(client, clientIn, clientOut);
            cl.startListening();
            dap = cl.getRemoteProxy();
        }

        static Adapter open() throws IOException {
            return new Adapter();
        }

        String text() {
            StringBuilder b = new StringBuilder();
            client.output.forEach(o -> b.append(o.getOutput()));
            return b.toString();
        }

        OutputEventArguments lineEvent(String line) {
            return client.output.stream().filter(o -> o.getOutput().equals(line)).findFirst().orElseThrow();
        }

        @Override
        public void close() {
            if (client.terminated.getCount() > 0) {
                // A failed cycle still detaches, so its link cannot leak into the next one.
                try {
                    dap.disconnect(new DisconnectArguments()).get(15, TimeUnit.SECONDS);
                } catch (Exception e) {
                    // not attached
                }
            }
            for (AutoCloseable c : streams) {
                try {
                    c.close();
                } catch (Exception e) {
                    // closing
                }
            }
        }
    }
}
