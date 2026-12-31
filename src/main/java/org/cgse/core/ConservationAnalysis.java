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
    private int[] credited, supplied;
    private ResourceBalance<K> balance;
    private final Map<K, BigInteger> upper = new HashMap<>(), produced = new HashMap<>();
    private final ArrayDeque<Integer> ready = new ArrayDeque<>();
    private List<SupplySchedule.Source<K>> activated;
    private long sourceBytes;
    private int remaining, start;
    private List<BigInteger[]> basis;
    private List<K> keys;
    private BigInteger[][] matrix;
    private int[] positive, remap;
    private ConservationKernel<K> cached;
    private ConservationKernel.Capture<K> capture;
    private enum Phase { INDEX, SUPPLY, MATCH, MATRIX, REDUCE, RETAIN, SIGNS, SUPPORT, COPY, VALIDATE, DONE }
    private Phase phase = Phase.INDEX;
    private ConservationElimination elimination;
    private BigInteger[] vector;
    private int ray;
    private BigInteger copies;
    private int index, coordinate, entry;
    private ResourceProof<K> original;
    private long growth, scratch;
    private boolean blocked, coproduct;
    private BigInteger largestOutput = BigInteger.ZERO;

    private boolean negate;
    private long memory, matchBytes, matrixPorts;

    /** A stock view can select only one sole-output producer per key.
     * This is local to those views. A mixture can still fund the request. */
    boolean needsMultipleSources(boolean forceCraft) {
        if (coproduct || !upper.containsKey(target) || !produced.containsKey(target)) return false;
        BigInteger demand = goal(target).subtract(PlanningInventory.exactAmount(stock, target));
        return largestOutput.compareTo(forceCraft ? demand.max(amount) : demand) < 0;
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
        goals = new LinkedHashMap<>(required);
        // Keep delivery separate from a same-key seed, without long addition.
        this.target = target;
        this.amount = BigInteger.valueOf(amount);
    }

    void prices(List<QuantityReceipts.Term<K>> hint) {
        if (hint != null) balance = new ResourceBalance<>(hint,
                key -> PlanningInventory.exactAmount(stock, key), this::goal, budget);
    }

    /** Preserve the compiler-owned index. The counters consumed by
     * propagation are always private to the current stock snapshot. */
    private boolean bind() {
        if (ports != null) return true;
        if (building == null) {
            if (recipes == compiler.catalog() && excluded.isEmpty()) {
                ports = compiler.quantityReceipts.ports(target, budget);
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
            if (recipes == compiler.catalog() && excluded.isEmpty()) {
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
        reserve(128L + 40L * recipes.size() + 4L * keys.size());
        credited = new int[keys.size()];
        supplied = new int[recipes.size()];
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
            budget.check();
            // A required key can be absent from every recipe. It must
            // still be supplied, but is not a column of the cached kernel.
            for (K key : goals.keySet()) if (!ids.containsKey(key) && !external.contains(key)
                    && PlanningInventory.exactAmount(stock, key).compareTo(goal(key)) < 0) return finish(true);
            for (K key : keys) if (ports.producers(ids.get(key)) == 0 && !external.contains(key)
                    && publish(key, PlanningInventory.exactAmount(stock, key))) return finish(true);
            // The activation trace is optional. A missing trace may only
            // decline the schedule proposal, never the upper bound itself.
            if (!ready.isEmpty() && goals.isEmpty()) {
                long bytes = 128L + 96L * recipes.size();
                if (budget.tryReserveSpare(bytes)) {
                    sourceBytes = bytes;
                    activated = new ArrayList<>();
                }
            }
            phase = Phase.SUPPLY;
            return false;
        }
        if (phase == Phase.SUPPLY || phase == Phase.MATRIX) budget.check();
        else budget.checkpoint();
        if (phase == Phase.SUPPLY) {
            if (!ready.isEmpty()) {
                if (activated != null && remaining == 0) {
                    remaining = ready.size();
                    start = activated.size();
                }
                if (activated != null) remaining--;
                GraphRecipe<K> recipe = recipes.get(ready.removeFirst());
                BigInteger runs = null;
                for (var input : recipe.inputs().entrySet()) {
                    budget.check();
                    long consumed = input.getValue() - recipe.configurationInputs().getOrDefault(input.getKey(), 0L);
                    if (consumed == 0) continue;
                    BigInteger bound = upper.get(input.getKey()).divide(BigInteger.valueOf(consumed));
                    runs = runs == null ? bound : runs.min(bound);
                }
                // No consumed inputs means unbounded production in this relaxation.
                if (runs == null) return false;
                if (activated != null && runs.signum() > 0 && recipe.configurationInputs().isEmpty())
                    activated.add(new SupplySchedule.Source<>(recipe, runs, start));
                for (var output : recipe.outputs().entrySet()) {
                    budget.check();
                    K key = output.getKey();
                    BigInteger bound = runs.multiply(BigInteger.valueOf(output.getValue()));
                    produced.merge(key, bound, BigInteger::add);
                    if (key.equals(target)) {
                        largestOutput = largestOutput.max(bound);
                        coproduct |= recipe.outputs().size() != 1;
                    }
                    int material = ids.get(key);
                    if (++credited[material] == ports.producers(material) && !external.contains(key)
                            && publish(key, produced.get(key).add(PlanningInventory.exactAmount(stock, key))))
                        return finish(true);
                }
                return false;
            }
            releaseSources();
            return borrowBasis();
        }
        if (phase == Phase.MATCH) return matchBasis();
        if (phase == Phase.MATRIX) {
            if (matrix == null) {
                if (workspaceBytes() > budget.availableBytes() || !tryWorkspace(fixedBytes())) return finish(false);
                matrix = new BigInteger[recipes.size()][];
            }
            if (index < recipes.size()) {
                GraphRecipe<K> recipe = recipes.get(index);
                if (!tryWorkspace(ConservationElimination.rowBytes(keys.size(), ports(recipe)))) return finish(false);
                budget.operations(PlanningBudget.Operation.SCAN, 0, keys.size());
                BigInteger[] values = matrix[index] = new BigInteger[keys.size()];
                Arrays.fill(values, BigInteger.ZERO);
                index++;
                for (K key : recipe.outputs().keySet()) {
                    budget.check();
                    values[ids.get(key)] = RecipeCountModel.delta(recipe, key);
                }
                for (K key : recipe.inputs().keySet()) {
                    budget.check();
                    values[ids.get(key)] = RecipeCountModel.delta(recipe, key);
                }
                return false;
            }
            elimination = new ConservationElimination(matrix, keys.size(), budget);
            phase = Phase.REDUCE;
        }
        if (phase == Phase.REDUCE) {
            if (!elimination.step()) return false;
            basis = elimination.basis();
            if (basis == null) return finish(false);
            budget.prepareCache("conservation_basis", () -> {
                budget.cacheScan();
                capture = compiler.retainBasis(target, excluded, keys, basis);
            });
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

    private boolean borrowBasis() {
        try {
            budget.cacheScan();
            cached = compiler.conservationBasis(target, excluded);
            if (cached == null) {
                // A mixed basis can rely on the target's position. Trying just
                // its positive rows first would spend real work before a miss.
                budget.cacheScan();
                cached = compiler.conservationDonor(excluded);
                if (cached == null || !cached.portable()) return beginElimination();
                if (cached.columns() != keys.size()) return beginElimination();
                long bytes = 16L + 4L * keys.size();
                if (!tryWorkspace(bytes)) return beginElimination();
                matchBytes = bytes;
                remap = new int[keys.size()];
            } else if (cached.columns() != keys.size()) return beginElimination();
            index = 0;
            phase = Phase.MATCH;
            return false;
        } catch (RuntimeException failure) {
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

    // A finite upper bound is usable as soon as every producer
    // contributed. Later consumers cannot increase that supply.
    private boolean publish(K key, BigInteger value) {
        if (value.compareTo(goal(key)) < 0) return true;
        upper.put(key, value);
        var consumers = ports.consumers(ids.get(key));
        if (consumers != null) for (int i = 0; i < consumers.size(); i++) {
            int consumer = consumers.get(i);
            if (++supplied[consumer] == ports.dependencies(consumer)) ready.add(consumer);
        }
        return false;
    }

    SupplySchedule<K> takeProposal(boolean forceCraft) {
        if (activated == null || phase != Phase.SUPPLY || !ready.isEmpty() || activated.isEmpty()) return null;
        // A finite prefix can feed a terminal whose other producers
        // remain unbounded. This is a candidate, never a proof of capacity.
        List<GraphRecipe<K>> exits = upper.containsKey(target) || produced.containsKey(target)
                ? List.of() : compiler.producers(target);
        if (activated.size() + exits.size() < 2) return null;
        long bytes = 512L + 192L * ids.size() + 400L * ((long) activated.size() + exits.size());
        if (!budget.tryReserveSpare(bytes)) return null;
        BigInteger required = forceCraft ? amount.add(PlanningInventory.exactAmount(stock, target)) : amount;
        var schedule = new SupplySchedule<>(activated, upper, produced, exits, excluded,
                stock, target, required, budget, bytes + sourceBytes);
        sourceBytes = 0;
        activated = null;
        return schedule;
    }

    private void releaseSources() {
        activated = null;
        budget.release(sourceBytes);
        sourceBytes = 0;
    }

    private void reserve(long bytes) {
        budget.reserve(bytes);
        memory += bytes;
    }

    private boolean finish(boolean value) {
        blocked = value;
        phase = Phase.DONE;
        close();
        return true;
    }

    @Override
    public void close() {
        releaseSources();
        if (building != null) building.close();
        building = null;
        balance = null;
        ports = null;
        ids = null;
        keys = null;
        credited = supplied = null;
        if (capture != null) capture.close();
        capture = null;
        if (elimination != null) elimination.close();
        elimination = null;
        matrix = null;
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
        return phase == Phase.SUPPLY && ready.isEmpty();
    }

    // A finite target bound gets its normal priority. More reactions than
    // material balances guarantee a nontrivial right nullspace, not feasible
    // counts. Give sparse propagation a turn before dense elimination when
    // activation bounded some inputs but left the target open. If no
    // finite input bound propagated, keep conservation first.
    boolean deferForCountBounds() {
        return phase == Phase.MATRIX && matrix == null && !external.contains(target) &&
                !upper.isEmpty() && !upper.containsKey(target) && recipes.size() > keys.size() &&
                budget.availableBytes() - RecipeCountModel.BASE_WORKSPACE >= workspaceBytes();
    }

    boolean blocked() {
        if (phase != Phase.DONE) throw new IllegalStateException("Quantity analysis is incomplete");
        return blocked;
    }
}
