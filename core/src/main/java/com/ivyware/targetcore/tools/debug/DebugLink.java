package com.ivyware.targetcore.tools.debug;

import com.ivyware.targetcore.tools.debug.Records.Record;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** A connection to one node's debug hub. */
public interface DebugLink extends AutoCloseable {
    /**
     * Sends a request (a wire literal such as {@code DbgHello}) and completes with the reply's
     * records, without the {@code re}/{@code more}/{@code end} framing. Requests are sent one at
     * a time, in call order.
     */
    CompletableFuture<List<Record>> request(String request, String payload);

    /** Receives each {@code DbgTraffic} batch. Called on a link thread; keep it short. */
    void setTrafficListener(Consumer<List<Record>> listener);

    /** Closes the link. Does not send {@code DbgBye}; see {@link DebugSession#detach}. */
    @Override
    void close();
}
