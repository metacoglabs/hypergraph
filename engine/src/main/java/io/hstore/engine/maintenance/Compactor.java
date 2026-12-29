// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine.maintenance;

import io.hstore.engine.HStoreException;
import io.hstore.engine.page.PageStore;
import io.hstore.engine.page.SegmentInfo;
import io.hstore.engine.page.SegmentState;
import io.hstore.engine.txn.CrashPoint;
import io.hstore.engine.txn.TransactionManager;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;

public final class Compactor {

    private static final System.Logger LOG = System.getLogger("hstore");
    private static final long ACTIVE_FRACTION = 4;

    public record Report(Map<Integer, Long> liveBytes, List<Integer> compacted, long generation, Optional<HStoreException.CorruptPage> unreadable) {

        public void rethrow() {
            unreadable.ifPresent(cause -> {
                throw cause;
            });
        }
    }

    private final TransactionManager transactions;
    private final PageStore pages;
    private final Checkpointer checkpointer;
    private final CrashPoint.Injector faults;
    private final Map<Integer, Long> retiredBeforeCheckpoint = new ConcurrentHashMap<>();
    private final Map<Integer, Long> keptBeforeCheckpoint = new ConcurrentHashMap<>();

    public Compactor(TransactionManager transactions, PageStore pages, Checkpointer checkpointer, CrashPoint.Injector faults) {
        this.transactions = transactions;
        this.pages = pages;
        this.checkpointer = checkpointer;
        this.faults = faults;
    }

    public boolean worthwhile(double liveThreshold) {
        return !pages.releasesPending() && (!victims(pages.liveBytes(), liveThreshold, false).isEmpty()
                || activeMostlyDead(liveThreshold, pages.segmentBytes() / ACTIVE_FRACTION));
    }

    private void sealActiveIfMostlyDead(double liveThreshold, long minimumBytes) {
        if (activeMostlyDead(liveThreshold, minimumBytes)) {
            pages.sealActive(pages.activeSegment());
        }
    }

    private boolean activeMostlyDead(double liveThreshold, long minimumBytes) {
        int active = pages.activeSegment();
        return pages.segments().stream()
                .filter(segment -> segment.id() == active && segment.bytes() > 0 && segment.bytes() >= minimumBytes)
                .anyMatch(segment -> pages.liveBytes().getOrDefault(segment.id(), 0L) < segment.bytes() * liveThreshold);
    }

    private List<Integer> victims(Map<Integer, Long> liveBytes, double liveThreshold, boolean retryKept) {
        int active = pages.activeSegment();
        long checkpoints = checkpointer.completed();
        return pages.segments().stream()
                .filter(segment -> retryKept || checkpoints > keptBeforeCheckpoint.getOrDefault(segment.id(), -1L))
                .filter(segment -> segment.state() == SegmentState.SEALED && segment.id() != active && pages.settled(segment.id()))
                .filter(segment -> liveBytes.getOrDefault(segment.id(), 0L) < segment.bytes() * liveThreshold)
                .sorted(Comparator.comparingDouble(segment -> (double) liveBytes.getOrDefault(segment.id(), 0L) / Math.max(1, segment.bytes())))
                .map(SegmentInfo::id)
                .toList();
    }

    public Report compact(double liveThreshold) {
        return compact(liveThreshold, Integer.MAX_VALUE);
    }

    public Report compact(double liveThreshold, int maxVictims) {
        if (pages.releasesPending()) {
            return new Report(pages.liveBytes(), List.of(), transactions.current().id(), Optional.empty());
        }
        sealActiveIfMostlyDead(liveThreshold, maxVictims == Integer.MAX_VALUE ? 0 : pages.segmentBytes() / ACTIVE_FRACTION);
        Map<Integer, Long> liveBytes = pages.liveBytes();
        List<Integer> emptied = new ArrayList<>();
        HStoreException.CorruptPage unreadable = null;
        RuntimeException failure = null;
        for (int victim : victims(liveBytes, liveThreshold, maxVictims == Integer.MAX_VALUE)) {
            if (emptied.size() == maxVictims) {
                break;
            }
            pages.transition(victim, SegmentState.COMPACTING, 0);
            boolean empty = false;
            try {
                empty = pages.evacuate(victim).emptied();
                if (!empty) {
                    LOG.log(System.Logger.Level.WARNING, "segment {0} is kept: it holds pages that cannot be read. They may belong to "
                            + "a load that never committed, to retained history, or to a commit that no checkpoint has counted yet", victim);
                }
            } catch (HStoreException.CorruptPage e) {
                unreadable = unreadable == null ? e : unreadable;
            } catch (RuntimeException e) {
                pages.transition(victim, SegmentState.SEALED, 0);
                failure = e;
                break;
            }
            if (empty) {
                emptied.add(victim);
                keptBeforeCheckpoint.remove(victim);
            } else {
                pages.transition(victim, SegmentState.SEALED, 0);
                keptBeforeCheckpoint.put(victim, checkpointer.completed());
            }
        }
        if (!emptied.isEmpty()) {
            faults.reach(CrashPoint.COMPACTION_MOVE);
        }
        long retiredAt = transactions.current().id();
        long checkpoints = checkpointer.completed();
        emptied.forEach(id -> {
            pages.transition(id, SegmentState.RETIRED, retiredAt);
            retiredBeforeCheckpoint.put(id, checkpoints);
        });
        if (!emptied.isEmpty()) {
            faults.reach(CrashPoint.COMPACTION_RETIRE);
        }
        if (failure != null) {
            throw failure;
        }
        return new Report(liveBytes, emptied, retiredAt, Optional.ofNullable(unreadable));
    }

    public List<Integer> reclaim() {
        OptionalLong pinned = transactions.oldestPinned();
        long checkpoints = checkpointer.completed();
        Map<Integer, Long> liveBytes = pages.liveBytes();
        List<Integer> reclaimable = pages.segments().stream()
                .filter(segment -> segment.state() == SegmentState.RETIRED)
                .filter(segment -> !liveBytes.containsKey(segment.id()))
                .filter(segment -> pinned.isEmpty() || pinned.getAsLong() > segment.retiredAt())
                .filter(segment -> checkpoints > retiredBeforeCheckpoint.getOrDefault(segment.id(), -1L))
                .map(SegmentInfo::id)
                .toList();
        reclaimable.forEach(id -> {
            pages.delete(id);
            retiredBeforeCheckpoint.remove(id);
        });
        return reclaimable;
    }
}
