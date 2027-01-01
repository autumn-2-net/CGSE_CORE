// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Small quantity subproblem portfolio. A stopped backend is never an infeasibility proof. */
final class CountQuickSolve implements AutoCloseable {

    private final PlanningBudget budget;
    private final List<ExactLinearProgram.Constraint> rows;
    private final int variables;
    private final boolean factor;
    private CountBounds bounds;
    private BigInteger[] initialLower, initialUpper;
    private CountReduction reduction;
    private CountMeetInMiddle matching;
    private ExactLinearProgram linear;
    private CountRepairPortfolio repair;
    private CountCongruence congruence;
    private AnytimeQueue portfolio;
    private AnytimeQueue.Ticket ordinary;
    private final List<CountCursor.Binding> active = new ArrayList<>();
    private boolean originalBoolean;
    private BigInteger[] counts;
    private enum Phase { BOUNDS, REDUCE, CONGRUENCE, BASIC, FACTORS, LINEAR }
    private Phase phase = Phase.BOUNDS;
    private boolean complete, infeasible;
    private boolean trial;

    // A point from a restricted box can be lifted and replayed, but even
    // an exhaustive local proof cannot close its caller. Do not let local
    // trail conflicts claim full-domain priority or escape the restriction.
    CountQuickSolve proposalOnly() {
        trial = true;
        return this;
    }
    private long memory;
    private final CountMapping.Archive learned;

    /**
     * Restricted exact-demand trials. Share one row index, and never expose
     * their conflicts or negative conclusions outside the selected face.
     */
    static final class SourceFaces implements CountCursor {
        private final PlanningBudget budget;
        private final List<ExactLinearProgram.Constraint> rows;
        private final BigInteger[] lower, upper;
        private final Map<Set<Integer>, BigInteger> known = new HashMap<>();
        private final BitSet used = new BitSet();
        private final List<ExactLinearProgram.Constraint> extra = new ArrayList<>();
        private int row;
        private boolean indexed, upperFace;
        private long memory;
        private CountQuickSolve solving;

        SourceFaces(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower,
                    BigInteger[] upper, PlanningBudget budget) {
            this.rows = rows;
            this.lower = lower;
            this.upper = upper;
            this.budget = budget;
        }

        @Override public boolean step() {
            if (solving != null) {
                if (!solving.step()) return false;
                if (solving.counts() != null || upperFace) return true;
                solving.close();
                solving = null;
                upperFace = true;
                used.clear();
                row = 0;
                return false;
            }
            if (memory == 0) {
                long bytes = 1024L + 112L * rows.size() + 144L * lower.length;
                if (!budget.tryReserveSpare(bytes)) return true;
                memory = bytes;
                boolean eligible = false;
                for (int j = 0; j < upper.length; j++) {
                    budget.wordOperations(0, 1);
                    if (wide(j)) { eligible = true; break; }
                }
                if (!eligible) return true;
            }
            if (row < rows.size()) {
                var next = rows.get(row++);
                if (next.terms().size() < 2) return false;
                if (indexed) restrict(next);
                else {
                    for (var v : next.terms().values()) {
                        budget.wordOperations(0, 1);
                        if (!v.equals(BigInteger.ONE)) return false;
                    }
                    known.merge(next.terms().keySet(), next.upper(), BigInteger::min);
                }
                return false;
            }
            if (!indexed) {
                indexed = true;
                row = 0;
                return false;
            }
            if (extra.isEmpty()) return true;
            var candidate = new ArrayList<>(rows);
            candidate.addAll(extra);
            extra.clear();
            solving = new CountQuickSolve(candidate, lower, upper, budget).proposalOnly();
            return false;
        }

        private boolean wide(int id) {
            return upper[id] == null || upper[id].subtract(lower[id]).compareTo(BigInteger.ONE) > 0;
        }

        private void restrict(ExactLinearProgram.Constraint source) {
            if (source.upper().signum() >= 0) return;
            boolean wide = false;
            for (var e : source.terms().entrySet()) {
                budget.wordOperations(0, 1);
                if (!e.getValue().equals(BigInteger.ONE.negate()) || used.get(e.getKey())) return;
                wide |= wide(e.getKey());
            }
            if (!wide) return;
            var keys = source.terms().keySet();
            BigInteger existing = known.get(keys), bound = source.upper().negate();
            if (existing != null && existing.compareTo(bound) <= 0) return;
            if (upperFace) {
                if (existing == null) return;
                extra.add(new ExactLinearProgram.Constraint(source.terms(), existing.negate()));
            } else {
                Map<Integer, BigInteger> reverse = new LinkedHashMap<>();
                keys.forEach(id -> reverse.put(id, BigInteger.ONE));
                extra.add(new ExactLinearProgram.Constraint(reverse, bound));
            }
            keys.forEach(used::set);
        }

        @Override public BigInteger[] counts() { return solving == null ? null : solving.counts(); }

        @Override public void close() {
            if (solving != null) solving.close();
            solving = null;
            budget.release(memory);
            memory = 0;
        }
    }

    CountQuickSolve(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper, PlanningBudget budget) {
        this(rows, lower, upper, budget, false);
    }

    CountQuickSolve(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper, PlanningBudget budget, boolean saturate) {
        this(rows, lower, upper, budget, saturate, true);
    }

    CountQuickSolve(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper, PlanningBudget budget, boolean saturate, boolean factor) {
        this.factor = factor;
        learned = new CountMapping.Archive(budget);
        this.budget = budget;
        variables = lower.length;
        // Ordinary inputs need two endpoint arrays and the row references.
        // Saturating a trial can also materialize reverse group constraints.
        long bytes = 1024 + (saturate ? 384L : 16L) * variables + 16L * rows.size();
        if (!budget.algorithmEnabled(CountRequests.QUICK) || !CountBounds.supports(lower) || !budget.tryReserve(bytes)) {
            this.rows = List.of();
            complete = true;
            return;
        }
        memory = bytes;
        this.rows = saturate ? new ArrayList<>(rows) : List.copyOf(rows);
        initialLower = lower.clone();
        initialUpper = upper.clone();
        // Boolean search and propagation consume these endpoints directly.
        // Reduction appends the tightened bounds once for eliminated columns.
        try {
            if (saturate) saturate(rows, lower, upper);
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    static boolean unitCapacity(ExactLinearProgram.Constraint row, BigInteger[] lower, BigInteger[] upper) {
        if (!row.upper().equals(BigInteger.ONE) || row.terms().size() < 2) return false;
        for (var e : row.terms().entrySet()) {
            int j = e.getKey();
            if (!e.getValue().equals(BigInteger.ONE) || lower[j].signum() != 0 || !BigInteger.ONE.equals(upper[j]))
                return false;
        }
        return true;
    }

    private void saturate(List<ExactLinearProgram.Constraint> source, BigInteger[] lower, BigInteger[] upper) {
        // Disjoint groups use at most one entry per variable, even in a
        // model with many parallel demand rows. Keep their original order.
        BitSet taken = new BitSet();
        var missing = new LinkedHashSet<Set<Integer>>();
        for (var row : source) {
            budget.charge(1);
            if (!unitCapacity(row, lower, upper)) continue;
            var ids = row.terms().keySet();
            if (ids.stream().anyMatch(taken::get)) continue;
            ids.forEach(taken::set);
            missing.add(ids);
        }
        if (missing.isEmpty()) return;
        // A demand already present at the same or a stronger bound does
        // not restrict this subproblem. Do not discard its proofs.
        var negative = BigInteger.ONE.negate();
        for (var row : source) {
            budget.wordOperations(0, 1);
            if (row.upper().signum() >= 0 || row.terms().size() < 2) continue;
            budget.wordOperations(0, row.terms().size());
            if (row.terms().values().stream().allMatch(negative::equals))
                missing.remove(row.terms().keySet());
            if (missing.isEmpty()) return;
        }
        trial = true;
        for (var ids : missing) {
            Map<Integer, BigInteger> reverse = new LinkedHashMap<>();
            for (int id : ids) reverse.put(id, negative);
            rows.add(new ExactLinearProgram.Constraint(reverse, negative));
        }
    }

    private void register(CountAlgorithm algorithm, CountCursor.Binding task) {
        active.add(task);
        portfolio.add(task, algorithm.quickId);
    }

    private void reduced(CountAlgorithm algorithm, CountCursor cursor) {
        register(algorithm, CountCursor.Binding.reduced(cursor, reduction));
    }

    private void offer(CountAlgorithm kind, CountCursor.Factory factory) {
        if (kind.quick(budget)) register(kind, CountCursor.Binding.deferred(reduction, factory));
    }

    boolean step() { return advance() == TaskState.FINISHED; }

    TaskState advance() {
        if (complete) return TaskState.FINISHED;
        budget.relay();
        if (portfolio == null) {
            portfolio = new AnytimeQueue(budget);
            ordinary = portfolio.add(CountQuickSolve.class, CountRequests.QUICK);
            originalBoolean = CountAlgorithm.BOOLEAN.quick(budget) &&
                    CountBoolean.preferred(rows, initialLower, initialUpper, budget);
            if (originalBoolean) register(CountAlgorithm.BOOLEAN, CountCursor.Binding.original(
                    new CountBoolean(rows, initialLower, initialUpper, budget)));
            if (budget.yieldRequested()) return TaskState.YIELDED;
        }
        var ticket = portfolio.select();
        if (ticket == null) {
            complete = true;
            return TaskState.FINISHED;
        }
        try (var turn = ticket.begin(); var facts = budget.retained(learned);
             var retained = repair == null ? null : budget.retained(repair)) {
            if (ticket == ordinary) advanceModel();
            else {
                var task = (CountCursor.Binding) ticket.key();
                var state = task.advance(budget);
                if (state != TaskState.FINISHED) {
                    task.report(turn, false);
                    return state;
                }
                var source = task.reducedConflicts();
                // A restricted trial only proposes points. Neither the
                // contradiction nor its clauses belong to the parent box.
                if (!trial && task.counts() == null && !task.infeasible() && source != null &&
                        !learned.collect(source, source::learnedConflicts, this::pullback))
                    return TaskState.YIELDED;
                ticket.finish();
                task.close();
                active.remove(task);
                if (task.cursor() == matching) matching = null;
                if (task.cursor() == repair) repair = null;
                counts = task.counts();
                infeasible = task.infeasible() && !trial;
                complete = counts != null || task.infeasible();
            }
            if (complete) {
                portfolio.finish();
                return TaskState.FINISHED;
            }
            return budget.yieldRequested() ? TaskState.YIELDED : TaskState.RUNNABLE;
        }
    }

    private void advanceModel() {
        if (phase == Phase.BOUNDS) {
            try (var leaf = budget.algorithm("count_quick_bounds")) {
                if (bounds == null) {
                    // A contradictory pair used to appear as opposite unary
                    // rows. Check even columns that occur in no input row.
                    for (int i = 0; i < variables; i++) {
                        budget.wordOperations(0, 1);
                        if (initialUpper[i] != null && initialLower[i].compareTo(initialUpper[i]) > 0) {
                            finish(null, true);
                            return;
                        }
                    }
                    bounds = CountBounds.propagateInto(initialLower, initialUpper, rows, budget);
                    if (budget.yieldRequested()) return;
                }
                if (!bounds.step()) return;
                if (bounds.blocked()) {
                    finish(null, true);
                    return;
                }
                bounds.close();
                bounds = null;
                phase = Phase.REDUCE;
            }
            if (budget.yieldRequested()) return;
        }
        if (phase == Phase.REDUCE) {
            try (var leaf = budget.algorithm("count_quick_reduce")) {
                if (reduction == null) {
                    reduction = new CountReduction(rows, initialLower, initialUpper, budget);
                    initialLower = initialUpper = null;
                    if (budget.yieldRequested()) return;
                }
                if (!reduction.step()) return;
                if (reduction.infeasible()) {
                    finish(null, true);
                    return;
                }
            }
            phase = Phase.CONGRUENCE;
            if (budget.yieldRequested()) return;
        }
        if (phase == Phase.CONGRUENCE) {
            if (budget.algorithmEnabled("count_quick_congruence")) {
                try (var leaf = budget.algorithm("count_quick_congruence")) {
                    if (congruence == null) {
                        congruence = new CountCongruence(reduction.rows(), reduction.variables(), budget);
                        if (budget.yieldRequested()) return;
                    }
                    if (!congruence.step()) return;
                    boolean impossible = congruence.infeasible();
                    congruence.close();
                    congruence = null;
                    if (impossible) {
                        finish(null, true);
                        return;
                    }
                }
            }
            phase = Phase.BASIC;
            if (budget.yieldRequested()) return;
        }
        if (phase == Phase.BASIC) {
            registerBasic();
            phase = Phase.FACTORS;
            return;
        }
        if (phase == Phase.FACTORS) {
            registerFactored();
            offer(CountAlgorithm.NETWORK, CountNetwork::new);
            if (CountAlgorithm.JOIN.quick(budget) && reduction.rows().stream()
                    .flatMap(row -> row.terms().values().stream()).anyMatch(v -> v.abs().compareTo(BigInteger.ONE) > 0)) {
                matching = new CountMeetInMiddle(reduction.rows(), reduction.lower(), reduction.upper(), budget);
                reduced(CountAlgorithm.JOIN, matching);
            }
            offer(CountAlgorithm.DOMAINS, CountDomainSearch::new);
            offer(CountAlgorithm.DIAGRAM, CountDecisionDiagram::new);
            if (CountAlgorithm.EXACT.quick(budget)) phase = Phase.LINEAR;
            else ordinary.finish();
            return;
        }
        if (phase == Phase.LINEAR) {
            try (var leaf = budget.algorithm(CountAlgorithm.EXACT.quickId)) {
                if (linear == null) {
                    BigInteger[] objective = new BigInteger[reduction.variables()];
                    Arrays.fill(objective, BigInteger.ONE.negate());
                    linear = new ExactLinearProgram(objective.length, reduction.rows(), objective, budget);
                    if (budget.yieldRequested()) return;
                }
                if (!linear.step()) return;
                var status = linear.result();
                var point = linear.point();
                linear.close();
                linear = null;
                ordinary.finish();
                if (status == ExactLinearProgram.Result.INFEASIBLE) finish(null, true);
                if (status != ExactLinearProgram.Result.OPTIMAL) return;
                var integral = ExactLinearProgram.integralPoint(point);
                if (integral != null) {
                    finish(integral, false);
                    return;
                }
                if (CountAlgorithm.ROUNDING.quick(budget)) {
                    repair = new CountRepairPortfolio(reduction.rows(), reduction.lower(), reduction.upper(), point, null, budget);
                    reduced(CountAlgorithm.ROUNDING, repair);
                }
            }
            return;
        }
        throw new IllegalStateException("Unknown quick count phase");
    }

    private void registerBasic() {
        if (CountAlgorithm.LP.quick(budget)) {
            var lp = CountLpSearch.create(reduction, variables, budget);
            if (lp != null) register(CountAlgorithm.LP, CountCursor.Binding.original(lp));
        }
        offer(CountAlgorithm.EQUATION, CountDiophantine::new);
        if (!CountAlgorithm.CARDINALITY.quick(budget) && !CountAlgorithm.BINS.quick(budget)) return;
        var choices = CountStructureSearch.choices(reduction.rows(), reduction.lower(), reduction.upper(), budget);
        if (choices.cardinality() != null && CountAlgorithm.CARDINALITY.quick(budget))
            reduced(CountAlgorithm.CARDINALITY, choices.cardinality());
        if (choices.packing() != null && CountAlgorithm.BINS.quick(budget))
            reduced(CountAlgorithm.BINS, choices.packing());
    }

    private void registerFactored() {
        if (factor) offer(CountAlgorithm.COMPONENTS, CountComponents::new);
        if ((!originalBoolean && CountAlgorithm.BOOLEAN.quick(budget) || CountAlgorithm.PARTITION.quick(budget)) &&
                CountBoolean.admits(reduction.lower(), reduction.upper(), budget)) {
            if (!originalBoolean) offer(CountAlgorithm.BOOLEAN, CountBoolean::new);
            offer(CountAlgorithm.PARTITION, CountPartition::new);
        }
        offer(CountAlgorithm.SEPARATOR, CountSeparator::new);
    }

    private CountMapping pullback() {
        return CountMapping.representatives(reduction.representatives());
    }

    private void finish(BigInteger[] value, boolean impossible) {
        CountCursor.produced(value, budget, null);
        counts = value == null ? null : reduction.expand(value);
        infeasible = impossible && !trial;
        complete = true;
        if (impossible) budget.algorithmEvent(AlgorithmEvent.PROOF);
    }

    BigInteger[] counts() {
        return counts;
    }

    boolean finiteProbing() {
        return matching != null && matching.probing();
    }

    boolean infeasible() {
        return infeasible;
    }

    List<CountConflict> learnedConflicts() {
        return learned.snapshot();
    }

    @Override
    public void close() {
        initialLower = initialUpper = null;
        active.forEach(CountCursor.Binding::close);
        active.clear();
        ordinary = null;
        if (portfolio != null) portfolio.finish();
        portfolio = null;
        matching = null;
        repair = null;
        if (bounds != null) bounds.close();
        if (reduction != null) reduction.close();
        if (linear != null) linear.close();
        if (congruence != null) congruence.close();
        learned.close();
        budget.release(memory);
        memory = 0;
    }
}
