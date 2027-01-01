// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import org.cgse.core.ExactLinearProgram.Constraint;

/**
 * Width admission, graph construction and bucket ownership for exact
 * elimination. A suggested cut suspends this order. If that cut declines,
 * finite table preparation resumes from its own domain scan.
 */
final class CountSeparatorOrder implements AutoCloseable {
    enum Result { PENDING, TRY_INTERFACE, IMPOSSIBLE, UNAVAILABLE, READY }
    private enum Phase { DOMAIN, COVER, GRAPH, SCORE, ELIMINATE, ROWS, LINKS }

    static final class Bucket {

        final int variable;
        final int[] separator;
        final List<ExactLinearProgram.Constraint> rows = new ArrayList<>();
        final List<Bucket> children = new ArrayList<>();
        final int states, block;
        final int[][] pages;
        int cursor, failed, root;

        Bucket(int variable, int[] separator, int states, int block) {
            this.variable = variable;
            this.separator = separator;
            this.states = states;
            this.block = block;
            pages = states == 1 ? null : new int[1 + (states - 1) / block][];
        }

        int get(int code) { return pages == null ? root : pages[code / block][code % block]; }
        void put(int value) {
            if (pages == null) root = value;
            else pages[cursor / block][cursor % block] = value;
        }
    }

    final List<Constraint> original;
    final BigInteger[] lower, upper;
    private final PlanningBudget budget;
    final List<Bucket> buckets = new ArrayList<>();
    final int[] domains;
    private final BitSet active;

    private int largest, live;
    private boolean finite = true;
    private Phase phase = Phase.DOMAIN;
    private TreeSet<Integer> order;
    private long[] costs;
    private int[] rank;
    private CountPrimalGraph primal;
    private BitSet[] graph;
    private long structure, memory, retainedValues;
    long states;
    int maxSeparator;

    private int cursor, seen, first;
    private Iterator<Map.Entry<Integer, BigInteger>> covering;
    private Iterator<Integer> terms;
    private int scoring = -1, neighbour, product;
    private Bucket filling;
    private int updated;

    CountSeparatorOrder(List<Constraint> original, BigInteger[] lower, BigInteger[] upper, PlanningBudget budget) {
        this.original = original;
        this.lower = lower;
        this.upper = upper;
        this.budget = budget;
        domains = new int[lower.length];
        active = new BitSet(lower.length);
    }

    BitSet checkedColumns() {
        if (phase == Phase.DOMAIN) throw new IllegalStateException("Unverified coordinate set");
        return (BitSet) active.clone();
    }

    Result prepare() {
        do {
            switch (phase) {
                case DOMAIN -> {
                    if (cursor < domains.length) {
                        budget.charge(1);
                        int id = cursor++;
                        if (upper[id] == null) {
                            finite = false;
                            active.set(id);
                            break;
                        }
                        var width = upper[id].subtract(lower[id]);
                        if (width.signum() < 0) return Result.IMPOSSIBLE;
                        if (width.signum() == 0) domains[id] = 1;
                        else {
                            active.set(id);
                            if (width.compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) >= 0) finite = false;
                            else {
                                domains[id] = width.intValue() + 1;
                                largest = Math.max(largest, domains[id]);
                            }
                        }
                        break;
                    }
                    cursor = 0;
                    phase = Phase.GRAPH;
                    if (!finite) return Result.UNAVAILABLE;
                    // Try a cut before scanning one coordinate wider than
                    // the graph. A single covering support rules out a split.
                    live = active.cardinality();
                    if (live > 2 && largest > (long) live + original.size()) phase = Phase.COVER;
                }
                case COVER -> {
                    if (covering == null) {
                        if (cursor == original.size()) {
                            phase = Phase.GRAPH;
                            return Result.TRY_INTERFACE;
                        }
                        budget.charge(1);
                        var row = original.get(cursor++);
                        if (row.terms().size() >= live) {
                            covering = row.terms().entrySet().iterator();
                            seen = 0;
                        }
                    } else if (covering.hasNext()) {
                        budget.charge(1);
                        var term = covering.next();
                        if (term.getValue().signum() != 0 && active.get(term.getKey())) seen++;
                    } else {
                        if (seen == live) phase = Phase.GRAPH;
                        covering = null;
                    }
                }
                case GRAPH -> {
                    if (primal == null && !allocate()) return Result.UNAVAILABLE;
                    if (!primal.step()) return Result.PENDING;
                    if (primal.refused) return Result.UNAVAILABLE;
                    if (primal.impossible) return Result.IMPOSSIBLE;
                    memory += primal.takeRowBytes();
                    phase = Phase.SCORE;
                    cursor = 0;
                }
                case SCORE -> {
                    if (scoring >= 0) score();
                    else {
                        int id = active.nextSetBit(cursor);
                        if (id < 0) phase = Phase.ELIMINATE;
                        else {
                            cursor = id + 1;
                            startScore(id);
                        }
                    }
                }
                case ELIMINATE -> {
                    if (scoring >= 0) score();
                    else if (filling != null && updated < filling.separator.length) fill();
                    else if (!order.isEmpty()) {
                        if (!eliminate()) return Result.UNAVAILABLE;
                    } else {
                        phase = Phase.ROWS;
                        cursor = 0;
                        filling = null;
                    }
                }
                case ROWS -> {
                    if (cursor < primal.shifted.size()) route();
                    else {
                        phase = Phase.LINKS;
                        cursor = 0;
                    }
                }
                case LINKS -> {
                    if (cursor == buckets.size()) {
                        releaseGraph();
                        budget.note("count_separator", "admitted; variables=" + buckets.size() +
                                "; width=" + maxSeparator + "; projected_states=" + states);
                        return Result.READY;
                    }
                    var bucket = buckets.get(cursor++);
                    if (bucket.separator.length != 0) buckets.get(earliest(bucket)).children.add(bucket);
                    else budget.operation(PlanningBudget.Operation.SCAN, 0);
                }
            }
        } while (!budget.yieldRequested());
        return Result.PENDING;
    }

    private boolean allocate() {
        int n = domains.length;
        long graphBytes = (8L * ((n + 63L) >>> 6) + 128L) * active.cardinality();
        long bytes = 512L + 96L * n + 144L * original.size() + graphBytes;
        if (!budget.tryReserveSpare(bytes)) return false;
        structure = graphBytes;
        memory += bytes;
        primal = new CountPrimalGraph(original, active, n, lower, budget);
        graph = primal.edges;
        costs = new long[n];
        rank = new int[n];
        order = new TreeSet<>(Comparator.<Integer>comparingLong(id -> costs[id]).thenComparingInt(id -> id));
        return true;
    }

    private void startScore(int id) {
        scoring = id;
        product = 1;
        neighbour = graph[id].nextSetBit(0);
    }

    private void score() {
        if (neighbour >= 0) {
            budget.charge(1);
            // Keys and page indices are signed Java array indices.
            if (product > Integer.MAX_VALUE / domains[neighbour]) product = 0;
            else {
                product *= domains[neighbour];
                neighbour = graph[scoring].nextSetBit(neighbour + 1);
                return;
            }
        }
        costs[scoring] = product == 0 ? Long.MAX_VALUE : (long) product * domains[scoring];
        budget.wordOperations(1, Integer.SIZE - Integer.numberOfLeadingZeros(order.size()));
        order.add(scoring);
        scoring = -1;
    }

    private boolean eliminate() {
        budget.charge(1);
        int best = order.pollFirst();
        long least = costs[best];
        if (least == Long.MAX_VALUE) return false;
        int tuples = (int) (least / domains[best]);
        // Every non-root tuple needs one retained int for reconstruction.
        if (tuples > 1 && (retainedValues += 4L * tuples) > budget.memoryLimitBytes()) return false;
        // Every live domain has at least two elements. Hence a representable
        // separator (and all lookups using it) has fewer than 31 indices.
        int[] separator = graph[best].stream().toArray();
        int block = (int) Math.ceil(Math.sqrt(tuples));
        long bytes = 256L + 8L * (1 + (tuples - 1) / block) + 32L * separator.length;
        if (!budget.tryReserveSpare(bytes)) return false;
        memory += bytes;
        maxSeparator = Math.max(maxSeparator, separator.length);
        states += Math.min(least, Long.MAX_VALUE - states);
        rank[best] = buckets.size();
        filling = new Bucket(best, separator, tuples, block);
        updated = 0;
        buckets.add(filling);
        return true;
    }

    private void fill() {
        int id = filling.separator[updated++];
        order.remove(id);
        int words = (graph[filling.variable].length() + 63) >>> 6;
        budget.wordOperations(1, Math.min(words, filling.separator.length));
        if (words <= filling.separator.length) graph[id].or(graph[filling.variable]);
        else for (int next : filling.separator) graph[id].set(next);
        graph[id].clear(id);
        graph[id].clear(filling.variable);
        startScore(id);
    }

    private void route() {
        var row = primal.shifted.get(cursor);
        if (terms == null) {
            terms = row.terms().keySet().iterator();
            first = Integer.MAX_VALUE;
        }
        budget.operation(PlanningBudget.Operation.SCAN, 0);
        first = Math.min(first, rank[terms.next()]);
        if (!terms.hasNext()) {
            buckets.get(first).rows.add(row);
            terms = null;
            cursor++;
        }
    }

    private int earliest(Bucket bucket) {
        budget.wordOperations(0, bucket.separator.length);
        int next = Integer.MAX_VALUE;
        for (int id : bucket.separator) next = Math.min(next, rank[id]);
        return next;
    }

    private void releaseGraph() {
        graph = null;
        rank = null;
        order = null;
        costs = null;
        filling = null;
        terms = null;
        covering = null;
        if (primal != null) primal.close();
        primal = null;
        budget.release(structure);
        memory -= structure;
        structure = 0;
    }

    @Override public void close() {
        releaseGraph();
        buckets.clear();
        budget.release(memory);
        memory = 0;
    }
}
