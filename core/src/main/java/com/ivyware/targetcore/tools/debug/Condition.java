package com.ivyware.targetcore.tools.debug;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;

/**
 * A breakpoint condition over a held message (docs/debug-hub-v1.md §5), evaluated in the adapter.
 *
 * <pre>
 * expr    := and ('||' and)*
 * and     := unary ('&&' unary)*
 * unary   := '!' unary | compare
 * compare := operand (op operand)?          op: == != &lt; &lt;= &gt; &gt;= contains
 * operand := '(' expr ')' | "string" | 'string' | number | true | false | name
 * name    := a field path (nested items joined by '/' or '.'), or topic, src, dst, hub, action
 * </pre>
 *
 * Two values compare as numbers when both parse as numbers, else as strings. A name with no value
 * (a field the message does not carry) is unequal to everything, and an ordering on it is false. A
 * bare name is true when it has a value other than "", "0" or "false".
 */
public final class Condition {
    /** Looks up a name; empty when the message has no such field. */
    public interface Values extends Function<String, Optional<String>> {}

    private sealed interface Node permits Or, And, Not, Cmp, Lit, Name {}
    private record Or(Node a, Node b) implements Node {}
    private record And(Node a, Node b) implements Node {}
    private record Not(Node a) implements Node {}
    private record Cmp(Node a, String op, Node b) implements Node {}
    private record Lit(String value) implements Node {}
    private record Name(String path) implements Node {}

    private final String text;
    private final Node root;

    private Condition(String text, Node root) {
        this.text = text;
        this.root = root;
    }

    /** Parses a condition. */
    public static Condition parse(String text) throws ParseException {
        Parser p = new Parser(text);
        Node n = p.expr();
        p.skip();
        if (p.i < text.length()) throw p.error("unexpected '" + text.substring(p.i) + "'");
        return new Condition(text.strip(), n);
    }

    public String text() {
        return text;
    }

    public boolean test(Values v) {
        return truth(eval(root, v));
    }

    private static Optional<String> eval(Node n, Values v) {
        return switch (n) {
            case Lit l -> Optional.of(l.value());
            case Name m -> v.apply(m.path());
            case Not x -> bool(!truth(eval(x.a(), v)));
            case And x -> bool(truth(eval(x.a(), v)) && truth(eval(x.b(), v)));
            case Or x -> bool(truth(eval(x.a(), v)) || truth(eval(x.b(), v)));
            case Cmp c -> bool(compare(eval(c.a(), v), c.op(), eval(c.b(), v)));
        };
    }

    private static Optional<String> bool(boolean b) {
        return Optional.of(b ? "true" : "false");
    }

    private static boolean truth(Optional<String> v) {
        return v.isPresent() && !v.get().isEmpty() && !v.get().equals("0") && !v.get().equalsIgnoreCase("false");
    }

    private static boolean compare(Optional<String> a, String op, Optional<String> b) {
        if (a.isEmpty() || b.isEmpty()) return op.equals("!=");
        String x = a.get(), y = b.get();
        if (op.equals("contains")) return x.contains(y);
        BigDecimal nx = number(x), ny = number(y);
        int c;
        if (nx != null && ny != null) {
            c = nx.compareTo(ny);
        } else if (isBool(x) && isBool(y)) {
            c = x.toLowerCase(Locale.ROOT).compareTo(y.toLowerCase(Locale.ROOT));
        } else {
            c = x.compareTo(y);
        }
        return switch (op) {
            case "==" -> c == 0;
            case "!=" -> c != 0;
            case "<" -> c < 0;
            case "<=" -> c <= 0;
            case ">" -> c > 0;
            case ">=" -> c >= 0;
            default -> false;
        };
    }

    private static boolean isBool(String s) {
        return s.equalsIgnoreCase("true") || s.equalsIgnoreCase("false");
    }

    private static BigDecimal number(String s) {
        if (s.isEmpty()) return null;
        try {
            if (s.startsWith("0x") || s.startsWith("0X")) return new BigDecimal(new java.math.BigInteger(s.substring(2), 16));
            return new BigDecimal(s.strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @Override
    public String toString() {
        return text;
    }

    /** A condition that does not parse. */
    public static final class ParseException extends Exception {
        private static final long serialVersionUID = 1L;

        ParseException(String message) {
            super(message);
        }
    }

    private static final class Parser {
        final String s;
        int i;

        Parser(String s) {
            this.s = s;
        }

        ParseException error(String what) {
            return new ParseException("condition: " + what + " at column " + (i + 1));
        }

        void skip() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        }

        boolean eat(String tok) {
            skip();
            if (s.startsWith(tok, i)) {
                i += tok.length();
                return true;
            }
            return false;
        }

        Node expr() throws ParseException {
            Node n = and();
            while (eat("||")) n = new Or(n, and());
            return n;
        }

        Node and() throws ParseException {
            Node n = unary();
            while (eat("&&")) n = new And(n, unary());
            return n;
        }

        Node unary() throws ParseException {
            skip();
            if (i < s.length() && s.charAt(i) == '!' && !s.startsWith("!=", i)) {
                i++;
                return new Not(unary());
            }
            return compare();
        }

        Node compare() throws ParseException {
            Node a = operand();
            skip();
            for (String op : new String[] {"==", "!=", "<=", ">=", "<", ">"}) {
                if (s.startsWith(op, i)) {
                    i += op.length();
                    return new Cmp(a, op, operand());
                }
            }
            if (s.startsWith("contains", i) && (i + 8 >= s.length() || !isNameChar(s.charAt(i + 8)))) {
                i += 8;
                return new Cmp(a, "contains", operand());
            }
            return a;
        }

        Node operand() throws ParseException {
            skip();
            if (i >= s.length()) throw error("expected a value");
            char c = s.charAt(i);
            if (c == '(') {
                i++;
                Node n = expr();
                if (!eat(")")) throw error("expected ')'");
                return n;
            }
            if (c == '"' || c == '\'') return new Lit(string(c));
            if (Character.isDigit(c) || ((c == '-' || c == '+') && i + 1 < s.length() && Character.isDigit(s.charAt(i + 1)))) {
                int start = i++;
                while (i < s.length() && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '.')) i++;
                return new Lit(s.substring(start, i));
            }
            if (isNameStart(c)) {
                int start = i;
                while (i < s.length() && isNameChar(s.charAt(i))) i++;
                String name = s.substring(start, i);
                if (name.equals("true") || name.equals("false")) return new Lit(name);
                return new Name(name);
            }
            throw error("unexpected '" + c + "'");
        }

        String string(char quote) throws ParseException {
            StringBuilder b = new StringBuilder();
            i++;
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == quote) return b.toString();
                if (c == '\\' && i < s.length()) c = s.charAt(i++);
                b.append(c);
            }
            throw error("unterminated string");
        }

        static boolean isNameStart(char c) {
            return Character.isLetter(c) || c == '_' || c == '@';
        }

        static boolean isNameChar(char c) {
            return Character.isLetterOrDigit(c) || c == '_' || c == '@' || c == '/' || c == '.' || c == '-';
        }
    }
}
