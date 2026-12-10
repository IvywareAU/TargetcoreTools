package com.ivyware.targetcore.tools.lsp;

import com.ivyware.targetcore.tools.index.Model.SourceLoc;
import com.ivyware.targetcore.tools.workspace.Workspace;
import java.net.URI;
import java.nio.file.Path;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;

/**
 * LSP and index coordinates. Index locations are 1-based lines and 1-based UTF-16 columns; LSP
 * positions are 0-based lines and 0-based UTF-16 characters, so the conversion is exact.
 */
final class Positions {
    private Positions() {}

    static Path path(String uri) {
        return Workspace.normalize(Path.of(URI.create(uri)));
    }

    static String uri(Path file) {
        return file.toUri().toString();
    }

    /** The span of identifier {@code name} starting at {@code loc}. */
    static Range range(SourceLoc loc, String name) {
        return new Range(new Position(loc.line() - 1, loc.column() - 1),
                new Position(loc.line() - 1, loc.column() - 1 + name.length()));
    }

    static Location location(SourceLoc loc, String name) {
        return new Location(uri(loc.file()), range(loc, name));
    }

    static int line(Position p) {
        return p.getLine() + 1;
    }

    static int column(Position p) {
        return p.getCharacter() + 1;
    }
}
