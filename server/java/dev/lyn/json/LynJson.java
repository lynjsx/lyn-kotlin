package dev.lyn.json;

import dev.lyn.util.Java8;

import java.util.*;

/** Zero-dependency RFC 8259 JSON parser and serializer (Java 8+). */
public final class LynJson {
    public interface ToJson {
        Object toJsonValue();
    }

    private LynJson() {}

    public static String quote(String s) {
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        sb.append('"');
        return sb.toString();
    }

    public static String stringify(Object val) {
        StringBuilder sb = new StringBuilder();
        writeValue(val, sb);
        return sb.toString();
    }

    private static final java.math.BigDecimal MAX_SAFE = new java.math.BigDecimal(9007199254740991L);

    /**
     * A row with the numbers that JavaScript would round (whole ones past 9007199254740991, either way, and decimals with
     * more digits than a double keeps) as texts: large ids, for example. A {@code long} parameter of a server function
     * takes such a text.
     */
    public static Map<String, Object> exact(Map<String, Object> row) {
        if (row == null) return null;
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : row.entrySet()) out.put(e.getKey(), isRounded(e.getValue()) ? exactText(e.getValue()) : e.getValue());
        return out;
    }

    /** The rows as {@link #exact(Map)} gives each. */
    public static List<Map<String, Object>> exact(List<Map<String, Object>> rows) {
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) out.add(exact(row));
        return out;
    }

    private static boolean isRounded(Object v) {
        if (v instanceof Long) return (Long) v > 9007199254740991L || (Long) v < -9007199254740991L; // (Math.abs(Long.MIN_VALUE) is negative)
        if (v instanceof java.math.BigInteger) return new java.math.BigDecimal((java.math.BigInteger) v).abs().compareTo(MAX_SAFE) > 0;
        if (!(v instanceof java.math.BigDecimal)) return false;
        java.math.BigDecimal n = (java.math.BigDecimal) v;
        double d = n.doubleValue();
        return n.abs().compareTo(MAX_SAFE) > 0 || Double.isInfinite(d) || java.math.BigDecimal.valueOf(d).compareTo(n) != 0;
    }

    private static String exactText(Object v) { return v instanceof java.math.BigDecimal ? ((java.math.BigDecimal) v).toPlainString() : String.valueOf(v); }

    private static void writeValue(Object val, StringBuilder sb) {
        if (val == null) {
            sb.append("null");
        } else if (val instanceof ToJson) {
            writeValue(((ToJson) val).toJsonValue(), sb);
        } else if (val instanceof String) {
            sb.append(quote((String) val));
        } else if (val instanceof Boolean) {
            sb.append(((Boolean) val).booleanValue() ? "true" : "false");
        } else if (val instanceof Number) {
            Number n = (Number) val;
            double d = n.doubleValue();
            if (n instanceof java.math.BigInteger || n instanceof java.math.BigDecimal) {
                sb.append(n); // exact, however large (JSON numbers have no limit; the browser reads a double)
            } else if (Double.isNaN(d) || Double.isInfinite(d)) {
                sb.append("null");
            } else {
                sb.append(n);
            }
        } else if (val instanceof Map<?, ?>) {
            Map<?, ?> map = (Map<?, ?>) val;
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append(quote(String.valueOf(e.getKey()))).append(':');
                writeValue(e.getValue(), sb);
            }
            sb.append('}');
        } else if (val instanceof Collection<?>) {
            Collection<?> col = (Collection<?>) val;
            sb.append('[');
            boolean first = true;
            for (Object item : col) {
                if (!first) sb.append(',');
                first = false;
                writeValue(item, sb);
            }
            sb.append(']');
        } else if (val.getClass().isArray()) {
            sb.append('[');
            int len = java.lang.reflect.Array.getLength(val);
            for (int i = 0; i < len; i++) {
                if (i > 0) sb.append(',');
                writeValue(java.lang.reflect.Array.get(val, i), sb);
            }
            sb.append(']');
        } else {
            Object own = dev.lyn.runtime.HostValues.INSTANCE.toJson(val);
            if (own != dev.lyn.runtime.HostValues.NOT_MINE) writeValue(own, sb);
            else sb.append(quote(String.valueOf(val)));
        }
    }

    public static Object parse(String json) {
        if (json == null || Java8.isBlank(json)) return null;
        return new Parser(json).parseRoot();
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String json) {
        Object v = parse(json);
        return v instanceof Map<?, ?> ? (Map<String, Object>) v : new LinkedHashMap<String, Object>();
    }

    @SuppressWarnings("unchecked")
    public static List<Object> parseArray(String json) {
        Object v = parse(json);
        return v instanceof List<?> ? (List<Object>) v : new ArrayList<Object>();
    }

    /** Deepest nesting of objects/arrays accepted: deeper input is an error, never a StackOverflowError. */
    public static final int MAX_DEPTH = 256;

    private static final class Parser {
        private final String s;
        private final int len;
        private int pos = 0;
        private int depth = 0;

        Parser(String s) {
            this.s = s;
            this.len = s.length();
        }

        Object parseRoot() {
            skipWs();
            Object v = parseVal();
            skipWs();
            if (pos < len) throw new IllegalArgumentException("Unexpected data after JSON value at " + pos);
            return v;
        }

        private void enter() {
            if (++depth > MAX_DEPTH) throw new IllegalArgumentException("JSON nested deeper than " + MAX_DEPTH);
        }

        private void skipWs() {
            while (pos < len) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') pos++;
                else break;
            }
        }

        private Object parseVal() {
            skipWs();
            if (pos >= len) throw new IllegalArgumentException("Unexpected end of JSON");
            char c = s.charAt(pos);
            switch (c) {
                case '{': return parseObj();
                case '[': return parseArr();
                case '"': return parseStr();
                case 't': expect("true"); return Boolean.TRUE;
                case 'f': expect("false"); return Boolean.FALSE;
                case 'n': expect("null"); return null;
                default: return parseNum();
            }
        }

        private void expect(String lit) {
            if (!s.startsWith(lit, pos)) throw new IllegalArgumentException("Expected " + lit + " at " + pos);
            pos += lit.length();
        }

        private Map<String, Object> parseObj() {
            pos++;
            enter();
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (pos < len && s.charAt(pos) == '}') { pos++; depth--; return map; }
            while (pos < len) {
                skipWs();
                String k = parseStr();
                skipWs();
                if (pos >= len || s.charAt(pos) != ':') throw new IllegalArgumentException("Expected ':' at " + pos);
                pos++;
                Object v = parseVal();
                map.put(k, v);
                skipWs();
                if (pos < len && s.charAt(pos) == ',') { pos++; continue; }
                if (pos < len && s.charAt(pos) == '}') { pos++; depth--; return map; }
                throw new IllegalArgumentException("Expected ',' or '}' at " + pos);
            }
            throw new IllegalArgumentException("Unclosed JSON object");
        }

        private List<Object> parseArr() {
            pos++;
            enter();
            List<Object> list = new ArrayList<>();
            skipWs();
            if (pos < len && s.charAt(pos) == ']') { pos++; depth--; return list; }
            while (pos < len) {
                list.add(parseVal());
                skipWs();
                if (pos < len && s.charAt(pos) == ',') { pos++; continue; }
                if (pos < len && s.charAt(pos) == ']') { pos++; depth--; return list; }
                throw new IllegalArgumentException("Expected ',' or ']' at " + pos);
            }
            throw new IllegalArgumentException("Unclosed JSON array");
        }

        private String parseStr() {
            if (pos >= len || s.charAt(pos) != '"') throw new IllegalArgumentException("Expected '\"' at " + pos);
            pos++;
            StringBuilder sb = new StringBuilder();
            while (pos < len) {
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (pos >= len) throw new IllegalArgumentException("Unterminated escape");
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 > len) throw new IllegalArgumentException("Bad \\u escape at " + pos);
                            String hex = s.substring(pos, pos + 4);
                            for (int k = 0; k < 4; k++) {
                                if (Character.digit(hex.charAt(k), 16) < 0) throw new IllegalArgumentException("Bad \\u escape at " + pos);
                            }
                            sb.append((char) Integer.parseInt(hex, 16));
                            pos += 4;
                            break;
                        default:
                            sb.append(esc);
                            break;
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated JSON string");
        }

        private static boolean isAsciiDigit(char c) { return c >= '0' && c <= '9'; }

        private Number parseNum() {
            int start = pos;
            if (s.charAt(pos) == '-') pos++;
            while (pos < len && isAsciiDigit(s.charAt(pos))) pos++;
            boolean isFloat = false;
            if (pos < len && s.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                while (pos < len && isAsciiDigit(s.charAt(pos))) pos++;
            }
            if (pos < len && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < len && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
                while (pos < len && isAsciiDigit(s.charAt(pos))) pos++;
            }
            String num = s.substring(start, pos);
            if (num.isEmpty() || num.equals("-")) throw new IllegalArgumentException("Invalid number at " + start);
            if (isFloat) return Double.parseDouble(num);
            if (num.length() > 1000) throw new IllegalArgumentException("Number with more than 1000 digits at " + start);
            if (num.length() > 18) {
                // Past long's range: a BigInteger, so the value stays exact and a parameter it doesn't fit says so
                java.math.BigInteger big = new java.math.BigInteger(num);
                if (big.bitLength() > 63) return big;
                return big.longValue();
            }
            long lv = Long.parseLong(num);
            return (lv >= Integer.MIN_VALUE && lv <= Integer.MAX_VALUE) ? (int) lv : lv;
        }
    }
}
