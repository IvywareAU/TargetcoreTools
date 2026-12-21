package com.ivyware.targetcore.tools.dap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.ivyware.targetcore.tools.debug.CalcShell;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.eclipse.lsp4j.debug.ConfigurationDoneArguments;
import org.eclipse.lsp4j.debug.DisconnectArguments;
import org.eclipse.lsp4j.debug.EvaluateArguments;
import org.eclipse.lsp4j.debug.InitializeRequestArguments;
import org.eclipse.lsp4j.debug.OutputEventArguments;
import org.eclipse.lsp4j.debug.Thread;
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer;
import org.junit.jupiter.api.Test;

/**
 * PLAN-CPP23.md A1 gate: the adapter attaches to Calculator as built (by its build.ps1, against
 * _NextStep master: kgn-attach 2 since 20 Dec 2026) through its kgn-attach pipe, sees its 145 hubs as threads, and follows one key
 * press hop by hop. Three attach/detach cycles, each with a different key; the program keeps
 * running throughout. The calculator window is on screen for the test's few seconds.
 */
class DapPipeGateTest {
    static final Path CALC_EXE = Path.of("C:\\_Dev\\_ClaudeCode\\_MSCS_UseCases\\Calculator\\build\\windows-msvc-debug\\calculator.exe");
    /** CLAUDE.md, C++23 corpus table: "145 hubs at run time (README)". */
    static final int HUBS = 145;
    static final char[] KEYS = {'7', '8', '9'};

    @Test
    void attachToCalculatorSee145HubsAndFollowAKeyPress() throws Throwable {
        assumeTrue(System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows"), "Windows only (SKIPPED)");
        assumeTrue(Files.isRegularFile(CALC_EXE), "calculator.exe not built: " + CALC_EXE + " (SKIPPED, not passed)");

        Process calc = new ProcessBuilder(CALC_EXE.toString()).directory(CALC_EXE.getParent().toFile()).start();
        try {
            long hwnd = CalcShell.waitForWindow(calc.pid(), 15);
            List<String> followed = new ArrayList<>();
            for (int cycle = 1; cycle <= KEYS.length; cycle++) {
                followed.add(cycle(cycle, calc, hwnd, KEYS[cycle - 1]));
                assertTrue(calc.isAlive(), "calculator.exe exited after detach " + cycle);
            }
            System.out.println("A1 gate: followed key presses:\n" + String.join("\n", followed));
        } finally {
            CalcShell.close(calc);
        }
    }

    private String cycle(int n, Process calc, long hwnd, char key) throws Throwable {
        try (DapAttachGateTest.Adapter a = DapAttachGateTest.Adapter.open()) {
            a.dap.initialize(new InitializeRequestArguments()).get(10, TimeUnit.SECONDS);
            a.dap.attach(Map.of("pid", calc.pid())).get(30, TimeUnit.SECONDS);
            assertTrue(a.client.initialized.await(5, TimeUnit.SECONDS), "cycle " + n + ": no initialized event");
            assertTrue(a.text().contains("attached to ") && a.text().contains("calculator.exe")
                    && a.text().contains("kgn-attach 2"), a.text());
            a.dap.configurationDone(new ConfigurationDoneArguments()).get(5, TimeUnit.SECONDS);

            Thread[] threads = a.dap.threads().get(10, TimeUnit.SECONDS).getThreads();
            List<String> names = Arrays.stream(threads).map(Thread::getName).toList();
            assertEquals(HUBS, threads.length, "cycle " + n + ": hubs as threads");
            assertEquals(HUBS, Arrays.stream(threads).mapToInt(Thread::getId).distinct().count(), "distinct thread IDs");
            assertTrue(names.stream().anyMatch(x -> x.startsWith("calc ")) && names.stream().anyMatch(x -> x.startsWith("calc.alu ")), names.toString());

            assertTrue(eval(a.dap, "watch on").startsWith("watching"));
            CalcShell.postChar(hwnd, key);
            String keyHub = "calc.keyboard.key_" + key;
            String handled = waitForLine(a, l -> l.startsWith("→ calc.alu handle key ") && l.contains("(" + keyHub + " -> calc.alu"), 15);
            if (handled == null) fail("cycle " + n + ": calc.alu never handled the key; adapter output:\n" + a.text());

            String follow = eval(a.dap, "follow key");
            System.out.println("cycle " + n + " follow key:\n" + follow);
            assertTrue(follow.startsWith("key {payload=" + key + "} from " + keyHub + " to calc.alu, 2 hop(s), handled at calc.alu"), follow);
            List<String> hops = follow.lines().skip(1).map(l -> l.strip().replaceAll("^#\\d+\\s+", "").replaceAll("\\s+", " ")).toList();
            // The key hub's send to its parent is the program's own event, the rest the runtime's;
            // each step once. A hub's post is recorded before it runs, so the order is the route's.
            assertEquals(List.of(keyHub + " send next calc.keyboard",
                    "calc.keyboard post", "calc.keyboard handle", "calc.keyboard send next calc",
                    "calc post", "calc handle", "calc send next calc.alu",
                    "calc.alu post", "calc.alu handle"), hops, "the key's hops");

            assertEquals("stopped watching", eval(a.dap, "watch off"));
            a.dap.disconnect(new DisconnectArguments()).get(15, TimeUnit.SECONDS);
            assertTrue(a.client.terminated.await(5, TimeUnit.SECONDS), "cycle " + n + ": no terminated event");
            assertTrue(!a.text().contains("dropped by the node"), "cycle " + n + ": events dropped");
            return follow;
        }
    }

    private static String eval(IDebugProtocolServer dap, String expr) throws Exception {
        EvaluateArguments a = new EvaluateArguments();
        a.setExpression(expr);
        a.setContext("repl");
        return dap.evaluate(a).get(10, TimeUnit.SECONDS).getResult();
    }

    private static String waitForLine(DapAttachGateTest.Adapter a, java.util.function.Predicate<String> p, int seconds)
            throws InterruptedException {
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
