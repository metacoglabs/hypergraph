// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine;

import io.hstore.engine.topology.Incidence;
import io.hstore.engine.txn.CrashPoint;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertTrue;

class PageNumberCrashTest {

    @TempDir
    Path directory;

    @ParameterizedTest
    @EnumSource(value = CrashPoint.class, names = {"CHECKPOINT_PAGES", "CHECKPOINT_CATALOG", "CHECKPOINT_JOURNAL", "CHECKPOINT_REBIND",
            "WAL_APPEND", "COMMIT_APPEND", "WAL_SYNC"})
    void aCrashWhileNumbersAreBeingReusedLosesNothing(CrashPoint point) {
        for (int seed = 0; seed < 4; seed++) {
            Path home = directory.resolve("crash-" + seed);
            TreeSet<Long> model = new TreeSet<>();
            Random random = new Random(seed);
            AtomicBoolean armed = new AtomicBoolean();
            long edge;
            try (StorageEngine prepared = StorageEngine.open(home, PageNumberReuseTest.unsynced())) {
                edge = PageNumberReuseTest.loaded(prepared, model);
                for (int round = 0; round < 10; round++) {
                    PageNumberReuseTest.rewrite(prepared, edge, model, random);
                    prepared.checkpoint();
                }
            }
            StorageEngine engine = StorageEngine.open(home, PageNumberReuseTest.options().withFaults(reached -> {
                if (reached == point && armed.get()) {
                    throw new CrashPoint.SimulatedCrash(reached);
                }
            }));
            for (int round = 0; round < 3; round++) {
                PageNumberReuseTest.rewrite(engine, edge, model, random);
                engine.checkpoint();
            }
            PageNumberReuseTest.rewrite(engine, edge, model, random);
            TreeSet<Long> before = new TreeSet<>(model);
            TreeSet<Long> flipped = new TreeSet<>();
            random.longs(200, 0, 8_000).forEach(flipped::add);
            TreeSet<Long> after = new TreeSet<>(model);
            PageNumberReuseTest.flipInModel(after, flipped);
            boolean acknowledged = false;
            armed.set(true);
            try {
                PageNumberReuseTest.flip(engine, edge, model, flipped);
                acknowledged = true;
                engine.checkpoint();
            } catch (CrashPoint.SimulatedCrash expected) {
                assertTrue(expected.getMessage().contains(point.name()), expected.toString());
            }
            armed.set(false);
            engine.halt();
            for (int reopen = 0; reopen < 3; reopen++) {
                try (StorageEngine recovered = StorageEngine.open(home, PageNumberReuseTest.options())) {
                    List<Long> found = recovered.read(snapshot -> snapshot.requireEdge(edge).stream().map(Incidence::member).toList());
                    if (reopen == 0) {
                        assertTrue(found.equals(List.copyOf(after)) || !acknowledged && found.equals(List.copyOf(before)), "wrong data after " + point);
                        model = new TreeSet<>(found);
                    }
                    PageNumberReuseTest.assertMembers(recovered, edge, model);
                    PageNumberReuseTest.rewrite(recovered, edge, model, random);
                    recovered.checkpoint();
                    recovered.verifyReferences();
                }
            }
        }
    }
}
