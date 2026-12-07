package io.velocache.proxy.model;

import ai.onnxruntime.OrtException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Holds the model in use and lets it be replaced while requests are being scored.
 *
 * A model must not be closed while a request is still inside it, and requests must not
 * wait for a swap. So each model carries a count of who is using it: one for the holder
 * itself plus one per score in progress. A swap drops the holder's count on the old
 * model; the model is closed by whoever brings its count to zero, which is the swap
 * itself if nobody is scoring, or else the last request to finish.
 */
public final class ModelHolder {

    private static final class Counted {
        final OnnxModel model;
        final AtomicInteger users = new AtomicInteger(1);

        Counted(OnnxModel model) {
            this.model = model;
        }

        /** False if the model has already been closed; the caller must look again. */
        boolean acquire() {
            while (true) {
                int n = users.get();
                if (n == 0) {
                    return false;
                }
                if (users.compareAndSet(n, n + 1)) {
                    return true;
                }
            }
        }

        void release(AtomicInteger closed) {
            if (users.decrementAndGet() == 0) {
                model.close();
                closed.incrementAndGet();
            }
        }
    }

    private final AtomicReference<Counted> current = new AtomicReference<>();
    private final AtomicInteger swaps = new AtomicInteger();
    private final AtomicInteger closed = new AtomicInteger();

    public boolean loaded() {
        return current.get() != null;
    }

    /** The version in use, or null if none is loaded. */
    public String version() {
        Counted c = current.get();
        return c == null ? null : c.model.version();
    }

    /** @throws IllegalStateException if no model is loaded */
    public float score(float[] features) throws OrtException {
        while (true) {
            Counted c = current.get();
            if (c == null) {
                throw new IllegalStateException("no model loaded");
            }
            if (c.acquire()) {
                try {
                    return c.model.score(features);
                } finally {
                    c.release(closed);
                }
            }
            // The model was swapped out and closed between the read and the acquire.
        }
    }

    /** Puts {@code next} into use. The previous model is closed once nothing is scoring with it. */
    public void swap(OnnxModel next) {
        Counted previous = current.getAndSet(new Counted(next));
        swaps.incrementAndGet();
        if (previous != null) {
            previous.release(closed);
        }
    }

    public int swaps() {
        return swaps.get();
    }

    /** How many replaced models have been closed. Equals {@code swaps() - 1} once requests drain. */
    public int closedModels() {
        return closed.get();
    }

    public void close() {
        Counted previous = current.getAndSet(null);
        if (previous != null) {
            previous.release(closed);
        }
    }
}
