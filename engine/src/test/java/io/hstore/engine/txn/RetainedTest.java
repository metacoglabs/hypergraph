// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine.txn;

import io.hstore.engine.catalog.CatalogImage;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetainedTest {

    private static Retained retained() {
        return new Retained(CatalogImage.initial().current());
    }

    @Test
    void aPinnedGenerationCannotBeDroppedAndADroppedOneCannotBePinned() {
        Retained generation = retained();
        assertTrue(generation.pin());
        assertTrue(generation.pin());
        assertFalse(generation.drop());
        generation.unpin();
        assertFalse(generation.drop());
        generation.unpin();
        assertFalse(generation.pinned());
        assertTrue(generation.drop());
        assertFalse(generation.drop());
        assertFalse(generation.pin());
        assertFalse(generation.pinned());
    }

    @Test
    void twoDroppersNeverRemoveAGenerationAReaderPinned() throws Exception {
        AtomicReference<Retained> current = new AtomicReference<>();
        AtomicInteger round = new AtomicInteger();
        AtomicBoolean stop = new AtomicBoolean();
        CyclicBarrier finished = new CyclicBarrier(4);
        boolean[] succeeded = new boolean[3];
        for (int i = 0; i < 3; i++) {
            int role = i;
            Thread.ofPlatform().daemon().start(() -> {
                try {
                    for (int seen = 0; ; seen++) {
                        while (round.get() == seen) {
                            if (stop.get()) {
                                return;
                            }
                            Thread.onSpinWait();
                        }
                        Retained generation = current.get();
                        succeeded[role] = role == 0 ? generation.pin() : generation.drop();
                        finished.await();
                    }
                } catch (Exception failure) {
                    finished.reset();
                }
            });
        }
        long lost = 0;
        long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < until) {
            current.set(retained());
            round.incrementAndGet();
            finished.await();
            if (succeeded[0] && (succeeded[1] || succeeded[2])) {
                lost++;
            }
        }
        stop.set(true);
        assertEquals(0, lost, "generations dropped while pinned, in " + round.get() + " rounds");
    }
}
