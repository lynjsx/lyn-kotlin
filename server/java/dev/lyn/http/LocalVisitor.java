package dev.lyn.http;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.*;
import java.util.regex.*;

/**
 * Whether a request comes from this computer, for what only the developer may use: Lyn Studio, hot reload, the Admin
 * Console without a sign-in and its quick sign-in.
 *
 * <p>A connection from 127.0.0.1 isn't enough: a tunnel (ngrok, cloudflared) or a reverse proxy runs on this computer
 * too, and connects from 127.0.0.1 for a visitor anywhere. Most say who they connect for in a header, so every address
 * in such a header has to be this computer's as well. Headers can only make a visitor less local: one who connects from
 * elsewhere and sends {@code X-Forwarded-For: 127.0.0.1} stays remote.
 *
 * <p>What passes on no address can't be told from a browser here: raw TCP ({@code ssh -R}, {@code ngrok tcp}), and
 * a proxy that isn't set to send X-Forwarded-For, such as nginx with only {@code proxy_pass}.
 */
public final class LocalVisitor {
    /** Headers in which proxies name the visitor's address, in the order a refusal names them. */
    private static final List<String> ADDRESS_HEADERS = Arrays.asList("x-forwarded-for", "x-real-ip", "cf-connecting-ip",
        "true-client-ip", "x-client-ip", "x-cluster-client-ip", "fly-client-ip");
    /** Also names that end like these: X-Original-Forwarded-For, Fastly-Client-IP. */
    private static final Pattern NAMES_AN_ADDRESS = Pattern.compile("(?:.*-)?(?:forwarded-for|real-ip|connecting-ip|client-ip)");
    /** The next name=value of a Forwarded header (RFC 7239), the value in quotes or without, up to a separator or the end. */
    private static final Pattern FORWARDED_PAIR = Pattern.compile("[ \\t;,]*(?:([\\w!#$%&'*+.^`|~-]+)[ \\t]*=[ \\t]*(\"(?:[^\"\\\\]|\\\\.)*+\"|[^\\s;,\"\\\\]+)[ \\t]*(?=[;,]|\\z)|\\z)", Pattern.DOTALL);
    /** 192.0.2.1:4711, [2001:db8::1]:4711 or localhost, the port optional. */
    private static final Pattern WITH_PORT = Pattern.compile("(?:\\[([^\\[\\]]+)\\]|([^:\\[\\]]+))(?::\\d+)?");
    private static final String BYTE = "(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)";
    private static final Pattern IPV4 = Pattern.compile(BYTE + "(?:\\." + BYTE + "){3}");

    private LocalVisitor() {}

    /** Starts from the address that connected ({@link LynRequest#remoteAddr}), never from one a trusted proxy named. */
    public static boolean isLocal(LynRequest req) { return isLoopback(req.remoteAddr) && remoteHeader(req.headers) == null; }

    /**
     * Whether this visitor may see what an error tells (its class, its message, paths, SQL): in development, somebody at
     * this computer. Everybody else gets what production gives; the terminal always has it. A guard that opens Lyn Studio
     * to others, and a trusted proxy, change nothing here.
     */
    public static boolean seesErrors(LynRequest req, dev.lyn.LynConfig config) {
        return req != null && config.dev && !dev.lyn.LynConfig.isProductionEnv() && isLocal(req);
    }

    /** The first header that says the request was made for someone elsewhere, as "name: value", or null. */
    static String remoteHeader(Map<String, String> headers) {
        String found = null;
        int foundAt = Integer.MAX_VALUE;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            String value = e.getValue() == null ? "" : e.getValue().trim();
            if (value.isEmpty()) continue;
            // Every spelling counts (X_Forwarded_For, X.Real.IP): servers and gateways exist that read them as one
            String name = e.getKey().trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "-");
            int at = ADDRESS_HEADERS.contains(name) ? ADDRESS_HEADERS.indexOf(name) : ADDRESS_HEADERS.size();
            if (at < foundAt && namesSomeoneElse(name, value, headers.get("host"))) {
                found = name + ": " + (value.length() > 100 ? value.substring(0, 100) : value);
                foundAt = at;
            }
        }
        return found;
    }

    private static boolean namesSomeoneElse(String name, String value, String host) {
        if (name.equals("forwarded")) {
            return isForwardedElsewhere(value, host);
        } else if (name.equals("x-forwarded-host")) {
            // A tunnel that asks for localhost here tells the name the visitor used
            for (String other : value.split(",")) if (isOtherHost(other, host)) return true;
        } else if (NAMES_AN_ADDRESS.matcher(name).matches()) {
            for (String hop : value.split(",")) if (!isLocalHop(hop)) return true;
        }
        return false;
    }

    /**
     * Whether a Forwarded header names an address or a host elsewhere, or isn't one from end to end: a visitor sends its
     * first part and the proxy adds the rest, so {@code for=127.0.0.1 x} or a quote left open could hide the proxy's.
     */
    private static boolean isForwardedElsewhere(String value, String host) {
        Matcher m = FORWARDED_PAIR.matcher(value);
        for (int at = 0; at < value.length(); at = m.end()) {
            if (!m.region(at, value.length()).lookingAt()) return true;
            if (m.group(1) == null) continue;
            String given = m.group(2).replaceAll("(?s)\\\\(.)", "$1");
            if (m.group(1).equalsIgnoreCase("for") && (unquoted(given).isEmpty() || !isLocalHop(given))) return true;
            if (m.group(1).equalsIgnoreCase("host") && isOtherHost(given, host)) return true;
        }
        return false;
    }

    /** Whether a proxy names a host that isn't this computer's, nor the one this request asks for. */
    private static boolean isOtherHost(String other, String host) {
        String n = unquoted(other);
        return !n.isEmpty() && !isLocalHost(n) && !hostName(n).equals(hostName(host));
    }

    /** Without the white space around it and one pair of quotes. A quote without its other half stays: that is no address. */
    private static String unquoted(String value) {
        String v = value.trim();
        return v.length() > 1 && v.startsWith("\"") && v.endsWith("\"") ? v.substring(1, v.length() - 1).trim() : v;
    }

    /**
     * Whether one hop is this computer: an address, maybe with a port, maybe in quotes. Anything else ("unknown", two
     * addresses) is remote: a quote the visitor left open can swallow what the proxy added.
     */
    private static boolean isLocalHop(String hop) {
        String h = unquoted(hop);
        if (h.isEmpty()) return true;
        Matcher m = WITH_PORT.matcher(h);
        InetAddress address = parse(!m.matches() ? h : m.group(1) != null ? m.group(1) : m.group(2));
        return address != null && address.isLoopbackAddress();
    }

    /** Whether an address is this computer's: 127.0.0.0/8 or ::1, also written [::1] or ::ffff:127.0.0.1. */
    public static boolean isLoopback(String address) {
        if (address == null) return false;
        String a = address.trim().toLowerCase(Locale.ROOT);
        if (a.equals("localhost")) return true;
        if (a.startsWith("[") && a.endsWith("]")) a = a.substring(1, a.length() - 1);
        InetAddress parsed = parse(a);
        return parsed != null && parsed.isLoopbackAddress();
    }

    /** An IP address as it is written in full (no 127.1, octal, hex, /8 or %zone), or null. Never asks DNS. */
    private static InetAddress parse(String a) {
        boolean v4 = IPV4.matcher(a).matches();
        if (!v4 && (!a.matches("[0-9A-Fa-f:]*:[0-9A-Fa-f.]*") || (a.indexOf('.') >= 0 && !IPV4.matcher(a.substring(a.lastIndexOf(':') + 1)).matches()))) return null;
        try {
            return InetAddress.getByName(v4 ? a : "[" + a + "]"); // in brackets nothing but an IPv6 address is accepted
        } catch (UnknownHostException e) {
            return null;
        }
    }

    /** This computer's name, or an IP address: DNS rebinding needs a name, which another site can point at 127.0.0.1. */
    public static boolean isLocalOrIpHost(String host) {
        return isLocalHost(host) || parse(hostName(host)) != null;
    }

    /** Whether a Host header names this computer: localhost, *.localhost, 127.0.0.1 or [::1], with any port. */
    public static boolean isLocalHost(String host) {
        String name = hostName(host);
        return name.matches("[a-z0-9._-]+\\.localhost") || isLoopback(name); // ("localhost" too)
    }

    /**
     * The name in a Host header, in lower case, without its port, IPv6 brackets or the dot at the end. Reads all of it: what
     * isn't a name with maybe a port ({@code localhost:80@evil.test}, {@code [::1].evil.test}) stays as it is, and is nobody's name.
     */
    public static String hostName(String host) {
        String h = host == null ? "" : host.trim().toLowerCase(Locale.ROOT);
        Matcher m = WITH_PORT.matcher(h);
        if (m.matches() && (m.group(1) == null || m.group(1).indexOf(':') >= 0)) h = m.group(1) != null ? m.group(1) : m.group(2); // ([localhost] is no name)
        return h.endsWith(".") ? h.substring(0, h.length() - 1) : h;
    }

    /** For a refusal: which header told, when one did. Otherwise nothing. */
    public static String reason(LynRequest req) {
        String header = remoteHeader(req.headers);
        return header == null ? "" : ". This request is from another computer, or came through a proxy or tunnel (" + header
            + "): open it at localhost, on the port lynk serve shows";
    }
}
