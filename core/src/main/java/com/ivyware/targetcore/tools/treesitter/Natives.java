package com.ivyware.targetcore.tools.treesitter;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Locates the tree-sitter native libraries. They ship as jar resources under
 * {@code natives/windows-x64/} and are extracted once into a content-addressed cache folder,
 * {@code %LOCALAPPDATA%\targetcore-tools\natives\<hash>}.
 *
 * <p>The system property {@code targetcore.natives.dir} points at a folder holding the DLLs
 * and skips extraction.
 */
public final class Natives {
    public static final String TREE_SITTER = "tree-sitter.dll";
    public static final String TREE_SITTER_CPP = "tree-sitter-cpp.dll";
    private static final String RESOURCE_DIR = "/natives/windows-x64/";

    private static volatile Path dir;

    private Natives() {}

    public static Path treeSitter() {
        return directory().resolve(TREE_SITTER);
    }

    public static Path treeSitterCpp() {
        return directory().resolve(TREE_SITTER_CPP);
    }

    static Path directory() {
        Path d = dir;
        if (d == null) {
            synchronized (Natives.class) {
                d = dir;
                if (d == null) {
                    d = dir = resolveDirectory();
                }
            }
        }
        return d;
    }

    private static Path resolveDirectory() {
        String override = System.getProperty("targetcore.natives.dir");
        if (override != null && !override.isBlank()) {
            return Path.of(override);
        }
        if (!System.getProperty("os.name", "").toLowerCase().startsWith("windows")) {
            throw new IllegalStateException(
                    "Bundled tree-sitter natives exist only for Windows x64; set -Dtargetcore.natives.dir");
        }
        try {
            Map<String, byte[]> libs = new LinkedHashMap<>();
            libs.put(TREE_SITTER, readResource(TREE_SITTER));
            libs.put(TREE_SITTER_CPP, readResource(TREE_SITTER_CPP));
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            libs.values().forEach(sha::update);
            String hash = HexFormat.of().formatHex(sha.digest()).substring(0, 16);

            String base = System.getenv("LOCALAPPDATA");
            Path root = base != null ? Path.of(base) : Path.of(System.getProperty("user.home"));
            Path target = root.resolve("targetcore-tools").resolve("natives").resolve(hash);
            Files.createDirectories(target);
            for (var e : libs.entrySet()) {
                Path file = target.resolve(e.getKey());
                if (Files.exists(file) && Files.size(file) == e.getValue().length) {
                    continue;
                }
                Path tmp = Files.createTempFile(target, e.getKey(), ".tmp");
                Files.write(tmp, e.getValue());
                try {
                    Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException ex) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException ex) {
                    // Another process may hold the DLL loaded; it has the same content (same hash).
                    Files.deleteIfExists(tmp);
                    if (!Files.exists(file)) {
                        throw ex;
                    }
                }
            }
            return target;
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot extract tree-sitter natives", e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] readResource(String name) throws IOException {
        try (InputStream in = Natives.class.getResourceAsStream(RESOURCE_DIR + name)) {
            if (in == null) {
                throw new IOException("Missing resource " + RESOURCE_DIR + name
                        + " (run :core:buildNatives)");
            }
            return in.readAllBytes();
        }
    }
}
