// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.db.payload;

import io.hstore.engine.HStoreException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PayloadStoreTest {

    @TempDir
    Path directory;

    private static byte[] text(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void aFailedSyncIsNotForgottenByTheNextOne() {
        AtomicBoolean failing = new AtomicBoolean();
        PayloadStore store = PayloadStore.open(directory, channel -> {
            if (failing.getAndSet(false)) {
                throw new IOException("injected");
            }
            channel.force(false);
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
}
