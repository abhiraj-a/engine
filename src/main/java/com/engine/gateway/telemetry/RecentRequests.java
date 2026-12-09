package com.engine.gateway.telemetry;

import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The most recent requests the gateway handled, from any client on any route, for the live
 * request list on the dashboard. Bounded: only the newest {@link #CAPACITY} are kept.
 */
@Component
public class RecentRequests {

    public static final int CAPACITY = 3000;
    private static final int MAX_BATCH = 1000;
    private static final Pattern DEMO_SERVER = Pattern.compile("^backend-(\\d+)$");

    /**
     * One handled request.
     *
     * @param result ok, limited (asked to retry), denied (missing or invalid key), failed or timeout
     * @param server the instance that answered, or null if none was contacted
     * @param from   the caller's address
     */
    public record Entry(long id, long t, String method, String path, String route, String client,
                        int status, String result, String server, long ms, String from) { }

    private final ArrayDeque<Entry> entries = new ArrayDeque<>(CAPACITY);
    private long sequence;

    public synchronized void add(long t, String method, String path, String route, String client, int status,
                                 String result, String server, long ms, String from) {
        if (entries.size() == CAPACITY) {
            entries.removeFirst();
        }
        entries.addLast(new Entry(++sequence, t, method, path, route, client, status, result, server, ms, from));
    }

    /** Entries with an id greater than {@code after}, oldest first, at most {@value #MAX_BATCH}. */
    public synchronized List<Entry> after(long after) {
        List<Entry> out = new ArrayList<>();
        for (Entry e : entries) {
            if (e.id() > after) {
                out.add(e);
            }
        }
        return out.size() > MAX_BATCH ? out.subList(out.size() - MAX_BATCH, out.size()) : out;
    }

    /** "server-2" for the demo containers (host backend-2), otherwise the upstream's host name. */
    static String serverLabel(String backendUrl) {
        if (backendUrl == null || backendUrl.isBlank()) {
            return null;
        }
        String host = backendUrl.replaceFirst("^[a-zA-Z]+://", "").replaceFirst("[:/].*$", "");
        Matcher m = DEMO_SERVER.matcher(host);
        return m.matches() ? "server-" + m.group(1) : host;
    }
}
