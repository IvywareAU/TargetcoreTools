package com.ivyware.targetcore.tools.index;

import com.ivyware.targetcore.tools.index.MapMacros.EntryKind;
import java.nio.file.Path;
import java.util.List;

/** Index records. All are immutable. Lines and columns are 1-based. */
public final class Model {
    private Model() {}

    public record SourceLoc(Path file, int line, int column) implements Comparable<SourceLoc> {
        @Override
        public int compareTo(SourceLoc o) {
            int c = file.compareTo(o.file);
            if (c == 0) c = Integer.compare(line, o.line);
            if (c == 0) c = Integer.compare(column, o.column);
            return c;
        }

        @Override
        public String toString() {
            return file + ":" + line;
        }
    }

    /** {@code #define P2Pmsg_X L"Wire"}. {@code wireLiteral} is null when the value is not one string literal. */
    public record MessageIdDef(String macroName, String wireLiteral, String rawValue, SourceLoc loc) {}

    /**
     * One map entry.
     *
     * @param messageArg the message argument text (a P2Pmsg_ macro name or a literal), or null
     * @param addressArg the address-domain argument of a Con entry, or null
     * @param handler    the handler's bare member name ({@code &Cls::Fn} becomes {@code Fn})
     * @param args       all macro arguments as written
     */
    public record MapEntry(String macro, EntryKind kind, MapFamily family, String messageArg,
                           String addressArg, String handler, List<String> args, SourceLoc loc) {
        public boolean isCatch() {
            return kind.isCatch();
        }
    }

    /** A {@code BEGIN_<family>_MAP(className, baseClassName) ... END_<family>_MAP()} block. */
    public record MapDef(MapFamily family, String className, String baseClassName, SourceLoc loc,
                         SourceLoc endLoc, List<MapEntry> entries) {}

    /** A {@code DECLARE_<family>_MAP()} site; className is null when no enclosing class was found. */
    public record MapDecl(MapFamily family, String className, SourceLoc loc) {}

    /** A class or struct definition with its base classes. */
    public record ClassDecl(String name, List<String> bases, SourceLoc loc) {}

    /** A problem in the source that the indexer noticed and skipped. */
    public record Warning(SourceLoc loc, String message) {
        @Override
        public String toString() {
            return loc + ": " + message;
        }
    }

    /** What one file contributed to the index. */
    public record FileScan(Path file, boolean hasSyntaxErrors, List<MessageIdDef> idDefs,
                           List<MapDef> maps, List<MapDecl> decls, List<ClassDecl> classes,
                           List<Warning> warnings) {}
}
