// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine.page;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.SyncFailedException;
import java.io.UncheckedIOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

public final class FileHandle implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger("hstore.storage");
    private static final boolean WINDOWS = File.separatorChar == '\\';
    private static final ExecutorService SYNCS = Executors.newCachedThreadPool(Thread.ofPlatform().daemon().name("hstore-sync-", 0).factory());
    private static final Duration OPEN_WAIT = Duration.ofSeconds(5);
    private static final Duration OPEN_PAUSE = Duration.ofMillis(20);
    private static final int MAX_REOPENS = 64;
    private static final int REWRITE_BYTES = 1 << 20;

    @FunctionalInterface
    public interface Io<T> {
        T apply(FileChannel channel) throws IOException;
    }

    @FunctionalInterface
    public interface Action {
        void run(FileChannel channel) throws IOException;
    }

    @FunctionalInterface
    interface Channels {
        FileChannel open(Path path, OpenOption... options) throws IOException;

        default void forced(Path path) {
        }
    }

    static volatile Channels channels = FileChannel::open;

    private final Path path;
    private final ReentrantLock reopening = new ReentrantLock();
    private volatile FileChannel channel;
    private volatile boolean closed;
    private volatile UncheckedIOException syncFailure;

    private FileHandle(Path path, FileChannel channel) {
        this.path = path;
        this.channel = channel;
    }

    public static FileHandle open(Path path) throws IOException {
        return new FileHandle(path, channel(path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE));
    }

    public static FileChannel channel(Path path, OpenOption... options) throws IOException {
        return channels.open(path, options);
    }

    public static void write(FileChannel channel, ByteBuffer bytes) throws IOException {
        while (bytes.hasRemaining()) {
            channel.write(bytes);
        }
    }

    public static void createDirectories(Path directory) throws IOException {
        Path leaf = directory.toAbsolutePath();
        Path existing = leaf.getParent();
        while (existing.getParent() != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        Files.createDirectories(leaf);
        for (Path path = leaf; path != null; path = path.equals(existing) ? null : path.getParent()) {
            syncDirectory(path);
        }
    }

    public static void sync(Path path, boolean metadata) throws IOException {
        isolated(() -> {
            FileChannel own = opened(path, StandardOpenOption.WRITE);
            force(own, metadata);
            return null;
        });
    }

    public void sync(boolean metadata) throws IOException {
        if (closed) {
            throw new ClosedChannelException();
        }
        sync(path, metadata);
    }

    private static FileChannel opened(Path path, OpenOption option) throws IOException {
        long deadline = System.nanoTime() + OPEN_WAIT.toNanos();
        while (true) {
            try {
                return channel(path, option);
            } catch (NoSuchFileException | AccessDeniedException e) {
                throw e;
            } catch (FileSystemException e) {
                if (System.nanoTime() - deadline > 0) {
                    throw e;
                }
                LockSupport.parkNanos(OPEN_PAUSE.toNanos());
            }
        }
    }

    private static void force(FileChannel own, boolean metadata) throws SyncFailedException {
        try (own) {
            own.force(metadata);
        } catch (IOException failure) {
            throw syncFailed(failure);
        }
    }

    private static void isolated(Callable<Void> work) throws IOException {
        Future<Void> running;
        try {
            running = SYNCS.submit(work);
        } catch (RuntimeException | Error failure) {
            throw syncFailed(new IOException("cannot start a sync", failure));
        }
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    running.get();
                    return;
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (ExecutionException e) {
                    switch (e.getCause()) {
                        case SyncFailedException failure -> throw syncFailed(failure);
                        case IOException failure -> throw failure;
                        case RuntimeException failure -> throw failure;
                        case Error failure -> throw failure;
                        default -> throw new IOException(e.getCause());
                    }
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public static boolean isSyncFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SyncFailedException) {
                return true;
            }
        }
        return false;
    }

    private static SyncFailedException syncFailed(IOException cause) {
        SyncFailedException failure = new SyncFailedException(cause.getMessage());
        failure.initCause(cause);
        return failure;
    }

    public static void syncDirectory(Path directory) throws IOException {
        if (WINDOWS) {
            return;
        }
        try {
            isolated(() -> {
                FileChannel listing;
                try {
                    listing = opened(directory, StandardOpenOption.READ);
                } catch (IOException failure) {
                    throw syncFailed(failure);
                }
                force(listing, true);
                return null;
            });
        } catch (SyncFailedException e) {
            if (!unsupported(e)) {
                throw e;
            }
            LOG.log(System.Logger.Level.DEBUG, "directory sync is not supported for " + directory, e);
        }
    }

    private static boolean unsupported(SyncFailedException failure) {
        String message = String.valueOf(failure.getMessage());
        return message.contains("Invalid argument") || message.contains("not supported");
    }

    public static <T> T uninterrupted(Supplier<T> work) {
        boolean interrupted = Thread.interrupted();
        try {
            return work.get();
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public <T> T call(Io<T> io) throws IOException {
        boolean interrupted = Thread.interrupted();
        try {
            for (int attempt = 0; ; attempt++) {
                FileChannel current = channel;
                try {
                    return io.apply(current);
                } catch (ClosedChannelException e) {
                    if (e instanceof ClosedByInterruptException) {
                        interrupted |= Thread.interrupted();
                    }
                    if (closed || attempt >= MAX_REOPENS) {
                        throw e;
                    }
                    reopen(current);
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public void run(Action action) throws IOException {
        call(channel -> {
            action.run(channel);
            return null;
        });
    }

    public boolean isOpen() {
        return !closed;
    }

    public long size() throws IOException {
        return call(FileChannel::size);
    }

    public void rewrite(long length) throws IOException {
        run(channel -> {
            ByteBuffer buffer = ByteBuffer.allocate((int) Math.min(REWRITE_BYTES, length));
            for (long position = 0; position < length; ) {
                buffer.clear().limit((int) Math.min(buffer.capacity(), length - position));
                while (buffer.hasRemaining()) {
                    if (channel.read(buffer, position + buffer.position()) < 0) {
                        throw new EOFException(path + " ends before " + length);
                    }
                }
                buffer.flip();
                while (buffer.hasRemaining()) {
                    channel.write(buffer, position + buffer.position());
                }
                position += buffer.limit();
            }
        });
    }

    void force(MemorySegment... mappings) {
        if (syncFailure != null) {
            throw syncFailure;
        }
        try {
            for (MemorySegment mapping : mappings) {
                mapping.force();
            }
            channels.forced(path);
        } catch (UncheckedIOException failure) {
            syncFailure = new UncheckedIOException("cannot sync " + path, syncFailed(failure.getCause()));
            throw syncFailure;
        }
    }

    private void reopen(FileChannel failed) throws IOException {
        reopening.lock();
        try {
            if (!closed && channel == failed) {
                channel = channel(path, StandardOpenOption.READ, StandardOpenOption.WRITE);
            }
        } finally {
            reopening.unlock();
        }
    }

    @Override
    public void close() throws IOException {
        reopening.lock();
        try {
            closed = true;
            channel.close();
        } finally {
            reopening.unlock();
        }
    }
}
