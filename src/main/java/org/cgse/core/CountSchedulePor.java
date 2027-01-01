// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import org.cgse.core.CountSchedule.Result;

import java.math.BigInteger;
import java.util.*;

/**
 * Exhaustive partial-order reduction on one immutable multiset. A change
 * of direction reuses the incidence components, never the visited labels.
 * The order scan lends its marking workspace exclusively for this search.
 */
final class CountSchedulePor<K> implements AutoCloseable {

    private final CountScheduleInput<K> model;
    private final BigInteger[] original;
    private final List<SequenceSummary<K>> summaries;
    private final Map<K, BigInteger> initialHeld, held;
    private final PlanningBudget budget;
    private final int[] components;
    private final int independentComponents;
    private Deque<State> pending;
    private Map<List<BigInteger>, List<BitSet>> seen;
    private PartialOrder<K> partialOrder;
    private long labels, orderedAway, memory, labelMemory;
    private boolean labelRefused, preferEnabled, reordered, reverseExact;
    private State exactMarking;
    private Expansion expanding;
    private List<SequenceSummary<K>> exactActions;
    private Result result;
    private PlanStep witness;

    static long labelBytes(int width) { return 160L + 48L * width; }

    static <K> CountSchedulePor<K> open(CountScheduleInput<K> model, BigInteger[] counts,
                                        List<SequenceSummary<K>> summaries, Map<K, BigInteger> initialHeld,
                                        Map<K, BigInteger> held, PlanningBudget budget) {
        long bytes = 4096L + 64L * counts.length;
        if (!budget.tryReserve(bytes)) return null;
        try {
            return new CountSchedulePor<>(model, counts, summaries, initialHeld, held, budget, bytes);
        } catch (RuntimeException | Error failure) {
            budget.release(bytes);
            throw failure;
        }
    }

    private CountSchedulePor(CountScheduleInput<K> model, BigInteger[] counts, List<SequenceSummary<K>> summaries,
                             Map<K, BigInteger> initialHeld, Map<K, BigInteger> held, PlanningBudget budget, long bytes) {
        this.model = model;
        this.original = counts;
        this.summaries = summaries;
        this.initialHeld = initialHeld;
        this.held = held;
        this.budget = budget;
        memory = bytes;
        components = independentComponents();
        BitSet activeComponents = new BitSet();
        for (int i = 0; i < original.length; i++) if (original[i].signum() > 0) {
            activeComponents.set(components[i]);
        }
        independentComponents = activeComponents.cardinality();
    }

    boolean started() { return partialOrder != null; }

    boolean reverse() { return reverseExact; }

    boolean start(boolean reverse, boolean prefer) {
        result = null;
        if (reverse) {
            if (!prepareReverse()) return finish(Result.UNKNOWN);
        } else {
            partialOrder = new PartialOrder<>(summaries, budget);
            exactActions = summaries;
            preferEnabled = prefer;
            if (!restartExact()) return finish(Result.UNKNOWN);
        }
        return false;
    }

    boolean step(boolean rejectedWitness) {
        try (var cache = budget.retained(partialOrder)) {
            return exactStep(rejectedWitness);
        }
    }

    Result result() { return result; }

    PlanStep witness() { return witness; }

    void rejectWitness() {
        if (result != Result.WITNESS) throw new IllegalStateException("No POR witness to reject");
        witness = null;
        result = null;
    }

    private boolean enabled(SequenceSummary<K> action) {
        for (var requirement : action.required().entrySet()) {
            K key = requirement.getKey();
            if (model.external.contains(key)) continue;
            budget.charge(1);
            if (held.getOrDefault(key, BigInteger.ZERO).compareTo(requirement.getValue()) < 0) return false;
        }
        return true;
    }

    private void apply(SequenceSummary<K> action, BigInteger copies) {
        for (var delta : action.delta().entrySet()) if (!model.external.contains(delta.getKey())) {
            budget.charge(1);
            K key = delta.getKey();
            held.put(key, ExactAmounts.addProduct(held.getOrDefault(key, BigInteger.ZERO), delta.getValue(), copies));
        }
    }

    private boolean exactStep(boolean rejectedWitness) {
        if (expanding != null) return expandState(rejectedWitness);
        if (pending.isEmpty()) return rejectedWitness ? finish(Result.UNKNOWN) : finish(Result.DEAD);
        State state = pending.removeLast();
        if (state.counts.stream().allMatch(value -> value.signum() == 0)) {
            var path = new ArrayList<PlanStep>();
            for (State current = state; current.parent != null; current = current.parent)
                path.add(new PlanStep.Batch(model.recipes.get(current.recipe).id(), 1));
            if (!reverseExact) Collections.reverse(path);
            witness = new PlanStep.Sequence(path);
            return finish(Result.WITNESS);
        }
        // A direct child differs by exactly one firing in the current
        // direction. Other paths restart from the unique initial marking.
        var previous = exactMarking;
        exactMarking = null;
        if (previous != null && state.parent == previous) {
            apply(exactActions.get(state.recipe), BigInteger.ONE);
        } else {
            held.clear();
            held.putAll(initialHeld);
            budget.operations(PlanningBudget.Operation.SCAN, 0, original.length);
            for (int i = 0; i < original.length; i++) {
                var count = reverseExact ? state.counts.get(i) : original[i].subtract(state.counts.get(i));
                if (count.signum() != 0) apply(summaries.get(i), count);
            }
            // Reverse execution starts at the exact final inventory. An
            // inverse of a pure debit could otherwise credit a negative
            // balance without ever testing that port as an input.
            if (reverseExact && state.parent == null) for (var port : held.entrySet()) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                if (port.getValue().signum() < 0 && !model.external.contains(port.getKey()))
                    return finish(Result.DEAD);
            }
        }
        exactMarking = state;
        expanding = new Expansion(state);
        return expandState(rejectedWitness);
    }

    private boolean expandState(boolean rejectedWitness) {
        if (!expanding.step()) return false;
        expanding = null;
        if (labelRefused || pending.isEmpty() && rejectedWitness) return finish(Result.UNKNOWN);
        return pending.isEmpty() && finish(Result.DEAD);
    }

    /** One marking owns its closure, ranking and sleeping alternatives
     * across turns. A suspended expansion is never an empty search queue. */
    private final class Expansion {
        final State state;
        final BitSet active = new BitSet(), available = new BitSet(), sleeping;
        final List<State> children = new ArrayList<>();
        final List<Integer> order = new ArrayList<>();
        PartialOrder<K>.Closure closure;
        int position, component = -1, scoring, next;
        long[] scores;
        boolean ready;

        Expansion(State state) {
            this.state = state;
            sleeping = (BitSet) state.sleeping.clone();
        }

        boolean step() {
            while (position < original.length) {
                int i = position++;
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                if (state.counts.get(i).signum() > 0) {
                    if (component < 0) component = components[i];
                    if (component != components[i]) orderedAway++;
                    else {
                        active.set(i);
                        if (enabled(exactActions.get(i))) available.set(i);
                    }
                }
                if (budget.yieldRequested()) return false;
            }
            if (!ready) {
                if (closure == null) closure = partialOrder.new Closure(active, available,
                        key -> held.getOrDefault(key, BigInteger.ZERO), model.external);
                BitSet persistent = closure.step();
                if (persistent == null) return false;
                closure = null;
                persistent.andNot(sleeping);
                orderedAway += available.cardinality() - persistent.cardinality();
                for (int i = persistent.nextSetBit(0); i >= 0; i = persistent.nextSetBit(i + 1)) order.add(i);
                if (preferEnabled && order.size() > 1) scores = new long[original.length];
                ready = true;
            }
            if (scores != null) {
                while (scoring < order.size()) {
                    int i = order.get(scoring++);
                    scores[i] = enabledScore(i, state.counts, active);
                    if (scoring > 1 && scores[i] > scores[order.get(scoring - 2)]) reordered = true;
                    if (budget.yieldRequested()) return false;
                }
                order.sort((a, b) -> {
                    budget.operation(PlanningBudget.Operation.SCAN, 0);
                    return Long.compare(scores[b], scores[a]);
                });
                scores = null;
            }
            while (next < order.size()) {
                int i = order.get(next++);
                var counts = new ArrayList<>(state.counts);
                counts.set(i, counts.get(i).subtract(BigInteger.ONE));
                var frozen = List.copyOf(counts);
                BitSet childSleep = partialOrder.after(sleeping, i);
                sleeping.set(i);
                if (remember(frozen, childSleep)) children.add(new State(frozen, childSleep, state, i));
                if (labelRefused) return true;
                if (budget.yieldRequested() && next < order.size()) return false;
            }
            for (int i = children.size() - 1; i >= 0; i--) pending.addLast(children.get(i));
            return true;
        }
    }

    /** Prefer firings that keep the remaining startup requirements funded. No order is excluded. */
    private long enabledScore(int action, List<BigInteger> counts, BitSet active) {
        long score = 0;
        for (int other = active.nextSetBit(0); other >= 0; other = active.nextSetBit(other + 1)) {
            if (other == action && counts.get(other).equals(BigInteger.ONE)) continue;
            int support = 1024;
            for (var input : exactActions.get(other).required().entrySet()) {
                budget.charge(1);
                if (model.external.contains(input.getKey())) continue;
                BigInteger amount = held.getOrDefault(input.getKey(), BigInteger.ZERO).add(exactActions.get(action).delta(input.getKey()));
                if (amount.compareTo(input.getValue()) < 0)
                    support = Math.min(support, amount.max(BigInteger.ZERO).multiply(BigInteger.valueOf(1024)).divide(input.getValue()).intValue());
            }
            score += support;
        }
        return score;
    }

    private boolean remember(List<BigInteger> counts, BitSet sleeping) {
        List<BitSet> previous = seen.get(counts);
        if (previous != null && previous.stream().anyMatch(old -> PartialOrder.subset(old, sleeping))) return false;
        long bytes = labelBytes(original.length);
        if (!budget.tryReserve(bytes)) {
            labelRefused = true;
            return false;
        }
        memory += bytes;
        labelMemory += bytes;
        labels++;
        // A marking reached with MORE sleeping actions must not suppress a
        // later arrival that can explore additional orders.
        if (previous == null) seen.put(counts, previous = new ArrayList<>());
        previous.removeIf(old -> PartialOrder.subset(sleeping, old));
        previous.add((BitSet) sleeping.clone());
        return true;
    }

    private record State(List<BigInteger> counts, BitSet sleeping, State parent, int recipe) {}

    private int[] independentComponents() {
        int[] root = new int[original.length];
        for (int i = 0; i < root.length; i++) root[i] = i;
        Map<K, Integer> touched = new HashMap<>();
        for (int i = 0; i < original.length; i++) if (original[i].signum() > 0) {
            Set<K> keys = new HashSet<>(model.recipes.get(i).inputs().keySet());
            keys.addAll(model.recipes.get(i).outputs().keySet());
            for (K key : keys) {
                budget.charge(1);
                Integer other = touched.putIfAbsent(key, i);
                if (other != null) {
                    int a = component(root, i), b = component(root, other);
                    root[Math.max(a, b)] = Math.min(a, b);
                }
            }
        }
        for (int i = 0; i < root.length; i++) root[i] = component(root, i);
        return root;
    }

    private static int component(int[] root, int id) {
        while (root[id] != id) {
            root[id] = root[root[id]];
            id = root[id];
        }
        return id;
    }

    private boolean finish(Result value) {
        if (labelRefused && preferEnabled && reordered && !reverseExact) {
            // A refused label is a local memory failure. Retry with a fresh
            // sleep set under the unchanged request account.
            budget.note("count_schedule_order", "preferred_cutoff; labels=" + labels + "; original_order_retained");
            preferEnabled = false;
            if (restartExact()) return false;
        }
        budget.note("count_schedule_por", "components=" + independentComponents +
                "; states=" + (seen == null ? 0 : seen.size()) + "; sleep_labels=" + labels +
                "; independent_interleavings_skipped=" + orderedAway + "; reverse=" + reverseExact + "; result=" + value);
        result = value;
        if (value == Result.UNKNOWN) retireDirection();
        return true;
    }

    private void clearLabels() {
        expanding = null;
        exactMarking = null;
        pending = null;
        seen = null;
        budget.release(labelMemory);
        memory -= labelMemory;
        labelMemory = 0;
        labels = 0;
        labelRefused = false;
    }

    private boolean restartExact() {
        clearLabels();
        pending = new ArrayDeque<>();
        seen = new HashMap<>();
        List<BigInteger> counts = List.copyOf(Arrays.asList(original));
        if (!remember(counts, new BitSet())) return false;
        pending.add(new State(counts, new BitSet(), null, -1));
        return true;
    }

    private boolean prepareReverse() {
        long incidences = summaries.stream().mapToLong(summary -> summary.required().size() + summary.delta().size()).sum();
        if (incidences > (Long.MAX_VALUE - 1024L) / 384L) return false;
        long bytes = 1024L + 384L * incidences;
        if (!budget.tryReserve(bytes)) return false;
        memory += bytes;
        var actions = new ArrayList<SequenceSummary<K>>();
        for (var summary : summaries) {
            Map<K, BigInteger> need = new LinkedHashMap<>(), delta = new LinkedHashMap<>(), peak = new LinkedHashMap<>();
            for (K key : summary.keys()) {
                budget.charge(1);
                BigInteger change = summary.delta(key).negate();
                BigInteger required = summary.required(key).add(summary.delta(key));
                if (required.signum() > 0) need.put(key, required);
                delta.put(key, change);
                peak.put(key, change.max(BigInteger.ZERO));
            }
            actions.add(new SequenceSummary<>(need, delta, peak));
        }
        exactActions = actions;
        reverseExact = preferEnabled = true;
        partialOrder = new PartialOrder<>(actions, budget);
        budget.note("count_schedule_order", "reverse_fixed_multiset; original_prefix_verification_required");
        return restartExact();
    }

    private void retireDirection() {
        clearLabels();
        if (partialOrder != null) partialOrder.close();
        partialOrder = null;
        exactActions = null;
        orderedAway = 0;
    }

    @Override public void close() {
        retireDirection();
        witness = null;
        budget.release(memory);
        memory = 0;
    }
}
