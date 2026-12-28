// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine;

import io.hstore.engine.topology.EdgeKind;
import io.hstore.engine.topology.Incidence;
import io.hstore.engine.txn.CrashPoint;
import io.hstore.engine.txn.Durability;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CheckpointRetryTest {

    private static final long MEMBERS = 6_000;

    @TempDir
    Path directory;

    @ParameterizedTest
    @CsvSource({"1, 4096, false", "2, 4096, false", "3, 4096, false", "2, 9223372036854775807, false", "2, 4096, true"})
    void aCrashAfterFailedCheckpointsKeepsThePublishedCatalogWhole(int attempts, long historyBytes, boolean succeedsFirst) {
        AtomicBoolean armed = new AtomicBoolean();
        EngineOptions options = EngineTest.small().withHistoryLimit(64).withHistoryBytes(historyBytes).withDurability(Durability.ASYNC)
                .withCheckpointWalBytes(Long.MAX_VALUE).withMaintenanceInterval(Duration.ofHours(1));
        StorageEngine engine = StorageEngine.open(directory, options.withFaults(point -> {
            if (armed.get() && point == CrashPoint.CHECKPOINT_CATALOG) {
                throw new CrashPoint.SimulatedCrash(point);
            }
        }));
        long edge = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
        engine.write(txn -> {
            LongStream.range(0, MEMBERS).forEach(member -> txn.insert(edge, member));
            return null;
        });
        engine.checkpoint();
        for (int round = 0; round < 3; round++) {
            long offset = round;
            engine.write(txn -> {
                LongStream.range(0, MEMBERS / 6).forEach(i -> txn.remove(edge, i * 6 + offset));
                return null;
            });
        }
        if (succeedsFirst) {
            engine.checkpoint();
            engine.checkpoint();
        }
        armed.set(true);
        for (int attempt = 0; attempt < attempts; attempt++) {
            assertThrows(CrashPoint.SimulatedCrash.class, engine::checkpoint);
        }
        engine.halt();
        List<Long> expected = LongStream.range(0, MEMBERS).filter(member -> member % 6 >= 3).boxed().toList();
        for (int reopen = 0; reopen < 2; reopen++) {
            try (StorageEngine recovered = StorageEngine.open(directory, options)) {
                assertEquals(expected, recovered.read(snapshot -> snapshot.requireEdge(edge).stream().map(Incidence::member).toList()));
                recovered.verifyReferences();
            }
        }
    }
}
