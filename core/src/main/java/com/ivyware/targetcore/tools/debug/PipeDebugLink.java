package com.ivyware.targetcore.tools.debug;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * A debug link to a C++23 program's attach agent over its local named pipe,
 * {@code \\.\pipe\kgn-attach-<pid>} (PLAN-CPP23.md A1, A2). It needs no change to the program:
 * whatever serves {@code targetcore::attach::agent} can be attached. {@link KgnAttach} speaks
 * the protocol; an A2 agent answers version 2, an older one version 1.
 *
 * <p>The pipe is opened for overlapped I/O ({@link AsynchronousFileChannel}): a read is always
 * pending on the reader thread, and a synchronous handle would block every write behind it.
 */
public final class PipeDebugLink extends KgnAttachLink {
    public static final String PIPE_PREFIX = "\\\\.\\pipe\\";
    /** The agent's default endpoint is this prefix and the program's process ID. */
    public static final String ENDPOINT_PREFIX = "kgn-attach-";
    public static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration WRITE_TIMEOUT = Duration.ofSeconds(10);

    private final String endpoint;
    private final AsynchronousFileChannel channel;
    private final Thread reader;

    private PipeDebugLink(String endpoint, AsynchronousFileChannel channel, Consumer<String> log) {
        super(log);
        this.endpoint = endpoint;
        this.channel = channel;
        this.reader = new Thread(this::readLoop, "kgn-attach-reader " + endpoint);
        this.reader.setDaemon(true);
    }

    /** The default endpoint of a process: {@code kgn-attach-<pid>}. */
    public static String endpointOf(long pid) {
        return ENDPOINT_PREFIX + pid;
    }

    /**
     * Connects to {@code \\.\pipe\<endpoint>}, retrying while the pipe does not exist yet or all
     * its instances are busy, for up to {@code timeout}.
     */
    public static PipeDebugLink connect(String endpoint, Duration timeout, Consumer<String> log) throws IOException {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")) {
            throw new IOException("named pipes are Windows only; on Linux attach with \"socket\"");
        }
        String name = endpoint.startsWith(PIPE_PREFIX) ? endpoint.substring(PIPE_PREFIX.length()) : endpoint;
        Path pipe = Path.of(PIPE_PREFIX + name);
        long deadline = System.nanoTime() + timeout.toNanos();
        IOException last = null;
        while (true) {
            try {
                AsynchronousFileChannel ch = AsynchronousFileChannel.open(pipe, StandardOpenOption.READ, StandardOpenOption.WRITE);
                PipeDebugLink link = new PipeDebugLink(name, ch, log);
                link.reader.start();
                return link;
            } catch (IOException e) {
                last = e;
            }
            if (System.nanoTime() > deadline) {
                throw new IOException("cannot open " + pipe + ": " + last.getMessage()
                        + " (is the program running, and does it serve targetcore::attach::agent?)", last);
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while connecting to " + pipe, e);
            }
        }
    }

    /** The pipe name, without {@code \\.\pipe\}. */
    public String endpoint() {
        return endpoint;
    }

    @Override
    public String target() {
        return PIPE_PREFIX + endpoint;
    }

    @Override
    protected synchronized void writeBytes(byte[] line) {
        ByteBuffer b = ByteBuffer.wrap(line);
        try {
            while (b.hasRemaining()) {
                channel.write(b, 0).get(WRITE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted writing to the kgn-attach pipe", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("cannot write to the kgn-attach pipe: " + e.getMessage(), e);
        }
    }

    private void readLoop() {
        ByteBuffer buf = ByteBuffer.allocate(64 * 1024);
        String why = null;
        try {
            while (true) {
                buf.clear();
                int n = channel.read(buf, 0).get();
                if (n < 0) break;
                feed(buf.array(), 0, n);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            why = e.getCause() == null ? e.toString() : e.getCause().getMessage();
        } catch (RuntimeException e) {
            why = e.toString();
        }
        ended(why);
    }

    @Override
    protected void closeTransport() {
        closing = true;
        try {
            channel.close();
        } catch (IOException e) {
            log.accept("closing kgn-attach pipe " + endpoint + ": " + e.getMessage());
        }
    }
}
