package dev.lyn.runtime;

/**
 * Reactive call() handle mirrored between Java SSR and browser runtime/call.js: data, status, error, loading, progress,
 * errorData (what a failed response said beyond its message, such as a 422's {"errors": {...}} per field) and code (the
 * HTTP status of the last response; 0 while loading, before the first response, or after a network error).
 */
public final class LynCall {
    public Object data = null;
    public String status = "idle";
    public String error = null;
    public boolean loading = false;
    public int progress = 0;
    public Object errorData = null;
    public int code = 0;

    public Object run(Object... args) {
        return null;
    }
}
