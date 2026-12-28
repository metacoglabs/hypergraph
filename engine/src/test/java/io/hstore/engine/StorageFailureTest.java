// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine;

import io.hstore.engine.page.PowerLoss;
import io.hstore.engine.page.PowerLoss.Kind;
import io.hstore.engine.page.PowerLoss.Tear;
import io.hstore.engine.topology.EdgeKind;
import io.hstore.engine.topology.Incidence;
import io.hstore.engine.txn.CrashPoint;
import io.hstore.engine.txn.Durability;
import io.hstore.engine.txn.Transaction;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.OptionalLong;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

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

    @ParameterizedTest
    @ValueSource(strings = {".seg", ".feed", ".wal"})
    void aRestartAfterAFailedSyncRewritesWhatTheDiskMayHaveDropped(String suffix) {
        try (PowerLoss loss = PowerLoss.watch(directory)) {
            StorageEngine engine = StorageEngine.open(directory, options(Durability.SYNC));
            long small = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
            long large = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
            engine.checkpoint();
            for (long member = 0; member < 20; member++) {
                insert(engine, small, member);
            }
            loss.failOn(once(Kind.FORCE, suffix));
            StorageEngine failing = engine;
            boolean loaded = attempt(() -> failing.write(txn -> {
                txn.load(large, LongStream.range(0, 20_000).mapToObj(member -> Incidence.of(member * 7)).toList());
                return null;
            }));
            assertFalse(attempt(engine::checkpoint));
            loss.failOn(_ -> false);
            engine.halt();

            engine = StorageEngine.open(directory, options(Durability.SYNC));
            Set<Long> restarted = members(engine, large);
            assertTrue(!loaded || restarted.size() == 20_000);
            for (long member = 100; member < 110; member++) {
                insert(engine, small, member);
            }
            long events = engine.feed().replay(0).count();
            loss.powerOff();
            engine.halt();
            loss.restore(Tear.NOTHING, new Random(3));
            try (StorageEngine recovered = StorageEngine.open(directory, options(Durability.SYNC))) {
                assertEquals(30, members(recovered, small).size());
                assertEquals(restarted, members(recovered, large));
                assertEquals(events, recovered.feed().replay(0).count());
                recovered.verifyReferences();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"wal/segments", "feed", "data/segments", "catalog", "generations"})
    void aFailedDirectorySyncStopsWritesToo(String name) {
        Set<Long> acknowledged = new HashSet<>();
        Set<Long> attempted = new HashSet<>();
        try (PowerLoss loss = PowerLoss.watch(directory)) {
            StorageEngine engine = StorageEngine.open(directory, options(Durability.SYNC).withPagesPerSegment(64).withWalSegmentBytes(4096));
            long edge = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
            AtomicInteger failures = new AtomicInteger();
            loss.failOn(event -> event.kind() == Kind.DIRECTORY_FORCE && event.file().endsWith(name) && failures.getAndIncrement() == 0);
            for (long member = 0; member < 2_000 && failures.get() == 0; member++) {
                long next = member;
                attempted.add(next);
                if (attempt(() -> insert(engine, edge, next))) {
                    acknowledged.add(next);
                }
                if (member % 50 == 49) {
                    attempt(engine::checkpoint);
                }
            }
            assertEquals(1, failures.get());
            attempted.add(5_000L);
            assertFalse(attempt(() -> insert(engine, edge, 5_000)), "a write was accepted after a failed directory sync");
            assertSurvives(loss, engine, edge, acknowledged, attempted, 5);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"wal/segments", "feed"})
    void aRestartSyncsDirectoriesAnEarlierProcessCouldNot(String name) {
        EngineOptions options = options(Durability.SYNC).withWalSegmentBytes(4096);
        try (PowerLoss loss = PowerLoss.watch(directory)) {
            StorageEngine engine = StorageEngine.open(directory, options);
            long edge = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
            AtomicInteger failures = new AtomicInteger();
            loss.failOn(event -> event.kind() == Kind.DIRECTORY_FORCE && event.file().endsWith(name) && failures.getAndIncrement() == 0);
            for (long member = 0; member < 2_000 && failures.get() == 0; member++) {
                long next = member;
                attempt(() -> insert(engine, edge, next));
            }
            assertEquals(1, failures.get());
            engine.halt();
            StorageEngine restarted = StorageEngine.open(directory, options);
            for (long member = 10_000; member < 10_005; member++) {
                insert(restarted, edge, member);
            }
            Set<Long> acknowledged = members(restarted, edge);
            long events = restarted.feed().replay(0).count();
            loss.powerOff();
            restarted.halt();
            loss.restore(Tear.NOTHING, new Random(1));
            try (StorageEngine recovered = StorageEngine.open(directory, options)) {
                assertEquals(acknowledged, members(recovered, edge));
                assertEquals(events, recovered.feed().replay(0).count());
            }
        }
    }

    @Test
    void aRestartPublishesTheManifestAgainBeforeItReleasesPages() throws IOException {
        EngineOptions options = options(Durability.SYNC).withHistoryLimit(1);
        Path manifest = directory.resolve("catalog").resolve("manifest");
        AtomicInteger published = new AtomicInteger();
        try (PowerLoss loss = PowerLoss.watch(directory)) {
            StorageEngine engine = StorageEngine.open(directory, options);
            long edge = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
            for (long member = 0; member < 300; member++) {
                insert(engine, edge, member);
            }
            engine.checkpoint();
            for (long member = 300; member < 600; member++) {
                insert(engine, edge, member);
            }
            engine.checkpointAt(OptionalLong.of(Long.MAX_VALUE));
            loss.failOn(event -> event.kind() == Kind.DIRECTORY_FORCE && event.file().endsWith("catalog"));
            assertFalse(attempt(engine::checkpoint));
            loss.failOn(_ -> false);
            engine.halt();
            Path journal = directory.resolve("data").resolve("segments").resolve("pages.ref.journal");
            assertTrue(Files.size(journal) > 0);
            loss.crashOn(event -> {
                if (event.kind() == Kind.DIRECTORY_FORCE && event.file().equals(PowerLoss.key(manifest.getParent()))) {
                    published.incrementAndGet();
                }
                return event.kind() == Kind.TRUNCATE && event.file().endsWith("pages.ref.journal");
            });
            assertThrows(PowerLoss.Cut.class, () -> StorageEngine.open(directory, options));
            assertTrue(published.get() > 0, "pages were released before the manifest was synced");
        }
    }

    @Test
    void aCheckpointDuringPublicationKeepsTheFeedEvent() {
        AtomicReference<StorageEngine> running = new AtomicReference<>();
        AtomicBoolean armed = new AtomicBoolean();
        EngineOptions options = options(Durability.SYNC).withFaults(point -> {
            if (point == CrashPoint.FEED_APPEND && armed.getAndSet(false)) {
                Thread checkpoint = Thread.ofPlatform().start(() -> attempt(running.get()::checkpoint));
                try {
                    checkpoint.join(1_000);
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                throw HStoreException.io("injected", new IOException("injected"));
            }
        });
        StorageEngine engine = StorageEngine.open(directory, options);
        running.set(engine);
        long edge = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
        insert(engine, edge, 1);
        long before = engine.feed().lastGeneration();
        armed.set(true);
        assertFalse(attempt(() -> insert(engine, edge, 2)));
        engine.halt();
        try (StorageEngine recovered = StorageEngine.open(directory, options)) {
            assertEquals(Set.of(1L, 2L), members(recovered, edge));
            assertEquals(before + 1, recovered.feed().lastGeneration());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {20, 400})
    void aTransactionClosedAfterItsEngineLeavesTheNextOneAlone(int commits) {
        EngineOptions options = options(Durability.SYNC).withPagesPerSegment(4096).withWalSegmentBytes(32 * 1024);
        StorageEngine first = StorageEngine.open(directory, options);
        long edge = first.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
        Transaction open = first.begin();
        long large = open.createEdge(EngineTest.EDGE, EdgeKind.SET);
        open.load(large, LongStream.range(0, 60_000).mapToObj(member -> Incidence.of(1_000_000 + member)).toList());
        first.close();
        StorageEngine second = StorageEngine.open(directory, options);
        attempt(open::close);
        for (long member = 0; member < commits; member++) {
            insert(second, edge, member);
        }
        second.halt();
        try (StorageEngine third = StorageEngine.open(directory, options)) {
            assertEquals(commits, members(third, edge).size());
        }
    }

    @Test
    void anErrorWhileANewLogFileIsSyncedStopsWrites() {
        AtomicInteger errors = new AtomicInteger();
        try (PowerLoss loss = PowerLoss.watch(directory)) {
            StorageEngine engine = StorageEngine.open(directory, options(Durability.SYNC).withWalSegmentBytes(4096));
            long edge = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
            loss.failOn(event -> {
                if (event.kind() == Kind.DIRECTORY_FORCE && errors.getAndIncrement() == 0) {
                    throw new OutOfMemoryError("injected");
                }
                return false;
            });
            assertThrows(OutOfMemoryError.class, () -> {
                for (long member = 0; member < 2_000; member++) {
                    insert(engine, edge, member);
                }
            });
            assertFalse(attempt(() -> insert(engine, edge, 5_000)));
            engine.halt();
        }
    }

    @Test
    void aLogThatStartsAfterTheReadableCheckpointIsReportedAsDamage() throws IOException {
        EngineOptions options = options(Durability.SYNC).withWalSegmentBytes(4096);
        try (StorageEngine engine = StorageEngine.open(directory, options)) {
            long edge = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
            for (long member = 0; member < 600; member++) {
                insert(engine, edge, member);
                if (member % 200 == 199) {
                    engine.checkpoint();
                }
            }
        }
        Path catalog = directory.resolve("catalog");
        Path image = catalog.resolve("generations").resolve(Files.readString(catalog.resolve("manifest")).trim());
        byte[] bytes = Files.readAllBytes(image);
        bytes[bytes.length - 1] ^= 1;
        Files.write(image, bytes);
        assertThrows(HStoreException.CorruptLog.class, () -> StorageEngine.open(directory, options));
        assertThrows(HStoreException.CorruptLog.class, () -> StorageEngine.open(directory, options));
    }

    @Test
    void everyDirectoryCreatedForADatabaseIsSynced() {
        Path nested = directory.resolve("a").resolve("b").resolve("db");
        Set<Path> synced = new HashSet<>();
        try (PowerLoss loss = PowerLoss.watch(directory)) {
            loss.failOn(event -> {
                if (event.kind() == Kind.DIRECTORY_FORCE) {
                    synced.add(event.file());
                }
                return false;
            });
            StorageEngine.open(nested, options(Durability.SYNC)).close();
        }
        for (Path path = nested; path.startsWith(directory); path = path.getParent()) {
            assertTrue(synced.contains(PowerLoss.key(path)), path + " was never synced");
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
