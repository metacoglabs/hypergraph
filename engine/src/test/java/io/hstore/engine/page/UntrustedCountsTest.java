// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine.page;

import io.hstore.engine.EngineOptions;
import io.hstore.engine.HStoreException;
import io.hstore.engine.StorageEngine;
import io.hstore.engine.topology.EdgeKind;
import io.hstore.engine.topology.Incidence;
import io.hstore.engine.txn.CrashPoint;
import io.hstore.engine.txn.WalMode;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UntrustedCountsTest {

    private static final int NEVER = Integer.MAX_VALUE;

    @TempDir
    Path directory;

    private final FileHandle.Channels original = FileHandle.channels;
    private final AtomicInteger readsLeft = new AtomicInteger(NEVER);
    private final AtomicBoolean countsUnwritable = new AtomicBoolean();
    private final AtomicBoolean refused = new AtomicBoolean();

    @AfterEach
    void restoreChannels() {
        FileHandle.channels = original;
    }

    private static EngineOptions options() {
        return EngineOptions.defaults().withPageSize(1024).withPagesPerSegment(256).withWalMode(WalMode.PAGE_REFERENCES).withNodeCacheBytes(1)
                .withCheckpointWalBytes(Long.MAX_VALUE).withMaintenanceInterval(Duration.ofHours(1)).withHistoryLimit(1);
    }

    private static long loaded(StorageEngine engine) {
        return engine.write(txn -> {
            long edge = txn.createEdge(1, EdgeKind.SET);
            txn.load(edge, LongStream.range(1_000_000, 1_020_000).mapToObj(Incidence::of).toList());
            return edge;
        });
    }

    private static long members(StorageEngine engine, long edge) {
        return engine.read(snapshot -> snapshot.requireEdge(edge).memberIds().count());
    }

    private void breakReadsAndCountWrites() {
        FileHandle.channels = (path, options) -> new ForwardingChannel(FileChannel.open(path, options)) {
            @Override
            public int read(ByteBuffer target, long position) throws IOException {
                if (path.toString().endsWith(".seg") && readsLeft.get() != NEVER && readsLeft.getAndUpdate(left -> Math.max(0, left - 1)) == 0) {
                    throw new IOException("injected: cannot read");
                }
                return super.read(target, position);
            }

            @Override
            public int write(ByteBuffer source, long position) throws IOException {
                if (path.endsWith("pages.ref") && countsUnwritable.get()) {
                    refused.set(true);
                    throw new IOException("injected: no space left");
                }
                return super.write(source, position);
            }
        };
    }

    private void assertIntact(long edge, long expected) {
        for (int open = 0; open < 2; open++) {
            try (StorageEngine engine = StorageEngine.open(directory, options())) {
                for (long member = 0; member < 4; member++) {
                    long next = member;
                    engine.write(txn -> {
                        txn.insert(edge, next);
                        txn.remove(edge, next);
                        return null;
                    });
                    engine.checkpoint();
                }
                engine.compact();
                assertEquals(expected, members(engine, edge));
                engine.verifyReferences();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 5, 8, 12, 20})
    void countsLeftHalfDoneAreRebuiltAfterACrashEvenIfMarkingThemFailed(int reads) {
        breakReadsAndCountWrites();
        AtomicBoolean arm = new AtomicBoolean();
        AtomicBoolean crash = new AtomicBoolean();
        StorageEngine engine = StorageEngine.open(directory, options().withFaults(point -> {
            if (point == CrashPoint.CHECKPOINT_PAGES && arm.getAndSet(false)) {
                readsLeft.set(reads);
                countsUnwritable.set(true);
            }
            if (point == CrashPoint.CHECKPOINT_JOURNAL && crash.get()) {
                throw new CrashPoint.SimulatedCrash(point);
            }
        }));
        long edge = loaded(engine);
        engine.checkpoint();
        engine.checkpoint();
        engine.write(txn -> {
            LongStream.range(1_004_000, 1_004_300).forEach(member -> txn.remove(edge, member));
            return null;
        });
        arm.set(true);
        assertThrows(HStoreException.TransientIo.class, engine::checkpoint);
        assertTrue(refused.get());
        readsLeft.set(NEVER);
        countsUnwritable.set(false);
        crash.set(true);
        assertThrows(CrashPoint.SimulatedCrash.class, engine::checkpoint);
        engine.halt();
        assertIntact(edge, 19_700);
    }

    @Test
    void noCheckpointIsPublishedWhileUntrustedCountsCannotBeMarked() {
        breakReadsAndCountWrites();
        AtomicBoolean arm = new AtomicBoolean();
        StorageEngine engine = StorageEngine.open(directory, options().withFaults(point -> {
            if (point == CrashPoint.CHECKPOINT_PAGES && arm.getAndSet(false)) {
                readsLeft.set(3);
                countsUnwritable.set(true);
            }
        }));
        long edge = loaded(engine);
        engine.checkpoint();
        engine.write(txn -> {
            LongStream.range(1_004_000, 1_004_300).forEach(member -> txn.remove(edge, member));
            return null;
        });
        arm.set(true);
        for (int attempt = 0; attempt < 3; attempt++) {
            assertThrows(HStoreException.TransientIo.class, engine::checkpoint);
            readsLeft.set(NEVER);
        }
        engine.halt();
        countsUnwritable.set(false);
        assertIntact(edge, 19_700);
    }

    @ParameterizedTest
    @ValueSource(strings = {"pages.dir", "pages.ref.journal"})
    void aMissingCountFileIsRebuiltEvenIfTheFirstOpenFails(String failing) throws IOException {
        long edge;
        try (StorageEngine engine = StorageEngine.open(directory, options())) {
            edge = loaded(engine);
        }
        Files.delete(directory.resolve("data/segments/pages.ref"));
        AtomicBoolean once = new AtomicBoolean(true);
        FileHandle.channels = (path, options) -> new ForwardingChannel(FileChannel.open(path, options)) {
            @Override
            public int write(ByteBuffer source, long position) throws IOException {
                fail();
                return super.write(source, position);
            }

            @Override
            public FileChannel truncate(long size) throws IOException {
                fail();
                return super.truncate(size);
            }

            private void fail() throws IOException {
                if (path.endsWith(failing) && once.getAndSet(false)) {
                    throw new IOException("injected");
                }
            }
        };
        assertThrows(HStoreException.TransientIo.class, () -> StorageEngine.open(directory, options()));
        assertIntact(edge, 20_000);
    }
}
