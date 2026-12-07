package io.velocache.core.sim;

import io.velocache.core.trace.TraceBuffer;
import io.velocache.core.util.LongIntHashMap;
import java.util.Arrays;

/**
 * Upper bound: a cache that knows the future. It never stores an object that will not be
 * requested again, and when full it evicts the object whose next request is furthest away.
 *
 * With objects of different sizes this is a strong heuristic rather than the true optimum
 * (the exact problem is NP-hard), which is the convention in the caching literature.
 */
public final class BeladySimulator {

    private BeladySimulator() {}

    public static SimResult run(TraceBuffer trace, int[] nextAccess, long capacityBytes, int warmupRequests) {
        // key -> index of the request that last touched it while cached
        LongIntHashMap cached = new LongIntHashMap(1 << 12);
        // Max-heap of request indices ordered by nextAccess; entries go stale when the key
        // is touched again or evicted, and are skipped when popped.
        int[] heap = new int[1 << 12];
        int heapSize = 0;
        long used = 0;
        long requests = 0, hits = 0, requestBytes = 0, hitBytes = 0, admitted = 0, rejected = 0, evictions = 0;

        for (int i = 0; i < trace.length(); i++) {
            long key = trace.key(i);
            int size = trace.size(i);
            boolean measured = i >= warmupRequests;
            if (measured) {
                requests++;
                requestBytes += size;
            }

            int last = cached.get(key);
            boolean hit = last != LongIntHashMap.ABSENT;
            if (hit) {
                if (measured) {
                    hits++;
                    hitBytes += size;
                }
                used -= trace.size(last);
                cached.remove(key);
            }

            boolean keep = nextAccess[i] != NextAccess.NEVER && size <= capacityBytes;
            if (!keep) {
                if (!hit && measured) {
                    rejected++;
                }
                continue;
            }
            if (!hit && measured) {
                admitted++;
            }
            cached.put(key, i);
            used += size;
            if (heapSize == heap.length) {
                heap = Arrays.copyOf(heap, heapSize * 2);
            }
            heap[heapSize] = i;
            siftUp(heap, heapSize++, nextAccess);

            while (used > capacityBytes) {
                int j = heap[0];
                heap[0] = heap[--heapSize];
                siftDown(heap, heapSize, nextAccess);
                if (cached.get(trace.key(j)) != j) {
                    continue; // stale
                }
                cached.remove(trace.key(j));
                used -= trace.size(j);
                if (measured) {
                    evictions++;
                }
            }
        }
        return new SimResult("belady", capacityBytes, requests, hits, requestBytes, hitBytes,
                admitted, rejected, evictions);
    }

    private static void siftUp(int[] heap, int i, int[] priority) {
        int item = heap[i];
        while (i > 0) {
            int parent = (i - 1) >>> 1;
            if (priority[heap[parent]] >= priority[item]) {
                break;
            }
            heap[i] = heap[parent];
            i = parent;
        }
        heap[i] = item;
    }

    private static void siftDown(int[] heap, int size, int[] priority) {
        if (size == 0) {
            return;
        }
        int i = 0;
        int item = heap[0];
        while (true) {
            int child = 2 * i + 1;
            if (child >= size) {
                break;
            }
            if (child + 1 < size && priority[heap[child + 1]] > priority[heap[child]]) {
                child++;
            }
            if (priority[item] >= priority[heap[child]]) {
                break;
            }
            heap[i] = heap[child];
            i = child;
        }
        heap[i] = item;
    }
}
