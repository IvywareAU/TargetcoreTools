package com.ivyware.targetcore.tools.query;

import com.ivyware.targetcore.tools.index.Model.SourceLoc;
import com.ivyware.targetcore.tools.query.Diagnostics.Diagnostic;
import com.ivyware.targetcore.tools.query.Diagnostics.Severity;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Hub container checks (PLAN-CPP23.md N2). A container is a binary msgkernel image, and the rules
 * it must keep are {@code container::validate()}'s, so this does not re-implement them: it runs
 * _NextStep's {@code container_check} helper, which reads each file with {@code container::read()}
 * (that ends in {@code validate()}) and prints one tab-separated verdict line per file:
 * <pre>
 *   &lt;file&gt; ok &lt;hubs&gt; &lt;links&gt; &lt;shape&gt;
 *   &lt;file&gt; error &lt;code&gt; &lt;detail&gt; &lt;subject&gt; &lt;text&gt;
 *   &lt;file&gt; notcontainer &lt;why&gt;
 *   &lt;file&gt; unreadable &lt;why&gt;
 * </pre>
 * Only {@code error} becomes a diagnostic: a .mki that is not a container (a message vector) is
 * none of this check's business.
 */
public final class ContainerCheck {
    /** System property, then environment variable, naming the helper executable. */
    public static final String PROPERTY = "targetcore.containerCheck";
    public static final String ENV = "TARGETCORE_CONTAINER_CHECK";

    private static final Set<String> SKIP_DIRS = Set.of(".git", ".gradle", ".vs", ".vscode", "node_modules", "out");
    private static final int BATCH = 64;

    private final Path exe;
    private final java.time.Duration timeout;

    public ContainerCheck(Path exe) {
        this(exe, java.time.Duration.ofSeconds(60));
    }

    /** @param timeout how long one run of the helper (one batch of files) may take */
    public ContainerCheck(Path exe, java.time.Duration timeout) {
        this.exe = exe;
        this.timeout = timeout;
    }

    /** The helper named by {@link #PROPERTY} or {@link #ENV}, when it exists. */
    public static Optional<ContainerCheck> configured(String override) {
        String v = override;
        if (v == null || v.isBlank()) v = System.getProperty(PROPERTY);
        if (v == null || v.isBlank()) v = System.getenv(ENV);
        if (v == null || v.isBlank()) return Optional.empty();
        Path p = Path.of(v);
        return Files.isRegularFile(p) ? Optional.of(new ContainerCheck(p)) : Optional.empty();
    }

    public Path exe() {
        return exe;
    }

    /** One file's verdict; for {@code error}, the code, detail and subject exactly as printed. */
    public record Verdict(String kind, String code, long detail, String subject, String text, String line) {
        public boolean refused() {
            return kind.equals("error");
        }
    }

    public static boolean isImage(Path p) {
        return p.getFileName() != null && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".mki");
    }

    /** Every .mki under the roots, skipping build output and tool folders (as the indexer does). */
    public static List<Path> find(List<Path> roots) {
        List<Path> out = new ArrayList<>();
        for (Path root : roots) {
            if (!Files.isDirectory(root)) continue;
            try {
                Files.walkFileTree(root, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) {
                        String n = dir.getFileName() == null ? "" : dir.getFileName().toString().toLowerCase(Locale.ROOT);
                        if (!dir.equals(root) && (SKIP_DIRS.contains(n) || n.startsWith("build") || n.startsWith("cmake-build"))) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                        if (isImage(f)) out.add(f.toAbsolutePath().normalize());
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException e) {
                // an unreadable folder holds nothing we can check
            }
        }
        return out;
    }

    /** Runs the helper over the files; a file it printed no line for is absent from the result. */
    public Map<Path, Verdict> check(List<Path> files) throws IOException, InterruptedException {
        Map<Path, Verdict> out = new LinkedHashMap<>();
        for (int i = 0; i < files.size(); i += BATCH) {
            List<Path> batch = files.subList(i, Math.min(files.size(), i + BATCH));
            List<String> cmd = new ArrayList<>();
            cmd.add(exe.toString());
            batch.forEach(f -> cmd.add(f.toString()));
            Process p = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            Map<String, Path> byText = new LinkedHashMap<>();
            batch.forEach(f -> byText.put(f.toString(), f));
            // The output is read on its own thread, so a helper that hangs with its output open
            // cannot keep this one past the timeout: the wait comes first, then the kill.
            List<String> lines = java.util.Collections.synchronizedList(new ArrayList<>());
            Thread reader = Thread.ofPlatform().daemon().name("container-check-output").start(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) lines.add(line);
                } catch (IOException e) {
                    // the process was killed: what was read so far is discarded below
                }
            });
            if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                throw new IOException(exe + " did not finish in " + timeout.toSeconds() + " s");
            }
            reader.join(java.time.Duration.ofSeconds(5)); // the rest of the output, after the exit
            synchronized (lines) {
                for (String line : lines) {
                    int tab = line.indexOf('\t');
                    if (tab < 0) continue;
                    Path f = byText.get(line.substring(0, tab));
                    if (f != null) out.put(f, parse(line.substring(tab + 1)));
                }
            }
        }
        return out;
    }

    /** Parses one verdict (the line without its file column). */
    public static Verdict parse(String verdict) {
        String[] c = verdict.split("\t", -1);
        if (c[0].equals("error") && c.length >= 5) {
            long detail;
            try {
                detail = Long.parseLong(c[2]);
            } catch (NumberFormatException e) {
                detail = -1;
            }
            return new Verdict("error", c[1], detail, c[3], c[4], verdict);
        }
        return new Verdict(c[0], "", 0, "", c.length > 1 ? c[c.length - 1] : "", verdict);
    }

    /** The diagnostic for a refused container: an error on the file's first line. */
    public static Optional<Diagnostic> diagnostic(Path file, Verdict v) {
        if (!v.refused()) return Optional.empty();
        String where = v.subject().isEmpty() || v.subject().equals("-") ? "" : " at " + v.subject();
        return Optional.of(new Diagnostic(new SourceLoc(file, 1, 1), 1, Severity.ERROR, Diagnostics.CONTAINER,
                "container::validate() refuses this container: " + v.code() + " (detail " + v.detail() + ")"
                        + where + ": " + v.text()));
    }
}
