// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine.page;

import io.hstore.engine.EngineOptions;
import io.hstore.engine.HStoreException;
import io.hstore.engine.StorageEngine;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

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
