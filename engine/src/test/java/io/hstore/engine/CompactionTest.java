// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine;

import io.hstore.engine.maintenance.Compactor;
import io.hstore.engine.page.PageAddress;
import io.hstore.engine.page.PageHeader;
import io.hstore.engine.page.PageId;
import io.hstore.engine.page.SegmentInfo;
import io.hstore.engine.page.SegmentState;
import io.hstore.engine.topology.EdgeKind;
import io.hstore.engine.topology.Incidence;
import io.hstore.engine.txn.CrashPoint;
import io.hstore.engine.txn.Snapshot;
import io.hstore.engine.txn.Transaction;
import io.hstore.engine.txn.WalMode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CompactionTest {

    private static final int ROUNDS = 60;

    @TempDir
    Path directory;

    private static EngineOptions options() {
        return EngineTest.small().withPagesPerSegment(64).withHistoryLimit(2).withCheckpointWalBytes(Long.MAX_VALUE)
                .withMaintenanceInterval(Duration.ofHours(1));
    }

    @Test
    void compactionMovesPagesWithoutWritingAGeneration() {
        try (StorageEngine engine = StorageEngine.open(directory, options())) {
            long edge = churn(engine);
            long generation = engine.stats().generation();
            Set<Integer> before = segmentIds(engine);
            Compactor.Report report = engine.compact();
            assertFalse(report.compacted().isEmpty());
            assertEquals(generation, engine.stats().generation(), "compaction must not commit");
            Set<Integer> after = segmentIds(engine);
            report.compacted().forEach(victim -> assertFalse(after.contains(victim), "segment " + victim + " still exists"));
            assertTrue(after.size() < before.size(), "segments " + before + " -> " + after);
            assertEquals(expected(), members(engine, edge));
        }
        try (StorageEngine engine = StorageEngine.open(directory, options())) {
            assertTrue(engine.liveness().keySet().stream().allMatch(segmentIds(engine)::contains));
            assertEquals(expected(), members(engine, onlyEdge(engine)));
            engine.verifyReferences();
        }
    }

    @Test
    void retainedHistoryStaysReadableOnceItsSegmentsAreDeleted() {
        EngineOptions options = options().withHistoryLimit(20).withCompactionLiveRatio(0.75);
        List<Long> written = Stream.iterate(500_000L, i -> i + 1).limit(2_000).toList();
        long large;
        long edge;
        long earlier;
        try (StorageEngine engine = StorageEngine.open(directory, options)) {
            large = engine.write(txn -> {
                long created = txn.createEdge(EngineTest.EDGE, EdgeKind.SET);
                written.forEach(member -> txn.insert(created, member));
                return created;
            });
            engine.checkpoint();
            Set<Integer> early = segmentIds(engine);
            edge = churn(engine);
            earlier = engine.stats().generation() - 10;
            Compactor.Report report = engine.compact();
            assertTrue(report.compacted().stream().anyMatch(early::contains), "no early segment was compacted: " + report.compacted());
            report.compacted().forEach(victim -> assertFalse(segmentIds(engine).contains(victim)));
            try (Snapshot old = engine.snapshotAt(earlier, 0)) {
                assertEquals(written, old.requireEdge(large).stream().map(Incidence::member).toList());
                assertEquals(afterRound(ROUNDS - 11), old.requireEdge(edge).stream().map(Incidence::member).toList());
            }
        }
        try (StorageEngine engine = StorageEngine.open(directory, options)) {
            assertEquals(written, engine.read(snapshot -> snapshot.requireEdge(large).stream().map(Incidence::member).toList()));
            assertEquals(afterRound(ROUNDS - 1), engine.read(snapshot -> snapshot.requireEdge(edge).stream().map(Incidence::member).toList()));
        }
    }

    @Test
    void aReaderFromBeforeTheMoveKeepsTheOldSegmentAround() {
        try (StorageEngine engine = StorageEngine.open(directory, options())) {
            long edge = churn(engine);
            Compactor.Report report;
            try (Snapshot reader = engine.snapshot()) {
                report = engine.compact();
                assertFalse(report.compacted().isEmpty());
                for (int victim : report.compacted()) {
                    SegmentInfo info = engine.stats().segments().stream().filter(segment -> segment.id() == victim).findFirst().orElseThrow();
                    assertEquals(SegmentState.RETIRED, info.state());
                }
                assertEquals(expected(), reader.requireEdge(edge).stream().map(Incidence::member).toList());
            }
            engine.compact();
            report.compacted().forEach(victim -> assertFalse(segmentIds(engine).contains(victim)));
        }
        try (StorageEngine engine = StorageEngine.open(directory, options())) {
            assertEquals(expected(), members(engine, onlyEdge(engine)));
            engine.verifyReferences();
        }
    }

    @Test
    void commitsCarryOnWhilePagesMove() throws Exception {
        List<Long> all;
        try (StorageEngine engine = StorageEngine.open(directory, options())) {
            long edge = churn(engine);
            long conflicts = engine.stats().conflicts();
            AtomicBoolean compacting = new AtomicBoolean(true);
            List<Long> written = new ArrayList<>();
            try (ExecutorService writer = Executors.newSingleThreadExecutor()) {
                Future<?> writes = writer.submit(() -> {
                    long next = 1_000_000;
                    while (compacting.get() || written.size() < 50) {
                        long member = next++;
                        engine.write(txn -> {
                            txn.insert(edge, member);
                            return null;
                        });
                        written.add(member);
                    }
                    return null;
                });
                try {
                    for (int i = 0; i < 3; i++) {
                        engine.compact();
                    }
                } finally {
                    compacting.set(false);
                }
                writes.get();
            }
            assertEquals(conflicts, engine.stats().conflicts());
            TreeSet<Long> expected = new TreeSet<>(expected());
            expected.addAll(written);
            all = List.copyOf(expected);
            assertEquals(all, members(engine, edge));
        }
        try (StorageEngine engine = StorageEngine.open(directory, options())) {
            assertEquals(all, members(engine, onlyEdge(engine)));
            engine.verifyReferences();
        }
    }

    @Test
    void aBulkLoadStartedBeforeCompactionStillCommits() {
        EngineOptions options = options().withCompactionLiveRatio(0.99);
        List<Incidence> members = Stream.iterate(2_000_000L, i -> i + 7_919).limit(20_000).map(Incidence::of).toList();
        long target;
        try (StorageEngine engine = StorageEngine.open(directory, options)) {
            long edge = churn(engine);
            target = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
            Transaction early = engine.begin();
            early.load(target, members);
            churn(engine);
            assertFalse(engine.compact().compacted().isEmpty());
            early.commit();
            assertEquals(members, engine.read(snapshot -> snapshot.requireEdge(target).stream().toList()));
            assertEquals(expected(), members(engine, edge));
        }
        try (StorageEngine engine = StorageEngine.open(directory, options)) {
            assertEquals(members, engine.read(snapshot -> snapshot.requireEdge(target).stream().toList()));
            engine.verifyReferences();
        }
    }

    @Test
    void aBulkLoadThatCommitsWhilePagesMoveKeepsItsPages() {
        AtomicReference<Transaction> pending = new AtomicReference<>();
        EngineOptions options = options().withCompactionLiveRatio(0.99).withFaults(point -> {
            Transaction early = point == CrashPoint.COMPACTION_MOVE ? pending.getAndSet(null) : null;
            if (early != null) {
                early.commit();
            }
        });
        List<Incidence> members = Stream.iterate(2_000_000L, i -> i + 7_919).limit(20_000).map(Incidence::of).toList();
        long target;
        long edge;
        try (StorageEngine engine = StorageEngine.open(directory, options)) {
            edge = churn(engine);
            target = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
            Transaction early = engine.begin();
            early.load(target, members);
            churn(engine);
            pending.set(early);
            assertFalse(engine.compact().compacted().isEmpty());
            assertTrue(pending.get() == null, "the load never committed");
            assertEquals(members, engine.read(snapshot -> snapshot.requireEdge(target).stream().toList()));
        }
        try (StorageEngine engine = StorageEngine.open(directory, options())) {
            assertEquals(members, engine.read(snapshot -> snapshot.requireEdge(target).stream().toList()));
            assertEquals(expected(), members(engine, edge));
            engine.verifyReferences();
        }
    }

    static Stream<Arguments> openLoads() {
        return Stream.of(WalMode.values()).flatMap(mode -> Stream.of(Arguments.of(mode, false), Arguments.of(mode, true)));
    }

    @ParameterizedTest
    @MethodSource("openLoads")
    void aLoadOpenDuringCompactionSurvivesACrashOnceCommitted(WalMode mode, boolean segmentsDeleted) throws Exception {
        EngineOptions options = options().withWalMode(mode).withCompactionLiveRatio(0.95)
                .withMaintenanceInterval(segmentsDeleted ? Duration.ofMillis(20) : Duration.ofHours(1));
        List<Incidence> members = Stream.iterate(0L, i -> i + 7).limit(20_000).map(Incidence::of).toList();
        StorageEngine engine = StorageEngine.open(directory, options);
        long target = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
        long abandoned = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
        Transaction load = engine.begin();
        try (Transaction dropped = engine.begin()) {
            dropped.load(abandoned, members);
        }
        load.load(target, members);
        engine.checkpoint();
        Set<Integer> before = segmentIds(engine);
        engine.compact();
        load.commit();
        if (segmentsDeleted) {
            long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
            while (segmentIds(engine).containsAll(before)) {
                assertTrue(System.nanoTime() < deadline, "no segment was deleted");
                Thread.sleep(10);
            }
        }
        engine.halt();
        for (int open = 0; open < 2; open++) {
            try (StorageEngine recovered = StorageEngine.open(directory, options())) {
                assertEquals(0, recovered.recovery().discardedCommits());
                assertEquals(members, recovered.read(snapshot -> snapshot.requireEdge(target).stream().toList()));
                recovered.verifyReferences();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(WalMode.class)
    void aSegmentCreatedAfterAnotherWasDeletedKeepsItsPagesThroughACrash(WalMode mode) {
        EngineOptions options = options().withWalMode(mode).withMaintenanceInterval(Duration.ofHours(1));
        List<Incidence> members = Stream.iterate(0L, i -> i + 7).limit(20_000).map(Incidence::of).toList();
        StorageEngine engine = StorageEngine.open(directory, options);
        long kept = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
        long target = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
        engine.write(txn -> {
            txn.load(kept, members);
            return null;
        });
        engine.checkpoint();
        engine.begin().load(target, members);
        engine.halt();

        engine = StorageEngine.open(directory, options);
        int highest = Collections.max(segmentIds(engine));
        engine.compact();
        assertFalse(segmentIds(engine).contains(highest));
        engine.write(txn -> {
            txn.load(target, members);
            return null;
        });
        engine.halt();

        for (int open = 0; open < 2; open++) {
            try (StorageEngine recovered = StorageEngine.open(directory, options)) {
                assertTrue(recovered.stats().segments().stream().noneMatch(segment -> segment.state() == SegmentState.RETIRED));
                assertEquals(members, recovered.read(snapshot -> snapshot.requireEdge(kept).stream().toList()));
                assertEquals(members, recovered.read(snapshot -> snapshot.requireEdge(target).stream().toList()));
                recovered.verifyReferences();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aDamagedSegmentIsKeptAndReportedWhileTheOthersAreCompacted(boolean onlyPageTypes) throws Exception {
        EngineOptions options = options().withCompactionLiveRatio(0.95);
        int damaged;
        Set<Integer> before;
        try (StorageEngine engine = StorageEngine.open(directory, options)) {
            thinOut(engine, 4);
            before = engine.liveness().keySet();
            damaged = emptiest(engine);
        }
        byte[] bytes = Files.readAllBytes(segmentFile(damaged));
        if (onlyPageTypes) {
            ByteBuffer pages = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            IntStream.range(0, bytes.length / PageId.UNIT_BYTES).map(unit -> unit * PageId.UNIT_BYTES)
                    .filter(at -> pages.getInt(at) == PageHeader.MAGIC).forEach(at -> bytes[at + 5] ^= 0x40);
        } else {
            Arrays.fill(bytes, (byte) 0);
        }
        Files.write(segmentFile(damaged), bytes);
        try (StorageEngine engine = StorageEngine.open(directory, options.withMaintenanceInterval(Duration.ofMillis(20)))) {
            long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while (segmentIds(engine).stream().filter(before::contains).count() > 1) {
                assertTrue(System.nanoTime() < deadline, "background compaction stopped at " + segmentIds(engine) + " of " + before);
                Thread.sleep(10);
            }
            assertThrows(HStoreException.CorruptPage.class, engine::compact);
            assertTrue(segmentIds(engine).contains(damaged));
            assertTrue(Files.exists(segmentFile(damaged)));
        }
    }

    @Test
    void aSegmentCutInsideAPageIsCompactedOnceItIsWhole() throws Exception {
        try (StorageEngine engine = StorageEngine.open(directory, options().withCompactionLiveRatio(0.95).withNodeCacheBytes(1))) {
            long edge = thinOut(engine, 4);
            assertEquals(5 * 401, (long) engine.read(snapshot -> snapshot.requireEdge(edge).stream().count()));
            long inside = Arrays.stream(entries("pages.dir")).filter(address -> address != PageAddress.NONE)
                    .filter(address -> cut(address) > (long) PageAddress.offsetOf(address) * PageId.UNIT_BYTES + PageHeader.SIZE && PageAddress.segmentOf(address) != newest(engine))
                    .findFirst().orElseThrow();
            int victim = PageAddress.segmentOf(inside);
            byte[] bytes = Files.readAllBytes(segmentFile(victim));
            try (FileChannel file = FileChannel.open(segmentFile(victim), StandardOpenOption.WRITE)) {
                file.truncate(cut(inside));
                assertThrows(HStoreException.CorruptPage.class, engine::compact);
                file.write(ByteBuffer.wrap(bytes), 0);
            }
            assertEquals(List.of(victim), engine.compact().compacted().stream().filter(id -> id == victim).toList());
            assertEquals(5 * 401, (long) engine.read(snapshot -> snapshot.requireEdge(edge).stream().count()));
            engine.verifyReferences();
        }
    }

    @Test
    void damageIsReportedAndItsFileKeptAfterAFailedCheckpoint() throws Exception {
        AtomicBoolean armed = new AtomicBoolean();
        Thread test = Thread.currentThread();
        EngineOptions options = options().withHistoryLimit(1).withCompactionLiveRatio(0.95).withMaintenanceInterval(Duration.ofSeconds(1))
                .withFaults(point -> {
            if (point == CrashPoint.CHECKPOINT_CATALOG && Thread.currentThread() == test && armed.compareAndSet(true, false)) {
                throw new IllegalStateException("no space left on device");
            }
        });
        try (StorageEngine engine = StorageEngine.open(directory, options)) {
            thinOut(engine, 1);
            for (int i = 0; i < 3; i++) {
                engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
            }
            armed.set(true);
            assertThrows(IllegalStateException.class, engine::checkpoint);
            int victim = emptiest(engine);
            damageOneCountedPage(victim);
            Thread.sleep(3_000);
            assertThrows(HStoreException.CorruptPage.class, engine::compact);
            assertTrue(Files.exists(segmentFile(victim)));
            engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
            engine.checkpoint();
            assertEquals(directoryBytes(), engine.liveness());
        }
    }

    @Test
    void anIdleDatabaseCompactsAgainAfterAFailedCheckpoint() throws Exception {
        AtomicBoolean armed = new AtomicBoolean();
        Thread test = Thread.currentThread();
        EngineOptions options = options().withHistoryLimit(1).withCompactionLiveRatio(0.95).withMaintenanceInterval(Duration.ofMillis(100))
                .withFaults(point -> {
                    if (point == CrashPoint.CHECKPOINT_CATALOG && Thread.currentThread() == test && armed.compareAndSet(true, false)) {
                        throw new IllegalStateException("no space left on device");
                    }
                });
        try (StorageEngine engine = StorageEngine.open(directory, options)) {
            thinOut(engine, 1);
            for (int i = 0; i < 3; i++) {
                engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
            }
            armed.set(true);
            assertThrows(IllegalStateException.class, engine::checkpoint);
            Set<Integer> before = segmentIds(engine);
            long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while (segmentIds(engine).stream().filter(before::contains).count() > 1) {
                assertTrue(System.nanoTime() < deadline, "still holds " + segmentIds(engine) + " of " + before);
                Thread.sleep(10);
            }
        }
    }

    private static long thinOut(StorageEngine engine, int checkpoints) {
        List<Incidence> members = Stream.iterate(0L, i -> i + 7).limit(20_000).map(Incidence::of).toList();
        long edge = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
        engine.write(txn -> {
            txn.load(edge, members);
            return null;
        });
        engine.checkpoint();
        engine.write(txn -> {
            IntStream.range(0, members.size()).filter(i -> i % 4_000 > 400).forEach(i -> txn.remove(edge, members.get(i).member()));
            return null;
        });
        for (int i = 0; i < checkpoints; i++) {
            engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
            engine.checkpoint();
        }
        return edge;
    }

    private static long cut(long address) {
        long end = (long) (PageAddress.offsetOf(address) + PageAddress.unitsOf(address)) * PageId.UNIT_BYTES;
        long boundary = (end - 1) / 16_384 * 16_384;
        return boundary > (long) PageAddress.offsetOf(address) * PageId.UNIT_BYTES ? boundary : 0;
    }

    private static int newest(StorageEngine engine) {
        return Collections.max(engine.liveness().keySet());
    }

    private static int emptiest(StorageEngine engine) {
        Map<Integer, Long> live = engine.liveness();
        return live.keySet().stream().filter(id -> id != newest(engine)).min(Comparator.comparing(live::get)).orElseThrow();
    }

    private Path segmentFile(int id) {
        return directory.resolve("data/segments/%08x.seg".formatted(id));
    }

    private long[] entries(String name) throws Exception {
        LongBuffer entries = ByteBuffer.wrap(Files.readAllBytes(directory.resolve("data/segments").resolve(name)))
                .order(ByteOrder.LITTLE_ENDIAN).position(64).slice().order(ByteOrder.LITTLE_ENDIAN).asLongBuffer();
        long[] values = new long[entries.remaining()];
        entries.get(values);
        return values;
    }

    private Map<Integer, Long> directoryBytes() throws Exception {
        return Arrays.stream(entries("pages.dir")).filter(address -> address != PageAddress.NONE).boxed()
                .collect(Collectors.groupingBy(PageAddress::segmentOf, TreeMap::new,
                        Collectors.summingLong(address -> (long) PageAddress.unitsOf(address) * PageId.UNIT_BYTES)));
    }

    private void damageOneCountedPage(int segment) throws Exception {
        long[] addresses = entries("pages.dir");
        long[] counts = entries("pages.ref");
        int index = IntStream.range(1, addresses.length)
                .filter(i -> addresses[i] != PageAddress.NONE && PageAddress.segmentOf(addresses[i]) == segment && counts[i] > 0).findFirst().orElseThrow();
        try (FileChannel file = FileChannel.open(segmentFile(segment), StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            long at = (long) PageAddress.offsetOf(addresses[index]) * PageId.UNIT_BYTES + PageHeader.SIZE + 10;
            ByteBuffer one = ByteBuffer.allocate(1);
            file.read(one, at);
            one.put(0, (byte) (one.get(0) ^ 1)).flip();
            file.write(one, at);
        }
    }

    static Stream<Arguments> crashes() {
        return Stream.of(CrashPoint.COMPACTION_MOVE, CrashPoint.COMPACTION_RETIRE)
                .flatMap(point -> Stream.of(Arguments.of(point, false), Arguments.of(point, true)));
    }

    @ParameterizedTest
    @MethodSource("crashes")
    void aCrashDuringCompactionLosesNothing(CrashPoint point, boolean directoryWritesLost) throws Exception {
        AtomicBoolean armed = new AtomicBoolean(false);
        EngineOptions options = options().withFaults(reached -> {
            if (reached == point && armed.compareAndSet(true, false)) {
                throw new CrashPoint.SimulatedCrash(point);
            }
        });
        Path addresses = directory.resolve("data").resolve("segments").resolve("pages.dir");
        long edge;
        try (StorageEngine engine = StorageEngine.open(directory, options)) {
            edge = churn(engine);
        }
        byte[] checkpointed = Files.readAllBytes(addresses);
        StorageEngine engine = StorageEngine.open(directory, options);
        armed.set(true);
        assertThrows(CrashPoint.SimulatedCrash.class, engine::compact);
        engine.halt();
        if (directoryWritesLost) {
            Files.write(addresses, checkpointed);
        }
        try (StorageEngine recovered = StorageEngine.open(directory, options())) {
            assertEquals(expected(), members(recovered, edge));
            recovered.verifyReferences();
            recovered.compact();
            assertEquals(expected(), members(recovered, edge));
        }
        try (StorageEngine reopened = StorageEngine.open(directory, options())) {
            assertEquals(expected(), members(reopened, edge));
            reopened.verifyReferences();
        }
    }

    private static long churn(StorageEngine engine) {
        long edge = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
        churn(engine, edge);
        return edge;
    }

    private static void churn(StorageEngine engine, long edge) {
        for (int round = 0; round < ROUNDS; round++) {
            int base = round * 50;
            engine.write(txn -> {
                for (int i = 0; i < 50; i++) {
                    txn.insert(edge, 10_000 + base + i);
                }
                if (base >= 100) {
                    for (int i = 0; i < 50; i++) {
                        txn.remove(edge, 10_000 + base - 100 + i);
                    }
                }
                return null;
            });
            engine.checkpoint();
        }
    }

    private static List<Long> expected() {
        return afterRound(ROUNDS - 1);
    }

    private static List<Long> afterRound(int round) {
        return Stream.iterate(10_000L + (round - 1) * 50L, i -> i + 1).limit(100).toList();
    }

    private static List<Long> members(StorageEngine engine, long edge) {
        return engine.read(snapshot -> snapshot.requireEdge(edge).stream().map(Incidence::member).toList());
    }

    private static long onlyEdge(StorageEngine engine) {
        return engine.read(snapshot -> snapshot.atomsOfType(0, EngineTest.EDGE).findFirst().orElseThrow());
    }

    private static Set<Integer> segmentIds(StorageEngine engine) {
        return engine.stats().segments().stream().map(SegmentInfo::id).collect(Collectors.toSet());
    }
}
