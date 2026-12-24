package dev.lyn.studio;

import java.util.*;

/**
 * Tells which columns the placeholders of a statement belong to: those a value is stored in or compared with. The
 * profiler hides the values of sensitive ones. It reads the statement's words, not its grammar: a value belongs to every
 * column of its expression, on both sides of the {@code =} ({@code COALESCE(token, '') = ?}), and to all those of a
 * comparison of several ({@code (token, id) = (?, ?)}). Where it can't tell, it says so (UNKNOWN), and the value is
 * treated as one that could be a secret. The same reader as in lyn-php, in one pass over the statement.
 */
final class SqlPlaceholders {
    /** Stands for a column whose name the statement doesn't tell, as in {@code INSERT INTO users VALUES (?, ?)}. */
    static final String UNKNOWN = "?";

    /** Longer statements aren't read: a request must not wait for its profile. */
    private static final int LONGEST = 200_000;
    /** Nor are those with more brackets in one another. */
    private static final int DEEPEST = 500;
    /** A longer text isn't looked at for the name of a secret. */
    private static final int LONGEST_NAME = 200;
    /** An expression with more columns than this has UNKNOWN for the rest. */
    private static final int MOST = 50;
    private static final int LONGEST_BRACKET = 512;

    private static final byte TEXT = 0, QUOTED = 1, WORD = 2, NAMED = 3, MARK = 4, REST = 5;

    /** What a word does that isn't a column. Null for the others. */
    private static final Map<String, String> WORDS = new HashMap<>();
    /** ANY begins another expression anywhere; QUERY only as a part of a query, not in {@code EXTRACT(YEAR FROM token)}; TABLES as that, and what follows is where the rows come from. */
    private static final String ANY = "any", QUERY = "query", TABLES = "tables", NOTHING = "";
    static {
        String[][] words = {
            { ANY, "AND OR WHERE ON HAVING SELECT LIMIT OFFSET FETCH ORDER GROUP PARTITION RETURNING UNION INTERSECT EXCEPT MINUS UPDATE DELETE VALUES WHEN THEN ELSE" },
            { QUERY, "SET WINDOW" }, { TABLES, "FROM JOIN USING WITH" },
            { NOTHING, "LIKE ILIKE IN BETWEEN IS REGEXP RLIKE GLOB MATCH SIMILAR NOT NULL ALL ANY SOME DISTINCT AS TO BINARY TRUE FALSE DEFAULT ESCAPE COLLATE BY FOR ASC DESC ARRAY ROW RECURSIVE END" },
        };
        for (String[] w : words) for (String word : w[1].split(" ")) WORDS.put(word, w[0]);
    }
    /** The words between INSERT and the table. */
    private static final Set<String> BEFORE_TABLE = new HashSet<>(Arrays.asList("OR", "REPLACE", "IGNORE", "ROLLBACK", "ABORT", "FAIL", "LOW_PRIORITY", "HIGH_PRIORITY", "DELAYED", "INTO"));
    private static final Set<String> SET_OPERATIONS = new HashSet<>(Arrays.asList("UNION", "INTERSECT", "EXCEPT", "MINUS"));
    private static final Set<String> BEGIN_QUERY = new HashSet<>(Arrays.asList("SELECT", "WITH", "UPDATE", "DELETE", "VALUES"));

    /** More than this reads: nothing is known then. */
    private static final class TooMuch extends RuntimeException {
        TooMuch() { super("the statement is too large to read", null, false, false); }
    }

    /** A placeholder: the name of {@code :token}, null for a {@code ?}, and its columns. */
    static final class Found {
        final String name;
        final List<String> columns;
        Found(String name, List<String> columns) { this.name = name; this.columns = columns; }
        @Override public boolean equals(Object o) { return o instanceof Found && Objects.equals(name, ((Found) o).name) && columns.equals(((Found) o).columns); }
        @Override public int hashCode() { return columns.hashCode(); }
        @Override public String toString() { return (name == null ? "" : ":" + name + "=") + String.join("+", columns); }
    }

    /** What each token is, and in {@link #texts} what it says. */
    private byte[] types = new byte[256];
    private final List<String> texts = new ArrayList<>();

    /** The name of each placeholder. */
    private final List<String> names = new ArrayList<>();
    /** Which value each {@code ?} stands for, from 1: SQLite's {@code ?2} is the second, a {@code ?} the one after the highest. */
    private final List<Long> numbers = new ArrayList<>();
    private long highest = 0;
    private boolean numbered = false;
    /** The expression each placeholder is in. */
    private final List<Integer> places = new ArrayList<>();

    /** An expression that holds a placeholder or a bracket. */
    private static final class Expression {
        /** Its columns, and which bracket in it they are from (0: none, they are its own; -1: several). */
        Map<String, Integer> names;
        /** The expression its bracket is a part of; -1: none. */
        int in;
        /** That bracket's number. */
        int bracket;
        /** What it takes over from there: all, or the columns from other brackets only. */
        boolean seesAll;
    }

    private final List<Expression> expressions = new ArrayList<>();
    /** The expressions that are alike: a statement may have 65,535 placeholders. */
    private final Map<String, Integer> alike = new HashMap<>();

    /** An open bracket, and the expression in it that is read now. */
    private static final class Open {
        /** What opened it: {@code (}, {@code [}, CASE, VALUES; empty for the statement itself. */
        String is;
        int number;
        /** The expression it is a part of; -1: none. */
        int in = -1;
        /** When it is one of a query's tables, the word before them. */
        String source;
        /** Whether it is a query, whose commas end an expression. */
        boolean query;
        /** The columns whose values it stands for. */
        final Map<String, Integer> given = new LinkedHashMap<>();
        /** The columns that the SELECT in it is stored in. */
        Map<Integer, String> into;
        /** The columns of a row's values, or (an Integer) their place in {@link #later}; null: none. */
        Object list;
        int item;
        /** Whether the WHENs of {@code CASE a WHEN} are compared with an expression, and which, when it isn't the one that is read. */
        boolean keeps;
        Kept kept;

        Map<String, Integer> names = new LinkedHashMap<>();
        List<Integer> places = new ArrayList<>();
        /** The number of the expression that is read, if it has one. */
        int at = -1;
        /** Whether the next AND is BETWEEN's. */
        boolean between;
        /** Whether the expression's columns are among {@link #given}. */
        boolean gives;
        /** As {@link #source}, of what is read. */
        String tables;
        /** Whether a SELECT can follow. */
        boolean fresh;
    }

    private static final class Kept {
        final Map<String, Integer> names;
        final List<Integer> places;
        final int at;
        Kept(Open o) { names = o.names; places = o.places; at = o.at; }
        void back(Open o) { o.names = names; o.places = places; o.at = at; }
    }

    /** The statement itself first. */
    private final List<Open> open = new ArrayList<>();
    private int brackets = 0;

    /** Whether something is where it can't be: a bracket or CASE that ends without a beginning or the other way round, or a query's word in a CASE. */
    private boolean broken = false;
    /** The columns that are told after the rows: {@code (VALUES (?, ?)) AS source (id, token)}. */
    private final List<Map<Integer, String>> later = new ArrayList<>();
    /** The columns that another name stands for: {@code SELECT token AS t}. */
    private final Map<String, Map<String, Integer>> aliases = new HashMap<>();

    private SqlPlaceholders() {}

    /**
     * The columns of each {@code ?}, in order. A statement that has another number of them than {@code count} was misread,
     * or is wrong, and then nothing is said about any of them.
     */
    static List<List<String>> columns(String sql, int count) {
        List<List<String>> out = new ArrayList<>();
        List<Found> found = sql == null ? null : read(sql, count);
        if (found != null) {
            for (Found f : found) if (f.name == null) out.add(f.columns);
            return out;
        }
        for (int i = 0; i < count; i++) out.add(Collections.singletonList(UNKNOWN));
        return out;
    }

    /** All placeholders, or null when the statement can't be read; {@code count} negative: how many values there are isn't known. */
    static List<Found> read(String sql, int count) {
        // Whether \' ends a text depends on the server (it doesn't in MySQL): where both can be, each says something
        List<List<Found>> readings = new ArrayList<>();
        for (boolean backslash : new boolean[] { false, true }) {
            List<Found> found;
            try {
                found = new SqlPlaceholders().read(sql, backslash);
            } catch (TooMuch e) {
                break;
            }
            if (found != null && (count < 0 || count == marks(found).size())) readings.add(found);
            if (!sql.contains("\\'")) break;
        }
        if (readings.isEmpty()) return null;
        return readings.size() == 2 && !readings.get(0).equals(readings.get(1)) ? either(readings.get(0), readings.get(1)) : readings.get(0);
    }

    private static List<Found> marks(List<Found> found) {
        List<Found> out = new ArrayList<>();
        for (Found f : found) if (f.name == null) out.add(f);
        return out;
    }

    /** Two readings in one: the columns that a value has in either. */
    private static List<Found> either(List<Found> one, List<Found> other) {
        List<Found> both = new ArrayList<>(), first = marks(one), second = marks(other);
        for (Found f : one) if (f.name != null) both.add(f);
        for (Found f : other) if (f.name != null) both.add(f);
        for (int i = 0; i < first.size(); i++) {
            Set<String> all = new LinkedHashSet<>(first.get(i).columns);
            all.addAll(i < second.size() ? second.get(i).columns : Collections.singletonList(UNKNOWN));
            both.add(new Found(null, new ArrayList<>(all)));
        }
        return both;
    }

    private List<Found> read(String sql, boolean backslash) {
        if (sql.length() > LONGEST || !tokens(sql, backslash)) return null;
        push("", null);
        for (int i = 0; i < texts.size(); i++) i = token(i);
        if (broken || open.size() > 1) return null;
        endOfExpression();
        return result();
    }

    // -------------------------------------------------------------------------------------------------------- tokens

    private static boolean letter(char c) { return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c == '_' || c >= 0x80; }

    private static boolean digit(char c) { return c >= '0' && c <= '9'; }

    /** The end of the name that begins at {@code i}: letters, digits and _ (in a tag or a named placeholder). */
    private static int plainName(String s, int i) {
        while (i < s.length() && s.charAt(i) < 0x80 && (letter(s.charAt(i)) || digit(s.charAt(i)))) i++;
        return i;
    }

    private void token(byte type, String text) {
        if (texts.size() == types.length) types = Arrays.copyOf(types, types.length * 2);
        types[texts.size()] = type;
        texts.add(text);
    }

    /** False when a text has no end: it began somewhere else than it looks. */
    private boolean tokens(String s, boolean backslash) {
        int n = s.length();
        for (int i = 0; i < n; ) {
            char c = s.charAt(i), next = i + 1 < n ? s.charAt(i + 1) : '\0';
            if (c == ' ' || c >= '\t' && c <= '\r') {
                i++;
            } else if (c == '-' && next == '-') {
                int end = s.indexOf('\n', i);
                i = end < 0 ? n : end;
            } else if (c == '/' && next == '*') {
                int end = s.indexOf("*/", i + 2);
                i = end < 0 ? n : end + 2;
            } else if (c == '\'' || c == '"' || c == '`') {
                int end = i + 1;
                boolean twice = false;
                for (; end < n; end++) {
                    if (s.charAt(end) == '\\' && c == '\'' && backslash) end++;
                    else if (s.charAt(end) == c) {
                        if (end + 1 >= n || s.charAt(end + 1) != c) break;
                        end++;
                        twice = true;
                    }
                }
                if (end >= n) return false;
                String name = s.substring(i + 1, end);
                token(c == '\'' ? TEXT : QUOTED, c == '\'' ? s.substring(i, end + 1) : twice ? name.replace("" + c + c, "" + c) : name);
                i = end + 1;
            } else if (c == '$') {
                int tag = next == '$' || letter(next) && next < 0x80 ? plainName(s, i + 1) : n;
                if (tag >= n || s.charAt(tag) != '$') {
                    token(REST, "$");
                    i++;
                    continue;
                }
                String mark = s.substring(i, tag + 1);
                int end = s.indexOf(mark, tag + 1);
                if (end < 0) return false;
                end += mark.length();
                token(TEXT, end - i > LONGEST_NAME ? "'…'" : s.substring(i, end));
                i = end;
            } else if (c == '[' && bracketName(s, i) > 0) {
                int end = bracketName(s, i);
                token(QUOTED, s.substring(i + 1, end));
                i = end + 1;
            } else if (letter(c)) {
                int end = i + 1;
                while (end < n && (letter(s.charAt(end)) || digit(s.charAt(end)) || s.charAt(end) == '$' || s.charAt(end) == '#')) end++;
                token(WORD, s.substring(i, end));
                i = end;
            } else if (c == ':' && next < 0x80 && letter(next) && (i == 0 || s.charAt(i - 1) != ':')) {
                int end = plainName(s, i + 1);
                token(NAMED, s.substring(i, end));
                i = end;
            } else if (c == '?' && next == '?') {
                token(REST, "??");
                i += 2;
            } else if (c == '?' || digit(c)) {
                int end = i + 1;
                while (end < n && (digit(s.charAt(end)) || c != '?' && (s.charAt(end) == '.' || s.charAt(end) < 0x80 && letter(s.charAt(end))))) end++;
                token(c == '?' ? MARK : REST, s.substring(i, end));
                i = end;
            } else {
                int end = c == ':' && next == ':' ? i + 2 : i + 1;
                token(REST, s.substring(i, end));
                i = end;
            }
        }
        return true;
    }

    /** Where the name in brackets that begins at {@code i} ends, or -1: ARRAY[?, 1] is none. */
    private static int bracketName(String s, int i) {
        for (int end = i + 1; end < s.length() && end - i - 1 <= LONGEST_BRACKET; end++) {
            char c = s.charAt(end);
            if (c == ']') return end > i + 1 ? end : -1;
            if (c == '?' || c == ':' || c == '\'' || c == ',') return -1;
        }
        return -1;
    }

    /** Whether token i is this word or sign (not in quotes). */
    private boolean is(int i, String text) {
        return i >= 0 && i < texts.size() && types[i] != QUOTED && types[i] != TEXT && texts.get(i).equalsIgnoreCase(text);
    }

    // --------------------------------------------------------------------------------------------------- expressions

    private Open top() { return open.get(open.size() - 1); }

    /** Reads token i and returns the last one that was read with it. */
    private int token(int i) {
        byte type = types[i];
        String text = texts.get(i);
        Open top = top();
        if (type == NAMED || type == MARK) {
            top.places.add(names.size());
            if (type == MARK) {
                long number = text.length() == 1 ? highest + 1 : text.length() > 10 ? Long.MAX_VALUE / 2 : Long.parseLong(text.substring(1));
                numbered |= text.length() > 1;
                highest = Math.max(highest, number);
                numbers.add(number);
            } else {
                numbers.add(0L);
            }
            names.add(type == NAMED ? text.substring(1) : null);
        } else if (type == QUOTED || type == WORD) {
            return word(i, text.toUpperCase(Locale.ROOT), type == QUOTED);
        } else if (type == TEXT) {
            // The key of a secret in JSON: data->>'token' = ?, json_set(data, '$.token', ?)
            if (text.length() <= LONGEST_NAME && Profiler.isSensitiveKey(text)) add(top.names, text, 0);
        } else if (text.equals("(") || text.equals("[")) {
            push(text, null);
        } else if (text.equals(")") || text.equals("]") && top.is.equals("[")) {
            broken |= open.size() == 1;
            pop();
        } else if (text.equals(",") && top.query) {
            endOfExpression();
            top.item++;
        } else if (text.equals(";")) {
            broken |= open.size() > 1;
            clause("");
            top.into = null;
        } else if (text.equals("*") && (is(i - 1, ".") || is(i - 1, ",") || is(i - 1, "SELECT") || is(i - 1, "DISTINCT") || is(i - 1, "ALL"))) {
            add(top.names, UNKNOWN, 0); // (SELECT * FROM t) = ?
            if (top.list != null) top.list = new HashMap<Integer, String>(); // SELECT u.*, ?: how many columns come before it isn't known
        }
        return i;
    }

    private int word(int i, String word, boolean quoted) {
        Open top = top();
        String does = quoted ? null : WORDS.get(word);
        if (!quoted && (word.equals("INSERT") || word.equals("REPLACE"))) return insert(i);
        if (does != null && word.equals("VALUES") && (is(i + 1, "(") || is(i + 1, "ROW"))) return values(i);
        if (!quoted && word.equals("CASE")) {
            push("CASE", null);
            // CASE a WHEN …: what a is compared with is one expression with it
            top().keeps = !is(i + 1, "WHEN");
        } else if (!quoted && word.equals("END") && top.is.equals("CASE")) {
            pop();
        } else if (does == null || does.isEmpty()) {
            top.between |= does != null && word.equals("BETWEEN");
            if (word.equals("TABLE") && !quoted && is(i - 1, "(")) add(top.names, UNKNOWN, 0); // (TABLE t) = ?
            // (a name before a bracket is a function's, one before a dot a table's, one after :: a type's)
            if (does == null && !is(i + 1, "(") && !is(i + 1, ".") && !is(i - 1, "::")) {
                if (top.query && top.tables == null && !top.names.isEmpty() && is(i - 1, "AS")) {
                    Map<String, Integer> of = aliases.computeIfAbsent(word, w -> new LinkedHashMap<>());
                    for (String name : top.names.keySet()) add(of, name, 0);
                }
                add(top.names, texts.get(i), 0);
                top.fresh = false;
            } else if (does == null && is(i + 1, "(") && Profiler.isSensitiveKey(texts.get(i))) {
                add(top.names, texts.get(i), 0); // set_password(?, ?)
            }
        } else if (word.equals("AND") && top.between) {
            top.between = false; // BETWEEN ? AND ?
        } else if (top.is.equals("CASE") && (word.equals("WHEN") || word.equals("THEN") || word.equals("ELSE"))) {
            when(word);
        } else if (word.equals("AND") || word.equals("OR")) {
            endOfExpression();
        } else if ((does.equals(ANY) || top.query) && !((word.equals("FROM") || word.equals("ON")) && is(i - 1, "DISTINCT"))
            && (!word.equals("WITH") || top.names.isEmpty() && top.places.isEmpty()) || word.equals("WITH") && top.fresh) {
            clause(word);
        }
        return i;
    }

    /** What begins with one of a query's words. */
    private void clause(String word) {
        endOfExpression();
        Open top = top();
        broken |= top.is.equals("CASE");
        top.query |= BEGIN_QUERY.contains(word);
        top.gives = word.equals("SELECT") || word.equals("VALUES") || !top.query;
        top.list = word.equals("SELECT") ? top.into : null;
        top.item = 0;
        top.tables = TABLES.equals(WORDS.get(word)) ? word : null;
        top.fresh = SET_OPERATIONS.contains(word);
    }

    /** CASE [a] WHEN … THEN … ELSE …: its value is one after THEN or ELSE, the others are only looked at. */
    private void when(String word) {
        Open top = top();
        boolean when = word.equals("WHEN");
        if (!top.keeps) {
            endOfExpression();
        } else if (when && top.kept != null) {
            endOfExpression();
            top.kept.back(top);
            top.kept = null;
        } else if (!when && !top.gives) {
            top.kept = new Kept(top);
            top.names = new LinkedHashMap<>();
            top.places = new ArrayList<>();
            top.at = -1;
        } else if (!when) {
            endOfExpression();
        }
        top.gives = !when;
    }

    private static void add(Map<String, Integer> names, String name, int bracket) {
        if (!names.containsKey(name) && names.size() >= MOST) name = UNKNOWN;
        Integer had = names.get(name);
        names.put(name, had == null || had == bracket ? bracket : -1);
    }

    private int reserve() {
        expressions.add(null);
        return expressions.size() - 1;
    }

    /** @param list the columns of a row's values, as {@link #rows} has them */
    private void push(String is, Object list) {
        if (open.size() > DEEPEST) throw new TooMuch();
        Open o = new Open();
        if (!open.isEmpty()) {
            Open top = top();
            if (top.at < 0) top.at = reserve();
            o.in = top.at;
            o.source = top.tables != null ? top.tables : top.query && list == null ? null : top.source;
            o.into = is.equals("(") && top.fresh ? top.into : null;
        }
        o.is = is;
        o.number = ++brackets;
        o.query = is.isEmpty() || list != null;
        o.list = list;
        o.gives = is.equals("(") || is.equals("[");
        o.fresh = is.equals("(");
        open.add(o);
    }

    private void pop() {
        if (open.size() < 2) return;
        endOfExpression();
        Open closed = top();
        if (closed.kept != null) {
            closed.kept.back(closed);
            closed.gives = false;
            endOfExpression();
        }
        open.remove(open.size() - 1);
        for (String name : closed.given.keySet()) add(top().names, name, closed.number); // LOWER(token) = ?
        top().fresh = false;
    }

    private void endOfExpression() {
        Open top = top();
        if (top.gives) for (String name : top.names.keySet()) add(top.given, name, 0);
        if (!top.places.isEmpty() || top.at >= 0) {
            Map<String, Integer> names = new LinkedHashMap<>();
            // A value of a query that is one of the tables of another: where that puts it isn't followed. MERGE's USING calls
            // its values what the table does
            boolean value = top.source != null && top.query && (top.list != null || top.gives);
            if (top.list != null) {
                names.put(top.list instanceof Integer ? "\0" + top.list + " " + top.item : String.valueOf(((Map<?, ?>) top.list).containsKey(top.item) ? ((Map<?, ?>) top.list).get(top.item) : UNKNOWN), 0);
            }
            boolean fromTables = top.tables != null && top.at >= 0;
            if (value && (!top.source.equals("USING") || top.names.isEmpty() && !fromTables && top.list == null)) names.putIfAbsent(UNKNOWN, 0);
            for (Map.Entry<String, Integer> e : top.names.entrySet()) names.putIfAbsent(e.getKey(), e.getValue());
            if (fromTables) names.put(UNKNOWN, 0); // FROM unnest(?, ?) AS new (id, t)
            Expression e = new Expression();
            e.names = names;
            e.in = top.source != null && top.query && !value ? -1 : top.in;
            e.bracket = top.given.isEmpty() && !top.is.equals("CASE") ? 0 : top.number;
            e.seesAll = !value;
            if (top.at >= 0) {
                expressions.set(top.at, e);
            } else {
                String key = e.in + " " + e.bracket + " " + e.seesAll + "\0" + String.join("\0", names.keySet());
                Integer same = alike.get(key);
                if (same == null) {
                    alike.put(key, same = reserve());
                    expressions.set(same, e);
                }
                top.at = same;
            }
            for (int place : top.places) {
                while (places.size() <= place) places.add(-1);
                places.set(place, top.at);
            }
        }
        top.names = new LinkedHashMap<>();
        top.places = new ArrayList<>();
        top.at = -1;
        top.between = top.fresh = false;
    }

    // -------------------------------------------------------------------------------------------------------- result

    private List<Found> result() {
        List<Map<String, Integer>> around = new ArrayList<>();
        List<List<String>> columns = new ArrayList<>();
        Map<String, Map<String, Integer>> shared = new HashMap<>();
        for (Expression e : expressions) {
            Map<String, Integer> of = new LinkedHashMap<>();
            if (e.in >= 0) { // (what a bracket is in has a lower number, so it is known by now)
                Map<String, Integer> outer = expressions.get(e.in).names;
                int bracket = outer.containsValue(e.bracket) ? e.bracket : 0;
                of = shared.computeIfAbsent(e.in + " " + bracket + " " + e.seesAll, k -> around(around.get(e.in), outer, bracket, e.seesAll));
            }
            around.add(of);
            Set<String> all = new LinkedHashSet<>(of.keySet());
            all.addAll(e.names.keySet());
            columns.add(told(all));
        }
        if (numbered) return byNumber(columns);
        List<Found> out = new ArrayList<>();
        for (int i = 0; i < names.size(); i++) out.add(new Found(names.get(i), columns.get(places.get(i))));
        return out;
    }

    /** The same with SQLite's numbers: the named ones first, then one for each number, which can stand in several places. */
    private List<Found> byNumber(List<List<String>> columns) {
        if (highest > LONGEST) throw new TooMuch();
        List<Found> out = new ArrayList<>();
        List<Set<String>> all = new ArrayList<>();
        for (int i = 0; i <= highest; i++) all.add(null);
        for (int i = 0; i < names.size(); i++) {
            List<String> of = columns.get(places.get(i));
            if (names.get(i) != null) {
                out.add(new Found(names.get(i), of));
                continue;
            }
            int number = (int) (long) numbers.get(i);
            if (all.get(number) == null) all.set(number, new LinkedHashSet<String>());
            all.get(number).addAll(of);
        }
        for (int number = 1; number <= highest; number++) {
            out.add(new Found(null, all.get(number) == null ? Collections.singletonList(UNKNOWN) : new ArrayList<>(all.get(number))));
        }
        return out;
    }

    /**
     * The columns that an expression has from those around it: without what they have from its own bracket. In
     * {@code (a = ? OR token = ?)} the first value isn't the token.
     */
    private static Map<String, Integer> around(Map<String, Integer> around, Map<String, Integer> names, int bracket, boolean seesAll) {
        Map<String, Integer> out = new LinkedHashMap<>(around);
        for (Map.Entry<String, Integer> e : names.entrySet()) {
            int from = e.getValue();
            if ((bracket == 0 || from != bracket) && (seesAll || from != 0)) add(out, e.getKey(), 0);
        }
        return out;
    }

    /** The names as texts, and those that came after the rows in their place. */
    private List<String> told(Set<String> names) {
        Map<String, Integer> told = new LinkedHashMap<>();
        for (String name : names) {
            if (name.startsWith("\0")) {
                int space = name.indexOf(' ');
                name = later.get(Integer.parseInt(name.substring(1, space))).getOrDefault(Integer.parseInt(name.substring(space + 1)), UNKNOWN);
            }
            told.put(name, 0);
        }
        List<String> all = new ArrayList<>(told.keySet());
        for (int i = 0; i < all.size() && !aliases.isEmpty(); i++) {
            Map<String, Integer> of = aliases.get(all.get(i).toUpperCase(Locale.ROOT));
            if (of == null) continue;
            for (String name : of.keySet()) {
                if (told.containsKey(name)) continue;
                int had = told.size();
                add(told, name, 0);
                if (told.size() > had) all.add(told.containsKey(name) ? name : UNKNOWN);
            }
        }
        return all;
    }

    // --------------------------------------------------------------------------------------------------------- rows

    /** INSERT [OR …|IGNORE] INTO table [AS alias] [(columns)], then VALUES (…), (…), or SELECT …, or SET column = … */
    private int insert(int at) {
        int i = at + 1;
        if (is(i, "(")) {
            // Either MERGE's INSERT (columns) VALUES (…), or the function INSERT(…) or REPLACE(…)
            NameList columns = names(i);
            return columns != null && is(columns.after, "VALUES") ? rows(columns.after + 1, columns.names) : at;
        }
        while (i < texts.size() && types[i] == WORD && BEFORE_TABLE.contains(texts.get(i).toUpperCase(Locale.ROOT))) i++;
        for (i++; is(i, "."); i += 2) { /* schema.table */ }
        i += is(i, "AS") ? 2 : 0;
        NameList columns = names(i);
        if (columns == null) columns = new NameList(new HashMap<>(), i);
        i = columns.after;
        Open top = top();
        top.query = true;
        top.source = null; // (WITH x AS (INSERT …): the values are stored, whatever x is used for)
        top.in = -1;
        // What may come first: OUTPUT (SQL Server), OVERRIDING … VALUE (PostgreSQL)
        while (i < texts.size() && !is(i, "VALUES") && !is(i + 1, "(") && !is(i, "SELECT") && !is(i, "SET") && !is(i, "WITH") && !is(i, "(")) i++;
        if (is(i, "VALUES") || is(i, "VALUE")) return rows(i + 1, columns.names); // (MySQL has both)
        clause("");
        top.fresh = true;
        top.into = columns.names;
        return i - 1;
    }

    /**
     * Rows of values from token i on.
     *
     * @param columns their columns, or the place in {@link #later} where these will be
     * @return the last token
     */
    private int rows(int i, Object columns) {
        clause("VALUES");
        int depth = open.size();
        while (true) {
            i += is(i, "ROW") ? 1 : 0;
            if (!is(i, "(")) return i - 1;
            push("VALUES", columns);
            for (i++; i < texts.size() && !(is(i, ")") && open.size() == depth + 1); i++) i = token(i);
            broken |= i >= texts.size();
            pop();
            if (!is(i + 1, ",")) return i;
            i += 2;
        }
    }

    /** VALUES that aren't an INSERT's: {@code (VALUES (?, ?)) AS source (id, token)}, and MySQL's VALUES(column). */
    private int values(int i) {
        if (is(i + 3, ")") && types[i + 2] != MARK && types[i + 2] != NAMED) return i;
        Open top = top();
        if (top.into != null) return rows(i + 1, top.into);
        int number = later.size();
        later.add(new HashMap<Integer, String>());
        int end = rows(i + 1, number), at = end + 1;
        if (is(at, ")")) {
            at += is(at + 1, "AS") ? 3 : 2;
            NameList names = names(at);
            if (names != null) {
                later.set(number, names.names);
                pop();
                return names.after - 1;
            }
        }
        return end;
    }

    private static final class NameList {
        final Map<Integer, String> names;
        /** The token after the bracket. */
        final int after;
        NameList(Map<Integer, String> names, int after) { this.names = names; this.after = after; }
    }

    /** The names in the bracket at token i; null when it isn't a list of names. */
    private NameList names(int i) {
        if (!is(i, "(")) return null;
        Map<Integer, String> names = new HashMap<>();
        int item = 0;
        for (i++; i < texts.size() && !is(i, ")"); i++) {
            if ((types[i] == WORD || types[i] == QUOTED) && !names.containsKey(item)) names.put(item, texts.get(i));
            else if (is(i, ",")) item++;
            else return null;
        }
        return new NameList(names, i + 1);
    }
}
