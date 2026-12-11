package com.ivyware.targetcore.tools.debug;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * The gates' test node: a copy of AlexTest.exe (a TCP server on 7777, hub AlexTest.Server)
 * beside one Targetcore build, with the debug hub on {@link #DEBUG_PORT} when that build has
 * P2P_DEBUG_HUB. Shared by the DAP gates and the LSP live gate.
 */
public final class AlexTestNode implements AutoCloseable {
    public static final Path ALEX = Path.of("C:\\_Dev\\_ClaudeCode\\MSCS\\_Targetcore_UseExamples\\DirectExamples\\out\\x64\\Debug");
    public static final Path FLAGGED = Path.of("C:\\_Dev\\_ClaudeCode\\MSCS\\Targetcore\\out\\x64\\DebugHub");
    public static final Path UNFLAGGED = TargetcoreDebugLink.DEFAULT_DLL_DIR;
    public static final Path TARGETCORE_SRC = Path.of("C:\\_Dev\\_ClaudeCode\\MSCS\\Targetcore");
    public static final int NODE_PORT = 7777;
    public static final int DEBUG_PORT = 7790;
    public static final String NODE_DEBUG_ADDRESS = "AlexTest.Debug";

    private final Process process;
    private final List<String> out = new CopyOnWriteArrayList<>();
    private final StringBuffer err = new StringBuffer();

    private AlexTestNode(Process process) {
        this.process = process;
    }

    /** Copies AlexTest.exe and the DLLs from {@code dllDir} into {@code dir} and starts the server. */
    public static AlexTestNode start(Path dir, Path dllDir, Path sec) throws IOException {
        return start(dir, dllDir, sec, java.util.Map.of());
    }

    /** The same, with more environment variables (e.g. {@code P2P_DEBUG_HUB_WRITE=1}). */
    public static AlexTestNode start(Path dir, Path dllDir, Path sec, java.util.Map<String, String> env) throws IOException {
        Files.createDirectories(dir);
        Files.copy(ALEX.resolve("AlexTest.exe"), dir.resolve("AlexTest.exe"));
        Files.copy(dllDir.resolve("Targetcore.dll"), dir.resolve("Targetcore.dll"));
        Files.copy(dllDir.resolve("Msgcore.dll"), dir.resolve("Msgcore.dll"));
        ProcessBuilder pb = new ProcessBuilder(dir.resolve("AlexTest.exe").toString()).directory(dir.toFile());
        pb.environment().put("P2P_DEBUG_HUB_PORT", String.valueOf(DEBUG_PORT));
        pb.environment().put("P2P_DEBUG_HUB_SEC", sec.toString());
        pb.environment().remove("P2P_DEBUG_HUB_WRITE");
        pb.environment().putAll(env);
        AlexTestNode n = new AlexTestNode(pb.start());
        // AlexTest writes stdout in UTF-16 (_O_U16TEXT); Targetcore writes stderr in the ANSI code page.
        pump(n.process.getInputStream(), StandardCharsets.UTF_16LE, n.out::add);
        pump(n.process.getErrorStream(), Charset.defaultCharset(), l -> n.err.append(l).append('\n'));
        return n;
    }

    private static void pump(InputStream in, Charset cs, Consumer<String> sink) {
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(in, cs))) {
                for (String l; (l = r.readLine()) != null; ) sink.accept(l);
            } catch (IOException e) {
                // the node exited
            }
        }, "alextest-output");
        t.setDaemon(true);
        t.start();
    }

    public boolean alive() {
        return process.isAlive();
    }

    /** True once the server printed the text of a message it handled. */
    public boolean received(String text) {
        return out.contains("  > " + text);
    }

    /** The texts the server handled, in order. */
    public List<String> receivedTexts() {
        return out.stream().filter(l -> l.startsWith("  > ")).map(l -> l.substring(4)).toList();
    }

    public int receivedCount() {
        return (int) out.stream().filter(l -> l.startsWith("[SERVER] BCast from 'AlexTest.Client'")).count();
    }

    /** Everything the node printed on stdout so far. */
    public String stdout() {
        return String.join("\n", out);
    }

    public String stderr() {
        return err.toString();
    }

    /** Presses Enter, as AlexTest's server waits for; returns the exit code. */
    public int stop() throws Exception {
        process.getOutputStream().write('\n');
        process.getOutputStream().flush();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("node did not exit after Enter");
        }
        return process.exitValue();
    }

    @Override
    public void close() {
        if (process.isAlive()) process.destroyForcibly();
    }

    // ---- helpers ---------------------------------------------------------------------------

    public static boolean listening(int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 300);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public interface Check {
        boolean ok() throws Exception;
    }

    /** Polls {@code c} every 100 ms; throws AssertionError after {@code seconds}. */
    public static void waitFor(Check c, int seconds, String what) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!c.ok()) {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out after " + seconds + " s waiting for " + what);
            Thread.sleep(100);
        }
    }

    /** Runs {@code AlexTest send 127.0.0.1 <text>} from AlexTest's own folder; returns its exit code. */
    public static int send(String text) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(ALEX.resolve("AlexTest.exe").toString(), "send", "127.0.0.1", text)
                .directory(ALEX.toFile())
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD);
        pb.environment().keySet().removeIf(k -> k.startsWith("P2P_DEBUG_HUB"));
        Process p = pb.start();
        if (!p.waitFor(30, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            return -1;
        }
        return p.exitValue();
    }
}
