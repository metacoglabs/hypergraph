// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.db;

import io.hstore.db.evidence.Provenance;
import io.hstore.db.payload.PayloadStore;
import io.hstore.db.property.PropertyIndexing;
import io.hstore.db.property.PropertySlots;
import io.hstore.db.schema.Schema;
import io.hstore.db.schema.SchemaSlots;
import io.hstore.db.security.Principal;
import io.hstore.db.memory.Documents;
import io.hstore.db.memory.Erasure;
import io.hstore.db.memory.TextRebuild;
import io.hstore.db.memory.Hierarchies;
import io.hstore.db.memory.HierarchySlots;
import io.hstore.db.memory.MemorySlots;
import io.hstore.db.memory.TextIndex;
import io.hstore.db.memory.VectorRecord;
import io.hstore.db.security.Quota.Usage;
import io.hstore.db.security.Security;
import io.hstore.db.security.Access;
import io.hstore.db.security.Scram;
import io.hstore.db.security.SignIns;
import io.hstore.db.security.TenantMemberships;
import io.hstore.db.semantic.Embedding;
import io.hstore.db.semantic.SemanticPlane;
import io.hstore.db.signal.Signals;
import io.hstore.db.stats.Statistics;
import io.hstore.db.temporal.StateBindings;
import io.hstore.db.hora.NestingIndexing;
import io.hstore.db.hora.NestingSlots;
import io.hstore.db.retrieve.SignatureIndexing;
import io.hstore.db.retrieve.SignatureSlots;
import io.hstore.db.temporal.ValidityIndexing;
import io.hstore.db.temporal.ValiditySlots;
import io.hstore.db.view.MaterializedViews;
import io.hstore.engine.HStoreException;
import io.hstore.engine.StorageEngine;
import io.hstore.engine.catalog.Branch;
import io.hstore.engine.catalog.Slot;
import io.hstore.engine.page.FileHandle;
import io.hstore.engine.tree.Entry;
import io.hstore.engine.txn.Derivation;
import io.hstore.engine.txn.Durability;
import io.hstore.engine.txn.Snapshot;
import io.hstore.engine.txn.Transaction;
import io.hstore.engine.txn.TxnOptions;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

public final class HypergraphDatabase implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger("hstore.security");
    private static final long LEGACY_WARNING_INTERVAL_NANOS = Duration.ofMinutes(10).toNanos();
    public static final String LEGACY_PASSWORD = "user \"{0}\" has a password stored by HStore 0.1, which cannot be used with SCRAM-SHA-256; "
            + "it can sign in once through Studio to convert it, or an administrator can set a new one with ALTER USER";

    private static final int MAX_ATTEMPTS = 8;

    private final DatabaseOptions options;
    private final PayloadStore payloads;
    private final Path scratch;
    private final StorageEngine engine;
    private final Schema schema;
    private final SemanticPlane semantic;
    private final Statistics statistics;
    private final MaterializedViews views;
    private final AutoCloseable hierarchies;
    private final SignIns signIns = new SignIns();
    private final Map<String, Integer> connections = new ConcurrentHashMap<>();
    private final Map<Integer, Integer> tenantConnections = new ConcurrentHashMap<>();
    private final byte[] scramSecret;
    private final Map<String, Long> legacyWarnings = new ConcurrentHashMap<>();
    private final ReentrantReadWriteLock erasureGate = new ReentrantReadWriteLock();
    private final AtomicLong deferredErasures = new AtomicLong(-1);
    private final Set<Transaction> purging = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private final Map<Transaction, List<Long>> unsettled = Collections.synchronizedMap(new WeakHashMap<>());
    private final TextIndex.Indexing textIndexing;
    private volatile Documents.Types memoryTypes = Documents.Types.NONE;

    private HypergraphDatabase(Path directory, DatabaseOptions options) {
        this.options = options;
        this.scratch = emptied(directory.resolve("scratch"));
        this.payloads = PayloadStore.open(directory.resolve("payload"));
        AtomicReference<Schema> schemaHolder = new AtomicReference<>();
        this.textIndexing = TextIndex.indexing(() -> payloads);
        List<Derivation> derivations = List.of(new PropertyIndexing(schemaHolder::get, () -> payloads), Signals.INDEXING,
                ValidityIndexing.INSTANCE, SignatureIndexing.INSTANCE, NestingIndexing.INSTANCE, textIndexing,
                VectorRecord.INDEXING, HierarchySlots.INDEXING);
        this.engine = StorageEngine.open(directory, options.engine().withExtensions(extensionSlots(), derivations));
        this.schema = new Schema(engine.dictionary());
        schemaHolder.set(schema);
        this.semantic = new SemanticPlane(engine, payloads, options.encoder(), directory.resolve("semantic"));
        engine.onCheckpoint(semantic::persist);
        this.memoryTypes = prepareMemory();
        engine.onCheckpointed(this::finishErasures);
        this.statistics = new Statistics(engine);
        this.views = new MaterializedViews(this);
        this.hierarchies = Hierarchies.maintain(this);
        this.scramSecret = prepareSignIns();
    }

    private Documents.Types prepareMemory() {
        Documents.Types known = read(reader -> Documents.types(reader.engineView(), schema));
        if (known.equals(Documents.Types.NONE)) {
            known = write(writer -> Documents.define(writer.transaction(), schema));
        }
        finishErasures();
        return known;
    }

    public Documents.Types memoryTypes() {
        return memoryTypes;
    }

    void erasureRequested(Transaction txn) {
        purging.add(txn);
    }

    void unsettled(Transaction txn, long payload) {
        unsettled.computeIfAbsent(txn, _ -> Collections.synchronizedList(new ArrayList<>())).add(payload);
    }

    private static Path emptied(Path directory) {
        try {
            if (Files.isDirectory(directory)) {
                try (Stream<Path> left = Files.walk(directory)) {
                    for (Path path : left.sorted(Comparator.reverseOrder()).toList()) {
                        if (!path.equals(directory)) {
                            Files.delete(path);
                        }
                    }
                }
            }
            FileHandle.createDirectories(directory);
            return directory;
        } catch (IOException failure) {
            throw HStoreException.io("cannot prepare the scratch directory " + directory, failure);
        }
    }

    public Path scratchDirectory() {
        return scratch;
    }

    public TextIndex.Indexing textIndexing() {
        return textIndexing;
    }

    public void abandon(Transaction txn) {
        List<Long> written = unsettled.remove(txn);
        if (written == null) {
            return;
        }
        for (long payload : written) {
            try {
                payloads.erase(payload);
                textIndexing.forget(payload);
            } catch (RuntimeException failure) {
                LOG.log(System.Logger.Level.WARNING, "could not erase a payload written by an abandoned transaction", failure);
            }
        }
    }

    public void finishErasures() {
        finishErasures(Long.MAX_VALUE);
    }

    public <T> T deferringErasures(Supplier<T> work) {
        erasureGate.readLock().lock();
        try {
            return work.get();
        } finally {
            erasureGate.readLock().unlock();
            long waiting = deferredErasures.getAndSet(-1);
            if (waiting >= 0) {
                try {
                    finishErasures(waiting);
                } catch (RuntimeException failure) {
                    deferredErasures.accumulateAndGet(waiting, Math::max);
                    LOG.log(System.Logger.Level.WARNING, "could not erase purged payloads after a text index rebuild; the next checkpoint tries again", failure);
                }
            }
        }
    }

    public int rebuildTextIndex(int branch, Principal principal) {
        principal.requireGlobal();
        return TextRebuild.run(this, branch).sections();
    }

    private void finishErasures(long durableGeneration) {
        if (!erasureGate.writeLock().tryLock()) {
            deferredErasures.accumulateAndGet(durableGeneration, Math::max);
            LOG.log(System.Logger.Level.DEBUG, "purged payloads are erased once the running text index rebuild ends");
            return;
        }
        try {
            eraseDurable(durableGeneration);
        } finally {
            erasureGate.writeLock().unlock();
        }
    }

    private void eraseDurable(long durableGeneration) {
        List<Entry<Erasure>> pending;
        try (Snapshot snapshot = durableGeneration == Long.MAX_VALUE ? engine.snapshot() : engine.snapshotAt(durableGeneration, Branch.MAIN)) {
            pending = snapshot.scan(MemorySlots.ERASURES).stream().toList();
        } catch (HStoreException.InvalidSchema released) {
            LOG.log(System.Logger.Level.DEBUG, "checkpoint generation {0} is no longer retained; erasures wait for the next checkpoint", durableGeneration);
            return;
        } catch (HStoreException failure) {
            LOG.log(System.Logger.Level.WARNING, "could not read which purged payloads to erase; the next checkpoint or open tries again", failure);
            return;
        }
        if (pending.isEmpty()) {
            return;
        }
        try {
            pending.forEach(entry -> {
                payloads.erase(entry.key());
                textIndexing.forget(entry.key());
            });
        } catch (RuntimeException failure) {
            LOG.log(System.Logger.Level.WARNING, "could not erase purged payloads; the next checkpoint or open tries again", failure);
            return;
        }
        try (Transaction txn = engine.begin(options.transaction())) {
            pending.forEach(entry -> txn.delete(MemorySlots.ERASURES, entry.key()));
            txn.commit();
        } catch (HStoreException.Conflict conflict) {
            LOG.log(System.Logger.Level.DEBUG, "another commit finished the pending erasures first");
        }
    }

    private byte[] prepareSignIns() {
        if (read(reader -> Security.scramSecret(reader.engineView())).isEmpty()) {
            write(writer -> {
                if (Security.scramSecret(writer.transaction()).isEmpty()) {
                    Security.createScramSecret(writer.transaction());
                }
                if (!TenantMemberships.checked(writer.transaction()) && writer.transaction().atoms().findAny().isEmpty()) {
                    TenantMemberships.markChecked(writer.transaction());
                }
                return null;
            });
        }
        return read(reader -> Security.scramSecret(reader.engineView())).orElseThrow();
    }

    public boolean tenantMembershipsChecked() {
        return read(reader -> TenantMemberships.checked(reader.engineView()));
    }

    public List<TenantMemberships.Crossing> repairTenantMemberships() {
        List<TenantMemberships.Crossing> removed = new ArrayList<>();
        for (int round = 0; round < 5 && (round == 0 || !TenantMemberships.find(engine).isEmpty()); round++) {
            for (Branch branch : engine.branches().stream().filter(Branch::isActive).toList()) {
                removed.addAll(write(options.transaction().onBranch(branch.id()), Principal.SYSTEM,
                        writer -> TenantMemberships.repair(writer.transaction(), branch.name())));
            }
        }
        if (!TenantMemberships.find(engine).isEmpty()) {
            throw HStoreException.invalid("memberships across tenants kept appearing while they were being removed; run the repair again");
        }
        write(writer -> {
            if (!TenantMemberships.checked(writer.transaction())) {
                TenantMemberships.markChecked(writer.transaction());
            }
            return null;
        });
        return removed;
    }

    public Scram.Server scram(Optional<byte[]> channelBinding) {
        return scram(channelBinding, _ -> { });
    }

    public Scram.Server scram(Optional<byte[]> channelBinding, Consumer<Security.User> used) {
        return new Scram.Server(name -> read(reader -> Security.user(reader.engineView(), name)).flatMap(user -> {
            if (Security.legacy(user)) {
                warnLegacy(user.name());
                return Optional.empty();
            }
            Optional<Scram.Verifier> verifier = Security.verifier(user);
            verifier.ifPresent(_ -> used.accept(user));
            return verifier;
        }), scramSecret, Security.ITERATIONS, channelBinding);
    }

    private void warnLegacy(String user) {
        long now = System.nanoTime();
        Long last = legacyWarnings.get(user);
        if (last == null || now - last > LEGACY_WARNING_INTERVAL_NANOS) {
            legacyWarnings.put(user, now);
            LOG.log(System.Logger.Level.WARNING, LEGACY_PASSWORD, user);
        }
    }

    public List<String> usersWithOldPasswords() {
        return read(reader -> Security.legacyUsers(reader.engineView()));
    }

    public SignIns signIns() {
        return signIns;
    }

    public void enter(Principal principal) {
        Access.Options limits = read(reader -> Access.options(reader.engineView(), principal.user()));
        int tenantLimit = read(reader -> Access.tenantConnectionLimit(reader.engineView(), principal.home()));
        synchronized (connections) {
            if (!principal.global()) {
                if (limits.connectionLimit() >= 0 && connections(principal.user()) >= limits.connectionLimit()) {
                    throw HStoreException.limit("too many connections for user " + principal.user() + " (connection limit "
                            + limits.connectionLimit() + ")");
                }
                if (tenantLimit >= 0 && tenantConnections(principal.home()) >= tenantLimit) {
                    throw HStoreException.limit("too many connections for tenant #" + principal.home() + " (connection limit "
                            + tenantLimit + ")");
                }
            }
            connections.merge(principal.user(), 1, Integer::sum);
            tenantConnections.merge(principal.home(), 1, Integer::sum);
        }
    }

    public boolean holds(Principal principal, Access.Privilege capability) {
        return principal.global() || principal.home() == Principal.DEFAULT_TENANT
                && read(reader -> Access.holds(reader.engineView(), principal.user(), capability));
    }

    public void rejoin(Principal principal) {
        synchronized (connections) {
            connections.merge(principal.user(), 1, Integer::sum);
            tenantConnections.merge(principal.home(), 1, Integer::sum);
        }
    }

    public void leave(Principal principal) {
        synchronized (connections) {
            connections.computeIfPresent(principal.user(), (_, count) -> count <= 1 ? null : count - 1);
            tenantConnections.computeIfPresent(principal.home(), (_, count) -> count <= 1 ? null : count - 1);
        }
    }

    public int tenantConnections(int tenant) {
        return tenantConnections.getOrDefault(tenant, 0);
    }

    public int connections(String user) {
        return connections.getOrDefault(user, 0);
    }

    public static List<Slot<?>> extensionSlots() {
        return Stream.of(SchemaSlots.ALL, PropertySlots.ALL, List.<Slot<?>>of(Embedding.EMBEDDINGS),
                        Provenance.SLOTS, StateBindings.SLOTS, Signals.SLOTS, MaterializedViews.SLOTS, Security.SLOTS,
                        ValiditySlots.SLOTS, SignatureSlots.SLOTS, NestingSlots.SLOTS, MemorySlots.SLOTS, TextIndex.SLOTS, VectorRecord.SLOTS,
                        HierarchySlots.SLOTS)
                .flatMap(List::stream)
                .toList();
    }

    public static HypergraphDatabase open(Path directory) {
        return open(directory, DatabaseOptions.defaults());
    }

    public static HypergraphDatabase open(Path directory, DatabaseOptions options) {
        return new HypergraphDatabase(directory, options);
    }

    public DatabaseOptions options() {
        return options;
    }

    public StorageEngine engine() {
        return engine;
    }

    public Schema schema() {
        return schema;
    }

    public PayloadStore payloads() {
        return payloads;
    }

    public SemanticPlane semantic() {
        return semantic;
    }

    public Statistics statistics() {
        return statistics;
    }

    public MaterializedViews views() {
        return views;
    }

    public Reader reader(Snapshot snapshot) {
        return reader(snapshot, Principal.SYSTEM);
    }

    public Reader reader(Snapshot snapshot, Principal principal) {
        return new Reader(this, snapshot, principal);
    }

    public Writer writer(Transaction transaction) {
        return writer(transaction, Principal.SYSTEM);
    }

    public Writer writer(Transaction transaction, Principal principal) {
        return new Writer(this, transaction, principal);
    }

    public <T> T read(Function<? super Reader, T> work) {
        return read(Branch.MAIN, Principal.SYSTEM, work);
    }

    public <T> T read(int branch, Function<? super Reader, T> work) {
        return read(branch, Principal.SYSTEM, work);
    }

    public <T> T read(int branch, Principal principal, Function<? super Reader, T> work) {
        try (Snapshot snapshot = engine.snapshot(branch)) {
            return work.apply(reader(snapshot, principal));
        }
    }

    public <T> T readAt(long generation, int branch, Function<? super Reader, T> work) {
        return readAt(generation, branch, Principal.SYSTEM, work);
    }

    public <T> T readAt(long generation, int branch, Principal principal, Function<? super Reader, T> work) {
        try (Snapshot snapshot = engine.snapshotAt(generation, branch)) {
            return work.apply(reader(snapshot, principal));
        }
    }

    public <T> T write(Function<? super Writer, T> work) {
        return write(options.transaction(), Principal.SYSTEM, work);
    }

    public <T> T write(TxnOptions txnOptions, Function<? super Writer, T> work) {
        return write(txnOptions, Principal.SYSTEM, work);
    }

    public TxnOptions transactionOptions(Principal principal) {
        long tenantPages = read(reader -> Security.quota(reader.engineView(), principal.tenant()).maxTransactionPages());
        return options.transaction().withMaxPages(Math.min(options.transactionPages(), tenantPages));
    }

    public long queryPageBudget(Principal principal) {
        long tenantPages = read(reader -> Security.quota(reader.engineView(), principal.tenant()).maxQueryPages());
        return Math.min(options.defaultQueryPages(), tenantPages);
    }

    public Optional<Principal> authenticate(String user, String password) {
        return authenticate(user, password, Optional.empty());
    }

    public Optional<Principal> authenticate(String user, String password, Optional<String> origin) {
        return signIn(user, password, origin).map(Security::principal);
    }

    public Optional<Security.User> signIn(String user, String password, Optional<String> origin) {
        return signIns.attempt(user, origin, () -> read(reader -> Security.signIn(reader.engineView(), user, password)))
                .map(found -> Security.legacy(found) ? convert(found, password) : found);
    }

    private Security.User convert(Security.User legacy, String password) {
        try {
            Security.User converted = write(writer -> Security.replaceLegacy(writer.transaction(), legacy, password));
            LOG.log(System.Logger.Level.INFO, "the password of user \"{0}\" is now stored as a SCRAM-SHA-256 verifier", legacy.name());
            return converted;
        } catch (HStoreException changed) {
            LOG.log(System.Logger.Level.INFO, "the password of user \"{0}\" changed while it was being converted: {1}", legacy.name(),
                    changed.getMessage());
            return legacy;
        }
    }

    void chargePayload(int tenant, long bytes) {
        write(TxnOptions.defaults(), Principal.SYSTEM, writer -> {
            Security.charge(writer.transaction(), tenant, new Usage(0, 0, bytes));
            return null;
        });
    }

    public boolean requiresAuthentication() {
        return read(reader -> Security.hasUsers(reader.engineView()));
    }

    public <T> T write(TxnOptions txnOptions, Principal principal, Function<? super Writer, T> work) {
        principal.requireWrite();
        for (int attempt = 1; ; attempt++) {
            try (Transaction txn = engine.begin(txnOptions)) {
                T result;
                try {
                    result = work.apply(writer(txn, principal));
                } catch (RuntimeException failed) {
                    purging.remove(txn);
                    abandon(txn);
                    throw failed;
                }
                commit(txn);
                return result;
            } catch (HStoreException.Conflict conflict) {
                if (attempt >= MAX_ATTEMPTS) {
                    throw conflict;
                }
                pause(attempt);
            }
        }
    }

    public void commit(Transaction txn) {
        try {
            payloads.sync();
            txn.commit();
        } catch (RuntimeException failed) {
            txn.abort();
            purging.remove(txn);
            if (failed instanceof HStoreException && !(failed instanceof HStoreException.TransientIo)) {
                abandon(txn);
            } else {
                unsettled.remove(txn);
            }
            throw failed;
        }
        unsettled.remove(txn);
        if (purging.remove(txn) && engine.options().durability() == Durability.SYNC) {
            finishErasures();
        }
    }

    private static void pause(int attempt) {
        try {
            Thread.sleep(Duration.ofMillis(ThreadLocalRandom.current().nextLong(1, 1L << Math.min(attempt, 6))));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw HStoreException.io("interrupted while retrying", e);
        }
    }

    @Override
    public void close() {
        try {
            hierarchies.close();
        } catch (Exception failure) {
            LOG.log(System.Logger.Level.WARNING, "could not stop hierarchy maintenance", failure);
        }
        views.close();
        statistics.close();
        semantic.close();
        try (payloads) {
            engine.close();
        }
    }
}
