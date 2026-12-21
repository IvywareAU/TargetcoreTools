package com.ivyware.targetcore.tools.index;

import com.ivyware.targetcore.tools.index.MapMacros.Role;
import com.ivyware.targetcore.tools.index.MapMacros.Spec;
import com.ivyware.targetcore.tools.index.Model.AccessRole;
import com.ivyware.targetcore.tools.index.Model.Arg;
import com.ivyware.targetcore.tools.index.Model.ClassDecl;
import com.ivyware.targetcore.tools.index.Model.DefKind;
import com.ivyware.targetcore.tools.index.Model.FieldConstDef;
import com.ivyware.targetcore.tools.index.Model.FileScan;
import com.ivyware.targetcore.tools.index.Model.FunctionDef;
import com.ivyware.targetcore.tools.index.Model.MethodDecl;
import com.ivyware.targetcore.tools.index.Model.Signature;
import com.ivyware.targetcore.tools.index.Model.IdUse;
import com.ivyware.targetcore.tools.index.Model.MapDecl;
import com.ivyware.targetcore.tools.index.Model.MapDef;
import com.ivyware.targetcore.tools.index.Model.MapEntry;
import com.ivyware.targetcore.tools.index.Model.MessageIdDef;
import com.ivyware.targetcore.tools.index.Model.RecordAccess;
import com.ivyware.targetcore.tools.index.Model.SourceLoc;
import com.ivyware.targetcore.tools.index.Model.Span;
import com.ivyware.targetcore.tools.index.Model.StructDef;
import com.ivyware.targetcore.tools.index.Model.StructField;
import com.ivyware.targetcore.tools.index.Model.Include;
import com.ivyware.targetcore.tools.index.Model.TypeConstDef;
import com.ivyware.targetcore.tools.index.Model.TypeForm;
import com.ivyware.targetcore.tools.index.Model.TypeUse;
import com.ivyware.targetcore.tools.index.Model.UseKind;
import com.ivyware.targetcore.tools.index.Model.Warning;
import com.ivyware.targetcore.tools.treesitter.CppLanguage;
import io.github.treesitter.jtreesitter.InputEncoding;
import io.github.treesitter.jtreesitter.Node;
import io.github.treesitter.jtreesitter.Parser;
import io.github.treesitter.jtreesitter.Tree;
import io.github.treesitter.jtreesitter.TreeCursor;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Scans one C++ source with tree-sitter and extracts everything the message index needs:
 * {@code P2Pmsg_} definitions and uses, map blocks, DECLARE sites, class declarations,
 * function bodies, structs, record field constants and record field accesses.
 *
 * <p>Map macros sit at file scope without semicolons, so tree-sitter recovers them as ERROR,
 * declaration or call nodes depending on context. The scanner does not rely on that shape: it
 * takes the leaf tokens whose text is a registered macro name. Comments, string literals and
 * {@code #define} bodies are not descended into, so a name in a comment or a string is never
 * counted. The argument list is then read from the balanced parentheses that follow the token.
 *
 * <p>Not thread-safe: use one scanner per thread.
 */
public final class CppFileScanner implements AutoCloseable {
    /** Prefix of message ID names. */
    public static final String ID_PREFIX = "P2Pmsg_";
    /** Prefixes of record field-name constants ({@code #define LANF_X "name"}). */
    public static final Set<String> FIELD_PREFIXES = Set.of("LANF_");
    /** Record methods that write a field (sender side). */
    public static final Set<String> RECORD_WRITERS = Set.of("U64", "I64", "Str", "Bytes");
    /** Record methods that read a field (handler side). */
    public static final Set<String> RECORD_READERS = Set.of(
            "U64Or", "I64Or", "StrOr", "BytesOr", "GetU64", "GetI64", "GetStr", "GetBytes", "Has", "GetAll", "Find");
    /** Calls whose ID argument is a receive-side name test, not a send. */
    public static final Set<String> MATCH_CALLS = Set.of("Map_MatchName", "MatchName", "Wildcard", "IsMsg");

    private static final Pattern STRING_LITERAL = Pattern.compile(
            "^(?:L|u8|u|U)?\"((?:[^\"\\\\]|\\\\.)*)\"\\s*(?://.*|/\\*.*?\\*/\\s*)?$", Pattern.DOTALL);
    private static final Pattern NARROW_LITERAL = Pattern.compile(
            "^\"((?:[^\"\\\\]|\\\\.)*)\"\\s*(?://.*|/\\*.*?\\*/\\s*)?$", Pattern.DOTALL);
    /** A C++23 message type reference: {@code msg::X}, {@code web::msg::X}, {@code ::web::msg::X}. */
    private static final Pattern MSG_REF = Pattern.compile("^(?:::)?(?:[A-Za-z_]\\w*::)*msg::([A-Za-z_]\\w*)$");
    /**
     * C++23 calls that send a message, by the position of the argument naming its type:
     * {@code send(dst, "topic", payload)}, and Calculator's {@code make_frame(src, dst, "topic", payload)}
     * (src/hub/message.hpp), which builds a whole frame that the caller then delivers itself
     * (calc_tree.cpp's "boot" and "press" come from outside the tree this way).
     */
    public static final Map<String, Integer> TOPIC_SEND_CALLS = Map.of("send", 1, "make_frame", 2);
    /** The member a C++23 message's type is read from: {@code m.topic}, {@code msg->topic}. */
    public static final String TOPIC_FIELD = "topic";
    private static final Pattern PRAGMA_PACK = Pattern.compile("#\\s*pragma\\s+pack\\s*\\(([^)]*)\\)");

    private final Parser parser;

    public CppFileScanner() {
        this.parser = new Parser(CppLanguage.get());
    }

    @Override
    public void close() {
        parser.close();
    }

    /** A registered macro name found in the tree. {@code end} is the char offset after the name. */
    private record Occurrence(Spec spec, int start, int end, SourceLoc loc, String enclosingClass) {}

    /** Walk context: the enclosing function, class and namespace path ("" at global scope) of the nodes below. */
    private record Ctx(String function, String cls, String ns) {}

    /** A comparison that may test a dispatch subject; resolved after the walk (see {@link #resolvePending}). */
    private record Pending(Node left, Node right, String op, String function) {}

    public FileScan scan(Path file, String text) {
        // UTF-16LE: tree-sitter byte offsets divided by two are Java char offsets, and point
        // columns divided by two are UTF-16 columns, the unit LSP positions use.
        try (Tree tree = parser.parse(text, InputEncoding.UTF_16LE)
                .orElseThrow(() -> new IllegalStateException("tree-sitter returned no tree for " + file))) {
            Node root = tree.getRootNode();
            var st = new FileState(file, text);
            walk(root, st);
            resolvePending(st);
            List<Span> entrySpans = st.buildMaps();
            List<IdUse> uses = new ArrayList<>(st.uses.size());
            for (IdUse u : st.uses) {
                boolean inEntry = entrySpans.stream().anyMatch(s -> s.contains(u.offset()));
                uses.add(inEntry ? new IdUse(u.name(), UseKind.HANDLER, u.loc(), u.offset(), u.function(), null) : u);
            }
            return new FileScan(file, root.hasError(), List.copyOf(st.defs), List.copyOf(st.maps),
                    List.copyOf(st.decls), List.copyOf(st.classes), List.copyOf(st.warnings),
                    List.copyOf(uses), List.copyOf(st.functions), List.copyOf(st.structs),
                    List.copyOf(st.fieldConsts),
                    st.accesses.stream().sorted(java.util.Comparator.comparingInt(RecordAccess::offset)).toList(),
                    List.copyOf(st.methods), List.copyOf(st.includes), List.copyOf(st.typeConsts),
                    st.typeUses.stream().sorted(java.util.Comparator.comparingInt(TypeUse::offset)).toList());
        }
    }

    private static final class FileState {
        final Path file;
        final String text;
        final int[] lineStarts;
        final List<Occurrence> occurrences = new ArrayList<>();
        final List<MessageIdDef> defs = new ArrayList<>();
        final List<MapDef> maps = new ArrayList<>();
        final List<MapDecl> decls = new ArrayList<>();
        final List<ClassDecl> classes = new ArrayList<>();
        final List<Warning> warnings = new ArrayList<>();
        final List<IdUse> uses = new ArrayList<>();
        final List<FunctionDef> functions = new ArrayList<>();
        final List<StructDef> structs = new ArrayList<>();
        final List<FieldConstDef> fieldConsts = new ArrayList<>();
        final List<RecordAccess> accesses = new ArrayList<>();
        final List<MethodDecl> methods = new ArrayList<>();
        final List<Include> includes = new ArrayList<>();
        final List<TypeConstDef> typeConsts = new ArrayList<>();
        final List<TypeUse> typeUses = new ArrayList<>();
        /** "function\0subject" for each subject compared against a {@code msg::} constant. */
        final Set<String> subjects = new HashSet<>();
        final List<Pending> pending = new ArrayList<>();

        FileState(Path file, String text) {
            this.file = file;
            this.text = text;
            List<Integer> starts = new ArrayList<>();
            starts.add(0);
            for (int i = 0; i < text.length(); i++) {
                if (text.charAt(i) == '\n') starts.add(i + 1);
            }
            this.lineStarts = starts.stream().mapToInt(Integer::intValue).toArray();
        }

        String text(Node n) {
            return text.substring(n.getStartByte() / 2, n.getEndByte() / 2);
        }

        int start(Node n) {
            return n.getStartByte() / 2;
        }

        Span span(Node n) {
            return new Span(n.getStartByte() / 2, n.getEndByte() / 2);
        }

        SourceLoc loc(Node n) {
            var p = n.getStartPoint();
            return new SourceLoc(file, p.row() + 1, p.column() / 2 + 1);
        }

        /** The text of 0-based line {@code i}, without the line break. */
        String line(int i) {
            int s = lineStarts[i];
            int e = i + 1 < lineStarts.length ? lineStarts[i + 1] : text.length();
            String l = text.substring(s, e);
            return l.replaceAll("[\\r\\n]+$", "");
        }

        int lineCount() {
            return lineStarts.length;
        }

        /**
         * The comment block directly above 0-based line {@code row}: contiguous {@code //} lines
         * or one {@code /* ... * /} block, with comment markers removed. "" when there is none.
         */
        String commentAbove(int row) {
            List<String> lines = new ArrayList<>();
            int i = row - 1;
            if (i >= 0 && line(i).strip().endsWith("*/")) {
                for (; i >= 0; i--) {
                    String l = line(i).strip();
                    lines.addFirst(l);
                    if (l.startsWith("/*")) break;
                }
                return stripComment(String.join("\n", lines));
            }
            for (; i >= 0; i--) {
                String l = line(i).strip();
                if (!l.startsWith("//")) break;
                lines.addFirst(l);
            }
            return stripComment(String.join("\n", lines));
        }

        /** The {@code //} comment at the end of 0-based line {@code row}, after code. "" when none. */
        String trailingComment(int row) {
            String l = line(row);
            boolean inStr = false;
            for (int i = 0; i + 1 < l.length(); i++) {
                char c = l.charAt(i);
                if (c == '"' && (i == 0 || l.charAt(i - 1) != '\\')) inStr = !inStr;
                if (!inStr && c == '/' && l.charAt(i + 1) == '/') {
                    return l.substring(0, i).isBlank() ? "" : l.substring(i + 2).strip();
                }
            }
            return "";
        }

        /** Doc comment for a definition on 0-based line {@code row}: the block above plus the trailing comment. */
        String docComment(int row) {
            String above = commentAbove(row);
            String trailing = trailingComment(row);
            if (above.isEmpty()) return trailing;
            if (trailing.isEmpty()) return above;
            return above + "\n" + trailing;
        }

        /** The comment heading the run of field-constant defines that contains 0-based line {@code row}. */
        String groupComment(int row) {
            int i = row - 1;
            while (i >= 0 && isFieldDefine(line(i))) i--;
            if (i < 0 || !line(i).strip().startsWith("//")) return "";
            return commentAbove(i + 1);
        }

        boolean isPacked(int offset) {
            Matcher m = PRAGMA_PACK.matcher(text);
            m.region(0, offset);
            String last = null;
            while (m.find()) last = m.group(1).strip();
            return last != null && !last.isEmpty() && !last.startsWith("pop") && !last.equals("show");
        }

        List<Span> buildMaps() {
            List<Span> entrySpans = new ArrayList<>();
            MapBuilder open = null;
            int consumedTo = 0;
            for (Occurrence o : occurrences) {
                if (o.end <= consumedTo) {
                    continue; // inside the argument list of the previous macro
                }
                Spec spec = o.spec;
                Optional<Args> parsed = Args.read(text, o.end);
                if (parsed.isEmpty()) {
                    warnings.add(new Warning(o.loc, spec.name() + " without an argument list; ignored"));
                    continue;
                }
                Args args = parsed.get();
                consumedTo = args.end;
                if (args.values.size() != spec.argCount()) {
                    warnings.add(new Warning(o.loc, spec.name() + " expects " + spec.argCount()
                            + " argument(s), found " + args.values.size() + "; ignored"));
                    continue;
                }
                switch (spec.role()) {
                    case DECLARE -> decls.add(new MapDecl(spec.family(), o.enclosingClass, o.loc));
                    case BEGIN -> {
                        if (open != null) {
                            warnings.add(new Warning(open.loc, "BEGIN_" + open.family.token()
                                    + "_MAP(" + open.className + ") has no END before the next BEGIN"));
                            maps.add(open.build(null));
                        }
                        open = new MapBuilder(spec.family(), args.values.get(0), args.values.get(1), o.loc);
                    }
                    case END -> {
                        if (open == null) {
                            warnings.add(new Warning(o.loc, spec.name() + " without a matching BEGIN"));
                        } else {
                            if (open.family != spec.family()) {
                                warnings.add(new Warning(o.loc, spec.name() + " closes a "
                                        + open.family.token() + " map"));
                            }
                            maps.add(open.build(o.loc));
                            open = null;
                        }
                    }
                    case ENTRY -> {
                        entrySpans.add(new Span(o.start, args.end));
                        if (open == null) {
                            warnings.add(new Warning(o.loc, spec.name() + " outside any map; ignored"));
                            continue;
                        }
                        if (open.family != spec.family()) {
                            warnings.add(new Warning(o.loc, spec.name() + " (" + spec.family().token()
                                    + ") inside a " + open.family.token() + " map"));
                        }
                        List<String> v = args.values;
                        open.entries.add(new MapEntry(spec.name(), spec.kind(), spec.family(),
                                spec.messageArg() >= 0 ? v.get(spec.messageArg()) : null,
                                spec.addressArg() >= 0 ? v.get(spec.addressArg()) : null,
                                spec.handlerArg() >= 0 ? handlerName(v.get(spec.handlerArg())) : null,
                                v, o.loc));
                    }
                }
            }
            if (open != null) {
                warnings.add(new Warning(open.loc, "BEGIN_" + open.family.token() + "_MAP("
                        + open.className + ") has no END before end of file"));
                maps.add(open.build(null));
            }
            return entrySpans;
        }
    }

    private static boolean isFieldDefine(String line) {
        String l = line.strip();
        if (!l.startsWith("#")) return false;
        l = l.substring(1).strip();
        if (!l.startsWith("define")) return false;
        l = l.substring(6).strip();
        for (String p : FIELD_PREFIXES) {
            if (l.startsWith(p)) return true;
        }
        return false;
    }

    /** Removes comment markers from a comment block and trims each line. */
    static String stripComment(String c) {
        if (c.isEmpty()) return c;
        List<String> out = new ArrayList<>();
        for (String l : c.split("\n")) {
            String s = l.strip();
            if (s.startsWith("//")) s = s.substring(2);
            else {
                if (s.startsWith("/*")) s = s.substring(2);
                if (s.endsWith("*/")) s = s.substring(0, s.length() - 2);
                if (s.startsWith("*")) s = s.substring(1);
            }
            out.add(s.strip());
        }
        return String.join("\n", out).strip();
    }

    private static final class MapBuilder {
        final MapFamily family;
        final String className;
        final String baseClassName;
        final SourceLoc loc;
        final List<MapEntry> entries = new ArrayList<>();

        MapBuilder(MapFamily family, String className, String baseClassName, SourceLoc loc) {
            this.family = family;
            this.className = className;
            this.baseClassName = baseClassName;
            this.loc = loc;
        }

        MapDef build(SourceLoc end) {
            return new MapDef(family, className, baseClassName, loc, end, List.copyOf(entries));
        }
    }

    /** {@code &P2PThisClass::OnX}, {@code &Cls::OnX} or {@code OnX} all name the member {@code OnX}. */
    static String handlerName(String arg) {
        String s = arg.strip();
        if (s.startsWith("&")) {
            s = s.substring(1).strip();
        }
        int colons = s.lastIndexOf("::");
        return colons >= 0 ? s.substring(colons + 2).strip() : s;
    }

    private void walk(Node root, FileState st) {
        Deque<Ctx> ctx = new ArrayDeque<>();
        ctx.push(new Ctx(null, null, ""));
        try (TreeCursor c = root.walk()) {
            while (true) {
                Node n = c.getCurrentNode();
                Ctx here = ctx.peek();
                Ctx mine = here;
                boolean descend = true;
                switch (n.getType()) {
                    case "preproc_def" -> {
                        onDefine(n, st);
                        descend = false;
                    }
                    case "preproc_include" -> {
                        onInclude(n, st);
                        descend = false;
                    }
                    case "namespace_definition" -> {
                        Optional<Node> nsName = n.getChildByFieldName("name");
                        if (nsName.isPresent()) {
                            String nm = st.text(nsName.get()).replaceAll("\\s+", "");
                            mine = new Ctx(here.function, here.cls, here.ns.isEmpty() ? nm : here.ns + "::" + nm);
                        }
                    }
                    case "preproc_function_def", "comment", "string_literal", "raw_string_literal",
                         "char_literal", "concatenated_string", "system_lib_string" -> descend = false;
                    case "class_specifier", "struct_specifier" -> {
                        String name = onClass(n, st);
                        if (name != null) mine = new Ctx(here.function, name, here.ns);
                    }
                    case "function_definition" -> {
                        FunctionDef fd = onFunction(n, st, here.cls);
                        if (fd != null) mine = new Ctx(fd.qualifiedName(), here.cls, here.ns);
                    }
                    case "declaration" -> onDeclaration(n, st, here.ns);
                    case "call_expression" -> {
                        onTopicSend(n, st, here.function);
                        onLiteralArgs(n, st, here.function);
                        onCall(n, st, here.function);
                    }
                    case "qualified_identifier" -> onQualified(n, st, here.function);
                    case "binary_expression" -> onBinary(n, st, here.function);
                    default -> {
                        if (n.getChildCount() == 0) {
                            onLeaf(n, st, here.function);
                        }
                    }
                }
                if (descend && c.gotoFirstChild()) {
                    ctx.push(mine);
                    continue;
                }
                while (!c.gotoNextSibling()) {
                    if (!c.gotoParent()) {
                        return;
                    }
                    ctx.pop();
                }
            }
        }
    }

    private static void onLeaf(Node n, FileState st, String function) {
        int len = (n.getEndByte() - n.getStartByte()) / 2;
        if (len < 6) {
            return;
        }
        String text = st.text(n);
        if (text.startsWith(ID_PREFIX) && n.getType().equals("identifier")) {
            onIdUse(n, text, st, function);
            return;
        }
        Optional<Spec> spec = MapMacros.lookup(text);
        if (spec.isEmpty()) {
            return;
        }
        String enclosing = spec.get().role() == Role.DECLARE ? enclosingClass(n, st) : null;
        st.occurrences.add(new Occurrence(spec.get(), st.start(n), n.getEndByte() / 2, st.loc(n), enclosing));
    }

    /** Classifies a {@code P2Pmsg_} identifier by its syntactic parent. Map entries are reclassified later. */
    private static void onIdUse(Node n, String name, FileState st, String function) {
        Optional<Node> parentOpt = n.getParent();
        UseKind kind = UseKind.USE;
        Arg recordArg = null;
        if (parentOpt.isPresent()) {
            Node parent = parentOpt.get();
            switch (parent.getType()) {
                case "init_declarator" -> {
                    // `P2PmsgID P2Pmsg_X = L"..."` names the definition itself, recorded by onDeclaration.
                    Optional<Node> decl = parent.getChildByFieldName("declarator");
                    if (decl.isPresent() && decl.get().getStartByte() == n.getStartByte()) {
                        return;
                    }
                }
                case "argument_list" -> {
                    String callee = parent.getParent().map(g -> calleeName(g, st)).orElse("");
                    kind = MATCH_CALLS.contains(callee) ? UseKind.COMPARE : UseKind.SEND;
                    recordArg = nextArg(n, st);
                }
                case "initializer_list" -> {
                    if (parent.getParent().map(g -> g.getType().equals("argument_list")).orElse(false)) {
                        kind = UseKind.SEND;
                        recordArg = nextArg(n, st);
                    }
                }
                case "binary_expression" -> {
                    String op = parent.getChildByFieldName("operator").map(st::text).orElse("");
                    if (op.equals("==") || op.equals("!=")) kind = UseKind.COMPARE;
                }
                default -> { }
            }
        }
        st.uses.add(new IdUse(name, kind, st.loc(n), st.start(n), function, recordArg));
    }

    /** The bare name of the function a call or new expression invokes ("" when unknown). */
    private static String calleeName(Node call, FileState st) {
        if (!call.getType().equals("call_expression")) return "";
        Optional<Node> f = call.getChildByFieldName("function");
        if (f.isEmpty()) return "";
        Node fn = f.get();
        return switch (fn.getType()) {
            case "field_expression" -> fn.getChildByFieldName("field").map(st::text).orElse("");
            case "qualified_identifier" -> fn.getChildByFieldName("name").map(st::text).orElse("");
            default -> st.text(fn).strip();
        };
    }

    private static Arg nextArg(Node n, FileState st) {
        Optional<Node> next = n.getNextNamedSibling();
        while (next.isPresent() && next.get().getType().equals("comment")) {
            next = next.get().getNextNamedSibling();
        }
        return next.map(x -> new Arg(st.text(x), st.span(x), x.getType().equals("identifier"))).orElse(null);
    }

    private static String enclosingClass(Node n, FileState st) {
        for (Optional<Node> p = n.getParent(); p.isPresent(); p = p.get().getParent()) {
            String t = p.get().getType();
            if (t.equals("class_specifier") || t.equals("struct_specifier")) {
                return p.get().getChildByFieldName("name").map(st::text).orElse(null);
            }
        }
        return null;
    }

    private static void onDefine(Node n, FileState st) {
        Optional<Node> name = n.getChildByFieldName("name");
        if (name.isEmpty()) {
            return;
        }
        String macro = st.text(name.get());
        int row = name.get().getStartPoint().row();
        String raw = n.getChildByFieldName("value").map(st::text).map(String::strip).orElse("");
        if (macro.startsWith(ID_PREFIX)) {
            Matcher m = STRING_LITERAL.matcher(raw);
            String literal = m.matches() ? m.group(1) : null;
            st.defs.add(new MessageIdDef(macro, literal, raw, st.loc(name.get()), DefKind.DEFINE, st.docComment(row)));
            if (literal == null) {
                st.warnings.add(new Warning(st.loc(name.get()),
                        macro + " is not defined as a single string literal: " + raw));
            }
            return;
        }
        for (String prefix : FIELD_PREFIXES) {
            if (macro.startsWith(prefix)) {
                Matcher m = NARROW_LITERAL.matcher(raw);
                if (m.matches()) {
                    st.fieldConsts.add(new FieldConstDef(macro, m.group(1), st.trailingComment(row),
                            st.groupComment(row), st.loc(name.get())));
                }
                return;
            }
        }
    }

    /** {@code [static] [const] P2PmsgID P2Pmsg_X = L"Wire";} defines a framework message ID. */
    private static void onDeclaration(Node n, FileState st, String ns) {
        if (ns.equals("msg") || ns.endsWith("::msg")) onTypeConst(n, st, ns);
        Optional<Node> type = n.getChildByFieldName("type");
        if (type.isEmpty() || !st.text(type.get()).equals("P2PmsgID")) {
            return;
        }
        for (Node d : n.getChildrenByFieldName("declarator")) {
            if (!d.getType().equals("init_declarator")) continue;
            Optional<Node> id = d.getChildByFieldName("declarator");
            Optional<Node> value = d.getChildByFieldName("value");
            if (id.isEmpty() || value.isEmpty() || !id.get().getType().equals("identifier")) continue;
            String name = st.text(id.get());
            if (!name.startsWith(ID_PREFIX)) continue;
            String raw = st.text(value.get()).strip();
            Matcher m = STRING_LITERAL.matcher(raw);
            String literal = m.matches() ? m.group(1) : null;
            int row = id.get().getStartPoint().row();
            // A `static` on its own line above the declaration is part of it, not a separator.
            int docRow = n.getStartPoint().row();
            String doc = st.docComment(docRow);
            if (docRow != row) {
                String trailing = st.trailingComment(row);
                doc = trailing.isEmpty() ? doc : (doc.isEmpty() ? trailing : doc + "\n" + trailing);
            }
            st.defs.add(new MessageIdDef(name, literal, raw, st.loc(id.get()), DefKind.VARIABLE, doc));
        }
    }

    private static String onClass(Node n, FileState st) {
        Optional<Node> name = n.getChildByFieldName("name");
        Optional<Node> body = n.getChildByFieldName("body");
        if (name.isEmpty() || body.isEmpty()) {
            return null; // forward declaration or anonymous
        }
        String className = st.text(name.get());
        List<String> bases = new ArrayList<>();
        for (Node child : n.getNamedChildren()) {
            if (!child.getType().equals("base_class_clause")) {
                continue;
            }
            for (Node b : child.getNamedChildren()) {
                switch (b.getType()) {
                    case "type_identifier", "qualified_identifier", "template_type" -> bases.add(st.text(b));
                    default -> { }
                }
            }
        }
        st.classes.add(new ClassDecl(className, List.copyOf(bases), st.loc(name.get())));

        List<StructField> fields = new ArrayList<>();
        for (Node f : body.get().getNamedChildren()) {
            if (!f.getType().equals("field_declaration")) continue;
            String ftype = f.getChildByFieldName("type").map(st::text).orElse("");
            int row = f.getEndPoint().row();
            String comment = "";
            Optional<Node> next = f.getNextSibling();
            if (next.isPresent() && next.get().getType().equals("comment")
                    && next.get().getStartPoint().row() == row) {
                comment = stripComment(st.text(next.get()));
            }
            for (Node d : f.getChildrenByFieldName("declarator")) {
                Optional<Node> fn = functionDeclarator(d);
                if (fn.isPresent()) {
                    onMethodDecl(f, d, fn.get(), st, className);
                    continue;
                }
                fields.add(new StructField(ftype, st.text(d), comment));
            }
        }
        int row = n.getStartPoint().row();
        st.structs.add(new StructDef(className, st.loc(name.get()), List.copyOf(fields),
                st.commentAbove(row), st.isPacked(st.start(n)), st.text(n)));
        return className;
    }

    private static FunctionDef onFunction(Node n, FileState st, String enclosingClass) {
        Optional<Node> body = n.getChildByFieldName("body");
        Optional<Node> decl = n.getChildByFieldName("declarator");
        while (decl.isPresent() && !decl.get().getType().equals("function_declarator")) {
            decl = decl.get().getChildByFieldName("declarator");
        }
        if (body.isEmpty() || decl.isEmpty()) return null;
        Optional<Node> nameNode = decl.get().getChildByFieldName("declarator");
        if (nameNode.isEmpty()) return null;
        Node nn = nameNode.get();
        String cls = enclosingClass;
        String name;
        String full = st.text(nn).replaceAll("\\s+", "");
        int cut = nn.getType().equals("qualified_identifier") ? full.lastIndexOf("::") : -1;
        if (cut > 0) {
            cls = full.substring(0, cut);
            name = full.substring(cut + 2);
        } else {
            name = st.text(nn).strip();
        }
        FunctionDef fd = new FunctionDef(cls, name, st.loc(nn), st.span(body.get()));
        st.functions.add(fd);
        Node fnDecl = decl.get();
        n.getChildByFieldName("declarator").ifPresent(outer ->
                st.methods.add(new MethodDecl(fd.className(), fd.name(), signature(n, outer, fnDecl, st), fd.loc(), true)));
        return fd;
    }

    /** The function_declarator under a declarator (through pointer and reference declarators), if any. */
    private static Optional<Node> functionDeclarator(Node d) {
        Optional<Node> x = Optional.of(d);
        while (x.isPresent()) {
            String t = x.get().getType();
            if (t.equals("function_declarator")) return x;
            if (!t.equals("pointer_declarator") && !t.equals("reference_declarator")) return Optional.empty();
            Optional<Node> next = x.get().getChildByFieldName("declarator");
            if (next.isEmpty() && t.equals("reference_declarator")) next = x.get().getNamedChild(0);
            x = next;
        }
        return Optional.empty();
    }

    /** A member function declared in a class body: {@code virtual msgRESULT OnX(P2PeerMsg* p);}. */
    private static void onMethodDecl(Node field, Node outer, Node fn, FileState st, String className) {
        Optional<Node> nameNode = fn.getChildByFieldName("declarator");
        if (nameNode.isEmpty()) return;
        String name = st.text(nameNode.get()).strip();
        if (!name.matches("~?[A-Za-z_]\\w*")) return; // operators, qualified names
        st.methods.add(new MethodDecl(className, name, signature(field, outer, fn, st), st.loc(nameNode.get()), false));
    }

    /**
     * The signature of a function whose declaration node is {@code decl} (a function_definition or
     * field_declaration), outer declarator {@code outer} and function_declarator {@code fn}.
     */
    private static Signature signature(Node decl, Node outer, Node fn, FileState st) {
        StringBuilder ret = new StringBuilder(decl.getChildByFieldName("type").map(st::text).orElse(""));
        for (Node x = outer; x != null && !x.getType().equals("function_declarator"); ) {
            if (x.getType().equals("pointer_declarator")) ret.append('*');
            else if (x.getType().equals("reference_declarator")) ret.append('&');
            Node next = x.getChildByFieldName("declarator").orElse(null);
            if (next == null && x.getType().equals("reference_declarator")) next = x.getNamedChild(0).orElse(null);
            x = next;
        }
        List<String> params = new ArrayList<>();
        Optional<Node> list = fn.getChildByFieldName("parameters");
        if (list.isPresent()) {
            for (Node p : list.get().getNamedChildren()) {
                switch (p.getType()) {
                    case "parameter_declaration", "optional_parameter_declaration" -> params.add(paramType(p, st));
                    case "variadic_parameter_declaration", "variadic_parameter" -> params.add("...");
                    default -> { }
                }
            }
        }
        if (params.size() == 1 && params.getFirst().equals("void")) params.clear();
        return new Signature(normalizeType(ret.toString()), List.copyOf(params));
    }

    /** A parameter's type as written, without its name or default value. */
    private static String paramType(Node p, FileState st) {
        int start = p.getStartByte() / 2;
        int end = p.getEndByte() / 2;
        Optional<Node> dflt = p.getChildByFieldName("default_value");
        if (dflt.isPresent()) {
            // cut at the '=' before the default value
            int eq = st.text.lastIndexOf('=', dflt.get().getStartByte() / 2);
            if (eq > start) end = eq;
        }
        String text = st.text.substring(start, end);
        Node id = innermostName(p.getChildByFieldName("declarator").orElse(null));
        if (id != null) {
            int is = id.getStartByte() / 2 - start;
            int ie = id.getEndByte() / 2 - start;
            if (is >= 0 && ie <= text.length()) text = text.substring(0, is) + text.substring(ie);
        }
        return normalizeType(text);
    }

    private static Node innermostName(Node d) {
        while (d != null) {
            if (d.getType().equals("identifier")) return d;
            Node next = d.getChildByFieldName("declarator").orElse(null);
            if (next == null) {
                for (Node c : d.getNamedChildren()) {
                    if (c.getType().endsWith("declarator") || c.getType().equals("identifier")) {
                        next = c;
                        break;
                    }
                }
            }
            d = next;
        }
        return null;
    }

    /** Collapses whitespace, binds {@code *} and {@code &} to the type and drops {@code struct}/{@code class}. */
    public static String normalizeType(String t) {
        String s = t.replaceAll("/\\*.*?\\*/", " ").replaceAll("\\s+", " ").strip();
        s = s.replaceAll(" ?([*&,]) ?", "$1");
        s = s.replaceAll("^(struct|class) ", "");
        return s;
    }

    /** {@code rec.U64(LANF_X, v)} and friends: record a payload field write or read. */
    private static void onCall(Node call, FileState st, String function) {
        Optional<Node> fn = call.getChildByFieldName("function");
        if (fn.isEmpty() || !fn.get().getType().equals("field_expression")) return;
        String method = fn.get().getChildByFieldName("field").map(st::text).orElse("");
        AccessRole role = RECORD_WRITERS.contains(method) ? AccessRole.WRITE
                : RECORD_READERS.contains(method) ? AccessRole.READ : null;
        if (role == null) return;
        Optional<Node> args = call.getChildByFieldName("arguments");
        if (args.isEmpty() || args.get().getNamedChildCount() == 0) return;
        Node first = args.get().getNamedChild(0).orElseThrow();
        if (!first.getType().equals("identifier")) return;
        String field = st.text(first);
        if (FIELD_PREFIXES.stream().noneMatch(field::startsWith)) return;
        // Located at the field argument: chained calls all start at the same receiver.
        st.accesses.add(new RecordAccess(field, method, role, receiverRoot(call, fn.get(), st),
                st.loc(first), st.start(first), function));
    }

    /**
     * The record variable a call chain starts from: {@code h} in {@code h.U64(..).Str(..)}. For a
     * temporary ({@code lan::Rec().Str(..)}) it is the variable the whole chain initializes or is
     * assigned to, or null.
     */
    private static String receiverRoot(Node call, Node fieldExpr, FileState st) {
        Optional<Node> obj = fieldExpr.getChildByFieldName("argument");
        while (obj.isPresent()) {
            Node o = obj.get();
            switch (o.getType()) {
                case "identifier" -> {
                    return st.text(o);
                }
                case "call_expression" -> {
                    Optional<Node> f = o.getChildByFieldName("function");
                    if (f.isPresent() && f.get().getType().equals("field_expression")) {
                        obj = f.get().getChildByFieldName("argument");
                        continue;
                    }
                    obj = Optional.empty();
                }
                case "parenthesized_expression", "pointer_expression" -> obj = Optional.ofNullable(o.getNamedChild(0).orElse(null));
                default -> obj = Optional.empty();
            }
        }
        // A temporary: climb to the outermost call of the chain and see what it initializes.
        Node top = call;
        while (true) {
            Optional<Node> p = top.getParent();
            if (p.isPresent() && p.get().getType().equals("field_expression")
                    && p.get().getParent().map(g -> g.getType().equals("call_expression")).orElse(false)) {
                top = p.get().getParent().get();
            } else {
                break;
            }
        }
        Optional<Node> p = top.getParent();
        if (p.isPresent()) {
            Node parent = p.get();
            if (parent.getType().equals("init_declarator")) {
                return parent.getChildByFieldName("declarator").map(st::text).orElse(null);
            }
            if (parent.getType().equals("assignment_expression")) {
                return parent.getChildByFieldName("left").filter(l -> l.getType().equals("identifier"))
                        .map(st::text).orElse(null);
            }
        }
        return null;
    }

    // ---- C++23 dialect ---------------------------------------------------------------------------

    private static void onInclude(Node n, FileState st) {
        Optional<Node> path = n.getChildByFieldName("path");
        if (path.isEmpty()) return;
        String t = st.text(path.get()).strip();
        if (t.length() < 2) return;
        boolean system = t.charAt(0) == '<';
        st.includes.add(new Include(t.substring(1, t.length() - 1).strip(), system, st.loc(n)));
    }

    /** {@code inline constexpr std::string_view X = "Wire";} inside a namespace named msg. */
    private static void onTypeConst(Node n, FileState st, String ns) {
        Optional<Node> type = n.getChildByFieldName("type");
        if (type.isEmpty()) return;
        String t = st.text(type.get()).replaceAll("\\s+", "");
        if (!t.equals("std::string_view") && !t.equals("::std::string_view") && !t.equals("string_view")) return;
        String head = st.text.substring(st.start(n), type.get().getStartByte() / 2);
        if (!head.matches("(?s).*\\bconstexpr\\b.*")) return;
        for (Node d : n.getChildrenByFieldName("declarator")) {
            if (!d.getType().equals("init_declarator")) continue;
            Optional<Node> id = d.getChildByFieldName("declarator");
            Optional<Node> value = d.getChildByFieldName("value");
            if (id.isEmpty() || value.isEmpty() || !id.get().getType().equals("identifier")) continue;
            Matcher m = NARROW_LITERAL.matcher(st.text(value.get()).strip());
            if (!m.matches()) continue;
            int row = id.get().getStartPoint().row();
            st.typeConsts.add(new TypeConstDef(ns, st.text(id.get()), m.group(1), st.loc(id.get()), st.docComment(row)));
        }
    }

    /** The constant name of a {@code msg::X} reference, or null. */
    private static String msgRef(Node n, FileState st) {
        Node x = unparen(n);
        if (!x.getType().equals("qualified_identifier")) return null;
        Optional<Node> name = x.getChildByFieldName("name");
        if (name.isEmpty()) return null;
        Matcher m = MSG_REF.matcher(st.text(x).replaceAll("\\s+", ""));
        return m.matches() ? m.group(1) : null;
    }

    private static Node unparen(Node n) {
        Node x = n;
        while (x.getType().equals("parenthesized_expression") && x.getNamedChildCount() == 1) {
            x = x.getNamedChild(0).orElseThrow();
        }
        return x;
    }

    private static boolean isTopic(Node n, FileState st) {
        Node x = unparen(n);
        return x.getType().equals("field_expression")
                && x.getChildByFieldName("field").map(st::text).map(TOPIC_FIELD::equals).orElse(false);
    }

    /** The value of a single string literal operand, or null. */
    private static String literalValue(Node n, FileState st) {
        Node x = unparen(n);
        if (!x.getType().equals("string_literal")) return null;
        Matcher m = STRING_LITERAL.matcher(st.text(x).strip());
        return m.matches() ? m.group(1) : null;
    }

    private static String binaryOp(Node n, FileState st) {
        return n.getChildByFieldName("operator").map(st::text).orElse("");
    }

    /** {@code msg::X} anywhere: a comparison, a call argument (send) or another use. */
    private static void onQualified(Node n, FileState st, String function) {
        if (n.getParent().map(p -> p.getType().equals("qualified_identifier")).orElse(false)) return;
        String name = msgRef(n, st);
        if (name == null) return;
        // Climb through parentheses and the branches (not the condition) of a ?: expression.
        Node cur = n;
        Node p = n.getParent().orElse(null);
        while (p != null && (p.getType().equals("parenthesized_expression")
                || (p.getType().equals("conditional_expression") && !isCondition(p, cur)))) {
            cur = p;
            p = p.getParent().orElse(null);
        }
        UseKind kind = UseKind.USE;
        String op = "";
        String subject = "";
        if (p != null) {
            switch (p.getType()) {
                case "binary_expression" -> {
                    String o = binaryOp(p, st);
                    if (o.equals("==") || o.equals("!=")) {
                        kind = UseKind.COMPARE;
                        op = o;
                        Node left = p.getChildByFieldName("left").orElse(null);
                        Node right = p.getChildByFieldName("right").orElse(null);
                        Node other = left != null && left.equals(cur) ? right : left;
                        if (other != null) {
                            subject = st.text(other).strip();
                            st.subjects.add(function + "\0" + subject);
                        }
                    }
                }
                case "argument_list" -> kind = UseKind.SEND;
                case "initializer_list" -> {
                    if (p.getParent().map(g -> g.getType().equals("argument_list")).orElse(false)) kind = UseKind.SEND;
                }
                default -> { }
            }
        }
        st.typeUses.add(new TypeUse(st.text(n), TypeForm.CONSTANT, "msg::" + name, kind, op, subject,
                st.loc(n), st.start(n), function, false));
    }

    private static boolean isCondition(Node conditional, Node child) {
        return conditional.getChildByFieldName("condition").map(c -> c.equals(child)).orElse(false);
    }

    /**
     * {@code m.topic == "key"} (literal) and {@code m.topic != topic_} (dynamic). Comparisons of
     * other operands are kept pending: they count when the operand is a subject the same function
     * compares against a {@code msg::} constant ({@code type} in tools/web).
     */
    private static void onBinary(Node n, FileState st, String function) {
        String op = binaryOp(n, st);
        if (!op.equals("==") && !op.equals("!=")) return;
        Node left = n.getChildByFieldName("left").orElse(null);
        Node right = n.getChildByFieldName("right").orElse(null);
        if (left == null || right == null) return;
        if (msgRef(left, st) != null || msgRef(right, st) != null) return; // onQualified records it
        boolean lt = isTopic(left, st);
        boolean rt = isTopic(right, st);
        if (lt || rt) {
            Node subject = lt ? left : right;
            addTest(subject, lt ? right : left, op, st, function);
            return;
        }
        st.pending.add(new Pending(left, right, op, function));
    }

    private static void resolvePending(FileState st) {
        for (Pending p : st.pending) {
            String l = st.text(p.left()).strip();
            String r = st.text(p.right()).strip();
            if (st.subjects.contains(p.function() + "\0" + l)) {
                addTest(p.left(), p.right(), p.op(), st, p.function());
            } else if (st.subjects.contains(p.function() + "\0" + r)) {
                addTest(p.right(), p.left(), p.op(), st, p.function());
            }
        }
    }

    /** A comparison of a dispatch subject against {@code other}: a literal type or a dynamic one. */
    private static void addTest(Node subject, Node other, String op, FileState st, String function) {
        String subj = st.text(subject).strip();
        String lit = literalValue(other, st);
        Node o = unparen(other);
        if (lit != null) {
            st.typeUses.add(new TypeUse(st.text(o), TypeForm.LITERAL, lit, UseKind.COMPARE, op, subj,
                    st.loc(o), st.start(o), function, true));
        } else {
            String t = st.text(o).strip();
            st.typeUses.add(new TypeUse(t, TypeForm.DYNAMIC, t, UseKind.COMPARE, op, subj,
                    st.loc(o), st.start(o), function, true));
        }
    }

    /** {@code send(dst, "topic", payload)} or {@code make_frame(src, dst, "topic", payload)}: a C++23 send with a literal type. */
    private static void onTopicSend(Node call, FileState st, String function) {
        Integer at = TOPIC_SEND_CALLS.get(calleeName(call, st));
        if (at == null) return;
        Optional<Node> args = call.getChildByFieldName("arguments");
        if (args.isEmpty()) return;
        List<Node> a = args.get().getNamedChildren().stream().filter(x -> !x.getType().equals("comment")).toList();
        if (a.size() <= at) return;
        String lit = literalValue(a.get(at), st);
        if (lit == null) return;
        Node o = unparen(a.get(at));
        st.typeUses.add(new TypeUse(st.text(o), TypeForm.LITERAL, lit, UseKind.SEND, "", "",
                st.loc(o), st.start(o), function, true));
    }

    /**
     * Every other string literal passed to a call ({@code make_frame("shell", a, "press", "")}'s
     * "shell", {@code make_unique<leaf_hub>(p, "seg")}) as a LITERAL USE candidate. Most are not types: the
     * index keeps one only when its value is the wire name of a constant or of a literal type
     * compared or sent elsewhere ({@link Index}), where it may be a send the scanner can't see.
     */
    private static void onLiteralArgs(Node call, FileState st, String function) {
        Optional<Node> args = call.getChildByFieldName("arguments");
        if (args.isEmpty()) return;
        Integer topicAt = TOPIC_SEND_CALLS.get(calleeName(call, st));
        List<Node> a = args.get().getNamedChildren().stream().filter(x -> !x.getType().equals("comment")).toList();
        for (int i = 0; i < a.size(); i++) {
            if (topicAt != null && i == topicAt) continue; // onTopicSend records it as a SEND
            String lit = literalValue(a.get(i), st);
            if (lit == null) continue;
            Node o = unparen(a.get(i));
            st.typeUses.add(new TypeUse(st.text(o), TypeForm.LITERAL, lit, UseKind.USE, "", "",
                    st.loc(o), st.start(o), function, true));
        }
    }

    /** A macro argument list read from source text. {@code end} is the offset after ')'. */
    record Args(List<String> values, int end) {
        static Optional<Args> read(String s, int pos) {
            int i = skipSpace(s, pos);
            if (i >= s.length() || s.charAt(i) != '(') {
                return Optional.empty();
            }
            List<String> values = new ArrayList<>();
            StringBuilder cur = new StringBuilder();
            int depth = 0;
            for (; i < s.length(); i++) {
                char ch = s.charAt(i);
                if (ch == '/' && i + 1 < s.length() && (s.charAt(i + 1) == '/' || s.charAt(i + 1) == '*')) {
                    i = skipComment(s, i) - 1;
                    cur.append(' ');
                    continue;
                }
                if (ch == '"' || ch == '\'') {
                    int close = skipQuoted(s, i);
                    if (depth >= 1) cur.append(s, i, close);
                    i = close - 1;
                    continue;
                }
                if (ch == '\\' && i + 1 < s.length() && (s.charAt(i + 1) == '\n' || s.charAt(i + 1) == '\r')) {
                    continue; // line continuation
                }
                if (ch == '(' || ch == '[' || ch == '{') {
                    if (depth++ == 0) continue;
                } else if (ch == ')' || ch == ']' || ch == '}') {
                    if (--depth == 0) {
                        String last = normalize(cur);
                        if (!last.isEmpty() || !values.isEmpty()) values.add(last);
                        return Optional.of(new Args(List.copyOf(values), i + 1));
                    }
                } else if (ch == ',' && depth == 1) {
                    values.add(normalize(cur));
                    cur.setLength(0);
                    continue;
                }
                cur.append(ch);
            }
            return Optional.empty(); // unbalanced
        }

        private static String normalize(StringBuilder b) {
            return b.toString().strip().replaceAll("\\s+", " ");
        }

        private static int skipSpace(String s, int i) {
            while (i < s.length()) {
                char ch = s.charAt(i);
                if (Character.isWhitespace(ch) || (ch == '\\' && i + 1 < s.length()
                        && (s.charAt(i + 1) == '\n' || s.charAt(i + 1) == '\r'))) {
                    i++;
                } else if (ch == '/' && i + 1 < s.length() && (s.charAt(i + 1) == '/' || s.charAt(i + 1) == '*')) {
                    i = skipComment(s, i);
                } else {
                    break;
                }
            }
            return i;
        }

        private static int skipComment(String s, int i) {
            if (s.charAt(i + 1) == '/') {
                int nl = s.indexOf('\n', i);
                return nl < 0 ? s.length() : nl;
            }
            int close = s.indexOf("*/", i + 2);
            return close < 0 ? s.length() : close + 2;
        }

        private static int skipQuoted(String s, int i) {
            char q = s.charAt(i);
            for (int j = i + 1; j < s.length(); j++) {
                char ch = s.charAt(j);
                if (ch == '\\') {
                    j++;
                } else if (ch == q || ch == '\n') {
                    return j + 1;
                }
            }
            return s.length();
        }
    }
}
