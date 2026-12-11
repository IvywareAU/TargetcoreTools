package com.ivyware.targetcore.tools.debug;

import com.ivyware.targetcore.tools.debug.Records.Record;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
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
    private volatile Consumer<List<Record>> stopListener = r -> { };
    private volatile boolean closed;

    /** Sends one request message to the node. Called on the link thread. */
    protected abstract void send(String request, String payload) throws Exception;

    /** Releases the transport. Called once, from {@link #close}. */
    protected abstract void closeTransport();

    @Override
    public CompletableFuture<List<Record>> request(String request, String payload) {
        return request(request, payload, REQUEST_TIMEOUT);
    }

    /** {@link #request(String, String)} with its own timeout. */
    public CompletableFuture<List<Record>> request(String request, String payload, Duration timeout) {
        CompletableFuture<List<Record>> f = new CompletableFuture<>();
        f.orTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS);
        f.whenComplete((r, t) -> {
            if (t != null) onLinkThread(() -> abandon(f));
        });
        if (!onLinkThread(() -> {
            if (closed) {
                f.completeExceptionally(new IllegalStateException("link closed"));
                return;
            }
            queue.addLast(new Pending(request, payload, f));
            pump();
        })) {
            f.completeExceptionally(new IllegalStateException("link closed"));
        }
        return f;
    }

    private boolean onLinkThread(Runnable r) {
        try {
            thread.execute(r);
            return true;
        } catch (RejectedExecutionException e) {
            return false; // closed
        }
    }

    /** Forgets a request that timed out or was cancelled; its reply, if it comes, is ignored. */
    private void abandon(CompletableFuture<List<Record>> f) {
        if (current != null && current.future() == f) {
            trace("abandoned " + current.request());
            abandoned(current.request());
            reset();
            pump();
        } else {
            queue.removeIf(p -> p.future() == f);
        }
    }

    /**
     * The request just sent was abandoned (timed out or cancelled) before its reply came. Called on
     * the link thread, before the next request is sent. A protocol whose answers carry no request
     * name (kgn-attach) uses it to recognise the late answer and to stop work still queued for it.
     */
    protected void abandoned(String request) { }

    @Override
    public void setTrafficListener(Consumer<List<Record>> listener) {
        this.trafficListener = listener == null ? r -> { } : listener;
    }

    @Override
    public void setStopListener(Consumer<List<Record>> listener) {
        this.stopListener = listener == null ? r -> { } : listener;
    }

    /** {@code -Dtargetcore.debug.trace=true} prints every request and received message to stderr. */
    static final boolean TRACE = Boolean.getBoolean("targetcore.debug.trace");

    static void trace(String what) {
        if (TRACE) System.err.println("targetcore-link " + System.currentTimeMillis() % 100000 + " " + what);
    }

    /** Feeds one message from the node. Safe to call from any thread. */
    protected final void received(String msgId, byte[] data) {
        List<Record> records = Records.parse(data);
        if (TRACE) {
            trace("<- " + msgId + " " + records.size() + " record(s): "
                    + records.stream().limit(3).map(Record::toString).toList());
        }
        thread.execute(() -> handle(msgId, records));
    }

    private void handle(String msgId, List<Record> records) {
        if (msgId.equals(DebugModel.TRAFFIC)) {
            trafficListener.accept(records);
            return;
        }
        if (msgId.equals(DebugModel.STOP)) {
            stopListener.accept(records);
            return;
        }
        if (!msgId.equals(DebugModel.REPLY) || records.isEmpty()) return;
        Record head = records.getFirst();
        if (current == null || !head.kind().equals("re") || !head.field(0).equals(current.request())
                || head.longField(1) != nextPart) {
            // A late reply to an abandoned request: the one waiting now is not its owner.
            trace("ignored reply " + head + (current == null ? "" : " while waiting for "
                    + current.request() + " part " + nextPart));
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
        trace("-> " + current.request() + " " + current.payload());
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
