package org.gtlcore.gtlcore.integration.ae2.graph;

import appeng.api.config.Actionable;
import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.CalculationStrategy;
import appeng.api.networking.IGrid;
import appeng.api.networking.crafting.ICraftingProvider;
import appeng.api.networking.energy.IEnergyService;
import appeng.api.networking.security.IActionSource;
import appeng.api.networking.storage.IStorageService;
import appeng.api.stacks.KeyCounter;
import appeng.api.storage.MEStorage;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.me.service.CraftingService;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Items;

import org.cgse.core.PlanningBudget;
import org.cgse.core.PlanningScheduler;
import org.gtlcore.gtlcore.config.ConfigHolder;
import org.gtlcore.gtlcore.integration.ae2.InventorySnapshot;
import org.gtlcore.gtlcore.integration.ae2.InventorySnapshotVersion;
import org.gtlcore.gtlcore.integration.ae2.storage.TerminalCraftables;
import org.gtlcore.gtlcore.integration.ae2.storagegraph.StorageReadCheck;

import java.lang.reflect.Proxy;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;

/** Real server-thread capture and worker publication with a minimal external level and network. */
final class GraphCaptureCacheTest {
    private static final class Server extends DedicatedServer {
        private Server() { super(null, null, null, null, null, null, null, null); }
        private Thread owner;
        private LinkedBlockingQueue<Runnable> tasks;
        @Override public boolean isSameThread() { return Thread.currentThread() == owner; }
        @Override public void execute(Runnable task) { tasks.add(task); }
        @Override public net.minecraft.world.item.crafting.RecipeManager getRecipeManager() { return null; }
    }

    private static final class World extends ServerLevel {
        private World() { super(null, null, null, null, null, null, null, false, 0, List.of(), false, null); }
        private Server server;
        @Override public Server getServer() { return server; }
        @Override public net.minecraft.world.item.crafting.RecipeManager getRecipeManager() { return null; }
    }

    private static World world() throws Exception {
        // Only bypass external constructors which would start a server or load chunks.
        // The catalog, service, providers, registry and budget follow the ordinary capture route.
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        var allocate = (sun.misc.Unsafe) field.get(null);
        var world = (World) allocate.allocateInstance(World.class);
        world.server = (Server) allocate.allocateInstance(Server.class);
        world.server.owner = Thread.currentThread();
        world.server.tasks = new LinkedBlockingQueue<>();
        return world;
    }

    private static <T> T endpoint(Class<T> type, java.lang.reflect.InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private static final class Service extends CraftingService implements GraphRequestTracker, TerminalCraftables {
        final List<IPatternDetails> patterns;
        final Set<AEKey> emitters;
        final RegisteredPatternIndex registered = new RegisteredPatternIndex();
        final ICraftingProvider provider = endpoint(ICraftingProvider.class, (p, m, args) -> switch (m.getName()) {
            case "getPatternPriority" -> 10;
            case "isBusy" -> false;
            default -> throw new AssertionError(m);
        });

        Service(IStorageService storage, List<IPatternDetails> patterns, Set<AEKey> emitters) {
            super(null, storage, endpoint(IEnergyService.class, (p, m, args) -> null));
            this.patterns = List.copyOf(patterns);
            this.emitters = Set.copyOf(emitters);
            for (var pattern : patterns) registered.changed(pattern, true);
        }

        @Override public void gtlcore$expectGraphOutput(AEKey key) { throw new AssertionError("Capture submitted work"); }
        @Override public Set<AEKey> gtlcore$terminalCraftables() { return emitters; }
        @Override public ByproductPatternIndex gtlcore$patternSources() { return registered.view(); }
        @Override public Collection<IPatternDetails> getCraftingFor(AEKey key) {
            return patterns.stream().filter(pattern -> pattern.getPrimaryOutput().what().equals(key)).toList();
        }
        @Override public Iterable<ICraftingProvider> getProviders(IPatternDetails request) {
            return patterns.contains(request) ? List.of(provider) : List.of();
        }
        @Override public boolean canEmitFor(AEKey key) { return emitters.contains(key); }
    }

    private interface Storage extends IStorageService, InventorySnapshotVersion {}

    private final KeyCounter counts = new KeyCounter();
    private final InventorySnapshot.Publisher inventory = new InventorySnapshot.Publisher();
    private long revision;
    private final GtlPatternCatalog owner = new GtlPatternCatalog();
    private final World world;
    private final IGrid grid;
    private final Service service;
    private final AEKey target;

    GraphCaptureCacheTest(List<IPatternDetails> patterns, Set<AEKey> emitters) throws Exception {
        world = world();
        target = patterns.get(0).getPrimaryOutput().what();
        var store = endpoint(MEStorage.class, (p, m, args) -> switch (m.getName()) {
            case "extract" -> {
                if (args[2] != Actionable.SIMULATE) throw new AssertionError("Planning consumed inventory");
                yield Math.min((long) args[1], counts.get((AEKey) args[0]));
            }
            case "hashCode" -> System.identityHashCode(p);
            case "equals" -> p == args[0];
            default -> throw new AssertionError(m);
        });
        var storage = endpoint(Storage.class, (p, m, args) -> switch (m.getName()) {
            case "addGlobalStorageProvider" -> null;
            case "getInventory" -> store;
            case "getCachedInventory" -> counts;
            case "gtlcore$inventorySnapshot" -> inventory.current();
            case "gtlcore$inventorySnapshotVersion" -> revision;
            case "gtlcore$physicalCheck" -> StorageReadCheck.NONE;
            default -> throw new AssertionError(m);
        });
        service = new Service(storage, patterns, emitters);
        grid = endpoint(IGrid.class, (p, m, args) -> switch (m.getName()) {
            case "getStorageService" -> storage;
            case "getCraftingService" -> service;
            default -> throw new AssertionError(m);
        });
    }

    void stock(AEKey key, long amount) {
        counts.set(key, amount);
        var delta = new InventorySnapshot.Changes();
        delta.add(key, amount);
        inventory.publish(delta);
        revision++;
    }

    AeGraphPlan plan(long amount, CalculationStrategy strategy, AeGraphPlan previous, IntConsumer beforeReview) throws Exception {
        var source = endpoint(IActionSource.class, (p, m, args) -> Optional.empty());
        var request = (GraphPlanningRequest) CraftingEngineRouter.begin(owner, grid, service, world,
                CraftingEngineRouter.submissionRefresh(source, previous), target, amount, strategy);
        int reviews = 0;
        try {
            long start = System.nanoTime();
            while (!request.isDone() && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10)) {
                if (GraphSnapshots.idle(net.minecraft.Util.getMillis() + 20)) continue;
                var task = world.server.tasks.poll(10, TimeUnit.MILLISECONDS);
                if (task != null) {
                    beforeReview.accept(++reviews);
                    task.run();
                }
            }
            var plan = (AeGraphPlan) request.get(1, TimeUnit.SECONDS);
            if (plan.fallback()) throw new AssertionError("Unexpected fallback");
            // Real snapshot bytes stay on the completed budget as provenance. The
            // account owning them must release the full global pool before delivery.
            var probe = CraftingEngineRouter.planningBudget(1);
            try { probe.reserve((long) ConfigHolder.INSTANCE.ae.ae2GraphGlobalMemoryMiB << 20); }
            finally { probe.closeMemory(); }
            return plan;
        } finally { request.cancel(false); }
    }

    static void run(IPatternDetails pattern) throws Exception {
        var previous = ConfigHolder.INSTANCE;
        try {
            ConfigHolder.INSTANCE = new ConfigHolder();
            var fixture = new GraphCaptureCacheTest(List.of(pattern), Set.of());
            fixture.refresh(PatternFingerprint.of(pattern));
            fixture.inFlightInvalidation(PatternFingerprint.of(pattern));
            fixture.pressure();
        } finally { ConfigHolder.INSTANCE = previous; }
    }

    private GtlPatternCatalog.Snapshot capture(boolean byproducts, Set<AEKey> recovery, boolean hit) {
        ConfigHolder.INSTANCE.ae.ae2GraphDiscoverByproducts = byproducts;
        var budget = new PlanningBudget(0, 1_000_000, () -> false);
        try (var capture = owner.begin(grid, service, world, null, target, recovery, budget)) {
            while (!capture.step()) {}
            var snapshot = capture.result();
            if (snapshot.cacheHit() != hit || snapshot.sourcesNeedReview(grid, service))
                throw new AssertionError("Unexpected reuse byproducts=" + byproducts + " recovery=" + recovery.size() +
                        " expectedHit=" + hit + " actualHit=" + snapshot.cacheHit());
            return snapshot;
        } finally { budget.closeMemory(); }
    }

    private void refresh(String binding) throws Exception {
        ConfigHolder.INSTANCE.ae.ae2GraphCacheMemoryMiB = 8;
        var direct = capture(false, Set.of(), false);
        var joint = capture(true, Set.of(), false);
        try (var scheduler = new PlanningScheduler(1, 4, 32, 100_000L)) {
            for (var snapshot : List.of(direct, joint)) {
                var budget = new PlanningBudget(0, 10_000, () -> false);
                var built = scheduler.submit(snapshot.structure().catalog().build(budget), budget).get(5, TimeUnit.SECONDS);
                if (built.bindings().get(binding) != service.patterns.get(0)) throw new AssertionError("Capture lost live binding");
            }
            owner.invalidateBinding("absent");
            for (boolean byproducts : List.of(false, true)) capture(byproducts, Set.of(), true);
            var budget = new PlanningBudget(0, 10_000, () -> false);
            var pending = direct.structure().catalog().build(budget);
            owner.invalidateBinding(binding);
            if (!direct.sourcesNeedReview(grid, service) || !joint.sourcesNeedReview(grid, service))
                throw new AssertionError("Disproved snapshots did not require source review");
            var retained = scheduler.submit(pending, budget).get(5, TimeUnit.SECONDS);
            if (retained.bindings().get(binding) != service.patterns.get(0))
                throw new AssertionError("In-flight work lost its immutable binding before review");
            for (boolean byproducts : List.of(false, true)) {
                var fresh = capture(byproducts, Set.of(), false);
                if (!direct.sameSources(fresh) || fresh.sameSources(direct))
                    throw new AssertionError("Source review must accept a fresh equivalent, never a stale observation");
            }
        }
    }

    private void inFlightInvalidation(String binding) {
        ConfigHolder.INSTANCE.ae.ae2GraphDiscoverByproducts = false;
        for (boolean warm : List.of(false, true)) for (boolean overlap : List.of(false, true)) {
            if (!warm) owner.invalidateBinding(binding);
            var budget = new PlanningBudget(0, 1_000_000, () -> false);
            try (var pending = owner.begin(grid, service, world, null, target, budget)) {
                owner.invalidateBinding(binding);
                // Another request may already have replaced the cache before the old reader finishes.
                var replacement = overlap ? capture(false, Set.of(), false) : null;
                while (!pending.step()) {}
                var stale = pending.result();
                if (stale.cacheHit() != warm || !stale.sourcesNeedReview(grid, service))
                    throw new AssertionError("Reader crossing invalidation must finish subject to review");
                var current = capture(false, Set.of(), overlap);
                if (!stale.sameSources(current) || current.sameSources(stale) ||
                        current.structure().catalog() == stale.structure().catalog() ||
                        replacement != null && replacement.structure().catalog() != current.structure().catalog())
                    throw new AssertionError("Late reader overwrote or invalidated the new source snapshot");
                if (capture(false, Set.of(), true).structure().catalog() != current.structure().catalog())
                    throw new AssertionError("Freshly reviewed catalog was not reusable");
            } finally { budget.closeMemory(); }
        }
    }

    private void pressure() {
        // Two independently reusable sets of recovery keys each fit 1 MiB but cannot coexist.
        ConfigHolder.INSTANCE.ae.ae2GraphCacheMemoryMiB = 1;
        var roots = new HashSet<AEKey>();
        for (int i = 0; i < 5000; ++i) {
            var tag = new CompoundTag();
            tag.putInt("recovery", i);
            roots.add(AEItemKey.of(Items.PAPER, tag));
        }
        var active = capture(false, roots, false);
        capture(false, roots, true);
        roots.add(AEItemKey.of(Items.EMERALD));
        capture(false, roots, false);
        capture(false, roots, true);
        roots.remove(AEItemKey.of(Items.EMERALD));
        capture(false, roots, false);
        if (!active.structure().resources().containsAll(roots) || active.sourcesNeedReview(grid, service))
            throw new AssertionError("Memory pressure invalidated an in-flight snapshot");
        ConfigHolder.INSTANCE.ae.ae2GraphCacheMemoryMiB = 0;
        GtlPatternCatalog.trimRetainedCaches();
        capture(false, roots, false);
        capture(false, roots, false);
        ConfigHolder.INSTANCE.ae.ae2GraphCacheMemoryMiB = 1;
        capture(false, roots, false);
    }
}
