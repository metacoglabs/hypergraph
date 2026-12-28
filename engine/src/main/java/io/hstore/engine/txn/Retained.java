// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine.txn;

import io.hstore.engine.catalog.Generation;

import java.util.concurrent.atomic.AtomicInteger;

final class Retained {

    private static final int DROPPED = Integer.MIN_VALUE / 2;

    private final AtomicInteger readers = new AtomicInteger();
    private volatile Generation generation;

    Retained(Generation generation) {
        this.generation = generation;
    }

    Generation generation() {
        return generation;
    }

    void rebind(Generation rebound) {
        generation = rebound;
    }

    boolean pin() {
        if (readers.incrementAndGet() > 0) {
            return true;
        }
        readers.decrementAndGet();
        return false;
    }

    void unpin() {
        readers.decrementAndGet();
    }

    boolean pinned() {
        return readers.get() > 0;
    }

    boolean drop() {
        return readers.compareAndSet(0, DROPPED);
    }
}
