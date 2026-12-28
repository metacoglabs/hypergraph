// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.db.payload;

import io.hstore.engine.HStoreException;
import io.hstore.engine.page.Checksums;
import io.hstore.engine.page.FileHandle;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

public final class PayloadStore implements AutoCloseable {

    private static final int HEADER = 8;
    private static final int ERASED = 0x50555247;
    private static final int OFFSET_BITS = 40;
    private static final long SEGMENT_LIMIT = 1L << 30;

    @FunctionalInterface
    interface Force {
        void apply(FileHandle file) throws IOException;
    }

    private final Path directory;
    private final Force force;
    private final Map<Integer, FileHandle> segments = new ConcurrentHashMap<>();
    private final ReentrantLock appendLock = new ReentrantLock();
    private final long segmentLimit;
    private final ReentrantLock syncing = new ReentrantLock();
    private int active;
    private long end;
    private boolean dirty;
    private volatile IOException failure;

    private PayloadStore(Path directory, long segmentLimit, Force force) {
        this.directory = directory;
        this.segmentLimit = segmentLimit;
        this.force = force;
    }

    public static PayloadStore open(Path directory) {
        return open(directory, SEGMENT_LIMIT, file -> file.sync(false));
    }

    static PayloadStore open(Path directory, long segmentLimit, Force force) {
        PayloadStore store = new PayloadStore(directory, segmentLimit, force);
        try {
            FileHandle.createDirectories(directory);
            try (Stream<Path> listing = Files.list(directory)) {
                listing.filter(path -> path.getFileName().toString().endsWith(".pay")).forEach(path -> {
                    String name = path.getFileName().toString();
                    int id = Integer.parseInt(name.substring(0, name.indexOf('.')), 16);
                    store.segments.put(id, handle(path));
                    store.active = Math.max(store.active, id);
                });
            }
            if (store.active == 0) {
                store.roll();
            } else {
                store.end = store.segments.get(store.active).size();
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot open payload store " + directory, e);
        }
        return store;
    }

    private static FileHandle handle(Path path) {
        try {
            return FileHandle.open(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void roll() {
        FileHandle previous = segments.get(active);
        if (previous != null) {
            force(previous);
        }
        FileHandle next = handle(directory.resolve("%06x.pay".formatted(active + 1)));
        active++;
        segments.put(active, next);
        end = 0;
        try {
            FileHandle.syncDirectory(directory);
        } catch (IOException e) {
            throw broken(e);
        }
    }

    public long write(byte[] bytes) {
        ByteBuffer record = ByteBuffer.allocate(HEADER + bytes.length);
        record.putInt(bytes.length).putInt(Checksums.crc32c(bytes)).put(bytes).flip();
        appendLock.lock();
        try {
            requireHealthy();
            if (!needsRoll(record)) {
                return append(record);
            }
        } finally {
            appendLock.unlock();
        }
        syncing.lock();
        try {
            appendLock.lock();
            try {
                requireHealthy();
                if (needsRoll(record)) {
                    roll();
                }
                return append(record);
            } finally {
                appendLock.unlock();
            }
        } finally {
            syncing.unlock();
        }
    }

    private boolean needsRoll(ByteBuffer record) {
        return end + record.remaining() > segmentLimit && end > 0;
    }

    private long append(ByteBuffer record) {
        long offset = end;
        try {
            segments.get(active).run(channel -> {
                while (record.hasRemaining()) {
                    channel.write(record, offset + record.position());
                }
            });
        } catch (IOException e) {
            throw HStoreException.io("payload append failed", e);
        }
        end = offset + record.limit();
        dirty = true;
        return ((long) active << OFFSET_BITS) | offset;
    }

    public byte[] read(long ref) {
        FileHandle file = segments.get((int) (ref >>> OFFSET_BITS));
        long offset = ref & ((1L << OFFSET_BITS) - 1);
        if (file == null) {
            throw HStoreException.invalid("payload reference " + Long.toHexString(ref) + " points to a missing segment");
        }
        try {
            ByteBuffer header = ByteBuffer.allocate(HEADER);
            readFully(file, header, offset);
            int length = header.flip().getInt();
            int crc = header.getInt();
            ByteBuffer body = ByteBuffer.allocate(length);
            readFully(file, body, offset + HEADER);
            byte[] bytes = body.array();
            if (Checksums.crc32c(bytes) != crc) {
                if (crc == ERASED) {
                    throw HStoreException.invalid("payload " + Long.toHexString(ref) + " was purged");
                }
                throw HStoreException.invalid("payload " + Long.toHexString(ref) + " failed its checksum");
            }
            return bytes;
        } catch (IOException e) {
            throw HStoreException.io("payload read failed", e);
        }
    }

    public boolean erased(long ref) {
        FileHandle file = segments.get((int) (ref >>> OFFSET_BITS));
        long offset = ref & ((1L << OFFSET_BITS) - 1);
        if (file == null) {
            return false;
        }
        try {
            ByteBuffer header = ByteBuffer.allocate(HEADER);
            readFully(file, header, offset);
            header.flip().getInt();
            return header.getInt() == ERASED;
        } catch (IOException e) {
            return false;
        }
    }

    public long erase(long ref) {
        syncing.lock();
        try {
            requireHealthy();
            return zero(ref);
        } finally {
            syncing.unlock();
        }
    }

    private long zero(long ref) {
        FileHandle file = segments.get((int) (ref >>> OFFSET_BITS));
        long offset = ref & ((1L << OFFSET_BITS) - 1);
        if (file == null) {
            return 0;
        }
        try {
            if (offset + HEADER > file.size()) {
                return 0;
            }
            ByteBuffer header = ByteBuffer.allocate(HEADER);
            readFully(file, header, offset);
            int length = header.flip().getInt();
            if (length < 0 || offset + HEADER + length > file.size()) {
                return 0;
            }
            ByteBuffer zeros = ByteBuffer.allocate(Math.min(length, 1 << 16));
            ByteBuffer marker = ByteBuffer.allocate(Integer.BYTES).putInt(ERASED).flip();
            file.run(channel -> {
                for (long written = 0; written < length; ) {
                    zeros.clear().limit((int) Math.min(zeros.capacity(), length - written));
                    while (zeros.hasRemaining()) {
                        written += channel.write(zeros, offset + HEADER + written);
                    }
                }
                while (marker.hasRemaining()) {
                    channel.write(marker, offset + Integer.BYTES + marker.position());
                }
            });
            force(file);
            return length;
        } catch (IOException e) {
            throw HStoreException.io("payload erase failed", e);
        }
    }

    public String readText(long ref) {
        return new String(read(ref), StandardCharsets.UTF_8);
    }

    private static void readFully(FileHandle file, ByteBuffer buffer, long position) throws IOException {
        file.run(channel -> {
            while (buffer.hasRemaining()) {
                if (channel.read(buffer, position + buffer.position()) < 0) {
                    throw new IOException("payload truncated");
                }
            }
        });
    }

    public void sync() {
        syncing.lock();
        try {
            requireHealthy();
            FileHandle file;
            appendLock.lock();
            try {
                if (!dirty) {
                    return;
                }
                dirty = false;
                file = segments.get(active);
            } finally {
                appendLock.unlock();
            }
            force(file);
            requireHealthy();
        } finally {
            syncing.unlock();
        }
    }

    private void force(FileHandle file) {
        try {
            force.apply(file);
        } catch (IOException e) {
            throw broken(e);
        } catch (RuntimeException | Error thrown) {
            fail(new IOException("payload sync failed", thrown));
            throw thrown;
        }
    }

    void fail(IOException cause) {
        failure = cause;
    }

    private HStoreException broken(IOException cause) {
        fail(cause);
        return HStoreException.io("payload sync failed", cause);
    }

    private void requireHealthy() {
        if (failure != null) {
            throw HStoreException.io("the payload files stopped accepting writes after a failed sync; restart the database", failure);
        }
    }

    @Override
    public void close() {
        try {
            sync();
        } finally {
            closeSegments();
        }
    }

    private void closeSegments() {
        IOException failed = null;
        for (FileHandle file : segments.values()) {
            try {
                file.close();
            } catch (IOException e) {
                failed = e;
            }
        }
        if (failed != null) {
            throw new UncheckedIOException(failed);
        }
    }
}
