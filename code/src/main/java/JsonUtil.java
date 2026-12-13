import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class JsonUtil {
    private JsonUtil() {}

    static String stringify(Object value) {
        StringBuilder out = new StringBuilder();
        append(out, value);
        return out.toString();
    }

    private static void append(StringBuilder out, Object value) {
        if (value == null) { out.append("null"); return; }
        if (value instanceof String s) { quote(out, s); return; }
        if (value instanceof Number n) {
            double d = n.doubleValue();
            if (!Double.isFinite(d)) out.append("null");
            else if (n instanceof Double || n instanceof Float) out.append(String.format(java.util.Locale.ROOT, "%.6f", d).replaceAll("0+$", "").replaceAll("\\.$", ""));
            else out.append(n);
            return;
        }
        if (value instanceof Boolean b) { out.append(b); return; }
        if (value instanceof Map<?, ?> map) {
            out.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (!first) out.append(',');
                first = false;
                quote(out, String.valueOf(e.getKey()));
                out.append(':');
                append(out, e.getValue());
            }
            out.append('}');
            return;
        }
        if (value instanceof Iterable<?> items) {
            out.append('[');
            boolean first = true;
            for (Object item : items) {
                if (!first) out.append(',');
                first = false;
                append(out, item);
            }
            out.append(']');
            return;
        }
        quote(out, value.toString());
    }

    private static void quote(StringBuilder out, String s) {
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
                }
            }
        }
        out.append('"');
    }

    static Object parse(String text) {
        return new Parser(text).parse();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    static List<Object> array(Object value) {
        return (List<Object>) value;
    }

    private static final class Parser {
        final String s;
        int p;
        Parser(String s) { this.s = s; }

        Object parse() {
            Object v = value();
            ws();
            if (p != s.length()) throw error("Trailing data");
            return v;
        }

        Object value() {
            ws();
            if (p >= s.length()) throw error("Unexpected end");
            char c = s.charAt(p);
            if (c == '"') return string();
            if (c == '{') return object();
            if (c == '[') return array();
            if (s.startsWith("true", p)) { p += 4; return true; }
            if (s.startsWith("false", p)) { p += 5; return false; }
            if (s.startsWith("null", p)) { p += 4; return null; }
            return number();
        }

        Map<String, Object> object() {
            p++;
            Map<String, Object> m = new LinkedHashMap<>();
            ws();
            if (take('}')) return m;
            while (true) {
                ws();
                String k = string();
                ws();
                expect(':');
                m.put(k, value());
                ws();
                if (take('}')) return m;
                expect(',');
            }
        }

        List<Object> array() {
            p++;
            List<Object> a = new ArrayList<>();
            ws();
            if (take(']')) return a;
            while (true) {
                a.add(value());
                ws();
                if (take(']')) return a;
                expect(',');
            }
        }

        String string() {
            expect('"');
            StringBuilder b = new StringBuilder();
            while (p < s.length()) {
                char c = s.charAt(p++);
                if (c == '"') return b.toString();
                if (c != '\\') { b.append(c); continue; }
                if (p >= s.length()) throw error("Bad escape");
                char e = s.charAt(p++);
                switch (e) {
                    case '"', '\\', '/' -> b.append(e);
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'n' -> b.append('\n');
                    case 'r' -> b.append('\r');
                    case 't' -> b.append('\t');
                    case 'u' -> {
                        if (p + 4 > s.length()) throw error("Bad unicode escape");
                        b.append((char) Integer.parseInt(s.substring(p, p + 4), 16));
                        p += 4;
                    }
                    default -> throw error("Bad escape");
                }
            }
            throw error("Unclosed string");
        }

        Number number() {
            int start = p;
            if (take('-')) {}
            while (p < s.length() && Character.isDigit(s.charAt(p))) p++;
            if (take('.')) while (p < s.length() && Character.isDigit(s.charAt(p))) p++;
            if (p < s.length() && (s.charAt(p) == 'e' || s.charAt(p) == 'E')) {
                p++;
                if (p < s.length() && (s.charAt(p) == '+' || s.charAt(p) == '-')) p++;
                while (p < s.length() && Character.isDigit(s.charAt(p))) p++;
            }
            if (start == p) throw error("Expected value");
            return Double.parseDouble(s.substring(start, p));
        }

        void ws() { while (p < s.length() && Character.isWhitespace(s.charAt(p))) p++; }
        boolean take(char c) { if (p < s.length() && s.charAt(p) == c) { p++; return true; } return false; }
        void expect(char c) { if (!take(c)) throw error("Expected " + c); }
        IllegalArgumentException error(String message) { return new IllegalArgumentException(message + " at " + p); }
    }
}
