// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine.page;

import io.hstore.engine.EngineOptions;
import io.hstore.engine.HStoreException;
import io.hstore.engine.StorageEngine;
import io.hstore.engine.topology.EdgeKind;
import io.hstore.engine.topology.Incidence;
import io.hstore.engine.txn.WalMode;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChannelFailureTest {

    @FunctionalInterface
    private interface Sync {
        void before(Path path) throws IOException;
    }

    @TempDir
    Path directory;

    private final FileHandle.Channels original = FileHandle.channels;

    @AfterEach
    void restoreChannels() {
        FileHandle.channels = original;
    }

    private static void onSync(Sync sync) {
        FileHandle.channels = (path, options) -> new ForwardingChannel(FileChannel.open(path, options)) {
            @Override
            void sync(boolean metadata) throws IOException {
                sync.before(path);
                super.sync(metadata);
            }
        };
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private static void write(FilePool.Entry entry) throws IOException {
        entry.write(channel -> channel.write(ByteBuffer.wrap(new byte[]{1}), 0));
    }

    @Test
    void aPoolSyncWaitsForTheSyncAlreadyRunningAndSharesItsFailure() throws Exception {
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        onSync(path -> {
            if (path.endsWith("a") && first.getAndSet(false)) {
                inside.countDown();
                awaitQuietly(release);
                throw new IOException("injected");
            }
        });
        FilePool pool = new FilePool(4);
        write(pool.entry(directory.resolve("a")));
        FutureTask<Void> checkpoint = new FutureTask<>(pool::sync, null);
        FutureTask<Void> commit = new FutureTask<>(pool::sync, null);
        Thread.ofPlatform().start(checkpoint);
        inside.await();
        Thread.ofPlatform().start(commit);
        assertThrows(TimeoutException.class, () -> commit.get(300, TimeUnit.MILLISECONDS));
        release.countDown();
        assertThrows(ExecutionException.class, checkpoint::get);
        assertThrows(ExecutionException.class, commit::get);
    }

    @Test
    void aPoolSyncReportsAFileWhoseEvictionFailedMeanwhile() throws Exception {
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        onSync(path -> {
            if (path.endsWith("a")) {
                inside.countDown();
                awaitQuietly(release);
            } else if (path.endsWith("b")) {
                throw new IOException("injected");
            }
        });
        FilePool pool = new FilePool(2);
        AtomicInteger reported = new AtomicInteger();
        pool.onSyncFailure(_ -> reported.incrementAndGet());
        write(pool.entry(directory.resolve("a")));
        FutureTask<Void> sync = new FutureTask<>(pool::sync, null);
        Thread.ofPlatform().start(sync);
        inside.await();
        write(pool.entry(directory.resolve("b")));
        FilePool.Entry reader = pool.entry(directory.resolve("c"));
        assertThrows(IOException.class, () -> reader.run(channel -> channel.read(ByteBuffer.allocate(1), 0)));
        release.countDown();
        assertThrows(ExecutionException.class, sync::get);
        assertThrows(HStoreException.class, pool::sync);
        assertEquals(1, reported.get());
    }

    @Test
    void closingTheStoreDuringAnEvacuationLeavesPagesWhereTheyWereSynced() throws Exception {
        AtomicInteger copies = new AtomicInteger();
        AtomicReference<Thread> closer = new AtomicReference<>();
        FileHandle.channels = (path, options) -> new ForwardingChannel(FileChannel.open(path, options)) {
            @Override
            public int write(ByteBuffer source, long position) throws IOException {
                if (path.toString().endsWith("00000002.seg") && copies.incrementAndGet() == (1 << 20) / 4096) {
                    closer.get().start();
                    while (closer.get().getState() != Thread.State.WAITING) {
                        Thread.onSpinWait();
                    }
                }
                return super.write(source, position);
            }
        };
        PageStore store = PageStore.open(directory, 4096, 2048, 16, List.of());
        closer.set(Thread.ofPlatform().unstarted(store::close));
        List<Long> pages = filled(store, 1_024);
        store.sync();
        store.sealActive(1);
        assertThrows(HStoreException.TransientIo.class, () -> store.evacuate(1));
        closer.get().join();
        assertTrue(pages.stream().allMatch(page -> store.segmentOf(page) == 1));
    }

    private static List<Long> filled(PageStore store, int count) {
        List<Long> pages = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            long pageId = store.allocate(store.pageSize());
            MemorySegment image = MemorySegment.ofArray(new byte[store.pageSize()]);
            int payload = store.pageSize() - PageHeader.SIZE;
            new PageHeader(PageType.LEAF, 1, 0, pageId, 1, payload, 1, 1, 0, 0, 0, 0).writeTo(ByteCursor.over(image));
            PageHeader.seal(image, payload);
            store.write(pageId, image);
            store.references().store(PageId.indexOf(pageId), 1);
            pages.add(pageId);
        }
        return pages;
    }

    private static AtomicBoolean failingSegmentReads() {
        AtomicBoolean failing = new AtomicBoolean();
        FileHandle.channels = (path, options) -> new ForwardingChannel(FileChannel.open(path, options)) {
            @Override
            public int read(ByteBuffer target, long position) throws IOException {
                if (failing.get() && path.toString().endsWith(".seg")) {
                    throw new IOException("injected");
                }
                return super.read(target, position);
            }
        };
        return failing;
    }

    private static EngineOptions loading(WalMode mode) {
        return EngineOptions.defaults().withPageSize(1024).withPagesPerSegment(256).withWalMode(mode).withNodeCacheBytes(1)
                .withCheckpointWalBytes(Long.MAX_VALUE).withMaintenanceInterval(Duration.ofHours(1));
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

    @Test
    void anOpenThatFailsClosesEveryFileItOpened() {
        AtomicBoolean failing = new AtomicBoolean();
        Set<FileChannel> open = ConcurrentHashMap.newKeySet();
        FileHandle.channels = (path, options) -> {
            FileChannel channel = new ForwardingChannel(FileChannel.open(path, options)) {
                @Override
                public int read(ByteBuffer target, long position) throws IOException {
                    if (failing.get() && path.toString().endsWith(".seg")) {
                        throw new IOException("injected");
                    }
                    return super.read(target, position);
                }
            };
            open.add(channel);
            return channel;
        };
        EngineOptions options = loading(WalMode.PAGE_REFERENCES);
        StorageEngine engine = StorageEngine.open(directory, options);
        long edge = loaded(engine);
        engine.halt();
        failing.set(true);
        assertThrows(HStoreException.TransientIo.class, () -> StorageEngine.open(directory, options));
        assertEquals(0, open.stream().filter(FileChannel::isOpen).count());
        failing.set(false);
        try (StorageEngine recovered = StorageEngine.open(directory, options)) {
            assertEquals(20_000, members(recovered, edge));
        }
    }

    @Test
    void aReadErrorFailsTheReadAndTheEngineCarriesOn() {
        AtomicBoolean failing = failingSegmentReads();
        EngineOptions options = loading(WalMode.PAGE_REFERENCES);
        long edge;
        try (StorageEngine engine = StorageEngine.open(directory, options)) {
            edge = loaded(engine);
        }
        try (StorageEngine engine = StorageEngine.open(directory, options)) {
            failing.set(true);
            assertThrows(HStoreException.TransientIo.class, () -> members(engine, edge));
            assertThrows(HStoreException.TransientIo.class, () -> engine.write(txn -> {
                txn.insert(edge, 5);
                return null;
            }));
            failing.set(false);
            assertEquals(20_000, members(engine, edge));
            engine.write(txn -> {
                txn.insert(edge, 5);
                return null;
            });
            engine.checkpoint();
            engine.verifyReferences();
            assertEquals(20_001, members(engine, edge));
        }
    }

    @ParameterizedTest
    @EnumSource(WalMode.class)
    void aReadErrorDuringRecoveryNeverDropsAConfirmedCommit(WalMode mode) {
        AtomicBoolean failing = failingSegmentReads();
        EngineOptions options = loading(mode);
        StorageEngine engine = StorageEngine.open(directory, options);
        long edge = loaded(engine);
        engine.halt();
        failing.set(true);
        assertThrows(HStoreException.TransientIo.class, () -> {
            try (StorageEngine unreadable = StorageEngine.open(directory, options)) {
                members(unreadable, edge);
            }
        });
        failing.set(false);
        try (StorageEngine recovered = StorageEngine.open(directory, options)) {
            assertEquals(0, recovered.recovery().discardedCommits());
            assertEquals(20_000, members(recovered, edge));
        }
    }

    @Test
    void aReadErrorWhileEvacuatingKeepsTheSegmentAndMovesEachReadablePageOnce() throws IOException {
        AtomicBoolean failing = new AtomicBoolean();
        FileHandle.channels = (path, options) -> new ForwardingChannel(FileChannel.open(path, options)) {
            @Override
            public int read(ByteBuffer target, long position) throws IOException {
                if (failing.get() && path.toString().endsWith("00000001.seg") && position + target.remaining() > 3L << 20) {
                    throw new IOException("injected");
                }
                return super.read(target, position);
            }
        };
        try (PageStore store = PageStore.open(directory, 4096, 2048, 16, List.of())) {
            List<Long> pages = filled(store, 1_024);
            store.sealActive(1);
            failing.set(true);
            String message = assertThrows(HStoreException.CorruptPage.class, () -> store.evacuate(1)).getMessage();
            assertTrue(message.contains("read failed"), message);
            long moved = pages.stream().filter(page -> store.segmentOf(page) != 1).count();
            assertTrue(moved >= 500 && moved < 800, "moved " + moved);
            long written = store.bytesWritten();
            assertThrows(HStoreException.CorruptPage.class, () -> store.evacuate(1));
            assertEquals(written, store.bytesWritten());
            failing.set(false);
            assertTrue(store.evacuate(1).emptied());
            pages.forEach(page -> PageHeader.verify(store.read(page), page));
        }
    }

    @Test
    void aDatabaseNeverMapsAFile() {
        FileHandle.channels = (path, options) -> new ForwardingChannel(FileChannel.open(path, options)) {
            @Override
            public MemorySegment map(MapMode mode, long position, long size, Arena arena) throws IOException {
                throw new IOException(path + " was mapped");
            }
        };
        EngineOptions options = loading(WalMode.PAGE_REFERENCES);
        long edge;
        try (StorageEngine engine = StorageEngine.open(directory, options)) {
            edge = loaded(engine);
        }
        try (StorageEngine engine = StorageEngine.open(directory, options)) {
            assertEquals(20_000, members(engine, edge));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"pages.dir", "pages.ref"})
    void aPageTableCutShortWhileOpenDoesNotStopQueries(String name) throws IOException {
        EngineOptions options = loading(WalMode.PAGE_REFERENCES);
        StorageEngine engine = StorageEngine.open(directory, options);
        long edge = loaded(engine);
        engine.checkpoint();
        try (FileChannel table = FileChannel.open(directory.resolve("data/segments").resolve(name), StandardOpenOption.WRITE)) {
            table.truncate(0);
        }
        assertEquals(20_000, members(engine, edge));
        engine.halt();
    }

    @ParameterizedTest
    @ValueSource(strings = {"pages.dir", "pages.ref"})
    void aPageTableThatCannotBeReadFailsTheOpenAndLeavesTheDataAlone(String name) {
        AtomicBoolean failing = new AtomicBoolean();
        Set<FileChannel> open = ConcurrentHashMap.newKeySet();
        FileHandle.channels = (path, options) -> {
            FileChannel channel = new ForwardingChannel(FileChannel.open(path, options)) {
                @Override
                public int read(ByteBuffer target, long position) throws IOException {
                    if (failing.get() && path.endsWith(name)) {
                        throw new IOException("injected");
                    }
                    return super.read(target, position);
                }
            };
            open.add(channel);
            return channel;
        };
        EngineOptions options = loading(WalMode.PAGE_REFERENCES);
        long edge;
        try (StorageEngine engine = StorageEngine.open(directory, options)) {
            edge = loaded(engine);
        }
        failing.set(true);
        assertThrows(HStoreException.TransientIo.class, () -> StorageEngine.open(directory, options));
        assertEquals(0, open.stream().filter(FileChannel::isOpen).count());
        failing.set(false);
        try (StorageEngine engine = StorageEngine.open(directory, options)) {
            assertEquals(20_000, members(engine, edge));
            engine.verifyReferences();
        }
    }

    @ParameterizedTest
    @CsvSource({"pages.dir,1", "pages.dir,2", "pages.dir,3", "pages.ref,1"})
    void aFullDiskUnderAPageTableFailsTheCheckpointAndTheNextOneSucceeds(String name, int failure) {
        AtomicInteger until = new AtomicInteger(-1);
        FileHandle.channels = (path, options) -> new ForwardingChannel(FileChannel.open(path, options)) {
            @Override
            public int write(ByteBuffer source, long position) throws IOException {
                if (path.endsWith(name) && until.get() > 0 && until.decrementAndGet() == 0) {
                    ByteBuffer half = source.slice(source.position(), source.remaining() / 2);
                    super.write(half, position);
                    throw new IOException("injected: no space left");
                }
                return super.write(source, position);
            }
        };
        EngineOptions options = loading(WalMode.PAGE_REFERENCES).withHistoryLimit(1);
        StorageEngine engine = StorageEngine.open(directory, options);
        long edge = loaded(engine);
        engine.checkpoint();
        engine.write(txn -> {
            LongStream.range(1_000_000, 1_010_000).forEach(member -> txn.remove(edge, member));
            return null;
        });
        until.set(failure);
        boolean failed = false;
        for (int attempt = 0; attempt < 4 && !failed; attempt++) {
            long member = attempt;
            engine.write(txn -> {
                txn.insert(edge, member);
                return null;
            });
            try {
                engine.checkpoint();
            } catch (HStoreException.TransientIo expected) {
                failed = true;
            }
        }
        assertTrue(failed, "no write of " + name + " failed");
        long expected = members(engine, edge) + 1;
        engine.write(txn -> {
            txn.insert(edge, 500);
            return null;
        });
        engine.checkpoint();
        engine.verifyReferences();
        engine.halt();
        try (StorageEngine reopened = StorageEngine.open(directory, options)) {
            assertEquals(expected, members(reopened, edge));
            reopened.verifyReferences();
        }
    }

    @Test
    void readsMakeRoomForEachOtherAfterAFailedSync() throws IOException {
        onSync(path -> {
            if (path.endsWith("bad")) {
                throw new IOException("injected");
            }
        });
        FilePool pool = new FilePool(2);
        write(pool.entry(directory.resolve("bad")));
        assertThrows(HStoreException.class, pool::sync);
        for (int i = 0; i < 6; i++) {
            Path path = Files.write(directory.resolve("clean" + i), new byte[]{1});
            pool.entry(path).run(channel -> channel.read(ByteBuffer.allocate(1), 0));
            pool.entry(path).read(channel -> channel.read(ByteBuffer.allocate(1), 0));
        }
    }

    @Test
    void anInterruptCannotHideAFailedSync() throws IOException {
        AtomicInteger syncs = new AtomicInteger();
        Thread caller = Thread.currentThread();
        onSync(path -> {
            if (path.endsWith("log") && syncs.getAndIncrement() == 0) {
                CountDownLatch interrupted = new CountDownLatch(1);
                Thread.ofPlatform().start(() -> {
                    caller.interrupt();
                    interrupted.countDown();
                });
                while (interrupted.getCount() > 0) {
                    Thread.onSpinWait();
                }
                throw new IOException("injected");
            }
        });
        try (FileHandle file = FileHandle.open(directory.resolve("log"))) {
            assertThrows(IOException.class, () -> file.sync(false));
        }
        assertTrue(Thread.interrupted());
        assertEquals(1, syncs.get());
    }

    @Test
    void aDirectoryThatCannotBeOpenedCountsAsAFailedSync() {
        FileHandle.channels = (path, options) -> {
            if (Files.isDirectory(path)) {
                throw new FileSystemException(path.toString(), null, "Too many open files");
            }
            return FileChannel.open(path, options);
        };
        IOException failure = assertThrows(IOException.class, () -> FileHandle.syncDirectory(directory));
        assertTrue(FileHandle.isSyncFailure(failure));
    }

    @Test
    void aSyncWaitsForAFreeDescriptor() throws IOException {
        AtomicInteger refusals = new AtomicInteger();
        try (FileHandle file = FileHandle.open(directory.resolve("log"))) {
            FileHandle.channels = (path, options) -> {
                if (refusals.getAndIncrement() < 3) {
                    throw new FileSystemException(path.toString(), null, "Too many open files");
                }
                return FileChannel.open(path, options);
            };
            file.sync(false);
        }
        assertEquals(4, refusals.get());
    }

    @Test
    void aDirectorySyncTheFileSystemRejectsIsIgnored() throws IOException {
        onSync(_ -> {
            throw new IOException("Invalid argument");
        });
        FileHandle.syncDirectory(directory);
    }

    @Test
    void aShortWriteOfTheCatalogIsCompleted() {
        AtomicBoolean armed = new AtomicBoolean();
        AtomicBoolean shortened = new AtomicBoolean();
        FileHandle.channels = (path, options) -> new ForwardingChannel(FileChannel.open(path, options)) {
            @Override
            public int write(ByteBuffer buffer) throws IOException {
                if (!path.toString().endsWith(".cat.tmp") || !armed.getAndSet(false)) {
                    return super.write(buffer);
                }
                shortened.set(true);
                int limit = buffer.limit();
                buffer.limit(buffer.position() + buffer.remaining() / 2);
                int written = super.write(buffer);
                buffer.limit(limit);
                return written;
            }
        };
        EngineOptions options = EngineOptions.defaults().withPageSize(1024).withPagesPerSegment(256).withHistoryLimit(1)
                .withWalSegmentBytes(4096).withCheckpointWalBytes(Long.MAX_VALUE).withMaintenanceInterval(Duration.ofHours(1));
        StorageEngine engine = StorageEngine.open(directory, options);
        for (int branch = 0; branch < 50; branch++) {
            engine.createBranch("b" + branch, 0);
        }
        armed.set(true);
        engine.checkpoint();
        assertTrue(shortened.get());
        assertFalse(armed.get());
        engine.halt();
        try (StorageEngine again = StorageEngine.open(directory, options)) {
            assertEquals(51, again.branches().size());
        }
    }
}
