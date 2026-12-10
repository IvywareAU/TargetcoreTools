package com.ivyware.targetcore.tools.index;

import com.ivyware.targetcore.tools.index.MapMacros.Role;
import com.ivyware.targetcore.tools.index.MapMacros.Spec;
import com.ivyware.targetcore.tools.index.Model.ClassDecl;
import com.ivyware.targetcore.tools.index.Model.FileScan;
import com.ivyware.targetcore.tools.index.Model.MapDecl;
import com.ivyware.targetcore.tools.index.Model.MapDef;
import com.ivyware.targetcore.tools.index.Model.MapEntry;
import com.ivyware.targetcore.tools.index.Model.MessageIdDef;
import com.ivyware.targetcore.tools.index.Model.SourceLoc;
import com.ivyware.targetcore.tools.index.Model.Warning;
import com.ivyware.targetcore.tools.treesitter.CppLanguage;
import io.github.treesitter.jtreesitter.InputEncoding;
import io.github.treesitter.jtreesitter.Node;
import io.github.treesitter.jtreesitter.Parser;
import io.github.treesitter.jtreesitter.Tree;
import io.github.treesitter.jtreesitter.TreeCursor;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Scans one C++ source with tree-sitter and extracts {@code P2Pmsg_} definitions, map blocks,
 * DECLARE sites and class declarations.
 *
 * <p>Map macros sit at file scope without semicolons, so tree-sitter recovers them as ERROR,
 * declaration or call nodes depending on context. The scanner does not rely on that shape: it
 * takes the leaf tokens whose text is a registered macro name. Comments, string literals and
 * {@code #define} bodies are not descended into, so a macro named in a comment or a string is
 * never counted. The argument list is then read from the balanced parentheses that follow the
 * token.
 *
 * <p>Not thread-safe: use one scanner per thread.
 */
public final class CppFileScanner implements AutoCloseable {
    private static final Pattern STRING_LITERAL = Pattern.compile(
            "^(?:L|u8|u|U)?\"((?:[^\"\\\\]|\\\\.)*)\"\\s*(?://.*|/\\*.*?\\*/\\s*)?$", Pattern.DOTALL);

    private final Parser parser;

    public CppFileScanner() {
        this.parser = new Parser(CppLanguage.get());
    }

    @Override
    public void close() {
        parser.close();
    }

    /** A registered macro name found in the tree. {@code end} is the char offset after the name. */
    private record Occurrence(Spec spec, int end, SourceLoc loc, String enclosingClass) {}

    public FileScan scan(Path file, String text) {
        // UTF-16LE: tree-sitter byte offsets divided by two are Java char offsets.
        try (Tree tree = parser.parse(text, InputEncoding.UTF_16LE)
                .orElseThrow(() -> new IllegalStateException("tree-sitter returned no tree for " + file))) {
            Node root = tree.getRootNode();
            var state = new FileState(file, text);
            walk(root, state);
            state.buildMaps();
            return new FileScan(file, root.hasError(), List.copyOf(state.defs), List.copyOf(state.maps),
                    List.copyOf(state.decls), List.copyOf(state.classes), List.copyOf(state.warnings));
        }
    }

    private static final class FileState {
        final Path file;
        final String text;
        final List<Occurrence> occurrences = new ArrayList<>();
        final List<MessageIdDef> defs = new ArrayList<>();
        final List<MapDef> maps = new ArrayList<>();
        final List<MapDecl> decls = new ArrayList<>();
        final List<ClassDecl> classes = new ArrayList<>();
        final List<Warning> warnings = new ArrayList<>();

        FileState(Path file, String text) {
            this.file = file;
            this.text = text;
        }

        String text(Node n) {
            return text.substring(n.getStartByte() / 2, n.getEndByte() / 2);
        }

        SourceLoc loc(Node n) {
            var p = n.getStartPoint();
            return new SourceLoc(file, p.row() + 1, p.column() / 2 + 1);
        }

        SourceLoc locAt(int offset) {
            int line = 1;
            int lineStart = 0;
            for (int i = 0; i < offset && i < text.length(); i++) {
                if (text.charAt(i) == '\n') {
                    line++;
                    lineStart = i + 1;
                }
            }
            return new SourceLoc(file, line, offset - lineStart + 1);
        }

        void buildMaps() {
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
        }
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
        try (TreeCursor c = root.walk()) {
            while (true) {
                Node n = c.getCurrentNode();
                boolean descend = true;
                switch (n.getType()) {
                    case "preproc_def" -> {
                        onDefine(n, st);
                        descend = false;
                    }
                    case "preproc_function_def", "comment", "string_literal", "raw_string_literal",
                         "char_literal", "concatenated_string", "system_lib_string" -> descend = false;
                    case "class_specifier", "struct_specifier" -> onClass(n, st);
                    default -> {
                        if (n.getChildCount() == 0) {
                            onLeaf(n, st);
                        }
                    }
                }
                if (descend && c.gotoFirstChild()) {
                    continue;
                }
                while (!c.gotoNextSibling()) {
                    if (!c.gotoParent()) {
                        return;
                    }
                }
            }
        }
    }

    private static void onLeaf(Node n, FileState st) {
        int len = (n.getEndByte() - n.getStartByte()) / 2;
        if (len < 6) {
            return;
        }
        Optional<Spec> spec = MapMacros.lookup(st.text(n));
        if (spec.isEmpty()) {
            return;
        }
        String enclosing = spec.get().role() == Role.DECLARE ? enclosingClass(n, st) : null;
        st.occurrences.add(new Occurrence(spec.get(), n.getEndByte() / 2, st.loc(n), enclosing));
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
        if (!macro.startsWith("P2Pmsg_")) {
            return;
        }
        String raw = n.getChildByFieldName("value").map(st::text).map(String::strip).orElse("");
        Matcher m = STRING_LITERAL.matcher(raw);
        String literal = m.matches() ? m.group(1) : null;
        st.defs.add(new MessageIdDef(macro, literal, raw, st.loc(name.get())));
        if (literal == null) {
            st.warnings.add(new Warning(st.loc(name.get()),
                    macro + " is not defined as a single string literal: " + raw));
        }
    }

    private static void onClass(Node n, FileState st) {
        Optional<Node> name = n.getChildByFieldName("name");
        Optional<Node> body = n.getChildByFieldName("body");
        if (name.isEmpty() || body.isEmpty()) {
            return; // forward declaration or anonymous
        }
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
        st.classes.add(new ClassDecl(st.text(name.get()), List.copyOf(bases), st.loc(name.get())));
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
