// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Repeat funded chains without expanding their primitive count vector. Witness only. */
final class CountChainSchedule<K> implements AutoCloseable {
    private record Call<K>(List<Integer> word, SequenceSummary<K> summary, long bytes) {}
    private final BitSet reached = new BitSet();
    private final CountScheduleInput<K> model;
    private final PlanningBudget budget;
    private final BigInteger[] remaining;
    private final boolean entriesOnly;
    private final Set<K> produced = new HashSet<>(), entries = new HashSet<>();
    private final Map<K, BigInteger> held = new HashMap<>();
    private final Map<K, List<Integer>> consumers = new HashMap<>();
    private final List<SequenceSummary<K>> primitive;
    private final Deque<Call<K>> pending = new ArrayDeque<>();
    private final List<Call<K>> calls = new ArrayList<>();
    private final Set<K> returned = new HashSet<>();
    private final List<PlanStep> program = new ArrayList<>();
    private long memory, programBytes;
    private int phase, cursor, unfinished, indexed;
    private boolean complete, progress;
    private PlanStep witness;

    CountChainSchedule(CountScheduleInput<K> model, BigInteger[] counts, PlanningBudget budget) {
        this(model, counts, null, budget);
    }

    CountChainSchedule(CountScheduleInput<K> model, BigInteger[] counts,
                       List<SequenceSummary<K>> summaries, PlanningBudget budget) {
        this(model, counts, summaries, budget, false);
    }

    /** A separate candidate may enter a route using its already stocked intermediates. */
    static <K> CountChainSchedule<K> entries(CountScheduleInput<K> model, PlanningBudget budget) {
        BigInteger total = BigInteger.ZERO;
        for (K key : model.keys) {
            budget.charge(1);
            total = total.add(PlanningInventory.exactAmount(model.stock, key));
        }
        BigInteger[] counts = new BigInteger[model.recipes.size()];
        Arrays.fill(counts, total);
        return new CountChainSchedule<>(model, counts, null, budget, true);
    }

    private CountChainSchedule(CountScheduleInput<K> model, BigInteger[] counts, List<SequenceSummary<K>> summaries,
                               PlanningBudget budget, boolean entriesOnly) {
        this.model = model;
        this.budget = budget;
        this.entriesOnly = entriesOnly;
        primitive = summaries == null ? new ArrayList<>() : summaries;
        remaining = counts.clone();
        if (!CountSchedule.Strategy.CHAIN.enabled(budget) || model.batchSensitive(counts) ||
                Arrays.stream(counts).anyMatch(n -> n.signum() < 0)) {
            complete = true;
            return;
        }
        long ports = 0;
        for (int i = 0; i < counts.length; i++) if (counts[i].signum() > 0) {
            var recipe = model.recipes.get(i);
            ports += recipe.inputs().size() + (long) recipe.outputs().size();
        }
        // The owner supplies the immutable per-port arithmetic for a
        // fixed order. Only the local stock and route index are new.
        if (!reserve(2048L + 192L * counts.length + (summaries == null ? 640L : 320L) * ports)) return;
        try {
            for (int i = 0; i < counts.length; i++) {
                budget.charge(1);
                var r = model.recipes.get(i);
                if (summaries == null)
                    primitive.add(counts[i].signum() > 0 ? SequenceSummary.recipe(r) : SequenceSummary.empty());
                if (counts[i].signum() <= 0) continue;
                unfinished++;
                for (K key : r.inputs().keySet()) {
                    budget.charge(1);
                    consumers.computeIfAbsent(key, unused -> new ArrayList<>()).add(i);
                    held.put(key, PlanningInventory.exactAmount(model.stock, key));
                }
                // Stock of a coproduct can fund a later chain even if it is
                // absent from the backward model's constrained resource list.
                for (K key : r.outputs().keySet()) {
                    budget.charge(1);
                    held.put(key, PlanningInventory.exactAmount(model.stock, key));
                    produced.add(key);
                    if (r.outputs().size() == 1 && model.goal(key).signum() == 0 && !model.external.contains(key) &&
                            model.stock.getOrDefault(key, 0L) > 0) entries.add(key);
                }
            }
            if (entriesOnly && entries.isEmpty()) complete = true;
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    boolean step() {
        if (complete) return true;
        budget.charge(1);
        if (phase == 0) discover();
        else schedule();
        return complete;
    }

    private void discover() {
        if (pending.isEmpty() && cursor < remaining.length) {
            int id = cursor++;
            if (remaining[id].signum() == 0) return;
            if (!entriesOnly) for (var e : primitive.get(id).required().entrySet()) {
                budget.charge(1);
                if (!model.external.contains(e.getKey()) && held.getOrDefault(e.getKey(), BigInteger.ZERO).compareTo(e.getValue()) < 0)
                    return;
            }
            if (reserve(256)) {
                // This is a positive-only proposal. Share a breadth-first prefix
                // for each endpoint within one root instead of materializing all
                // paths through reconverging branches. Primitive calls stay live.
                reached.clear();
                reached.set(id);
                pending.add(new Call<>(List.of(id), primitive.get(id), 256));
            }
            return;
        }
        if (pending.isEmpty()) {
            for (var call : calls) for (K key : call.summary.required().keySet()) {
                budget.charge(1);
                if (!model.external.contains(key) && call.summary.required(key).signum() > 0 &&
                        call.summary.delta(key).signum() >= 0) returned.add(key);
            }
            // Primitive suffixes release stocked intermediate seeds too. Keep
            // their real identities and multiplicities alongside complete calls.
            for (int i = 0; i < remaining.length; i++) if (remaining[i].signum() > 0) {
                budget.charge(1);
                calls.add(new Call<>(List.of(i), primitive.get(i), 0));
            }
            calls.sort(Comparator.<Call<K>>comparingInt(this::priority).reversed()
                    .thenComparingInt(c -> -c.word.size()));
            phase = 1;
            indexed = unfinished;
            cursor = 0;
            return;
        }
        var call = pending.removeFirst();
        var last = model.recipes.get(call.word.get(call.word.size() - 1));
        boolean extended = false;
        if (last.outputs().size() == 1) {
            var port = last.outputs().entrySet().iterator().next();
            var next = consumers.getOrDefault(port.getKey(), List.of());
            for (int id : next) {
                budget.charge(1);
                var recipe = model.recipes.get(id);
                // Equal port rates need no speculative throughput rounding.
                // Omitted unequal-rate or cyclic words leave all old searches.
                if (remaining[id].signum() == 0 || reached.get(id) || recipe.inputs().get(port.getKey()).longValue() != port.getValue()) continue;
                long keys = call.summary.keys().size() + (long) primitive.get(id).keys().size();
                long bytes = 512L + 320L * keys + 32L * call.word.size();
                if (!reserve(bytes)) return;
                budget.charge(keys + call.word.size());
                var word = new ArrayList<>(call.word);
                word.add(id);
                reached.set(id);
                pending.addLast(new Call<>(List.copyOf(word), call.summary.then(primitive.get(id)), bytes));
                extended = true;
            }
        }
        if (!extended && call.word.size() > 1) calls.add(call);
        else {
            budget.release(call.bytes);
            memory -= call.bytes;
        }
    }

    private int priority(Call<K> call) {
        if (returned.isEmpty()) return 0;
        boolean preserves = false;
        for (K key : call.summary.keys()) {
            budget.charge(1);
            if (!returned.contains(key)) continue;
            if (call.summary.delta(key).signum() > 0) return 2;
            if (call.summary.required(key).signum() > 0 && call.summary.delta(key).signum() == 0) preserves = true;
        }
        return preserves ? 1 : 0;
    }

    private boolean drainsReturn(Call<K> call) {
        if (returned.isEmpty()) return false;
        for (var e : call.summary.delta().entrySet()) {
            budget.charge(1);
            if (e.getValue().signum() < 0 && returned.contains(e.getKey())) return true;
        }
        return false;
    }

    private void schedule() {
        // A compressed call can retire the first route chosen for a shared
        // endpoint. Rebuild on the strictly smaller support before falling
        // back to primitive firings of another equally compressible route.
        if (!entriesOnly && unfinished < indexed && (cursor == calls.size() ||
                calls.get(cursor).word.size() == 1 || drainsReturn(calls.get(cursor)))) {
            long bytes = 0;
            for (var old : calls) bytes += old.bytes;
            budget.release(bytes);
            memory -= bytes;
            calls.clear();
            returned.clear();
            cursor = phase = 0;
            progress = false;
            return;
        }
        if (cursor == calls.size()) {
            if (!progress) complete = true;
            else { cursor = 0; progress = false; }
            if (entriesOnly && complete && !program.isEmpty()) witness = new PlanStep.Sequence(program);
            return;
        }
        var call = calls.get(cursor++);
        if (entriesOnly) {
            // Only release stocked private phases. Starting a new raw-fed call
            // or spending an existing catalyst remains the main solver's job.
            boolean consumesEntry = false;
            for (K key : call.summary.required().keySet()) if (call.summary.required(key).signum() > 0) {
                budget.charge(1);
                if (entries.contains(key) && call.summary.delta(key).signum() < 0) consumesEntry = true;
                else if (produced.contains(key) && !model.external.contains(key)) return;
            }
            if (!consumesEntry || priority(call) != 2) return;
        }
        BigInteger copies = null;
        // Discovery never repeats a primitive inside one word.
        for (int id : call.word) {
            budget.charge(1);
            copies = copies == null ? remaining[id] : copies.min(remaining[id]);
        }
        if (copies == null || copies.signum() == 0) return;
        for (K key : call.summary.keys()) if (!model.external.contains(key)) {
            budget.charge(1);
            BigInteger available = held.getOrDefault(key, BigInteger.ZERO), need = call.summary.required(key);
            if (available.compareTo(need) < 0) return;
            BigInteger delta = call.summary.delta(key);
            if (delta.signum() < 0) copies = copies.min(available.subtract(need).divide(delta.negate()).add(BigInteger.ONE));
        }
        long bytes = 256L + 96L * call.word.size() + 16L * copies.bitLength();
        if (!reserve(bytes)) return;
        programBytes += bytes;
        var steps = new ArrayList<PlanStep>(call.word.size());
        for (int id : call.word) {
            budget.charge(1);
            steps.add(new PlanStep.Batch(model.recipes.get(id).id(), 1));
            remaining[id] = remaining[id].subtract(copies);
            if (remaining[id].signum() == 0) unfinished--;
        }
        for (var e : call.summary.delta().entrySet()) if (!model.external.contains(e.getKey())) {
            budget.charge(1);
            held.merge(e.getKey(), e.getValue().multiply(copies), BigInteger::add);
        }
        program.add(PlanStep.repeat(steps.size() == 1 ? steps.get(0) : new PlanStep.Sequence(steps), copies));
        progress = true;
        // Each word contains distinct recipes, each column decreases
        // monotonically. Commit only after the last inventory update.
        if (unfinished == 0) {
            witness = new PlanStep.Sequence(program);
            complete = true;
            budget.note("count_chain_schedule", "exact_repetitions; words=" + program.size() + "; calls=" + calls.size());
        }
    }

    private boolean reserve(long bytes) {
        if (!budget.tryReserve(bytes)) { complete = true; return false; }
        memory += bytes;
        return true;
    }

    PlanStep witness() { return witness; }

    long takeProgram() {
        if (witness == null) throw new IllegalStateException("No chain program");
        long bytes = programBytes;
        memory -= bytes;
        programBytes = 0;
        return bytes;
    }

    Map<K, Long> entryStock() {
        if (!entriesOnly || witness == null) return null;
        if (!reserve(256L + 96L * (model.stock.size() + held.size()))) return null;
        Map<K, BigInteger> result = new LinkedHashMap<>(PlanningInventory.exactAmounts(model.stock));
        for (var e : held.entrySet()) {
            budget.charge(1);
            if (e.getValue().signum() < 0) return null;
            result.put(e.getKey(), e.getValue());
        }
        return PlanningInventory.exactSnapshot(result);
    }

    @Override public void close() { budget.release(memory); memory = programBytes = 0; }
}
