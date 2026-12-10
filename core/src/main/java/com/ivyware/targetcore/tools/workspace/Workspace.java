package com.ivyware.targetcore.tools.workspace;

import com.ivyware.targetcore.tools.index.CppFileScanner;
import com.ivyware.targetcore.tools.index.Index;
import com.ivyware.targetcore.tools.index.Indexer;
import com.ivyware.targetcore.tools.index.Model.FileScan;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * A live index of some source folders. The first full scan runs in the background; editor
 * buffers are applied as overlays and only the changed file is re-scanned. All scanning
 * happens on one worker thread, which owns the tree-sitter parser; readers get immutable
 * {@link Index} snapshots.
 */
public final class Workspace implements AutoCloseable {
    private final List<Path> roots;
    private final Indexer indexer;
    private final ExecutorService worker;
    private final Consumer<String> log;
    private final CompletableFuture<Index> ready = new CompletableFuture<>();
    private final Map<Path, String> overlays = new ConcurrentHashMap<>();
    private final Set<Path> dirty = ConcurrentHashMap.newKeySet();

    // Worker-thread state.
    private final Map<Path, FileScan> scans = new TreeMap<>();
    private CppFileScanner scanner;

    private volatile Index index;
    private volatile Consumer<Index> onIndex = i -> { };

    public Workspace(List<Path> roots, boolean includeAll, Consumer<String> log) {
        this.roots = roots.stream().map(Workspace::normalize).distinct().toList();
        this.indexer = new Indexer(includeAll);
        this.log = log;
        this.worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "targetcore-index");
            t.setDaemon(true);
            return t;
        });
    }

    public static Path normalize(Path p) {
        return p.toAbsolutePath().normalize();
    }

    public List<Path> roots() {
        return roots;
    }

    /** Starts the full scan; the returned future completes with the first snapshot. */
    public CompletableFuture<Index> start() {
        worker.execute(() -> {
            try {
                long t0 = System.nanoTime();
                scanner = new CppFileScanner();
                dirty.clear(); // the full scan reads every overlay itself
                List<Path> files = new ArrayList<>();
                for (Path r : roots) {
                    if (Files.isDirectory(r)) files.addAll(indexer.sourceFiles(r));
                    else log.accept("index root is not a folder: " + r);
                }
                for (Path f : files) scanOne(f);
                for (Path f : overlays.keySet()) {
                    if (!scans.containsKey(f)) scanOne(f);
                }
                rebuild();
                log.accept("indexed " + scans.size() + " files in " + roots + " in "
                        + (System.nanoTime() - t0) / 1_000_000 + " ms");
                ready.complete(index);
            } catch (RuntimeException | Error e) {
                ready.completeExceptionally(e);
                throw e;
            }
        });
        return ready;
    }

    /** The current snapshot, waiting up to {@code timeout} for the first scan. */
    public Index index(Duration timeout) throws TimeoutException, InterruptedException {
        try {
            ready.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            throw new IllegalStateException("indexing failed", e.getCause());
        }
        return index;
    }

    /**
     * Called on the index thread with each new snapshot, the first included. Keep it short: the
     * next re-scan waits for it.
     */
    public void setIndexListener(Consumer<Index> listener) {
        onIndex = listener == null ? i -> { } : listener;
    }

    /** The text the index sees for a file: the editor buffer if open, else the file on disk. */
    public java.util.Optional<String> text(Path file) {
        Path f = normalize(file);
        String t = overlays.get(f);
        if (t != null) return java.util.Optional.of(t);
        try {
            return java.util.Optional.of(Indexer.read(f));
        } catch (IOException e) {
            return java.util.Optional.empty();
        }
    }

    /** An editor opened or changed a buffer: index its text instead of the file on disk. */
    public void update(Path file, String text) {
        Path f = normalize(file);
        overlays.put(f, text);
        schedule(f);
    }

    /** An editor closed a buffer: go back to the file on disk. */
    public void close(Path file) {
        Path f = normalize(file);
        overlays.remove(f);
        schedule(f);
    }

    /** A file changed on disk. Ignored while an editor buffer overrides it. */
    public void changedOnDisk(Path file) {
        Path f = normalize(file);
        if (!overlays.containsKey(f)) schedule(f);
    }

    /** Completes once every change submitted before this call is in the snapshot. */
    public CompletableFuture<Void> flush() {
        return ready.thenCompose(i -> CompletableFuture.runAsync(() -> { }, worker));
    }

    private void schedule(Path f) {
        if (dirty.add(f)) {
            worker.execute(this::drain);
        }
    }

    private void drain() {
        if (!ready.isDone()) {
            return; // the full scan has not run yet; it clears `dirty` and reads every overlay
        }
        Set<Path> batch = new LinkedHashSet<>(dirty);
        dirty.removeAll(batch);
        if (batch.isEmpty()) return;
        for (Path f : batch) {
            if (overlays.containsKey(f) || isTracked(f)) scanOne(f);
            else scans.remove(f);
        }
        rebuild();
    }

    private boolean isTracked(Path f) {
        return Files.isRegularFile(f) && roots.stream().anyMatch(r -> indexer.isIndexed(r, f));
    }

    private void scanOne(Path f) {
        String text = overlays.get(f);
        try {
            if (text == null) text = Indexer.read(f);
            scans.put(f, scanner.scan(f, text));
        } catch (IOException e) {
            scans.remove(f);
            log.accept("cannot read " + f + ": " + e.getMessage());
        } catch (RuntimeException e) {
            log.accept("cannot scan " + f + ": " + e);
        }
    }

    private void rebuild() {
        index = new Index(roots, List.copyOf(scans.values()), List.of());
        try {
            onIndex.accept(index);
        } catch (RuntimeException e) {
            log.accept("index listener failed: " + e);
        }
    }

    @Override
    public void close() {
        worker.execute(() -> {
            if (scanner != null) scanner.close();
        });
        worker.shutdown();
        try {
            worker.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
