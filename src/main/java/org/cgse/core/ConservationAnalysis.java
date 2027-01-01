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
    private List<BigInteger[]> basis;
    private List<K> keys;
    private BigInteger[][] matrix;
    private Iterator<K> inputs, outputs;
    private int filled;
    private int[] positive, remap;
    private ConservationCache<K>.Probe probe;
    private ConservationKernel<K> cached;
    private ConservationKernel.Capture<K> capture;
    private enum Phase { INDEX, SUPPLY, LOOKUP, MATCH, MATRIX, REDUCE, RETAIN, SIGNS, SUPPORT, COPY, VALIDATE, DONE }
    private Phase phase = Phase.INDEX;
    private ConservationElimination elimination;
    private BigInteger[] vector;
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
            if (matrix == null) {
                if (workspaceBytes() > budget.availableBytes() || !tryWorkspace(fixedBytes())) return finish(false);
                matrix = new BigInteger[recipes.size()][];
            }
            if (index < recipes.size()) return buildRow();
            budget.charge(1);
            elimination = new ConservationElimination(matrix, keys.size(), budget);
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
        if (matrix[index] == null) {
            budget.charge(1);
            if (!tryWorkspace(ConservationElimination.rowBytes(keys.size(), ports(recipe)))) return finish(false);
            matrix[index] = new BigInteger[keys.size()];
            filled = 0;
            outputs = recipe.outputs().keySet().iterator();
            inputs = recipe.inputs().keySet().iterator();
            if (budget.yieldRequested()) return false;
        }
        var row = matrix[index];
        if (filled < row.length) {
            filled = ConservationElimination.initialize(row, filled, budget);
            if (filled != row.length || budget.yieldRequested()) return false;
        }
        while (outputs.hasNext() || inputs.hasNext()) {
            budget.charge(1);
            var key = outputs.hasNext() ? outputs.next() : inputs.next();
            row[ids.get(key)] = RecipeCountModel.delta(recipe, key);
            if (budget.yieldRequested()) return false;
        }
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
                    remap[current] = index;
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

    private long validationBytes() {
        return 32L + 4L * keys.size() + ConservationElimination.vectorBytes(keys.size());
    }

    private long fixedBytes() {
        long rows = recipes.size();
        return 128L + 8L * rows + 4L * Math.min(rows, keys.size()) + validationBytes();
    }

    private static long ports(GraphRecipe<?> recipe) {
        return recipe.outputs().size() + (long) recipe.inputs().size();
    }

    long workspaceBytes() {
        long fixed = fixedBytes();
        long rowBytes = ConservationElimination.rowBytes(keys.size(), 0);
        if (recipes.size() > (Long.MAX_VALUE - fixed) / rowBytes) return Long.MAX_VALUE;
        long arrays = fixed + recipes.size() * rowBytes;
        long coefficient = ConservationElimination.COEFFICIENT_BYTES;
        return matrixPorts > (Long.MAX_VALUE - arrays) / coefficient ? Long.MAX_VALUE : arrays + matrixPorts * coefficient;
    }

    // Charge rows only as they are built. If a sibling consumes the remaining
    // room, discard this partial matrix without exporting a proof.
    private boolean tryWorkspace(long workspace) {
        if (!budget.tryReserveSpare(workspace)) return false;
        memory += workspace;
        return true;
    }

    private int rows() { return cached == null ? basis.size() : cached.rows(); }

    private BigInteger value(int row, int column) {
        if (cached == null) return basis.get(row)[column];
        return cached.value(row, remap == null ? column : remap[column]);
    }

    private void beginValidation() {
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
        while (entry < keys.size()) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            int sign = value(index, entry).signum();
            if (phase == Phase.SIGNS) {
                if (sign < 0) {
                    index++;
                    entry = 0;
                    return false;
                }
            } else if (sign > 0 && positive[entry] == 0) positive[entry] = index + 1;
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
        if (phase == Phase.COPY) {
            if (vector == null) {
                if (index == rows()) return finish(false);
                vector = new BigInteger[keys.size()];
                negate = value(index, ids.get(target)).signum() < 0;
                growth = 0;
                entry = 0;
            }
            while (entry < vector.length) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                var weight = value(index, entry);
                vector[entry] = negate ? weight.negate() : weight;
                growth += ConservationElimination.extra(vector[entry++]);
                if (budget.yieldRequested()) return false;
            }
            index++;
            if (!fitVector()) return skip();
            phase = Phase.VALIDATE;
            coordinate = entry = 0;
        }
        // Once a coordinate is nonnegative, no nonnegative repair can
        // decrease it. The complete deficit is evaluated after all repairs.
        while (coordinate < vector.length) {
            if (ray == 0) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                if (vector[coordinate].signum() >= 0) {
                    coordinate++;
                    if (budget.yieldRequested()) return false;
                    continue;
                }
                ray = positive[coordinate];
                if (ray == 0) return skip();
                copies = CheckedAmounts.ceilDiv(vector[coordinate].negate(), value(ray - 1, coordinate));
                entry = 0;
            }
            while (entry < vector.length) {
                budget.operation(PlanningBudget.Operation.INTEGER, Math.max(copies.bitLength(), value(ray - 1, entry).bitLength()));
                BigInteger old = vector[entry];
                BigInteger value = old.add(value(ray - 1, entry).multiply(copies));
                growth += ConservationElimination.extra(value) - ConservationElimination.extra(old);
                if (!fitVector()) return skip();
                vector[entry++] = value;
                if (budget.yieldRequested()) return false;
            }
            ray = 0;
            coordinate++;
        }
        if (original == null) {
            var query = new ResourceProof.Query<>(stock, external, this::goal, excluded, compiler.quantityReceipts);
            original = new ResourceProof<>(query, recipes, keys, ids, vector, budget);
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
        matrix = null;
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
        return phase == Phase.MATRIX && matrix != null || phase == Phase.REDUCE;
    }

    boolean readyForElimination() {
        return phase == Phase.SUPPLY && supply.settled();
    }

    // A finite target bound gets its normal priority. More reactions than
    // material balances guarantee a nontrivial right nullspace, not feasible
    // counts. Give sparse propagation a turn before dense elimination when
    // activation bounded some inputs but left the target open. If no
    // finite input bound propagated, keep conservation first.
    boolean deferForCountBounds() {
        return phase == Phase.MATRIX && matrix == null && !external.contains(target) &&
                boundedInputsOnly && recipes.size() > keys.size() &&
                budget.availableBytes() - RecipeCountModel.BASE_WORKSPACE >= workspaceBytes();
    }

    boolean blocked() {
        if (phase != Phase.DONE) throw new IllegalStateException("Quantity analysis is incomplete");
        return blocked;
    }
}
