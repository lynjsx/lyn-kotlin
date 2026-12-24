package dev.lyn.runtime;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;

/** How values and calls of the language get in and out of the server: its own classes from JSON, default arguments. */
public interface HostValues {
    /** What {@code raw} (from JSON or a form) is as {@code type}; {@link #NOT_MINE} leaves it to the server's own rules. */
    Object coerce(Object raw, java.lang.reflect.Type type, String name);

    /** Something the JSON writer knows (a map, a list, text) for an object it doesn't; NOT_MINE when there is nothing. */
    Object toJson(Object value);

    /** What a server function answers, for the browser code that called it. */
    Object toBrowser(Object value);

    /** Calls a function with arguments by name; one that is left out has the default that the code gives it. */
    Object call(Method method, Object target, List<dev.lyn.compiler.Analyzer.Param> params, Map<String, Object> given, boolean strict) throws java.lang.reflect.InvocationTargetException;

    Object NOT_MINE = new Object();

    HostValues INSTANCE = load();

    static HostValues load() {
        for (HostValues v : ServiceLoader.load(HostValues.class, HostValues.class.getClassLoader())) return v;
        throw new IllegalStateException("No HostValues on the class path");
    }
}
