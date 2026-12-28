// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine;

import io.hstore.engine.page.PowerLoss;
import io.hstore.engine.page.PowerLoss.Kind;
import io.hstore.engine.page.PowerLoss.Tear;
import io.hstore.engine.topology.EdgeKind;
import io.hstore.engine.txn.Durability;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StorageFailureTest {

    private static final int STEPS = 60;

    @TempDir
    Path directory;

    private static EngineOptions options(Durability durability) {
        return EngineTest.small().withDurability(durability).withCheckpointWalBytes(Long.MAX_VALUE).withMaintenanceInterval(Duration.ofHours(1));
    }

    private static Predicate<PowerLoss.Event> once(Kind kind, String suffix) {
        AtomicInteger seen = new AtomicInteger();
        return event -> event.kind() == kind && event.file().toString().endsWith(suffix) && seen.getAndIncrement() == 0;
    }

    private static void insert(StorageEngine engine, long edge, long member) {
        engine.write(txn -> {
            txn.insert(edge, member);
            return null;
        });
    }

    private static Set<Long> members(StorageEngine engine, long edge) {
        return engine.read(snapshot -> snapshot.requireEdge(edge).memberIds().boxed().collect(Collectors.toSet()));
    }

    private static boolean attempt(Runnable work) {
        try {
            work.run();
            return true;
        } catch (HStoreException | IllegalStateException | UncheckedIOException refused) {
            return false;
        }
    }

    private void assertSurvives(PowerLoss loss, StorageEngine engine, long edge, Set<Long> acknowledged, Set<Long> attempted, long seed) {
        loss.powerOff();
        attempt(engine::halt);
        loss.restore(Tear.NOTHING, new Random(seed));
        for (int reopen = 0; reopen < 2; reopen++) {
            try (StorageEngine recovered = StorageEngine.open(directory, options(Durability.SYNC))) {
                Set<Long> found = members(recovered, edge);
                assertTrue(found.containsAll(acknowledged), "acknowledged members were lost");
                assertTrue(attempted.containsAll(found), "members appeared that nobody wrote");
                recovered.verifyReferences();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {".seg", ".dir", ".wal", ".feed"})
    void noCommitIsLostWhenACheckpointIsRetriedAfterAFailedSync(String suffix) {
        Set<Long> acknowledged = new HashSet<>();
        Set<Long> attempted = new HashSet<>();
        try (PowerLoss loss = PowerLoss.watch(directory)) {
            StorageEngine engine = StorageEngine.open(directory, options(Durability.SYNC));
            long edge = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
            for (long member = 0; member < 400; member++) {
                insert(engine, edge, member);
                acknowledged.add(member);
            }
            Kind kind = suffix.equals(".dir") ? Kind.MAPPED_FORCE : Kind.FORCE;
            loss.failOn(once(kind, suffix));
            assertFalse(attempt(engine::checkpoint));
            assertFalse(attempt(engine::checkpoint), "a checkpoint was accepted after a failed sync");
            assertEquals(acknowledged, members(engine, edge));
            for (long member = 1_000; member < 1_010; member++) {
                long next = member;
                attempted.add(next);
                assertFalse(attempt(() -> insert(engine, edge, next)), "a write was accepted after a failed sync");
            }
            attempted.addAll(acknowledged);
            assertSurvives(loss, engine, edge, acknowledged, attempted, 7);
        }
    }

    @Test
    void theDatabaseOpensAfterALogSyncFailedAndWritersKeptTrying() {
        Set<Long> attempted = new HashSet<>();
        try (PowerLoss loss = PowerLoss.watch(directory)) {
            StorageEngine engine = StorageEngine.open(directory, options(Durability.ASYNC).withWalSegmentBytes(8 * 1024));
            long edge = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
            engine.checkpoint();
            for (long member = 0; member < 20; member++) {
                attempted.add(member);
                insert(engine, edge, member);
            }
            loss.failOn(once(Kind.FORCE, ".wal"));
            assertFalse(attempt(engine::checkpoint));
            int segments = engine.stats().walSegments();
            for (long member = 100; member < 20_000 && engine.stats().walSegments() < segments + 2; member++) {
                long next = member;
                attempted.add(next);
                if (!attempt(() -> insert(engine, edge, next))) {
                    break;
                }
            }
            assertSurvives(loss, engine, edge, Set.of(), attempted, 11);
        }
    }

    @ParameterizedTest
    @EnumSource(Durability.class)
    void aFullDiskFailsOneCommitAndTheNextSucceedsOnceThereIsRoom(Durability durability) {
        Set<Long> acknowledged = new HashSet<>();
        try (PowerLoss loss = PowerLoss.watch(directory)) {
            StorageEngine engine = StorageEngine.open(directory, options(durability));
            long edge = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
            for (long member = 0; member < 30; member++) {
                long next = member;
                if (member % 3 == 0) {
                    loss.failOn(once(Kind.WRITE, ".wal"));
                    assertThrows(HStoreException.class, () -> insert(engine, edge, next));
                    loss.failOn(_ -> false);
                } else {
                    insert(engine, edge, next);
                    acknowledged.add(next);
                }
            }
            assertEquals(acknowledged, members(engine, edge));
            engine.close();
            try (StorageEngine reopened = StorageEngine.open(directory, options(durability))) {
                assertEquals(acknowledged, members(reopened, edge));
                reopened.verifyReferences();
            }
        }
    }

    @Test
    void closingAfterAFailureReportsItAndReleasesTheDirectory() {
        try (PowerLoss loss = PowerLoss.watch(directory)) {
            StorageEngine engine = StorageEngine.open(directory, options(Durability.SYNC));
            long edge = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
            loss.failOn(once(Kind.FORCE, ".wal"));
            assertThrows(HStoreException.class, () -> insert(engine, edge, 1));
            assertThrows(HStoreException.class, engine::close);
            try (StorageEngine reopened = StorageEngine.open(directory, options(Durability.SYNC))) {
                reopened.verifyReferences();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = Kind.class, names = {"WRITE", "FORCE", "MAPPED_FORCE"})
    void anyOneFailureFollowedByAPowerCutKeepsEveryAcknowledgedCommit(Kind kind, @TempDir Path root) {
        for (int position = 0; position < 160; position += kind == Kind.WRITE ? 13 : 5) {
            directory = root.resolve(kind + "-" + position);
            Set<Long> acknowledged = new HashSet<>();
            Set<Long> attempted = new HashSet<>();
            try (PowerLoss loss = PowerLoss.watch(directory)) {
                StorageEngine engine = StorageEngine.open(directory, options(Durability.SYNC));
                long edge = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
                int failing = position;
                AtomicInteger seen = new AtomicInteger();
                loss.failOn(event -> event.kind() == kind && seen.getAndIncrement() == failing);
                for (long step = 0; step < STEPS; step++) {
                    long base = step * 10;
                    for (long member = base; member < base + 8; member++) {
                        attempted.add(member);
                    }
                    if (attempt(() -> engine.write(txn -> {
                        for (long member = base; member < base + 8; member++) {
                            txn.insert(edge, member);
                        }
                        return null;
                    }))) {
                        for (long member = base; member < base + 8; member++) {
                            acknowledged.add(member);
                        }
                    }
                    if (step % 6 == 5) {
                        attempt(engine::checkpoint);
                    }
                }
                assertSurvives(loss, engine, edge, acknowledged, attempted, position);
            } catch (AssertionError | RuntimeException failure) {
                throw new AssertionError("after a failed " + kind + " number " + position, failure);
            }
        }
    }
}
