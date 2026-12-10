package com.ivyware.targetcore.tools.debug;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The debug-hub record grammar (docs/debug-hub-v0.md §2): UTF-8 text, one record per line,
 * TAB-separated fields, with {@code \\ \t \n \r} escaped. The same grammar as the C++23 attach
 * agent's kgn-attach protocol.
 */
public final class Records {
    private Records() {}

    /** One record: its kind (first field) and the fields after it. */
    public record Record(String kind, List<String> fields) {
        public String field(int i) {
            return i < fields.size() ? fields.get(i) : "";
        }

        public long longField(int i) {
            String s = field(i);
            try {
                return s.isEmpty() ? 0 : Long.parseLong(s);
            } catch (NumberFormatException e) {
                return 0;
            }
        }

        @Override
        public String toString() {
            return kind + (fields.isEmpty() ? "" : "\t" + String.join("\t", fields));
        }
    }

    public static Record record(String kind, Object... fields) {
        List<String> f = new ArrayList<>(fields.length);
        for (Object o : fields) f.add(String.valueOf(o));
        return new Record(kind, List.copyOf(f));
    }

    public static String escape(String s) {
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> b.append("\\\\");
                case '\t' -> b.append("\\t");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                default -> b.append(c);
            }
        }
        return b.toString();
    }

    public static String unescape(String s) {
        if (s.indexOf('\\') < 0) return s;
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                b.append(switch (n) {
                    case 't' -> '\t';
                    case 'n' -> '\n';
                    case 'r' -> '\r';
                    default -> n; // includes '\\'; an unknown escape keeps the character
                });
            } else {
                b.append(c);
            }
        }
        return b.toString();
    }

    public static List<Record> parse(byte[] utf8) {
        return parse(new String(utf8, StandardCharsets.UTF_8));
    }

    public static List<Record> parse(String text) {
        List<Record> out = new ArrayList<>();
        for (String line : text.split("\n", -1)) {
            if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
            if (line.isEmpty()) continue;
            String[] parts = line.split("\t", -1);
            List<String> fields = new ArrayList<>(parts.length - 1);
            for (int i = 1; i < parts.length; i++) fields.add(unescape(parts[i]));
            out.add(new Record(unescape(parts[0]), List.copyOf(fields)));
        }
        return out;
    }

    public static String format(List<Record> records) {
        StringBuilder b = new StringBuilder();
        for (Record r : records) {
            b.append(escape(r.kind()));
            for (String f : r.fields()) b.append('\t').append(escape(f));
            b.append('\n');
        }
        return b.toString();
    }

    public static byte[] formatUtf8(List<Record> records) {
        return format(records).getBytes(StandardCharsets.UTF_8);
    }
}
