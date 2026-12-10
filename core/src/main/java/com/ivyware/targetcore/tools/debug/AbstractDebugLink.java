package com.ivyware.targetcore.tools.debug;

import com.ivyware.targetcore.tools.debug.Records.Record;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * The transport-independent half of a link: one outstanding request at a time, reply
 * reassembly ({@code re <request> <part>} … {@code more} / {@code end}), and traffic dispatch.
 * Subclasses implement {@link #send} and feed every received message to {@link #received}.
 * Received messages are handled on a single link thread, never on the caller's (a native pump).
 */
public abstract class AbstractDebugLink implements DebugLink {
    private record Pending(String request, String payload, CompletableFuture<List<Record>> future) {}

    private final ExecutorService thread = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "targetcore-debug-link");
        t.setDaemon(true);
        return t;
    });
    private final Deque<Pending> queue = new ArrayDeque<>();
    private Pending current;
    private List<Record> assembled = new ArrayList<>();
    private int nextPart = 1;
    private volatile Consumer<List<Record>> trafficListener = r -> { };
    private volatile boolean closed;

    /** Sends one request message to the node. Called on the link thread. */
    protected abstract void send(String request, String payload) throws Exception;

    /** Releases the transport. Called once, from {@link #close}. */
    protected abstract void closeTransport();

    @Override
    public CompletableFuture<List<Record>> request(String request, String payload) {
        CompletableFuture<List<Record>> f = new CompletableFuture<>();
        thread.execute(() -> {
            if (closed) {
                f.completeExceptionally(new IllegalStateException("link closed"));
                return;
            }
            queue.addLast(new Pending(request, payload, f));
            pump();
        });
        return f;
    }

    @Override
    public void setTrafficListener(Consumer<List<Record>> listener) {
        this.trafficListener = listener == null ? r -> { } : listener;
    }

    /** Feeds one message from the node. Safe to call from any thread. */
    protected final void received(String msgId, byte[] data) {
        List<Record> records = Records.parse(data);
        thread.execute(() -> handle(msgId, records));
    }

    private void handle(String msgId, List<Record> records) {
        if (msgId.equals(DebugModel.TRAFFIC)) {
            trafficListener.accept(records);
            return;
        }
        if (!msgId.equals(DebugModel.REPLY) || records.isEmpty()) return;
        Record head = records.getFirst();
        if (current == null || !head.kind().equals("re") || !head.field(0).equals(current.request())
                || head.longField(1) != nextPart) {
            if (current != null) {
                fail(new IllegalStateException("unexpected reply " + head + " while waiting for "
                        + current.request() + " part " + nextPart));
            }
            return;
        }
        Record last = records.getLast();
        boolean more = last.kind().equals("more");
        boolean end = last.kind().equals("end");
        assembled.addAll(records.subList(1, more || end ? records.size() - 1 : records.size()));
        if (more) {
            nextPart++;
            return;
        }
        if (!end) {
            fail(new IllegalStateException("reply to " + current.request() + " has neither more nor end"));
            return;
        }
        List<Record> reply = List.copyOf(assembled);
        Pending done = current;
        reset();
        done.future().complete(reply);
        pump();
    }

    private void fail(Throwable t) {
        Pending done = current;
        reset();
        if (done != null) done.future().completeExceptionally(t);
        pump();
    }

    private void reset() {
        current = null;
        assembled = new ArrayList<>();
        nextPart = 1;
    }

    private void pump() {
        if (current != null || queue.isEmpty()) return;
        current = queue.removeFirst();
        try {
            send(current.request(), current.payload());
        } catch (Exception e) {
            fail(e);
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        thread.execute(() -> {
            IllegalStateException gone = new IllegalStateException("link closed");
            if (current != null) current.future().completeExceptionally(gone);
            queue.forEach(p -> p.future().completeExceptionally(gone));
            queue.clear();
            reset();
        });
        thread.shutdown();
        closeTransport();
    }
}
