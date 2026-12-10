package com.ivyware.targetcore.tools.debug;

import com.targetcore.ArmResult;
import com.targetcore.IdResult;
import com.targetcore.P2PMsg;
import com.targetcore.P2PeerConWsa;
import com.targetcore.P2PeerHub;
import com.targetcore.Targetcore;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A debug link over an authenticated TargetCore TCP connection, through the Panama bindings
 * of Targetcore.dll (MSCS_JavaBindings). The adapter runs its own hub,
 * {@value #ADAPTER_ADDRESS}, with its own identity, and dials the node's debug hub.
 */
public final class TargetcoreDebugLink extends AbstractDebugLink {
    public static final String ADAPTER_ADDRESS = "TargetcoreTools.Debugger";
    public static final Path DEFAULT_DLL_DIR = Path.of("C:\\_Dev\\_ClaudeCode\\MSCS\\bin\\Debug64");
    public static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(15);

    /**
     * Where and how to attach.
     *
     * @param nodeAddress   the debug hub's address, e.g. {@code AlexTest.Debug}
     * @param nodePublicKey the node's {@code debug.key.pub}; the adapter trusts that key only
     * @param dllDir        folder holding Targetcore.dll and Msgcore.dll from one build
     * @param stateDir      folder for the adapter's key and allow-lists
     */
    public record Config(String host, int port, String nodeAddress, Path nodePublicKey, Path dllDir, Path stateDir) {
        public static Path defaultStateDir() {
            String base = System.getenv("LOCALAPPDATA");
            Path root = base != null ? Path.of(base) : Path.of(System.getProperty("user.home"));
            return root.resolve("targetcore-tools").resolve("debug");
        }
    }

    private static final Pattern POINT = Pattern.compile("\\b([0-9a-fA-F]{128})\\b");
    private static boolean started;

    private final P2PeerHub hub;
    private final String nodeAddress;
    private boolean spawned;

    private TargetcoreDebugLink(P2PeerHub hub, String nodeAddress) {
        this.hub = hub;
        this.nodeAddress = nodeAddress;
    }

    /** Loads the native libraries from {@code dllDir} and starts Targetcore once per process. */
    @SuppressWarnings("restricted") // loading Targetcore.dll is the point
    public static synchronized void initNative(Path dllDir) {
        if (started) return;
        Path tc = dllDir.resolve("Targetcore.dll");
        if (!Files.isRegularFile(tc)) {
            throw new IllegalStateException("no Targetcore.dll in " + dllDir + " (set targetcoreDllDir)");
        }
        setDllDirectory(dllDir); // so Targetcore.dll's own import of Msgcore.dll resolves there
        // Loading by full path first makes the binding's by-name lookup bind to this module.
        SymbolLookup.libraryLookup(tc, Arena.global());
        Targetcore.startup(64);
        started = true;
    }

    @SuppressWarnings("restricted") // kernel32 SetDllDirectoryW
    private static void setDllDirectory(Path dir) {
        try (Arena a = Arena.ofConfined()) {
            Linker linker = Linker.nativeLinker();
            SymbolLookup k32 = SymbolLookup.libraryLookup("kernel32", Arena.global());
            MethodHandle h = linker.downcallHandle(k32.find("SetDllDirectoryW").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
            MemorySegment s = a.allocateFrom(dir.toAbsolutePath().toString(), StandardCharsets.UTF_16LE);
            int ok = (int) h.invokeExact(s);
            if (ok == 0) throw new IllegalStateException("SetDllDirectoryW failed for " + dir);
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    /** The adapter's identity: its key file, created on first use, and its public point. */
    public record Identity(Path key, String fingerprint, String publicPoint) {
        /** The line the node's {@code allow.txt} needs. */
        public String allowLine() {
            return ADAPTER_ADDRESS + " " + publicPoint;
        }
    }

    /** Creates the adapter key if absent and returns its identity. Needs {@link #initNative}. */
    public static Identity identity(Path stateDir) throws IOException {
        Files.createDirectories(stateDir);
        Path key = stateDir.resolve("adapter.key");
        try (P2PeerHub probe = P2PeerHub.ofUtf8(ADAPTER_ADDRESS)) {
            P2PeerHub.Provisioned p = probe.provisionAuth(key.toString());
            if (!p.ok()) throw new IOException("cannot create or load " + key + ": " + p.result());
            return new Identity(key, p.fingerprint(), publicPoint(Path.of(key + ".pub")));
        }
    }

    /** The 128-hex public point in a {@code .pub} file. */
    public static String publicPoint(Path pub) throws IOException {
        for (String line : Files.readAllLines(pub, StandardCharsets.UTF_8)) {
            int hash = line.indexOf('#');
            if (hash >= 0) line = line.substring(0, hash);
            Matcher m = POINT.matcher(line);
            if (m.find()) return m.group(1);
        }
        throw new IOException("no public point in " + pub);
    }

    /**
     * Connects to a node's debug hub and waits until the authenticated link is up.
     *
     * @throws IOException when the hub will not arm or the link does not come up in time; the
     *                     message says what to fix (usually an allow-list line)
     */
    public static TargetcoreDebugLink connect(Config c, Consumer<String> log) throws IOException {
        if (c.port() < 1 || c.port() > Short.MAX_VALUE) {
            // Targetcore_c.h declares the port as a signed short; a larger port asserts in the library.
            throw new IOException("port " + c.port() + " is outside 1-32767, the range Targetcore's C API accepts");
        }
        initNative(c.dllDir());
        Identity me = identity(c.stateDir());
        Path allow = c.stateDir().resolve("allow-" + c.nodeAddress().replaceAll("[^A-Za-z0-9._-]", "_") + ".txt");
        Files.writeString(allow, "# written by targetcore-tools: the node this adapter attaches to\n"
                + c.nodeAddress() + " " + publicPoint(c.nodePublicKey()) + "\n", StandardCharsets.UTF_8);

        P2PeerHub hub = P2PeerHub.ofUtf8(ADAPTER_ADDRESS);
        boolean ok = false;
        TargetcoreDebugLink link = null;
        try {
            P2PeerHub.Provisioned p = hub.provisionAuth(me.key().toString());
            if (!p.ok()) throw new IOException("adapter key: " + p.result());
            IdResult al = hub.setAllowList(allow.toString());
            if (al != IdResult.OK) throw new IOException("adapter allow-list " + allow + ": " + al);
            hub.requireRevocation(false);
            // One direct hop, already encrypted and authenticated per link: no per-message sealing.
            hub.requireSeal(false);
            ArmResult arm = hub.authArm();
            if (!arm.arms()) throw new IOException("adapter hub will not arm: " + arm);

            TargetcoreDebugLink created = new TargetcoreDebugLink(hub, c.nodeAddress());
            link = created;
            if (!hub.setSink((src, dst, msgId, data) -> {
                created.received(msgId, data);
                return true;
            })) {
                throw new IOException("cannot install the adapter sink");
            }
            if (hub.spawnHub() == 0) throw new IOException("cannot start the adapter hub");
            created.spawned = true;
            P2PeerConWsa con = P2PeerConWsa.clientFactoryUtf8(c.nodeAddress(), c.host(), c.port());
            if (con == null || !hub.postConnection(con, 0)) {
                throw new IOException("cannot create a connection to " + c.host() + ":" + c.port());
            }
            log.accept("dialing " + c.nodeAddress() + " at " + c.host() + ":" + c.port() + " as " + ADAPTER_ADDRESS
                    + " (fingerprint " + me.fingerprint() + ")");
            String noLink = "no authenticated link to " + c.nodeAddress() + " at " + c.host() + ":" + c.port()
                    + " after " + CONNECT_TIMEOUT.toSeconds() + " s. Is the node running with P2P_DEBUG_HUB_PORT="
                    + c.port() + ", and does its allow.txt contain:\n  " + me.allowLine();
            long deadline = System.nanoTime() + CONNECT_TIMEOUT.toNanos();
            while (!hub.connectionExistsUtf8(c.nodeAddress())) {
                if (System.nanoTime() > deadline) throw new IOException(noLink);
                Thread.sleep(50);
            }
            // connectionExists means the connection object exists, not that it logged in: with nothing
            // listening it is true while the client retries. The link is up once the node answers.
            long left = Math.max(1, (deadline - System.nanoTime()) / 1_000_000);
            try {
                created.request(DebugModel.HELLO, "", Duration.ofMillis(left)).get();
            } catch (ExecutionException e) {
                throw new IOException(e.getCause() instanceof TimeoutException ? noLink
                        : "the node's debug hub did not answer DbgHello: " + e.getCause().getMessage());
            }
            ok = true;
            return link;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while connecting");
        } finally {
            if (!ok) shutdown(hub, link != null && link.spawned);
        }
    }

    @Override
    protected void send(String request, String payload) {
        P2PMsg msg = P2PMsg.ofUtf8(ADAPTER_ADDRESS, nodeAddress, request, payload.getBytes(StandardCharsets.UTF_8));
        hub.postMessage(msg);
    }

    @Override
    protected void closeTransport() {
        shutdown(hub, spawned);
    }

    /** Closes the hub. {@code closeHub} on a hub that never started asserts in Debug builds. */
    private static void shutdown(P2PeerHub hub, boolean started) {
        if (started) {
            try {
                hub.closeHub();
            } catch (RuntimeException e) {
                // already closed
            }
        }
        try {
            hub.clearSink();
            hub.close();
        } catch (RuntimeException e) {
            // best effort
        }
    }
}
