// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine;

import io.hstore.engine.topology.EdgeKind;
import io.hstore.engine.topology.Incidence;
import io.hstore.engine.txn.Durability;
import io.hstore.engine.txn.Snapshot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PageNumberReuseTest {

    @TempDir
    Path directory;

    static EngineOptions options() {
        return EngineTest.small().withPagesPerSegment(64).withHistoryLimit(2).withCheckpointWalBytes(Long.MAX_VALUE);
    }

    private static final List<Incidence> SPREAD = LongStream.range(0, 20_000).mapToObj(i -> Incidence.of(i * 1_000_003L)).toList();

    static EngineOptions unsynced() {
        return options().withDurability(Durability.ASYNC);
    }

    private long nextNumber() {
        try (FileChannel channel = FileChannel.open(directory.resolve("data/segments/pages.dir"), StandardOpenOption.READ)) {
            ByteBuffer header = ByteBuffer.allocate(Long.BYTES).order(ByteOrder.LITTLE_ENDIAN);
            channel.read(header, 8);
            return header.flip().getLong();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static long loaded(StorageEngine engine, TreeSet<Long> model) {
        long edge = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
        LongStream.range(0, 4_000).forEach(model::add);
        engine.write(txn -> {
            model.forEach(member -> txn.insert(edge, member));
            return null;
        });
        engine.checkpoint();
        return edge;
    }

    static void rewrite(StorageEngine engine, long edge, TreeSet<Long> model, Random random) {
        TreeSet<Long> flipped = new TreeSet<>();
        random.longs(200, 0, 8_000).forEach(flipped::add);
        flip(engine, edge, model, flipped);
    }

    static void flip(StorageEngine engine, long edge, TreeSet<Long> model, TreeSet<Long> flipped) {
        engine.write(txn -> {
            flipped.forEach(member -> {
                if (model.contains(member)) {
                    txn.remove(edge, member);
                } else {
                    txn.insert(edge, member);
                }
            });
            return null;
        });
        flipInModel(model, flipped);
    }

    static void flipInModel(TreeSet<Long> model, TreeSet<Long> flipped) {
        flipped.forEach(member -> {
            if (!model.remove(member)) {
                model.add(member);
            }
        });
    }

    static void assertMembers(StorageEngine engine, long edge, TreeSet<Long> model) {
        assertEquals(List.copyOf(model), engine.read(snapshot -> snapshot.requireEdge(edge).stream().map(Incidence::member).toList()));
    }

    @Test
    void rewritingTheSameDataDoesNotUseUpPageNumbers() {
        TreeSet<Long> model = new TreeSet<>();
        Random random = new Random(7);
        try (StorageEngine engine = StorageEngine.open(directory, unsynced())) {
            long edge = loaded(engine, model);
            for (int round = 0; round < 10; round++) {
                rewrite(engine, edge, model, random);
                engine.checkpoint();
            }
            long settled = nextNumber();
            for (int round = 0; round < 60; round++) {
                rewrite(engine, edge, model, random);
                engine.checkpoint();
                assertMembers(engine, edge, model);
                if (round % 20 == 0) {
                    engine.compact();
                    engine.verifyReferences();
                }
            }
            assertTrue(nextNumber() <= settled + settled / 2, "page numbers grew from " + settled + " to " + nextNumber());
            engine.verifyReferences();
        }
    }

    @Test
    void numbersFreedBeforeARestartAreUsedAfterIt() {
        TreeSet<Long> model = new TreeSet<>();
        Random random = new Random(11);
        long edge;
        try (StorageEngine engine = StorageEngine.open(directory, unsynced())) {
            edge = loaded(engine, model);
        }
        long settled = 0;
        for (int round = 0; round < 25; round++) {
            try (StorageEngine engine = StorageEngine.open(directory, unsynced())) {
                assertMembers(engine, edge, model);
                rewrite(engine, edge, model, random);
                engine.verifyReferences();
            }
            if (round == 5) {
                settled = nextNumber();
            }
        }
        assertTrue(nextNumber() <= settled + settled / 2, "page numbers grew from " + settled + " to " + nextNumber());
    }

    @Test
    void aReaderKeepsItsPagesWhileNumbersAreReusedAroundIt() {
        TreeSet<Long> model = new TreeSet<>();
        Random random = new Random(13);
        try (StorageEngine engine = StorageEngine.open(directory, unsynced().withNodeCacheBytes(64 << 10))) {
            long edge = loaded(engine, model);
            for (int round = 0; round < 10; round++) {
                rewrite(engine, edge, model, random);
                engine.checkpoint();
            }
            List<Long> expected = List.copyOf(model);
            try (Snapshot reader = engine.snapshot()) {
                for (int round = 0; round < 25; round++) {
                    rewrite(engine, edge, model, random);
                    engine.checkpoint();
                    assertEquals(expected, reader.requireEdge(edge).stream().map(Incidence::member).toList());
                }
            }
            assertMembers(engine, edge, model);
            engine.verifyReferences();
        }
    }

    @Test
    void concurrentReadersNeverSeeAnotherPageUnderAReusedNumber() throws Exception {
        TreeSet<Long> model = new TreeSet<>();
        Random random = new Random(17);
        AtomicBoolean done = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try (StorageEngine engine = StorageEngine.open(directory, unsynced())) {
            long edge = loaded(engine, model);
            List<Thread> readers = LongStream.range(0, 4).mapToObj(_ -> Thread.ofPlatform().start(() -> {
                try {
                    while (!done.get()) {
                        try (Snapshot snapshot = engine.snapshot()) {
                            long size = snapshot.requireEdge(edge).size();
                            assertEquals(size, snapshot.requireEdge(edge).stream().map(Incidence::member).distinct().count());
                        }
                    }
                } catch (Throwable thrown) {
                    failure.compareAndSet(null, thrown);
                }
            })).toList();
            for (int round = 0; round < 60; round++) {
                rewrite(engine, edge, model, random);
                engine.checkpoint();
            }
            done.set(true);
            for (Thread reader : readers) {
                reader.join();
            }
            assertNull(failure.get(), () -> "a reader failed: " + failure.get());
            assertMembers(engine, edge, model);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anAbortedLoadGivesItsNumbersBack(boolean reopen) {
        StorageEngine engine = StorageEngine.open(directory, unsynced());
        try {
            long edge = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
            long other = engine.write(txn -> txn.createEdge(EngineTest.EDGE, EdgeKind.SET));
            long settled = 0;
            for (int round = 0; round < 30; round++) {
                try (var abandoned = engine.begin()) {
                    abandoned.load(edge, SPREAD);
                }
                for (int i = 0; i < 4; i++) {
                    boolean add = i % 2 == 0;
                    engine.write(txn -> {
                        if (add) {
                            txn.insert(other, 1);
                        } else {
                            txn.remove(other, 1);
                        }
                        return null;
                    });
                }
                engine.checkpoint();
                engine.checkpoint();
                if (reopen) {
                    engine.close();
                    engine = StorageEngine.open(directory, unsynced());
                }
                if (round == 5) {
                    settled = nextNumber();
                    assertTrue(settled > 40, "the loads should have spilled pages, but used only " + settled + " numbers");
                }
            }
            engine.verifyReferences();
            assertTrue(nextNumber() <= settled + settled / 2, "page numbers grew from " + settled + " to " + nextNumber());
        } finally {
            engine.close();
        }
    }
}
