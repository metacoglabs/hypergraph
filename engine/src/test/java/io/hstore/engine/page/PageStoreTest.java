// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine.page;

import io.hstore.engine.HStoreException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class PageStoreTest {

    private static final int PAGE_SIZE = 4096;
    private static final int PAGES_PER_SEGMENT = 2048;
    private static final int OPEN_FILES = 256;
    private static final Path DESCRIPTORS = Path.of("/dev/fd");
    private static final int PAYLOAD_LENGTH_OFFSET = 24;

    @TempDir
    Path directory;

    @Test
    void pagesReadBackExactlyAsWrittenAcrossSegmentsAndReopens() {
        Random random = new Random(7);
        Map<Long, byte[]> written = new LinkedHashMap<>();
        List<Long> ids = new ArrayList<>();
        List<SegmentInfo> segments;
        try (PageStore store = PageStore.open(directory, PAGE_SIZE, PAGES_PER_SEGMENT, OPEN_FILES, List.of())) {
            for (int i = 0; i < 16_000; i++) {
                byte[] image = image(random, PageHeader.SIZE + random.nextInt(PAGE_SIZE - PageHeader.SIZE + 1));
                long pageId = store.allocate(image.length);
                store.write(pageId, MemorySegment.ofArray(image));
                written.put(pageId, image);
                ids.add(pageId);
                for (int probe = 0; probe < 3; probe++) {
                    long earlier = ids.get(random.nextInt(ids.size()));
                    assertArrayEquals(written.get(earlier), bytes(store.read(earlier)), "page " + PageId.unpack(earlier));
                }
            }
            assertTrue(store.segments().size() > 3, "the test should span several segments");
            written.forEach((pageId, image) -> assertArrayEquals(image, bytes(store.read(pageId))));
            store.checkpoint();
            segments = store.segments();
        }
        try (PageStore reopened = PageStore.open(directory, PAGE_SIZE, PAGES_PER_SEGMENT, OPEN_FILES, segments)) {
            written.forEach((pageId, image) -> assertArrayEquals(image, bytes(reopened.read(pageId))));
        }
    }

    @Test
    void pagesCannotBeChangedThroughWhatReadReturns() {
        try (PageStore store = PageStore.open(directory, PAGE_SIZE, PAGES_PER_SEGMENT, OPEN_FILES, List.of())) {
            long first = write(store, PAGE_SIZE);
            fillPastOneSegment(store);
            long last = write(store, 200);
            for (long pageId : new long[]{first, last}) {
                MemorySegment page = store.read(pageId);
                assertThrows(IllegalArgumentException.class, () -> page.set(ValueLayout.JAVA_BYTE, 0, (byte) 1));
            }
        }
    }

    @Test
    void readingFromAMissingSegmentFailsWithoutCreatingIt() throws Exception {
        List<SegmentInfo> segments;
        long page;
        try (PageStore store = PageStore.open(directory, PAGE_SIZE, PAGES_PER_SEGMENT, OPEN_FILES, List.of())) {
            page = write(store, PAGE_SIZE);
            store.checkpoint();
            segments = store.segments();
        }
        Path file = directory.resolve("00000001.seg");
        try (PageStore store = PageStore.open(directory, PAGE_SIZE, PAGES_PER_SEGMENT, OPEN_FILES, segments)) {
            Files.delete(file);
            assertThrows(HStoreException.TransientIo.class, () -> store.read(page));
            assertFalse(Files.exists(file));
        }
    }

    @Test
    void aZeroedPageNumberIsReportedAsCorrupt() {
        long page = PageId.pack(7, 1);
        byte[] image = page(new Random(1), page, PAGE_SIZE);
        ByteBuffer.wrap(image).putLong(8, 0);
        assertThrows(HStoreException.CorruptPage.class, () -> PageHeader.verify(MemorySegment.ofArray(image), page));
    }

    @Test
    void anUnknownPageTypeWithAValidChecksumIsReportedAsCorrupt() {
        long page = PageId.pack(7, 1);
        byte[] image = page(new Random(1), page, PAGE_SIZE);
        image[5] = 9;
        PageHeader.assign(MemorySegment.ofArray(image), page);
        assertThrows(HStoreException.CorruptPage.class, () -> PageHeader.verify(MemorySegment.ofArray(image), page));
    }

    @Test
    void aPageCutShortIsReportedAsCorrupt() throws Exception {
        try (PageStore store = PageStore.open(directory, PAGE_SIZE, PAGES_PER_SEGMENT, OPEN_FILES, List.of())) {
            long page = write(store, PAGE_SIZE);
            for (long length : new long[]{PAGE_SIZE - 1, PageHeader.SIZE, PageHeader.SIZE - 1, 0}) {
                try (FileChannel segment = FileChannel.open(directory.resolve("00000001.seg"), StandardOpenOption.WRITE)) {
                    segment.truncate(length);
                }
                assertThrows(HStoreException.CorruptPage.class, () -> PageHeader.verify(store.read(page), page), "cut to " + length);
            }
        }
    }

    @Test
    void anInterruptedThreadReadsAndWritesPagesWithoutClosingTheSegment() throws Exception {
        try (PageStore store = PageStore.open(directory, PAGE_SIZE, PAGES_PER_SEGMENT, OPEN_FILES, List.of())) {
            long before = write(store, PAGE_SIZE);
            byte[] expected = bytes(store.read(before));
            long[] written = new long[1];
            boolean[] stillInterrupted = new boolean[1];
            List<byte[]> seen = new ArrayList<>();
            Thread interrupted = Thread.ofPlatform().start(() -> {
                Thread.currentThread().interrupt();
                written[0] = write(store, PAGE_SIZE / 2);
                seen.add(bytes(store.read(before)));
                store.sync();
                stillInterrupted[0] = Thread.currentThread().isInterrupted();
            });
            interrupted.join();
            assertTrue(stillInterrupted[0]);
            assertArrayEquals(expected, seen.getFirst());
            long after = write(store, PAGE_SIZE);
            assertEquals(store.segmentOf(before), store.segmentOf(after));
            assertArrayEquals(expected, bytes(store.read(before)));
            assertArrayEquals(image(new Random(PAGE_SIZE / 2), PAGE_SIZE / 2), bytes(store.read(written[0])));
            store.sync();
        }
    }

    @Test
    void pagesAreNumberedInOrderWhicheverSegmentHoldsThem() {
        try (PageStore store = PageStore.open(directory, PAGE_SIZE, PAGES_PER_SEGMENT, OPEN_FILES, List.of())) {
            List<Long> ids = new ArrayList<>();
            while (store.segments().size() < 3) {
                ids.add(write(store, PAGE_SIZE / 2));
            }
            for (int i = 0; i < ids.size(); i++) {
                assertEquals(i + 1, PageId.indexOf(ids.get(i)));
            }
            assertNotEquals(store.segmentOf(ids.getFirst()), store.segmentOf(ids.getLast()));
        }
    }

    @Test
    void aNumberWithoutAnAddressIsReportedAsCorrupt() {
        try (PageStore store = PageStore.open(directory, PAGE_SIZE, PAGES_PER_SEGMENT, OPEN_FILES, List.of())) {
            write(store, 200);
            assertThrows(HStoreException.CorruptPage.class, () -> store.read(PageId.pack(99, 0)));
        }
    }

    @Test
    void aPageCannotBeWrittenPastWhatWasAllocatedForIt() {
        try (PageStore store = PageStore.open(directory, PAGE_SIZE, PAGES_PER_SEGMENT, OPEN_FILES, List.of())) {
            long pageId = store.allocate(100);
            assertThrows(IllegalArgumentException.class, () -> store.write(pageId, MemorySegment.ofArray(image(new Random(1), 200))));
        }
    }

    @Test
    void aSegmentIsNotSettledWhileAPageAllocatedInItIsUnwritten() {
        try (PageStore store = PageStore.open(directory, PAGE_SIZE, PAGES_PER_SEGMENT, OPEN_FILES, List.of())) {
            long pending = store.allocate(PAGE_SIZE);
            int segment = store.segmentOf(pending);
            fillPastOneSegment(store);
            assertFalse(store.settled(segment));
            store.write(pending, MemorySegment.ofArray(image(new Random(3), PAGE_SIZE)));
            assertTrue(store.settled(segment));
        }
    }

    @Test
    void evacuatingASegmentMovesOnlyThePagesTheDirectoryStillPointsAt() {
        try (PageStore store = PageStore.open(directory, PAGE_SIZE, PAGES_PER_SEGMENT, OPEN_FILES, List.of())) {
            Map<Long, byte[]> kept = new LinkedHashMap<>();
            List<Long> released = new ArrayList<>();
            int segment = store.activeSegment() == 0 ? 1 : store.activeSegment();
            Random random = new Random(9);
            while (store.activeSegment() <= segment) {
                int length = PageHeader.SIZE + random.nextInt(PAGE_SIZE - PageHeader.SIZE + 1);
                long pageId = store.allocate(length);
                byte[] image = page(random, pageId, length);
                store.write(pageId, MemorySegment.ofArray(image));
                if (store.segmentOf(pageId) != segment) {
                    kept.put(pageId, image);
                } else if (random.nextInt(3) == 0) {
                    store.release(pageId);
                    released.add(pageId);
                } else {
                    kept.put(pageId, image);
                }
            }
            store.journal(1);
            store.applyJournal();
            long before = store.liveBytes().get(segment);
            long moved = store.evacuate(segment).bytes();
            assertTrue(moved > 0 && moved <= before, "moved " + moved + " of " + before);
            assertEquals(null, store.liveBytes().get(segment));
            kept.forEach((pageId, image) -> {
                assertNotEquals(segment, store.segmentOf(pageId));
                assertArrayEquals(image, bytes(store.read(pageId)));
            });
            released.forEach(pageId -> assertEquals(PageAddress.NONE, store.addressOrNone(pageId)));
            assertFalse(released.isEmpty());
        }
    }

    @Test
    void anUnreadablePageStopsEvacuationOnlyIfItIsCounted() throws Exception {
        try (PageStore store = PageStore.open(directory, PAGE_SIZE, PAGES_PER_SEGMENT, OPEN_FILES, List.of())) {
            Random random = new Random(3);
            long torn = store.allocate(PAGE_SIZE);
            long readable = store.allocate(PAGE_SIZE);
            byte[] image = page(random, readable, PAGE_SIZE);
            byte[] damaged = page(random, torn, PAGE_SIZE);
            damaged[PAGE_SIZE / 2] ^= 1;
            store.write(torn, MemorySegment.ofArray(damaged));
            store.write(readable, MemorySegment.ofArray(image));
            int segment = store.activeSegment();
            store.sealActive(segment);

            assertFalse(store.evacuate(segment).emptied());
            assertNotEquals(segment, store.segmentOf(readable));
            assertArrayEquals(image, bytes(store.read(readable)));
            assertEquals((long) PAGE_SIZE, store.liveBytes().get(segment));

            store.references().store(PageId.indexOf(torn), 1);
            String message = assertThrows(HStoreException.CorruptPage.class, () -> store.evacuate(segment)).getMessage();
            assertTrue(message.contains("still holds " + PAGE_SIZE), message);
        }
    }

    @Test
    void aFreedNumberIsHandedOutAgainUnderAnotherIdOnlyOnceTheReleaseIsApplied() {
        try (PageStore store = PageStore.open(directory, PAGE_SIZE, PAGES_PER_SEGMENT, OPEN_FILES, List.of())) {
            Random random = new Random(3);
            long first = store.allocate(PAGE_SIZE);
            store.write(first, MemorySegment.ofArray(page(random, first, PAGE_SIZE)));
            store.release(first);
            assertNotEquals(PageId.indexOf(first), PageId.indexOf(store.allocate(PAGE_SIZE)));
            store.journal(1);
            long[] cleared = store.applyJournal();
            assertArrayEquals(new long[]{PageId.indexOf(first)}, cleared);
            assertNotEquals(PageId.indexOf(first), PageId.indexOf(store.allocate(PAGE_SIZE)));
            store.recycle(cleared);
            long again = store.allocate(PAGE_SIZE);
            assertEquals(PageId.indexOf(first), PageId.indexOf(again));
            assertNotEquals(first, again);
            byte[] image = page(random, again, PAGE_SIZE);
            store.write(again, MemorySegment.ofArray(image));
            assertArrayEquals(image, bytes(store.read(again)));
            assertThrows(HStoreException.CorruptPage.class, () -> PageHeader.verify(store.read(first), first));
            assertNotEquals(PageId.indexOf(first), PageId.indexOf(store.allocate(PAGE_SIZE)));
        }
    }

    private static byte[] page(Random random, long pageId, int length) {
        byte[] image = new byte[length];
        random.nextBytes(image);
        new PageHeader(PageType.LEAF, 1, 0, pageId, 1, length - PageHeader.SIZE, 0, 0, 0, 0, 0, 0).writeTo(ByteCursor.wrap(image));
        PageHeader.assign(MemorySegment.ofArray(image), pageId);
        return image;
    }

    @Test
    void readersKeepSeeingWholePagesWhileOthersAreWritten() throws Exception {
        int pages = 6_000;
        long[] ids = new long[pages];
        byte[][] images = new byte[pages][];
        AtomicInteger written = new AtomicInteger();
        try (PageStore store = PageStore.open(directory, PAGE_SIZE, PAGES_PER_SEGMENT, OPEN_FILES, List.of());
             ExecutorService readers = Executors.newFixedThreadPool(4)) {
            List<Future<Long>> checks = new ArrayList<>();
            for (int t = 0; t < 4; t++) {
                Random random = new Random(t);
                checks.add(readers.submit(() -> {
                    long reads = 0;
                    while (written.get() < pages) {
                        int known = written.get();
                        if (known > 0) {
                            int i = random.nextInt(known);
                            assertArrayEquals(images[i], bytes(store.read(ids[i])), "page " + i);
                            reads++;
                        }
                    }
                    return reads;
                }));
            }
            Random random = new Random(11);
            for (int i = 0; i < pages; i++) {
                images[i] = image(random, PAGE_SIZE - random.nextInt(64));
                ids[i] = store.allocate(images[i].length);
                store.write(ids[i], MemorySegment.ofArray(images[i]));
                written.incrementAndGet();
            }
            for (Future<Long> check : checks) {
                assertTrue(check.get() > 0);
            }
        }
    }

    @Test
    void segmentFilesOpenOnDemandAndStayWithinThePool() throws Exception {
        assumeTrue(Files.isDirectory(DESCRIPTORS));
        int pool = 4;
        Random random = new Random(5);
        Map<Long, byte[]> written = new LinkedHashMap<>();
        List<Long> ids = new ArrayList<>();
        List<SegmentInfo> segments;
        long before = openDescriptors();
        try (PageStore store = PageStore.open(directory, PAGE_SIZE, 16, pool, List.of())) {
            for (int i = 0; i < 2_000; i++) {
                byte[] image = image(random, PAGE_SIZE - random.nextInt(64));
                long pageId = store.allocate(image.length);
                store.write(pageId, MemorySegment.ofArray(image));
                written.put(pageId, image);
                ids.add(pageId);
                long earlier = ids.get(random.nextInt(ids.size()));
                assertArrayEquals(written.get(earlier), bytes(store.read(earlier)));
                assertTrue(store.openFiles() <= pool, store.openFiles() + " segment files open");
            }
            store.checkpoint();
            segments = store.segments();
            assertTrue(segments.size() > 100, segments.size() + " segments");
            assertTrue(openDescriptors() - before <= pool + 2, (openDescriptors() - before) + " more descriptors than before");
        }
        before = openDescriptors();
        try (PageStore reopened = PageStore.open(directory, PAGE_SIZE, 16, pool, segments)) {
            assertEquals(0, reopened.openFiles());
            written.forEach((pageId, image) -> assertArrayEquals(image, bytes(reopened.read(pageId))));
            assertTrue(reopened.openFiles() <= pool);
            assertTrue(openDescriptors() - before <= pool + 2, (openDescriptors() - before) + " more descriptors than before");
        }
    }

    @Test
    void aSegmentClosedToMakeRoomIsForcedFirstAndSyncSkipsIt() {
        try (PageStore store = PageStore.open(directory, PAGE_SIZE, PAGES_PER_SEGMENT, 1, List.of())) {
            long first = write(store, PAGE_SIZE);
            assertEquals(1, store.unsyncedFiles());
            long pending = store.allocate(PAGE_SIZE);
            fillPastOneSegment(store);
            store.sync();
            long forced = store.segmentForces();
            store.write(pending, MemorySegment.ofArray(image(new Random(PAGE_SIZE), PAGE_SIZE)));
            assertEquals(store.segmentOf(first), store.segmentOf(pending));
            long next = write(store, PAGE_SIZE);
            assertNotEquals(store.segmentOf(pending), store.segmentOf(next));
            assertEquals(forced + 1, store.segmentForces(), "the earlier segment was forced when the active one took its place");
            assertEquals(1, store.unsyncedFiles());
            store.sync();
            assertEquals(forced + 2, store.segmentForces());
            store.sync();
            assertEquals(forced + 2, store.segmentForces());
            assertArrayEquals(bytes(store.read(first)), bytes(store.read(pending)));
        }
    }

    @Test
    void readersAndWritersShareASmallPoolWithoutSeeingAClosedFile() throws Exception {
        int pages = 3_000;
        long[] ids = new long[pages];
        byte[][] images = new byte[pages][];
        AtomicInteger written = new AtomicInteger();
        AtomicBoolean done = new AtomicBoolean();
        try (PageStore store = PageStore.open(directory, PAGE_SIZE, 64, 2, List.of());
             ExecutorService readers = Executors.newFixedThreadPool(4)) {
            List<Future<Long>> checks = new ArrayList<>();
            for (int t = 0; t < 4; t++) {
                Random random = new Random(t);
                checks.add(readers.submit(() -> {
                    long reads = 0;
                    while (!done.get()) {
                        int known = written.get();
                        if (known > 0) {
                            int i = known - 1 - random.nextInt(Math.min(known, 32));
                            assertArrayEquals(images[i], bytes(store.read(ids[i])), "page " + i);
                            if (++reads % 64 == 0) {
                                store.sync();
                            }
                        }
                    }
                    return reads;
                }));
            }
            Random random = new Random(11);
            try {
                for (int i = 0; i < pages; i++) {
                    images[i] = image(random, PAGE_SIZE - random.nextInt(64));
                    ids[i] = store.allocate(images[i].length);
                    store.write(ids[i], MemorySegment.ofArray(images[i]));
                    written.incrementAndGet();
                    assertTrue(store.openFiles() <= 2, store.openFiles() + " segment files open");
                }
            } finally {
                done.set(true);
            }
            for (Future<Long> check : checks) {
                assertTrue(check.get() > 0);
            }
            for (int i = 0; i < pages; i++) {
                assertArrayEquals(images[i], bytes(store.read(ids[i])));
            }
        }
    }

    @Test
    void newSegmentsStartSmallAndDoubleAsTheStoreGrowsUpToTheMaximum() {
        long first = 64 << 10;
        int maximumPages = 256;
        Map<Long, byte[]> written = new LinkedHashMap<>();
        List<SegmentInfo> segments;
        try (PageStore store = PageStore.open(directory, PAGE_SIZE, first, maximumPages, OPEN_FILES, List.of(), -1)) {
            Random random = new Random(13);
            for (int i = 0; i < 6_000; i++) {
                int before = store.activeSegment();
                byte[] image = image(random, PAGE_SIZE);
                long pageId = store.allocate(image.length);
                store.write(pageId, MemorySegment.ofArray(image));
                written.put(pageId, image);
                int active = store.activeSegment();
                if (active != before) {
                    long stored = store.segments().stream().filter(info -> info.id() != active).mapToLong(SegmentInfo::bytes).sum();
                    long expected = first;
                    while (expected * 2 <= (long) maximumPages * PAGE_SIZE && expected * 2 * 8 <= stored) {
                        expected *= 2;
                    }
                    assertEquals(expected, store.segmentBytes(), "segment " + active + " after " + stored + " bytes");
                }
            }
            store.checkpoint();
            segments = store.segments();
        }
        List<Long> sealed = segments.stream().limit(segments.size() - 1).map(SegmentInfo::bytes).toList();
        assertEquals(first, sealed.getFirst());
        assertEquals((long) maximumPages * PAGE_SIZE, sealed.getLast());
        for (long size = first; size <= (long) maximumPages * PAGE_SIZE; size *= 2) {
            assertTrue(sealed.contains(size), "no segment of " + size + " bytes in " + sealed);
        }
        for (int i = 1; i < sealed.size(); i++) {
            assertTrue(sealed.get(i) >= sealed.get(i - 1), "segments shrank in " + sealed);
        }
        try (PageStore reopened = PageStore.open(directory, PAGE_SIZE, first, maximumPages, OPEN_FILES, segments, -1)) {
            assertEquals((long) maximumPages * PAGE_SIZE, reopened.segmentBytes());
            written.forEach((pageId, image) -> assertArrayEquals(image, bytes(reopened.read(pageId))));
        }
    }

    @Test
    void segmentsGetSmallerAgainOnceTheStoreShrinks() {
        long first = 64 << 10;
        try (PageStore store = PageStore.open(directory, PAGE_SIZE, first, 256, OPEN_FILES, List.of(), -1)) {
            while (store.segmentBytes() < 256 * PAGE_SIZE) {
                write(store, PAGE_SIZE);
            }
            int active = store.activeSegment();
            store.sealActive(active);
            store.segments().forEach(info -> {
                store.transition(info.id(), SegmentState.COMPACTING, 0);
                store.transition(info.id(), SegmentState.RETIRED, 1);
                store.delete(info.id());
            });
            long pageId = write(store, PAGE_SIZE);
            assertEquals(1, store.segments().size());
            assertEquals(first, store.segmentBytes());
            assertArrayEquals(image(new Random(PAGE_SIZE), PAGE_SIZE), bytes(store.read(pageId)));
        }
    }

    @Test
    void aStoreWrittenWithFixedSegmentsKeepsWorkingWithGrowingOnes() {
        Map<Long, byte[]> written = new LinkedHashMap<>();
        List<SegmentInfo> segments;
        Random random = new Random(17);
        try (PageStore store = PageStore.open(directory, PAGE_SIZE, 256L * PAGE_SIZE, 256, OPEN_FILES, List.of(), -1)) {
            for (int i = 0; i < 600; i++) {
                byte[] image = image(random, PAGE_SIZE);
                long pageId = store.allocate(image.length);
                store.write(pageId, MemorySegment.ofArray(image));
                written.put(pageId, image);
            }
            segments = store.segments();
        }
        try (PageStore store = PageStore.open(directory, PAGE_SIZE, 16L * PAGE_SIZE, 256, OPEN_FILES, segments, -1)) {
            for (int i = 0; i < 600; i++) {
                byte[] image = image(random, PAGE_SIZE);
                long pageId = store.allocate(image.length);
                store.write(pageId, MemorySegment.ofArray(image));
                written.put(pageId, image);
            }
            written.forEach((pageId, image) -> assertArrayEquals(image, bytes(store.read(pageId))));
            assertTrue(store.segments().stream().map(SegmentInfo::bytes).distinct().count() > 1);
        }
    }

    private static long openDescriptors() throws IOException {
        try (Stream<Path> listing = Files.list(DESCRIPTORS)) {
            return listing.count();
        }
    }

    private static long write(PageStore store, int length) {
        byte[] image = image(new Random(length), length);
        long pageId = store.allocate(image.length);
        store.write(pageId, MemorySegment.ofArray(image));
        return pageId;
    }

    private static void fillPastOneSegment(PageStore store) {
        int segment = store.activeSegment();
        while (store.activeSegment() == segment) {
            write(store, PAGE_SIZE);
        }
    }

    private static byte[] image(Random random, int length) {
        byte[] image = new byte[length];
        random.nextBytes(image);
        ByteCursor.wrap(image).position(PAYLOAD_LENGTH_OFFSET).putInt(length - PageHeader.SIZE);
        return image;
    }

    private static byte[] bytes(MemorySegment page) {
        return page.toArray(ValueLayout.JAVA_BYTE);
    }
}
