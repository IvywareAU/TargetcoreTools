package com.ivyware.targetcore.tools.debug;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.time.Duration;
import java.util.function.Consumer;

/**
 * A debug link to a C++23 program's attach agent over a stream socket (PLAN-CPP23.md A2):
 *
 * <ul>
 *   <li>the agent's own Unix-domain socket, {@code $XDG_RUNTIME_DIR/kgn-attach-<pid>} on Linux
 *       (attach argument {@code "socket"}); or</li>
 *   <li>TCP to a port that forwards to that socket, e.g. {@code ssh -L 127.0.0.1:7791:/run/user/1000/kgn-attach-1234 host}
 *       from another machine (attach argument {@code "tcp": "127.0.0.1:7791"}). The agent itself
 *       never listens on TCP: the forward is the user's, and so is its authentication.</li>
 * </ul>
 *
 * The protocol is {@link KgnAttach}'s, as on the Windows pipe.
 */
public final class SocketDebugLink extends KgnAttachLink {
    public static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    private final String target;
    private final SocketChannel channel;
    private final Thread reader;

    private SocketDebugLink(String target, SocketChannel channel, Consumer<String> log) {
        super(log);
        this.target = target;
        this.channel = channel;
        this.reader = new Thread(this::readLoop, "kgn-attach-reader " + target);
        this.reader.setDaemon(true);
    }

    /** Connects to the agent's Unix-domain socket at {@code path}. */
    public static SocketDebugLink unix(Path path, Duration timeout, Consumer<String> log) throws IOException {
        return connect(UnixDomainSocketAddress.of(path), path.toString(), timeout, log);
    }

    /** Connects to {@code host:port}, a TCP port forwarded to an agent's socket. */
    public static SocketDebugLink tcp(String hostPort, Duration timeout, Consumer<String> log) throws IOException {
        int colon = hostPort.lastIndexOf(':');
        if (colon <= 0) throw new IOException("\"tcp\" is host:port, not " + hostPort);
        int port;
        try {
            port = Integer.parseInt(hostPort.substring(colon + 1));
        } catch (NumberFormatException e) {
            throw new IOException("\"tcp\" is host:port, not " + hostPort);
        }
        return connect(new InetSocketAddress(hostPort.substring(0, colon), port), "tcp " + hostPort, timeout, log);
    }

    private static SocketDebugLink connect(SocketAddress to, String target, Duration timeout, Consumer<String> log)
            throws IOException {
        long deadline = System.nanoTime() + timeout.toNanos();
        IOException last;
        while (true) {
            SocketChannel ch = to instanceof UnixDomainSocketAddress
                    ? SocketChannel.open(StandardProtocolFamily.UNIX) : SocketChannel.open();
            try {
                ch.connect(to);
                SocketDebugLink link = new SocketDebugLink(target, ch, log);
                link.reader.start();
                return link;
            } catch (IOException e) {
                ch.close();
                last = e;
            }
            if (System.nanoTime() > deadline) {
                throw new IOException("cannot connect to kgn-attach at " + target + ": " + last.getMessage()
                        + " (is the program running with KGN_ATTACH set, or serving targetcore::attach::agent?)", last);
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while connecting to " + target, e);
            }
        }
    }

    @Override
    public String target() {
        return target;
    }

    @Override
    protected synchronized void writeBytes(byte[] line) {
        ByteBuffer b = ByteBuffer.wrap(line);
        try {
            while (b.hasRemaining()) channel.write(b);
        } catch (IOException e) {
            throw new IllegalStateException("cannot write to kgn-attach at " + target + ": " + e.getMessage(), e);
        }
    }

    private void readLoop() {
        ByteBuffer buf = ByteBuffer.allocate(64 * 1024);
        String why = null;
        try {
            while (true) {
                buf.clear();
                int n = channel.read(buf);
                if (n < 0) break;
                feed(buf.array(), 0, n);
            }
        } catch (IOException | RuntimeException e) {
            why = e.getMessage();
        }
        ended(why);
    }

    @Override
    protected void closeTransport() {
        closing = true;
        try {
            channel.close();
        } catch (IOException e) {
            log.accept("closing kgn-attach " + target + ": " + e.getMessage());
        }
    }
}
