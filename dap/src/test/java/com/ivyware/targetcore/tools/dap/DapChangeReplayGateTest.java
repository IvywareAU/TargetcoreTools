package com.ivyware.targetcore.tools.dap;

import static com.ivyware.targetcore.tools.dap.DapBreakGateTest.attachArgs;
import static com.ivyware.targetcore.tools.dap.DapBreakGateTest.bp;
import static com.ivyware.targetcore.tools.dap.DapBreakGateTest.cont;
import static com.ivyware.targetcore.tools.dap.DapBreakGateTest.hex;
import static com.ivyware.targetcore.tools.dap.DapBreakGateTest.setBreakpoints;
import static com.ivyware.targetcore.tools.dap.DapBreakGateTest.stack;
import static com.ivyware.targetcore.tools.dap.DapBreakGateTest.vars;
import static com.ivyware.targetcore.tools.debug.AlexTestNode.ALEX;
import static com.ivyware.targetcore.tools.debug.AlexTestNode.DEBUG_PORT;
import static com.ivyware.targetcore.tools.debug.AlexTestNode.FLAGGED;
import static com.ivyware.targetcore.tools.debug.AlexTestNode.NODE_PORT;
import static com.ivyware.targetcore.tools.debug.AlexTestNode.UNFLAGGED;
import static com.ivyware.targetcore.tools.debug.AlexTestNode.listening;
import static com.ivyware.targetcore.tools.debug.AlexTestNode.waitFor;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.ivyware.targetcore.tools.dap.DapAttachGateTest.Adapter;
import com.ivyware.targetcore.tools.debug.AlexTestNode;
import com.ivyware.targetcore.tools.debug.TargetcoreDebugLink;
import com.ivyware.targetcore.tools.debug.TraceFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.eclipse.lsp4j.debug.ConfigurationDoneArguments;
import org.eclipse.lsp4j.debug.DisconnectArguments;
import org.eclipse.lsp4j.debug.EvaluateArguments;
import org.eclipse.lsp4j.debug.InitializeRequestArguments;
import org.eclipse.lsp4j.debug.ScopesArguments;
import org.eclipse.lsp4j.debug.SetVariableArguments;
import org.eclipse.lsp4j.debug.StackFrame;
import org.eclipse.lsp4j.debug.StoppedEventArguments;
import org.eclipse.lsp4j.debug.Thread;
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Phase 5's gate (D3): on AlexTest with the flagged Targetcore.dll and P2P_DEBUG_HUB_WRITE=1,
 * edit a held message so its handler gets the edited text, inject a message from the debug
 * console, record traffic from that node, then replay the trace into a fresh node, which
 * handles the same messages in the same order.
 */
class DapChangeReplayGateTest {
    static final Map<String, String> WRITE = Map.of("P2P_DEBUG_HUB_WRITE", "1");

    @TempDir Path tmp;

    @Test
    void editInjectRecordAndReplayIntoAFreshNode() throws Exception {
        assumeTrue(Files.isRegularFile(ALEX.resolve("AlexTest.exe")), "no AlexTest.exe in " + ALEX + " (SKIPPED, not passed)");
        assumeTrue(Files.isRegularFile(FLAGGED.resolve("Targetcore.dll")), "no flagged Targetcore.dll (SKIPPED, not passed)");
        if (listening(NODE_PORT) || listening(DEBUG_PORT)) {
            fail("port " + NODE_PORT + " or " + DEBUG_PORT + " is already in use: stop the other AlexTest or node first");
        }
        Path stateDir = tmp.resolve("adapter");
        Path sec = tmp.resolve("sec");
        Files.createDirectories(sec);
        TargetcoreDebugLink.initNative(UNFLAGGED);
        Files.writeString(sec.resolve("allow.txt"), TargetcoreDebugLink.identity(stateDir).allowLine() + "\n");
        Path nodePub = sec.resolve("debug.key.pub");
        Path trace = tmp.resolve("traces").resolve("alex.trace");

        // ---- node A: edit, inject, record -------------------------------------------------
        try (AlexTestNode node = AlexTestNode.start(tmp.resolve("nodeA"), FLAGGED, sec, WRITE)) {
            waitFor(() -> Files.isRegularFile(nodePub) && listening(DEBUG_PORT), 15, "node A's debug hub; stderr:\n" + node.stderr());
            try (Adapter a = Adapter.open()) {
                IDebugProtocolServer dap = a.dap;
                assertTrue(dap.initialize(new InitializeRequestArguments()).get(10, TimeUnit.SECONDS).getSupportsSetVariable());
                dap.attach(attachArgs(nodePub, stateDir)).get(120, TimeUnit.SECONDS);
                assertTrue(a.client.initialized.await(5, TimeUnit.SECONDS));
                assertTrue(a.text().contains("break step image edit inject"), a.text());
                dap.configurationDone(new ConfigurationDoneArguments()).get(5, TimeUnit.SECONDS);
                Thread[] threads = dap.threads().get(10, TimeUnit.SECONDS).getThreads();
                int serverPump = Arrays.stream(threads).filter(t -> t.getName().startsWith("AlexTest.Server pump "))
                        .mapToInt(Thread::getId).findFirst().orElseThrow(() -> new AssertionError(Arrays.toString(threads)));

                // 1. Edit: hold gate-1, change its text to edited-1 in the Variables view, release it.
                setBreakpoints(dap, bp("P2Pmsg_BCast@AlexTest.Server", null, null));
                assertEquals(0, AlexTestNode.send("gate-1"));
                StoppedEventArguments st = a.client.nextStop();
                assertEquals(serverPump, st.getThreadId());
                StackFrame top = stack(dap, serverPump)[0];
                assertTrue(vars(dap, top, "Fields").getOrDefault("@raw", "").contains(hex("gate-1")));
                var sa = new ScopesArguments();
                sa.setFrameId(top.getId());
                int fieldsRef = Arrays.stream(dap.scopes(sa).get(10, TimeUnit.SECONDS).getScopes())
                        .filter(s -> s.getName().equals("Fields")).findFirst().orElseThrow().getVariablesReference();
                var set = new SetVariableArguments();
                set.setVariablesReference(fieldsRef);
                set.setName("@raw");
                set.setValue("\"edited-1\"");
                String value = dap.setVariable(set).get(15, TimeUnit.SECONDS).getValue();
                System.out.println("gate: @raw after the edit: " + value);
                assertTrue(value.contains(hex("edited-1")), value);
                assertTrue(vars(dap, stack(dap, serverPump)[0], "Fields").get("@raw").contains(hex("edited-1")),
                        "the Variables view shows the edit");
                java.lang.Thread.sleep(500);
                assertFalse(node.received("gate-1") || node.received("edited-1"), "the handler ran while held");
                setBreakpoints(dap);
                cont(dap, serverPump);
                waitFor(() -> node.received("edited-1"), 10, "the handler to get edited-1");
                assertFalse(node.received("gate-1"), "the handler got the original text");

                // 2. Inject from the debug console. AlexTest writes stdout through a pipe buffer that
                //    its connection log lines flush; an injected message has no connection, so its
                //    line shows up with the next client's (checked after step 3).
                String r = eval(dap, "inject AlexTest.Server P2Pmsg_BCast \"injected-1\" from AlexTest.Client");
                assertEquals("injected P2PmsgBCast into AlexTest.Server from AlexTest.Client", r);
                java.lang.Thread.sleep(500); // dispatched before the recording starts

                // 3. Record three messages.
                r = eval(dap, "record " + trace);
                assertTrue(r.startsWith("recording every delivered message to"), r);
                for (String text : List.of("gate-2", "gate-3", "gate-4")) {
                    assertEquals(0, AlexTestNode.send(text));
                    waitFor(() -> node.received(text), 10, "node A to handle " + text);
                }
                waitFor(() -> Files.exists(trace) && TraceFile.read(trace).size() >= 3, 10, "three messages in the trace");
                r = eval(dap, "record stop");
                System.out.println("gate: " + r);
                assertEquals("recorded 3 message(s) to " + trace + " (3 with an image)", r);
                dap.disconnect(new DisconnectArguments()).get(15, TimeUnit.SECONDS);
            }
            List<TraceFile.Entry> entries = TraceFile.read(trace);
            for (TraceFile.Entry e : entries) {
                System.out.println("gate: trace " + e.atMs() + " ms " + e.hub() + " " + e.action() + " " + e.topic()
                        + " " + e.src() + " -> " + e.dst() + ", image " + e.image().length() / 2 + " bytes");
                assertEquals("AlexTest.Server", e.hub());
                assertEquals("P2PmsgBCast", e.topic());
                assertTrue(e.replayable());
            }
            assertEquals(List.of("edited-1", "injected-1", "gate-2", "gate-3", "gate-4"), node.receivedTexts());
            assertEquals(0, node.stop(), "node A exit code");
        }

        // ---- node B: a fresh node, the trace replayed into it ------------------------------
        waitFor(() -> !listening(NODE_PORT) && !listening(DEBUG_PORT), 15, "node A's ports to close");
        try (AlexTestNode node = AlexTestNode.start(tmp.resolve("nodeB"), FLAGGED, sec, WRITE)) {
            waitFor(() -> Files.isRegularFile(nodePub) && listening(DEBUG_PORT), 15, "node B's debug hub; stderr:\n" + node.stderr());
            try (Adapter a = Adapter.open()) {
                IDebugProtocolServer dap = a.dap;
                dap.initialize(new InitializeRequestArguments()).get(10, TimeUnit.SECONDS);
                dap.attach(attachArgs(nodePub, stateDir)).get(120, TimeUnit.SECONDS);
                assertTrue(a.client.initialized.await(5, TimeUnit.SECONDS));
                dap.configurationDone(new ConfigurationDoneArguments()).get(5, TimeUnit.SECONDS);
                assertEquals(List.of(), node.receivedTexts(), "node B starts empty");
                String r = eval(dap, "replay " + trace);
                System.out.println("gate: " + r);
                assertEquals("replayed 3 of 3 message(s) from " + trace, r);
                dap.disconnect(new DisconnectArguments()).get(15, TimeUnit.SECONDS);
            }
            assertTrue(node.alive());
            // Nothing flushes node B's stdout until it exits (see step 2): read it after.
            assertEquals(0, node.stop(), "node B exit code");
            waitFor(() -> node.receivedCount() == 3, 10, "node B's output to show the replayed messages; stdout:\n" + node.stdout());
            assertEquals(List.of("gate-2", "gate-3", "gate-4"), node.receivedTexts(), "same messages, same order");
        }
    }

    private static String eval(IDebugProtocolServer dap, String expr) throws Exception {
        EvaluateArguments a = new EvaluateArguments();
        a.setExpression(expr);
        a.setContext("repl");
        return dap.evaluate(a).get(60, TimeUnit.SECONDS).getResult();
    }
}
