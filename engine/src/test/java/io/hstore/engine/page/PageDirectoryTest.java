// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine.page;

import io.hstore.engine.HStoreException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PageDirectoryTest {

    @TempDir
    Path directory;

    private final FileHandle.Channels original = FileHandle.channels;

    @AfterEach
    void restoreChannels() {
        FileHandle.channels = original;
    }

    @Test
    void anInterruptedThreadGrowsTheDirectoryWithoutClosingIt() throws Exception {
        long far = 3L << 20;
        boolean[] keptInterrupt = new boolean[1];
        try (PageDirectory pages = PageDirectory.open(directory.resolve(PageDirectory.FILE))) {
            Thread grower = Thread.ofPlatform().start(() -> {
                Thread.currentThread().interrupt();
                pages.put(far, 42);
                keptInterrupt[0] = Thread.currentThread().isInterrupted();
            });
            grower.join();
            pages.put(far * 2, 43);
            assertTrue(keptInterrupt[0]);
            assertEquals(42, pages.get(far));
            assertEquals(43, pages.get(far * 2));
        }
    }

    @Test
    void addressesAndTheNextNumberSurviveReopenAcrossChunks() {
        Path file = directory.resolve(PageDirectory.FILE);
        int count = 1_500_000;
        try (PageDirectory pages = PageDirectory.open(file)) {
            for (long expected = 1; expected <= count; expected++) {
                long index = pages.allocate();
                assertEquals(expected, index);
                pages.put(index, address(index));
            }
            pages.force();
        }
        try (PageDirectory reopened = PageDirectory.open(file)) {
            assertEquals(count + 1, reopened.next());
            for (long index = 1; index <= count; index++) {
                assertEquals(address(index), reopened.get(index), "entry " + index);
            }
            assertEquals(PageAddress.NONE, reopened.get(count + 1));
            assertEquals(PageAddress.NONE, reopened.get(50_000_000));
        }
    }

    @Test
    void aReservedNumberIsNeverHandedOut() {
        try (PageDirectory pages = PageDirectory.open(directory.resolve(PageDirectory.FILE))) {
            pages.reserve(41);
            assertEquals(42, pages.allocate());
            pages.reserve(7);
            assertEquals(43, pages.allocate());
        }
    }

    @Test
    void anEntryPastALostCounterIsStillCounted() {
        Path file = directory.resolve(PageDirectory.FILE);
        try (PageDirectory pages = PageDirectory.open(file)) {
            pages.allocate();
            pages.put(505, address(505));
            pages.put(1_500_000, address(7));
            pages.force();
        }
        try (PageDirectory pages = PageDirectory.open(file)) {
            assertEquals(1_500_001, pages.next());
            assertEquals(1_500_001, pages.allocate());
        }
    }

    @Test
    void aFileInAnotherFormatIsRefused() throws Exception {
        Path file = directory.resolve(PageDirectory.FILE);
        byte[] header = new byte[64];
        header[0] = 0x2A;
        Files.write(file, header);
        assertThrows(HStoreException.InvalidSchema.class, () -> PageDirectory.open(file));
    }

    @Test
    void aFileWhoseHeaderNeverReachedTheDiskStartsOver() throws Exception {
        Path file = directory.resolve(PageDirectory.FILE);
        Files.write(file, new byte[1 << 20]);
        try (PageDirectory pages = PageDirectory.open(file)) {
            assertEquals(1, pages.allocate());
            pages.force();
        }
        try (PageDirectory pages = PageDirectory.open(file)) {
            assertEquals(2, pages.allocate());
        }
    }

    @Test
    void forcingWritesOnlyTheBlocksThatChanged() {
        AtomicLong written = new AtomicLong();
        AtomicInteger syncs = new AtomicInteger();
        FileHandle.channels = (path, options) -> new ForwardingChannel(FileChannel.open(path, options)) {
            @Override
            public int write(ByteBuffer source, long position) throws IOException {
                int bytes = super.write(source, position);
                written.addAndGet(bytes);
                return bytes;
            }

            @Override
            void sync(boolean metadata) throws IOException {
                syncs.incrementAndGet();
                super.sync(metadata);
            }
        };
        try (PageDirectory pages = PageDirectory.open(directory.resolve(PageDirectory.FILE))) {
            for (long index = 1; index <= 200_000; index++) {
                pages.put(index, address(index));
            }
            pages.force();
            written.set(0);
            syncs.set(0);
            pages.put(150_000, address(7));
            pages.force();
            assertEquals(4096, written.get());
            assertEquals(1, syncs.get());
            pages.force();
            assertEquals(4096, written.get());
            assertEquals(1, syncs.get());
        }
    }

    @Test
    void entriesChangedDuringAForceReachTheFileWithTheNextOne() throws Exception {
        Path file = directory.resolve(PageDirectory.FILE);
        int count = 100_000;
        try (PageDirectory pages = PageDirectory.open(file)) {
            Thread writer = Thread.ofPlatform().start(() -> {
                for (int round = 1; round <= 20; round++) {
                    for (long index = 1; index <= count; index++) {
                        pages.put(index, address(index + round));
                    }
                }
            });
            assertTimeoutPreemptively(Duration.ofMinutes(1), () -> {
                while (writer.isAlive()) {
                    pages.force();
                }
            });
            writer.join();
            pages.force();
        }
        try (PageDirectory pages = PageDirectory.open(file)) {
            for (long index = 1; index <= count; index++) {
                assertEquals(address(index + 20), pages.get(index), "entry " + index);
            }
        }
    }

    @Test
    void everyCombinationOfChangedBlocksInAChunkReachesTheFile() {
        Path file = directory.resolve(PageDirectory.FILE);
        int perBlock = 4096 / Long.BYTES;
        long[][] groups = {{63}, {1, 2, 3, 63}, {62, 63, 64}, {5, 7, 9}, {64, 127}, LongStream.range(1, 128).toArray()};
        for (int group = 0; group < groups.length; group++) {
            int round = group;
            try (PageDirectory pages = PageDirectory.open(file)) {
                Arrays.stream(groups[group]).forEach(block -> pages.put(block * perBlock, address(block + round)));
                assertTimeoutPreemptively(Duration.ofSeconds(20), pages::force);
            }
            try (PageDirectory pages = PageDirectory.open(file)) {
                Arrays.stream(groups[group]).forEach(block -> assertEquals(address(block + round), pages.get(block * perBlock)));
            }
        }
    }

    @Test
    void aFailedSyncIsReportedByEveryLaterForce() {
        AtomicBoolean failing = new AtomicBoolean();
        FileHandle.channels = (path, options) -> new ForwardingChannel(FileChannel.open(path, options)) {
            @Override
            void sync(boolean metadata) throws IOException {
                if (failing.getAndSet(false)) {
                    throw new IOException("injected");
                }
                super.sync(metadata);
            }
        };
        try (PageDirectory pages = PageDirectory.open(directory.resolve(PageDirectory.FILE))) {
            pages.put(1, address(1));
            failing.set(true);
            assertTrue(FileHandle.isSyncFailure(assertThrows(HStoreException.TransientIo.class, pages::force)));
            assertTrue(FileHandle.isSyncFailure(assertThrows(HStoreException.TransientIo.class, pages::force)));
        }
    }

    @Test
    void anEntryClearedByAFailedSyncStaysClearedAfterAnotherOpenAndAPowerCut() {
        Path file = directory.resolve(PageDirectory.FILE);
        try (PowerLoss loss = PowerLoss.watch(directory)) {
            try (PageDirectory pages = PageDirectory.open(file)) {
                pages.reserve(100_000);
                pages.put(100_000, address(1));
                pages.force();
                pages.put(100_000, PageAddress.NONE);
                loss.failOn(event -> event.kind() == PowerLoss.Kind.FORCE);
                assertThrows(HStoreException.TransientIo.class, pages::force);
                loss.failOn(_ -> false);
            }
            try (PageDirectory pages = PageDirectory.open(file)) {
                assertEquals(PageAddress.NONE, pages.get(100_000));
                pages.rewrite();
            }
            loss.restore(PowerLoss.Tear.NOTHING, new Random(1));
        }
        try (PageDirectory pages = PageDirectory.open(file)) {
            assertEquals(PageAddress.NONE, pages.get(100_000));
        }
    }

    static final class SmallMemory {
        public static void main(String[] args) {
            if (args.length > 1) {
                List<FileChannel> opened = new ArrayList<>();
                FileHandle.channels = (path, options) -> {
                    FileChannel channel = FileChannel.open(path, options);
                    opened.add(channel);
                    return channel;
                };
                try {
                    PageDirectory.open(Path.of(args[0]));
                } catch (HStoreException.ResourceLimit expected) {
                    System.out.println("refused, " + opened.stream().filter(FileChannel::isOpen).count() + " of " + opened.size() + " files open");
                }
                return;
            }
            try (PageDirectory pages = PageDirectory.open(Path.of(args[0]))) {
                pages.put(1, 11);
                try {
                    pages.put(1_000_000, 22);
                    System.out.println("grew");
                } catch (HStoreException.ResourceLimit expected) {
                    pages.force();
                    System.out.println("refused, still holds " + pages.get(1));
                }
            }
        }
    }

    private String withDirectMemory(String limit, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:MaxDirectMemorySize=" + limit, "-cp", "target/classes" + File.pathSeparator + "target/test-classes",
                SmallMemory.class.getName(), directory.resolve(PageDirectory.FILE).toString()));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
        return output.strip();
    }

    @Test
    void runningOutOfMemoryForTheTableIsAResourceLimit() throws Exception {
        assertEquals("refused, still holds 11", withDirectMemory("1m"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"100k", "400k"})
    void anOpenWithoutEnoughMemoryClosesTheFile(String limit) throws Exception {
        assertEquals("refused, 0 of 1 files open", withDirectMemory(limit, "open"));
    }

    private static long address(long index) {
        return new PageAddress(1 + (int) (index % 1000), (int) (index % PageAddress.MAX_OFFSET), 1 + (int) (index % 200)).pack();
    }
}
