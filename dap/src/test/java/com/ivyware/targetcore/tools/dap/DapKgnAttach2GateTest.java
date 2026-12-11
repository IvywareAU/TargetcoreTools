package com.ivyware.targetcore.tools.dap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.eclipse.lsp4j.debug.ConfigurationDoneArguments;
import org.eclipse.lsp4j.debug.DisconnectArguments;
import org.eclipse.lsp4j.debug.EvaluateArguments;
import org.eclipse.lsp4j.debug.InitializeRequestArguments;
import org.eclipse.lsp4j.debug.OutputEventArguments;
import org.eclipse.lsp4j.debug.Thread;
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer;
import org.junit.jupiter.api.Test;

/**
 * PLAN-CPP23.md A2 gate: kgn-attach 2 from libtargetcore's attach-v2 branch.
 *
 * <ul>
 *   <li>Windows: {@code attach_serve} (the branch's test program) over its pipe answers version 2:
 *       hubs with their pending mail as threads, and the runtime's own events with decoded image
 *       fields. The same agent still serves a v1 client: kademlia-cpp-gui's LiveAttachClient,
 *       run as {@code kgn_gen --attach}.</li>
 *   <li>Linux (the Ubuntu VM): {@code webd}, built from the branch with no change to its code
 *       and started with {@code KGN_ATTACH}, traced through an SSH forward to the agent's socket
 *       while an HTTP request goes through it. Runs only when {@code TARGETCORE_A2_VM} names the
 *       VM ({@code alex@192.168.1.50}); the VM must hold the branch's linux-gcc-debug build in
 *       ~/claude-matrix/a2 and {@code ~/claude-matrix/a2-webd.sh}.</li>
 * </ul>
 */
class DapKgnAttach2GateTest {
    static final Path WORKTREE = Path.of("C:\\_Dev\\_ClaudeCode\\MSCS\\_NextStep\\C++23-attach");
    static final Path ATTACH_SERVE = WORKTREE.resolve("build\\windows-msvc-debug\\libtargetcore\\tests\\attach_serve.exe");
    static final Path KGN_GEN = Path.of("C:\\_Dev\\_ClaudeCode\\kademlia-cpp-gui\\native\\out\\x64\\Debug\\kgn_gen.exe");

    static boolean windows() {
        return System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows");
    }

    // ---- Windows: attach_serve over the pipe ----------------------------------------------

    @Test
    void attachServeAnswersVersionTwoAndStillServesTheV1Client() throws Exception {
        assumeTrue(windows(), "Windows only (SKIPPED)");
        assumeTrue(Files.isRegularFile(ATTACH_SERVE), "attach_serve not built: " + ATTACH_SERVE + " (SKIPPED, not passed)");
        String ep = "kgn-attach-tt-" + ProcessHandle.current().pid();
        Process serve = new ProcessBuilder(ATTACH_SERVE.toString(), ep).redirectErrorStream(true).start();
        try {
            BufferedReader out = new BufferedReader(new InputStreamReader(serve.getInputStream(), StandardCharsets.UTF_8));
            assertEquals("endpoint " + ep, out.readLine());
            assertEquals("ready", out.readLine());

            try (DapAttachGateTest.Adapter a = DapAttachGateTest.Adapter.open()) {
                a.dap.initialize(new InitializeRequestArguments()).get(10, TimeUnit.SECONDS);
                a.dap.attach(Map.of("pipe", ep)).get(30, TimeUnit.SECONDS);
                assertTrue(a.client.initialized.await(5, TimeUnit.SECONDS), "no initialized event");
                assertTrue(a.text().contains("kgn-attach 2") && a.text().contains("pumps"), a.text());
                a.dap.configurationDone(new ConfigurationDoneArguments()).get(5, TimeUnit.SECONDS);

                List<String> names = threadNames(a.dap);
                assertEquals(3, names.size(), names.toString());
                assertTrue(names.stream().anyMatch(n -> n.startsWith("demo.a pump 2 [") && n.contains("queue=")), names.toString());

                assertTrue(eval(a.dap, "watch on").startsWith("watching"));
                String handled = waitForLine(a, l -> l.startsWith("→ demo.a handle Tick {n=")
                        && l.contains("note=from attach_serve") && l.contains("(demo -> demo.a)"), 10);
                if (handled == null) fail("no runtime 'handle' event with decoded fields; output:\n" + a.text());
                String posted = waitForLine(a, l -> l.startsWith("→ demo.a post Tick {n="), 5);
                assertTrue(posted != null, "no runtime 'post' event");
                String program = waitForLine(a, l -> l.startsWith("→ demo.a tick Tick {payload="), 5);
                assertTrue(program != null, "the program's own events reach a v2 client too");
                System.out.println("A2 gate (Windows, pipe): " + handled.strip() + " | " + program.strip());
                String queues = eval(a.dap, "queues");
                assertTrue(queues.contains("demo.a"), queues);
                assertEquals("stopped watching", eval(a.dap, "watch off"));
                a.dap.disconnect(new DisconnectArguments()).get(15, TimeUnit.SECONDS);
                assertTrue(a.client.terminated.await(5, TimeUnit.SECONDS), "no terminated event");
            }
            assertTrue(serve.isAlive(), "attach_serve exited after detach");

            // The v1 client kademlia-cpp-gui ships, against the same agent.
            if (Files.isRegularFile(KGN_GEN)) {
                Process kg = new ProcessBuilder(KGN_GEN.toString(), "--attach", ep, "--watch-ms", "1500")
                        .redirectErrorStream(true).start();
                String json = new String(kg.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(kg.waitFor(30, TimeUnit.SECONDS), "kgn_gen did not finish");
                System.out.println("A2 gate: kgn_gen --attach exit " + kg.exitValue() + ", " + json.length() + " chars");
                assertEquals(0, kg.exitValue(), json);
                for (String want : List.of("demo.a", "demo.b", "Tick")) {
                    assertTrue(json.contains(want), "kgn_gen output lacks " + want + ":\n" + json);
                }
            } else {
                System.out.println("A2 gate: kgn_gen not built at " + KGN_GEN + "; v1 client check SKIPPED");
            }
            assertTrue(serve.isAlive(), "attach_serve exited");
        } finally {
            serve.getOutputStream().close(); // stdin EOF: it stops
            if (!serve.waitFor(10, TimeUnit.SECONDS)) serve.destroyForcibly();
        }
        assertEquals(0, serve.exitValue(), "attach_serve exit code");
    }

    // ---- Linux: webd on the VM through an SSH forward -------------------------------------

    @Test
    void webdOnLinuxIsTracedWithNoChangeToItsCode() throws Exception {
        String vm = System.getenv("TARGETCORE_A2_VM");
        assumeTrue(vm != null && !vm.isBlank(), "TARGETCORE_A2_VM not set (SKIPPED, not passed)");
        String key = System.getenv().getOrDefault("TARGETCORE_A2_VM_KEY",
                Path.of(System.getProperty("user.home"), ".ssh", "id_ed25519_vm").toString());
        int webPort = 18191;
        String home = ssh(vm, key, "echo $HOME").strip();
        String sock = home + "/claude-matrix/a2-run/webd.sock";

        Process webd = new ProcessBuilder(sshArgs(vm, key, "bash ~/claude-matrix/a2-webd.sh " + webPort))
                .redirectErrorStream(true).start();
        Process forward = null;
        try {
            for (int i = 0; i < 100 && !ssh(vm, key, "test -S " + sock + " && echo up || echo down").contains("up"); i++) {
                java.lang.Thread.sleep(200);
            }
            int local = freePort();
            List<String> fwd = new ArrayList<>(List.of("ssh", "-i", key, "-o", "BatchMode=yes", "-o", "ExitOnForwardFailure=yes",
                    "-N", "-L", "127.0.0.1:" + local + ":" + sock, vm));
            forward = new ProcessBuilder(fwd).redirectErrorStream(true).start();

            try (DapAttachGateTest.Adapter a = DapAttachGateTest.Adapter.open()) {
                a.dap.initialize(new InitializeRequestArguments()).get(10, TimeUnit.SECONDS);
                a.dap.attach(Map.of("tcp", "127.0.0.1:" + local)).get(40, TimeUnit.SECONDS);
                assertTrue(a.client.initialized.await(5, TimeUnit.SECONDS), "no initialized event");
                assertTrue(a.text().contains("kgn-attach 2") && a.text().contains("webd"), a.text());
                a.dap.configurationDone(new ConfigurationDoneArguments()).get(5, TimeUnit.SECONDS);

                List<String> names = threadNames(a.dap);
                assertTrue(names.size() >= 3, "webd's hubs as threads: " + names);
                System.out.println("A2 gate (Linux, webd): " + names.size() + " hubs as threads, e.g. "
                        + names.subList(0, Math.min(5, names.size())));

                assertTrue(eval(a.dap, "watch on").startsWith("watching"));
                String body = ssh(vm, key, "curl -s -m 5 http://localhost:" + webPort + "/index.html");
                assertTrue(body.contains("<h1>a2</h1>"), "webd served: " + body);
                String handled = waitForLine(a, l -> l.startsWith("→ ") && l.contains(" handle WebRequest {"), 15);
                if (handled == null) fail("no 'handle WebRequest' event from webd; output:\n" + a.text());
                System.out.println("A2 gate (Linux, webd): " + handled.strip());
                String follow = eval(a.dap, "follow WebRequest");
                System.out.println("A2 gate (Linux, webd) follow WebRequest:\n" + follow);
                assertTrue(follow.startsWith("WebRequest"), follow);
                String types = a.text();
                assertTrue(types.contains(" WebResponse {") || types.contains(" WebRender {") || types.contains(" WebDispatch {"),
                        "the request's later messages: " + types);
                assertEquals("stopped watching", eval(a.dap, "watch off"));
                a.dap.disconnect(new DisconnectArguments()).get(15, TimeUnit.SECONDS);
                assertTrue(a.client.terminated.await(5, TimeUnit.SECONDS), "no terminated event");
            }
            assertTrue(ssh(vm, key, "curl -s -m 5 http://localhost:" + webPort + "/index.html").contains("<h1>a2</h1>"),
                    "webd still serves after the debugger detached");
        } finally {
            if (forward != null) forward.destroy();
            ssh(vm, key, "kill $(cat ~/claude-matrix/a2-run/webd.pid) 2>/dev/null; sleep 1; test -S " + sock + " && echo left || echo gone");
            webd.destroy();
        }
    }

    // ---- helpers ------------------------------------------------------------------------

    static List<String> sshArgs(String vm, String key, String command) {
        return List.of("ssh", "-i", key, "-o", "BatchMode=yes", vm, command);
    }

    static String ssh(String vm, String key, String command) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(sshArgs(vm, key, command)).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor(60, TimeUnit.SECONDS);
        return out;
    }

    static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    static List<String> threadNames(IDebugProtocolServer dap) throws Exception {
        Thread[] threads = dap.threads().get(10, TimeUnit.SECONDS).getThreads();
        return Arrays.stream(threads).map(Thread::getName).toList();
    }

    static String eval(IDebugProtocolServer dap, String expr) throws Exception {
        EvaluateArguments a = new EvaluateArguments();
        a.setExpression(expr);
        a.setContext("repl");
        return dap.evaluate(a).get(10, TimeUnit.SECONDS).getResult();
    }

    static String waitForLine(DapAttachGateTest.Adapter a, Predicate<String> p, int seconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            for (OutputEventArguments o : a.client.output) {
                if (p.test(o.getOutput())) return o.getOutput();
            }
            java.lang.Thread.sleep(50);
        }
        return null;
    }
}
