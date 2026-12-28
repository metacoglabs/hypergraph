// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine.wal;

import io.hstore.engine.HStoreException;
import io.hstore.engine.page.PowerLoss;
import io.hstore.engine.page.PowerLoss.Kind;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LogFailureTest {

    private static final long SEGMENT = 4096;

    @TempDir
    Path directory;

    private static WalRecord feed(int txn, int bytes) {
        return new WalRecord.Feed(txn, new byte[bytes]);
    }

    private List<Long> transactions() {
        try (WriteAheadLog wal = WriteAheadLog.open(directory, SEGMENT)) {
            return wal.read(0).map(positioned -> positioned.record().txnId()).toList();
        }
    }

    @Test
    void recordsOfAFailedAppendDoNotReappearBehindALaterOne() {
        try (PowerLoss loss = PowerLoss.watch(directory)) {
            WriteAheadLog wal = WriteAheadLog.open(directory, SEGMENT);
            wal.append(feed(1, 10));
            AtomicBoolean armed = new AtomicBoolean(true);
            loss.failOn(event -> event.kind() == Kind.WRITE && armed.compareAndSet(true, false));
            assertThrows(HStoreException.class, () -> wal.append(List.of(feed(2, 10), feed(3, 10), feed(4, 1000))));
            wal.append(feed(5, 10));
            wal.close();
        }
        assertEquals(List.of(1L, 5L), transactions());
    }

    @Test
    void aFailedSyncStopsTheLogForGood() {
        try (PowerLoss loss = PowerLoss.watch(directory)) {
            WriteAheadLog wal = WriteAheadLog.open(directory, SEGMENT);
            wal.append(feed(1, 10));
            wal.sync();
            wal.append(feed(2, 10));
            AtomicBoolean armed = new AtomicBoolean(true);
            loss.failOn(event -> event.kind() == Kind.FORCE && armed.compareAndSet(true, false));
            assertThrows(HStoreException.class, wal::sync);
            assertThrows(HStoreException.class, wal::sync);
            assertThrows(HStoreException.class, () -> wal.append(feed(3, 10)));
            wal.close();
        }
        assertEquals(false, transactions().contains(3L));
    }

    @Test
    void theLogDoesNotRollWhileASyncIsFailing() throws Exception {
        try (PowerLoss loss = PowerLoss.watch(directory)) {
            WriteAheadLog wal = WriteAheadLog.open(directory, SEGMENT);
            wal.append(feed(1, 10));
            AtomicReference<Thread> roller = new AtomicReference<>();
            AtomicReference<Throwable> refused = new AtomicReference<>();
            loss.failOn(event -> {
                if (event.kind() != Kind.FORCE || roller.get() != null) {
                    return false;
                }
                roller.set(Thread.ofPlatform().start(() -> {
                    try {
                        wal.append(feed(2, (int) SEGMENT));
                    } catch (HStoreException failure) {
                        refused.set(failure);
                    }
                }));
                while (roller.get().getState() != Thread.State.WAITING && roller.get().getState() != Thread.State.BLOCKED
                        && roller.get().isAlive()) {
                    Thread.onSpinWait();
                }
                return true;
            });
            assertThrows(HStoreException.class, wal::sync);
            roller.get().join();
            assertNotNull(refused.get());
            assertEquals(1, wal.segmentCount());
            wal.close();
        }
    }

    @Test
    void aGapBetweenSegmentsIsReportedAsDamage() throws IOException {
        try (WriteAheadLog wal = WriteAheadLog.open(directory, SEGMENT)) {
            wal.append(feed(1, 10));
            wal.append(feed(2, 10));
            wal.append(feed(3, (int) SEGMENT));
            wal.append(feed(4, 10));
        }
        try (Stream<Path> files = Files.list(directory); FileChannel first = FileChannel.open(files.sorted().findFirst().orElseThrow(), StandardOpenOption.WRITE)) {
            first.truncate(first.size() / 2);
        }
        assertThrows(HStoreException.CorruptLog.class, this::transactions);
    }
}
