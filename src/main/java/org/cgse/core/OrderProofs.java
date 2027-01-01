// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** One immutable order's explanations, translated by recipe identity across strategies. */
final class OrderProofs<K> implements AutoCloseable, PlanningBudget.Reclaimable {

    RecipeCountModel<K> model;
    private final PlanningBudget budget;
    private final CountConflictPool conflicts;
    private static final CountConflict ROOT = new CountConflict(List.of());
    // Append order remains stable while a source cursor is parked. Keep a
    // set for deduplication and one indexed reference per retained core.
    private final Set<Map<K, Integer>> sourceCores = new HashSet<>();
    private final List<Map<K, Integer>> sourceOrder = new ArrayList<>();
    private long jumps, imported, propagated, memory;
    private boolean rootBlocked;
    private long prefixRevision = -1;
    private List<CountConflict> prefixConflicts = List.of();

    OrderProofs(RecipeCountModel<K> model, PlanningBudget budget) {
        this.budget = budget;
        conflicts = new CountConflictPool(budget);
        if (model != null) adopt(model);
    }

    void adopt(RecipeCountModel<K> value) {
        if (model != null) return;
        model = value;
    }

    void publish(RecipeCountModel<K> from, Collection<CountConflict> learned) {
        if (learned.isEmpty()) return;
        var columns = columns(from);
        if (columns == Columns.FOREIGN) return;
        recordRoot(learned);
        var mapped = columns == Columns.ALIGNED ? learned : translate(learned, from, model);
        imported += mapped.size();
        conflicts.add(mapped);
    }

    // An unconditional contradiction in the all-source count model is
    // durable even if no optional pool entry fits. An empty source core
    // alone says nothing about mixtures of sources.
    private void recordRoot(Collection<CountConflict> learned) {
        for (var conflict : learned) if (conflict.assumptions().isEmpty()) {
            rootBlocked = true;
            return;
        }
    }

    boolean rootBlocked() { return rootBlocked; }

    List<CountConflict> forModel(RecipeCountModel<K> to) {
        if (!rootBlocked && conflicts.isEmpty()) return List.of();
        var columns = columns(to);
        if (columns == Columns.FOREIGN) return List.of();
        if (rootBlocked) return List.of(ROOT);
        var rows = conflicts.snapshot();
        return columns == Columns.ALIGNED ? rows : translate(rows, model, to);
    }

    private enum Columns { FOREIGN, ALIGNED, PERMUTED }

    private Columns columns(RecipeCountModel<K> other) {
        if (model != null && model == other) return Columns.ALIGNED;
        var match = new Match(other);
        while (!match.step()) { /* A direct snapshot has no suspended owner. */ }
        return match.result;
    }

    /** Two independent directions. A pause with no new publication is
     * constant cost even if the active solver numbers columns differently. */
    final class Exchange {
        private final RecipeCountModel<K> local;
        private final CountConflictPool pool;
        private final Delivery incoming = new Delivery(), outgoing = new Delivery();
        private Match match;
        private Columns columns;

        private Exchange(RecipeCountModel<K> local, CountConflictPool pool) {
            this.local = local;
            this.pool = pool;
            if (local == model) columns = Columns.ALIGNED;
        }

        /** These two frozen models belong to this exchange only. Do not
         * compare either domain until it has a fact to offer. */
        boolean ready() {
            if (columns != null || !rootBlocked && conflicts.isEmpty() && pool.isEmpty()) return true;
            if (match == null) match = new Match(local);
            if (!match.step()) return false;
            columns = match.result;
            match = null;
            return true;
        }

        boolean closesModel() { return rootBlocked && ready() && columns != Columns.FOREIGN; }

        void receive() { incoming.transfer(conflicts, pool); }
        void publish() { outgoing.transfer(pool, conflicts); }

        private final class Delivery {
            long seen, evictions, retry, attempted, attemptedEvictions;

            void transfer(CountConflictPool source, CountConflictPool destination) {
                budget.checkpoint();
                if (source.isEmpty()) return;
                long revision = source.revision();
                boolean lost = evictions != destination.evictions();
                if (!lost && seen == revision) return;
                if (attempted == revision && attemptedEvictions == destination.evictions() && retry > budget.availableBytes()) return;
                if (!ready() || columns == Columns.FOREIGN) return;
                var rows = source.since(lost ? 0 : seen);
                // Record an unconditional proof before an optional remapping
                // of other clauses can run out of work.
                if (source == pool) recordRoot(rows);
                if (columns == Columns.PERMUTED) {
                    if (source == pool) rows = translate(rows, local, model);
                    else rows = translate(rows, model, local);
                }
                if (source == pool) imported += rows.size();
                // A transfer only appends facts the sender already owns. If
                // nothing else was due in the opposite direction, do not
                // translate those same facts back on the very next visit.
                var reverse = this == incoming ? outgoing : incoming;
                boolean current = reverse.seen == destination.revision() && reverse.evictions == source.evictions();
                retry = destination.transfer(rows);
                if (current) reverse.seen = destination.revision();
                attempted = revision;
                attemptedEvictions = destination.evictions();
                // No advance on a partial import. A later withdrawal by
                // another publisher reopens the complete resident snapshot.
                if (retry == 0) {
                    seen = revision;
                    evictions = destination.evictions();
                }
            }
        }
    }

    Exchange connect(RecipeCountModel<K> owner, CountConflictPool pool) {
        adopt(owner);
        return new Exchange(owner, pool);
    }

    /** A count conflict concerns the full balance and scheduling model.
     * Failed automatic seed verification alone cannot generate a conflict.
     * Moving a live search still requires CountSourceMatch's stronger check.
     * Each complete closure already has exactly one column per recipe id. */
    private final class Match {
        private final RecipeCountModel<K> other;
        private Iterator<String> excluded;
        private Iterator<K> stock, supply;
        private Iterator<Map.Entry<K, BigInteger>> goals, production;
        private int column, slot;
        private GraphRecipe<K> left, right;
        private Iterator<Map.Entry<K, Long>> outputs;
        private Columns result = Columns.ALIGNED;

        Match(RecipeCountModel<K> other) { this.other = other; }

        boolean step() {
            if (result == Columns.FOREIGN) return true;
            try {
                do {
                    if (excluded == null) {
                        budget.cacheScan();
                        if (!open()) return decline();
                    } else if (excluded.hasNext()) {
                        budget.cacheScan();
                        if (!other.verificationExcluded.contains(excluded.next())) return decline();
                    } else if (stock.hasNext()) {
                        if (!PlanningInventory.matchesBatch(model.stock, other.stock, stock, budget)) return decline();
                    } else if (goals.hasNext()) {
                        if (!sameAmount(goals, other.goals)) return decline();
                    } else if (production.hasNext()) {
                        if (!sameAmount(production, other.productionGoals)) return decline();
                    } else if (supply.hasNext()) {
                        budget.cacheScan();
                        if (!other.external.contains(supply.next())) return decline();
                    } else if (left != null && slot < left.slots().size()) {
                        budget.cacheScan();
                        if (!left.slots().get(slot).equals(right.slots().get(slot))) return decline();
                        slot++;
                    } else if (outputs != null && outputs.hasNext()) {
                        budget.cacheScan();
                        var item = outputs.next();
                        if (!item.getValue().equals(right.outputs().get(item.getKey()))) return decline();
                    } else if (column < model.recipes.size()) {
                        budget.cacheScan();
                        if (!recipe()) return decline();
                    } else {
                        budget.checkpoint();
                        return true;
                    }
                } while (!budget.yieldRequested());
                return false;
            } catch (RuntimeException failure) {
                result = Columns.FOREIGN;
                budget.failedLookup("order_conflicts", failure);
                return true;
            }
        }

        private boolean decline() {
            result = Columns.FOREIGN;
            return true;
        }

        private boolean open() {
            if (model == null || other == null || model.sourceCatalog == null || other.sourceCatalog == null ||
                    model.sourceScope == null || other.sourceScope == null ||
                    model.graphMode != other.graphMode || !model.keys.get(0).equals(other.keys.get(0)) ||
                    model.verificationExcluded.size() != other.verificationExcluded.size() ||
                    model.stock.size() != other.stock.size() || model.external.size() != other.external.size() ||
                    model.goals.size() != other.goals.size() || model.productionGoals.size() != other.productionGoals.size() ||
                    model.recipes.size() != other.recipes.size()) return false;
            excluded = model.verificationExcluded == other.verificationExcluded ? Collections.emptyIterator()
                    : model.verificationExcluded.iterator();
            stock = model.stock == other.stock ? Collections.emptyIterator() : model.stock.keySet().iterator();
            goals = model.goals.entrySet().iterator();
            production = model.productionGoals.entrySet().iterator();
            supply = model.external == other.external ? Collections.emptyIterator() : model.external.iterator();
            if (model.recipes == other.recipes) column = model.recipes.size();
            return true;
        }

        private boolean sameAmount(Iterator<Map.Entry<K, BigInteger>> values, Map<K, BigInteger> destination) {
            budget.cacheScan();
            var item = values.next();
            var amount = destination.get(item.getKey());
            return amount != null && PlanningInventory.sameExact(item.getValue(), amount);
        }

        private boolean recipe() {
            left = model.recipes.get(column);
            right = other.recipes.get(column++);
            if (!left.id().equals(right.id())) {
                result = Columns.PERMUTED;
                right = other.closure.bindings().get(left.id());
                if (right == null) return false;
            }
            if (left == right) {
                left = null;
                return true;
            }
            if (!left.binding().equals(right.binding()) || left.slots().size() != right.slots().size() ||
                    left.outputs().size() != right.outputs().size()) return false;
            slot = 0;
            outputs = left.outputs().entrySet().iterator();
            return true;
        }
    }

    private List<CountConflict> translate(Collection<CountConflict> values, RecipeCountModel<K> from, RecipeCountModel<K> to) {
        var positions = to.closure.bindings().columns;
        List<CountConflict> result = new ArrayList<>();
        for (var conflict : values) {
            List<ExactLinearProgram.Constraint> assumptions = new ArrayList<>();
            for (var row : conflict.assumptions()) {
                Map<Integer, BigInteger> terms = new LinkedHashMap<>();
                for (var term : row.terms().entrySet()) {
                    budget.charge(1);
                    terms.put(positions.get(from.recipes.get(term.getKey()).id()), term.getValue());
                }
                assumptions.add(new ExactLinearProgram.Constraint(terms, row.upper()));
            }
            result.add(new CountConflict(assumptions));
        }
        return result;
    }

    // Unlike a count clause, ordinal choices cannot be remapped by recipe id.
    boolean sameSources(GraphCompiler<K> compiler, K target, Set<K> additional, Set<String> excluded) {
        budget.cacheScan();
        if (model == null || model.sourceScope != compiler.sourceScope || model.sourceCatalog != compiler.catalog() ||
                model.graphMode != compiler.mode() || !sameSet(model.verificationExcluded, excluded) ||
                !model.keys.get(0).equals(target) || !model.goals.containsKey(target) ||
                model.goals.size() != additional.size() + (additional.contains(target) ? 0 : 1)) return false;
        for (K key : additional) {
            budget.cacheScan();
            if (!model.goals.containsKey(key)) return false;
        }
        return true;
    }

    private boolean sameSet(Set<?> left, Set<?> right) {
        if (left == right) return true;
        if (left.size() != right.size()) return false;
        for (var key : left) {
            budget.cacheScan();
            if (!right.contains(key)) return false;
        }
        return true;
    }

    CountConflict rejectedSupport(Set<String> allowed) {
        if (rootBlocked) return ROOT;
        BigInteger[] low = new BigInteger[model.recipes.size()], high = new BigInteger[low.length];
        Arrays.fill(low, BigInteger.ZERO);
        for (int i = 0; i < high.length; i++) if (!allowed.contains(model.recipes.get(i).id())) high[i] = BigInteger.ZERO;
        for (var conflict : conflicts.snapshot()) if (conflict.impliedBy(low, high, budget)) {
            conflicts.used(List.of(conflict));
            return conflict;
        }
        return null;
    }

    boolean rejectedPrefix(Map<String, BigInteger> counts) {
        if (model == null) return false;
        BigInteger[] lower = new BigInteger[model.recipes.size()], upper = new BigInteger[lower.length];
        for (int i = 0; i < lower.length; i++) lower[i] = counts.getOrDefault(model.recipes.get(i).id(), BigInteger.ZERO);
        for (var conflict : prefixConflicts()) if (conflict.impliedBy(lower, upper, budget)) {
            conflicts.used(List.of(conflict));
            return true;
        }
        return false;
    }

    boolean hasCountConflicts() {
        return model != null && !conflicts.isEmpty();
    }

    boolean hasPrefixConflicts() {
        return model != null && !prefixConflicts().isEmpty();
    }

    private List<CountConflict> prefixConflicts() {
        if (prefixRevision != conflicts.revision()) {
            // A prefix has lower counts, but no upper bounds on future runs.
            // An assumption with a positive coefficient cannot be implied.
            // Negating such an unresolved assumption also cannot bound a
            // monotone prefix. Keep it in the general pool, not this hot path.
            prefixConflicts = conflicts.snapshot().stream().filter(conflict -> conflict.assumptions().stream()
                    .allMatch(row -> row.terms().values().stream().allMatch(value -> value.signum() <= 0))).toList();
            prefixRevision = conflicts.revision();
        }
        return prefixConflicts;
    }

    /** Propagate a learned clause before allocation creates a forbidden batch. */
    BigInteger maximumAdditional(Map<String, BigInteger> counts, String recipe, BigInteger maximum) {
        return maximumAdditional(counts, Map.of(recipe, BigInteger.ONE), maximum);
    }

    /** A compiled block uses the same recipe coordinates as every other strategy. */
    BigInteger maximumAdditional(Map<String, BigInteger> counts, Map<String, BigInteger> block, BigInteger maximum) {
        if (!hasPrefixConflicts()) return maximum;
        BigInteger[] lower = new BigInteger[model.recipes.size()], upper = new BigInteger[lower.length];
        for (int i = 0; i < lower.length; i++) lower[i] = counts.getOrDefault(model.recipes.get(i).id(), BigInteger.ZERO);
        for (var conflict : prefixConflicts()) {
            var implication = conflict.propagate(lower, upper, budget);
            if (implication == null) continue;
            if (implication.row() == null) return BigInteger.ZERO;
            var row = implication.row();
            if (row.terms().values().stream().anyMatch(v -> v.signum() < 0)) continue;
            BigInteger coefficient = BigInteger.ZERO;
            for (var term : row.terms().entrySet()) {
                budget.charge(1);
                coefficient = coefficient.add(term.getValue().multiply(block.getOrDefault(model.recipes.get(term.getKey()).id(), BigInteger.ZERO)));
            }
            if (coefficient.signum() <= 0) continue;
            // These are final count constraints. A negative coefficient could
            // be repaired by a later source, so only nonnegative rows bound a
            // monotone execution prefix without upper bounds on its suffix.
            BigInteger minimum = BigInteger.ZERO;
            for (var term : row.terms().entrySet()) {
                budget.charge(1);
                minimum = minimum.add(term.getValue().multiply(lower[term.getKey()]));
            }
            BigInteger permitted = row.upper().subtract(minimum).divide(coefficient).max(BigInteger.ZERO);
            if (permitted.compareTo(maximum) < 0) {
                conflicts.used(List.of(conflict));
                propagated++;
                maximum = permitted;
            }
        }
        return maximum;
    }

    void learnSource(Map<K, Integer> core) {
        if (sourceCores.contains(core)) return;
        long bytes = 192L + 64L * core.size();
        if (!budget.tryReserveSpare(bytes)) return;
        memory += bytes;
        var copy = Collections.unmodifiableMap(new LinkedHashMap<>(core));
        if (sourceCores.add(copy)) sourceOrder.add(copy);
        budget.algorithmEvent(AlgorithmEvent.CONFLICT);
    }

    Map<K, Integer> sourceConflict(Map<K, Integer> assignment) {
        return sourceConflict(assignment, assignment.keySet());
    }

    Map<K, Integer> sourceConflict(Map<K, Integer> assignment, Set<K> selected) {
        var lookup = sourceLookup(assignment, selected);
        if (lookup == null) return null;
        while (!lookup.step()) { /* Drain this query for a direct caller. */ }
        return lookup.result();
    }

    SourceLookup sourceLookup(Map<K, Integer> assignment, Set<K> selected) {
        return sourceLookup(assignment, selected, null);
    }

    SourceLookup sourceLookup(Map<K, Integer> assignment, Set<K> selected, SourceLookup before) {
        // Adding a selected-key requirement can only reject more cores.
        // Reuse a completed negative prefix only for this order and the
        // exact immutable decisions just compiled. Appends remain visible.
        int start = before != null && selected != null && assignment instanceof GraphSourceChoices<?> &&
                before.covers(this, assignment) ? before.cursor : 0;
        return start == sourceOrder.size() ? null : new SourceLookup(assignment, selected, start);
    }

    /** Before compilation all omitted choices mean source zero. After
     * compilation only selected keys are in scope. Probe just the conflict
     * literals instead of materializing a full map for every graph. */
    final class SourceLookup {
        private final Map<K, Integer> assignment;
        private final Set<K> selected;
        private int cursor;
        private Map<K, Integer> core;
        private Iterator<Map.Entry<K, Integer>> entries;
        private boolean finished;

        private SourceLookup(Map<K, Integer> assignment, Set<K> selected, int start) {
            this.assignment = assignment;
            this.selected = selected;
            cursor = start;
        }

        private boolean covers(OrderProofs<K> owner, Map<K, Integer> choices) {
            return OrderProofs.this == owner && assignment == choices && selected == null && finished && core == null;
        }

        boolean step() {
            if (finished) return true;
            try {
                int left = budget.scanBatch(Integer.MAX_VALUE);
                do {
                    budget.cacheScan();
                    if (entries == null) {
                        core = sourceOrder.get(cursor++);
                        entries = core.entrySet().iterator();
                    }
                    if (entries.hasNext()) {
                        var entry = entries.next();
                        K key = entry.getKey();
                        if (selected != null && !selected.contains(key) ||
                                !entry.getValue().equals(assignment.getOrDefault(key, 0))) {
                            core = null;
                            entries = null;
                            if (cursor < sourceOrder.size()) continue;
                        } else if (entries.hasNext()) continue;
                    }
                    budget.checkpoint();
                    if (core != null) jumps++;
                    return finished = true;
                } while (--left != 0 && !budget.yieldRequested());
                return false;
            } catch (RuntimeException failure) {
                core = null;
                cursor = 0;
                finished = true;
                budget.failedLookup("source_conflict", failure);
                return true;
            }
        }

        Map<K, Integer> result() { return finished ? core : null; }
    }

    @Override
    public void trim(long request, PlanningBudget.Pressure level) {
        conflicts.trim(request, level);
        if (prefixRevision != conflicts.revision()) prefixConflicts = List.of();
    }

    @Override
    public void close() {
        budget.note("order_conflicts", "transferred=" + imported + "; source_cores=" + sourceCores.size() + "; backjumps=" + jumps +
                "; allocation_propagations=" + propagated);
        conflicts.close();
        budget.release(memory);
        memory = 0;
        if (model != null) model.close();
    }
}
