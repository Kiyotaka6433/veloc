package io.velocache.core.util;

import java.util.Arrays;

/**
 * Open-addressing map from long keys to int values with no boxing. Linear probing with
 * backward-shift deletion, so removals leave no tombstones.
 */
public final class LongIntHashMap {

    /** Returned when a key has no mapping. Cannot be stored as a value. */
    public static final int ABSENT = Integer.MIN_VALUE;

    private long[] keys;
    private int[] values;
    private int mask;
    private int size;

    public LongIntHashMap(int expectedSize) {
        int capacity = Integer.highestOneBit(Math.max(8, expectedSize) * 2 - 1) * 2;
        keys = new long[capacity];
        values = new int[capacity];
        Arrays.fill(values, ABSENT);
        mask = capacity - 1;
    }

    public int size() {
        return size;
    }

    public int get(long key) {
        int s = home(key);
        while (values[s] != ABSENT) {
            if (keys[s] == key) {
                return values[s];
            }
            s = (s + 1) & mask;
        }
        return ABSENT;
    }

    /** @return the previous value, or {@link #ABSENT} */
    public int put(long key, int value) {
        if (value == ABSENT) {
            throw new IllegalArgumentException("value reserved for ABSENT");
        }
        int s = home(key);
        while (values[s] != ABSENT) {
            if (keys[s] == key) {
                int old = values[s];
                values[s] = value;
                return old;
            }
            s = (s + 1) & mask;
        }
        keys[s] = key;
        values[s] = value;
        if (++size * 2 > keys.length) {
            grow();
        }
        return ABSENT;
    }

    /** @return the removed value, or {@link #ABSENT} */
    public int remove(long key) {
        int i = home(key);
        while (values[i] != ABSENT && keys[i] != key) {
            i = (i + 1) & mask;
        }
        if (values[i] == ABSENT) {
            return ABSENT;
        }
        int old = values[i];
        int j = i;
        while (true) {
            j = (j + 1) & mask;
            if (values[j] == ABSENT) {
                break;
            }
            int h = home(keys[j]);
            // Leave the entry at j alone if its home lies cyclically within (i, j].
            boolean stays = i <= j ? (i < h && h <= j) : (i < h || h <= j);
            if (!stays) {
                keys[i] = keys[j];
                values[i] = values[j];
                i = j;
            }
        }
        values[i] = ABSENT;
        size--;
        return old;
    }

    private int home(long key) {
        return (int) (Hashing.mix(key) >>> 32) & mask;
    }

    private void grow() {
        long[] oldKeys = keys;
        int[] oldValues = values;
        keys = new long[oldKeys.length * 2];
        values = new int[oldKeys.length * 2];
        Arrays.fill(values, ABSENT);
        mask = keys.length - 1;
        for (int i = 0; i < oldKeys.length; i++) {
            if (oldValues[i] != ABSENT) {
                int s = home(oldKeys[i]);
                while (values[s] != ABSENT) {
                    s = (s + 1) & mask;
                }
                keys[s] = oldKeys[i];
                values[s] = oldValues[i];
            }
        }
    }
}
