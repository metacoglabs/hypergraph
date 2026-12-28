// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine.page;

import io.hstore.engine.HStoreException;

import java.io.IOException;
import java.io.SyncFailedException;
import java.nio.channels.ClosedChannelException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

final class FilePool {

    private final int capacity;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition released = lock.newCondition();
    private final LinkedHashSet<Entry> idle = new LinkedHashSet<>();
    private final Set<Entry> unsynced = ConcurrentHashMap.newKeySet();
    private final AtomicLong forces = new AtomicLong();
    private int open;
    private volatile boolean closed;
    private volatile IOException failure;
    private volatile Consumer<Throwable> onSyncFailure = _ -> {
    };

    FilePool(int capacity) {
        if (capacity < 1) {
            throw new IllegalArgumentException("the file pool must allow at least one open file: " + capacity);
        }
        this.capacity = capacity;
    }

    Entry entry(Path path) {
        return new Entry(path);
    }

    void close() {
        lock.lock();
        try {
            closed = true;
        } finally {
            lock.unlock();
        }
    }

    int open() {
        lock.lock();
        try {
            return open;
        } finally {
            lock.unlock();
        }
    }

    int capacity() {
        return capacity;
    }

    long forces() {
        return forces.get();
    }

    int unsynced() {
        return unsynced.size();
    }

    void sync() {
        requireHealthy();
        for (Entry entry : List.copyOf(unsynced)) {
            try {
                entry.force();
            } catch (IOException e) {
                throw HStoreException.io("sync failed for " + entry.path(), e);
            }
        }
        requireHealthy();
        if (closed) {
            throw HStoreException.io("the data files were closed before they were synced", new ClosedChannelException());
        }
    }

    void onSyncFailure(Consumer<Throwable> listener) {
        onSyncFailure = listener;
    }

    private void requireHealthy() {
        if (failure != null) {
            throw HStoreException.io("an earlier sync of the data files failed", failure);
        }
    }

    private SyncFailedException broken(SyncFailedException cause) {
        failure = cause;
        onSyncFailure.accept(cause);
        return cause;
    }

    private FileHandle acquire(Entry entry) throws IOException {
        lock.lock();
        try {
            while (true) {
                if (entry.closed || closed) {
                    throw new ClosedChannelException();
                }
                if (entry.handle != null) {
                    if (entry.users++ == 0) {
                        idle.remove(entry);
                    }
                    return entry.handle;
                }
                if (open < capacity) {
                    entry.handle = openCreating(entry.path);
                    entry.users = 1;
                    open++;
                    return entry.handle;
                }
                Iterator<Entry> oldest = idle.iterator();
                if (!oldest.hasNext()) {
                    released.awaitUninterruptibly();
                    continue;
                }
                Entry victim = oldest.next();
                oldest.remove();
                FileHandle handle = victim.handle;
                victim.handle = null;
                lock.unlock();
                try {
                    victim.retire(handle);
                } finally {
                    lock.lock();
                    open--;
                    released.signalAll();
                }
            }
        } finally {
            lock.unlock();
        }
    }

    private FileHandle openCreating(Path path) throws IOException {
        boolean created = !Files.exists(path);
        FileHandle handle = FileHandle.open(path);
        if (created) {
            try {
                FileHandle.syncDirectory(path.getParent());
            } catch (SyncFailedException e) {
                handle.close();
                throw broken(e);
            }
        }
        return handle;
    }

    private void release(Entry entry) {
        lock.lock();
        try {
            if (--entry.users == 0) {
                if (!entry.closed) {
                    idle.add(entry);
                }
                released.signalAll();
            }
        } finally {
            lock.unlock();
        }
    }

    private void close(Entry entry) throws IOException {
        FileHandle handle;
        lock.lock();
        try {
            entry.closed = true;
            unsynced.remove(entry);
            while (entry.users > 0) {
                released.awaitUninterruptibly();
            }
            idle.remove(entry);
            handle = entry.handle;
            entry.handle = null;
        } finally {
            lock.unlock();
        }
        if (handle == null) {
            return;
        }
        try {
            handle.close();
        } finally {
            lock.lock();
            try {
                open--;
                released.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }

    final class Entry {

        private final Path path;
        private final AtomicLong written = new AtomicLong();
        private final ReentrantLock forcing = new ReentrantLock();
        private long durable;
        private FileHandle handle;
        private int users;
        private volatile boolean closed;

        private Entry(Path path) {
            this.path = path;
        }

        Path path() {
            return path;
        }

        <T> T call(FileHandle.Io<T> io) throws IOException {
            FileHandle leased = acquire(this);
            try {
                return leased.call(io);
            } finally {
                release(this);
            }
        }

        void run(FileHandle.Action action) throws IOException {
            call(channel -> {
                action.run(channel);
                return null;
            });
        }

        void write(FileHandle.Action action) throws IOException {
            call(channel -> {
                action.run(channel);
                written.incrementAndGet();
                unsynced.add(this);
                return null;
            });
        }

        void force() throws IOException {
            FileHandle leased;
            try {
                leased = acquire(this);
            } catch (ClosedChannelException e) {
                return;
            }
            try {
                force(leased);
            } finally {
                release(this);
            }
        }

        void close() throws IOException {
            FilePool.this.close(this);
        }

        private void force(FileHandle file) throws IOException {
            forcing.lock();
            try {
                if (failure != null) {
                    throw new SyncFailedException("an earlier sync of the data files failed");
                }
                long target = written.get();
                if (durable < target) {
                    try {
                        file.sync(false);
                    } catch (SyncFailedException e) {
                        throw broken(e);
                    }
                    forces.incrementAndGet();
                    durable = target;
                }
                unsynced.remove(this);
                if (durable < written.get() && !closed) {
                    unsynced.add(this);
                }
            } finally {
                forcing.unlock();
            }
        }

        private void retire(FileHandle file) throws IOException {
            try (file) {
                force(file);
            }
        }
    }
}
