// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine.maintenance;

import io.hstore.engine.HStoreException;
import io.hstore.engine.catalog.Branch;
import io.hstore.engine.catalog.CatalogImage;
import io.hstore.engine.catalog.CatalogStore;
import io.hstore.engine.catalog.Generation;
import io.hstore.engine.catalog.RootVector;
import io.hstore.engine.catalog.SlotRegistry;
import io.hstore.engine.feed.ChangeFeed;
import io.hstore.engine.page.Checksums;
import io.hstore.engine.page.PageAddress;
import io.hstore.engine.page.PageHeader;
import io.hstore.engine.page.PageStore;
import io.hstore.engine.tree.NodeSource;
import io.hstore.engine.tree.WriteScope;
import io.hstore.engine.txn.ChangeLog;
import io.hstore.engine.wal.WalRecord;
import io.hstore.engine.wal.WriteAheadLog;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

public final class Recovery {

    public record Outcome(CatalogImage image, List<Generation> replayed, int discardedTransactions, int discardedCommits) {

        public int replayedCommits() {
            return replayed.size();
        }
    }

    private static final System.Logger LOG = System.getLogger("hstore.recovery");

    private Recovery() {
    }

    public static CatalogImage discover(CatalogStore catalog) {
        return catalog.restore().orElseGet(CatalogImage::initial);
    }

    public static Outcome recover(CatalogImage checkpoint, WriteAheadLog wal, PageStore pages, ChangeFeed feed, SlotRegistry slots,
                                  NodeSource source) {
        Map<Long, List<WalRecord>> pending = new HashMap<>();
        List<WalRecord.Commit> commits = new ArrayList<>();
        long[] highestTxn = {0};
        wal.requireFrom(checkpoint.checkpointLsn());
        wal.read(checkpoint.checkpointLsn()).forEach(positioned -> {
            highestTxn[0] = Math.max(highestTxn[0], positioned.record().txnId());
            switch (positioned.record()) {
                case WalRecord.Commit commit -> commits.add(commit);
                case WalRecord.Abort abort -> pending.remove(abort.txnId());
                case WalRecord.Checkpoint _ -> {
                }
                case WalRecord record -> pending.computeIfAbsent(record.txnId(), _ -> new ArrayList<>()).add(record);
            }
        });
        Generation generation = checkpoint.current();
        List<Generation> history = new ArrayList<>(checkpoint.history());
        history.add(generation);
        List<Generation> replayed = new ArrayList<>();
        int discarded = 0;
        for (WalRecord.Commit commit : commits) {
            List<WalRecord> records = pending.remove(commit.txnId());
            if (commit.generation() <= generation.id()) {
                continue;
            }
            List<WalRecord> body = records == null ? List.of() : records;
            body.forEach(record -> place(record, pages));
            if (discarded > 0 || !intact(body, pages)) {
                if (discarded == 0) {
                    LOG.log(System.Logger.Level.WARNING, "durable prefix ends before generation {0}: transaction {1} references pages that never reached storage",
                            commit.generation(), commit.txnId());
                }
                discarded++;
                continue;
            }
            generation = redo(generation, commit, body, pages, feed, slots, source);
            history.add(generation);
            replayed.add(generation);
        }
        if (generation.nextTxn() <= highestTxn[0]) {
            generation = new Generation(generation.id(), generation.wallTime(), generation.txnId(), generation.nextAtom(),
                    highestTxn[0] + 1, generation.branches());
            history.set(history.size() - 1, generation);
        }
        pages.sync();
        feed.truncateAfter(generation.id());
        feed.sync();
        CatalogImage recovered = new CatalogImage(generation, history, pages.segments(), wal.end(), feed.size());
        LOG.log(System.Logger.Level.INFO, "recovered generation {0}: replayed {1} commits from lsn {2}, discarded {3} unfinished transactions and {4} non-durable commits",
                generation.id(), replayed.size(), checkpoint.checkpointLsn(), pending.size(), discarded);
        return new Outcome(recovered, List.copyOf(replayed), pending.size(), discarded);
    }

    private static void place(WalRecord record, PageStore pages) {
        switch (record) {
            case WalRecord.Page(long _, long pageId, long address, byte[] image) ->
                    place(pageId, address, image.length, Checksums.crc32c(MemorySegment.ofArray(image)), pages);
            case WalRecord.PageRef(long _, long pageId, long address, int length, int checksum) -> place(pageId, address, length, checksum, pages);
            default -> {
            }
        }
    }

    private static void place(long pageId, long logged, int length, int checksum, PageStore pages) {
        long known = pages.addressOrNone(pageId);
        boolean moved = known != PageAddress.NONE && known != logged && holds(pageId, length, checksum, pages);
        pages.place(pageId, moved ? known : logged);
    }

    private static boolean holds(long pageId, int length, int checksum, PageStore pages) {
        try {
            MemorySegment page = pages.read(pageId);
            PageHeader.verify(page, pageId);
            return page.byteSize() >= length && Checksums.crc32c(page, 0, length) == checksum;
        } catch (HStoreException.CorruptPage _) {
            return false;
        }
    }

    private static boolean intact(List<WalRecord> records, PageStore pages) {
        for (WalRecord record : records) {
            if (record instanceof WalRecord.PageRef(long _, long pageId, long _, int length, int checksum)) {
                if (!holds(pageId, length, checksum, pages)) {
                    return false;
                }
                pages.rewrite(pageId, length);
            }
        }
        return true;
    }

    private static Generation redo(Generation base, WalRecord.Commit commit, List<WalRecord> records,
                                   PageStore pages, ChangeFeed feed, SlotRegistry slots, NodeSource source) {
        Map<Integer, Branch> branches = new TreeMap<>(base.branches());
        List<WalRecord> metaFirst = Stream.concat(records.stream().filter(WalRecord.BranchMeta.class::isInstance),
                records.stream().filter(record -> !(record instanceof WalRecord.BranchMeta))).toList();
        for (WalRecord record : metaFirst) {
            switch (record) {
                case WalRecord.Page(long _, long pageId, long _, byte[] image) -> pages.write(pageId, MemorySegment.ofArray(image));
                case WalRecord.BranchMeta(long _, int id, String name, int parent, long baseGeneration, long created, Branch.State state) -> {
                    RootVector roots = state != Branch.State.ACTIVE ? RootVector.EMPTY
                            : branches.containsKey(id) ? branches.get(id).roots() : branches.get(parent).roots();
                    branches.put(id, new Branch(id, name, parent, baseGeneration, created, state, roots));
                }
                case WalRecord.Changes(long _, int branch, byte[] payload) -> {
                    Branch target = branches.get(branch);
                    WriteScope scope = new WriteScope();
                    branches.put(branch, target.withRoots(ChangeLog.apply(target.roots(), payload, slots, source, scope)));
                    scope.freeze();
                }
                case WalRecord.Root(long _, int branch, int slot, var root) -> {
                    Branch target = branches.get(branch);
                    branches.put(branch, target.withRoots(target.roots().with(slot, root)));
                }
                case WalRecord.Feed(long _, byte[] payload) -> feed.appendEncoded(payload);
                case WalRecord.Begin _, WalRecord.PageRef _, WalRecord.Commit _, WalRecord.Abort _, WalRecord.Checkpoint _ -> {
                }
            }
        }
        return new Generation(commit.generation(), commit.wallTime(), commit.txnId(),
                Math.max(base.nextAtom(), commit.nextAtom()), Math.max(base.nextTxn(), commit.nextTxn()), branches);
    }
}
