// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine.page;

import io.hstore.engine.HStoreException;

import java.io.IOException;
import java.io.SyncFailedException;
import java.nio.channels.ClosedChannelException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

final class FilePool {

    private static final int NOT_OPEN = -1;

    private final int capacity;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition released = lock.newCondition();
    private final Set<Entry> opened = new HashSet<>();
    private final Set<Entry> unsynced = ConcurrentHashMap.newKeySet();
    private final AtomicLong forces = new AtomicLong();
    private int closing;
    private volatile int waiting;
    private volatile boolean crowded;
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

    Entry reader(Entry[] readers) {
        Entry own = readers[(int) (Thread.currentThread().threadId() % readers.length)];
        if (crowded && !own.isOpen()) {
            for (Entry other : readers) {
                if (other.isOpen()) {
                    return other;
                }
            }
        }
        return own;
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
            return opened.size() + closing;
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

    private FileHandle acquire(Entry entry, boolean creating) throws IOException {
        if (!entry.closed && !closed && entry.lease()) {
            return entry.handle;
        }
        lock.lock();
        try {
            while (true) {
                if (entry.closed || closed) {
                    throw new ClosedChannelException();
                }
                if (entry.lease()) {
                    return entry.handle;
                }
                if (opened.size() + closing < capacity) {
                    if (!creating && !Files.exists(entry.path)) {
                        throw new NoSuchFileException(entry.path.toString());
                    }
                    entry.handle = openCreating(entry.path);
                    entry.users.set(1);
                    opened.add(entry);
                    crowded = opened.size() + closing >= capacity;
                    return entry.handle;
                }
                waiting++;
                try {
                    Entry victim = takeLeastRecentlyUsed();
                    if (victim == null) {
                        released.awaitUninterruptibly();
                        continue;
                    }
                    retire(victim);
                } finally {
                    waiting--;
                }
            }
        } finally {
            lock.unlock();
        }
    }

    private Entry takeLeastRecentlyUsed() {
        while (true) {
            Entry oldest = null;
            for (Entry candidate : opened) {
                if (candidate.users.get() == 0 && (oldest == null || candidate.lastUsed - oldest.lastUsed < 0)) {
                    oldest = candidate;
                }
            }
            if (oldest == null || oldest.users.compareAndSet(0, NOT_OPEN)) {
                return oldest;
            }
        }
    }

    private void retire(Entry victim) throws IOException {
        FileHandle handle = victim.handle;
        victim.handle = null;
        opened.remove(victim);
        closing++;
        lock.unlock();
        try {
            victim.retire(handle);
        } finally {
            lock.lock();
            closing--;
            crowded = opened.size() + closing >= capacity;
            released.signalAll();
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
        entry.lastUsed = System.nanoTime();
        if (entry.users.decrementAndGet() == 0 && waiting > 0) {
            lock.lock();
            try {
                released.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }

    private void close(Entry entry) throws IOException {
        FileHandle handle;
        lock.lock();
        try {
            entry.closed = true;
            unsynced.remove(entry);
            waiting++;
            try {
                while (entry.users.get() != NOT_OPEN && !entry.users.compareAndSet(0, NOT_OPEN)) {
                    released.awaitUninterruptibly();
                }
            } finally {
                waiting--;
            }
            handle = entry.handle;
            entry.handle = null;
            if (handle == null) {
                return;
            }
            opened.remove(entry);
            closing++;
        } finally {
            lock.unlock();
        }
        try {
            handle.close();
        } finally {
            lock.lock();
            try {
                closing--;
                crowded = opened.size() + closing >= capacity;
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
        private final AtomicInteger users = new AtomicInteger(NOT_OPEN);
        private volatile long lastUsed;
        private volatile boolean closed;

        private Entry(Path path) {
            this.path = path;
        }

        boolean isOpen() {
            return users.get() != NOT_OPEN;
        }

        private boolean lease() {
            for (int current = users.get(); current != NOT_OPEN; current = users.get()) {
                if (users.compareAndSet(current, current + 1)) {
                    return true;
                }
            }
            return false;
        }

        Path path() {
            return path;
        }

        <T> T call(FileHandle.Io<T> io) throws IOException {
            FileHandle leased = acquire(this, true);
            try {
                return leased.call(io);
            } finally {
                release(this);
            }
        }

        void read(FileHandle.Action action) throws IOException {
            FileHandle leased = acquire(this, false);
            try {
                leased.run(action);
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
                leased = acquire(this, true);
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

        private boolean unsettled() {
            forcing.lock();
            try {
                return durable < written.get();
            } finally {
                forcing.unlock();
            }
        }

        private void retire(FileHandle file) throws IOException {
            try (file) {
                if (failure == null && unsettled()) {
                    force(file);
                }
            } catch (NoSuchFileException e) {
                if (!closed) {
                    throw e;
                }
            }
        }
    }
}
