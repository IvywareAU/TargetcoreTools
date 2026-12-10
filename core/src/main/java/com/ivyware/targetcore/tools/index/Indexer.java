package com.ivyware.targetcore.tools.index;

import com.ivyware.targetcore.tools.index.Model.FileScan;
import com.ivyware.targetcore.tools.index.Model.SourceLoc;
import com.ivyware.targetcore.tools.index.Model.Warning;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Builds an {@link Index} from source folders. */
public final class Indexer {
    /** C/C++ source and header extensions that are scanned. */
    public static final Set<String> EXTENSIONS = Set.of("cpp", "cc", "cxx", "h", "hpp", "hxx", "inl");

    /** Folder names skipped by default (tests, samples, build output, vendored code). */
    public static final Set<String> DEFAULT_EXCLUDES = Set.of(
            "test", "tests", "examples", "build", ".cxx", "out", ".vs", ".git", "third_party",
            "node_modules", "bin", "obj");

    private static final Charset WINDOWS_1252 = Charset.forName("windows-1252");

    private final boolean includeAll;

    /** @param includeAll true to scan the folders in {@link #DEFAULT_EXCLUDES} too */
    public Indexer(boolean includeAll) {
        this.includeAll = includeAll;
    }

    public Indexer() {
        this(false);
    }

    public Index index(Path... roots) {
        return index(List.of(roots));
    }

    public Index index(List<Path> roots) {
        List<Path> files = new ArrayList<>();
        for (Path root : roots) {
            files.addAll(sourceFiles(root.toAbsolutePath().normalize()));
        }
        files.sort(null);
        List<FileScan> scans = new ArrayList<>(files.size());
        List<Warning> warnings = new ArrayList<>();
        try (CppFileScanner scanner = new CppFileScanner()) {
            for (Path f : files) {
                try {
                    scans.add(scanner.scan(f, read(f)));
                } catch (IOException | UncheckedIOException e) {
                    warnings.add(new Warning(new SourceLoc(f, 1, 1), "cannot read: " + e.getMessage()));
                } catch (RuntimeException e) {
                    warnings.add(new Warning(new SourceLoc(f, 1, 1), "cannot scan: " + e));
                }
            }
        }
        return new Index(roots, scans, warnings);
    }

    /** True when {@code file} has a scanned extension. */
    public static boolean isSource(Path file) {
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot > 0 && EXTENSIONS.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    /** True when {@code file} lies under {@code root} and no skipped folder sits between them. */
    public boolean isIndexed(Path root, Path file) {
        if (!file.startsWith(root) || !isSource(file)) return false;
        if (includeAll) return true;
        Path rel = root.relativize(file);
        for (int i = 0; i < rel.getNameCount() - 1; i++) {
            if (DEFAULT_EXCLUDES.contains(rel.getName(i).toString().toLowerCase(Locale.ROOT))) return false;
        }
        return true;
    }

    /** The files under {@code root} that the indexer scans, sorted. */
    public List<Path> sourceFiles(Path root) {
        List<Path> out = new ArrayList<>();
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!includeAll && !dir.equals(root)
                            && DEFAULT_EXCLUDES.contains(dir.getFileName().toString().toLowerCase(Locale.ROOT))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile() && isSource(file)) {
                        out.add(file);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        out.sort(null);
        return out;
    }

    /** Reads a source file: UTF-16 by BOM, else strict UTF-8, else windows-1252. BOM removed. */
    public static String read(Path file) throws IOException {
        byte[] b = Files.readAllBytes(file);
        if (b.length >= 2 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xFE) {
            return new String(b, 2, b.length - 2, StandardCharsets.UTF_16LE);
        }
        if (b.length >= 2 && (b[0] & 0xFF) == 0xFE && (b[1] & 0xFF) == 0xFF) {
            return new String(b, 2, b.length - 2, StandardCharsets.UTF_16BE);
        }
        int off = (b.length >= 3 && (b[0] & 0xFF) == 0xEF && (b[1] & 0xFF) == 0xBB && (b[2] & 0xFF) == 0xBF) ? 3 : 0;
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(b, off, b.length - off)).toString();
        } catch (CharacterCodingException e) {
            return new String(b, off, b.length - off, WINDOWS_1252);
        }
    }
}
