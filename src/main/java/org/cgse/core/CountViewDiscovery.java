// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

import org.cgse.core.CountViewCursor.Engine;

/**
 * Admission and preparation of additional algorithms and coordinates.
 * Registers offers with the owning search. Never holds a ticket or runs
 * a competing strategy. Retried offers keep the same view and scope.
 */
final class CountViewDiscovery {
    interface Registry {
        CountViewCursor register(CountModelViews.View view, Engine engine);
        CountViewCursor register(CountModelViews.View view, Engine family, String service);
        boolean offered(Engine engine);
    }

    // Select one implementation for this face. The family owns one share
    // of service regardless of how many equivalent encodings are possible.
    private enum Face {
        ROUTES, BASIS, BOX;
        static final Face[] SPARSE = {ROUTES, BASIS, BOX};
        static final Face[] DENSE = {BASIS, BOX, ROUTES};
        final String id = "count_view_tight_" + name().toLowerCase(Locale.ROOT);
    }

    private final CountModelViews models;
    private final PlanningBudget budget;
    private final Registry registry;

    private boolean strideScoutAttempted;
    private boolean integerLpAttempted;
    private int lpFinite = -1, lpViews;
    private boolean groupedPartitionAttempted;
    private boolean relaxationNeighborhoodAttempted;
    private boolean packingCoreAttempted;
    private long packingRetryBytes;
    private Iterator<CountModelViews.View> packingViews;
    private CountModelViews.View compiling;
    private boolean equalitySupportAttempted, equalityDomainsAttempted, equalityMessageAttempted;
    private record WaitingEquality(CountModelViews.View view, Engine engine, long bytes) {}
    private List<WaitingEquality> waiting;
    private final EnumMap<Engine, Set<CountModelViews.View>> unpaired = new EnumMap<>(Engine.class);
    private record PartitionCheck(long version, int fixed, long pendingBytes) {}
    private final Map<CountModelViews.View, PartitionCheck> partitionViews = new IdentityHashMap<>();
    private boolean integerJumpAttempted;

    CountViewDiscovery(CountModelViews models, PlanningBudget budget, Registry registry) {
        this.models = models;
        this.budget = budget;
        this.registry = registry;
        integerLpAttempted = !Engine.INTEGER_LP_HINT.enabled(budget);
        packingCoreAttempted = !Engine.PACKING_CORE.enabled(budget);
        relaxationNeighborhoodAttempted = !Engine.RELAXATION_NEIGHBORHOOD.enabled(budget);
        integerJumpAttempted = !Engine.JUMP.enabled(budget);
        equalitySupportAttempted = !Engine.EQUALITY_SUPPORT.enabled(budget);
        equalityDomainsAttempted = !Engine.EQUALITY_DOMAINS.enabled(budget);
        equalityMessageAttempted = !Engine.EQUALITY_MESSAGE.enabled(budget);
    }

    boolean priced(boolean table, BitSet tight, BitSet mirrored) {
        var view = models.original();
        var shape = view.shape();
        table &= Engine.PRICED_TABLE.enabled(budget);
        if (!Engine.TIGHT_FACE.enabled(budget)) tight = null;
        if (!table && tight == null) return false;
        var domains = models.domains(view);
        var rows = view.rows();
        var low = domains.lower();
        var high = domains.upper();
        if (table) {
            var carrier = CountCarrierProjection.create(rows, low, high, budget, mirrored);
            if (carrier != null) {
                registry.register(view, Engine.PRICED_TABLE).attach(carrier);
                return true;
            }
        }
        if (tight == null) return false;
        var order = shape.unfixed() > tight.cardinality() ? Face.SPARSE : Face.DENSE;
        for (var option : order) {
            if (!budget.algorithmEnabled(option.id)) continue;
            CountContinuation frontier = switch (option) {
                case ROUTES -> CountRouteSupports.open(rows, tight, low, high, budget);
                case BASIS -> CountTightFace.open(rows, tight, low, high, budget);
                case BOX -> CountTightBox.open(rows, tight, low, high, budget);
            };
            if (frontier == null) continue;
            registry.register(view, Engine.TIGHT_FACE, option.id).attach(frontier);
            // Finite row support competes with the chosen face before reduction.
            if (Engine.EQUALITY_MESSAGE.enabled(budget) && shape.messageRows() && budget.proofJournal() == null)
                tryEquality(view, Engine.EQUALITY_MESSAGE);
            return true;
        }
        return false;
    }

    boolean groupedPartition(boolean proving) {
        if (!Engine.GROUPED_PARTITION.enabled(budget)) return false;
        if (groupedPartitionAttempted || proving) return groupedPartitionAttempted;
        for (var view : models.available()) {
            // Capacity groups are often clearer before substitution. Keep
            // that original representation eligible before compilation,
            // while allowing a later new view one admission check too.
            var last = partitionViews.get(view);
            long room = budget.availableBytes();
            if (last != null && last.pendingBytes() != 0 && last.pendingBytes() <= room) last = null;
            long version = budget.proofJournal() == null ? models.boundVersion() : 0;
            if (last != null && (version <= last.version() || last.fixed() >= view.shape().unfixed())) continue;
            // Root coordinates can use the publisher's count directly. In
            // an affine view x=2y, x<=1 can fix y even with x still free.
            int fixed = models.fixedColumns();
            boolean direct = view.substitution() == null && view.lower() == models.original().lower() &&
                    view.upper() == models.original().upper();
            if (last != null && direct && fixed <= last.fixed()) continue;
            // The precomputed shape rejects only an impossible overlap or
            // insufficient live groups. A new fixing can change both.
            if (version == 0 && !view.shape().vectorAllocation()) {
                partitionViews.put(view, new PartitionCheck(version, fixed, 0));
                continue;
            }
            var domains = models.domains(view);
            if (domains.version() == 0) fixed = 0;
            else if (!direct) {
                fixed = 0;
                for (int i = 0; i < domains.size(); i++) {
                    budget.charge(1);
                    if (!view.lower()[i].equals(view.upper()[i]) &&
                            domains.lower(i).equals(domains.upper(i))) fixed++;
                }
            }
            // A new bound can leave the free set unchanged, even after
            // projection. Preserve a deferred workspace across that event.
            if (last != null && fixed <= last.fixed()) {
                partitionViews.put(view, new PartitionCheck(version, fixed, last.pendingBytes()));
                continue;
            }
            var offer = CountAllocationLayout.offer(view.rows(), domains.lower(), domains.upper(), budget);
            partitionViews.put(view, new PartitionCheck(version, fixed, offer.pendingBytes()));
            if (offer.search() == null) continue;
            registry.register(view, Engine.GROUPED_PARTITION, offer.service()).attach(offer.search());
            groupedPartitionAttempted = true;
            return true;
        }
        return false;
    }

    boolean partitionCanRetry() {
        if (groupedPartitionAttempted || partitionViews.isEmpty()) return false;
        long room = budget.availableBytes();
        for (var check : partitionViews.values())
            if (check.pendingBytes() != 0 && check.pendingBytes() <= room) return true;
        return false;
    }

    void addStrideScout() {
        if (strideScoutAttempted) return;
        var views = models.available();
        var stride = views.stream().filter(view -> view.name().equals("stride")).findFirst().orElse(null);
        if (stride == null) return;
        // Compare with the coordinates the existing specialist paths consume,
        // rather than treating ordinary affine elimination as a stride benefit.
        var reduced = models.reduced();
        if (reduced == null) return;
        strideScoutAttempted = true;
        Engine engine = null;
        if (Engine.FINITE.enabled(budget) && widest(stride) < widest(reduced)) engine = Engine.FINITE;
        else if (Engine.MITM.enabled(budget) &&
                CountMeetInMiddle.supports(stride.rows(), stride.lower(), stride.upper(), budget) &&
                (!CountAlgorithm.JOIN.enabled(budget) ||
                        !CountMeetInMiddle.supports(reduced.rows(), reduced.lower(), reduced.upper(), budget)))
            engine = Engine.MITM;
        if (engine != null) {
            registry.register(stride, engine);
            budget.note("count_stride_scout", "new_domain_admission; engine=" + engine.name().toLowerCase(Locale.ROOT) + "; bounded_equivalent_domain");
        }
    }

    private long widest(CountModelViews.View view) {
        long largest = 0;
        for (int i = 0; i < view.lower().length; i++) {
            budget.charge(1);
            if (view.upper()[i] == null) return Long.MAX_VALUE;
            var width = view.upper()[i].subtract(view.lower()[i]);
            if (width.signum() < 0 || width.bitLength() > 31) return Long.MAX_VALUE;
            largest = Math.max(largest, width.intValue());
        }
        return largest;
    }

    private boolean pendingLp() {
        return !integerLpAttempted && (lpViews != models.viewCount() ||
                lpFinite != (budget.proofJournal() == null ? models.finiteGains() : 0));
    }

    boolean canDiscover(boolean proving) {
        if (!models.compiledAlternatives()) return false;
        // The scout is a proposal producer. A proof-only visit may consume
        // existing verified cuts, but should not allocate a dormant scout.
        return !proving && (pendingLp() ||
                !packingCoreAttempted || packingCanRetry() || !relaxationNeighborhoodAttempted ||
                !integerJumpAttempted || budget.proofJournal() == null && (
                !equalitySupportAttempted || !equalityDomainsAttempted ||
                !equalityMessageAttempted || retryEquality(false)));
    }

    void discover(boolean proving) {
        if (proving || addIntegerLp()) return;
        if (!packingCoreAttempted || packingCanRetry()) {
            packingCoreAttempted = true;
            packingRetryBytes = 0;
            packingViews = viewsByCost().iterator();
            return;
        }
        if (!relaxationNeighborhoodAttempted) { addRelaxationNeighborhood(); return; }
        if (!integerJumpAttempted) { integerJumpAttempted = true; addIntegerJump(); return; }
        if (budget.proofJournal() != null) return;
        if (!equalitySupportAttempted) { equalitySupportAttempted = true; addEquality(Engine.EQUALITY_SUPPORT); return; }
        if (!equalityMessageAttempted) { equalityMessageAttempted = true; addEquality(Engine.EQUALITY_MESSAGE); return; }
        if (!equalityDomainsAttempted) { equalityDomainsAttempted = true; addEquality(Engine.EQUALITY_DOMAINS); return; }
        retryEquality(true);
    }

    /** Do not displace cheap compilation or existing engines' initial visits with another LCG. */
    private boolean addIntegerLp() {
        if (!pendingLp()) return false;
        int finite = budget.proofJournal() == null ? models.finiteGains() : 0;
        var candidates = viewsByCost();
        lpViews = candidates.size();
        lpFinite = finite;
        for (var view : candidates) {
            var shape = view.shape();
            if (shape.unfixed() == 0) continue;
            var domains = models.domains(view);
            var low = domains.lower();
            var high = domains.upper();
            int anchor = CountIntegerLpLearning.support(view.rows(), low, high, budget);
            if (anchor < 0) continue;
            integerLpAttempted = true;
            var scout = registry.register(view, Engine.INTEGER_LP_HINT);
            scout.probe = new CountIntegerLpLearning();
            scout.probeDomains = domains;
            scout.lpFocus = anchor;
            return true;
        }
        return false;
    }

    private void addEquality(Engine engine) {
        for (var view : viewsByCost()) {
            if (engine == Engine.EQUALITY_MESSAGE ? !view.shape().messageRows() : !view.shape().weightedPair()) continue;
            if (tryEquality(view, engine)) return;
        }
    }

    // Only the failed memory reservation is resumable. No saved facts,
    // guessed bounds or allowance survive an unsuccessful construction.
    private boolean retryEquality(boolean activate) {
        if (waiting == null || budget.proofJournal() != null) return false;
        // A competing worker can reserve memory after observation.
        // Requeue via the allocator, but visit each original offer once.
        for (int i = 0, n = waiting.size(); n-- > 0; ) {
            var offer = waiting.get(i);
            if (offer.bytes() > budget.availableBytes()) {
                i++;
                continue;
            }
            if (!activate) return true;
            waiting.remove(i);
            if (tryEquality(offer.view(), offer.engine())) return true;
        }
        if (waiting.isEmpty()) waiting = null;
        return false;
    }

    private boolean tryEquality(CountModelViews.View view, Engine engine) {
        if (waiting != null) for (var other : waiting)
            if (other.engine() == engine && other.view() == view) return false;
        // Only the allocator can distinguish a memory refusal from a bad
        // shape. It may recover a parked workspace during the attempt.
        java.util.function.LongConsumer blocked = bytes -> {
            if (waiting == null) waiting = new ArrayList<>();
            waiting.add(new WaitingEquality(view, engine, bytes));
        };
        boolean added = engine == Engine.EQUALITY_MESSAGE ? launchMessage(view, blocked) :
                launchSupport(view, engine == Engine.EQUALITY_DOMAINS, () -> blocked.accept(
                        CountSupportedSearch.workspaceBytes(view.shape().variables(), view.rows().size(),
                                view.shape().terms(), engine == Engine.EQUALITY_DOMAINS)));
        if (added && waiting != null) {
            waiting.removeIf(offer -> offer.engine() == engine);
            if (waiting.isEmpty()) waiting = null;
        }
        return added;
    }

    /** Existing shape metadata only. Stable ties preserve registration order. */
    private List<CountModelViews.View> viewsByCost() {
        var views = new ArrayList<>(models.available());
        views.sort(Comparator.comparingLong(view -> view.shape().cost()));
        return views;
    }

    private boolean launchSupport(CountModelViews.View view, boolean discrete, Runnable blocked) {
        Engine engine = discrete ? Engine.EQUALITY_DOMAINS : Engine.EQUALITY_SUPPORT;
        if (unpaired.containsKey(engine) && unpaired.get(engine).contains(view)) return false;
        var domains = models.domains(view);
        // The shape test is necessary, not sufficient. Pair on this
        // engine's turns and resume discovery of later views if it fails.
        var search = CountSupportedSearch.create(view.rows(), domains.lower(), domains.upper(),
                view.shape().terms(), budget, discrete, blocked, () -> {
                    unpaired.computeIfAbsent(engine, k -> Collections.newSetFromMap(new IdentityHashMap<>())).add(view);
                    if (discrete) equalityDomainsAttempted = false;
                    else equalitySupportAttempted = false;
                });
        if (search == null) return false;
        registry.register(view, engine).attach(search);
        return true;
    }

    private boolean launchMessage(CountModelViews.View view, java.util.function.LongConsumer blocked) {
        var domains = models.domains(view);
        var candidate = CountMessageSearch.create(view.rows(), domains.lower(), domains.upper(), budget, blocked);
        if (candidate == null) return false;
        equalityMessageAttempted = true;
        registry.register(view, Engine.EQUALITY_MESSAGE).attach(candidate);
        return true;
    }

    private void addRelaxationNeighborhood() {
        relaxationNeighborhoodAttempted = true;
        var views = viewsByCost();
        for (var view : views) {
            var domains = models.domains(view);
            var repair = CountRelaxationNeighborhood.create(view, domains, budget);
            if (repair == null) continue;
            registry.register(view, Engine.RELAXATION_NEIGHBORHOOD).attach(repair);
            return;
        }
    }

    boolean compiling() { return packingViews != null; }

    private boolean packingCanRetry() {
        return !compiling() && packingRetryBytes > 0 && budget.availableBytes() >= packingRetryBytes;
    }

    void compilePacking() {
        if (compiling == null && packingViews.hasNext()) compiling = packingViews.next();
        if (compiling != null) {
            var offer = models.packingOffer(compiling);
            long before = budget.turnTicks();
            var structure = models.packingStructure(compiling);
            if (structure != null && before != budget.turnTicks() && budget.yieldRequested()) return;
            var core = structure == null ? null : offer.start(budget);
            if (core == null) {
                if (offer.preparing()) return;
                long needed = offer.retryBytes();
                if (needed != 0 && (packingRetryBytes == 0 || needed < packingRetryBytes)) packingRetryBytes = needed;
                compiling = null;
                return;
            }
            packingRetryBytes = 0;
            registry.register(compiling, Engine.PACKING_CORE).attach(core);
        }
        compiling = null;
        packingViews = null;
    }

    private void addIntegerJump() {
        // A single ordinary integer jump suffices across equivalent views.
        if (registry.offered(Engine.JUMP)) return;
        var view = models.available().stream()
                .min(Comparator.comparingLong(candidate -> candidate.shape().cost())).orElse(null);
        if (view != null) registry.register(view, Engine.JUMP).integerJump = true;
    }

    void clear() {
        partitionViews.clear();
        unpaired.clear();
        waiting = null;
        packingViews = null;
        compiling = null;
    }
}
