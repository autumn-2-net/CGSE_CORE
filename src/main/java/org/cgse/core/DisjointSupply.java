// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Positive-only stock allocation. If every supplier consumes d exclusive
 * keys, and the k batches need all k*d keys, its physical choices form an
 * exact cover. Branch on the least supported free key and remove intersecting
 * recipes by word. An unsuccessful projection says nothing about the order:
 * a different supplier, upstream production or returns could still fund it.
 */
final class DisjointSupply<K> implements AutoCloseable {
    private final List<GraphRecipe<K>> sources;
    private final Map<K, Long> stock;
    private final K target;
    private final long output;
    private final PlanningBudget budget;
    private final int batches, arity, columns, words;
    private final int[] keys;
    private final long[] support;
    private final List<Lane> lanes = new ArrayList<>();
    private final long until, visitCost;
    private Map<K, Integer> ids = new HashMap<>();
    private Iterator<Map.Entry<K, Long>> inputs;
    private int loaded, entry;
    private long memory;
    private CompletableFuture<?> wave;
    private PlanningScheduler.Slice owner;
    private final AtomicReference<int[]> witness = new AtomicReference<>();

    static <K> DisjointSupply<K> begin(List<GraphRecipe<K>> sources, K target, long amount,
                                        Map<K, Long> stock, PlanningBudget budget) {
        if (sources.size() < 2 || amount < 2) return null;
        var first = sources.get(0);
        int arity = first.inputs().size();
        long output = first.executionOutputs().getOrDefault(target, 0L);
        if (arity < 2 || output <= 0 || output >= amount || first.executionOutputs().size() != 1 ||
                first.hasInputReturns() || !first.configurationInputs().isEmpty()) return null;
        long batches = (amount - 1) / output + 1;
        if (batches > sources.size()) return null;
        long entries = (long) arity * sources.size(), columns = arity * batches;
        int words = ((sources.size() - 1) >>> 6) + 1;
        long room = budget.remainingWork() / 8;
        if (entries > Integer.MAX_VALUE || columns * words > Integer.MAX_VALUE) return null;
        // A root pivot scans the column masks. A near-empty local grant
        // must not turn just this first scan into a request-wide cutoff.
        if (room < entries + sources.size() + pivotCost(columns, words, arity)) return null;
        long bytes = 1024 + entries * 4 + columns * (160 + 8L * words) + batches * 16;
        if (!budget.tryReserveSpare(bytes)) return null;
        return new DisjointSupply<>(sources, target, output, stock, budget, (int) batches, arity, words, bytes, room);
    }

    private DisjointSupply(List<GraphRecipe<K>> sources, K target, long output,
                           Map<K, Long> stock, PlanningBudget budget, int batches, int arity,
                           int words, long bytes, long room) {
        this.sources = sources;
        this.target = target;
        this.output = output;
        this.stock = stock;
        this.budget = budget;
        this.batches = batches;
        this.arity = arity;
        this.words = words;
        memory = bytes;
        until = budget.searchWork() + room;
        columns = batches * arity;
        visitCost = pivotCost(columns, words, arity);
        keys = new int[sources.size() * arity];
        support = new long[columns * words];
    }

    private static long pivotCost(long columns, int words, int arity) {
        // Worst-case scan, next-row lookup, row copy and conflict masks.
        long scans = columns * (words + 1L) + (arity + 2L) * words + arity;
        return (scans * PlanningBudget.Operation.SCAN.ticks + PlanningBudget.WORK_SCALE - 1) / PlanningBudget.WORK_SCALE;
    }

    private boolean load() {
        for (int i = 0; i < 64 && loaded < sources.size(); i++) {
            budget.check();
            if (inputs == null) {
                var recipe = sources.get(loaded);
                if (recipe.inputs().size() != arity || recipe.executionOutputs().size() != 1 ||
                        recipe.executionOutputs().getOrDefault(target, 0L) != output ||
                        recipe.hasInputReturns() || !recipe.configurationInputs().isEmpty()) return false;
                inputs = recipe.inputs().entrySet().iterator();
            } else {
                var input = inputs.next();
                long have = stock.getOrDefault(input.getKey(), 0L), cost = input.getValue();
                if (have < cost || have - cost >= cost) return false;
                int column = ids.computeIfAbsent(input.getKey(), ignored -> ids.size());
                if (column >= columns) return false;
                keys[entry++] = column;
                support[column * words + (loaded >>> 6)] |= 1L << loaded;
                if (!inputs.hasNext()) { loaded++; inputs = null; }
            }
        }
        if (loaded == sources.size()) {
            if (ids.size() != columns) return false;
            ids = null;
            memory -= columns * 160L;
            budget.release(columns * 160L);
        }
        return true;
    }

    // Share immutable masks. Lanes partition the first column's alternatives;
    // their reversible stacks never cross worker boundaries within a wave.
    private final class Lane {
        final long[] rows = new long[(batches + 1) * words];
        final boolean[] used = new boolean[columns];
        final int[] choice = new int[batches], column = new int[batches], cursor = new int[batches];
        int depth;

        Lane() {
            Arrays.fill(rows, 0, words, -1L);
            Arrays.fill(column, -1);
        }

        int select() {
            int min = Integer.MAX_VALUE, best = -1;
            int probes = 0;
            for (int i = 0; i < columns; i++) {
                if (++probes == 64) {
                    budget.operations(PlanningBudget.Operation.SCAN, 64, probes);
                    probes = 0;
                }
                if (used[i]) continue;
                int count = 0, j = 0;
                for (; j < words && count < min; j++) {
                    count += Long.bitCount(rows[depth * words + j] & support[i * words + j]);
                    if (++probes == 64) {
                        budget.operations(PlanningBudget.Operation.SCAN, 64, probes);
                        probes = 0;
                    }
                }
                if (count < min) {
                    best = i;
                    if (count <= 1) break;
                    min = count;
                }
            }
            if (probes > 0) budget.operations(PlanningBudget.Operation.SCAN, 64, probes);
            return best;
        }

        int next(int key, int from) {
            for (int j = from >>> 6; j < words; j++) {
                budget.operation(PlanningBudget.Operation.SCAN, 64);
                long mask = rows[depth * words + j] & support[key * words + j];
                if (j == (from >>> 6)) mask &= -1L << from;
                if (mask != 0) return (j << 6) + Long.numberOfTrailingZeros(mask);
            }
            return -1;
        }

        void visit() {
            if (column[depth] < 0) {
                column[depth] = select();
                cursor[depth] = 0;
            }
            int row = next(column[depth], cursor[depth]);
            if (row < 0) {
                if (--depth >= 0) {
                    budget.operations(PlanningBudget.Operation.SCAN, 64, arity);
                    int first = choice[depth] * arity;
                    for (int i = first; i < first + arity; i++) used[keys[i]] = false;
                }
                return;
            }
            cursor[depth] = row + 1;
            choice[depth] = row;
            if (depth + 1 == batches) {
                witness.compareAndSet(null, choice);
                return;
            }
            int dest = (depth + 1) * words;
            budget.operations(PlanningBudget.Operation.SCAN, 64, words);
            System.arraycopy(rows, dest - words, rows, dest, words);
            int first = row * arity;
            for (int i = first; i < first + arity; i++) {
                int key = keys[i];
                used[key] = true;
                budget.operations(PlanningBudget.Operation.SCAN, 64, words);
                for (int j = 0; j < words; j++) rows[dest + j] &= ~support[key * words + j];
            }
            column[++depth] = -1;
        }

        boolean run(long grant) {
            long mark = budget.threadTicks();
            do {
                if (witness.get() != null) return true;
                visit();
                long paid = budget.workSince(mark);
                if (paid >= 4096 || paid + visitCost > grant) break;
            } while (depth >= 0);
            return depth < 0;
        }
    }

    private void split(int parallelism) {
        long bytes = 1024L + columns + batches * 12L + (batches + 1L) * words * 8;
        if (!budget.tryReserveSpare(bytes)) return;
        memory += bytes;
        var first = new Lane();
        lanes.add(first);
        if (until - budget.searchWork() < 2 * visitCost + sources.size()) return;
        int key = first.select();
        first.column[0] = key;
        budget.operations(PlanningBudget.Operation.SCAN, 64, words);
        int alternatives = 0;
        for (int j = 0; j < words; j++) alternatives += Long.bitCount(support[key * words + j]);
        long remaining = until - budget.searchWork() - alternatives;
        // Give the complementary branch a turn even on a single worker.
        // A deep first choice must not monopolize the whole attempt.
        parallelism = (int) Math.min(Math.max(2, parallelism), remaining / (visitCost + words));
        if (alternatives <= 1 || parallelism <= 1) return;
        while (lanes.size() < Math.min(alternatives, parallelism) && budget.tryReserveSpare(bytes)) {
            memory += bytes;
            lanes.add(new Lane());
        }
        // Remove only competing choices of this root key. Non-incident
        // rows can be used below any of the children.
        int position = 0;
        for (var lane : lanes) lane.column[0] = key;
        budget.operations(PlanningBudget.Operation.SCAN, 64, alternatives);
        for (int j = 0; j < words; j++) {
            budget.operations(PlanningBudget.Operation.SCAN, 64, lanes.size());
            long options = support[key * words + j];
            for (var lane : lanes) lane.rows[j] &= ~options;
            while (options != 0) {
                long bit = Long.lowestOneBit(options);
                lanes.get(position++ % lanes.size()).rows[j] |= bit;
                options ^= bit;
            }
        }
    }

    boolean step(PlanningScheduler.Slice slice) {
        if (ids != null) {
            if (!load()) return true;
            if (ids != null) return false;
        }
        if (wave != null) {
            if (!wave.isDone()) return false;
            wave.join();
            wave = null;
            owner = null;
            lanes.removeIf(lane -> lane.depth < 0);
        } else if (lanes.isEmpty()) split(slice == null ? 1 : slice.parallelism());
        long room = until - budget.searchWork();
        if (lanes.isEmpty() || witness.get() != null || room < visitCost) return true;
        long grant = room / lanes.size();
        if (slice != null && lanes.size() > 1 && lanes.size() <= slice.parallelism() && grant >= visitCost) {
            var tasks = new ArrayList<Supplier<Boolean>>(lanes.size());
            for (var lane : lanes) tasks.add(() -> lane.run(grant));
            owner = slice;
            wave = slice.fork(PlanningBudget.Phase.SOLVE, tasks);
        } else {
            var lane = lanes.remove(0);
            if (!lane.run(Math.max(visitCost, grant))) lanes.add(lane);
        }
        return wave == null && (witness.get() != null || lanes.isEmpty());
    }

    CompletableFuture<?> waitingFor() {
        return wave == null ? null : wave.thenApply(ignored -> null);
    }

    List<GraphRecipe<K>> selection() {
        var solution = witness.get();
        if (solution == null) return List.of();
        var result = new ArrayList<GraphRecipe<K>>(batches);
        for (int row : solution) {
            budget.check();
            result.add(sources.get(row));
        }
        return result;
    }

    @Override public void close() {
        long bytes = memory;
        memory = 0;
        if (bytes != 0 && wave != null) owner.releaseAfter(wave, () -> budget.release(bytes));
        else budget.release(bytes);
    }
}
