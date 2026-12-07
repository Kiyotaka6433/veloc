package io.velocache.proxy.prefetch;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The last two routes and the ids seen so far, per session. Holds a fixed number of
 * sessions; when full, the one that has been quiet longest is forgotten. A forgotten
 * session only loses its prefetching until it has made a request or two again.
 */
public final class SessionTable {

    /** One session. Guarded by its own monitor. */
    public static final class Session {
        public int previous2 = JourneyModel.START;
        public int previous1 = JourneyModel.START;
        public final Map<String, String> variables = new HashMap<>();
    }

    private final LinkedHashMap<String, Session> sessions;

    public SessionTable(int capacity) {
        this.sessions = new LinkedHashMap<>(1024, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Session> eldest) {
                return size() > capacity;
            }
        };
    }

    public synchronized Session get(String id) {
        return sessions.computeIfAbsent(id, k -> new Session());
    }

    public synchronized int size() {
        return sessions.size();
    }
}
