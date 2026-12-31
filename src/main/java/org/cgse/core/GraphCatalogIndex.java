// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Immutable catalog coordinates and packed ports. Quantities keep exact long/BigInteger semantics. */
final class GraphCatalogIndex<K> implements GraphConsumers<K> {

    /** Internal read-only arrays; masks, stock and requirements never live here. */
    record Ports(int[] inputs, long[] inputAmounts, long[] configurationAmounts, long[] reusableAmounts,
                 int[] outputs, long[] outputAmounts, int[] physicalOutputs, int[] changed, BigInteger[] changes) {}

    private static final int[] EMPTY = new int[0];
    private final List<GraphRecipe<K>> catalog;
    private final List<K> resources;
    private final Map<K, Integer> resourceIds;
    private final Map<GraphRecipe<K>, Ports> ports;
    private final int[][] consumers, producers;
    private final long estimatedBytes;

    private GraphCatalogIndex(List<GraphRecipe<K>> catalog, List<K> keys, Map<K, Integer> resources,
                              Map<GraphRecipe<K>, Ports> ports, int[][] consumers, int[][] producers, long bytes) {
        estimatedBytes = bytes;
        this.catalog = catalog;
        this.resources = Collections.unmodifiableList(keys);
        resourceIds = Collections.unmodifiableMap(resources);
        this.ports = Collections.unmodifiableMap(ports);
        this.consumers = consumers;
        this.producers = producers;
    }

    boolean belongsTo(List<GraphRecipe<K>> owner) {
        return catalog == owner;
    }

    int resourceCount() {
        return resources.size();
    }

    long estimatedBytes() {
        return estimatedBytes;
    }

    K resource(int id) {
        return resources.get(id);
    }

    int resourceId(K key) {
        return resourceIds.get(key);
    }

    Ports ports(GraphRecipe<K> recipe) {
        return ports.get(recipe);
    }

    @Override public int[] consumers(K key) {
        Integer id = resourceIds.get(key);
        return id == null ? EMPTY : consumers[id];
    }

    /** Physical producer adjacency, independent of source-priority ordering. */
    int[] producers(K key) {
        Integer id = resourceIds.get(key);
        return id == null ? EMPTY : producers[id];
    }

    static final class Builder<K> implements AutoCloseable {
        // Temporary construction space belongs to this order. A complete
        // immutable index transfers into the compiler's retention allowance.
        private static final long RETAINED_BYTES = 8L << 20;
        private final List<GraphRecipe<K>> catalog;
        private final PlanningBudget budget;
        private Map<K, Integer> resources = new HashMap<>();
        private List<K> keys = new ArrayList<>();
        private Map<GraphRecipe<K>, Ports> ports = new IdentityHashMap<>();
        private List<IntRow> consumers = new ArrayList<>(), producers = new ArrayList<>();
        private int[][] frozenConsumers, frozenProducers;
        private int[] positions = EMPTY;
        private GraphCatalogIndex<K> result;
        private GraphCompiler<K> owner;
        private Row row;
        private int recipes, freezing;
        private long memory, retained = 256, paidTicks, minimumTicks;
        private boolean closed;

        Builder(List<GraphRecipe<K>> catalog, PlanningBudget budget) {
            this.catalog = catalog;
            this.budget = budget;
        }

        static <K> Builder<K> start(GraphCompiler<K> compiler, PlanningBudget budget) {
            budget.cacheScan();
            if (!compiler.claimCatalogIndex(budget.remainingCachePreparationTicks())) return null;
            try {
                var builder = new Builder<>(compiler.catalog(), budget);
                builder.owner = compiler;
                return builder;
            } catch (RuntimeException | Error failure) {
                compiler.finishCatalogIndex(null, 0);
                throw failure;
            }
        }

        // Do not use other algorithms' concurrent charges as a cost estimate.
        // A failed payment proves this many ticks are necessary to repeat
        // this exact deterministic traversal, even if those peers are gone.
        private boolean pay(PlanningBudget.Operation op, int count) {
            if (!budget.tryCacheOperations(op, Long.SIZE, count)) {
                minimumTicks = paidTicks + op.ticks * count;
                close();
                return false;
            }
            paidTicks += op.ticks * count;
            return true;
        }

        private boolean scan() { return pay(PlanningBudget.Operation.SCAN, 1); }

        private boolean reserve(long bytes) {
            if (retained > RETAINED_BYTES || !budget.tryReserveSpare(bytes)) {
                close();
                return false;
            }
            memory += bytes;
            return true;
        }

        private int resource(K key) {
            Integer known = resources.get(key);
            if (known != null) return known;
            retained += 208L;
            if (!scan() || !reserve(208)) return -1;
            int id = keys.size();
            resources.put(key, id);
            keys.add(key);
            consumers.add(new IntRow());
            producers.add(new IntRow());
            if (id == positions.length)
                positions = Arrays.copyOf(positions, Math.max(1, id * 2));
            return id;
        }

        /** One paid port or resource at a time, even for a single very wide recipe. */
        boolean prepare() {
            try {
                do {
                    if (closed) return true;
                    if (memory == 0 && (!scan() || !reserve(256L + 32L * catalog.size()))) return true;
                    if (recipes == catalog.size()) freeze();
                    else if (row == null) begin(catalog.get(recipes));
                    else if (row.advance()) {
                        row = null;
                        recipes++;
                    }
                } while (!closed && budget.continueTurn());
                return closed;
            } catch (RuntimeException failure) {
                close();
                budget.failedPreparation("catalog_index", failure);
                return true;
            } catch (Error failure) {
                close();
                throw failure;
            }
        }

        private void begin(GraphRecipe<K> recipe) {
            int n = recipe.inputs().size(), m = recipe.outputs().size(), p = recipe.executionOutputs().size();
            retained += 256L + 32L * n + 12L * m + 8L * p;
            // Include scratch change coordinates before allocating either
            // row. The retained bound also proves n + m fits array indexing.
            if (scan() && reserve(384L + 128L * ((long) n + m))) row = new Row(recipe, n, m, p);
        }

        private final class Row {
            private final GraphRecipe<K> recipe;
            private final Iterator<Map.Entry<K, Long>> in, out;
            private final Iterator<K> physical;
            private final int[] inputs, outputs, returned, changed;
            private final long[] counts, produced, configuration, reusable;
            private final BigInteger[] changes;
            private int input, output, port, size, read, kept;

            Row(GraphRecipe<K> recipe, int n, int m, int p) {
                this.recipe = recipe;
                in = recipe.inputs().entrySet().iterator();
                out = recipe.outputs().entrySet().iterator();
                physical = recipe.executionOutputs().keySet().iterator();
                inputs = new int[n];
                counts = new long[n];
                configuration = new long[n];
                reusable = new long[n];
                outputs = new int[m];
                produced = new long[m];
                returned = new int[p];
                changed = new int[n + m];
                changes = new BigInteger[n + m];
            }

            // Sparse accumulator. A prior row's position is valid only if
            // it points back to this key in the current live prefix.
            private void change(int key, BigInteger delta) {
                int slot = positions[key];
                if (slot < size && changed[slot] == key) changes[slot] = changes[slot].add(delta);
                else {
                    positions[key] = size;
                    changed[size] = key;
                    changes[size++] = delta;
                }
            }

            boolean advance() {
                if (in.hasNext()) {
                    if (!pay(PlanningBudget.Operation.INTEGER, 1) || !scan()) return false;
                    var entry = in.next();
                    int id = resource(entry.getKey());
                    if (id < 0) return false;
                    inputs[input] = id;
                    counts[input] = entry.getValue();
                    configuration[input] = recipe.configurationInputs().getOrDefault(entry.getKey(), 0L);
                    reusable[input] = recipe.reusableInputs().getOrDefault(entry.getKey(), 0L);
                    change(id, BigInteger.valueOf(configuration[input]).subtract(BigInteger.valueOf(counts[input]))
                            .subtract(BigInteger.valueOf(reusable[input])));
                    consumers.get(id).add(recipes);
                    input++;
                } else if (out.hasNext()) {
                    if (!pay(PlanningBudget.Operation.INTEGER, 1)) return false;
                    var entry = out.next();
                    int id = resource(entry.getKey());
                    if (id < 0) return false;
                    outputs[output] = id;
                    produced[output++] = entry.getValue();
                    change(id, BigInteger.valueOf(entry.getValue()));
                } else if (physical.hasNext()) {
                    if (!pay(PlanningBudget.Operation.SCAN, 2)) return false;
                    int id = resources.get(physical.next());
                    returned[port++] = id;
                    producers.get(id).add(recipes);
                } else if (read < size) {
                    if (!scan()) return false;
                    if (changes[read].signum() != 0) {
                        changed[kept] = changed[read];
                        changes[kept++] = changes[read];
                    }
                    read++;
                } else {
                    retained += 64L * kept;
                    if (retained > RETAINED_BYTES) close();
                    else ports.put(recipe, new Ports(inputs, counts, configuration, reusable, outputs, produced, returned,
                            kept == changed.length ? changed : Arrays.copyOf(changed, kept),
                            kept == changes.length ? changes : Arrays.copyOf(changes, kept)));
                    return true;
                }
                return false;
            }
        }

        private void freeze() {
            if (!scan()) return;
            if (frozenConsumers == null) {
                if (!reserve(64L + 32L * keys.size())) return;
                frozenConsumers = new int[keys.size()][];
                frozenProducers = new int[keys.size()][];
            }
            if (freezing < keys.size()) {
                // Incidence visits were charged together with the primitive
                // append. Transferring a row never re-hashes its materials.
                frozenConsumers[freezing] = consumers.get(freezing).array();
                frozenProducers[freezing] = producers.get(freezing).array();
                freezing++;
                return;
            }
            result = new GraphCatalogIndex<>(catalog, keys, resources, ports, frozenConsumers, frozenProducers, retained);
            close();
        }

        GraphCatalogIndex<K> result() { return result; }

        @Override public void close() {
            if (closed) return;
            closed = true;
            row = null;
            positions = null;
            resources = null;
            keys = null;
            ports = null;
            consumers = producers = null;
            frozenConsumers = frozenProducers = null;
            try {
                budget.release(memory);
                memory = 0;
            } finally {
                if (owner != null) owner.finishCatalogIndex(result, minimumTicks);
                owner = null;
            }
        }
    }
}
