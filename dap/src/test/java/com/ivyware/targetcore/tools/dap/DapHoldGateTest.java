package com.ivyware.targetcore.tools.dap;

import static com.ivyware.targetcore.tools.dap.DapBreakGateTest.bp;
import static com.ivyware.targetcore.tools.dap.DapBreakGateTest.cont;
import static com.ivyware.targetcore.tools.dap.DapBreakGateTest.setBreakpoints;
import static com.ivyware.targetcore.tools.dap.DapBreakGateTest.stack;
import static com.ivyware.targetcore.tools.dap.DapBreakGateTest.vars;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.ivyware.targetcore.tools.debug.CalcShell;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.eclipse.lsp4j.debug.ConfigurationDoneArguments;
import org.eclipse.lsp4j.debug.DisconnectArguments;
import org.eclipse.lsp4j.debug.EvaluateArguments;
import org.eclipse.lsp4j.debug.InitializeRequestArguments;
import org.eclipse.lsp4j.debug.NextArguments;
import org.eclipse.lsp4j.debug.OutputEventArguments;
import org.eclipse.lsp4j.debug.ScopesArguments;
import org.eclipse.lsp4j.debug.SetVariableArguments;
import org.eclipse.lsp4j.debug.StackFrame;
import org.eclipse.lsp4j.debug.StoppedEventArguments;
import org.eclipse.lsp4j.debug.Thread;
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer;
import org.junit.jupiter.api.Test;

/**
 * PLAN-CPP23.md A3 gate: "Break on {@code key} at calc.alu, edit it, step it; hubs sharing that
 * worker keep running."
 *
 * <p>The calculator is Calculator's COMMITTED source, exported read-only with {@code git archive}
 * into {@code build/a3-calculator/src} and built there (VS 2026, windows-msvc-debug) against
 * libtargetcore from _NextStep branch {@code attach-hold}, with {@code TARGETCORE_ATTACH_HOLD}
 * and {@code TARGETCORE_ATTACH_WRITE} defined. The copy's CMakeLists.txt adds
 * {@code src/attach.cpp} to its libtargetcore source list (A2's hub_graph links the agent); its
 * code is unchanged. Nothing is built or written in Calculator's own folder. It runs with
 * {@code KGN_ATTACH=1 KGN_ATTACH_WRITE=1}, so the environment's agent serves control on
 * {@code \\.\pipe\kgn-attach-<pid>}.
 *
 * <p>Key 7 stops at calc.alu before its handler; the payload is edited to 9; key 8 is pressed
 * while calc.alu is held, and other hubs on calc.alu's worker keep handling messages; a step runs
 * the edited key and stops at the held 8; the display then reads 98.
 */
class DapHoldGateTest {
    static final Path CALC_EXE = Path.of("C:\\_Dev\\_ClaudeCode\\MSCS\\TargetcoreTools\\build\\a3-calculator\\src\\build\\windows-msvc-debug\\calculator.exe");
    static final int HUBS = 145;

    @Test
    void breakOnKeyAtAluEditItStepItWhileItsWorkerKeepsRunning() throws Throwable {
        assumeTrue(System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows"), "Windows only (SKIPPED)");
        assumeTrue(Files.isRegularFile(CALC_EXE), "gate calculator not built: " + CALC_EXE + " (SKIPPED, not passed)");

        ProcessBuilder pb = new ProcessBuilder(CALC_EXE.toString()).directory(CALC_EXE.getParent().toFile());
        pb.environment().put("KGN_ATTACH", "1");
        pb.environment().put("KGN_ATTACH_WRITE", "1");
        Process calc = pb.start();
        try {
            long hwnd = CalcShell.waitForWindow(calc.pid(), 15);
            gate(calc, hwnd);
            assertTrue(calc.isAlive(), "calculator.exe exited after the detach");
        } finally {
            CalcShell.close(calc);
        }
    }

    private void gate(Process calc, long hwnd) throws Throwable {
        try (DapAttachGateTest.Adapter a = DapAttachGateTest.Adapter.open();
                RawClient raw = new RawClient("\\\\.\\pipe\\kgn-attach-" + calc.pid())) {
            IDebugProtocolServer dap = a.dap;
            var caps = dap.initialize(new InitializeRequestArguments()).get(10, TimeUnit.SECONDS);
            assertTrue(caps.getSupportsFunctionBreakpoints() && caps.getSupportsSetVariable());
            dap.attach(Map.of("pid", calc.pid(), "sourceRoots", List.of(CALC_EXE.getParent().getParent().getParent().toString())))
                    .get(30, TimeUnit.SECONDS);
            assertTrue(a.client.initialized.await(5, TimeUnit.SECONDS), "no initialized event");
            System.out.println("A3 gate: attach output:\n" + a.text());
            assertTrue(a.text().contains("kgn-attach 2"), a.text());
            assertTrue(a.text().contains("break step") && a.text().contains("edit inject"), a.text());
            dap.configurationDone(new ConfigurationDoneArguments()).get(5, TimeUnit.SECONDS);

            Thread[] threads = dap.threads().get(10, TimeUnit.SECONDS).getThreads();
            assertEquals(HUBS, threads.length, "hubs as threads");
            int alu = Arrays.stream(threads).filter(t -> t.getName().startsWith("calc.alu "))
                    .mapToInt(Thread::getId).findFirst().orElseThrow(() -> new AssertionError(Arrays.toString(threads)));

            // The raw client sees what the adapter does not show: each hub's home worker and pending mail.
            Map<String, String[]> pumps0 = raw.pumps();
            String aluWorker = pumps0.get("calc.alu")[4];
            Set<String> sameWorker = new HashSet<>();
            pumps0.forEach((hub, p) -> {
                if (p[4].equals(aluWorker) && !hub.equals("calc.alu")) sameWorker.add(hub);
            });
            System.out.println("A3 gate: calc.alu is on " + aluWorker + " with " + sameWorker.size() + " other hub(s)");
            assertFalse(sameWorker.isEmpty(), "no other hub shares calc.alu's worker: " + pumps0.keySet());

            assertTrue(eval(dap, "watch on").startsWith("watching"));

            // 1. Break on `key` at calc.alu: key 7 stops before its handler.
            var bps = setBreakpoints(dap, bp("key@calc.alu", null, null));
            System.out.println("A3 gate: breakpoint " + bps[0].getMessage() + " verified=" + bps[0].isVerified());
            CalcShell.postChar(hwnd, '7');
            StoppedEventArguments st = a.client.nextStop();
            assertNotNull(st, "no stop for key 7; output:\n" + a.text());
            assertEquals("function breakpoint", st.getReason());
            assertEquals(alu, st.getThreadId(), "stopped on calc.alu's thread");
            StackFrame[] frames = stack(dap, alu);
            System.out.println("A3 gate: hop stack of key 7:\n  "
                    + String.join("\n  ", Arrays.stream(frames).map(StackFrame::getName).toList()));
            // The hop stack: the C++23 handler, the hub, both routers (watch is on), the origin.
            assertEquals(List.of("alu_hub::handle  [m.topic == \"key\"]", "key held at calc.alu (handle, pump " + alu + ")",
                            "routed by calc to calc.alu", "routed by calc.keyboard to calc", "calc.keyboard.key_7 (origin)"),
                    Arrays.stream(frames).map(StackFrame::getName).toList());
            Map<String, String> fields = vars(dap, frames[0], "Fields");
            System.out.println("A3 gate: fields " + fields);
            assertEquals("7", unquote(fieldValue(fields, "payload")), fields.toString());
            java.lang.Thread.sleep(500);
            assertNull(lineWith(a, l -> l.contains("calc.alu handle key")), "calc.alu ran a key while held");

            // 2. Hubs sharing that worker keep running: key 8 goes through the keyboard while
            //    calc.alu is parked, and waits behind the held key in calc.alu's mailbox.
            int mark = a.client.output.size();
            CalcShell.postChar(hwnd, '8');
            assertNotNull(waitForLine(a, mark, l -> l.contains("calc.keyboard.key_8 handle press"), 10),
                    "key_8 never handled its press while calc.alu was held:\n" + a.text());
            assertTrue(waitFor(() -> pending(raw, "calc.alu") == 2, 10), "calc.alu's mailbox: held key 7 and key 8");
            List<String> ranMeanwhile = handledSince(a, mark).stream().filter(sameWorker::contains).distinct().toList();
            System.out.println("A3 gate: hubs on " + aluWorker + " that ran while calc.alu was held: " + ranMeanwhile);
            assertFalse(ranMeanwhile.isEmpty(), "no hub on calc.alu's worker ran while it was held:\n" + a.text());
            assertTrue(raw.parked("calc.alu"), "calc.alu parked");
            assertNull(lineWith(a, l -> l.contains("calc.alu handle key")), "calc.alu ran a key while held");

            // 3. Edit the held key: 7 becomes 9. Visual Studio first fills the Locals edit box
            //    with an evaluate of the field's name that carries no context.
            assertEquals("7", unquote(evalNoContext(dap, "payload", frames[0].getId())), "VS's Locals edit box");
            var sa = new ScopesArguments();
            sa.setFrameId(frames[0].getId());
            int fieldsRef = Arrays.stream(dap.scopes(sa).get(10, TimeUnit.SECONDS).getScopes())
                    .filter(s -> s.getName().equals("Fields")).findFirst().orElseThrow().getVariablesReference();
            var set = new SetVariableArguments();
            set.setVariablesReference(fieldsRef);
            set.setName(fieldName(fields, "payload"));
            set.setValue("9");
            String value = dap.setVariable(set).get(15, TimeUnit.SECONDS).getValue();
            System.out.println("A3 gate: payload after the edit: " + value);
            assertEquals("9", unquote(value));
            assertEquals("9", unquote(fieldValue(vars(dap, stack(dap, alu)[0], "Fields"), "payload")), "the Variables view shows the edit");
            assertEquals("9", unquote(evalNoContext(dap, "payload", stack(dap, alu)[0].getId())), "VS's Locals after the edit");

            // 4. Step: the edited key runs, and calc.alu stops at its next message, key 8.
            setBreakpoints(dap);
            var next = new NextArguments();
            next.setThreadId(alu);
            dap.next(next).get(10, TimeUnit.SECONDS);
            st = a.client.nextStop();
            assertNotNull(st, "no step stop; output:\n" + a.text());
            assertEquals("step", st.getReason());
            assertEquals(alu, st.getThreadId());
            assertEquals("8", unquote(fieldValue(vars(dap, stack(dap, alu)[0], "Fields"), "payload")), "the step stopped at key 8");
            assertNotNull(lineWith(a, l -> l.contains("calc.alu handle key") && l.contains("payload=9")),
                    "calc.alu handled the EDITED key:\n" + a.text());
            assertNull(lineWith(a, l -> l.contains("calc.alu handle key") && l.contains("payload=8")), "key 8 ran while held");

            // 5. Continue: the display reads 98.
            cont(dap, alu);
            String shown = waitForLine(a, 0, l -> l.contains(" handle display ") && l.contains("payload=98"), 10);
            assertNotNull(shown, "the display never read 98:\n" + a.text());
            System.out.println("A3 gate: " + shown.strip());
            assertTrue(waitFor(() -> pending(raw, "calc.alu") == 0 && !raw.parked("calc.alu"), 10), "calc.alu drained");

            assertEquals("stopped watching", eval(dap, "watch off"));
            dap.disconnect(new DisconnectArguments()).get(15, TimeUnit.SECONDS);
            assertTrue(a.client.terminated.await(5, TimeUnit.SECONDS), "no terminated event");
            assertFalse(a.text().contains("dropped by the node"), "events dropped");
        }
    }

    private static void assertNull(Object o, String message) {
        assertTrue(o == null, message + ": " + o);
    }

    /** The field whose name is {@code name} or starts with {@code name:} (a typed path). */
    private static String fieldName(Map<String, String> fields, String name) {
        return fields.keySet().stream().filter(k -> k.equals(name) || k.startsWith(name + ":")).findFirst()
                .orElseThrow(() -> new AssertionError("no field " + name + " in " + fields));
    }

    private static String fieldValue(Map<String, String> fields, String name) {
        return fields.get(fieldName(fields, name));
    }

    private static String unquote(String v) {
        return v != null && v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"") ? v.substring(1, v.length() - 1) : v;
    }

    private static int pending(RawClient raw, String hub) {
        try {
            String[] p = raw.pumps().get(hub);
            return p == null ? -1 : Integer.parseInt(p[6]);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    /** The hubs named by `→ <hub> handle ...` traffic lines from output index {@code from} on. */
    private static List<String> handledSince(DapAttachGateTest.Adapter a, int from) {
        List<String> out = new ArrayList<>();
        List<OutputEventArguments> all = List.copyOf(a.client.output);
        for (int i = from; i < all.size(); i++) {
            String l = all.get(i).getOutput().strip();
            if (!l.startsWith("→ ")) continue;
            String[] w = l.substring(2).split("\\s+");
            if (w.length > 1 && w[1].equals("handle")) out.add(w[0]);
        }
        return out;
    }

    private static String lineWith(DapAttachGateTest.Adapter a, Predicate<String> p) {
        for (OutputEventArguments o : List.copyOf(a.client.output)) {
            if (p.test(o.getOutput())) return o.getOutput();
        }
        return null;
    }

    private static String waitForLine(DapAttachGateTest.Adapter a, int from, Predicate<String> p, int seconds)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            List<OutputEventArguments> all = List.copyOf(a.client.output);
            for (int i = from; i < all.size(); i++) {
                if (p.test(all.get(i).getOutput())) return all.get(i).getOutput();
            }
            java.lang.Thread.sleep(50);
        }
        return null;
    }

    private static boolean waitFor(java.util.function.BooleanSupplier c, int seconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            if (c.getAsBoolean()) return true;
            java.lang.Thread.sleep(50);
        }
        return c.getAsBoolean();
    }

    private static String eval(IDebugProtocolServer dap, String expr) throws Exception {
        EvaluateArguments a = new EvaluateArguments();
        a.setExpression(expr);
        a.setContext("repl");
        return dap.evaluate(a).get(10, TimeUnit.SECONDS).getResult();
    }

    /** An evaluate as Visual Studio sends it to fill a Locals edit box: no context, a frame. */
    private static String evalNoContext(IDebugProtocolServer dap, String expr, int frameId) throws Exception {
        EvaluateArguments a = new EvaluateArguments();
        a.setExpression(expr);
        a.setFrameId(frameId);
        return dap.evaluate(a).get(10, TimeUnit.SECONDS).getResult();
    }

    /**
     * A second kgn-attach client, beside the adapter's, that only asks {@code pumps}: one request
     * at a time on a synchronous pipe handle. Not a controller, so it changes nothing.
     */
    static final class RawClient implements AutoCloseable {
        private final RandomAccessFile pipe;

        RawClient(String path) throws Exception {
            RandomAccessFile p = null;
            for (int i = 0; i < 50 && p == null; i++) {
                try {
                    p = new RandomAccessFile(path, "rw");
                } catch (IOException busy) {
                    java.lang.Thread.sleep(100);
                }
            }
            if (p == null) throw new AssertionError("cannot open " + path);
            pipe = p;
            String hello = line();
            assertTrue(hello.startsWith("hello\tkgn-attach\t1\t"), hello);
            write("hello\t2");
            assertTrue(line().startsWith("hello\tkgn-attach\t2\t"));
            String cap = line();
            assertTrue(cap.contains("\tpumps"), cap);
            assertEquals("end", line());
        }

        /** address -> the `pump` record's fields: uid, uid, address, worker, class, pending, ... (index 4 = worker). */
        synchronized Map<String, String[]> pumps() throws IOException {
            write("pumps");
            Map<String, String[]> out = new HashMap<>();
            for (String l = line(); !l.equals("end"); l = line()) {
                String[] f = l.split("\t", -1);
                if (f[0].equals("pump")) out.put(f[3], f);
            }
            return out;
        }

        /** calc.alu is parked when its pending mail does not drain: the agent marks it in `held`... */
        synchronized boolean parked(String hub) {
            // `held` is a control verb: asking it would make this client a controller. The pumps
            // record is enough: a parked hub keeps mail that never drains, which step 2 checks,
            // and the adapter's stop says which hub it is.
            try {
                String[] p = pumps().get(hub);
                return p != null && Integer.parseInt(p[6]) > 0;
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        }

        private void write(String s) throws IOException {
            pipe.write((s + "\n").getBytes(StandardCharsets.UTF_8));
        }

        private String line() throws IOException {
            StringBuilder b = new StringBuilder();
            for (int c = pipe.read(); c != '\n'; c = pipe.read()) {
                if (c < 0) throw new IOException("pipe closed");
                b.append((char) c);
            }
            return b.toString();
        }

        @Override
        public void close() throws IOException {
            try {
                write("bye");
            } finally {
                pipe.close();
            }
        }
    }
}
