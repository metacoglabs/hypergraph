// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.db.payload;

import io.hstore.engine.HStoreException;
import io.hstore.engine.page.Checksums;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

public final class PayloadStore implements AutoCloseable {

    private static final int HEADER = 8;
    private static final int ERASED = 0x50555247;
    private static final int OFFSET_BITS = 40;
    private static final long SEGMENT_LIMIT = 1L << 30;

    @FunctionalInterface
    interface Force {
        void apply(FileChannel channel) throws IOException;
    }

    private final Path directory;
    private final Force force;
    private final Map<Integer, FileChannel> segments = new ConcurrentHashMap<>();
    private final ReentrantLock appendLock = new ReentrantLock();
    private final AtomicBoolean dirty = new AtomicBoolean();
    private int active;
    private long end;
    private volatile IOException failure;

    private PayloadStore(Path directory, Force force) {
        this.directory = directory;
        this.force = force;
    }

    public static PayloadStore open(Path directory) {
        return open(directory, channel -> channel.force(false));
    }

    static PayloadStore open(Path directory, Force force) {
        PayloadStore store = new PayloadStore(directory, force);
        try {
            Files.createDirectories(directory);
            try (Stream<Path> listing = Files.list(directory)) {
                listing.filter(path -> path.getFileName().toString().endsWith(".pay")).forEach(path -> {
                    String name = path.getFileName().toString();
                    int id = Integer.parseInt(name.substring(0, name.indexOf('.')), 16);
                    store.segments.put(id, store.channel(path));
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

    private FileChannel channel(Path path) {
        try {
            return FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void roll() {
        FileChannel previous = segments.get(active);
        if (previous != null) {
            force(previous);
        }
        active++;
        segments.put(active, channel(directory.resolve("%06x.pay".formatted(active))));
        end = 0;
    }

    public long write(byte[] bytes) {
        ByteBuffer record = ByteBuffer.allocate(HEADER + bytes.length);
        record.putInt(bytes.length).putInt(Checksums.crc32c(bytes)).put(bytes).flip();
        appendLock.lock();
        try {
            requireHealthy();
            if (end + record.remaining() > SEGMENT_LIMIT && end > 0) {
                roll();
            }
            long offset = end;
            FileChannel channel = segments.get(active);
            long position = offset;
            while (record.hasRemaining()) {
                position += channel.write(record, position);
            }
            end = position;
            dirty.set(true);
            return ((long) active << OFFSET_BITS) | offset;
        } catch (IOException e) {
            throw HStoreException.io("payload append failed", e);
        } finally {
            appendLock.unlock();
        }
    }

    public byte[] read(long ref) {
        FileChannel channel = segments.get((int) (ref >>> OFFSET_BITS));
        long offset = ref & ((1L << OFFSET_BITS) - 1);
        if (channel == null) {
            throw HStoreException.invalid("payload reference " + Long.toHexString(ref) + " points to a missing segment");
        }
        try {
            ByteBuffer header = ByteBuffer.allocate(HEADER);
            readFully(channel, header, offset);
            int length = header.flip().getInt();
            int crc = header.getInt();
            ByteBuffer body = ByteBuffer.allocate(length);
            readFully(channel, body, offset + HEADER);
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
        FileChannel channel = segments.get((int) (ref >>> OFFSET_BITS));
        long offset = ref & ((1L << OFFSET_BITS) - 1);
        if (channel == null) {
            return false;
        }
        try {
            ByteBuffer header = ByteBuffer.allocate(HEADER);
            readFully(channel, header, offset);
            header.flip().getInt();
            return header.getInt() == ERASED;
        } catch (IOException e) {
            return false;
        }
    }

    public long erase(long ref) {
        FileChannel channel = segments.get((int) (ref >>> OFFSET_BITS));
        long offset = ref & ((1L << OFFSET_BITS) - 1);
        if (channel == null) {
            return 0;
        }
        try {
            if (offset + HEADER > channel.size()) {
                return 0;
            }
            ByteBuffer header = ByteBuffer.allocate(HEADER);
            readFully(channel, header, offset);
            int length = header.flip().getInt();
            if (length < 0 || offset + HEADER + length > channel.size()) {
                return 0;
            }
            ByteBuffer zeros = ByteBuffer.allocate(Math.min(length, 1 << 16));
            for (long written = 0; written < length; ) {
                zeros.clear().limit((int) Math.min(zeros.capacity(), length - written));
                while (zeros.hasRemaining()) {
                    written += channel.write(zeros, offset + HEADER + written);
                }
            }
            ByteBuffer marker = ByteBuffer.allocate(Integer.BYTES).putInt(ERASED).flip();
            while (marker.hasRemaining()) {
                channel.write(marker, offset + Integer.BYTES + marker.position());
            }
            force(channel);
            return length;
        } catch (IOException e) {
            throw HStoreException.io("payload erase failed", e);
        }
    }

    public String readText(long ref) {
        return new String(read(ref), StandardCharsets.UTF_8);
    }

    private static void readFully(FileChannel channel, ByteBuffer buffer, long position) throws IOException {
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, position + buffer.position()) < 0) {
                throw new IOException("payload truncated");
            }
        }
    }

    public void sync() {
        requireHealthy();
        if (dirty.getAndSet(false)) {
            force(segments.get(active));
        }
    }

    private void force(FileChannel channel) {
        try {
            force.apply(channel);
        } catch (IOException e) {
            failure = e;
            throw HStoreException.io("payload sync failed", e);
        }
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
        segments.values().forEach(channel -> {
            try {
                channel.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }
}
