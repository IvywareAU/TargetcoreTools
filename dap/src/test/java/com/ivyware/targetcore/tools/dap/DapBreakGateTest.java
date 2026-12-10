package com.ivyware.targetcore.tools.dap;

import static com.ivyware.targetcore.tools.dap.DapAttachGateTest.ALEX;
import static com.ivyware.targetcore.tools.dap.DapAttachGateTest.DEBUG_PORT;
import static com.ivyware.targetcore.tools.dap.DapAttachGateTest.FLAGGED;
import static com.ivyware.targetcore.tools.dap.DapAttachGateTest.GATE_HEX;
import static com.ivyware.targetcore.tools.dap.DapAttachGateTest.NODE_DEBUG_ADDRESS;
import static com.ivyware.targetcore.tools.dap.DapAttachGateTest.NODE_PORT;
import static com.ivyware.targetcore.tools.dap.DapAttachGateTest.TARGETCORE_SRC;
import static com.ivyware.targetcore.tools.dap.DapAttachGateTest.UNFLAGGED;
import static com.ivyware.targetcore.tools.dap.DapAttachGateTest.listening;
import static com.ivyware.targetcore.tools.dap.DapAttachGateTest.waitFor;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.ivyware.targetcore.tools.dap.DapAttachGateTest.Adapter;
import com.ivyware.targetcore.tools.debug.AlexTestNode;
import com.ivyware.targetcore.tools.debug.TargetcoreDebugLink;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.eclipse.lsp4j.debug.Breakpoint;
import org.eclipse.lsp4j.debug.ConfigurationDoneArguments;
import org.eclipse.lsp4j.debug.ContinueArguments;
import org.eclipse.lsp4j.debug.DisconnectArguments;
import org.eclipse.lsp4j.debug.FunctionBreakpoint;
import org.eclipse.lsp4j.debug.InitializeRequestArguments;
import org.eclipse.lsp4j.debug.NextArguments;
import org.eclipse.lsp4j.debug.PauseArguments;
import org.eclipse.lsp4j.debug.Scope;
import org.eclipse.lsp4j.debug.ScopesArguments;
import org.eclipse.lsp4j.debug.SetFunctionBreakpointsArguments;
import org.eclipse.lsp4j.debug.StackFrame;
import org.eclipse.lsp4j.debug.StackTraceArguments;
import org.eclipse.lsp4j.debug.StoppedEventArguments;
import org.eclipse.lsp4j.debug.Thread;
import org.eclipse.lsp4j.debug.Variable;
import org.eclipse.lsp4j.debug.VariablesArguments;
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Phase 3's gate: break on a message, inspect it and step it through on a test node. The node is
 * AlexTest (TCP server on 7777, hub AlexTest.Server) beside the Targetcore.dll built with
 * P2P_DEBUG_HUB (debug-hub v1); each message is a separate {@code AlexTest send} client process.
 * The node prints a message when its handler runs, which is how the test sees a message held,
 * stepped or released. Every step goes through the real DAP server over the real Panama link.
 */
class DapBreakGateTest {
    @TempDir Path tmp;

    @Test
    void breakInspectStepContinuePauseAndDetachOnARunningNode() throws Exception {
        assumeTrue(Files.isRegularFile(ALEX.resolve("AlexTest.exe")), "no AlexTest.exe in " + ALEX + " (SKIPPED, not passed)");
        assumeTrue(Files.isRegularFile(FLAGGED.resolve("Targetcore.dll")), "no flagged Targetcore.dll (SKIPPED, not passed)");
        if (listening(NODE_PORT) || listening(DEBUG_PORT)) {
            fail("port " + NODE_PORT + " or " + DEBUG_PORT + " is already in use: stop the other AlexTest or node first");
        }
        Path stateDir = tmp.resolve("adapter");
        Path sec = tmp.resolve("sec");
        Files.createDirectories(sec);
        TargetcoreDebugLink.initNative(UNFLAGGED);
        var me = TargetcoreDebugLink.identity(stateDir);
        Files.writeString(sec.resolve("allow.txt"), me.allowLine() + "\n");
        List<String> sent = new ArrayList<>();

        try (AlexTestNode node = AlexTestNode.start(tmp.resolve("node"), FLAGGED, sec)) {
            Path nodePub = sec.resolve("debug.key.pub");
            waitFor(() -> Files.isRegularFile(nodePub) && listening(DEBUG_PORT), 15, "the node's debug hub; stderr:\n" + node.stderr());

            try (Adapter a = Adapter.open()) {
                IDebugProtocolServer dap = a.dap;
                var caps = dap.initialize(new InitializeRequestArguments()).get(10, TimeUnit.SECONDS);
                assertTrue(caps.getSupportsFunctionBreakpoints());
                dap.attach(attachArgs(nodePub, stateDir)).get(120, TimeUnit.SECONDS);
                assertTrue(a.client.initialized.await(5, TimeUnit.SECONDS));
                assertTrue(a.text().contains("break step"), a.text());
                dap.configurationDone(new ConfigurationDoneArguments()).get(5, TimeUnit.SECONDS);
                Thread[] threads = dap.threads().get(10, TimeUnit.SECONDS).getThreads();
                int serverPump = Arrays.stream(threads).filter(t -> t.getName().startsWith("AlexTest.Server pump "))
                        .mapToInt(Thread::getId).findFirst().orElseThrow(() -> new AssertionError(Arrays.toString(threads)));

                // 1. Break: a message breakpoint on BCast at the server hub holds gate-1 before its handler.
                Breakpoint[] bps = setBreakpoints(dap, bp("P2Pmsg_BCast@AlexTest.Server", null, null));
                assertTrue(bps[0].isVerified(), bps[0].getMessage());
                assertTrue(bps[0].getSource().getPath().endsWith("P2PeerMsg.h"), "the breakpoint links to P2Pmsg_BCast");
                send(sent, "gate-1");
                StoppedEventArguments st = a.client.nextStop();
                assertEquals("function breakpoint", st.getReason());
                assertEquals(serverPump, st.getThreadId());
                assertEquals(List.of(bps[0].getId()), Arrays.asList(st.getHitBreakpointIds()));
                java.lang.Thread.sleep(1000);
                assertFalse(node.received("gate-1"), "gate-1's handler ran while it was held");

                // 2. Inspect: the hop stack and the decoded message.
                StackFrame[] frames = stack(dap, serverPump);
                List<String> names = Arrays.stream(frames).map(StackFrame::getName).toList();
                System.out.println("gate: hop stack of gate-1:\n  " + String.join("\n  ", names));
                assertEquals("P2Pmsg_BCast held at AlexTest.Server (" + action(frames) + ", pump " + serverPump + ")", names.get(1));
                assertTrue(frames[1].getSource().getPath().endsWith("P2PeerMsg.h"));
                assertEquals("AlexTest.Client (origin)", names.getLast());
                Map<String, String> fields = vars(dap, frames[0], "Fields");
                Map<String, String> msg = vars(dap, frames[0], "Message");
                System.out.println("gate: fields " + fields + "\ngate: message " + msg);
                assertTrue(fields.getOrDefault("@raw", "").toLowerCase().contains(GATE_HEX), fields.toString());
                assertEquals("AlexTest.Client", msg.get("src"));
                assertEquals("AlexTest.Server", msg.get("hub"));
                assertTrue(msg.get("topic").startsWith("P2Pmsg_BCast"), msg.toString());

                // 3. Step: with the breakpoint gone, gate-1 is delivered and the pump stops at its next message.
                setBreakpoints(dap);
                next(dap, serverPump);
                waitFor(() -> node.received("gate-1"), 10, "gate-1 to be handled after the step");
                send(sent, "gate-2");
                st = a.client.nextStop();
                assertEquals("step", st.getReason());
                assertEquals(serverPump, st.getThreadId());
                assertTrue(vars(dap, stack(dap, serverPump)[0], "Fields").getOrDefault("@raw", "").contains(hex("gate-2")),
                        "the step stopped at gate-2");
                java.lang.Thread.sleep(1000);
                assertFalse(node.received("gate-2"), "gate-2's handler ran while it was held");
                cont(dap, serverPump);
                waitFor(() -> node.received("gate-2"), 10, "gate-2 after continue");

                // 4. A condition that fails lets the message through; a hit condition stops the Nth.
                setBreakpoints(dap, bp("P2Pmsg_BCast", "src == \"nobody\"", null));
                send(sent, "gate-3");
                waitFor(() -> node.received("gate-3"), 15, "gate-3 to run through a false condition");
                setBreakpoints(dap, bp("P2Pmsg_BCast", "src == \"AlexTest.Client\"", "== 2"));
                send(sent, "gate-4");
                waitFor(() -> node.received("gate-4"), 15, "gate-4, hit 1 of == 2, to run through");
                send(sent, "gate-5");
                st = a.client.nextStop();
                assertEquals("function breakpoint", st.getReason());
                assertTrue(vars(dap, stack(dap, serverPump)[0], "Fields").getOrDefault("@raw", "").contains(hex("gate-5")));
                assertFalse(node.received("gate-5"));
                cont(dap, serverPump);
                waitFor(() -> node.received("gate-5"), 10, "gate-5 after continue");
                assertNull(a.client.stopped.poll(), "no other stop");

                // 5. Pause: every pump stops at its next message.
                setBreakpoints(dap);
                PauseArguments pa = new PauseArguments();
                pa.setThreadId(serverPump);
                dap.pause(pa).get(10, TimeUnit.SECONDS);
                assertEquals("pause", a.client.nextStop().getReason());
                send(sent, "gate-6");
                st = a.client.nextStop();
                assertEquals("pause", st.getReason());
                assertEquals(serverPump, st.getThreadId());
                java.lang.Thread.sleep(1000);
                assertFalse(node.received("gate-6"), "gate-6 ran while paused");
                cont(dap, serverPump);
                waitFor(() -> node.received("gate-6"), 10, "gate-6 after continue");

                // 6. Detach while a message is held: it is delivered, and the breakpoint goes with the adapter.
                setBreakpoints(dap, bp("P2Pmsg_BCast", null, null));
                send(sent, "gate-7");
                assertEquals("function breakpoint", a.client.nextStop().getReason());
                assertFalse(node.received("gate-7"));
                dap.disconnect(new DisconnectArguments()).get(15, TimeUnit.SECONDS);
                waitFor(() -> node.received("gate-7"), 10, "gate-7 to be released by the detach");
            }
            send(sent, "gate-8");
            waitFor(() -> node.received("gate-8"), 15, "gate-8 with no adapter attached");

            for (String text : sent) assertTrue(node.received(text), text + " was never handled");
            assertEquals(sent.size(), node.receivedCount(), "each message handled exactly once");
            System.out.println("gate: " + sent.size() + " messages sent, " + node.receivedCount() + " handled once each");
            assertTrue(node.alive(), "node exited");
            assertFalse(node.stderr().contains("P2P_DEBUG_HUB: not started"), node.stderr());
            assertEquals(0, node.stop(), "node exit code");
        }
    }

    // ---- helpers ---------------------------------------------------------------------------

    private static Map<String, Object> attachArgs(Path nodePub, Path stateDir) {
        Map<String, Object> m = new HashMap<>();
        m.put("host", "127.0.0.1");
        m.put("port", DEBUG_PORT);
        m.put("address", NODE_DEBUG_ADDRESS);
        m.put("nodePublicKey", nodePub.toString());
        m.put("sourceRoots", List.of(TARGETCORE_SRC.toString()));
        m.put("targetcoreDllDir", UNFLAGGED.toString());
        m.put("stateDir", stateDir.toString());
        return m;
    }

    /** Sends one message from a separate AlexTest client process. */
    private static void send(List<String> sent, String text) throws Exception {
        assertEquals(0, DapAttachGateTest.send(text), "AlexTest send " + text);
        sent.add(text);
    }

    private static String hex(String text) {
        return java.util.HexFormat.of().formatHex(text.getBytes(java.nio.charset.StandardCharsets.UTF_16LE));
    }

    private static FunctionBreakpoint bp(String name, String condition, String hit) {
        FunctionBreakpoint b = new FunctionBreakpoint();
        b.setName(name);
        b.setCondition(condition);
        b.setHitCondition(hit);
        return b;
    }

    private static Breakpoint[] setBreakpoints(IDebugProtocolServer dap, FunctionBreakpoint... bps) throws Exception {
        var a = new SetFunctionBreakpointsArguments();
        a.setBreakpoints(bps);
        return dap.setFunctionBreakpoints(a).get(15, TimeUnit.SECONDS).getBreakpoints();
    }

    private static StackFrame[] stack(IDebugProtocolServer dap, int thread) throws Exception {
        var a = new StackTraceArguments();
        a.setThreadId(thread);
        return dap.stackTrace(a).get(15, TimeUnit.SECONDS).getStackFrames();
    }

    /** "dispatch" or "inline", as the hub frame names it. */
    private static String action(StackFrame[] frames) {
        return frames[1].getName().contains("(inline,") ? "inline" : "dispatch";
    }

    private static Map<String, String> vars(IDebugProtocolServer dap, StackFrame frame, String scope) throws Exception {
        var sa = new ScopesArguments();
        sa.setFrameId(frame.getId());
        Scope s = Arrays.stream(dap.scopes(sa).get(10, TimeUnit.SECONDS).getScopes())
                .filter(x -> x.getName().equals(scope)).findFirst().orElseThrow(() -> new AssertionError("no scope " + scope));
        var va = new VariablesArguments();
        va.setVariablesReference(s.getVariablesReference());
        Map<String, String> out = new HashMap<>();
        for (Variable v : dap.variables(va).get(10, TimeUnit.SECONDS).getVariables()) out.put(v.getName(), v.getValue());
        return out;
    }

    private static void next(IDebugProtocolServer dap, int thread) throws Exception {
        var a = new NextArguments();
        a.setThreadId(thread);
        dap.next(a).get(10, TimeUnit.SECONDS);
    }

    private static void cont(IDebugProtocolServer dap, int thread) throws Exception {
        var a = new ContinueArguments();
        a.setThreadId(thread);
        assertTrue(dap.continue_(a).get(10, TimeUnit.SECONDS).getAllThreadsContinued());
    }
}
