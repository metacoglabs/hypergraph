// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine.page;

import io.hstore.engine.HStoreException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

final class SegmentFile implements AutoCloseable {

    private static final int READERS = 8;

    private final int id;
    private final Path path;
    private final FilePool pool;
    private final FilePool.Entry file;
    private final FilePool.Entry[] readers;

    private SegmentFile(int id, Path path, FilePool pool, FilePool.Entry file, FilePool.Entry[] readers) {
        this.id = id;
        this.path = path;
        this.pool = pool;
        this.file = file;
        this.readers = readers;
    }

    static SegmentFile open(int id, Path path, FilePool pool) {
        return new SegmentFile(id, path, pool, pool.entry(path), Stream.generate(() -> pool.entry(path)).limit(READERS).toArray(FilePool.Entry[]::new));
    }

    static SegmentFile create(int id, Path path, FilePool pool) {
        SegmentFile segment = open(id, path, pool);
        try {
            segment.file.run(_ -> { });
        } catch (IOException e) {
            throw new UncheckedIOException("cannot create segment " + path, e);
        }
        return segment;
    }

    static Path pathFor(Path directory, int id) {
        return directory.resolve("%08x.seg".formatted(id));
    }

    static int idOf(Path file) {
        String name = file.getFileName().toString();
        return Integer.parseInt(name.substring(0, name.indexOf('.')), 16);
    }

    int id() {
        return id;
    }

    long unitsOnDisk() {
        try {
            return PageId.unitsFor(Files.size(path));
        } catch (IOException e) {
            throw HStoreException.io("cannot size segment " + path, e);
        }
    }

    MemorySegment read(long position, int maximum) {
        MemorySegment image = bytes(position, maximum);
        if (image.byteSize() < PageHeader.SIZE) {
            return image;
        }
        long length = PageHeader.SIZE + Integer.toUnsignedLong(PageHeader.payloadLength(image));
        return length < image.byteSize() ? image.asSlice(0, length) : image;
    }

    MemorySegment bytes(long position, int length) {
        ByteBuffer buffer = ByteBuffer.allocate(length);
        fill(buffer, position);
        return MemorySegment.ofBuffer(buffer.flip()).asReadOnly();
    }

    private void fill(ByteBuffer buffer, long position) {
        try {
            pool.reader(readers).read(channel -> {
                while (buffer.hasRemaining()) {
                    if (channel.read(buffer, position + buffer.position()) < 0) {
                        return;
                    }
                }
            });
        } catch (IOException e) {
            throw HStoreException.io("read failed in segment " + id + " at byte " + position, e);
        }
    }

    void write(long position, MemorySegment image) {
        ByteBuffer buffer = image.asByteBuffer();
        try {
            file.write(channel -> {
                while (buffer.hasRemaining()) {
                    channel.write(buffer, position + buffer.position());
                }
            });
        } catch (IOException e) {
            throw HStoreException.io("write failed in segment " + id + " at byte " + position, e);
        }
    }

    void delete() {
        close();
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() {
        try {
            for (FilePool.Entry reader : readers) {
                reader.close();
            }
            file.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
