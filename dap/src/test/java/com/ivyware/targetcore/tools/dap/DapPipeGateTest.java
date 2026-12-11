package com.ivyware.targetcore.tools.dap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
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
 * PLAN-CPP23.md A1 gate: the adapter attaches to Calculator as built today (no change to its
 * code or build) through its kgn-attach pipe, sees its 145 hubs as threads, and follows one key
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
            long hwnd = User32.waitForWindow(calc.pid(), 15);
            List<String> followed = new ArrayList<>();
            for (int cycle = 1; cycle <= KEYS.length; cycle++) {
                followed.add(cycle(cycle, calc, hwnd, KEYS[cycle - 1]));
                assertTrue(calc.isAlive(), "calculator.exe exited after detach " + cycle);
            }
            System.out.println("A1 gate: followed key presses:\n" + String.join("\n", followed));
        } finally {
            User32.close(calc);
        }
    }

    private String cycle(int n, Process calc, long hwnd, char key) throws Throwable {
        try (DapAttachGateTest.Adapter a = DapAttachGateTest.Adapter.open()) {
            a.dap.initialize(new InitializeRequestArguments()).get(10, TimeUnit.SECONDS);
            a.dap.attach(Map.of("pid", calc.pid())).get(30, TimeUnit.SECONDS);
            assertTrue(a.client.initialized.await(5, TimeUnit.SECONDS), "cycle " + n + ": no initialized event");
            assertTrue(a.text().contains("attached to ") && a.text().contains("calculator.exe")
                    && a.text().contains("kgn-attach 1"), a.text());
            a.dap.configurationDone(new ConfigurationDoneArguments()).get(5, TimeUnit.SECONDS);

            Thread[] threads = a.dap.threads().get(10, TimeUnit.SECONDS).getThreads();
            List<String> names = Arrays.stream(threads).map(Thread::getName).toList();
            assertEquals(HUBS, threads.length, "cycle " + n + ": hubs as threads");
            assertEquals(HUBS, Arrays.stream(threads).mapToInt(Thread::getId).distinct().count(), "distinct thread IDs");
            assertTrue(names.contains("calc [calc::router_hub]") && names.contains("calc.alu [calc::alu_hub]"), names.toString());

            assertTrue(eval(a.dap, "watch on").startsWith("watching"));
            User32.postChar(hwnd, key);
            String keyHub = "calc.keyboard.key_" + key;
            String handled = waitForLine(a, l -> l.startsWith("→ calc.alu handle key ") && l.contains("(" + keyHub + " -> calc.alu"), 15);
            if (handled == null) fail("cycle " + n + ": calc.alu never handled the key; adapter output:\n" + a.text());

            String follow = eval(a.dap, "follow key");
            System.out.println("cycle " + n + " follow key:\n" + follow);
            assertTrue(follow.startsWith("key {payload=" + key + "} from " + keyHub + " to calc.alu, 2 hop(s), handled at calc.alu"), follow);
            List<String> hops = follow.lines().skip(1).map(l -> l.strip().replaceAll("^#\\d+\\s+", "").replaceAll("\\s+", " ")).toList();
            assertEquals(List.of(keyHub + " send next calc.keyboard", "calc.keyboard forward next calc",
                    "calc forward next calc.alu", "calc.alu handle"), hops, "the key's hops");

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

    /** The few user32 calls the test needs: find calculator.exe's window, post it a key, close it. */
    static final class User32 {
        static final int WM_CHAR = 0x0102;
        static final int WM_CLOSE = 0x0010;
        static final Linker LINKER = Linker.nativeLinker();
        static final SymbolLookup USER32 = SymbolLookup.libraryLookup("user32", Arena.global());
        static final MethodHandle FIND_WINDOW_EX = fn("FindWindowExW", FunctionDescriptor.of(ValueLayout.ADDRESS,
                ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
        static final MethodHandle GET_PID = fn("GetWindowThreadProcessId", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS, ValueLayout.ADDRESS));
        static final MethodHandle POST = fn("PostMessageW", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG));

        private static MethodHandle fn(String name, FunctionDescriptor d) {
            return LINKER.downcallHandle(USER32.find(name).orElseThrow(), d);
        }

        /** The P2PeerCalculatorShell window of process {@code pid}. */
        static long waitForWindow(long pid, int seconds) throws Throwable {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment cls = arena.allocateFrom("P2PeerCalculatorShell", java.nio.charset.StandardCharsets.UTF_16LE);
                MemorySegment owner = arena.allocate(ValueLayout.JAVA_INT);
                while (System.nanoTime() < deadline) {
                    MemorySegment w = MemorySegment.NULL;
                    while (true) {
                        w = (MemorySegment) FIND_WINDOW_EX.invokeExact(MemorySegment.NULL, w, cls, MemorySegment.NULL);
                        if (w.address() == 0) break;
                        int tid = (int) GET_PID.invokeExact(w, owner);
                        if (tid != 0 && owner.get(ValueLayout.JAVA_INT, 0) == (int) pid) return w.address();
                    }
                    java.lang.Thread.sleep(100);
                }
            }
            throw new AssertionError("no P2PeerCalculatorShell window for pid " + pid + " within " + seconds + " s");
        }

        static void postChar(long hwnd, char c) throws Throwable {
            int ok = (int) POST.invokeExact(MemorySegment.ofAddress(hwnd), WM_CHAR, (long) c, 0L);
            assertTrue(ok != 0, "PostMessageW(WM_CHAR) failed");
        }

        /** Asks the window to close, as a user would; kills the process if it does not exit. */
        static void close(Process p) throws Exception {
            if (!p.isAlive()) return;
            try {
                long hwnd = waitForWindow(p.pid(), 2);
                int ignored = (int) POST.invokeExact(MemorySegment.ofAddress(hwnd), WM_CLOSE, 0L, 0L);
            } catch (Throwable t) {
                // no window: fall through to the kill
            }
            if (!p.waitFor(10, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                p.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }
}
