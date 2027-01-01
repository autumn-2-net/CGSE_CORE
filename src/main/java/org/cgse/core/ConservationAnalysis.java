// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Optimistic integer supply bounds and independently checked, exact resource certificates. */
final class ConservationAnalysis<K> implements AutoCloseable {
    private final GraphCompiler<K> compiler;
    private final Set<String> excluded;

    private final List<GraphRecipe<K>> recipes;
    private final Map<K, Long> stock, goals;
    private final Set<K> external;
    private final PlanningBudget budget;
    private final K target;
    private final BigInteger amount;
    private ConservationPorts.Builder<K> building;
    private ConservationPorts<K> ports;
    private Map<K, Integer> ids;
    private ResourceBalance<K> balance;
    private ConservationSupply<K> supply;
    private BigInteger singleSourceLimit;
    private boolean boundedInputsOnly;
    private List<ConservationRay> basis;
    private List<K> keys;
    private int targetColumn;
    private Iterator<K> inputs, outputs;
    private int[] positive, remap;
    private ConservationCache<K>.Probe probe;
    private ConservationKernel<K> cached;
    private ConservationKernel.Capture<K> capture;
    private enum Phase { INDEX, SUPPLY, LOOKUP, MATCH, MATRIX, REDUCE, RETAIN, SIGNS, SUPPORT, COPY, VALIDATE, DONE }
    private Phase phase = Phase.INDEX;
    private ConservationElimination elimination;
    private Map<K, BigInteger> vector;
    private int ray;
    private BigInteger copies;
    private int index, coordinate, entry;
    private ResourceProof<K> original;
    private long growth, scratch;
    private boolean blocked;

    private boolean negate;
    private long memory, matchBytes, matrixPorts;

    /** A stock view can select only one sole-output producer per key.
     * This is local to those views. A mixture can still fund the request. */
    boolean needsMultipleSources(boolean forceCraft) {
        if (singleSourceLimit == null) return false;
        BigInteger demand = goal(target).subtract(PlanningInventory.exactAmount(stock, target));
        return singleSourceLimit.compareTo(forceCraft ? demand.max(amount) : demand) < 0;
    }

    ConservationAnalysis(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock, Set<K> external,
                         Map<K, Long> required, Set<String> excluded, PlanningBudget budget) {
        this(compiler, target, amount, stock, external, required, excluded, budget,
                excluded.isEmpty() ? compiler.catalog() :
                        compiler.catalog().stream().filter(r -> !excluded.contains(r.id())).toList());
    }

    ConservationAnalysis(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock, Set<K> external,
                         Map<K, Long> required, Set<String> excluded, PlanningBudget budget, List<GraphRecipe<K>> domain) {
        recipes = domain;
        this.compiler = compiler;
        this.excluded = excluded;
        this.stock = stock;
        this.external = external;
        this.budget = budget;
        goals = required;
        // Keep delivery separate from a same-key seed, without long addition.
        this.target = target;
        this.amount = BigInteger.valueOf(amount);
    }

    void prices(ResourceBalance<K> hint) { balance = hint; }

    /** Preserve the compiler-owned index. The counters consumed by
     * propagation are always private to the current stock snapshot. */
    private boolean sharedIndex() {
        return compiler.lifetime == GraphCompiler.Lifetime.CATALOG && recipes == compiler.catalog() && excluded.isEmpty();
    }

    private boolean bind() {
        if (ports != null) return true;
        if (building == null) {
            if (sharedIndex()) {
                ports = compiler.quantityReceipts.ports(target, budget);
                // An unproductive dot product must fit within the exact
                // traversal that the retained incidence index saved.
                if (balance != null && ports != null && PlanningBudget.units(balance.ticks()) > ports.buildWork())
                    balance = null;
            }
            if (ports == null) {
                balance = null;
                building = new ConservationPorts.Builder<>(recipes, target, budget);
            }
        }
        if (building != null) {
            if (!building.step()) return false;
            ports = building.take();
            building = null;
            memory += ports.bytes();
            if (sharedIndex()) {
                budget.prepareCache("conservation_ports", () -> {
                    if (budget.tryCacheScan(1) && compiler.quantityReceipts.retain(ports)) {
                        budget.release(ports.bytes());
                        memory -= ports.bytes();
                    }
                });
            }
        }
        ids = ports.ids();
        keys = ports.keys();
        matrixPorts = ports.portCount();
        return true;
    }

    boolean step() {
        if (phase == Phase.DONE) return true;
        if (phase == Phase.INDEX) {
            if (!bind()) return false;
            // When the incidence table was already present, an applicable
            // dual can terminate this pass without propagation or elimination.
            // Cold traversal never runs extra proposals on a cache miss.
            if (balance != null) {
                if (!balance.step()) return false;
                if (balance.blocked()) return finish(true);
                balance = null;
            }
            budget.charge(1);
            supply = new ConservationSupply<>(ports, recipes, stock, external, goals.keySet(), this::goal, budget);
            phase = Phase.SUPPLY;
            return false;
        }
        budget.checkpoint();
        if (phase == Phase.SUPPLY) {
            if (!supply.settled()) {
                if (!supply.step()) return false;
                if (supply.blocked()) return finish(true);
                // Give a physical proposal a chance to borrow the completed
                // bounds before releasing them to run exact elimination.
                return false;
            }
            budget.charge(1);
            singleSourceLimit = supply.singleSourceLimit();
            boundedInputsOnly = supply.boundedInputsOnly();
            supply.close();
            supply = null;
            // An ephemeral domain has no later order to borrow this basis.
            // Verified price receipts can still feed this order's allocation.
            if (compiler.lifetime == GraphCompiler.Lifetime.ORDER) return beginElimination();
            phase = Phase.LOOKUP;
            probe = compiler.conservation.lookup(target, excluded, budget);
        }
        if (phase == Phase.LOOKUP) return borrowBasis();
        if (phase == Phase.MATCH) return matchBasis();
        if (phase == Phase.MATRIX) {
            if (elimination == null) {
                if (!tryWorkspace(validationBytes())) return finish(false);
                elimination = new ConservationElimination(keys.size(), budget);
            }
            if (index < recipes.size()) return buildRow();
            budget.charge(1);
            phase = Phase.REDUCE;
        }
        if (phase == Phase.REDUCE) {
            if (!elimination.step()) return false;
            basis = elimination.basis();
            if (basis == null) return finish(false);
            if (probe != null) budget.prepareCache("conservation_basis", () -> capture = probe.retain(keys, basis));
            probe = null;
            if (capture == null) beginValidation();
            else {
                phase = Phase.RETAIN;
                return false;
            }
        }
        if (phase == Phase.RETAIN) {
            if (!capture.step(budget)) return false;
            capture = null;
            beginValidation();
        }
        if (phase == Phase.SIGNS || phase == Phase.SUPPORT) return indexRays();
        return validate();
    }

    private boolean buildRow() {
        var recipe = recipes.get(index);
        if (outputs == null) {
            budget.charge(1);
            outputs = recipe.outputs().keySet().iterator();
            inputs = recipe.inputs().keySet().iterator();
            if (budget.yieldRequested()) return false;
        }
        while (outputs.hasNext() || inputs.hasNext()) {
            budget.charge(1);
            boolean out = outputs.hasNext();
            var key = out ? outputs.next() : inputs.next();
            if ((out || !recipe.outputs().containsKey(key)) &&
                    !elimination.add(ids.get(key), RecipeCountModel.delta(recipe, key))) return finish(false);
            if (budget.yieldRequested()) return false;
        }
        elimination.endRow();
        inputs = outputs = null;
        index++;
        return false;
    }

    private boolean borrowBasis() {
        try {
            if (!probe.step()) return false;
            cached = probe.basis();
            if (cached == null || cached.columns() != keys.size()) return beginElimination();
            if (probe.overlap()) {
                // A mixed basis can rely on the target's position. Trying just
                // its positive rows first would spend real work before a miss.
                if (!cached.portable()) return beginElimination();
                long bytes = 16L + 4L * keys.size();
                if (!tryWorkspace(bytes)) return beginElimination();
                matchBytes = bytes;
                remap = new int[keys.size()];
            }
            index = 0;
            phase = Phase.MATCH;
            return false;
        } catch (RuntimeException failure) {
            probe.close();
            probe = null;
            budget.failedLookup("conservation_basis", failure);
            return beginElimination();
        }
    }

    private boolean matchBasis() {
        try {
            while (index < keys.size()) {
                budget.cacheScan();
                K key = cached.key(index);
                if (remap == null) {
                    if (!Objects.equals(keys.get(index), key)) return beginElimination();
                } else {
                    Integer current = ids.get(key);
                    if (current == null) return beginElimination();
                    remap[index] = current;
                    if (Objects.equals(key, target)) targetColumn = index;
                }
                index++;
                if (budget.yieldRequested()) return false;
            }
        } catch (RuntimeException failure) {
            budget.failedLookup("conservation_basis", failure);
            return beginElimination();
        }
        // Rows remain owned by the compiler. Only the live validation vector,
        // the positive-row index and an optional permutation are order-local.
        if (!tryWorkspace(validationBytes())) return beginElimination();
        beginValidation();
        return false;
    }

    private boolean beginElimination() {
        cached = null;
        remap = null;
        budget.release(matchBytes);
        memory -= matchBytes;
        matchBytes = 0;
        index = 0;
        phase = Phase.MATRIX;
        return false;
    }

    private long validationBytes() { return 128L + 4L * keys.size(); }

    // Scheduling estimate only. Actual cells and fill are admitted on demand.
    long workspaceBytes() {
        long matrix = ConservationElimination.estimate(keys.size(), recipes.size(), matrixPorts);
        return matrix > Long.MAX_VALUE - validationBytes() ? Long.MAX_VALUE : matrix + validationBytes();
    }

    private boolean tryWorkspace(long workspace) {
        if (!budget.tryReserveSpare(workspace)) return false;
        memory += workspace;
        return true;
    }

    private int rows() { return cached == null ? basis.size() : cached.rows(); }

    private ConservationRay row(int r) {
        return cached == null ? basis.get(r) : cached.row(r);
    }

    private int position(ConservationRay row, int at) {
        int column = row.column(at);
        return remap == null ? column : remap[column];
    }

    private void beginValidation() {
        if (remap == null) targetColumn = ids.get(target);
        positive = new int[keys.size()];
        phase = Phase.SIGNS;
        index = entry = 0;
    }

    private boolean indexRays() {
        if (index == rows()) {
            index = 0;
            phase = Phase.COPY;
            return false;
        }
        var row = row(index);
        while (entry < row.size()) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            int sign = row.weight(entry).signum();
            if (phase == Phase.SIGNS) {
                if (sign < 0) {
                    index++;
                    entry = 0;
                    return false;
                }
            } else {
                int key = position(row, entry);
                if (positive[key] == 0) positive[key] = index + 1;
            }
            entry++;
            if (budget.yieldRequested()) return false;
        }
        if (phase == Phase.SIGNS) phase = Phase.SUPPORT;
        else {
            phase = Phase.SIGNS;
            index++;
        }
        entry = 0;
        return false;
    }

    private boolean validate() {
        if (index == rows()) return finish(false);
        var source = row(index);
        if (phase == Phase.COPY) {
            if (vector == null) {
                vector = new LinkedHashMap<>();
                negate = source.get(targetColumn).signum() < 0;
                growth = 0;
                entry = 0;
            }
            while (entry < source.size()) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                var weight = source.weight(entry);
                growth += 144L + ConservationElimination.extra(weight);
                if (!fitVector()) return skip();
                vector.put(keys.get(position(source, entry++)), negate ? weight.negate() : weight);
                if (budget.yieldRequested()) return false;
            }
            phase = Phase.VALIDATE;
            coordinate = entry = 0;
        }
        // A nonnegative repair cannot create another negative coefficient.
        // Mixed-sign vectors are only borrowed in identical column order.
        while (coordinate < source.size()) {
            if (ray == 0) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                int key = position(source, coordinate);
                var current = vector.get(keys.get(key));
                if (current.signum() >= 0) {
                    coordinate++;
                    if (budget.yieldRequested()) return false;
                    continue;
                }
                ray = positive[key];
                if (ray == 0) return skip();
                copies = CheckedAmounts.ceilDiv(current.negate(), row(ray - 1).get(key));
                entry = 0;
            }
            var repair = row(ray - 1);
            while (entry < repair.size()) {
                var key = keys.get(position(repair, entry));
                var old = vector.get(key);
                var weight = repair.weight(entry);
                budget.operation(PlanningBudget.Operation.INTEGER, Math.max(copies.bitLength(), weight.bitLength()));
                var next = weight.multiply(copies);
                if (old != null) next = next.add(old);
                growth += ConservationElimination.extra(next) + (old == null ? 144L : -ConservationElimination.extra(old));
                if (!fitVector()) return skip();
                vector.put(key, next);
                entry++;
                if (budget.yieldRequested()) return false;
            }
            ray = 0;
            coordinate++;
        }
        if (original == null) {
            var query = new ResourceProof.Query<>(stock, external, this::goal, excluded, compiler.quantityReceipts);
            original = new ResourceProof<>(query, recipes, vector, budget);
        }
        if (!original.step()) return false;
        boolean valid = original.valid();
        original = null;
        if (!valid) return skip();
        return finish(true);
    }

    private boolean fitVector() {
        if (growth <= scratch) return true;
        if (!budget.tryReserveSpare(growth - scratch)) return false;
        memory += growth - scratch;
        scratch = growth;
        return true;
    }

    private boolean skip() {
        index++;
        ray = 0;
        vector = null;
        phase = Phase.COPY;
        return false;
    }

    private BigInteger goal(K key) {
        BigInteger value = BigInteger.valueOf(goals.getOrDefault(key, 0L));
        return key.equals(target) ? value.add(amount) : value;
    }

    SupplySchedule<K> takeProposal(boolean forceCraft) {
        return supply == null ? null : supply.takeProposal(compiler, target, amount, excluded, forceCraft);
    }

    private boolean finish(boolean value) {
        blocked = value;
        phase = Phase.DONE;
        close();
        return true;
    }

    @Override
    public void close() {
        if (supply != null) supply.close();
        supply = null;
        if (building != null) building.close();
        building = null;
        if (balance != null) balance.close();
        balance = null;
        ports = null;
        ids = null;
        keys = null;
        if (probe != null) { probe.close(); probe = null; }
        if (capture != null) capture.close();
        capture = null;
        if (elimination != null) elimination.close();
        elimination = null;
        inputs = outputs = null;
        positive = remap = null;
        cached = null;
        basis = null;
        if (original != null) original.close();
        original = null;
        vector = null;
        budget.release(memory);
        memory = 0;
    }

    boolean eliminating() {
        // A deferred elimination cannot hold back the sparse bounds.
        // Wake a competing search only once this pass entered the matrix.
        return phase == Phase.MATRIX && elimination != null || phase == Phase.REDUCE;
    }

    boolean readyForElimination() {
        return phase == Phase.SUPPLY && supply.settled();
    }

    // A finite target bound gets its normal priority. More reactions than
    // material balances guarantee a nontrivial right nullspace, not feasible
    // counts. Give sparse propagation a turn before exact elimination when
    // activation bounded some inputs but left the target open. If no
    // finite input bound propagated, keep conservation first.
    boolean deferForCountBounds() {
        return phase == Phase.MATRIX && elimination == null && !external.contains(target) &&
                boundedInputsOnly && recipes.size() > keys.size() &&
                budget.availableBytes() - RecipeCountModel.BASE_WORKSPACE >= workspaceBytes();
    }

    boolean blocked() {
        if (phase != Phase.DONE) throw new IllegalStateException("Quantity analysis is incomplete");
        return blocked;
    }
}
