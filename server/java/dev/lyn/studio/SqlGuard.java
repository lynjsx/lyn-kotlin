package dev.lyn.studio;

import dev.lyn.db.LynDb;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps Lyn Studio's SQL Runner read-only unless "Allow write queries" is on: one statement that starts as a read, with
 * no word or function that writes, locks or opens files. {@link LynDb.Conn#readOnlySelect} then runs it where a write
 * fails anyway.
 *
 * <p>Databases disagree about where comments and quotes end, and a write hides wherever this class and the server
 * disagree, so spellings that could be read two ways are refused instead of guessed.
 */
public final class SqlGuard {
    private static final Set<String> WORDS = words("INSERT UPDATE DELETE MERGE UPSERT CREATE DROP ALTER TRUNCATE RENAME ATTACH DETACH VACUUM REINDEX"
        + " ANALYZE ANALYSE GRANT REVOKE INTO COPY CALL EXEC EXECUTE DO LOCK UNLOCK SET RESET LOAD HANDLER PREPARE DEALLOCATE"
        + " LISTEN NOTIFY CHECKPOINT CLUSTER BEGIN COMMIT ROLLBACK SAVEPOINT RELEASE OUTFILE DUMPFILE UESCAPE SHUTDOWN KILL"
        + " DBCC BACKUP RESTORE DENY RECONFIGURE WAITFOR WRITETEXT UPDATETEXT BULK");

    private static final Set<String> READS = words("SELECT WITH VALUES EXPLAIN SHOW DESCRIBE DESC");

    /** Functions that read or write the server's files, change something, wait, or run SQL given as text. */
    private static final Pattern FUNCTIONS = Pattern.compile("(?:LOAD_EXTENSION|LOAD_FILE|READFILE|WRITEFILE|EDIT|FTS3_TOKENIZER|LO_.*|LOWRITE|LOREAD|NEXTVAL|SETVAL|LASTVAL"
        + "|SET_CONFIG|SLEEP|BENCHMARK|XP_.*|SP_.*|OPENROWSET|OPENQUERY|OPENDATASOURCE|DBLINK.*|QUERY_TO_XML.*|CURSOR_TO_XML.*|TABLE_TO_XML.*"
        + "|SCHEMA_TO_XML.*|DATABASE_TO_XML.*|GET_LOCK|RELEASE_LOCK|RELEASE_ALL_LOCKS|MASTER_.*_WAIT|SOURCE_POS_WAIT|SYS_EXEC|SYS_EVAL"
        + "|PG_(?:READ_|LS_|FILE_|SLEEP|ADVISORY_|TRY_ADVISORY_|LOGICAL_|REPLICATION_|CREATE_|DROP_|COPY_|BACKUP_|START_BACKUP|STOP_BACKUP"
        + "|STAT_RESET|STAT_FILE|WAL_REPLAY_|LOG_|TERMINATE_|CANCEL_|RELOAD_CONF|ROTATE_LOGFILE|SWITCH_WAL|PROMOTE|NOTIFY|EXPORT_SNAPSHOT).*)", Pattern.DOTALL);

    /** These take a table's or an index's name in parentheses; for the others, parentheses set the value. */
    private static final Set<String> PRAGMAS_OF_A_TABLE = words("table_info table_xinfo index_list index_info index_xinfo foreign_key_list"
        + " foreign_key_check integrity_check quick_check");

    private static final Set<String> PRAGMAS = words("database_list collation_list compile_options function_list module_list pragma_list"
        + " table_list user_version schema_version application_id page_count page_size freelist_count encoding"
        + " journal_mode foreign_keys data_version auto_vacuum cache_size synchronous busy_timeout query_only");

    private static final Pattern WORD = Pattern.compile("[A-Za-z0-9_\\x{80}-\\x{10ffff}][A-Za-z0-9_$\\x{80}-\\x{10ffff}]*");
    private static final Pattern DOLLAR_QUOTE = Pattern.compile("\\$(?:[A-Za-z_\\x{80}-\\x{10ffff}][A-Za-z0-9_\\x{80}-\\x{10ffff}]*)?\\$");
    private static final Pattern ODD_SPACE = Pattern.compile("[\\p{Z}\\x{85}]");

    private enum Kind { WORD, NAME, STRING, MARK }

    private static final class Token {
        final Kind kind;
        final String text;
        Token(Kind kind, String text) { this.kind = kind; this.text = text; }
        boolean is(String mark) { return kind == Kind.MARK && text.equals(mark); }
    }

    private static final class Refused extends RuntimeException {
        Refused(String why) { super(why, null, false, false); }
    }

    private SqlGuard() {}

    private static Set<String> words(String s) { return new HashSet<>(Arrays.asList(s.split(" "))); }

    /** Why {@code sql} can't run as a read on this database, or null when it can. */
    public static String problem(String sql, LynDb.Dialect dialect) {
        List<Token> tokens;
        try {
            tokens = tokens(sql, dialect);
        } catch (Refused r) {
            return r.getMessage();
        }
        while (!tokens.isEmpty() && tokens.get(tokens.size() - 1).is(";")) tokens.remove(tokens.size() - 1);
        for (Token t : tokens) if (t.is(";")) return "only one statement at a time";
        String first = !tokens.isEmpty() && tokens.get(0).kind == Kind.WORD ? tokens.get(0).text.toUpperCase(Locale.ROOT) : "";
        if (first.equals("PRAGMA")) return pragmaProblem(tokens.subList(1, tokens.size()));
        if (!READS.contains(first)) return "a read starts with SELECT, WITH, VALUES, EXPLAIN, SHOW, DESCRIBE or PRAGMA";
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            String upper = (t.kind == Kind.NAME ? t.text.substring(1, t.text.length() - 1).trim() : t.text).toUpperCase(Locale.ROOT);
            if (t.kind == Kind.WORD && i > 0 && (!first.equals("SHOW") || upper.equals("INTO"))) { // SHOW CREATE TABLE is a read
                // Servers read 1.0INTO as 1.0 INTO
                boolean digit = upper.charAt(0) >= '0' && upper.charAt(0) <= '9';
                for (int at = 0; at == 0 || (digit && at < upper.length()); at++) {
                    if (WORDS.contains(upper.substring(at))) return upper.substring(at) + " is not for reading";
                }
            }
            if ((t.kind == Kind.WORD || t.kind == Kind.NAME) && i + 1 < tokens.size() && tokens.get(i + 1).is("(") && FUNCTIONS.matcher(upper).matches()) {
                return upper + "() does more than read the database";
            }
        }
        return null;
    }

    private static String pragmaProblem(List<Token> tokens) {
        if (tokens.size() > 1 && tokens.get(1).is(".")) tokens = tokens.subList(2, tokens.size()); // main.
        String name = tokens.isEmpty() ? "" : tokens.get(0).text.toLowerCase(Locale.ROOT);
        boolean ofTables = PRAGMAS_OF_A_TABLE.contains(name);
        if (tokens.isEmpty() || tokens.get(0).kind != Kind.WORD || !(ofTables || PRAGMAS.contains(name))) {
            return "PRAGMA " + name + " is not one of those that only read";
        }
        List<Token> rest = tokens.subList(1, tokens.size());
        boolean ofTable = ofTables && rest.size() == 3 && rest.get(0).is("(") && rest.get(1).kind != Kind.MARK && rest.get(2).is(")");
        return rest.isEmpty() || ofTable ? null : "PRAGMA " + name + " would set a value";
    }

    private static List<Token> tokens(String sql, LynDb.Dialect dialect) { return tokens(sql, dialect, new StringBuilder()); }

    /**
     * The SQL as words, quoted names, strings and other marks, without comments; {@link Refused} when it can't be told
     * for sure. {@code plain} gets the same SQL with a space for each comment, line break or other space outside quotes.
     */
    private static List<Token> tokens(String sql, LynDb.Dialect dialect, StringBuilder plain) {
        boolean mysql = dialect == LynDb.Dialect.MYSQL, postgres = dialect == LynDb.Dialect.POSTGRES, sqlite = dialect == LynDb.Dialect.SQLITE;
        if (sql.indexOf('\0') >= 0) throw new Refused("it contains a NUL byte");
        List<Token> out = new ArrayList<>();
        int n = sql.length();
        for (int i = 0; i < n; ) {
            char c = sql.charAt(i);
            char next = i + 1 < n ? sql.charAt(i + 1) : 0;
            if (" \t\n\r\f\u000b".indexOf(c) >= 0) {
                plain.append(' ');
                i++;
            } else if (c == '-' && next == '-') {
                if (mysql && i + 2 < n && " \t\r\n".indexOf(sql.charAt(i + 2)) < 0) {
                    throw new Refused("a -- comment needs a space after the dashes (MySQL reads --1 as arithmetic)");
                }
                int end = sql.indexOf('\n', i);
                String line = sql.substring(i, end < 0 ? n : end);
                int cr = line.indexOf('\r');
                if (cr >= 0 && !line.substring(cr).replace("\r", "").isEmpty()) throw new Refused("a comment contains a carriage return");
                plain.append(' ');
                i += line.length();
            } else if (c == '/' && next == '*') {
                int end = sql.indexOf("*/", i + 2);
                String comment = end < 0 ? "" : sql.substring(i + 2, end + 1);
                if (end < 0 || comment.contains("/*") || comment.startsWith("!") || comment.startsWith("+") || comment.startsWith("M!")) {
                    throw new Refused("a comment is nested, not closed, or one that the server runs (/*! */)");
                }
                plain.append(' ');
                i = end + 2;
            } else if (c == '#' && mysql) {
                throw new Refused("it has a # comment; use -- instead");
            } else if (c == '$' && !mysql && !sqlite && DOLLAR_QUOTE.matcher(sql).region(i, n).lookingAt()) {
                throw new Refused("it has a dollar-quoted string");
            } else if (c == '\'' || c == '"' || (c == '`' && !postgres) || (c == '[' && !postgres && !mysql)) {
                char close = c == '[' ? ']' : c;
                int end = i;
                boolean doubled;
                do {
                    end = sql.indexOf(close, end + 1);
                    if (end < 0) throw new Refused("a quote is not closed");
                    doubled = end + 1 < n && sql.charAt(end + 1) == close && (close != ']' || !sqlite);
                    if (doubled) end++;
                } while (doubled);
                String text = sql.substring(i, end + 1);
                if (!sqlite && c != '[' && text.indexOf('\\') >= 0) throw new Refused("a backslash inside quotes can be read two ways");
                out.add(new Token(c == '\'' ? Kind.STRING : Kind.NAME, text));
                plain.append(text);
                i = end + 1;
            } else {
                Matcher m = WORD.matcher(sql).region(i, n);
                if (m.lookingAt()) {
                    String word = m.group();
                    if (ODD_SPACE.matcher(word).find()) throw new Refused("it has a space outside quotes that is not an ordinary one");
                    if (postgres && Character.isDigit(word.charAt(0)) && word.indexOf('$') >= 0) throw new Refused("it has a dollar-quoted string");
                    out.add(new Token(Kind.WORD, word));
                    plain.append(word);
                    i += word.length();
                } else {
                    out.add(new Token(Kind.MARK, String.valueOf(c)));
                    plain.append(c);
                    i++;
                }
            }
        }
        return out;
    }

    /** {@code db/query}'s answer for SQL {@link #problem} accepted: the first {@code keep} rows and the count of all. */
    public static Map<String, Object> select(LynDb.Conn db, String sql, int keep) {
        String one = sql;
        if (!db.isJdbc()) {
            // The sqlite3 program reads lines: one with only "/" or "go" ends a statement as a semicolon does, so what
            // was checked as one statement could run as several. On a line of its own there is nothing left to end it.
            StringBuilder plain = new StringBuilder();
            tokens(sql, db.dialect(), plain);
            one = plain.toString();
        }
        // The text after the last semicolon would be another statement of its own
        one = one.trim();
        while (one.endsWith(";")) one = one.substring(0, one.length() - 1).trim();
        return db.readOnlySelect(one, keep);
    }
}
