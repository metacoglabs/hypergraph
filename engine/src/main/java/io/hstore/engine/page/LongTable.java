// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine.page;

import io.hstore.engine.HStoreException;

import java.io.EOFException;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

final class LongTable implements AutoCloseable {

    static final long HEADER = 64;

    private static final int BLOCK_SHIFT = 12;
    private static final int CHUNK_SHIFT = BLOCK_SHIFT + 6;
    private static final int CHUNK_BYTES = 1 << CHUNK_SHIFT;
    private static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle ENTRY = LONG.varHandle();

    private record Chunk(MemorySegment bytes, AtomicLong changed) {

        static Chunk empty() {
            return new Chunk(memory(), new AtomicLong());
        }

        long get(long offset) {
            return (long) ENTRY.getAcquire(bytes, offset);
        }

        void set(long offset, long value) {
            ENTRY.setRelease(bytes, offset, value);
            mark(1L << (offset >>> BLOCK_SHIFT));
        }

        void mark(long blocks) {
            changed.accumulateAndGet(blocks, (before, added) -> before | added);
        }

        boolean blank() {
            for (long offset = 0; offset < CHUNK_BYTES; offset += Long.BYTES) {
                if (get(offset) != 0) {
                    return false;
                }
            }
            return true;
        }
    }

    private final Path path;
    private final FileHandle file;
    private final String what;
    private final ReentrantLock forcing = new ReentrantLock();
    private final ByteBuffer copy = memory().asByteBuffer().order(ByteOrder.LITTLE_ENDIAN);
    private volatile Chunk[] chunks = {Chunk.empty()};
    private boolean fresh;
    private boolean unsynced;
    private HStoreException syncFailure;

    private LongTable(Path path, FileHandle file, String what) {
        this.path = path;
        this.file = file;
        this.what = what;
    }

    private static MemorySegment memory() {
        try {
            return Arena.ofAuto().allocate(CHUNK_BYTES, Long.BYTES);
        } catch (OutOfMemoryError e) {
            HStoreException.ResourceLimit limit = HStoreException.limit("not enough direct memory for the page tables; raise -XX:MaxDirectMemorySize or -Xmx");
            limit.addSuppressed(e);
            throw limit;
        }
    }

    static LongTable open(Path path, int magic, int format, long state, String what) {
        FileHandle file;
        try {
            file = FileHandle.open(path);
        } catch (IOException e) {
            throw HStoreException.io("cannot open " + what + " " + path, e);
        }
        try {
            LongTable table = new LongTable(path, file, what);
            table.load();
            table.start(Integer.toUnsignedLong(magic) | (long) format << Integer.SIZE, state);
            return table;
        } catch (RuntimeException | Error failure) {
            try {
                file.close();
            } catch (IOException secondary) {
                failure.addSuppressed(secondary);
            }
            throw failure;
        }
    }

    private void start(long signature, long state) {
        fresh = header(0) == 0 && header(Long.BYTES) == 0;
        if (fresh) {
            header(0, signature);
            header(Long.BYTES, state);
            force();
            try {
                FileHandle.syncDirectory(path.getParent());
            } catch (IOException e) {
                throw HStoreException.io("cannot create " + what + " " + path, e);
            }
        } else if (header(0) != signature) {
            throw HStoreException.invalid(what + " " + path + " has an unknown format");
        }
    }

    private void load() {
        try {
            long size = file.size();
            Chunk[] loaded = new Chunk[Math.max(1, Math.toIntExact((size + CHUNK_BYTES - 1) >>> CHUNK_SHIFT))];
            int used = 1;
            for (int chunk = 0; chunk < loaded.length; chunk++) {
                loaded[chunk] = Chunk.empty();
                long start = (long) chunk << CHUNK_SHIFT;
                read(loaded[chunk].bytes().asByteBuffer().limit((int) Math.min(CHUNK_BYTES, size - start)), start);
                if (!loaded[chunk].blank()) {
                    used = chunk + 1;
                }
            }
            chunks = Arrays.copyOf(loaded, used);
        } catch (IOException e) {
            throw HStoreException.io("cannot read " + what + " " + path, e);
        }
    }

    private void read(ByteBuffer target, long start) throws IOException {
        file.run(channel -> {
            while (target.hasRemaining()) {
                if (channel.read(target, start + target.position()) < 0) {
                    throw new EOFException(path + " ends before byte " + (start + target.limit()));
                }
            }
        });
    }

    boolean fresh() {
        return fresh;
    }

    long header(int offset) {
        return chunks[0].get(offset);
    }

    void header(int offset, long value) {
        chunks[0].set(offset, value);
    }

    long get(long index) {
        long position = HEADER + index * Long.BYTES;
        Chunk[] present = chunks;
        int chunk = (int) (position >>> CHUNK_SHIFT);
        return chunk < present.length ? present[chunk].get(position & (CHUNK_BYTES - 1)) : 0;
    }

    void put(long index, long value) {
        long position = HEADER + index * Long.BYTES;
        int chunk = (int) (position >>> CHUNK_SHIFT);
        if (chunk >= chunks.length) {
            grow(chunk + 1);
        }
        chunks[chunk].set(position & (CHUNK_BYTES - 1), value);
    }

    private synchronized void grow(int length) {
        Chunk[] present = chunks;
        if (length > present.length) {
            Chunk[] grown = Arrays.copyOf(present, length);
            for (int chunk = present.length; chunk < length; chunk++) {
                grown[chunk] = Chunk.empty();
            }
            chunks = grown;
        }
    }

    long lastUsed(long from) {
        for (long index = (((long) chunks.length << CHUNK_SHIFT) - HEADER) / Long.BYTES - 1; index >= from; index--) {
            if (get(index) != 0) {
                return index;
            }
        }
        return from - 1;
    }

    void rewrite(long entries) {
        long blocks = (HEADER + entries * Long.BYTES + (1 << BLOCK_SHIFT) - 1) >>> BLOCK_SHIFT;
        grow(Math.toIntExact((blocks + Long.SIZE - 1) / Long.SIZE));
        for (Chunk chunk : chunks) {
            if (blocks <= 0) {
                break;
            }
            chunk.mark(blocks >= Long.SIZE ? -1L : (1L << blocks) - 1);
            blocks -= Long.SIZE;
        }
        force();
    }

    void force() {
        forcing.lock();
        try {
            if (syncFailure != null) {
                throw syncFailure;
            }
            Chunk[] present = chunks;
            for (int chunk = 0; chunk < present.length; chunk++) {
                write(present[chunk], (long) chunk << CHUNK_SHIFT);
            }
            if (unsynced) {
                file.sync(true);
                unsynced = false;
            }
        } catch (IOException e) {
            HStoreException failure = HStoreException.io("cannot write " + what + " " + path, e);
            if (FileHandle.isSyncFailure(e)) {
                syncFailure = failure;
            }
            throw failure;
        } finally {
            forcing.unlock();
        }
    }

    private void write(Chunk chunk, long start) throws IOException {
        long left = chunk.changed().getAndSet(0);
        try {
            while (left != 0) {
                int first = Long.numberOfTrailingZeros(left);
                int count = Long.numberOfTrailingZeros(~(left >>> first));
                unsynced = true;
                write(chunk, first << BLOCK_SHIFT, count << BLOCK_SHIFT, start);
                int next = first + count;
                left = next == Long.SIZE ? 0 : left & -1L << next;
            }
        } finally {
            if (left != 0) {
                chunk.mark(left);
            }
        }
    }

    private void write(Chunk chunk, int offset, int length, long start) throws IOException {
        copy.clear().limit(length);
        for (int at = 0; at < length; at += Long.BYTES) {
            copy.putLong(at, chunk.get(offset + at));
        }
        long position = start + offset;
        file.run(channel -> {
            while (copy.hasRemaining()) {
                channel.write(copy, position + copy.position());
            }
        });
    }

    @Override
    public void close() {
        try {
            file.close();
        } catch (IOException e) {
            throw HStoreException.io("cannot close " + what + " " + path, e);
        }
    }
}
