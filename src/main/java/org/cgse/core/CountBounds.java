// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Work-queue integer bound propagation over joint material and branch constraints. */
final class CountBounds implements AutoCloseable {
    private final List<ExactLinearProgram.Constraint> rows;
    private final List<ExactLinearProgram.Constraint> originalRows;
    private final int assumptionStart;
    private final PlanningBudget budget;
    private final BigInteger[] lower, upper;
    private final List<List<Integer>> affected = new ArrayList<>();
    private final ArrayDeque<Integer> queue = new ArrayDeque<>();
    private final BitSet queued = new BitSet();
    private final Sweep sweep = new Sweep();
    private Posting posting;
    private long memory, derivedBytes;
    private final long originalEntries;
    private long subscriptions;
    private Seed inheritedRows;
    private Preparation preparation;
    private boolean complete, blocked, declined;
    private boolean combined;
    private Elimination elimination;
    private long propagated;
    private boolean tryRatios;
    private long ratioMemory;
    private CountRatioForest ratios;
    private CountRatioForest.Proposal proposal;
    private CountParameterSearch parameters;
    private boolean offerCounts;
    private java.util.function.Consumer<CountParameterSearch> parameterSearch;

    /** An integer branch owns the search on both finite and open domains.
     * Explicit standalone callers can instead ask for a checked proposal. */
    void enableCandidates(java.util.function.Consumer<CountParameterSearch> sink) {
        offerCounts = CountAlgorithm.VIEWS.enabled(budget) && CountViewCursor.Engine.RATIO_PARAMETERS.enabled(budget);
        parameterSearch = sink;
    }

    void enableCandidates() { enableCandidates(null); }
    private final boolean explain;
    private final List<BitSet> rowReasons = new ArrayList<>();
    private final BitSet[] lowerReasons, upperReasons;
    private BitSet conflict;
    // A source id is useful only for an endpoint established by a single
    // ordinary propagation from this model. Zero denotes the initial box.
    private int[] lowerSource, upperSource;
    private int contradictionRow = -1, oppositeRow = -1;
    private boolean traceable, ordinary = true;
    private BitSet settled = new BitSet(0);
    private final Set<CountConflict> usedConflicts = new LinkedHashSet<>();
    private final Set<ExactLinearProgram.Constraint> propagatedRows = new HashSet<>();
    private List<CountConflict> checking = List.of();
    private int firstConflict, conflictCursor;

    /** One immutable image per parent. Only the references, never its
     * arrays or derived rows, are copied into pending siblings. */
    private static final class Image {

        final List<ExactLinearProgram.Constraint> globals, assumptions, rows;
        final List<List<Integer>> affected;
        final Set<ExactLinearProgram.Constraint> propagated;
        final List<BitSet> rowReasons;
        final BigInteger[] lower, upper;
        final BitSet[] lowerReasons, upperReasons;
        final Collection<Integer> pending;
        final int notifying, edge;
        final boolean high;
        final long extra;

        Image(CountBounds source) {
            // originalRows is an immutable branch domain. Explained bounds
            // always own their endpoints. finish() seals every index, queue
            // and reason (step and both learning entries then reject edits).
            // Children copy incrementally on recovery; never lend live arrays.
            globals = source.originalRows.subList(0, source.assumptionStart);
            assumptions = source.originalRows.subList(source.assumptionStart, source.originalRows.size());
            boolean sealed = source.complete;
            rows = sealed ? source.rows : List.copyOf(source.rows);
            affected = sealed ? source.affected : source.affected.stream().map(List::copyOf).toList();
            propagated = sealed ? source.propagatedRows : Set.copyOf(source.propagatedRows);
            rowReasons = sealed ? source.rowReasons : new ArrayList<>(source.rowReasons);
            lower = sealed ? source.lower : source.lower.clone();
            upper = sealed ? source.upper : source.upper.clone();
            lowerReasons = sealed ? source.lowerReasons : source.lowerReasons.clone();
            upperReasons = sealed ? source.upperReasons : source.upperReasons.clone();
            pending = sealed ? source.queue : List.copyOf(source.queue);
            notifying = source.sweep.notifying;
            edge = source.sweep.edge;
            high = source.sweep.high;
            extra = source.derivedBytes;
        }

    }

    /** All aliases age and retire together. Never touch branch state from
     * a pressure callback: another worker may already be opening a child. */
    static final class Checkpoints implements PlanningBudget.Reclaimable {
        private final Set<Seed> live = new LinkedHashSet<>();

        @Override
        public synchronized void trim(long request, PlanningBudget.Pressure level) {
            if (level != PlanningBudget.Pressure.CACHE) return;
            for (var it = live.iterator(); it.hasNext();) {
                Seed seed = it.next();
                if (seed.budget.shortage(request) == 0) break;
                if (seed.readers != 0) continue;
                it.remove();
                seed.drop();
            }
        }
    }

    static final class Seed implements AutoCloseable {
        private final Checkpoints cache;
        private final PlanningBudget budget;
        private final long bytes;
        private int owners = 1, readers;
        private Image image;

        private Seed(CountBounds source, long bytes, Checkpoints cache) {
            this.budget = source.budget;
            this.bytes = bytes;
            this.cache = cache;
            image = new Image(source);
            budget.checkpoint();
            synchronized (cache) { cache.live.add(this); }
        }

        Seed retain() {
            synchronized (cache) {
                if (image == null || owners == 0) return null;
                owners++;
                return this;
            }
        }

        private Image acquire() {
            synchronized (cache) {
                if (image == null || owners == 0) return null;
                readers++;
                return image;
            }
        }

        private void drop() {
            image = null;
            budget.release(bytes);
        }

        private void release(boolean reader) {
            synchronized (cache) {
                if (reader) readers--;
                else owners--;
                if (image != null && owners == 0 && readers == 0) {
                    cache.live.remove(this);
                    drop();
                }
            }
        }

        @Override
        public void close() { release(false); }
    }

    // The propagation kernel starts counts at zero. Never import this
    // implicit non-negativity constraint into a signed coordinate system.
    static boolean supports(BigInteger[] lower) {
        for (var bound : lower) if (bound == null || bound.signum() < 0) return false;
        return true;
    }

    CountBounds(int variables, List<ExactLinearProgram.Constraint> rows, PlanningBudget budget) {
        this(variables, rows, budget, -1);
    }

    CountBounds(int variables, List<ExactLinearProgram.Constraint> rows, PlanningBudget budget, int assumptionStart) {
        this(variables, rows, budget, assumptionStart, null);
    }

    CountBounds(int variables, List<ExactLinearProgram.Constraint> rows, PlanningBudget budget, int assumptionStart, Seed seed) {
        this(variables, rows, budget, assumptionStart, seed, true, null, null);
    }

    /** Cheap necessary check; leave consequence generation to the full count search. */
    static CountBounds propagationOnly(int variables, List<ExactLinearProgram.Constraint> rows, PlanningBudget budget) {
        return new CountBounds(variables, rows, budget, -1, null, false, null, null);
    }

    /** Identical columns can be replaced by their sum. The representative
     * carries the proven lower bound for that sum, its aliases are fixed at
     * zero. Used for propagation only, never for recovering a physical word. */
    static CountBounds groupedPropagation(BigInteger[] floors, List<ExactLinearProgram.Constraint> rows,
                                          PlanningBudget budget) {
        var result = propagationOnly(floors.length, rows, budget);
        for (int i = 0; i < floors.length; i++) {
            if (floors[i] == null) result.upper[i] = BigInteger.ZERO;
            else result.lower[i] = floors[i];
        }
        return result;
    }

    // These arrays are owned by the requesting node in this exact domain.
    // Mutate only by sound intersections. A refused allocation leaves the
    // endpoints intact, and an interrupted sweep keeps its completed work.
    // Explanation and conflict learning always start with separate state.
    static CountBounds propagateInto(BigInteger[] low, BigInteger[] high,
                                     List<ExactLinearProgram.Constraint> rows, PlanningBudget budget) {
        return new CountBounds(low.length, rows, budget, -1, null, true, low, high);
    }

    private CountBounds(int variables, List<ExactLinearProgram.Constraint> rows, PlanningBudget budget,
                        int assumptionStart, Seed seed, boolean combine, BigInteger[] low, BigInteger[] high) {
        if (seed == null) budget.checkpoint();
        this.rows = new ArrayList<>(rows.size());
        if (rows instanceof CountBranchRows initial) {
            originalRows = initial;
            originalEntries = initial.entries;
        } else {
            originalRows = List.copyOf(rows);
            long entries = 0;
            for (var row : originalRows) entries += row.terms().size();
            originalEntries = entries;
        }
        this.assumptionStart = assumptionStart;
        this.budget = budget;
        combined = !combine;
        explain = assumptionStart >= 0;
        traceable = explain && seed == null;
        lower = low == null ? new BigInteger[variables] : low;
        upper = high == null ? new BigInteger[variables] : high;
        lowerReasons = explain ? new BitSet[variables] : null;
        upperReasons = explain ? new BitSet[variables] : null;
        if (low == null) Arrays.fill(lower, BigInteger.ZERO);
        long bytes = 128L + 128L * variables + 64L * rows.size();
        bytes += 128L * originalEntries + 64L * rows.size();
        if (explain) bytes += (rows.size() + 2L * variables) * (32L + 8L * ((rows.size() - assumptionStart + 63) / 64));
        try {
            if (seed == null || !open(seed, bytes)) {
                try (var retained = seed == null ? null : budget.retained(seed.cache)) {
                    if (!budget.tryReserve(bytes)) {
                        declined = true;
                        finish(false);
                        return;
                    }
                }
                memory = bytes;
            }
            preparation = new Preparation(combine);
            if (inheritedRows != null && budget.yieldRequested()) return;
            if (preparation.advance()) preparation = null;
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    // Reserve synchronously so a caller may choose a smaller fallback.
    // All later work uses the same cursor in standalone and scheduled calls.
    private final class Preparation {
        private enum Phase { RESTORE, EXTRAS, INDEX, VARIABLES, SUBSCRIBE, PAIRS, GROUPS, REPLAY, WIDTHS, ORDER, GLOBALS }

        private final Map<ExactLinearProgram.RowKey, Integer> known = new HashMap<>();
        private final BitSet redundant = new BitSet();
        private final Set<ExactLinearProgram.Constraint> distinct;
        private final List<Integer> pairs = new ArrayList<>();
        private final BitSet negative = new BitSet();
        private final BitSet demands = new BitSet();
        private int positive;
        private int[] sole;
        private JointRows groups;
        private Recovery recovery;
        private final List<ExactLinearProgram.Constraint> globals = new ArrayList<>();
        private final TreeMap<Integer, ArrayDeque<Integer>> widths = new TreeMap<>();
        private Phase phase = Phase.INDEX;
        private int cursor;
        private Iterator<Map.Entry<Integer, BigInteger>> terms;
        private Map<Integer, BigInteger> opposite;
        private ArrayDeque<Integer> bucket;

        Preparation(boolean combine) {
            distinct = combine ? new HashSet<>() : null;
            if (inheritedRows != null) {
                recovery = new Recovery();
                phase = Phase.RESTORE;
            }
        }

        private void start(Phase next) {
            phase = next;
            cursor = 0;
        }

        boolean advance() {
            do {
                switch (phase) {
                    case RESTORE -> {
                        if (recovery.advance()) {
                            if (!recovery.replay) forgetSeed();
                            if (recovery.restored) {
                                start(Phase.EXTRAS);
                                cursor = recovery.extraStart;
                            } else start(Phase.INDEX);
                            recovery = null;
                        }
                    }
                    case EXTRAS -> {
                        if (cursor < originalRows.size()) {
                            var reason = new BitSet();
                            reason.set(cursor - assumptionStart);
                            append(originalRows.get(cursor++), reason);
                        } else start(Phase.GLOBALS);
                    }
                    case INDEX -> {
                        if (cursor < originalRows.size()) index();
                        else start(Phase.VARIABLES);
                    }
                    case VARIABLES -> {
                        if (affected.size() < lower.length) {
                            budget.operation(PlanningBudget.Operation.SCAN, 0);
                            affected.add(new ArrayList<>());
                        } else start(Phase.SUBSCRIBE);
                    }
                    case SUBSCRIBE -> {
                        if (cursor < originalRows.size()) subscribeNext();
                        else start(distinct == null ? Phase.WIDTHS : Phase.PAIRS);
                    }
                    case PAIRS -> {
                        if (cursor < pairs.size()) combinePairs(pairs.get(cursor++), known, distinct);
                        else {
                            groups = new JointRows(this);
                            start(Phase.GROUPS);
                        }
                    }
                    case GROUPS -> {
                        if (groups.advance()) {
                            groups = null;
                            start(Phase.REPLAY);
                        }
                    }
                    case REPLAY -> {
                        if (posting != null) posting.advance();
                        else if (inheritedRows == null || replayConsequences(this)) {
                            forgetSeed();
                            start(Phase.WIDTHS);
                        }
                    }
                    case WIDTHS -> {
                        if (queue.isEmpty()) start(Phase.ORDER);
                        else {
                            // Stable FIFO buckets preserve the exact order of
                            // equal widths without a monolithic comparison sort.
                            budget.operation(PlanningBudget.Operation.SCAN, 0);
                            int id = queue.removeFirst();
                            widths.computeIfAbsent(rows.get(id).terms().size(), ignored -> new ArrayDeque<>()).add(id);
                        }
                    }
                    case ORDER -> {
                        if (bucket == null || bucket.isEmpty()) {
                            if (widths.isEmpty()) {
                                start(Phase.GLOBALS);
                                continue;
                            }
                            bucket = widths.pollFirstEntry().getValue();
                        }
                        budget.operation(PlanningBudget.Operation.SCAN, 0);
                        queue.addLast(bucket.removeFirst());
                    }
                    case GLOBALS -> {
                        if (cursor == globals.size()) return true;
                        learnGlobalRow(globals.get(cursor++));
                    }
                }
            } while (!complete && !budget.yieldRequested());
            return complete;
        }

        private void index() {
            if (terms == null) {
                var normalized = CountReduction.normalize(originalRows.get(cursor));
                rows.add(normalized);
                terms = normalized.terms().entrySet().iterator();
                opposite = new HashMap<>();
                positive = 0;
            }
            var row = rows.get(cursor);
            if (terms.hasNext()) {
                budget.charge(1);
                var term = terms.next();
                opposite.put(term.getKey(), term.getValue().negate());
                if (distinct != null) {
                    if (term.getValue().signum() < 0) negative.set(cursor);
                    else positive = positive == 0 ? term.getKey() + 1 : -1;
                }
                if (assumptionStart == originalRows.size() && !tryRatios && row.terms().size() >= 2 &&
                        term.getValue().abs().compareTo(BigInteger.ONE) > 0) tryRatios = true;
                if (terms.hasNext()) return;
            } else budget.operation(PlanningBudget.Operation.SCAN, 0);
            terms = null;
            int r = cursor++;
            BitSet reason = null;
            if (explain && r >= assumptionStart) {
                reason = new BitSet();
                reason.set(r - assumptionStart);
            }
            rowReasons.add(reason);
            if (distinct != null) {
                distinct.add(row);
                int width = row.terms().size();
                if (width == 3 || width == 4) pairs.add(r);
                // Pair cancellation below can only add unary or binary
                // rows. All wider shared demands are already visible here.
                if (width >= 3 && positive > 0) {
                    if (sole == null) sole = new int[originalRows.size()];
                    sole[r] = positive - 1;
                    demands.set(r);
                }
            }
            var vector = row.key();
            Integer same = known.get(vector);
            if (same != null && rows.get(same).upper().compareTo(row.upper()) <= 0) {
                redundant.set(r);
                return;
            }
            if (same != null) redundant.set(same);
            known.put(vector, r);
            Integer other = known.get(new ExactLinearProgram.RowKey(opposite));
            if (row.terms().isEmpty() && row.upper().signum() < 0 ||
                    other != null && row.upper().add(rows.get(other).upper()).signum() < 0) {
                contradictionRow = r;
                if (!row.terms().isEmpty()) oppositeRow = other;
                if (explain) {
                    conflict = reason == null ? new BitSet() : (BitSet) reason.clone();
                    if (other != null) union(conflict, rowReasons.get(other));
                }
                finish(true);
            }
        }

        private void subscribeNext() {
            if (redundant.get(cursor)) {
                cursor = redundant.nextClearBit(cursor);
                return;
            }
            if (terms == null) terms = rows.get(cursor).terms().entrySet().iterator();
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            if (terms.hasNext()) subscribe(cursor, terms.next());
            if (!terms.hasNext()) {
                terms = null;
                enqueue(cursor++);
            }
        }
    }

    /** Cancel an entire two-variable form, e.g. a+b<=1 and f-a-b<=0 imply f<=1. */
    private void combinePairs(int r, Map<ExactLinearProgram.RowKey, Integer> known,
                              Set<ExactLinearProgram.Constraint> distinct) {
        var row = rows.get(r);
        var terms = new ArrayList<>(row.terms().entrySet());
        for (int i = 0; i < terms.size(); i++) for (int j = i + 1; j < terms.size(); j++) {
            budget.charge(1);
            var a = terms.get(i);
            var b = terms.get(j);
            BigInteger gcd = a.getValue().gcd(b.getValue());
            Map<Integer, BigInteger> opposite = Map.of(a.getKey(), a.getValue().negate().divide(gcd),
                    b.getKey(), b.getValue().negate().divide(gcd));
            Integer paired = known.get(new ExactLinearProgram.RowKey(opposite));
            if (paired == null) continue;
            Map<Integer, BigInteger> remaining = new LinkedHashMap<>(row.terms());
            remaining.remove(a.getKey());
            remaining.remove(b.getKey());
            var bound = row.upper().add(rows.get(paired).upper().multiply(gcd));
            BitSet reason = explain ? new BitSet() : null;
            if (explain) {
                union(reason, rowReasons.get(r));
                union(reason, rowReasons.get(paired));
            }
            addConsequence(new ExactLinearProgram.Constraint(remaining, bound), reason, distinct);
        }
    }

    /**
     * Joint nonnegative implications retain the original deterministic
     * source, component and cancellation order. An implication joins the
     * queue only after all its subscriptions have been installed.
     */
    private final class JointRows {
        private enum Phase { DEMANDS, SUM_DEMANDS, CAPACITIES, FLOWS, CHAINS, COMPONENTS,
                             SUM_CAPACITIES, POSTINGS, CANCEL }

        private final Preparation index;
        private final List<Integer> capacities = new ArrayList<>();
        private final Map<Integer, Integer> transitions = new HashMap<>();
        private final Set<Integer> ambiguous = new HashSet<>();
        private final Map<Integer, List<Integer>> groups = new LinkedHashMap<>();
        private Iterator<List<Integer>> pending;
        private Iterator<Integer> members;
        private Iterator<Map.Entry<Integer, BigInteger>> terms;
        private int[] parent, head, next;
        private int cursor, initial, added, first, limit;
        private long temporary;
        private Phase phase;
        private Map<Integer, BigInteger> sum;
        private BigInteger bound;
        private BitSet reason;
        private Chain chain;
        private Cancellation cancellation;

        JointRows(Preparation index) {
            this.index = index;
            if (!index.demands.isEmpty() && reserveTemporary(1024L + 96L * rows.size() + 192L * lower.length))
                phase = Phase.DEMANDS;
            else startCapacities();
        }

        private boolean reserveTemporary(long bytes) {
            if (!budget.tryReserve(bytes)) return false;
            temporary = bytes;
            memory += bytes;
            return true;
        }

        private void releaseTemporary() {
            budget.release(temporary);
            memory -= temporary;
            temporary = 0;
        }

        private void startCapacities() {
            initial = rows.size();
            cursor = 0;
            phase = Phase.CAPACITIES;
        }

        boolean advance() {
            if (posting != null) {
                posting.advance();
                return false;
            }
            switch (phase) {
                case DEMANDS -> {
                    int r = index.demands.nextSetBit(cursor);
                    if (r >= 0) {
                        budget.operation(PlanningBudget.Operation.SCAN, 0);
                        groups.computeIfAbsent(index.sole[r], unused -> new ArrayList<>()).add(r);
                        cursor = r + 1;
                    } else {
                        pending = groups.values().iterator();
                        phase = Phase.SUM_DEMANDS;
                    }
                }
                case SUM_DEMANDS -> {
                    if (sumGroup(false)) {
                        if (added != 0) budget.note("count_shared_demand", "joint_rows=" + added + "; exact_nonnegative_sums");
                        groups.clear();
                        added = 0;
                        releaseTemporary();
                        startCapacities();
                    }
                }
                case CAPACITIES -> {
                    if (joinCapacity()) {
                        if (capacities.isEmpty()) return true;
                        cursor = 0;
                        phase = Phase.FLOWS;
                    }
                }
                case FLOWS -> {
                    int r = index.negative.nextSetBit(cursor);
                    if (r >= 0 && r < initial) {
                        indexFlow(r);
                        cursor = r + 1;
                    } else {
                        cursor = 0;
                        limit = capacities.size();
                        phase = transitions.isEmpty() ? Phase.COMPONENTS : Phase.CHAINS;
                    }
                }
                case CHAINS -> {
                    if (chain != null) {
                        if (chain.advance()) chain = null;
                    } else if (cursor < limit) {
                        chain = new Chain(capacities.get(cursor++));
                    } else {
                        cursor = 0;
                        phase = Phase.COMPONENTS;
                    }
                }
                case COMPONENTS -> {
                    if (cursor < capacities.size()) {
                        budget.operation(PlanningBudget.Operation.SCAN, 0);
                        int r = capacities.get(cursor++);
                        int anchor = rows.get(r).terms().keySet().iterator().next();
                        groups.computeIfAbsent(IndexForest.root(parent, anchor), unused -> new ArrayList<>()).add(r);
                    } else {
                        pending = groups.values().iterator();
                        phase = Phase.SUM_CAPACITIES;
                    }
                }
                case SUM_CAPACITIES -> {
                    if (sumGroup(true)) {
                        if (index.negative.isEmpty() ||
                                !reserveTemporary(256L + 4L * lower.length + 5L * capacities.size())) return true;
                        cursor = 0;
                        head = new int[lower.length];
                        next = new int[capacities.size()];
                        phase = Phase.POSTINGS;
                    }
                }
                case POSTINGS -> {
                    // A cancelling capacity must match at least its anchor.
                    if (cursor < capacities.size()) {
                        budget.charge(1);
                        int anchor = rows.get(capacities.get(cursor)).terms().keySet().iterator().next();
                        next[cursor] = head[anchor];
                        head[anchor] = ++cursor;
                    } else {
                        cancellation = new Cancellation();
                        phase = Phase.CANCEL;
                    }
                }
                case CANCEL -> {
                    if (cancellation.advance()) {
                        if (added > 0 && explain && assumptionStart == originalRows.size())
                            budget.note("count_capacity", "verified_group_bounds=" + added);
                        releaseTemporary();
                        return true;
                    }
                }
            }
            return false;
        }

        private boolean keep(ExactLinearProgram.Constraint row, BitSet support) {
            return post(row, support, index.distinct, false);
        }

        /** Sum channels with the same sole positive column or capacities
         * in a connected component. Neither operation fixes a producer. */
        private boolean sumGroup(boolean capacity) {
            if (members == null) {
                if (!pending.hasNext()) return true;
                var group = pending.next();
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                if (group.size() < 2) return false;
                members = group.iterator();
                sum = new LinkedHashMap<>();
                bound = BigInteger.ZERO;
                reason = explain ? new BitSet() : null;
            }
            if (terms == null) {
                int r = members.next();
                var row = rows.get(r);
                bound = bound.add(row.upper());
                if (explain) union(reason, rowReasons.get(r));
                terms = row.terms().entrySet().iterator();
            }
            budget.charge(1);
            var term = terms.next();
            sum.merge(term.getKey(), term.getValue(), BigInteger::add);
            if (terms.hasNext()) return false;
            terms = null;
            if (members.hasNext()) return false;
            if (capacity || bound.bitLength() <= 2048 && sum.values().stream().noneMatch(v -> v.bitLength() > 2048)) {
                var row = CountReduction.normalize(new ExactLinearProgram.Constraint(sum, bound));
                int id = rows.size();
                if (!index.distinct.contains(row) && keep(row, reason)) {
                    if (capacity) capacities.add(id);
                    else added++;
                }
            }
            sum = null;
            reason = null;
            members = null;
            return false;
        }

        private boolean joinCapacity() {
            if (terms == null) {
                cursor = index.negative.nextClearBit(cursor);
                if (cursor >= initial) return true;
                var row = rows.get(cursor);
                if (row.terms().size() < 2 || row.upper().signum() < 0) {
                    budget.operation(PlanningBudget.Operation.SCAN, 0);
                    cursor++;
                    return false;
                }
                if (parent == null) parent = IndexForest.singletons(lower.length);
                capacities.add(cursor++);
                first = row.terms().keySet().iterator().next();
                terms = row.terms().entrySet().iterator();
            }
            budget.charge(1);
            int key = terms.next().getKey();
            int a = IndexForest.root(parent, first), b = IndexForest.root(parent, key);
            parent[a] = b;
            if (!terms.hasNext()) terms = null;
            return false;
        }

        private void indexFlow(int r) {
            var row = rows.get(r);
            if (row.terms().size() != 2 || row.upper().signum() != 0) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                return;
            }
            int from = -1, to = -1;
            for (var term : row.terms().entrySet()) {
                budget.charge(1);
                if (term.getValue().signum() < 0) from = term.getKey();
                else to = term.getKey();
            }
            if (from < 0 || to < 0 || ambiguous.contains(from)) return;
            if (transitions.putIfAbsent(from, r) != null) {
                transitions.remove(from);
                ambiguous.add(from);
            }
        }

        /** Substitute each uniquely determined private conversion once.
         * Continue from the normalized row even if an equivalent row was
         * already known before this chain. */
        private final class Chain {
            private final Set<Integer> visited = new HashSet<>();
            private final BitSet support = explain ? new BitSet() : null;
            private ExactLinearProgram.Constraint source;
            private Iterator<Integer> keys;
            private Iterator<Map.Entry<Integer, BigInteger>> remaining;
            private int from, flow;
            private BigInteger a, b;
            private Map<Integer, BigInteger> output;

            Chain(int id) {
                source = rows.get(id);
                keys = source.terms().keySet().iterator();
                if (explain) union(support, rowReasons.get(id));
            }

            boolean advance() {
                if (remaining == null) {
                    if (!keys.hasNext()) return true;
                    budget.charge(1);
                    from = keys.next();
                    var id = transitions.get(from);
                    if (id == null || !visited.add(from)) return false;
                    flow = id;
                    var consumed = rows.get(flow).terms().get(from).negate();
                    var coefficient = source.terms().get(from);
                    var gcd = consumed.gcd(coefficient);
                    a = consumed.divide(gcd);
                    b = coefficient.divide(gcd);
                    remaining = source.terms().entrySet().iterator();
                    output = new LinkedHashMap<>();
                }
                var term = remaining.next();
                if (term.getKey() != from) {
                    if (a.equals(BigInteger.ONE)) budget.operation(PlanningBudget.Operation.SCAN, 0);
                    else budget.charge(1);
                    output.put(term.getKey(), term.getValue().multiply(a));
                }
                if (remaining.hasNext()) return false;
                remaining = null;
                for (var entry : rows.get(flow).terms().entrySet()) if (entry.getKey() != from) {
                    budget.charge(1);
                    output.merge(entry.getKey(), entry.getValue().multiply(b), BigInteger::add);
                }
                var rhs = source.upper().multiply(a);
                if (rhs.bitLength() > 2048 || output.values().stream().anyMatch(v -> v.bitLength() > 2048)) return true;
                if (explain) union(support, rowReasons.get(flow));
                source = CountReduction.normalize(new ExactLinearProgram.Constraint(output, rhs));
                if (!index.distinct.contains(source)) {
                    int id = rows.size();
                    if (!keep(source, explain ? (BitSet) support.clone() : null)) {
                        cursor = limit;
                        return true;
                    }
                    capacities.add(id);
                }
                keys = source.terms().keySet().iterator();
                return false;
            }
        }

        /** Replace proportional negative groups by their proved capacities
         * in descending posting order. Scaling and removal only start once
         * every coefficient of the chosen group has matched. */
        private final class Cancellation {
            private enum Step { SOURCE, MATCHES, GROUP, CHECK, SCALE, REMOVE }
            private Step step = Step.SOURCE;
            private final BitSet matches = new BitSet();
            private int source, link = -1, group;
            private Iterator<Map.Entry<Integer, BigInteger>> entries;
            private Iterator<Integer> remove;
            private Map<Integer, BigInteger> residue;
            private BigInteger rhs, numerator, denominator;
            private BitSet support;
            private boolean changed;

            boolean advance() {
                switch (step) {
                    case SOURCE -> {
                        source = index.negative.nextSetBit(source);
                        if (source < 0 || source >= initial) return true;
                        matches.clear();
                        entries = rows.get(source).terms().entrySet().iterator();
                        step = Step.MATCHES;
                    }
                    case MATCHES -> {
                        if (link >= 0) {
                            budget.charge(1);
                            matches.set(link);
                            link = next[link] - 1;
                        } else if (entries.hasNext()) {
                            var entry = entries.next();
                            if (entry.getValue().signum() < 0) {
                                budget.charge(1);
                                link = head[entry.getKey()] - 1;
                            } else budget.operation(PlanningBudget.Operation.SCAN, 0);
                        } else if (matches.isEmpty()) nextSource();
                        else {
                            var row = rows.get(source);
                            residue = new LinkedHashMap<>(row.terms());
                            rhs = row.upper();
                            support = explain ? new BitSet() : null;
                            if (explain) union(support, rowReasons.get(source));
                            changed = false;
                            group = matches.length();
                            step = Step.GROUP;
                        }
                    }
                    case GROUP -> {
                        group = matches.previousSetBit(group - 1);
                        if (group < 0 || residue.isEmpty()) {
                            if (changed) {
                                var row = CountReduction.normalize(new ExactLinearProgram.Constraint(residue, rhs));
                                if (!index.distinct.contains(row) && keep(row, support)) added++;
                            }
                            nextSource();
                        } else {
                            numerator = denominator = null;
                            entries = rows.get(capacities.get(group)).terms().entrySet().iterator();
                            step = Step.CHECK;
                        }
                    }
                    case CHECK -> {
                        budget.charge(1);
                        var term = entries.next();
                        var value = residue.get(term.getKey());
                        if (value == null || value.signum() >= 0) {
                            step = Step.GROUP;
                            return false;
                        }
                        if (numerator == null) {
                            numerator = value.negate();
                            denominator = term.getValue();
                        } else if (!value.negate().multiply(denominator).equals(term.getValue().multiply(numerator))) {
                            step = Step.GROUP;
                            return false;
                        }
                        if (!entries.hasNext()) {
                            int id = capacities.get(group);
                            var cap = rows.get(id);
                            var gcd = numerator.gcd(denominator);
                            numerator = numerator.divide(gcd);
                            denominator = denominator.divide(gcd);
                            rhs = rhs.multiply(denominator).add(cap.upper().multiply(numerator));
                            if (explain) union(support, rowReasons.get(id));
                            remove = cap.terms().keySet().iterator();
                            step = Step.REMOVE;
                        }
                    }
                    case REMOVE -> {
                        budget.operation(PlanningBudget.Operation.SCAN, 0);
                        residue.remove(remove.next());
                        if (!remove.hasNext()) {
                            changed = true;
                            if (denominator.equals(BigInteger.ONE) || residue.isEmpty()) step = Step.GROUP;
                            else {
                                entries = residue.entrySet().iterator();
                                step = Step.SCALE;
                            }
                        }
                    }
                    case SCALE -> {
                        budget.charge(1);
                        var term = entries.next();
                        term.setValue(term.getValue().multiply(denominator));
                        if (!entries.hasNext()) step = Step.GROUP;
                    }
                }
                return false;
            }

            private void nextSource() {
                source++;
                residue = null;
                step = Step.SOURCE;
            }
        }
    }

    /** A new row can wake up only once its last subscription is ready.
     * Keep the id stable if a global row arrives between visits. */
    private final class Posting {
        private final int id;
        private final Iterator<Map.Entry<Integer, BigInteger>> terms;

        Posting(int id) {
            this.id = id;
            terms = rows.get(id).terms().entrySet().iterator();
        }

        void advance() {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            subscribe(id, terms.next());
            if (!terms.hasNext()) {
                enqueue(id);
                posting = null;
            }
        }
    }

    private boolean post(ExactLinearProgram.Constraint row, BitSet reason, Set<ExactLinearProgram.Constraint> known,
                         boolean spare) {
        if (!reserveConsequence(row, reason, known, spare)) return false;
        int id = rows.size();
        rows.add(row);
        rowReasons.add(reason);
        if (row.terms().isEmpty()) enqueue(id);
        else posting = new Posting(id);
        return true;
    }

    private boolean addConsequence(ExactLinearProgram.Constraint row, BitSet reason, Set<ExactLinearProgram.Constraint> known) {
        var reduced = normalized(row);
        if (known.contains(reduced) || !reserveConsequence(reduced, reason, known, false)) return false;
        appendNormalized(reduced, reason);
        return true;
    }

    private boolean reserveConsequence(ExactLinearProgram.Constraint reduced, BitSet reason,
                                       Set<ExactLinearProgram.Constraint> known, boolean spare) {
        long bytes = 192L + 128L * reduced.terms().size() + (reason == null ? 0 : 32L + reason.size() / 8L);
        if (!(spare ? budget.tryReserveSpare(bytes) : budget.tryReserve(bytes))) return false;
        memory += bytes;
        derivedBytes += bytes;
        known.add(reduced);
        return true;
    }

    private boolean open(Seed seed, long bytes) {
        var saved = seed.acquire();
        if (saved == null) {
            budget.cacheScan();
            return false;
        }
        try {
            budget.cacheScan();
            if (lower.length != saved.lower.length || assumptionStart < 0 ||
                    originalRows.size() - assumptionStart < saved.assumptions.size() ||
                    !budget.tryReserveSpare(bytes)) return false;
            inheritedRows = seed.retain();
            if (inheritedRows == null) {
                budget.release(bytes);
                return false;
            }
            memory = bytes;
            return true;
        } finally {
            seed.release(true);
        }
    }

    private void forgetSeed() {
        if (inheritedRows != null) inheritedRows.close();
        inheritedRows = null;
    }

    /** Pin only while reading. A suspended child retains an evictable
     * handle, and never transfers a bound until all premises have matched. */
    private final class Recovery {
        private enum Phase { ASSUMPTIONS, GLOBALS, INDEX, SUBSET, EXTENSIONS, ENDPOINTS, ROWS,
                             PROPAGATED, SUBSCRIPTIONS, PENDING }

        private Phase phase = Phase.ASSUMPTIONS;
        private int cursor, edge, extraStart;
        private Set<ExactLinearProgram.Constraint> current;
        private Iterator<ExactLinearProgram.Constraint> learned;
        private Iterator<Integer> pending;
        private boolean worklist, restored, replay;

        private void start(Phase next) {
            phase = next;
            cursor = 0;
        }

        boolean advance() {
            var saved = inheritedRows.acquire();
            if (saved == null) {
                budget.cacheScan();
                learned = null;
                pending = null;
                // Completed endpoint pairs are already justified. Partial
                // indices cannot be used to close the rest of the domain.
                rows.clear();
                rowReasons.clear();
                affected.clear();
                subscriptions = 0;
                propagatedRows.clear();
                queue.clear();
                queued.clear();
                budget.release(derivedBytes);
                memory -= derivedBytes;
                derivedBytes = 0;
                return true;
            }
            try {
                do {
                    switch (phase) {
                        case ASSUMPTIONS -> {
                            if (cursor < saved.assumptions.size()) {
                                budget.cacheScan();
                                if (!originalRows.get(assumptionStart + cursor).equals(saved.assumptions.get(cursor)))
                                    return true;
                                cursor++;
                            } else {
                                extraStart = assumptionStart + saved.assumptions.size();
                                start(assumptionStart == saved.globals.size() ? Phase.GLOBALS : Phase.INDEX);
                            }
                        }
                        case GLOBALS -> {
                            if (cursor == assumptionStart) {
                                start(Phase.EXTENSIONS);
                                cursor = extraStart;
                            } else {
                                budget.cacheScan();
                                if (originalRows.get(cursor).equals(saved.globals.get(cursor))) cursor++;
                                else start(Phase.INDEX);
                            }
                        }
                        case INDEX -> {
                            if (current == null) current = new HashSet<>();
                            if (cursor == assumptionStart) start(Phase.SUBSET);
                            else {
                                budget.cacheScan();
                                current.add(originalRows.get(cursor++));
                            }
                        }
                        case SUBSET -> {
                            if (cursor == saved.globals.size()) {
                                current = null;
                                start(Phase.ENDPOINTS);
                            } else {
                                budget.cacheScan();
                                if (!current.contains(saved.globals.get(cursor++))) return true;
                            }
                        }
                        case EXTENSIONS -> {
                            // A singleton wakes existing rows. A joint guard
                            // can create new pairs, shared demands and capacity
                            // cancellations with no tighter individual endpoint.
                            if (cursor == originalRows.size()) {
                                worklist = saved.extra == 0 || budget.tryReserveSpare(saved.extra);
                                if (worklist) {
                                    memory += saved.extra;
                                    derivedBytes = saved.extra;
                                }
                                start(Phase.ENDPOINTS);
                            } else {
                                budget.cacheScan();
                                if (originalRows.get(cursor++).terms().size() > 1) start(Phase.ENDPOINTS);
                            }
                        }
                        case ENDPOINTS -> {
                            if (cursor < lower.length) {
                                budget.cacheScans(4);
                                lower[cursor] = saved.lower[cursor];
                                upper[cursor] = saved.upper[cursor];
                                lowerReasons[cursor] = saved.lowerReasons[cursor];
                                upperReasons[cursor] = saved.upperReasons[cursor];
                                cursor++;
                            } else if (!worklist) {
                                replay = saved.extra != 0;
                                return true;
                            } else start(Phase.ROWS);
                        }
                        case ROWS -> {
                            if (cursor < saved.rows.size()) {
                                budget.cacheScans(2);
                                rows.add(saved.rows.get(cursor));
                                rowReasons.add(saved.rowReasons.get(cursor++));
                            } else {
                                learned = saved.propagated.iterator();
                                start(Phase.PROPAGATED);
                            }
                        }
                        case PROPAGATED -> {
                            if (learned.hasNext()) {
                                budget.cacheScan();
                                propagatedRows.add(learned.next());
                            } else start(Phase.SUBSCRIPTIONS);
                        }
                        case SUBSCRIPTIONS -> {
                            if (cursor == saved.affected.size()) start(Phase.PENDING);
                            else {
                                var indices = saved.affected.get(cursor);
                                budget.cacheScan();
                                if (affected.size() == cursor) affected.add(new ArrayList<>(indices.size()));
                                else {
                                    affected.get(cursor).add(indices.get(edge++));
                                    subscriptions++;
                                }
                                if (edge == indices.size()) {
                                    edge = 0;
                                    cursor++;
                                }
                            }
                        }
                        case PENDING -> {
                            if (pending == null) pending = saved.pending.iterator();
                            if (pending.hasNext()) {
                                budget.cacheScan();
                                enqueue(pending.next());
                            } else {
                                sweep.notifying = saved.notifying;
                                sweep.edge = saved.edge;
                                sweep.high = saved.high;
                                restored = true;
                                budget.note("count_bounds_reuse", "inherited_rows=" + rows.size() + "; queued=" + queue.size());
                                return true;
                            }
                        }
                    }
                } while (!budget.yieldRequested());
                return false;
            } finally {
                inheritedRows.release(true);
            }
        }
    }

    // Retain still-useful learned implications after rebuilding a changed
    // structure. They must not displace any of the child's own deductions.
    private boolean replayConsequences(Preparation setup) {
        var saved = inheritedRows.acquire();
        if (saved == null) {
            budget.cacheScan();
            return true;
        }
        try {
            while (setup.cursor < saved.rows.size()) {
                budget.cacheScan();
                int i = setup.cursor++;
                var row = saved.rows.get(i);
                if (!setup.distinct.contains(row)) {
                    // The lookup is cached. A changed model still has to
                    // subscribe each incidence to its new worklist.
                    if (!post(row, saved.rowReasons.get(i), setup.distinct, true)) return true;
                    if (saved.propagated.contains(row)) propagatedRows.add(row);
                    return false;
                }
                if (budget.yieldRequested()) return false;
            }
            return true;
        } finally {
            inheritedRows.release(true);
        }
    }

    Seed snapshot() {
        return snapshot(new Checkpoints());
    }

    Seed snapshot(Checkpoints cache) {
        if (!explain || blocked || declined || preparation != null || posting != null ||
                affected.size() != lower.length || rowReasons.size() != rows.size()) return null;
        // A saved worklist is optional. New child rows still run through
        // normalisation, subscriptions and propagation on the child's ledger.
        long copies = complete ? 1 : 4L * lower.length + rows.size() + propagatedRows.size() +
                rowReasons.size() + affected.size() + queue.size() + subscriptions;
        if (copies > Integer.MAX_VALUE || !budget.tryCacheScan((int) copies)) return null;
        long bytes = 512 + 256L * lower.length + 128L * originalRows.size() + 128L * originalEntries + derivedBytes;
        if (!budget.tryReserveSpare(bytes)) return null;
        try {
            return new Seed(this, bytes, cache);
        } catch (RuntimeException | Error failure) {
            budget.release(bytes);
            throw failure;
        }
    }

    void learn(List<CountConflict> conflicts) {
        if (complete || checking.equals(conflicts)) return;
        // A delivery is an immutable snapshot in the original coordinates.
        // Old clauses that have already yielded rows need no extra copy.
        checking = List.copyOf(conflicts);
        int words = (int) ((checking.size() + 63L) >>> 6);
        long bytes = words * 8L - (settled.size() >>> 3);
        if (bytes > 0 && budget.tryReserveSpare(bytes)) {
            memory += bytes;
            settled = new BitSet(checking.size());
        } else settled.clear();
        firstConflict = conflictCursor = 0;
    }

    Set<CountConflict> usedConflicts() {
        return Set.copyOf(usedConflicts);
    }

    private void append(ExactLinearProgram.Constraint row, BitSet reason) {
        appendNormalized(normalized(row), reason);
    }

    private void appendNormalized(ExactLinearProgram.Constraint normalized, BitSet reason) {
        int id = rows.size();
        rows.add(normalized);
        rowReasons.add(reason);
        subscribe(id, normalized);
        enqueue(id);
    }

    private ExactLinearProgram.Constraint normalized(ExactLinearProgram.Constraint row) {
        budget.charge(row.terms().size());
        return CountReduction.normalize(row);
    }

    boolean step() {
        if (complete) {
            budget.checkCancellation();
            return true;
        }
        if (preparation != null) {
            budget.checkpoint();
            if (preparation.advance()) preparation = null;
            return complete;
        }
        if (sweep.row != null || sweep.notifying >= 0) {
            budget.checkpoint();
            return sweep.advance();
        }
        if (elimination != null && elimination.suspended) {
            budget.checkpoint();
            return advanceElimination();
        }
        if (conflictCursor < checking.size()) {
            budget.charge(1);
            int scanned = conflictCursor;
            boolean done = propagateConflict(checking.get(scanned));
            if (blocked) return true;
            if (done && scanned < settled.size()) settled.set(scanned);
            conflictCursor = settled.nextClearBit(scanned + 1);
            if (done && scanned == firstConflict) firstConflict = conflictCursor;
            return false;
        }
        if (queue.isEmpty()) return finish(false);
        if (tryRatios && rows.get(queue.getFirst()).terms().size() >= 2) {
            // All singleton demand and capacity rows precede the first
            // transfer. None of the wider rows have left the work queue.
            tryRatios = false;
            long bytes = CountRatioForest.bytes(lower.length, rows.size());
            if (budget.tryReserve(bytes)) {
                memory += bytes;
                ratioMemory = bytes;
                ratios = new CountRatioForest(lower, upper, rows, budget);
                if (offerCounts) ratios.enableCandidates(originalRows.size());
            }
        }
        if (ratios != null) return advanceRatios();
        // Repeated tightening after the initial sweep signals feedback.
        // Eliminate one pending coordinate per visit. Every original row
        // stays available to the ordinary interval queue and to snapshots.
        if (!combined && lowerCycle != null && propagated >= rows.size()) {
            combined = true;
            long bytes = 512L + 80L * lower.length + 160L * rows.size();
            if (budget.tryReserve(bytes)) {
                memory += bytes;
                elimination = new Elimination(bytes);
            }
        }
        return advanceElimination();
    }

    private boolean advanceElimination() {
        if (elimination != null) {
            if (elimination.advance()) return false;
            budget.release(elimination.bytes);
            memory -= elimination.bytes;
            elimination = null;
        }
        propagated++;
        sweep.begin(queue.getFirst());
        return sweep.advance();
    }

    /**
     * The row stays at the front until its last affected edge is delivered.
     * A snapshot can replay that row from the current (tighter) endpoints,
     * but must also carry any outstanding wakeups for an already paid change.
     */
    private final class Sweep {
        private ExactLinearProgram.Constraint row;
        private int id, unknown;
        private Iterator<Map.Entry<Integer, BigInteger>> terms;
        private BigInteger finite, slack;
        private BitSet premises, repeated;
        private int notifying = -1, edge;
        private boolean high;

        void begin(int id) {
            this.id = id;
            row = rows.get(id);
            terms = row.terms().entrySet().iterator();
            unknown = -1;
            finite = BigInteger.ZERO;
            slack = null;
            if (lowerCycle != null) lowerCycle.beginRow();
            if (explain) observe(rowReasons.get(id));
        }

        private boolean done() {
            queue.removeFirst();
            queued.clear(id);
            row = null;
            terms = null;
            premises = repeated = null;
            return false;
        }

        // Each bound excludes only its own minimizing term. A premise
        // shared by two terms, or by a term and the row, must survive that
        // exclusion. Build both sets once while paying for the minimum.
        private void observe(BitSet reason) {
            if (reason == null || reason.isEmpty()) return;
            if (premises == null) {
                premises = (BitSet) reason.clone();
                return;
            }
            if (premises.intersects(reason)) {
                var overlap = (BitSet) reason.clone();
                overlap.and(premises);
                if (repeated == null) repeated = overlap;
                else repeated.or(overlap);
            }
            premises.or(reason);
        }

        private BitSet except(BitSet reason) {
            if (premises == null || reason == null || reason.isEmpty()) return premises;
            var result = (BitSet) premises.clone();
            result.andNot(reason);
            union(result, repeated);
            return result;
        }

        boolean advance() {
            do {
                if (notifying >= 0) {
                    var edges = affected.get(notifying);
                    budget.operation(PlanningBudget.Operation.SCAN, 0);
                    int next = edges.get(edge++);
                    if ((next < 0) == high) enqueue(next < 0 ? ~next : next);
                    if (edge == edges.size()) {
                        notifying = -1;
                        if (row == null) return false; // Resumed sibling wakeups.
                    }
                } else if (slack == null) {
                    if (terms.hasNext()) {
                        budget.charge(1);
                        var term = terms.next();
                        int v = term.getKey();
                        boolean negative = term.getValue().signum() < 0;
                        var bound = negative ? upper[v] : lower[v];
                        if (bound == null) {
                            if (unknown >= 0) return done(); // Every residual is still unbounded.
                            unknown = v;
                        } else {
                            if (lowerCycle != null) lowerCycle.observe(v, negative);
                            if (explain) observe(negative ? upperReasons[v] : lowerReasons[v]);
                            finite = addProduct(finite, term.getValue(), bound);
                        }
                        if (terms.hasNext()) continue;
                    }
                    slack = row.upper().subtract(finite);
                    if (unknown < 0) {
                        if (slack.signum() < 0) {
                            contradictionRow = id;
                            if (explain) conflict = premises == null ? new BitSet() : premises;
                            return finish(true);
                        }
                        terms = row.terms().entrySet().iterator();
                    }
                } else if (unknown >= 0) {
                    // Only this negative term has a finite residual.
                    budget.charge(1);
                    int v = unknown;
                    unknown = -1;
                    if (slack.signum() >= 0 && lower[v].signum() >= 0) return done();
                    var next = lowerQuotient(slack, row.terms().get(v));
                    if (next.compareTo(lower[v]) <= 0) return done();
                    if (tighten(v, false, next, true)) return true;
                } else {
                    budget.charge(1);
                    var term = terms.next();
                    int v = term.getKey();
                    var next = tightenedEnd(slack, term.getValue(), lower[v], upper[v]);
                    if (next != null && tighten(v, term.getValue().signum() > 0, next, false)) return true;
                }
                if (notifying < 0 && slack != null && unknown < 0 && !terms.hasNext()) return done();
            } while (!budget.yieldRequested());
            return false;
        }

        private boolean tighten(int v, boolean positive, BigInteger next, boolean open) {
            if (next.bitLength() > 2048) {
                done();
                return finish(false);
            }
            if (lowerCycle == null && (open || propagated > rows.size()) &&
                    (positive ? upper[v] != null : lower[v].signum() != 0)) watchCycles();
            if (positive) {
                if (explain) upperReasons[v] = except(lowerReasons[v]);
                upper[v] = next;
            } else {
                if (explain) lowerReasons[v] = except(upperReasons[v]);
                lower[v] = next;
            }
            conflictCursor = firstConflict;
            if (lowerCycle != null && lowerCycle.update(v, positive, id, propagated)) {
                if (explain) conflict = lowerCycle.conflict();
                return finish(true);
            }
            if (traceable) {
                if (lowerSource == null) {
                    lowerSource = new int[lower.length];
                    upperSource = new int[upper.length];
                }
                var sources = positive ? upperSource : lowerSource;
                // An unrelated derived update need not poison a disjoint
                // chain. Never export an endpoint after a cycle jump.
                boolean raw = id < originalRows.size() && (positive ? upper[v] : lower[v]) == next;
                ordinary &= raw;
                sources[v] = raw && sources[v] == 0 ? id + 1 : -1;
            }
            if (upper[v] != null && lower[v].compareTo(upper[v]) > 0) {
                contradictionRow = id;
                if (explain) {
                    conflict = new BitSet();
                    union(conflict, lowerReasons[v]);
                    union(conflict, upperReasons[v]);
                }
                return finish(true);
            }
            // The current row uses the other endpoint of this variable.
            if (affected.get(v).size() > 1) {
                notifying = v;
                edge = 0;
                high = positive;
            }
            return false;
        }
    }

    private boolean advanceRatios() {
        if (parameters != null) {
            // Standalone callers can request a checked proposal without
            // owning an integer branch. The branch always adopts its task.
            try (var scope = budget.algorithm(CountViewCursor.Engine.RATIO_PARAMETERS.id)) {
                if (!parameters.checkedStep(rows)) return false;
                if (parameters.result() != null) {
                    proposal = parameters.result();
                    return finish(false);
                }
            }
        } else {
            if (!ratios.advance()) return false;
            if (ratios.blocked()) {
                conflict = new BitSet();
                return finish(true);
            }
            var endpoint = ratios.publish(lower, upper);
            if (endpoint != null) {
                traceable = false;
                conflictCursor = firstConflict;
                if (ratios.hasEqualities()) proposal = endpoint;
                if (offerCounts) {
                    parameters = ratios.candidate(endpoint);
                    if (parameters != null && parameterSearch != null) {
                        parameterSearch.accept(parameters);
                        parameters = null;
                    }
                    if (parameters != null) return false;
                }
            }
        }
        if (parameters != null) parameters.close();
        parameters = null;
        ratios = null;
        budget.release(ratioMemory);
        memory -= ratioMemory;
        ratioMemory = 0;
        return false;
    }

    CountRatioForest.Proposal proposal() { return proposal; }

    static boolean holds(ExactLinearProgram.Constraint row, BigInteger[] point, PlanningBudget budget) {
        var sum = BigInteger.ZERO;
        for (var term : row.terms().entrySet()) {
            budget.charge(1);
            sum = CountBounds.addProduct(sum, term.getValue(), point[term.getKey()]);
        }
        return sum.compareTo(row.upper()) <= 0;
    }

    static BigInteger addProduct(BigInteger sum, BigInteger coefficient, BigInteger bound) {
        return ExactAmounts.addProduct(sum, coefficient, bound);
    }

    /**
     * With a finite minimizing corner, each count can move floor(slack/|a|)
     * from its corner before violating the row. The opposite endpoint is
     * unchanged when that distance spans its whole domain. For a negative
     * coefficient this requires a finite upper bound at the corner.
     */
    static BigInteger tightenedEnd(BigInteger slack, BigInteger a, BigInteger lo, BigInteger hi) {
        if (a.signum() == 0 || lo.equals(hi)) return null;
        boolean positive = a.signum() > 0;
        if (slack.signum() == 0) return positive ? lo : hi;
        if (slack.bitLength() <= 63 && lo.bitLength() <= 63 && (hi == null || hi.bitLength() <= 63)) {
            long c = a.longValue();
            long distance = a.bitLength() > 63 || c == Long.MIN_VALUE ? 0 : slack.longValue() / Math.abs(c);
            // A signed interval can span the full unsigned width. Once
            // strictly inside it, moving either endpoint fits in a long.
            if (hi != null && Long.compareUnsigned(distance, hi.longValue() - lo.longValue()) >= 0) return null;
            if (!positive) return BigInteger.valueOf(hi.longValue() - distance);
            if (lo.longValue() <= Long.MAX_VALUE - distance) return BigInteger.valueOf(lo.longValue() + distance);
            return lo.add(BigInteger.valueOf(distance));
        }
        BigInteger divisor = a.abs();
        BigInteger distance = divisor.equals(BigInteger.ONE) ? slack : slack.divide(divisor);
        BigInteger next = positive ? lo.add(distance) : hi.subtract(distance);
        return (positive ? hi != null && next.compareTo(hi) >= 0 : next.compareTo(lo) <= 0) ? null : next;
    }

    /** For a negative coefficient the floor is ceil(limit / coefficient).
     *  The caller intersects it with the current, possibly signed interval. */
    static BigInteger lowerQuotient(BigInteger limit, BigInteger coefficient) {
        // For a nonpositive quotient, truncation toward zero is ceiling.
        if (limit.signum() >= 0) return limit.divide(coefficient);
        if (limit.bitLength() <= 63 && coefficient.bitLength() <= 63) {
            long n = limit.longValue(), d = coefficient.longValue(), quotient = n / d;
            // MIN_VALUE / -1 is the only overflowing signed division. Keep
            // MIN_VALUE operands otherwise: negating either would overflow.
            if (quotient >= 0) return BigInteger.valueOf(quotient + (n % d == 0 ? 0 : 1));
        }
        return CheckedAmounts.ceilDiv(limit.negate(), coefficient.negate());
    }

    /**
     * Bounds only tighten. A false singleton stays false, and a forced
     * complement remains on the ordinary row queue with its premises.
     * Ambiguous clauses and refused rows must remain eligible for later
     * tightening. This decision is local to one propagation workspace.
     */
    private boolean propagateConflict(CountConflict learned) {
        var consequence = learned.propagate(lower, upper, budget);
        if (consequence == null) return learned.assumptions().size() == 1;
        usedConflicts.add(learned);
        if (consequence.row() == null) {
            contradiction(() -> support(consequence));
            return true;
        }
        var row = consequence.row();
        if (propagatedRows.contains(row)) return true;
        return install(row, explain ? support(consequence) : null);
    }

    /** Certified for this entire physical model. Directly attaching the
     * row keeps the current premises separate and avoids copying every
     * global inequality into the child's LP. */
    void learnGlobal(List<ExactLinearProgram.Constraint> globals) {
        if (complete) return;
        if (preparation != null) preparation.globals.addAll(globals);
        else globals.forEach(this::learnGlobalRow);
    }

    private void learnGlobalRow(ExactLinearProgram.Constraint row) {
        budget.operation(PlanningBudget.Operation.SCAN, 0);
        if (!propagatedRows.contains(row)) install(row, null);
    }

    private boolean install(ExactLinearProgram.Constraint row, BitSet reason) {
        long bytes = 192L + CountConflictPool.rowBytes(row, budget);
        if (!budget.tryReserveSpare(bytes)) return false;
        memory += bytes;
        derivedBytes += bytes;
        propagatedRows.add(row);
        append(row, reason);
        return true;
    }

    private BitSet support(CountConflict.Propagation consequence) {
        var reason = new BitSet();
        for (var premise : consequence.premises()) for (var term : premise.terms().entrySet()) {
            budget.charge(1);
            union(reason, term.getValue().signum() > 0 ? upperReasons[term.getKey()] : lowerReasons[term.getKey()]);
        }
        return reason;
    }

    // A lower bound only raises the minimum of rows with positive
    // coefficients. An upper bound can only affect negative coefficients.
    // Preserve incidence order, including in suspended branch seeds.
    private void subscribe(int id, ExactLinearProgram.Constraint row) {
        for (var term : row.terms().entrySet()) subscribe(id, term);
    }

    private void subscribe(int id, Map.Entry<Integer, BigInteger> term) {
        if (preparation != null && id >= originalRows.size() && term.getValue().signum() < 0)
            preparation.negative.set(id);
        affected.get(term.getKey()).add(term.getValue().signum() < 0 ? ~id : id);
        subscriptions++;
    }

    private CountLowerCycle lowerCycle;

    private void watchCycles() {
        long bytes = CountLowerCycle.bytes(lower.length);
        if (!budget.tryReserve(bytes)) return;
        memory += bytes;
        var reasons = explain && assumptionStart < originalRows.size()
                ? new CountLowerCycle.Reasons(rowReasons, lowerReasons, upperReasons) : null;
        lowerCycle = new CountLowerCycle(rows, lower, upper, budget, () -> budget.charge(1), reasons);
    }

    private void enqueue(int row) {
        if (!queued.get(row)) {
            queued.set(row);
            queue.addLast(row);
        }
    }

    /**
     * Exact nonnegative combinations on the feedback frontier. Retire
     * incident rows only from this auxiliary projection. Replacing their
     * opposite pairs cannot increase the projected row count or the
     * largest support. Skipping a dense pivot proves nothing.
     */
    private final class Elimination {
        private enum Phase { INDEX, FRONTIER, NEXT, EDGES, PAIRS, RETIRE }

        final long bytes;
        private final BitSet retired = new BitSet();
        private final Set<ExactLinearProgram.Constraint> known = new HashSet<>();
        private final Set<Integer> variables = new LinkedHashSet<>();
        private final Iterator<Integer> frontier = List.copyOf(queue).iterator();
        private final List<Integer> positive = new ArrayList<>(), negative = new ArrayList<>();
        private Iterator<Integer> pending, columns;
        private Phase phase = Phase.INDEX;
        private int cursor, variable, first, second;
        private boolean suspended;
        private Combination pair;

        Elimination(long bytes) { this.bytes = bytes; }

        /** A turn may end inside the frontier, a column or even one pair.
         * Only charge another ordinary step when moving to the next column. */
        boolean advance() {
            suspended = true;
            do {
                if (posting != null) {
                    posting.advance();
                    continue;
                }
                switch (phase) {
                    case INDEX -> {
                        if (cursor == rows.size()) phase = Phase.FRONTIER;
                        else {
                            budget.operation(PlanningBudget.Operation.SCAN, 0);
                            known.add(rows.get(cursor++));
                        }
                    }
                    case FRONTIER -> {
                        if (columns != null && columns.hasNext()) {
                            budget.charge(1);
                            variables.add(columns.next());
                        } else if (frontier.hasNext()) {
                            columns = rows.get(frontier.next()).terms().keySet().iterator();
                        } else {
                            pending = variables.iterator();
                            phase = Phase.NEXT;
                        }
                    }
                    case NEXT -> {
                        if (!pending.hasNext()) return false;
                        variable = pending.next();
                        cursor = 0;
                        phase = Phase.EDGES;
                    }
                    case EDGES -> {
                        var edges = affected.get(variable);
                        if (cursor < edges.size()) {
                            budget.charge(1);
                            int edge = edges.get(cursor++);
                            int row = edge < 0 ? ~edge : edge;
                            if (!retired.get(row) && rows.get(row).terms().size() >= 2)
                                (edge < 0 ? negative : positive).add(row);
                        } else {
                            if ((long) positive.size() * negative.size() > (long) positive.size() + negative.size())
                                return endVariable();
                            first = second = 0;
                            phase = Phase.PAIRS;
                        }
                    }
                    case PAIRS -> {
                        if (first == positive.size() || negative.isEmpty()) {
                            cursor = 0;
                            phase = Phase.RETIRE;
                        } else if (pair == null) {
                            budget.charge(1);
                            pair = new Combination(rows.get(positive.get(first)), rows.get(negative.get(second)), variable);
                        } else if (pair.advance()) {
                            var row = pair.result;
                            if (row != null && !known.contains(row)) {
                                BitSet reason = null;
                                if (explain) {
                                    reason = new BitSet();
                                    union(reason, rowReasons.get(positive.get(first)));
                                    union(reason, rowReasons.get(negative.get(second)));
                                }
                                if (!post(row, reason, known, false)) return false;
                            }
                            pair = null;
                            if (++second == negative.size()) {
                                second = 0;
                                first++;
                            }
                        }
                    }
                    case RETIRE -> {
                        if (cursor == positive.size() + negative.size()) return endVariable();
                        budget.operation(PlanningBudget.Operation.SCAN, 0);
                        retired.set(cursor < positive.size() ? positive.get(cursor) : negative.get(cursor - positive.size()));
                        cursor++;
                    }
                }
            } while (!budget.yieldRequested());
            return true;
        }

        private boolean endVariable() {
            positive.clear();
            negative.clear();
            phase = Phase.NEXT;
            suspended = false;
            return true;
        }
    }

    /** Merge the two ordered rows before rounding. A shared column must
     * cancel before the limits on width and coefficient size are applied. */
    private final class Combination {
        private final BigInteger a, b, bound;
        private final int width;
        private final Iterator<Map.Entry<Integer, BigInteger>> left, right;
        private Map.Entry<Integer, BigInteger> x, y;
        private ExactLinearProgram.RowBuilder output = new ExactLinearProgram.RowBuilder();
        private BigInteger gcd = BigInteger.ZERO;
        private Iterator<Map.Entry<Integer, BigInteger>> dividing;
        private int used;
        private ExactLinearProgram.Constraint result;

        Combination(ExactLinearProgram.Constraint first, ExactLinearProgram.Constraint second, int variable) {
            var p = first.terms().get(variable);
            var n = second.terms().get(variable).negate();
            var divisor = p.gcd(n);
            a = n.divide(divisor);
            b = p.divide(divisor);
            bound = first.upper().multiply(a).add(second.upper().multiply(b));
            width = Math.max(first.terms().size(), second.terms().size());
            left = first.terms().entrySet().iterator();
            right = second.terms().entrySet().iterator();
            x = left.next();
            y = right.next();
        }

        boolean advance() {
            if (dividing != null) {
                budget.charge(1);
                var entry = dividing.next();
                output.add(entry.getKey(), entry.getValue().divide(gcd));
                if (dividing.hasNext()) return false;
                result = output.build(IntegerBounds.floor(bound, gcd));
                return true;
            }
            int key = x == null ? y.getKey() : y == null ? x.getKey() : Math.min(x.getKey(), y.getKey());
            BigInteger value = BigInteger.ZERO;
            if (x != null && x.getKey() == key) {
                budget.charge(1);
                value = x.getValue().multiply(a);
                x = left.hasNext() ? left.next() : null;
            }
            if (y != null && y.getKey() == key) {
                budget.charge(1);
                value = value.add(y.getValue().multiply(b));
                y = right.hasNext() ? right.next() : null;
            }
            if (value.signum() != 0) {
                if (++used > width || value.bitLength() > 2048) return true;
                output.add(key, value);
                if (!gcd.equals(BigInteger.ONE)) gcd = gcd.gcd(value);
            }
            if (x != null || y != null) return false;
            if (bound.bitLength() > 2048) return true;
            var row = output.build(bound);
            if (gcd.compareTo(BigInteger.ONE) <= 0) {
                result = row;
                return true;
            }
            dividing = row.terms().entrySet().iterator();
            output = new ExactLinearProgram.RowBuilder();
            return false;
        }
    }

    List<ExactLinearProgram.Constraint> tightened() {
        var result = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < lower.length; i++) {
            if (lower[i].signum() > 0) result.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE.negate()), lower[i].negate()));
            if (upper[i] != null) result.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE), upper[i]));
        }
        return result;
    }

    boolean blocked() {
        return blocked;
    }

    boolean declined() { return declined; }

    /** A candidate only; callers must check every row after a work cutoff. */
    BigInteger[] lowerBounds() {
        return lower.clone();
    }

    BigInteger[] upperBounds() {
        return upper.clone();
    }

    /** Only branch assumptions used in a proof, never an interrupted search. */
    BitSet conflictingAssumptions() {
        return blocked && conflict != null ? (BitSet) conflict.clone() : null;
    }

    /** The branch consumes the exclusion even when the cause is local.
     * Only this pass can bind that exclusion to its actual material rows.
     * The receipt is short-lived. A retained entry never holds the pass. */
    final class Evidence {
        private final CountConflict exclusion;

        private Evidence(CountConflict exclusion) { this.exclusion = exclusion; }

        CountConflict exclusion() { return exclusion; }

        boolean portable() {
            return traceable && contradictionRow >= 0 && contradictionRow < originalRows.size();
        }

        List<ExactLinearProgram.Constraint> material(RecipeCountModel<?> owner, PlanningBudget account) {
            if (!portable() || owner.recipes.size() != lower.length || !account.tryCacheScan(1)) return null;
            // Follow exactly the source edges recorded by the successful
            // sweep. No propagation or attempts to remove a premise here.
            var pending = new ArrayDeque<Integer>();
            var seen = new BitSet();
            var material = new ArrayList<ExactLinearProgram.Constraint>();
            pending.add(contradictionRow);
            if (oppositeRow >= 0) pending.add(oppositeRow);
            while (!pending.isEmpty()) {
                if (!account.tryCacheScan(1)) return null;
                int id = pending.removeFirst();
                if (seen.get(id)) continue;
                seen.set(id);
                var row = originalRows.get(id);
                if (id < assumptionStart) {
                    if (id >= owner.constraints.size() || owner.constraints.get(id) != row) return null;
                    material.add(row);
                } else if (!conflict.get(id - assumptionStart)) return fullMaterial(owner, account);
                if (lowerSource == null) continue;
                for (var term : row.terms().entrySet()) {
                    if (!account.tryCacheScan(1)) return null;
                    int sign = term.getValue().signum();
                    if (sign == 0) continue;
                    int source = (sign < 0 ? upperSource : lowerSource)[term.getKey()];
                    if (source < 0) return fullMaterial(owner, account);
                    if (source != 0 && !seen.get(source - 1)) pending.add(source - 1);
                }
            }
            return List.copyOf(material);
        }

        // A second update may overwrite the source of an earlier endpoint.
        // The original system remains a complete receipt for a pure interval
        // sweep. Refuse this fallback if any external inference contributed.
        private List<ExactLinearProgram.Constraint> fullMaterial(RecipeCountModel<?> owner, PlanningBudget account) {
            if (!ordinary || owner.constraints.size() != assumptionStart) return null;
            for (int i = 0; i < assumptionStart; i++)
                if (!account.tryCacheScan(1) || owner.constraints.get(i) != originalRows.get(i)) return null;
            return List.copyOf(owner.constraints);
        }
    }

    Evidence evidence() {
        if (!blocked || conflict == null) return null;
        var guards = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = conflict.nextSetBit(0); i >= 0; i = conflict.nextSetBit(i + 1))
            guards.add(originalRows.get(assumptionStart + i));
        return new Evidence(new CountConflict(guards));
    }

    // Only a *proved* contradiction can use this path. Minimizing
    // its support is optional. On exhaustion retain every local premise,
    // never turn a branch proof into a global cut.
    private boolean contradiction(java.util.function.Supplier<BitSet> support) {
        if (explain) {
            try {
                conflict = support.get();
            } catch (PlanningBudget.Exhausted interrupted) {
                int size = originalRows.size() - assumptionStart;
                conflict = new BitSet(size);
                conflict.set(0, size);
            }
        }
        return finish(true);
    }


    private static void union(BitSet into, BitSet from) {
        if (from != null) into.or(from);
    }

    private boolean finish(boolean value) {
        complete = true;
        blocked = value;
        close();
        return true;
    }

    @Override
    public void close() {
        preparation = null;
        elimination = null;
        posting = null;
        forgetSeed();
        if (parameters != null) parameters.close();
        parameters = null;
        ratios = null;
        budget.release(memory);
        memory = 0;
    }
}
