// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.db.payload;

import io.hstore.db.DatabaseOptions;
import io.hstore.db.HypergraphDatabase;
import io.hstore.db.query.Session;
import io.hstore.engine.HStoreException;
import io.hstore.engine.txn.CrashPoint;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PayloadStoreTest {

    private static final long LIMIT = 1L << 20;

    @TempDir
    Path directory;

    private static byte[] text(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void aFailedSyncIsNotForgottenByTheNextOne() {
        AtomicBoolean failing = new AtomicBoolean();
        PayloadStore store = PayloadStore.open(directory, LIMIT, file -> {
            if (failing.getAndSet(false)) {
                throw new IOException("injected");
            }
            file.sync(false);
        });
        long kept = store.write(text("kept"));
        store.sync();
        store.write(text("unsure"));
        failing.set(true);
        assertThrows(HStoreException.class, store::sync);
        assertThrows(HStoreException.class, store::sync);
        assertThrows(HStoreException.class, () -> store.write(text("refused")));
        assertEquals("kept", store.readText(kept));
        assertThrows(HStoreException.class, store::close);
        try (PayloadStore reopened = PayloadStore.open(directory)) {
            assertEquals("kept", reopened.readText(kept));
            assertEquals("new", reopened.readText(reopened.write(text("new"))));
        }
    }

    @Test
    void aSyncWaitsForTheOneAlreadyRunningAndSharesItsFailure() throws Exception {
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        PayloadStore store = PayloadStore.open(directory, LIMIT, _ -> {
            inside.countDown();
            awaitQuietly(release);
            throw new IOException("injected");
        });
        store.write(text("first"));
        store.write(text("second"));
        FutureTask<Void> first = new FutureTask<>(store::sync, null);
        FutureTask<Void> second = new FutureTask<>(store::sync, null);
        Thread.ofPlatform().start(first);
        inside.await();
        Thread.ofPlatform().start(second);
        assertThrows(TimeoutException.class, () -> second.get(300, TimeUnit.MILLISECONDS));
        release.countDown();
        assertThrows(ExecutionException.class, first::get);
        assertThrows(ExecutionException.class, second::get);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aSyncSharesTheFailureOfAnEraseOrANewFile(boolean erase) throws Exception {
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean failing = new AtomicBoolean();
        PayloadStore store = PayloadStore.open(directory, 64, file -> {
            if (failing.getAndSet(false)) {
                inside.countDown();
                awaitQuietly(release);
                throw new IOException("injected");
            }
            file.sync(false);
        });
        long abandoned = store.write(text("abandoned"));
        store.sync();
        store.write(text("committed"));
        failing.set(true);
        FutureTask<Long> other = new FutureTask<>(() -> erase ? store.erase(abandoned) : store.write(text("x".repeat(60))));
        Thread.ofPlatform().start(other);
        inside.await();
        FutureTask<Void> commit = new FutureTask<>(store::sync, null);
        Thread.ofPlatform().start(commit);
        assertThrows(TimeoutException.class, () -> commit.get(300, TimeUnit.MILLISECONDS));
        release.countDown();
        assertThrows(ExecutionException.class, other::get);
        assertThrows(ExecutionException.class, commit::get);
    }

    @Test
    void anErrorDuringASyncIsNotForgotten() {
        AtomicBoolean failing = new AtomicBoolean(true);
        PayloadStore store = PayloadStore.open(directory, LIMIT, file -> {
            if (failing.getAndSet(false)) {
                throw new OutOfMemoryError("injected");
            }
            file.sync(false);
        });
        long written = store.write(text("unsure"));
        assertThrows(OutOfMemoryError.class, store::sync);
        assertThrows(HStoreException.class, store::sync);
        assertThrows(HStoreException.class, () -> store.erase(written));
    }

    @Test
    void anInterruptedThreadCanStillWriteAndSync() {
        try (PayloadStore store = PayloadStore.open(directory)) {
            Thread.currentThread().interrupt();
            long written = store.write(text("kept"));
            store.sync();
            assertEquals("kept", store.readText(written));
            assertTrue(Thread.interrupted());
        }
    }

    @Test
    void aCommitWhosePayloadSyncFailsReleasesItsTransaction() {
        HypergraphDatabase database = HypergraphDatabase.open(directory);
        Session session = new Session(database);
        session.execute("BEGIN");
        database.payloads().fail(new IOException("injected"));
        assertThrows(HStoreException.class, () -> session.execute("COMMIT"));
        assertTrue(database.engine().transactions().oldestPinned().isEmpty());
        assertThrows(HStoreException.class, database::close);
        HypergraphDatabase.open(directory).close();
    }

    @Test
    void aDocumentWhoseCommitFailedAfterReachingTheLogKeepsItsText() {
        AtomicInteger commitsUntilFailure = new AtomicInteger();
        DatabaseOptions options = DatabaseOptions.defaults();
        HypergraphDatabase database = HypergraphDatabase.open(directory, options.withEngine(options.engine().withFaults(point -> {
            if (point == CrashPoint.FEED_APPEND && commitsUntilFailure.getAndDecrement() == 1) {
                throw HStoreException.io("injected", new IOException("injected"));
            }
        })));
        Session session = new Session(database);
        session.executeAll("CREATE NODE TYPE Note; INSERT NODE Note 'plan' AS $doc;");
        long document = session.variables().get("doc");
        commitsUntilFailure.set(2);
        assertThrows(HStoreException.class, () -> session.execute("REVISE $doc MARKDOWN '# Plan\nUse HStore.\n'"));
        assertThrows(HStoreException.class, database::close);
        try (HypergraphDatabase reopened = HypergraphDatabase.open(directory); Session reader = new Session(reopened)) {
            var revision = reader.execute("REVISION OF @" + document);
            assertEquals(1, revision.rows().size());
            assertTrue(revision.rows().getFirst().get(revision.columns().indexOf("markdown")).render().contains("Use HStore."));
        }
    }

    private static void awaitQuietly(CountDownLatch latch) throws IOException {
        try {
            latch.await();
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
    }
}
