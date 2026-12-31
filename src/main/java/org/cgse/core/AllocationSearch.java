// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * Native bounded allocation search after the selected-region fast path. Each edge
 * is an executable, compressed batch. Branches share immutable recipes and roll
 * back only changed ledger entries; no branch clones a crafting tree or inventory.
 * Failure here is UNKNOWN, never a proof that the network lacks ingredients.
 */
final class AllocationSearch<K> {

    private final GraphCompiler<K> compiler;
    private final K target;
    private final long amount, started;
    private final Map<K, Long> stock;
    private final Map<K, Long> requiredSeeds;
    private final Set<K> external;
    private final boolean preserve, force;
    private final LotLimit<K> lots;
    private final PlanningBudget budget;
    private final Set<String> excluded;
    private final Map<K, BigInteger> goals = new LinkedHashMap<>();
    private final Deque<K> pending = new ArrayDeque<>();
    private final Set<K> discovered = new HashSet<>();
    private final Map<String, GraphRecipe<K>> relevant = new LinkedHashMap<>();
    private final List<GraphRecipe<K>> recipes = new ArrayList<>();
    private final List<SequenceSummary<K>> summaries = new ArrayList<>();
    private final Map<String, Map<String, BigInteger>> actionCounts = new HashMap<>();
    private PartialOrder<K> partialOrder;
    private long orderedAway;
    // This search models the available network plus hypothetical recipe deltas,
    // not the CPU's physical inventory. Stock at Long.MAX_VALUE must not forbid
    // a recipe with a positive byproduct: the final witness borrows only its
    // required prefix and independently checks all actual long-sized balances.
    private final Map<K, BigInteger> held = new LinkedHashMap<>();
    private final List<Change<K>> undo = new ArrayList<>();
    private final List<PlanStep> path = new ArrayList<>();
    private final Deque<Frame> stack = new ArrayDeque<>();
    private final Map<Stamp, List<BitSet>> visited = new HashMap<>();

    private static final class Item {
        final int id;
        long unit;

        Item(int id) { this.id = id; }
    }

    private final Map<K, Item> items = new HashMap<>();
    private Iterator<GraphRecipe<K>> discovering;
    private K discoveringKey;
    private enum Stage { DISCOVER, COMPILE, INDEX, PREFIX, SEARCH, FINISHED }
    private Stage stage = Stage.DISCOVER;
    private int index;
    private long hash1, hash2, memory;
    private Candidate<K> checking;
    private Prefixes prefixes;
    private LinearMacroCompilation<K> macros;
    private boolean linearChain;
    private GraphPlan<K> result;
    private ResourceCut resources;
    // Exclusions, goals and external sources are immutable in this DFS.
    // A table with no intersecting price stays irrelevant until a write.
    private long unrelated;
    private final PlanningBudget.Meter service = new PlanningBudget.Meter();
    private OrderProofs<K> proofs;

    AllocationSearch<K> proofs(OrderProofs<K> value) {
        proofs = value;
        return this;
    }

    AllocationSearch(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock, Set<K> external, Map<K, Long> requiredSeeds,
                     boolean preserve, boolean force, Set<String> excluded, PlanningBudget budget, long started) {
        this.compiler = compiler;
        this.target = target;
        this.amount = amount;
        this.stock = stock;
        this.requiredSeeds = requiredSeeds;
        this.external = external;
        this.preserve = preserve;
        this.force = force;
        this.excluded = excluded;
        this.budget = budget;
        this.started = started;
        goals.put(target, BigInteger.valueOf(amount));
        pending.add(target);
        requiredSeeds.forEach((key, count) -> goals.merge(key, BigInteger.valueOf(count), BigInteger::add));
        pending.addAll(requiredSeeds.keySet());
        lots = new LotLimit<>(held, goals, budget);
    }

    boolean step() {
        String previousFailure = budget.failureDetail();
        try (var visit = service.enter(budget);
             var cache = partialOrder == null ? null : budget.retained(partialOrder)) {
            return advance();
        } catch (PlanningBudget.Exhausted failure) {
            if (failure.limit() != PlanningBudget.Limit.MEMORY_LIMIT) throw failure;
            if (stage == Stage.PREFIX && prefixes != null && prefixes.active != null) {
                // Only the active proposal is speculative. A failed allocation
                // of its workspace cannot invalidate the other prefix or DFS.
                if (checking != null) { checking.close(); checking = null; }
                prefixes.retire(null);
                budget.failureDetail(previousFailure);
                return false;
            }
            // This is an optional executable-prefix strategy, not the owner
            // of the order. Release its retained closure and summaries before
            // handing back to source/count search. No failure proof is learned.
            discard();
            budget.failureDetail(previousFailure);
            budget.note("allocation", "workspace_exhausted; other_frontiers_retained");
            return true;
        }
    }

    /** Work performed by this retained frontier, excluding other strategies' turns. */
    long searchWork() { return service.search(); }

    private Item item(K key) {
        return items.computeIfAbsent(key, ignored -> new Item(items.size()));
    }

    private void indexPorts(Map<K, Long> ports) {
        for (var port : ports.entrySet()) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            var material = item(port.getKey());
            material.unit = CheckedAmounts.commonUnit(material.unit, port.getValue());
        }
    }

    private boolean advance() {
        // Prefix and replay cursors pay their own search operations. This
        // wrapper contributes dispatch service only, even for short turns.
        if (stage == Stage.PREFIX || checking != null) budget.relay();
        else if (lots.scanning() || resources != null) budget.checkpoint();
        else budget.check();
        budget.phase(PlanningBudget.Phase.SOLVE);
        if (stage == Stage.DISCOVER) {
            discover();
            return false;
        }
        if (stage == Stage.INDEX) {
            if (index < recipes.size()) {
                var recipe = recipes.get(index++);
                summaries.add(SequenceSummary.recipe(recipe));
                actionCounts.put(recipe.id(), macros == null ? Map.of(recipe.id(), BigInteger.ONE) : macros.counts(recipe.id()));
                indexPorts(recipe.inputs());
                indexPorts(recipe.outputs());
                reserve(256L + 128L * (recipe.inputs().size() + recipe.outputs().size()));
            } else {
                item(target);
                for (K key : items.keySet()) {
                    BigInteger available = PlanningInventory.exactAmount(stock, key);
                    // A finite, explicitly permitted external requirement for this
                    // candidate. This is not physical stock or a MAX_VALUE sentinel.
                    if (external.contains(key)) available = available.max(goals.getOrDefault(key, BigInteger.ZERO));
                    set(key, available, false);
                }
                // Sleep sets preserve an executable representative of adjacent
                // independent permutations without assuming a fixed multiset.
                if (recipes.stream().noneMatch(GraphRecipe::batchSensitiveInputs))
                    partialOrder = new PartialOrder<>(summaries, budget);
                push(0, 0, new BitSet());
                visit(new BitSet());
                BigInteger reserve = BigInteger.valueOf(requiredSeeds.getOrDefault(target, 0L));
                BigInteger targetGoal = BigInteger.valueOf(amount).add(force ? reserve.max(PlanningInventory.exactAmount(stock, target)) : reserve);
                goals.merge(target, targetGoal, BigInteger::max);
                prefixes = new Prefixes();
                prefixes.open(targetGoal);
            }
            return false;
        }
        if (stage == Stage.COMPILE) {
            if (!macros.step()) return false;
            // The physical verifier keeps the original catalog. Synthetic
            // actions are only visible to the prefix and allocation searches.
            if (!macros.hasMacros()) {
                macros.close();
                macros = null;
            }
            recipes.addAll(macros == null ? relevant.values() : macros.recipes().values());
            stage = Stage.INDEX;
            return false;
        }
        if (stage == Stage.FINISHED) return true;
        if (checking != null) {
            try (var scope = budget.algorithm("graph.allocation.verify")) {
                if (!checking.step()) return false;
            }
            result = checking.plan;
            checking.close();
            checking = null;
            if (stage == Stage.PREFIX) prefixes.retire(result);
            if (result != null) {
                finish();
                return true;
            }
            return false;
        }
        if (stage == Stage.PREFIX) {
            prefixes.advance();
            return false;
        }
        if (stack.isEmpty()) {
            finish();
            return true;
        }
        return explore(stack.peek());
    }

    private boolean explore(Frame frame) {
        if (!frame.checkedGoal) {
            frame.checkedGoal = true;
            if (backjump()) return false;
            long revision = compiler.quantityReceipts.version();
            if (unrelated != revision) resources = new ResourceCut(revision);
            BigInteger goal = BigInteger.valueOf(amount);
            if (force) goal = goal.add(PlanningInventory.exactAmount(stock, target));
            if (held.getOrDefault(target, BigInteger.ZERO).compareTo(goal) >= 0) {
                checking = candidate(new PlanStep.Sequence(path));
                return false;
            }
        }
        if (resources != null) {
            if (!resources.step()) return false;
            if (resources.blocked) frame.recipe = recipes.size();
            resources = null;
        }
        // One maximal lot and its nearest smaller neighbor get first turn.
        // Visit competing recipes before giving any one large interval more
        // turns. Only a fully tried recipe can enter this node's sleep set.
        int recipeIndex;
        long runs;
        if (frame.recipe < recipes.size()) {
            recipeIndex = frame.recipe;
            if (frame.sleeping.get(recipeIndex)) {
                orderedAway++;
                frame.recipe++;
                return false;
            }
            if (frame.nextRuns != 0) {
                runs = frame.nextRuns;
                frame.nextRuns = 0;
                frame.recipe++;
                if (runs > 1) defer(frame, recipeIndex, runs + 1);
                else sleep(frame, recipeIndex);
            } else {
                if (!lots.step(summaries.get(recipeIndex))) return false;
                runs = lots.result();
                if (runs != 0 && proofs != null && proofs.hasPrefixConflicts())
                    runs = ExactAmounts.capped(proofs.maximumAdditional(cumulativeCounts(),
                            actionCounts.get(recipes.get(recipeIndex).id()), BigInteger.valueOf(runs)));
                if (runs > 1) frame.nextRuns = runs - 1;
                else {
                    frame.recipe++;
                    // A surplus can still enable a later order. Try it after
                    // actions which directly close a current deficit.
                    if (runs == 1 && !lots.needed()) {
                        defer(frame, recipeIndex, 1);
                        return false;
                    }
                    sleep(frame, recipeIndex);
                    if (runs == 0) return false;
                }
            }
        } else if (frame.tail != null) {
            var item = frame.tail.next;
            recipeIndex = item.recipe;
            runs = item.take();
            if (item.more()) frame.tail = item;
            else {
                if (item == frame.tail) frame.tail = null;
                else frame.tail.next = item.next;
                frame.pending--;
                release(RemainingLots.BYTES);
                sleep(frame, recipeIndex);
            }
        } else {
            pop();
            return false;
        }
        int mark = undo.size(), size = path.size();
        var summary = summaries.get(recipeIndex);
        for (var entry : summary.delta().entrySet()) {
            budget.check();
            BigInteger next = held.getOrDefault(entry.getKey(), BigInteger.ZERO)
                    .add(entry.getValue().multiply(BigInteger.valueOf(runs)));
            set(entry.getKey(), next, true);
        }
        // A previous visit with every action awake dominates every possible
        // sleep set here. Avoid computing pairwise independence in that case.
        if (partialOrder != null && !frame.sleeping.isEmpty()) {
            var labels = visited.get(new Stamp(hash1, hash2));
            if (labels != null && labels.get(0).isEmpty()) {
                rollback(mark);
                return false;
            }
        }
        BitSet sleeping = partialOrder == null ? new BitSet() : partialOrder.after(frame.sleeping, recipeIndex);
        if (!visit(sleeping)) {
            rollback(mark);
            return false;
        }
        path.add(new PlanStep.Batch(recipes.get(recipeIndex).id(), runs));
        push(mark, size, sleeping);
        return false;
    }

    private void discover() {
        if (discovering != null) {
            if (!discovering.hasNext()) {
                discovering = null;
                return;
            }
            GraphRecipe<K> recipe = discovering.next();
            if (excluded.contains(recipe.id())) return;
            if (relevant.putIfAbsent(recipe.id(), recipe) == null && !linearChain &&
                    LinearMacroCompilation.linear(recipe)) {
                // Such a handoff requires a linear producer and consumer.
                // Exclusions can turn multiple producers into a single source.
                K input = recipe.inputs().keySet().iterator().next();
                if (!target.equals(input) && !requiredSeeds.containsKey(input)) {
                    var upstream = compiler.producers(input);
                    linearChain = upstream.size() == 1 ? LinearMacroCompilation.linear(upstream.get(0))
                            : !upstream.isEmpty() && !excluded.isEmpty();
                }
            }
            BigInteger count = CheckedAmounts.ceilDiv(goals.get(discoveringKey), BigInteger.valueOf(recipe.outputs().get(discoveringKey)));
            for (var input : recipe.inputs().entrySet()) {
                budget.check();
                goals.merge(input.getKey(), BigInteger.valueOf(input.getValue()).multiply(count), BigInteger::max);
                if (!discovered.contains(input.getKey())) pending.add(input.getKey());
            }
            return;
        }
        if (pending.isEmpty()) {
            if (linearChain) {
                macros = new LinearMacroCompilation<>(relevant, target, requiredSeeds.keySet(), budget);
                stage = Stage.COMPILE;
            } else {
                recipes.addAll(relevant.values());
                stage = Stage.INDEX;
            }
            return;
        }
        discoveringKey = pending.removeFirst();
        if (discovered.add(discoveringKey)) discovering = compiler.producers(discoveringKey).iterator();
    }

    /** One resumable port scan per DFS decision. A useful batch is a branching
     * preference, not a theorem about the required total production count. */
    static final class LotLimit<K> {
        private final Map<K, BigInteger> held, goals;
        private final PlanningBudget budget;
        private Iterator<Map.Entry<K, BigInteger>> ports;
        private BigInteger bound;
        private long useful;
        private boolean changed;

        LotLimit(Map<K, BigInteger> held, Map<K, BigInteger> goals, PlanningBudget budget) {
            this.held = held;
            this.goals = goals;
            this.budget = budget;
        }

        boolean step(SequenceSummary<K> summary) {
            // Single-recipe summaries include returned inputs even with zero delta.
            if (ports == null) {
                ports = summary.delta().entrySet().iterator();
                bound = ExactAmounts.LONG_MAX;
                useful = 0;
                changed = false;
            }
            while (ports.hasNext()) {
                budget.check();
                var term = ports.next();
                K key = term.getKey();
                var current = held.getOrDefault(key, BigInteger.ZERO);
                var required = summary.required(key);
                if (current.compareTo(required) < 0) {
                    bound = BigInteger.ZERO;
                    break;
                }
                var delta = term.getValue();
                changed |= delta.signum() != 0;
                if (delta.signum() < 0) bound = SequenceSummary.batchLimit(bound, current, required, delta);
                if (delta.signum() > 0) {
                    var goal = goals.getOrDefault(key, BigInteger.ZERO);
                    if (goal.compareTo(current) > 0) {
                        long needed = goal.bitLength() <= 63 && current.bitLength() <= 63 && delta.bitLength() <= 63 ?
                                CheckedAmounts.ceilDiv(goal.longValue() - current.longValue(), delta.longValue()) :
                                ExactAmounts.capped(CheckedAmounts.ceilDiv(goal.subtract(current), delta));
                        useful = Math.max(useful, needed);
                    }
                }
                if (budget.yieldRequested() && ports.hasNext()) return false;
            }
            ports = null;
            return true;
        }

        boolean scanning() { return ports != null; }
        boolean needed() { return useful > 0; }
        long result() { return changed ? Math.min(bound.longValueExact(), Math.max(1, useful)) : 0; }
    }

    private void set(K key, BigInteger value, boolean record) {
        if (value.signum() < 0) throw new IllegalArgumentException("Negative search inventory");
        BigInteger old = held.getOrDefault(key, BigInteger.ZERO);
        if (old.equals(value)) return;
        if (record) {
            undo.add(new Change<>(key, old));
            reserve(96);
        }
        long id = items.get(key).id + 1L;
        hash1 ^= mix(id * 0x9e3779b97f4a7c15L ^ old.longValue()) ^ mix(id * 0x9e3779b97f4a7c15L ^ value.longValue());
        hash2 ^= mix(id * 0xd6e8feb86659fd93L + old.hashCode()) ^ mix(id * 0xd6e8feb86659fd93L + value.hashCode());
        if (value.signum() == 0) held.remove(key);
        else held.put(key, value);
    }

    private void rollback(int mark) {
        while (undo.size() > mark) {
            budget.check();
            Change<K> change = undo.remove(undo.size() - 1);
            set(change.key(), change.previous(), false);
            release(96);
        }
    }

    private boolean visit(BitSet sleeping) {
        // This is only a negative search heuristic. Neither a hash nor search
        // exhaustion is ever accepted as a material witness or an impossibility proof.
        var labels = visited.computeIfAbsent(new Stamp(hash1, hash2), ignored -> new ArrayList<>());
        if (labels.stream().anyMatch(old -> PartialOrder.subset(old, sleeping))) return false;
        // Reaching the same marking with fewer sleeping actions can expose a
        // continuation that the old representative was forbidden to explore.
        for (var it = labels.iterator(); it.hasNext();) {
            var old = it.next();
            if (!PartialOrder.subset(sleeping, old)) continue;
            it.remove();
            // Replaced labels are no longer retained. Charging their cumulative
            // history can exhaust memory while the live cache stays small.
            long released = 96L + old.toLongArray().length * 8L;
            release(released);
        }
        labels.add((BitSet) sleeping.clone());
        reserve(96L + sleeping.toLongArray().length * 8L);
        return true;
    }

    private static long mix(long value) {
        value = (value ^ value >>> 30) * 0xbf58476d1ce4e5b9L;
        value = (value ^ value >>> 27) * 0x94d049bb133111ebL;
        return value ^ value >>> 31;
    }

    private void reserve(long bytes) {
        budget.reserve(bytes);
        memory += bytes;
    }

    /** Independent prefix proposals on the same immutable catalog. Only
     * replay of the selected program may settle this positive search. */
    private final class Prefixes implements AutoCloseable {
        private static final String STOCK = "graph.allocation.stock";
        private static final String DEMAND = "graph.allocation.demand";
        private final AnytimeQueue queue = new AnytimeQueue(budget);
        private CapturedStockFrontier<K> walk;
        private DemandExpansion<K> expansion;
        private AnytimeQueue.Ticket demand, active;

        void open(BigInteger goal) {
            if (budget.algorithmEnabled(DEMAND)) {
                Map<K, BigInteger> required = new LinkedHashMap<>();
                required.put(target, goal);
                requiredSeeds.forEach((key, count) -> required.merge(key, BigInteger.valueOf(count), BigInteger::max));
                String previous = budget.failureDetail();
                try {
                    expansion = new DemandExpansion<>(macros == null ? relevant : macros.recipes(),
                            held, required, external, budget);
                } catch (PlanningBudget.Exhausted ex) {
                    if (ex.limit() != PlanningBudget.Limit.MEMORY_LIMIT) throw ex;
                    budget.failureDetail(previous);
                }
            }
            if (compiler.mode() == GraphMode.FULL && budget.algorithmEnabled(STOCK)) {
                walk = CapturedStockFrontier.fixed(recipes, items.keySet(), key -> Math.max(1L, items.get(key).unit),
                        target, amount, stock, external, requiredSeeds, force, budget);
                if (walk != null) queue.add(walk, STOCK);
            }
            if (expansion != null) demand = queue.add(expansion, DEMAND);
            settled();
        }

        boolean assembling() { return walk != null && walk.assembling(); }

        void advance() {
            // winning is a complete physical path. Finish extracting it before
            // competing for another path. It still needs request-level replay.
            if (demand != null) demand.ready(!assembling());
            active = queue.select();
            try (var turn = active.begin()) {
                PlanStep word;
                if (active == demand) {
                    if (!expansion.step()) return;
                    word = expansion.result();
                } else {
                    if (!walk.step()) return;
                    word = walk.steps();
                }
                if (word == null) retire(null);
                else {
                    checking = candidate(word);
                    active.ready(false);
                }
            }
        }

        void retire(GraphPlan<K> plan) {
            if (plan != null) budget.attribute(plan, active);
            active.finish();
            if (active == demand) {
                expansion.close();
                expansion = null;
                demand = null;
            } else {
                walk.close();
                walk = null;
            }
            active = null;
            settled();
        }

        private void settled() {
            if (walk == null && expansion == null) {
                queue.finish();
                prefixes = null;
                stage = Stage.SEARCH;
            } else stage = Stage.PREFIX;
        }

        @Override public void close() {
            queue.finish();
            if (walk != null) walk.close();
            if (expansion != null) expansion.close();
        }
    }

    private void finish() {
        if (stage != Stage.FINISHED && orderedAway > 0) budget.note("allocation_partial_order", "sleep_pruned=" + orderedAway);
        stage = Stage.FINISHED;
        resources = null;
        if (checking != null) checking.close();
        checking = null;
        if (prefixes != null) prefixes.close();
        prefixes = null;
        if (partialOrder != null) partialOrder.close();
        partialOrder = null;
        if (macros != null) macros.close();
        macros = null;
        budget.release(memory);
        memory = 0;
    }

    // Let an in-flight witness reach physical verification before a local
    // handoff. The global order budget and cancellation still apply.
    boolean verifying() { return checking != null || prefixes != null && prefixes.assembling(); }

    /** Retain the compiled frontier while another bounded strategy tries its counts. */
    boolean readyForCountSearch() { return stage == Stage.SEARCH && checking == null; }

    void discard() { finish(); }

    GraphPlan<K> verifiedResult() { return result; }

    GraphPlan<K> result() {
        if (stage != Stage.FINISHED) throw new IllegalStateException("Allocation search incomplete");
        return result;
    }

    private record Change<K>(K key, BigInteger previous) {}

    private record Stamp(long first, long second) {}

    // One node per interval, regardless of its magnitude. Halving first
    // reaches small lots in logarithmic time. The descending pass skips
    // exactly those same breakpoints, then the interval is exhausted.
    private static final class RemainingLots {
        static final long BYTES = 48; // next link, recipe index and three long cursors
        final int recipe;
        long half, upper, skip;
        RemainingLots next;

        RemainingLots(int recipe, long maximum) {
            this.recipe = recipe;
            if (maximum == 1) upper = 1;
            else {
                half = skip = maximum / 2;
                upper = maximum - 2;
            }
        }

        long take() {
            long runs;
            if (half > 0) {
                runs = half;
                half /= 2;
            } else runs = upper--;
            while (upper > 0 && upper == skip) {
                upper--;
                skip /= 2;
            }
            return runs;
        }

        boolean more() { return half > 0 || upper > 0; }
    }

    private void defer(Frame frame, int recipe, long maximum) {
        reserve(RemainingLots.BYTES);
        var item = new RemainingLots(recipe, maximum);
        if (frame.tail == null) item.next = item;
        else {
            item.next = frame.tail.next;
            frame.tail.next = item;
        }
        frame.tail = item;
        frame.pending++;
    }

    private void sleep(Frame frame, int recipe) {
        int before = frame.sleeping.size() >>> 3;
        frame.sleeping.set(recipe);
        int growth = (frame.sleeping.size() >>> 3) - before;
        if (growth > 0) reserve(growth);
    }

    private void push(int mark, int size, BitSet sleeping) {
        reserve(Frame.BYTES + (sleeping.size() >>> 3));
        stack.push(new Frame(mark, size, sleeping));
    }

    private void release(long bytes) {
        memory -= bytes;
        budget.release(bytes);
    }

    private void pop() {
        var frame = stack.pop();
        rollback(frame.mark);
        while (path.size() > frame.pathSize) path.remove(path.size() - 1);
        release(Frame.BYTES + (frame.sleeping.size() >>> 3) + frame.pending * RemainingLots.BYTES);
    }

    private static final class Frame {
        static final long BYTES = 128; // frame, batch and sleep set header

        final int mark, pathSize;
        int recipe, pending;
        long nextRuns;
        RemainingLots tail;
        boolean checkedGoal;
        final BitSet sleeping;

        Frame(int mark, int pathSize, BitSet sleeping) {
            this.mark = mark;
            this.pathSize = pathSize;
            this.sleeping = sleeping;
        }
    }

    private Candidate<K> candidate(PlanStep witness) {
        return new Candidate<>(macros == null ? witness : macros.expand(witness), relevant, target, amount, stock,
                requiredSeeds, external, preserve, force, false, budget, started, compiler.mode()).startupCatalog(compiler.mode() == GraphMode.FULL ? compiler.verificationCatalog() : compiler.catalog(), excluded);
    }

    // A verified prefix in this DFS has the same allowed source domain.
    // Receipt containment is enough to stop it. A changed mix that only
    // shares the price vector requires a fresh, paid prefix calculation.
    private final class ResourceCut {
        private final QuantityReceipts<K>.Lookup lookup = compiler.quantityReceipts.new Lookup(
                excluded, external, this::available, this::required, budget);
        private ResourceBalance<K> balance;
        private boolean blocked;
        private long emptyRevision;

        ResourceCut(long revision) { emptyRevision = revision; }

        private BigInteger available(K key) {
            // A mandatory reserve outside this projected inventory stays
            // at its original level. It was never debited by this search.
            return items.containsKey(key) ? held.getOrDefault(key, BigInteger.ZERO)
                    : PlanningInventory.exactAmount(stock, key);
        }

        private BigInteger required(K key) {
            BigInteger need = BigInteger.valueOf(requiredSeeds.getOrDefault(key, 0L));
            if (!key.equals(target)) return need;
            if (force) need = need.max(PlanningInventory.exactAmount(stock, key));
            return need.add(BigInteger.valueOf(amount));
        }

        boolean step() {
            do {
                if (balance != null) {
                    if (!balance.step()) return false;
                    if (balance.blocked()) return blocked = true;
                    balance = null;
                } else switch (lookup.step()) {
                    case CONTINUE -> { return false; }
                    case COVERED -> { return blocked = true; }
                    case PRICES -> {
                        emptyRevision = 0;
                        balance = new ResourceBalance<>(lookup.takePrices(), this::available, this::required, budget);
                    }
                    case MISS -> { unrelated = emptyRevision; return true; }
                }
            } while (budget.continueTurn());
            return false;
        }
    }

    private boolean backjump() {
        if (proofs == null || !proofs.hasPrefixConflicts()) return false;
        Map<String, BigInteger> counts = cumulativeCounts();
        if (!proofs.rejectedPrefix(counts)) return false;
        int firstForbidden = path.size();
        while (firstForbidden > 0) {
            var batch = (PlanStep.Batch) path.get(firstForbidden - 1);
            addCounts(counts, batch, BigInteger.valueOf(batch.runs()).negate());
            if (!proofs.rejectedPrefix(counts)) break;
            firstForbidden--;
        }
        int previousDepth = stack.size();
        // Every suffix of this prefix is impossible under a shared, proved
        // count clause. Skip directly to its last relevant execution decision.
        while (!stack.isEmpty() && path.size() >= firstForbidden) pop();
        budget.note("allocation_backjump", "levels=" + previousDepth + "->" + stack.size());
        return true;
    }

    private Map<String, BigInteger> cumulativeCounts() {
        Map<String, BigInteger> counts = new LinkedHashMap<>();
        for (PlanStep step : path) {
            budget.check();
            var batch = (PlanStep.Batch) step;
            addCounts(counts, batch, BigInteger.valueOf(batch.runs()));
        }
        return counts;
    }

    private void addCounts(Map<String, BigInteger> counts, PlanStep.Batch batch, BigInteger times) {
        for (var entry : actionCounts.get(batch.recipe()).entrySet()) {
            budget.check();
            counts.merge(entry.getKey(), entry.getValue().multiply(times), BigInteger::add);
        }
    }

    /** Shared material/seed assembly for every native executable witness. */
    static final class Candidate<K> implements AutoCloseable {

        final Map<String, GraphRecipe<K>> relevant;
        final K target;
        final long amount, started;
        final Map<K, Long> stock;
        final Map<K, Long> requiredSeeds;
        Map<K, Long> productionSeeds;
        final Set<K> external;
        final boolean preserve, force, preview;
        private Set<K> purchases;
        final GraphMode mode;
        final PlanningBudget budget;

        final PlanStep witness;
        private final WordBindings bindings;
        final Map<String, GraphRecipe<K>> used = new LinkedHashMap<>();
        final SeedLoops<K> loops = new SeedLoops<>();
        private Set<String> dormant;
        final Map<K, Long> seeds = new LinkedHashMap<>();
        final Map<K, BigInteger> initial = new LinkedHashMap<>();
        boolean initialBeyondLong;
        final Map<K, BigInteger> missing = new LinkedHashMap<>();
        SummaryComputation<K> computation;
        SequenceSummary<K> summary;
        CountProgramSummaries<K> sharedSummaries;
        SummaryComputation.Fold<K> priced;
        Iterator<K> keys;
        private boolean checkStartup;
        private boolean intermediateDeficit;

        /** A positive answer refers to the exact word and original billing
         * inputs checked by this assembly. A loan or a changed stock view
         * still needs normalization and replay by its owner. */
        boolean terminalDeficits() { return !intermediateDeficit; }

        // Only this path tracks zero-run bindings during collection.
        boolean allBindingsUsed() {
            return mode == GraphMode.FULL && preserve && (dormant == null || dormant.isEmpty());
        }

        boolean checkedBill(GraphPlan<K> bill, GraphCompiler<K> source, Map<K, Long> opening, Set<K> emitted) {
            return plan == bill && PlanRetention.preview(plan) && stock == opening &&
                    external == emitted && startupRecipes == (source.mode() == GraphMode.FULL ?
                    source.verificationCatalog() : source.catalog());
        }
        private enum Stage { BIND, SUMMARY, SEEDS, STARTUP, OPENING, FUND, VERIFY, COMPLETE, CHECKED, RETIRED }
        private Stage stage = Stage.BIND;
        private PlanFunding<K> funding;
        GraphPlan<K> plan;
        GraphPlan<K> proposed;
        PlanVerification<K> verifying;
        ForceCraftProof<K> productionProof;
        SeedStartupGuard<K> startupGuard;
        CapturedStateReturnClosure<K> isolatedWear;
        Collection<GraphRecipe<K>> startupRecipes;
        Set<String> startupExcluded = Set.of();
        Map<K, Long> startupLoans = Map.of();
        private SeedStartupGuard.Loans<K> loans;
        private CountSchedule.Fold<K> scheduleFold;
        private long foldBytes;

        Candidate<K> fromSchedule(CountSchedule.Fold<K> fold) {
            if (stage != Stage.BIND || scheduleFold != null) throw new IllegalStateException("Assembly already started");
            // A fold is a receipt for precisely one physical word.
            if (fold != null && witness == fold.word() && budget.tryReserve(fold.bytes())) {
                scheduleFold = fold;
                foldBytes = fold.bytes();
            }
            return this;
        }

        private void releaseFold() {
            budget.release(foldBytes);
            foldBytes = 0;
            scheduleFold = null;
        }

        @Override
        public void close() {
            if (computation != null) computation.close();
            if (verifying != null) verifying.close();
            verifying = null;
            if (productionProof != null) productionProof.close();
            productionProof = null;
            if (startupGuard != null) startupGuard.close();
            startupGuard = null;
            if (stage != Stage.CHECKED && stage != Stage.COMPLETE) stage = Stage.RETIRED;
            if (loans != null) loans.close();
            loans = null;
            funding = null;
            releaseFold();
        }

        Candidate(PlanStep witness, Map<String, GraphRecipe<K>> relevant, K target, long amount, Map<K, Long> stock,
                  Map<K, Long> requiredSeeds, Set<K> external, boolean preserve, boolean force, boolean preview,
                  PlanningBudget budget, long started) {
            this(witness, relevant, target, amount, stock, requiredSeeds, external, preserve, force, preview, budget, started, GraphMode.FULL);
        }

        Candidate(PlanStep witness, Map<String, GraphRecipe<K>> relevant, K target, long amount, Map<K, Long> stock,
                  Map<K, Long> requiredSeeds, Set<K> external, boolean preserve, boolean force, boolean preview,
                  PlanningBudget budget, long started, GraphMode mode) {
            try (var costs = budget.trace(PlanningCostTrace.Stage.ASSEMBLE)) {
                this.mode = mode;
                this.witness = witness;
                this.relevant = relevant;
                startupRecipes = relevant.values();
                this.target = target;
                this.amount = amount;
                this.stock = stock;
                this.requiredSeeds = Map.copyOf(requiredSeeds);
                productionSeeds = this.requiredSeeds;
                this.external = external;
                this.preserve = preserve;
                this.force = force;
                this.preview = preview;
                this.budget = budget;
                this.started = started;
                bindings = new WordBindings(witness);
                seeds.putAll(requiredSeeds);
            }
        }

        boolean step() {
            if (stage == Stage.RETIRED) throw new IllegalStateException("Candidate assembly retired");
            // A continuation can open the next subtask without paying work
            // itself. Cancellation must still be observed at that boundary.
            budget.checkCancellation();
            if (stage == Stage.CHECKED || stage == Stage.COMPLETE) return true;
            try (var costs = budget.trace(PlanningCostTrace.Stage.ASSEMBLE)) {
                // Empty edges such as SEEDS -> OPENING -> FUND are not a
                // yielded search. Follow only forward stage changes while
                // the same owner still has its grant. A parked cursor or
                // any charged visit always returns control to its caller.
                long start = budget.turnTicks();
                Stage previous;
                do {
                    previous = stage;
                    if (stepMeasured()) {
                        if (stage != Stage.CHECKED) stage = Stage.COMPLETE;
                        return true;
                    }
                    if (stage == previous || budget.turnTicks() != start || !budget.continueTurn()) return false;
                    budget.checkCancellation();
                } while (true);
            } catch (RuntimeException | Error failure) {
                stage = Stage.RETIRED;
                close();
                throw failure;
            }
        }

        /**
         * A terminal-boundary search treats the allowed purchases as
         * available. Assembly still charges those keys against the actual
         * inventory and uses the original production and seed contract.
         */
        Candidate<K> countContract(GraphCompiler<K> compiler, Set<String> excluded,
                                   Map<K, Long> originalSeeds, Set<K> terminals) {
            startupCatalog(mode == GraphMode.FULL ? compiler.verificationCatalog() : compiler.catalog(), excluded);
            productionContract(originalSeeds);
            purchases = preview ? terminals : null;
            return this;
        }

        // The forced, gross-output case has already completed both the
        // physical replay and production proof on this very plan. A normal
        // assembly (including one with sufficient net output) still needs
        // its first physical replay. Never transfer this receipt to a copy,
        // another stock view or a funded preview.
        PlanVerification<K> pendingReplay() {
            if (preview || plan == null || plan != proposed)
                throw new IllegalStateException("Replay requires this assembly's funded plan");
            return stage == Stage.CHECKED ? null : new PlanVerification<>(plan, budget, this);
        }

        long witnessBytes() {
            if (plan == null) throw new IllegalStateException("No completed witness");
            return 1024L + 192L * bindings.nodes() + (plan.knownPatternTimes() == null ? 160L : 416L) * plan.recipes().size() +
                    320L * (plan.initialExact().size() + plan.missingExact().size() + plan.seeds().size());
        }

        Candidate<K> startupCatalog(Collection<GraphRecipe<K>> available, Set<String> excluded) {
            if (stage != Stage.BIND) throw new IllegalStateException("Candidate assembly already started");
            startupRecipes = available; startupExcluded = excluded;
            checkStartup = true; // This catalog may contain producers outside the word.
            return this;
        }

        // If the selected recipes cover the startup catalog, their physical
        // outputs include every net producer. The startup relaxation has
        // no roots unless delivery spends one of those keys.
        private boolean startupRoot(K key) {
            return loops.produces(key) && !external.contains(key) &&
                    SeedStartupGuard.spendsAfterDelivery(summary, key, target, amount);
        }

        /** Extra retention goals may help construct a word, but must not make
         * otherwise unnecessary target turnover a forced-production proof. */
        Candidate<K> productionContract(Map<K, Long> originalSeeds) {
            if (stage != Stage.BIND) throw new IllegalStateException("Candidate assembly already started");
            productionSeeds = Map.copyOf(originalSeeds);
            return this;
        }

        // Count replay can reserve space for the next binding visit without
        // owning or peeking inside the mutable traversal stack.
        GraphRecipe<K> nextNewBinding() {
            var batch = bindings.nextBatch();
            return batch == null || used.containsKey(batch.recipe()) ? null : relevant.get(batch.recipe());
        }

        long pendingNodes() { return bindings.pendingNodes(); }
        long pendingEdges() { return bindings.pendingEdges(); }
        long pendingLeaves() { return bindings.pendingLeaves(); }

        private boolean stepMeasured() {
            if (stage == Stage.BIND) {
                if (bindings.hasNext()) {
                    var batch = bindings.visit(budget);
                    if (batch == null) return false;
                    String id = batch.recipe();
                    GraphRecipe<K> recipe = relevant.get(id);
                    // An invalid lifted binding rejects this word alone. The
                    // wider seed-verification catalog cannot authorize it.
                    if (recipe == null) return true;
                    boolean first = used.putIfAbsent(id, recipe) == null;
                    if (first && scheduleFold != null && scheduleFold.bindings().get(id) != recipe) releaseFold();
                    if (preserve && mode == GraphMode.FULL) {
                        // A zero-run opcode still names a binding but adds
                        // no edge until a live occurrence uses that recipe.
                        if (batch.runs() > 0) {
                            if (first || dormant != null && dormant.remove(id)) loops.include(recipe);
                        } else if (first) {
                            if (dormant == null) dormant = new HashSet<>();
                            dormant.add(id);
                        }
                    }
                } else {
                    budget.check();
                    if (scheduleFold != null && scheduleFold.bindings().size() != used.size()) releaseFold();
                    if (scheduleFold != null) summary = scheduleFold.summary();
                    else if (sharedSummaries != null) {
                        priced = sharedSummaries.get(witness);
                        if (priced != null) summary = priced.summary();
                    }
                    if (summary == null) {
                        // Cache counts only while folding the final word. A
                        // nested word stays on the ordinary counting path.
                        long bytes = 256L * used.size();
                        boolean batches = !preview &&
                                witness instanceof PlanStep.Sequence && budget.tryReserve(bytes);
                        if (batches) foldBytes = bytes;
                        computation = sharedSummaries == null ? new SummaryComputation<>(witness, used, budget, batches) :
                                SummaryComputation.priced(witness, used, budget, batches);
                    }
                    stage = Stage.SUMMARY;
                }
            } else if (stage == Stage.SUMMARY) {
                if (summary == null) {
                    if (!computation.step()) return false;
                    summary = computation.result();
                    if (sharedSummaries != null) {
                        priced = computation.pricedResult();
                        sharedSummaries.put(witness, priced);
                    }
                }
                budget.check();
                // A productive startup may consume an initial target seed.
                // Requiring the entire order as NET gain would discard valid
                // integer schedules after the count model already found them.
                // Admit positive-gain candidates to the same final production
                // proof as regional plans; gross turnover alone is insufficient.
                if (force && summary.delta(target).signum() <= 0) return true;
                if (preserve && mode == GraphMode.FULL)
                    checkStartup |= used.size() != relevant.size() || startupRoot(target);
                keys = summary.required().keySet().iterator();
                stage = Stage.SEEDS;
            } else if (stage == Stage.SEEDS) {
                if (!preserve || mode == GraphMode.ACYCLIC) {
                    stage = Stage.OPENING;
                    return false;
                }
                if (loops.pending() != null) {
                    K key = loops.pending();
                    if (loops.advance(budget)) {
                        // A batched loan may not fit the ledger. Decline
                        // this order only, never truncate the obligation.
                        if (summary.required(key).compareTo(ExactAmounts.LONG_MAX) > 0) {
                            budget.note("allocation_seed", "candidate_declined; reason=seed_capacity");
                            return true;
                        }
                        seeds.merge(key, CheckedAmounts.amount(summary.required(key)), Math::max);
                    }
                } else if (keys.hasNext()) {
                    budget.check();
                    K key = keys.next();
                    if (!checkStartup) checkStartup = startupRoot(key);
                    if (summary.required(key).signum() > 0 && summary.delta(key).signum() >= 0) loops.begin(key);
                } else {
                    if (!checkStartup) { stage = Stage.OPENING; return false; }
                    startupGuard = new SeedStartupGuard<>(startupRecipes, startupExcluded, summary, stock, seeds, external, target, amount, budget);
                    startupGuard.isolatedWear(isolatedWear);
                    stage = Stage.STARTUP;
                }
            } else if (stage == Stage.OPENING) {
                funding = new PlanFunding<>(summary, target, amount, seeds, stock, external, initial, missing);
                stage = Stage.FUND;
            } else if (stage == Stage.FUND) {
                if (funding.hasNext()) {
                    K deficit = funding.step(budget);
                    if (deficit != null) {
                        if (!preview || purchases != null && !purchases.contains(deficit)) return true;
                        if (!(startupRecipes instanceof GraphRecipeCatalog<?> catalog) ||
                                !catalog.producerIndexAvailable() || catalog.hasProducer(deficit)) intermediateDeficit = true;
                    }
                } else {
                    budget.check();
                    initialBeyondLong = funding.wide();
                    funding = null;
                    proposed = new GraphPlan<>(target, amount, preserve, witness, used, initial, seeds, missing,
                            missing.isEmpty() ? GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL : GraphPlan.Result.MISSING_INPUT,
                            budget.nodes(), System.nanoTime() - started);
                    if (scheduleFold != null && scheduleFold.counts() != null) proposed.retainCounts(scheduleFold.counts());
                    else if (computation != null) proposed.retainBatches(computation, used);
                    if (force && summary.delta(target).compareTo(BigInteger.valueOf(amount)) < 0) {
                        // Replay this exact word with its deficits funded. The
                        // resulting receipt applies to the bill, never to the
                        // original stock unless the order is already funded.
                        verifying = proposed.feasible() ? new PlanVerification<>(proposed, budget, this) :
                                PlanVerification.folded(proposed.fundedForVerification(), budget, witness, summary);
                        stage = Stage.VERIFY;
                        return false;
                    }
                    proposed.retainNetAssembly(this);
                    plan = proposed;
                    return true;
                }
            } else if (stage == Stage.VERIFY) {
                if (!verifying.step()) return false;
                if (productionProof == null) productionProof = new ForceCraftProof<>(proposed, verifying, productionSeeds, budget);
                if (!productionProof.step()) return false;
                if (productionProof.proved()) plan = proposed;
                close();
                stage = Stage.CHECKED;
                return true;
            } else if (stage == Stage.STARTUP) {
                if (startupGuard != null) {
                    if (!startupGuard.step()) return false;
                    if (!startupGuard.lost().isEmpty()) {
                        loans = startupGuard.takeLoans();
                        startupLoans = loans.amounts;
                    }
                    startupGuard.close();
                    startupGuard = null;
                }
                while (loans != null && loans.hasNext()) {
                    loans.apply(seeds);
                    if (loans.hasNext() && !budget.continueTurn()) return false;
                }
                stage = Stage.OPENING;
            }
            return false;
        }
    }
}
