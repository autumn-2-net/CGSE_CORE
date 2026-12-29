// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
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
    private static final int QUANTUM = 4096;
    private final List<GraphRecipe<K>> sources;
    private final Map<K, Long> stock;
    private final K target;
    private final long output;
    private final PlanningBudget budget;
    private final int batches, arity, columns, words;
    private final int[] keys;
    private final long[] support;
    private final List<Lane> lanes = new ArrayList<>();
    private final List<Lane> idle = new ArrayList<>();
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

    // Each worker owns its reversible stack until the whole wave drains.
    private final class Lane {
        final long[] rows = new long[(batches + 1) * words];
        final boolean[] used = new boolean[columns];
        final int[] choice = new int[batches], column = new int[batches], cursor = new int[batches];
        int depth, floor, frontier, deepest;
        long invested;

        Lane() {
            Arrays.fill(rows, 0, words, -1L);
            column[0] = -1;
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
                    if (count <= 1) {
                        // No sibling can be donated at this forced pivot.
                        if (frontier == depth) frontier++;
                        break;
                    }
                    min = count;
                }
            }
            if (probes > 0) budget.operations(PlanningBudget.Operation.SCAN, 64, probes);
            return best;
        }

        int next(int level, int key, int from) {
            for (int j = from >>> 6; j < words; j++) {
                budget.operation(PlanningBudget.Operation.SCAN, 64);
                long mask = rows[level * words + j] & support[key * words + j];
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
            int row = next(depth, column[depth], cursor[depth]);
            if (row < 0) {
                if (depth == floor) depth = -1;
                else {
                    depth--;
                    frontier = Math.min(frontier, depth);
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
            deepest = Math.max(deepest, depth);
        }

        // A cursor partitions the pivot rows into a visited prefix and an
        // untouched suffix. The donor keeps its current subtree. A receiver
        // owns the entire suffix at this level, never the parent's siblings.
        void share() {
            while (frontier < depth) {
                int at = frontier;
                int row = next(at, column[at], cursor[at]);
                if (row < 0) {
                    frontier++;
                    continue;
                }
                // Preserve continuity when the share of work already spent
                // exceeds the fraction of this prefix still open in the last
                // wave. The last batch needs only an existence check. Keep
                // at least one open decision even after a failed leaf.
                long remaining = (until - budget.searchWork()) / lanes.size();
                int open = Math.max(1, batches - 1 - deepest);
                if ((double) invested * (deepest - at) >= (double) remaining * open) return;
                var receiver = workspace();
                if (receiver == null) return;
                // A single row mask suffices. Recreate the prefix marking
                // from chosen rows instead of copying ancestor search frames.
                budget.operations(PlanningBudget.Operation.SCAN, 64, words);
                budget.operations(PlanningBudget.Operation.SCAN, 64, columns);
                budget.operations(PlanningBudget.Operation.SCAN, 64, at);
                budget.operations(PlanningBudget.Operation.SCAN, 64, at * arity);
                System.arraycopy(rows, at * words, receiver.rows, at * words, words);
                System.arraycopy(choice, 0, receiver.choice, 0, at);
                Arrays.fill(receiver.used, false);
                for (int i = 0; i < at; i++) {
                    int first = choice[i] * arity;
                    for (int j = first; j < first + arity; j++) receiver.used[keys[j]] = true;
                }
                receiver.depth = receiver.floor = receiver.frontier = at;
                receiver.invested = 0;
                receiver.column[at] = column[at];
                receiver.cursor[at] = row;
                cursor[at] = sources.size();
                frontier++;
                lanes.add(receiver);
                return;
            }
        }

        long descent(long grant) {
            return Math.min(grant, visitCost * (batches - floor));
        }

        boolean run(long grant) {
            deepest = depth;
            long mark = budget.threadTicks();
            long paid;
            do {
                if (witness.get() != null) return true;
                visit();
                paid = budget.workSince(mark);
                if (paid >= QUANTUM || paid + visitCost > grant) break;
            } while (depth >= 0);
            invested += paid;
            return depth < 0;
        }
    }

    private Lane workspace() {
        if (!idle.isEmpty()) return idle.remove(idle.size() - 1);
        long bytes = 1024L + columns + batches * 12L + (batches + 1L) * words * 8;
        if (!budget.tryReserveSpare(bytes)) return null;
        memory += bytes;
        return new Lane();
    }

    private void split(int parallelism) {
        var first = workspace();
        if (first == null) return;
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
        while (lanes.size() < Math.min(alternatives, parallelism)) {
            var next = workspace();
            if (next == null) break;
            lanes.add(next);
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

    private void rebalance(int width) {
        long copy = PlanningBudget.units((2L * columns + words + batches) * PlanningBudget.Operation.SCAN.ticks);
        // Donate at most one sibling range per active stack after a drain.
        // Skip expansion if existing lanes can consume the remaining budget
        // in one wave. Allow one scan of the ancestor masks (at most one
        // pivot scan), a prefix copy and at least one visit by the receiver.
        for (int i = 0, donors = lanes.size(); i < donors && lanes.size() < width; i++) {
            var donor = lanes.get(i);
            if (donor.frontier >= donor.depth) continue;
            if (until - budget.searchWork() < lanes.size() * (QUANTUM + visitCost) + 2 * visitCost + copy) return;
            donor.share();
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
            for (int i = lanes.size() - 1; i >= 0; i--)
                if (lanes.get(i).depth < 0) idle.add(lanes.remove(i));
        } else if (lanes.isEmpty()) split(slice == null ? 1 : slice.parallelism());
        int active = lanes.size();
        if (slice != null && slice.parallelism() > active && witness.get() == null)
            rebalance(slice.parallelism());
        long room = until - budget.searchWork();
        if (lanes.isEmpty() || witness.get() != null || room < visitCost) return true;
        long grant = room / lanes.size();
        if (slice != null && lanes.size() > 1 && lanes.size() <= slice.parallelism() && grant >= visitCost) {
            var tasks = new ArrayList<Supplier<Boolean>>(lanes.size());
            for (var lane : lanes) {
                // Give a new range one descent's upper bound before sharing
                // whole quanta. Keep its stack if this first probe stalls.
                long local = tasks.size() < active ? grant : lane.descent(grant);
                tasks.add(() -> lane.run(local));
            }
            // Start the new, short probes first. An incumbent lane can use
            // a full quantum before the queue gets another chance to run.
            if (active < lanes.size()) Collections.rotate(tasks, -active);
            owner = slice;
            wave = slice.fork(PlanningBudget.Phase.SOLVE, tasks);
        } else {
            var lane = lanes.remove(0);
            // A forced root can hide a split below it. Once the first
            // descent has had a chance, let idle workers take its siblings.
            if (slice != null && slice.parallelism() > 1 && lane.invested == 0)
                grant = lane.descent(grant);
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
