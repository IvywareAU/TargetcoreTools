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

    /** How a message ID is defined. */
    public enum DefKind {
        /** {@code #define P2Pmsg_X L"Wire"} (project vocabulary headers). */
        DEFINE,
        /** {@code [static] [const] P2PmsgID P2Pmsg_X = L"Wire";} (Targetcore's own IDs). */
        VARIABLE
    }

    /**
     * A message ID definition. {@code wireLiteral} is null when the value is not one string
     * literal. {@code docComment} is the comment block directly above plus any trailing comment
     * on the same line, or "" when there is none.
     */
    public record MessageIdDef(String macroName, String wireLiteral, String rawValue, SourceLoc loc,
                               DefKind kind, String docComment) {}

    /** How a message ID is used at a site that is not its definition. */
    public enum UseKind {
        /** A map entry names it: the enclosing hub handles the message. */
        HANDLER,
        /** An argument of a call, {@code new} expression or braced argument: the message is built or posted. */
        SEND,
        /** An operand of {@code ==}/{@code !=} or of a name-matching call: a receive-side test. */
        COMPARE,
        /** Anything else: a ternary, an assignment, a variable initializer. */
        USE
    }

    /** A source span as char offsets into the file text. */
    public record Span(int start, int end) {
        public boolean contains(int offset) {
            return offset >= start && offset < end;
        }
    }

    /**
     * A non-definition occurrence of a {@code P2Pmsg_} identifier.
     *
     * @param offset    char offset of the identifier in its file
     * @param function  the enclosing function ({@code Cls::Fn}), or null at file scope
     * @param recordArg for SEND sites, the argument after the ID (the payload), or null
     */
    public record IdUse(String name, UseKind kind, SourceLoc loc, int offset, String function,
                        Arg recordArg) {}

    /** A call argument: its text, span, and whether it is a plain identifier. */
    public record Arg(String text, Span span, boolean identifier) {}

    /** A function definition with a body. {@code className} is null for free functions. */
    public record FunctionDef(String className, String name, SourceLoc loc, Span body) {
        public String qualifiedName() {
            return className == null ? name : className + "::" + name;
        }
    }

    /**
     * A function's signature as written: the return type and each parameter's type, with
     * parameter names and default values dropped and whitespace removed ({@code P2PeerMsg*}).
     */
    public record Signature(String returnType, List<String> paramTypes) {
        public String text() {
            return returnType + " (" + String.join(", ", paramTypes) + ")";
        }
    }

    /**
     * A member or free function, declared or defined, with its signature. {@code className} is
     * null for free functions.
     */
    public record MethodDecl(String className, String name, Signature signature, SourceLoc loc,
                             boolean definition) {}

    /** A struct/class member: its declared type, name and trailing comment ("" if none). */
    public record StructField(String type, String name, String comment) {}

    /** A struct or class definition with its data members. */
    public record StructDef(String name, SourceLoc loc, List<StructField> fields, String docComment,
                            boolean packed, String text) {}

    /**
     * A record field-name constant, e.g. {@code #define LANF_VER "ver" // u64 kLanProtoVer}.
     *
     * @param comment      the trailing comment ("" if none)
     * @param groupComment the comment block heading the run of field defines it sits in ("" if none)
     */
    public record FieldConstDef(String name, String wireName, String comment, String groupComment,
                                SourceLoc loc) {
        /** The leading type word of the comment (u64, i64, str, bytes), or "". */
        public String typeNote() {
            String c = comment.strip();
            int sp = c.indexOf(' ');
            String first = sp < 0 ? c : c.substring(0, sp);
            return switch (first) {
                case "u64", "i64", "str", "bytes" -> first;
                default -> "";
            };
        }
    }

    /** Whether a record call writes a field (sender) or reads one (handler). */
    public enum AccessRole { WRITE, READ }

    /**
     * A call {@code x.Method(FIELD_CONST, ...)} on a payload record.
     *
     * @param receiverRoot the record variable the call chain starts from ({@code h} in
     *                     {@code h.U64(..).Str(..)}), or null for a temporary
     * @param offset       char offset of the call
     */
    public record RecordAccess(String field, String method, AccessRole role, String receiverRoot,
                               SourceLoc loc, int offset, String function) {}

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

    // ---- C++23 line (PLAN-CPP23.md N1) ---------------------------------------------------------

    /**
     * Which line a file belongs to, decided by what it includes (directly or through indexed
     * headers): {@code targetcore/rt.hpp} is C++23, {@code P2PeerHub.h} is legacy.
     */
    public enum Dialect {
        CPP23, LEGACY, BOTH, NONE;

        /** True when the C++23-only patterns (topic literals, literal sends, dynamic tests) apply. */
        public boolean cpp23() {
            return this == CPP23 || this == BOTH;
        }
    }

    /** An {@code #include}: its path as written (without quotes or brackets). */
    public record Include(String path, boolean system, SourceLoc loc) {}

    /**
     * A C++23 message type constant: {@code inline constexpr std::string_view X = "Wire";} inside
     * a namespace named {@code msg}.
     *
     * @param namespacePath the enclosing namespaces, e.g. {@code web::msg}
     * @param name          the constant's own name, e.g. {@code dispatch}
     */
    public record TypeConstDef(String namespacePath, String name, String wire, SourceLoc loc,
                               String docComment) {
        /** The key uses resolve against: {@code msg::dispatch}. */
        public String key() {
            return "msg::" + name;
        }

        public String qualifiedName() {
            return namespacePath + "::" + name;
        }
    }

    /** How a C++23 site names its message type. */
    public enum TypeForm {
        /** A {@code msg::X} constant. */
        CONSTANT,
        /** A string literal, e.g. {@code m.topic == "key"} or {@code send(dst, "key", ...)}. */
        LITERAL,
        /** Anything else, e.g. {@code m.topic != topic_}: the type is not known statically. */
        DYNAMIC
    }

    /**
     * A C++23 message type site.
     *
     * @param text     the source text at the site: {@code web::msg::request}, {@code "key"}, or for
     *                 DYNAMIC the operand the subject is compared against ({@code topic_})
     * @param ref      CONSTANT: {@code msg::X}; LITERAL: the literal's value (the wire name);
     *                 DYNAMIC: the operand text
     * @param kind     COMPARE, SEND or USE ({@link UseKind#HANDLER} is never used here)
     * @param op       {@code ==} or {@code !=} for COMPARE, else ""
     * @param subject  for COMPARE, the operand on the other side ({@code type}, {@code m.topic}), else ""
     * @param cpp23Only true when the pattern only counts in a C++23 file (topic literals, literal
     *                 sends, dynamic comparisons); {@code msg::} constants count everywhere
     */
    public record TypeUse(String text, TypeForm form, String ref, UseKind kind, String op, String subject,
                          SourceLoc loc, int offset, String function, boolean cpp23Only) {}

    /** What one file contributed to the index. */
    public record FileScan(Path file, boolean hasSyntaxErrors, List<MessageIdDef> idDefs,
                           List<MapDef> maps, List<MapDecl> decls, List<ClassDecl> classes,
                           List<Warning> warnings, List<IdUse> uses, List<FunctionDef> functions,
                           List<StructDef> structs, List<FieldConstDef> fieldConsts,
                           List<RecordAccess> accesses, List<MethodDecl> methods,
                           List<Include> includes, List<TypeConstDef> typeConsts, List<TypeUse> typeUses) {}
}
