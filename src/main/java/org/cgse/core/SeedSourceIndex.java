// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/**
 * Catalog facts used by startup verification. For an indexed catalog the
 * closed domain consists of the spent roots and every input of every growing
 * source reached from them. All returns for each reached key are included,
 * even when their recipe was absent from the witness or the priority table.
 * Unindexed and filtered collections still supply rows in encounter order.
 */
final class SeedSourceIndex<K> implements AutoCloseable {
    private final Collection<GraphRecipe<K>> available;
    private final Set<String> excluded;
    private final GraphRecipeCatalog<K> catalog;
    private final boolean indexed;
    private boolean shared;
    private final PlanningBudget budget;
    private final K target;
    private final Set<K> roots;
    private GraphRecipeCatalog.Startup<K> donor, result;
    private boolean polled;
    private int fingerprint;
    private Iterator<K> matching;
    private long retained, scratch, rootBytes;

    // Full and projected traversals share the same debit and output rules.
    private Map<K, List<GraphRecipe<K>>> growing, returned;
    private Set<K> transfers, lotGains;
    private Iterator<GraphRecipe<K>> rows;
    private GraphRecipe<K> recipe;
    private Iterator<K> outputs, inputs;
    private boolean readDebits;

    private Set<K> seen;
    private ArrayDeque<K> pending;
    private Set<GraphRecipe<K>> expanded;
    private K current;
    private Iterator<K> checking;
    private Set<K> missing;
    private boolean completing, checkedTarget;

    SeedSourceIndex(Collection<GraphRecipe<K>> available, Set<String> excluded, K target, PlanningBudget budget) {
        this.available = available;
        this.excluded = excluded;
        this.target = target;
        this.budget = budget;
        catalog = excluded.isEmpty() && available instanceof GraphRecipeCatalog<K> c ? c : null;
        indexed = catalog != null && catalog.producerIndexAvailable();
        roots = indexed ? new LinkedHashSet<>() : null;
        shared = catalog != null && budget.algorithmEnabled("startup_index");
    }

    boolean indexed() { return indexed; }
    boolean empty() { return indexed && roots.isEmpty(); }
    Iterator<K> roots() { return roots.iterator(); }
    GraphRecipeCatalog<K> pendingIndex() {
        return shared && donor == null && budget.remainingCachePreparationTicks() > 0 ? catalog : null;
    }

    long scope() { return indexed ? ((long) roots.size() << 32) | Integer.toUnsignedLong(fingerprint) : 0; }
    GraphRecipeCatalog.Startup<K> result() { return result; }

    boolean probe() {
        if (shared && !polled) {
            donor = catalog.startup(budget, 0);
            polled = true;
            if (donor != null) {
                catalog.recordStartup(true);
                result = donor;
                return true;
            }
        }
        return false;
    }

    void root(K key) {
        if (!catalog.hasProducer(key)) return;
        budget.reserve(64);
        rootBytes += 64;
        roots.add(key);
        if (shared) {
            try {
                budget.cacheScan();
                fingerprint += key.hashCode();
            } catch (RuntimeException failure) {
                budget.failedLookup("startup_signature", failure);
                shared = false;
            }
        }
    }

    private boolean covers(K key) {
        try {
            budget.cacheScan();
            return donor.covers(key);
        } catch (RuntimeException failure) {
            budget.failedLookup("startup_scope", failure);
            return false;
        }
    }

    private void begin() {
        if (shared) catalog.recordStartup(false);
        growing = new LinkedHashMap<>();
        returned = new LinkedHashMap<>();
        transfers = new HashSet<>();
        lotGains = new HashSet<>();
        if (indexed) {
            seen = new HashSet<>();
            pending = new ArrayDeque<>();
            checking = roots.iterator();
        } else rows = available.iterator();
    }

    /** Check the pinned row once, whether it is from a peer or an earlier order. */
    private boolean borrowPeer() {
        do {
            if (!matching.hasNext()) {
                catalog.recordStartup(true);
                result = donor;
                releaseBuild();
                return true;
            }
            if (!covers(matching.next())) {
                matching = null;
                donor = null;
                return false;
            }
        } while (budget.continueTurn());
        return false;
    }

    boolean step() {
        if (result != null) return true;
        if (growing == null) {
            if (shared && donor == null) {
                donor = catalog.startup(budget, scope());
                if (donor != null) matching = indexed ? roots.iterator() : Collections.emptyIterator();
            }
            if (matching != null && borrowPeer()) return true;
            if (matching != null) return false;
            begin();
        }
        budget.charge(1);
        if (inputs != null) {
            K input = inputs.next();
            if (transfer(recipe, input) && (!completing || missing.remove(input)) && transfers.add(input)) keep(64);
            if (indexed && !completing) enqueue(input);
            if (!inputs.hasNext() || completing && missing.isEmpty()) inputs = null;
        } else if (outputs != null) {
            K key = outputs.next();
            if (!completing) classify(key);
            else if (grows(recipe, key)) {
                inputs = recipe.inputs().keySet().iterator();
                outputs = null;
            }
            if (outputs != null && !outputs.hasNext()) outputs = null;
        } else if (checking != null) {
            K key = checking.next();
            if (!completing) enqueue(key);
            else if (growing.containsKey(key) && !transfers.contains(key)) {
                if (missing == null) missing = new HashSet<>();
                scratch(64);
                missing.add(key);
            }
            if (!checking.hasNext()) checking = null;
        } else if (completing && (missing == null || missing.isEmpty())) {
            finish();
        } else if (rows != null && rows.hasNext()) {
            recipe = rows.next();
            if (excluded.contains(recipe.id())) return false;
            readDebits = false;
            if (current != null) classify(current);
            else if (!completing || !recipe.inputs().isEmpty()) outputs = recipe.outputs().keySet().iterator();
        } else if (indexed && !pending.isEmpty()) {
            current = pending.removeFirst();
            rows = catalog.logicalSuppliers(current);
        } else if (indexed && !completing && seen.size() < catalog.producerIndex().size()) {
            // Existence of a transfer is global. A growing consumer outside
            // this backward closure may still spend a root. Positive evidence
            // suffices, absence requires the complete allowed domain.
            current = null;
            completing = true;
            checking = roots.iterator();
            rows = catalog.producerIndex().getOrDefault(target, List.of()).iterator();
        } else if (completing && !checkedTarget) {
            checkedTarget = true;
            rows = available.iterator();
        } else finish();
        return result != null;
    }

    private static <K> boolean grows(GraphRecipe<K> row, K key) {
        return row.outputs().get(key) > row.inputs().getOrDefault(key, 0L);
    }

    static <K> long balance(GraphRecipe<K> row, K key) {
        long variable = row.inputs().getOrDefault(key, 0L) - row.configurationInputs().getOrDefault(key, 0L);
        return row.executionOutputs().getOrDefault(key, 0L) - variable;
    }

    private static <K> boolean transfer(GraphRecipe<K> row, K key) {
        long delta = balance(row, key);
        return delta < 0 || delta == 0 && row.inputs().get(key) > row.outputs().getOrDefault(key, 0L);
    }

    private void enqueue(K key) {
        if (!catalog.hasProducer(key) || !seen.add(key)) return;
        scratch(80);
        pending.addLast(key);
    }

    private void classify(K key) {
        boolean positive = grows(recipe, key);
        keep(96);
        (positive ? growing : returned).computeIfAbsent(key, ignored -> new ArrayList<>(1)).add(recipe);
        if (!positive) {
            if (balance(recipe, key) > 0 && lotGains.add(key)) keep(64);
        } else if (!readDebits && !recipe.inputs().isEmpty()) {
            if (indexed && recipe.executionOutputs().size() > 1) {
                if (expanded == null) expanded = Collections.newSetFromMap(new IdentityHashMap<>());
                if (!expanded.add(recipe)) return;
                scratch(48);
            }
            readDebits = true;
            inputs = recipe.inputs().keySet().iterator();
        }
    }

    private void finish() {
        boolean full = !indexed || seen.size() == catalog.producerIndex().size();
        result = new GraphRecipeCatalog.Startup<>(Collections.unmodifiableMap(growing), Collections.unmodifiableMap(returned),
                Collections.unmodifiableSet(transfers), Collections.unmodifiableSet(lotGains),
                full ? null : Collections.unmodifiableSet(roots));
        if (shared) budget.prepareCache("startup_index", () -> {
            if (budget.tryCacheScan(1) && catalog.rememberStartup(scope(), result, retained + (full ? 0 : rootBytes))) {
                budget.release(retained);
                retained = 0;
                if (!full) {
                    budget.release(rootBytes);
                    rootBytes = 0;
                }
            }
        });
        releaseBuild();
    }

    private void keep(long bytes) { budget.reserve(bytes); retained += bytes; }
    private void scratch(long bytes) { budget.reserve(bytes); scratch += bytes; }

    private void releaseBuild() {
        budget.release(scratch);
        scratch = 0;
        pending = null;
        expanded = null;
        seen = missing = null;
        inputs = outputs = checking = matching = null;
        donor = null;
        rows = null;
        recipe = null;
        growing = returned = null;
        transfers = lotGains = null;
    }

    @Override public void close() {
        releaseBuild();
        result = null;
        budget.release(retained + rootBytes);
        retained = rootBytes = 0;
    }
}
