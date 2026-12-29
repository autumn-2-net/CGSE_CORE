// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import org.cgse.core.CountPackingNeighborhood.Mode;
import org.cgse.core.CountPackingSchedule.Radius;

/** One priced box and independent, resumable searches in that box. Fixing
 * any exterior column restricts the model; only checked points leave here. */
final class CountPackingCore implements CountContinuation {
    private final PlanningBudget.Charges charges = new PlanningBudget.Charges();
    private final CountPackingStructure structure;
    private final PlanningBudget budget;
    private final AnytimeQueue turns;
    private final List<Frontier> frontiers = new ArrayList<>();
    private final int[] columns;
    private final long[][] matrix;
    private final long[] rhs, profit;
    private final BigInteger[] lower;
    private final Relaxation lp;
    private long memory, work, nodes, relaxationSteps;
    private int[] ranked;
    private int fractional;
    private boolean[] seed;
    private boolean complete, closedBox, populationOffered, probing, explored;
    private BigInteger[] counts;
    private CountLpLearning.Cut explanation;
    private long[] aggregate;
    private long aggregateBound;
    private long[] slack;

    CountPackingCore(CountPackingStructure structure, PlanningBudget budget, long memory) {
        this.structure = structure;
        this.budget = budget;
        this.memory = memory;
        lower = structure.lower;
        columns = structure.columns;
        matrix = structure.matrix;
        rhs = structure.rhs;
        profit = structure.profit;
        turns = new AnytimeQueue(budget);
        long before = budget.threadSearchTicks();
        lp = new Relaxation(matrix, rhs, profit, budget);
        work = charges.addSearch(budget, before);
    }

    @Override public boolean step() {
        if (complete) return true;
        budget.checkpoint();
        long before = budget.threadSearchTicks();
        try {
            if (!lp.done) {
                relaxationSteps++;
                if (!lp.step()) return complete = true;
                return false;
            }
            if (ranked == null) {
                if (!prepare() || structure.span != null) return complete = true;
                var point = decode();
                if (structure.accepts(point)) {
                    counts = point;
                    return complete = true;
                }
                start();
                return false;
            }
            var next = turns.select();
            if (next == null) return complete = true;
            try (var turn = next.begin()) {
                var frontier = (Frontier) next.key();
                nodes++;
                if (frontier.step()) next.finish();
            }
            return complete = counts != null || explored;
        } finally { work += charges.addSearch(budget, before); }
    }

    private BigInteger[] decode() {
        budget.wordOperations(columns.length, lower.length);
        var point = lower.clone();
        for (int j = 0; j < columns.length; j++) point[columns[j]] = seed[j] ? BigInteger.ONE : BigInteger.ZERO;
        return point;
    }

    // An LP point, prices and ordering are sufficient to start crossover.
    // Waiting for every Boolean projection to fail would starve this peer.
    CountPackingPopulation continuedPopulation() {
        if (probing || populationOffered || ranked == null || counts != null || closedBox) return null;
        populationOffered = true;
        return CountPackingPopulation.create(structure, lp, ranked, budget);
    }

    private boolean prepare() {
        int n = columns.length;
        seed = new boolean[n];
        var ordering = new ArrayList<Integer>();
        for (int i = 0; i < n; i++) {
            budget.check(); double x = lp.point[i];
            if (!Double.isFinite(x) || x < -1e-6 || x > 1 + 1e-6 || !Double.isFinite(lp.cost[i])) return false;
            seed[i] = x >= 0.5;
            if (x > 1e-6 && x < 1 - 1e-6) fractional++;
            ordering.add(i);
        }
        // Fractional coordinates have zero reduced cost. Remaining coordinates
        // are released by price, not by their arbitrary original recipe index.
        ordering.sort((a, b) -> {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            double first = lp.point[a] > 1e-6 && lp.point[a] < 1 - 1e-6 ? -1 : Math.abs(lp.cost[a]);
            double second = lp.point[b] > 1e-6 && lp.point[b] < 1 - 1e-6 ? -1 : Math.abs(lp.cost[b]);
            int compared = Double.compare(first, second);
            return compared != 0 ? compared : Integer.compare(structure.ranks[a], structure.ranks[b]);
        });
        ranked = ordering.stream().mapToInt(Integer::intValue).toArray();
        // The normalized LP is reusable on integer boxes, the bit-set
        // enumeration and its rounding heuristics require literal bits.
        if (structure.span != null) return true;

        double[] prices = new double[matrix.length];
        for (int r = 0; r < prices.length; r++) prices[r] = lp.price(r);
        explanation = structure.explain(prices);
        // Shift the certified row into this compact view once. Its full-row
        // certificate remains available to other engines in the same model.
        var bound = explanation.row().upper(); var vector = new BigInteger[n];
        for (var term : explanation.row().terms().entrySet()) {
            budget.check(); bound = bound.subtract(term.getValue().multiply(lower[term.getKey()]));
        }
        var magnitude = bound.abs();
        for (int i = 0; i < n; i++) {
            budget.check(); vector[i] = explanation.row().terms().getOrDefault(columns[i], BigInteger.ZERO);
            magnitude = magnitude.add(vector[i].abs());
        }
        if (magnitude.bitLength() < 60) {
            aggregate = Arrays.stream(vector).mapToLong(BigInteger::longValueExact).toArray();
            aggregateBound = bound.longValueExact();
        }
        return true;
    }

    private enum Trial {
        PAIRS, PAIRED, EXACT, FLIPS, FLEXIBLE, ASYMMETRIC, TRANSFER, ROUNDED, TAIL, CELL, ORDINAL, INTERLACE,
        WIDE, RELAXATION, CENTER, SLACK, DISTANT, DISTANCE
    }

    private void start() {
        // Pay for substituting the LP rounding in every row once.
        int rows = matrix.length + 1 + (aggregate == null ? 0 : 1);
        slack = Arrays.copyOf(rhs, rows);
        slack[matrix.length] = -structure.target;
        if (aggregate != null) slack[rows - 1] = aggregateBound;
        for (int r = 0; r < rows; r++) {
            budget.wordOperations(columns.length, columns.length);
            for (int j = 0; j < columns.length; j++) if (seed[j]) slack[r] -= coefficient(r, j);
        }
        // Explore the cheapest table first. Its radius covers each
        // singleton edit once. No paid work is discarded at a yield.
        if (CountPackingSchedule.canRank(columns.length, fractional)) {
            probing = true;
            lane(Trial.PAIRS);
        } else startBroad();
    }

    private void startBroad() {
        probing = false;
        lane(Trial.EXACT);
        if (fractional == 0) return;
        // Keep the prefix search, both edit distributions, and the LP
        // repair independent. Each owns exactly one live projection.
        lane(Trial.FLIPS, Trial.FLEXIBLE, Trial.ASYMMETRIC, Trial.DISTANCE);
        lane(Trial.WIDE, Trial.RELAXATION);
        if (columns.length >= Long.SIZE) {
            lane(Trial.TRANSFER, Trial.ROUNDED, Trial.TAIL);
            lane(Trial.PAIRED, Trial.CELL, Trial.ORDINAL, Trial.INTERLACE);
            if (CountPackingSchedule.canRank(columns.length, fractional))
                lane(Trial.CENTER, Trial.SLACK, Trial.DISTANT);
        }
    }

    private long coefficient(int r, int j) {
        if (r < matrix.length) return matrix[r][j];
        return r == matrix.length ? -profit[j] : aggregate[j];
    }

    private void lane(Trial... trials) {
        var task = new Frontier(trials);
        frontiers.add(task);
        turns.add(task);
    }

    private final class Frontier implements AutoCloseable {
        private final Trial[] trials;
        private int current;
        private long owned;
        private CountPackingNeighborhood search, learning;
        private CountPackingCenter center;
        private AnytimeQueue exact;
        private AnytimeQueue.Ticket propagation;
        private int size;
        private int[] free;
        private long[][] a;
        private long[] b;
        private long preferred;

        Frontier(Trial[] trials) { this.trials = trials; }

        boolean step() {
            if (free == null) {
                if (!begin(trials[current])) return advance();
                return false;
            }
            if (search == null) {
                if (!center.step()) return false;
                if (center.ready() && (centerWindow(fractional) || narrower())) return false;
                return advance();
            }
            if (exact != null) {
                var task = exact.select();
                try (var turn = task.begin()) {
                    if (task == propagation) {
                        if (!search.step()) return false;
                        if (search.feasible()) accept(search.assignment());
                        else if (search.provedInfeasible()) exhausted();
                    } else {
                        if (learning == null)
                            learning = new CountPackingNeighborhood(a, b, preferred, budget, Mode.LEARNING);
                        if (!learning.step()) {
                            search.sample(learning);
                            return false;
                        }
                        if (learning.feasible()) accept(learning.assignment());
                        else if (learning.provedInfeasible()) exhausted();
                        else {
                            search.reuse(learning);
                            learning.close();
                            learning = null;
                            task.finish();
                            return false;
                        }
                    }
                }
            } else {
                if (!search.step()) return false;
                if (search.feasible()) accept(search.assignment());
                else if (center != null && narrower()) return false;
            }
            return advance();
        }

        private void exhausted() {
            // All repair tables use subsets of this same prefix. Exhausting
            // a full word may retire those tables, but not the larger box.
            closedBox = size == columns.length;
            explored = closedBox || size == Long.SIZE;
        }

        private boolean advance() {
            if (trials[current] == Trial.PAIRS && probing && counts == null) startBroad();
            boolean grow = exact != null && !explored && counts == null &&
                    size < Math.min(Long.SIZE, columns.length);
            close();
            if (!grow) current++;
            return current == trials.length;
        }

        private boolean begin(Trial trial) {
            int n = columns.length;
            // Exact prefixes grow through the word address space. For a
            // bounded exchange use two equal half tables when possible.
            boolean exhaustive = trial == Trial.EXACT;
            boolean distance = trial == Trial.DISTANCE;
            boolean original = trial == Trial.FLIPS || trial == Trial.WIDE || trial == Trial.RELAXATION;
            boolean centered = trial == Trial.CENTER || trial == Trial.SLACK || trial == Trial.DISTANT;
            boolean ordinal = trial == Trial.PAIRS || trial == Trial.PAIRED || trial == Trial.ORDINAL || trial == Trial.INTERLACE;
            boolean full = ordinal || centered || trial == Trial.CELL || trial == Trial.TRANSFER;
            int width = exhaustive ? (size == 0 ? Math.max(16, fractional + 8) : size + 8)
                    : full ? Long.SIZE : 40;
            size = Math.min(n, Math.min(Long.SIZE, width));
            int rows = matrix.length + 1 + (!full && trial != Trial.ROUNDED && trial != Trial.TAIL &&
                    aggregate != null ? 1 : 0);
            long bytes = 1024L + 16L * size + (80L + 8L * size) * rows;
            if (exhaustive || distance) bytes += (128L + 40L * size) * (rows + 1) + 64L * size;
            if (!budget.tryReserveSpare(bytes)) return false;
            owned = bytes;
            var window = ordinal ? CountPackingSchedule.ranked(n, fractional, budget, switch (trial) {
                case PAIRS -> Radius.SINGLE;
                case PAIRED -> Radius.COMPANION;
                default -> Radius.WIDE;
            }) : null;
            if (ordinal && window == null) return false;
            // If even singleton exchanges need more indexed states than
            // four unrestricted changes, compete with the wider lanes
            // from the start rather than waiting for this table to fill.
            if (probing && window.points() > CountPackingExchange.combinations(size / 2, 4, 0, budget))
                startBroad();
            if (trial == Trial.INTERLACE) window = window.interlace();
            free = Arrays.copyOf(ranked, size);
            int split = size / 2;
            if (exhaustive || trial == Trial.FLIPS) {
                for (int j = 0; j < split; j++) {
                    int swap = free[j]; free[j] = free[size - j - 1]; free[size - j - 1] = swap;
                }
            } else if (!original && !centered) {
                int shift = trial == Trial.CELL ? (fractional + 1) / 4 : 0;
                for (int j = 0; j < split; j++) {
                    int left = window == null ? 2 * j + 1 : window.left(j);
                    free[j] = ranked[left];
                    free[split + j] = ranked[window == null ? 2 * ((j + shift) % split) : left ^ 1];
                }
            }
            if (trial == Trial.ASYMMETRIC) {
                var expansion = CountPackingSchedule.expansion(size, flexible(), budget);
                if (expansion == null) return false;
                if (expansion.rotate()) {
                    var ids = free.clone();
                    for (int j = 0; j < size; j++) free[j] = ids[(j + split) % size];
                }
            }
            budget.wordOperations(size, size);
            project(rows);
            if (distance) {
                // Include all redistributions of the same six paid moves
                // as the paired three-plus-three exchange. Fixing the LP
                // exterior and bounding the distance are both local.
                a = Arrays.copyOf(a, rows + 1);
                b = Arrays.copyOf(b, rows + 1);
                a[rows] = new long[size];
                for (int i = 0; i < size; i++) a[rows][i] = (preferred & (1L << i)) == 0 ? 1 : -1;
                b[rows] = 6 - Long.bitCount(preferred);
                search = new CountPackingNeighborhood(a, b, preferred, budget, Mode.PROPAGATION);
                return true;
            }
            if (centered) {
                double[] prices = new double[rows];
                for (int i = 0; i < matrix.length; i++) prices[i] = Math.max(0, lp.price(i));
                prices[matrix.length] = 1;
                int weight = switch (trial) { case CENTER -> 1; case SLACK -> 2; default -> 3; };
                center = CountPackingCenter.create(a, b, fractional, prices, budget, weight);
                return center != null;
            }
            if (ordinal || trial == Trial.CELL) {
                long bits = flexible();
                if ((fractional & 1) != 0) bits |= 1L << (fractional / 2);
                cells(bits, window);
                return true;
            }
            Mode mode = switch (trial) {
                case EXACT -> Mode.PROPAGATION;
                case FLIPS, FLEXIBLE -> Mode.EXCHANGE;
                case ASYMMETRIC -> Mode.EXCHANGE_ASYMMETRIC;
                case TRANSFER -> Mode.EXCHANGE_ROUNDING_TRANSFER;
                case ROUNDED -> Mode.EXCHANGE_ROUNDING;
                case TAIL -> Mode.EXCHANGE_ROUNDING_TAIL;
                case WIDE -> Mode.EXCHANGE_FOUR;
                case RELAXATION -> Mode.RELAXATION;
                default -> throw new IllegalStateException("Unexpected exchange");
            };
            long mask = original || exhaustive ? 0 : flexible();
            search = new CountPackingNeighborhood(a, b, preferred, budget, mode, mask);
            if (trial == Trial.RELAXATION)
                search.warm(new CountPackingLpSearch.Root(a, b, budget, lp.tableau, lp.point, lp.cost,
                        lp.basis, lp.scales, lp.objectiveScale, free, seed));
            if (exhaustive) {
                exact = new AnytimeQueue(budget);
                propagation = exact.add(Mode.PROPAGATION);
                exact.add(Mode.LEARNING);
            }
            return true;
        }

        private long flexible() {
            long bits = 0;
            budget.wordOperations(size, size);
            for (int j = 0; j < size; j++) if (lp.point[free[j]] > 1e-6 && lp.point[free[j]] < 1 - 1e-6)
                bits |= 1L << j;
            return bits;
        }

        private void project(int rows) {
            a = new long[rows][size];
            b = Arrays.copyOf(slack, rows);
            preferred = 0;
            budget.wordOperations(size * (rows + 1), size * (rows + 1));
            for (int j = 0; j < size; j++) {
                boolean selected = seed[free[j]];
                if (selected) preferred |= 1L << j;
                for (int r = 0; r < rows; r++) {
                    a[r][j] = coefficient(r, free[j]);
                    if (selected) b[r] += a[r][j];
                }
            }
        }

        private void accept(long assignment) {
            var point = decode();
            for (int j = 0; j < size; j++) point[columns[free[j]]] =
                    (assignment & (1L << j)) != 0 ? BigInteger.ONE : BigInteger.ZERO;
            if (structure.accepts(point)) counts = point;
        }

        private void cells(long flexible, CountPackingSchedule.Ranked window) {
            var prices = new long[b.length];
            for (int i = 0; i < matrix.length; i++) prices[i] = CountPackingStructure.priceWeight(lp.price(i));
            prices[matrix.length] = 65536;
            search = new CountPackingNeighborhood(a, b, preferred, budget, flexible, prices, fractional <= 6 ? 4 : 3, window);
        }

        private boolean centerWindow(int freedom) {
            var window = CountPackingSchedule.ranked(size, freedom, budget);
            if (window == null) return false;
            preferred = center.arrange(window, free);
            long mask = (1L << window.free()) - 1;
            cells(mask | (mask << (Long.SIZE / 2)), window);
            return true;
        }

        private boolean narrower() {
            int width = center.freedom(fractional);
            if ((width + 1) / 2 == (fractional + 1) / 2) return false;
            if (search != null) { search.close(); search = null; }
            boolean started = centerWindow(width);
            center.close(); center = null;
            return started;
        }

        @Override public void close() {
            if (learning != null) { learning.close(); learning = null; }
            if (search != null) { search.close(); search = null; }
            if (center != null) { center.close(); center = null; }
            exact = null;
            propagation = null;
            a = null; b = null; free = null;
            budget.release(owned); owned = 0;
        }
    }

    @Override public BigInteger[] counts() { return counts; }
    List<CountLpLearning.Cut> sharedRows() { return explanation == null ? List.of() : List.of(explanation); }
    @Override public long work() { return work; }
    @Override public long progress() { return relaxationSteps + nodes; }
    @Override public boolean matches(List<ExactLinearProgram.Constraint> other, BigInteger[] low, BigInteger[] high) {
        return structure.rows.equals(other) && Arrays.equals(lower, low) && Arrays.equals(structure.upper, high);
    }
    @Override public void close() {
        for (var frontier : frontiers) frontier.close();
        budget.release(memory); memory = 0;
    }

    /** Primal simplex with variable bounds; the tableau has capacity rows only. */
    static final class Relaxation {
        final double[][] tableau;
        final double[] point, cost;
        final double[] scales;
        final double objectiveScale;
        final int[] basis;
        final boolean[] basic;
        final int n, m;
        final PlanningBudget budget;
        boolean done;
        int degeneracies;

        Relaxation(long[][] a, long[] b, long[] c, PlanningBudget budget) {
            n = c.length; m = b.length; this.budget = budget;
            tableau = new double[m][n + m]; point = new double[n + m]; cost = new double[n + m];
            scales = new double[m];
            basis = new int[m]; basic = new boolean[n + m];
            objectiveScale = Math.max(1, Arrays.stream(c).max().orElse(1));
            for (int i = 0; i < n; i++) cost[i] = c[i] / objectiveScale;
            for (int r = 0; r < m; r++) {
                scales[r] = Math.max(1, Arrays.stream(a[r]).max().orElse(1));
                for (int i = 0; i < n; i++) tableau[r][i] = a[r][i] / scales[r];
                tableau[r][n + r] = 1; point[n + r] = b[r] / scales[r]; basis[r] = n + r; basic[n + r] = true;
            }
            budget.charge((long) m * (n + m) / 4 + n + m);
        }

        double price(int row) { return -cost[n + row] * objectiveScale / scales[row]; }

        boolean step() {
            int enter = -1; double gain = 1e-7;
            budget.charge((n + m + 3L) / 4);
            for (int i = 0; i < n + m; i++) if (!basic[i]) {
                double improvement = point[i] > 0.5 ? -cost[i] : cost[i];
                if (improvement > gain) { enter = i; gain = improvement; if (degeneracies > m + n) break; }
            }
            if (enter < 0) { done = true; return true; }
            double direction = point[enter] > 0.5 ? -1 : 1;
            double delta = enter < n ? 1 : Double.POSITIVE_INFINITY; int leave = -1;
            budget.charge(m);
            for (int r = 0; r < m; r++) {
                double a = tableau[r][enter] * direction, x = point[basis[r]];
                double step = a > 1e-10 ? x / a : a < -1e-10 && basis[r] < n ? (1 - x) / -a : Double.POSITIVE_INFINITY;
                if (step < delta - 1e-9 || Math.abs(step - delta) <= 1e-9 && leave >= 0 && basis[r] < basis[leave]) {
                    delta = Math.max(0, step); leave = r;
                }
            }
            if (!Double.isFinite(delta)) return false;
            if (delta < 1e-9) degeneracies++; else degeneracies = 0;
            for (int r = 0; r < m; r++) point[basis[r]] -= tableau[r][enter] * direction * delta;
            point[enter] += direction * delta;
            if (leave < 0) return true;
            int outgoing = basis[leave];
            point[outgoing] = outgoing < n && point[outgoing] > 0.5 ? 1 : 0;
            double pivot = tableau[leave][enter];
            if (!Double.isFinite(pivot) || Math.abs(pivot) < 1e-12) return false;
            // A complete pivot is the continuation boundary. Charge every row
            // before mutating it, with cancellation checks between rows.
            budget.charge((n + m + 3L) / 4);
            for (int i = 0; i < n + m; i++) tableau[leave][i] /= pivot;
            for (int r = 0; r < m; r++) if (r != leave) {
                budget.charge((n + m + 3L) / 4); double a = tableau[r][enter];
                for (int i = 0; i < n + m; i++) tableau[r][i] -= a * tableau[leave][i];
            }
            budget.charge((n + m + 3L) / 4); double a = cost[enter];
            for (int i = 0; i < n + m; i++) cost[i] -= a * tableau[leave][i];
            basic[outgoing] = false; basic[enter] = true; basis[leave] = enter;
            return true;
        }
    }
}
