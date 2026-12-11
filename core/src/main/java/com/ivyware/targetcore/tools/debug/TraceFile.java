package com.ivyware.targetcore.tools.debug;

import com.ivyware.targetcore.tools.debug.DebugModel.Traffic;
import com.ivyware.targetcore.tools.debug.DebugSession.DebugException;
import com.ivyware.targetcore.tools.debug.DebugSession.Inject;
import com.ivyware.targetcore.tools.debug.Records.Record;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

/**
 * Traffic traces for D3 record and replay (debug-hub-v2.md §6). A trace is records in the
 * debug hub's own grammar (TAB fields, LF records, the same escapes), one per delivered message:
 * <pre>
 * trace   kgn-attach-2  &lt;start, epoch ms&gt;  &lt;exe&gt;
 * msg     &lt;ms since start&gt;  &lt;hub&gt;  &lt;action&gt;  &lt;src&gt;  &lt;dst&gt;  &lt;topic&gt;  &lt;fields&gt;  &lt;image hex&gt;
 * </pre>
 * {@code hub} is where the node dispatched the message; replay posts the image back there.
 */
public final class TraceFile {
    private TraceFile() {}

    /** The longest pause replay keeps between two messages. */
    public static final long MAX_GAP_MS = 5000;

    /** One recorded message. */
    public record Entry(long atMs, String hub, String action, String src, String dst, String topic,
                        String fields, String image) {
        public boolean replayable() {
            return !image.isEmpty();
        }
    }

    /** Appends deliveries to a trace file. Thread-safe. */
    public static final class Recorder implements AutoCloseable {
        private final Path file;
        private final BufferedWriter out;
        private final LongSupplier clock;
        private final long start;
        private int messages;
        private int withImage;

        private Recorder(Path file, BufferedWriter out, LongSupplier clock, String exe) throws IOException {
            this.file = file;
            this.out = out;
            this.clock = clock;
            this.start = clock.getAsLong();
            out.write(Records.format(List.of(Records.record("trace", "kgn-attach-2", start, exe))));
            out.flush();
        }

        /** Creates (or replaces) {@code file}. */
        public static Recorder open(Path file, String exe, LongSupplier clock) throws IOException {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            return new Recorder(file, Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE), clock, exe);
        }

        /** Records a delivery; route hops are not messages and are ignored. */
        public synchronized void add(Traffic t) {
            if (!t.isDelivery()) return;
            try {
                out.write(Records.format(List.of(Records.record("msg", clock.getAsLong() - start, t.hub(), t.action(),
                        t.src(), t.dst(), t.topic(), t.rawFields(), t.image()))));
                out.flush();
                messages++;
                if (!t.image().isEmpty()) withImage++;
            } catch (IOException e) {
                // the summary at close says how many made it
            }
        }

        public synchronized int messages() {
            return messages;
        }

        public synchronized int withImage() {
            return withImage;
        }

        public Path file() {
            return file;
        }

        @Override
        public synchronized void close() throws IOException {
            out.close();
        }
    }

    /** Reads a trace written by {@link Recorder}. */
    public static List<Entry> read(Path file) throws IOException {
        List<Record> recs = Records.parse(Files.readString(file, StandardCharsets.UTF_8));
        if (recs.isEmpty() || !recs.getFirst().kind().equals("trace")) {
            throw new IOException(file + " is not a trace (no 'trace' header)");
        }
        List<Entry> out = new ArrayList<>();
        for (Record r : recs) {
            if (!r.kind().equals("msg")) continue;
            out.add(new Entry(r.longField(0), r.field(1), r.field(2), r.field(3), r.field(4), r.field(5),
                    r.field(6), r.field(7)));
        }
        return out;
    }

    /** What a replay did. */
    public record Replayed(int posted, int skipped, int total) {}

    /**
     * Posts every replayable entry into the session's node, in order, each to the hub that
     * dispatched it, keeping the recorded gaps (at most {@link #MAX_GAP_MS}) unless {@code fast}.
     */
    public static Replayed replay(DebugSession session, List<Entry> entries, boolean fast, LongConsumer sleeper)
            throws DebugException {
        int posted = 0;
        int skipped = 0;
        long last = -1;
        for (Entry e : entries) {
            if (!e.replayable()) {
                skipped++;
                continue;
            }
            if (!fast && last >= 0) {
                long gap = Math.min(Math.max(0, e.atMs() - last), MAX_GAP_MS);
                if (gap > 0) sleeper.accept(gap);
            }
            last = e.atMs();
            posted += session.inject(List.of(Inject.image(e.hub(), e.image())));
        }
        return new Replayed(posted, skipped, entries.size());
    }
}
