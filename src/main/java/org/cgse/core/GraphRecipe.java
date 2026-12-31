// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Collections;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** One resolved input choice. Binding refers to the registered pattern, not a synthetic pattern. */
public final class GraphRecipe<K> {

    private final String id;
    private final String binding;
    private final List<Slot<K>> slots;
    private final Map<K, Long> outputs;
    private final Map<K, Long> inputs;
    private final Map<K, Long> configurationInputs;
    private final Map<K, Long> reusableInputs;
    private final Map<K, Long> executionOutputs;
    private final boolean inputReturns, productiveReturn;
    private volatile Dispatch<K> dispatch;

    public GraphRecipe(String id, String binding, List<Slot<K>> slots, Map<K, Long> outputs) {
        this(Objects.requireNonNull(id), Objects.requireNonNull(binding),
                new Assembly<>(List.copyOf(slots), amounts(outputs)), false);
    }

    /** Shared checked aggregation for public snapshots and streamed capture.
     * Only the latter owns writable storage. After finish no caller can
     * change the lists and maps backing the published recipe. */
    static final class Assembly<K> {
        private final List<Slot<K>> slots;
        private final Map<K, Long> outputs;
        // A projected word has one debit/credit pair per distinct material.
        // Its final input count is known only after the last pair.
        private static final int BY_MATERIAL = -1;
        private final int arity;
        private Map<K, Long> inputs, configuration, reusable, actual;
        private boolean returns, grows, sealed;
        private int balanced;

        private Assembly(int arity, List<Slot<K>> slots, Map<K, Long> outputs) {
            this.arity = arity;
            this.slots = slots;
            this.outputs = outputs;
            // The number of distinct keys is at most the arity, and may
            // be far smaller. Never preallocate a wide table for repeats.
            if (arity == BY_MATERIAL) inputs = new LinkedHashMap<>();
            else if (arity != 1) inputs = new LinkedHashMap<>((int) Math.min(16, (4L * arity + 2) / 3));
        }

        private Assembly(List<Slot<K>> frozen, Map<K, Long> products) {
            this(frozen.size(), frozen, products);
            for (var slot : slots) aggregate(slot);
            // Only reusable inputs require a separate physical output map.
            // Classify ordinary recipes on the smaller side.
            if (reusable != null || outputs.size() < inputs.size()) {
                outputs.forEach(this::inspect);
            } else {
                for (var entry : inputs.entrySet()) {
                    Long supplied = outputs.get(entry.getKey());
                    if (supplied != null) classify(entry.getValue(), supplied);
                    if (grows) break;
                }
            }
            sealed = true;
        }

        Assembly(int arity) {
            this(arity, new ArrayList<>(arity), new LinkedHashMap<>());
        }

        static <K> Assembly<K> byMaterial() {
            return new Assembly<>(BY_MATERIAL, new ArrayList<>(), new LinkedHashMap<>());
        }

        void material(K key, long before, long after) {
            if (arity != BY_MATERIAL || sealed) throw new IllegalStateException("Not an open material projection");
            Objects.requireNonNull(key);
            if (before < 0 || after < 0) throw new IllegalArgumentException("Negative port");
            if (before > 0) {
                if (inputs.putIfAbsent(key, before) != null) throw new IllegalArgumentException("Duplicate debit");
                slots.add(new Slot<>(key, before));
            }
            if (after > 0) {
                if (outputs.putIfAbsent(key, after) != null) throw new IllegalArgumentException("Duplicate credit");
                if (before > 0) classify(before, after);
            }
        }

        boolean hasOutput() { return !outputs.isEmpty(); }

        void input(Slot<K> slot) {
            if (sealed || slots.size() >= arity) throw new IllegalStateException("Closed input list");
            slots.add(slot);
            aggregate(slot);
        }

        private void aggregate(Slot<K> slot) {
            if (arity == 1) inputs = Collections.singletonMap(slot.key(), slot.amount());
            else inputs.merge(slot.key(), slot.amount(), CheckedAmounts::add);
            if (slot.configuration()) {
                if (configuration == null) configuration = new LinkedHashMap<>();
                configuration.merge(slot.key(), slot.amount(), CheckedAmounts::add);
            }
            if (slot.reusable()) {
                if (reusable == null) {
                    reusable = new LinkedHashMap<>();
                    actual = new LinkedHashMap<>();
                }
                reusable.merge(slot.key(), slot.amount(), CheckedAmounts::add);
            }
        }

        void output(K key, Long value) {
            if (sealed || slots.size() != arity) throw new IllegalStateException("Unexpected output");
            if (!positive(key, value)) return;
            if (outputs.putIfAbsent(key, value) != null) throw new IllegalArgumentException("Duplicate output");
            inspect(key, value);
        }

        private void classify(long debit, long supply) {
            returns = true;
            grows |= debit < supply;
        }

        private void inspect(K key, Long supply) {
            Long debit = inputs.get(key);
            if (debit != null) classify(debit, supply);
            if (reusable == null) return;
            long token = reusable.getOrDefault(key, 0L);
            if (token > supply) throw new IllegalArgumentException("Missing reusable input balance");
            if (token > 0) balanced++;
            if (token < supply) actual.put(key, token == 0 ? supply : supply - token);
        }

        GraphRecipe<K> finish(String id, String binding) {
            if (sealed || arity != BY_MATERIAL && slots.size() != arity)
                throw new IllegalStateException("Incomplete or closed recipe assembly");
            sealed = true;
            return new GraphRecipe<>(id, binding, this, true);
        }
    }

    private GraphRecipe(String id, String binding, Assembly<K> row, boolean owned) {
        this.id = Objects.requireNonNull(id);
        this.binding = Objects.requireNonNull(binding);
        slots = owned ? Collections.unmodifiableList(row.slots) : row.slots;
        outputs = owned ? Collections.unmodifiableMap(row.outputs) : row.outputs;
        if (outputs.isEmpty()) throw new IllegalArgumentException("Pattern without outputs");
        inputs = row.arity == 1 ? row.inputs : Collections.unmodifiableMap(row.inputs);
        configurationInputs = row.configuration == null ? Collections.emptyMap() : Collections.unmodifiableMap(row.configuration);
        reusableInputs = row.reusable == null ? Map.of() : Collections.unmodifiableMap(row.reusable);
        inputReturns = row.returns;
        productiveReturn = row.grows;
        if (row.reusable == null) executionOutputs = outputs;
        else {
            if (row.balanced != row.reusable.size()) throw new IllegalArgumentException("Missing reusable input balance");
            if (row.actual.isEmpty()) throw new IllegalArgumentException("Pattern without physical outputs");
            executionOutputs = Collections.unmodifiableMap(row.actual);
        }
    }

    /**
     * Compile one row with less credited output. The registered recipe
     * keeps its physical identity. This row belongs to the projection only.
     * Input aggregates and virtual return tokens do not depend on the cut.
     */
    static final class ReducedOutputs<K> {
        final GraphRecipe<K> source;
        private final K omit;
        private final java.util.Iterator<Map.Entry<K, Long>> entries;
        private final Map<K, Long> logical = new LinkedHashMap<>();
        private final Map<K, Long> physical;
        private boolean returns, grows;

        ReducedOutputs(GraphRecipe<K> source, K omit) {
            if (source.executionOutputs.size() < 2 || !source.executionOutputs.containsKey(omit) ||
                    source.reusableInputs.containsKey(omit))
                throw new IllegalArgumentException("A projection needs a removable physical coproduct");
            this.source = source;
            this.omit = omit;
            entries = source.outputs.entrySet().iterator();
            physical = source.executionOutputs == source.outputs ? logical : new LinkedHashMap<>();
        }

        long bytes() {
            return 256L + 72L * (source.outputs.size() + (physical == logical ? 0L : source.executionOutputs.size()));
        }

        GraphRecipe<K> step(PlanningBudget budget) {
            do {
                budget.compilationScan();
                var entry = entries.next();
                K key = entry.getKey();
                if (omit.equals(key)) continue;
                logical.put(key, entry.getValue());
                if (physical != logical) {
                    var sent = source.executionOutputs.get(key);
                    if (sent != null) physical.put(key, sent);
                }
                var debit = source.inputs.get(key);
                if (debit != null) {
                    returns = true;
                    grows |= debit < entry.getValue();
                }
            } while (entries.hasNext() && budget.continueTurn());
            return entries.hasNext() ? null : new GraphRecipe<>(this);
        }
    }

    private GraphRecipe(ReducedOutputs<K> row) {
        var source = row.source;
        id = source.id;
        binding = source.binding;
        slots = source.slots;
        inputs = source.inputs;
        configurationInputs = source.configurationInputs;
        reusableInputs = source.reusableInputs;
        outputs = Collections.unmodifiableMap(row.logical);
        executionOutputs = row.physical == row.logical ? outputs : Collections.unmodifiableMap(row.physical);
        inputReturns = row.returns;
        productiveReturn = row.grows;
    }

    public String id() {
        return id;
    }

    public String binding() {
        return binding;
    }

    public List<Slot<K>> slots() {
        return slots;
    }

    public Map<K, Long> outputs() {
        return outputs;
    }

    public record Slot<K>(K key, long amount, int inputSlot, boolean configuration, boolean reusable) {

        public Slot(K key, long amount, int inputSlot, boolean configuration) {
            this(key, amount, inputSlot, configuration, false);
        }

        public Slot(K key, long amount, int inputSlot) {
            this(key, amount, inputSlot, false);
        }

        public Slot(K key, long amount) {
            this(key, amount, -1, false);
        }

        public Slot {
            Objects.requireNonNull(key);
            if (amount <= 0) throw new IllegalArgumentException("Non-positive input");
            if (inputSlot < -1) throw new IllegalArgumentException("Invalid input slot");
            if (reusable && !configuration) throw new IllegalArgumentException("Reusable input must be configuration");
        }
    }

    public Map<K, Long> inputs() {
        return inputs;
    }

    /** Logical returns include reusable tokens, even without a physical output. */
    boolean hasInputReturns() { return inputReturns; }

    boolean productiveReturn() { return productiveReturn; }

    /** Only proportional debits. Reusable inputs are always configuration slots. */
    boolean isOrdinary() { return configurationInputs.isEmpty(); }

    public Map<K, Long> configurationInputs() {
        return configurationInputs;
    }

    /** Sealed virtual supply tokens remain owned by the CPU and can configure every push. */
    public Map<K, Long> reusableInputs() {
        return reusableInputs;
    }

    /** A consumed configuration is charged per push; reusable tokens are exact read arcs. */
    public boolean batchSensitiveInputs() {
        return !configurationInputs.equals(reusableInputs);
    }

    /** Real machine returns; excludes the logical self-return of virtual supply tokens. */
    public Map<K, Long> executionOutputs() {
        return executionOutputs;
    }

    record Debit<K>(K key, long amount, long fixed) {}
    record Credit<K>(K key, long maxRuns, long net, long withdrawn) {}
    record Dispatch<K>(List<Debit<K>> inputs, List<Credit<K>> outputs) {}

    /** Combine repeated slots and split the fixed and proportional terms once.
     * Catalog entries never sent to a machine don't need the extra tables. */
    Dispatch<K> dispatch() {
        var cached = dispatch;
        if (cached != null) return cached;
        var debits = new ArrayList<Debit<K>>(inputs.size());
        inputs.forEach((key, unit) -> debits.add(new Debit<>(key, unit, configurationInputs.getOrDefault(key, 0L))));
        var credits = new ArrayList<Credit<K>>(executionOutputs.size());
        executionOutputs.forEach((key, unit) -> {
            long fixed = configurationInputs.getOrDefault(key, 0L);
            long net = unit - (inputs.getOrDefault(key, 0L) - fixed);
            credits.add(new Credit<>(key, Long.MAX_VALUE / unit, net, fixed - reusableInputs.getOrDefault(key, 0L)));
        });
        return dispatch = new Dispatch<>(List.copyOf(debits), List.copyOf(credits));
    }

    /** Logical planning reserves a safe upper bound; each real push consumes one configuration. */
    public Map<K, Long> dispatchInputs(long batch) {
        if (batch == 1 && reusableInputs.isEmpty()) return inputs;
        if (batch > 0 && configurationInputs.isEmpty()) return scale(inputs, batch);
        Map<K, Long> result = new LinkedHashMap<>();
        for (Slot<K> slot : slots) if (!slot.reusable()) result.merge(slot.key(), CheckedAmounts.multiply(slot.amount(), slot.configuration() ? 1 : batch), CheckedAmounts::add);
        return batch > 0 ? Collections.unmodifiableMap(result) : amounts(result);
    }

    Map<K, Long> dispatchOutputs(long batch) {
        return scale(executionOutputs, batch);
    }

    /** Only positive batches of immutable, already validated ports. */
    private static <K> Map<K, Long> scale(Map<K, Long> ports, long batch) {
        if (batch == 1 || ports.isEmpty()) return ports;
        if (ports.size() == 1) {
            var entry = ports.entrySet().iterator().next();
            return Collections.singletonMap(entry.getKey(), CheckedAmounts.multiply(entry.getValue(), batch));
        }
        var result = new LinkedHashMap<K, Long>();
        ports.forEach((key, value) -> result.put(key, CheckedAmounts.multiply(value, batch)));
        return Collections.unmodifiableMap(result);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof GraphRecipe<?> recipe && id.equals(recipe.id) && binding.equals(recipe.binding) &&
                slots.equals(recipe.slots) && outputs.equals(recipe.outputs);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, binding, slots, outputs);
    }

    @Override
    public String toString() {
        return "GraphRecipe[id=" + id + ", binding=" + binding + ", slots=" + slots + ", outputs=" + outputs + "]";
    }

    private static boolean positive(Object key, Long value) {
        Objects.requireNonNull(key);
        return CheckedAmounts.nonNegative(value) != 0;
    }

    public static <K> Map<K, Long> amounts(Map<K, Long> source) {
        return amounts(source, false);
    }

    static <K> Map<K, Long> amounts(Map<K, Long> source, boolean index) {
        if (PlanningInventory.hasWideAmounts(source))
            throw new IllegalArgumentException("Physical amount exceeds transfer range");
        // Size and iteration may observe different revisions of a copy-on-write map.
        var entries = source.entrySet().iterator();
        if (!entries.hasNext()) return Collections.emptyMap();
        Map<K, Long> result = null;
        do {
            var entry = entries.next();
            K key = entry.getKey();
            Long value = entry.getValue();
            boolean keep = positive(key, value);
            if (result == null) {
                if (!entries.hasNext()) return keep ? Collections.singletonMap(key, value) : Collections.emptyMap();
                result = index ? new ReceiptAmounts<>() : new LinkedHashMap<>();
            }
            if (keep) result.put(key, value);
        } while (entries.hasNext());
        return ReceiptAmounts.freeze(result);
    }
}
