// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine;

import io.hstore.engine.catalog.Branch;
import io.hstore.engine.catalog.Generation;
import io.hstore.engine.topology.EdgeKind;
import io.hstore.engine.txn.Snapshot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HistoryBytesTest {

    private static final long MEMBERS = 6_000;
    private static final long CAP = 32 << 10;

    @TempDir
    Path directory;

    private static EngineOptions options(long historyBytes) {
        return EngineTest.small().withPagesPerSegment(64).withHistoryLimit(64).withHistoryBytes(historyBytes)
                .withCheckpointWalBytes(Long.MAX_VALUE);
    }

    private static long loaded(StorageEngine engine) {
        long edge = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
        engine.write(txn -> {
            LongStream.range(0, MEMBERS).forEach(member -> txn.insert(edge, member * 2));
            return null;
        });
        engine.checkpoint();
        return edge;
    }

    private static void churn(StorageEngine engine, long edge, int rounds) {
        for (int round = 0; round < rounds; round++) {
            long offset = round;
            engine.write(txn -> {
                LongStream.range(0, MEMBERS / 60).forEach(i -> txn.remove(edge, (i * 60 + offset) * 2));
                return null;
            });
            engine.checkpoint();
        }
    }

    private static long oldest(StorageEngine engine) {
        return engine.transactions().history().stream().mapToLong(Generation::id).min().orElseThrow();
    }

    @Test
    void historyIsCutShortOnceItHoldsMoreThanItsShareOfTheDisk() {
        try (StorageEngine engine = StorageEngine.open(directory, options(CAP))) {
            long edge = loaded(engine);
            long before = engine.stats().generation();
            churn(engine, edge, 20);
            assertTrue(engine.historyHeldBytes() <= CAP, "history holds " + engine.historyHeldBytes());
            assertTrue(oldest(engine) > before, "oldest generation is still " + oldest(engine));
            assertThrows(HStoreException.class, () -> engine.snapshotAt(before, 0));
            assertEquals(MEMBERS - 20 * (MEMBERS / 60), (long) engine.read(snapshot -> snapshot.requireEdge(edge).size()));
            engine.verifyReferences();
        }
    }

    @Test
    void withoutALimitTheSameWorkKeepsEveryGeneration() {
        try (StorageEngine engine = StorageEngine.open(directory, options(EngineOptions.UNLIMITED_HISTORY))) {
            long edge = loaded(engine);
            long before = engine.stats().generation();
            churn(engine, edge, 20);
            assertTrue(engine.historyHeldBytes() > CAP, "history holds " + engine.historyHeldBytes());
            try (Snapshot old = engine.snapshotAt(before, 0)) {
                assertEquals(MEMBERS, old.requireEdge(edge).size());
            }
        }
    }

    @Test
    void aPinnedGenerationSurvivesTheLimitAndIsReleasedAfterwards() {
        try (StorageEngine engine = StorageEngine.open(directory, options(CAP))) {
            long edge = loaded(engine);
            try (Snapshot pinned = engine.snapshot()) {
                churn(engine, edge, 20);
                assertEquals(MEMBERS, pinned.requireEdge(edge).size());
                assertEquals(MEMBERS, pinned.requireEdge(edge).stream().count());
                assertTrue(engine.historyHeldBytes() > CAP, "history holds " + engine.historyHeldBytes());
                engine.verifyReferences();
            }
            engine.checkpoint();
            assertTrue(engine.historyHeldBytes() <= CAP, "history holds " + engine.historyHeldBytes());
            engine.verifyReferences();
        }
    }

    @Test
    void theForkGenerationOfAnOpenBranchIsKeptUntilTheBranchCloses() {
        try (StorageEngine engine = StorageEngine.open(directory, options(CAP))) {
            long edge = loaded(engine);
            Branch branch = engine.createBranch("work", Branch.MAIN);
            churn(engine, edge, 20);
            try (Snapshot fork = engine.snapshotAt(branch.baseGeneration(), Branch.MAIN)) {
                assertEquals(MEMBERS, fork.requireEdge(edge).stream().count());
            }
            engine.verifyReferences();
            engine.dropBranch(branch.id());
            engine.checkpoint();
            engine.checkpoint();
            assertTrue(engine.historyHeldBytes() <= CAP, "history holds " + engine.historyHeldBytes());
            engine.verifyReferences();
        }
    }

    @Test
    void historyIsNotShortenedWhileAnOlderReaderWouldKeepThePagesAnyway() {
        try (StorageEngine engine = StorageEngine.open(directory, options(CAP))) {
            long edge = loaded(engine);
            try (Snapshot pinned = engine.snapshot()) {
                churn(engine, edge, 20);
                assertEquals(pinned.generation(), oldest(engine));
                assertEquals(21, engine.transactions().history().size());
            }
            engine.checkpoint();
            assertTrue(engine.transactions().history().size() < 21);
        }
    }

    @Test
    void smallCommitsKeepTheirFullHistoryUnderTheAutomaticLimit() {
        try (StorageEngine engine = StorageEngine.open(directory, options(EngineOptions.AUTOMATIC_HISTORY))) {
            long edge = loaded(engine);
            churn(engine, edge, 50);
            for (int i = 0; i < 30; i++) {
                engine.write(txn -> txn.createNode(EngineTest.NODE, "n" + txn.id()));
            }
            engine.checkpoint();
            assertEquals(64, engine.transactions().history().size());
        }
    }

    @Test
    void theAutomaticLimitFollowsTheLiveData() {
        assertEquals(HistoryAllowance.FLOOR, HistoryAllowance.resolve(EngineOptions.AUTOMATIC_HISTORY, 0));
        assertEquals(HistoryAllowance.FLOOR, HistoryAllowance.resolve(EngineOptions.AUTOMATIC_HISTORY, 100L << 20));
        assertEquals(1L << 30, HistoryAllowance.resolve(EngineOptions.AUTOMATIC_HISTORY, 2L << 30));
        assertEquals(5, HistoryAllowance.resolve(5, 2L << 30));
        assertThrows(IllegalArgumentException.class, () -> EngineOptions.defaults().withHistoryBytes(-1));
    }
}
