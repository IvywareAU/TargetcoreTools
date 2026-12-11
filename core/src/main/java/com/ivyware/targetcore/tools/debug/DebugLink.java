package com.ivyware.targetcore.tools.debug;

import com.ivyware.targetcore.tools.debug.Records.Record;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** A connection to one node's debug hub. */
public interface DebugLink extends AutoCloseable {
    /** How long a request waits for its reply, counted from the call. */
    Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

    /**
     * Sends a request (a wire literal such as {@code DbgHello}) and completes with the reply's
     * records, without the {@code re}/{@code more}/{@code end} framing. Requests are sent one at
     * a time, in call order. Completes with a {@link java.util.concurrent.TimeoutException} after
     * {@link #REQUEST_TIMEOUT}; a timed-out request no longer holds up the ones behind it.
     */
    CompletableFuture<List<Record>> request(String request, String payload);

    /** Receives each {@code DbgTraffic} batch. Called on a link thread; keep it short. */
    void setTrafficListener(Consumer<List<Record>> listener);

    /**
     * Receives each {@code DbgStop} batch (v1). Called on the link thread: a listener must not
     * wait there for a reply to a request it sends, since replies arrive on the same thread.
     */
    void setStopListener(Consumer<List<Record>> listener);

    /**
     * True when the other end is a C++23 program's attach agent (kgn-attach over a pipe or
     * socket) rather than a legacy node's debug hub: the two speak one record grammar, but a
     * C++23 message is a msgkernel image, so values and hints differ.
     */
    default boolean isCpp23() {
        return false;
    }

    /** Closes the link. Does not send {@code DbgBye}; see {@link DebugSession#detach}. */
    @Override
    void close();
}
