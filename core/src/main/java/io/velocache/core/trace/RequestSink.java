package io.velocache.core.trace;

/**
 * Receives trace requests one at a time. Primitive arguments instead of a record so that
 * reading tens of millions of rows allocates nothing per row.
 */
@FunctionalInterface
public interface RequestSink {

    /**
     * @param seq        0-based position in the trace; this is the logical clock
     * @param timestamp  trace timestamp in seconds, relative to the trace start
     * @param key        hashed object identifier
     * @param size       response size in bytes, always &gt; 0
     * @param routeClass small integer for the content type; 0 when the trace has none
     */
    void accept(long seq, long timestamp, long key, int size, int routeClass);
}
