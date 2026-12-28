// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine.page;

import io.hstore.engine.HStoreException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PageDirectoryTest {

    @TempDir
    Path directory;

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
        }
        try (PageDirectory pages = PageDirectory.open(file)) {
            assertEquals(2, pages.allocate());
        }
    }

    private static long address(long index) {
        return new PageAddress(1 + (int) (index % 1000), (int) (index % PageAddress.MAX_OFFSET), 1 + (int) (index % 200)).pack();
    }
}
