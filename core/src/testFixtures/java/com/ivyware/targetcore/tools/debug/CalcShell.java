package com.ivyware.targetcore.tools.debug;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.TimeUnit;

/**
 * The few user32 calls the Calculator gates need: find calculator.exe's window, post it a key,
 * close it. Windows only; shared by dap's A1/A3 gates and lsp's N3 gate.
 */
public final class CalcShell {
    private CalcShell() {}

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
    public static long waitForWindow(long pid, int seconds) throws Throwable {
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
                Thread.sleep(100);
            }
        }
        throw new AssertionError("no P2PeerCalculatorShell window for pid " + pid + " within " + seconds + " s");
    }

    public static void postChar(long hwnd, char c) throws Throwable {
        int ok = (int) POST.invokeExact(MemorySegment.ofAddress(hwnd), WM_CHAR, (long) c, 0L);
        if (ok == 0) throw new AssertionError("PostMessageW(WM_CHAR) failed");
    }

    /** Asks the window to close, as a user would; kills the process if it does not exit. */
    public static void close(Process p) throws Exception {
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
