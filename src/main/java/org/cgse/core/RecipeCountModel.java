// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Sparse state equation of a backward closure, including every source. */
final class RecipeCountModel<K> extends CountScheduleInput<K> {
    // Model shell and collection headers. Closure traversal and live sparse
    // rows are charged separately, on both fresh and cached models.
    static final long BASE_WORKSPACE = 1024L;

    // Producer ordinals belong to this exact ordered source catalog. A
    // terminal, regional or funded projection has no authority to export them.
    List<GraphRecipe<K>> sourceCatalog;
    Object sourceScope;
    // Only graph-derived models own the complete binding domain. Pure row
    // relaxations (Region and forShell) never authorize physical replay.
    GraphCompiler.CountClosure<K> closure;
    List<GraphRecipe<K>> verificationRecipes;
    Set<String> verificationExcluded = Set.of();
    final Map<K, Integer> ids;
    final Map<K, BigInteger> productionGoals = new LinkedHashMap<>();
    // Count both sides of a returned input, even when its net row cancels.
    // The closure already paid for this pass. Branches must not rescan it.
    final long incidences;
    final CountBranchRows.Materials materials = new CountBranchRows.Materials();
    final List<ExactLinearProgram.Constraint> constraints = materials;
    final CountBranchRows.Identities<K> identities = new CountBranchRows.Identities<>();
    volatile long identityBytes;
    final List<K> rowKeys = new ArrayList<>();
    CountRecoveryTemplates<K> recoveryTemplates;
    CountRowTemplates rowTemplates;

    CatalogIndex<K> derivedIndex(List<GraphRecipe<K>> recipes) {
        return new CatalogIndex<>(recipes, graphMode, verificationRecipes == null ? recipes : verificationRecipes);
    }

    private void attach(GraphCompiler<K> compiler, Set<String> excluded) {
        verificationRecipes = compiler.verificationCatalog();
        graphMode = compiler.mode();
        verificationExcluded = excluded;
        recoveryTemplates = compiler.recoveryTemplates;
        rowTemplates = compiler.rowTemplates;
    }

    static <K> RecipeCountModel<K> create(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock,
                                          Map<K, Long> seeds, Set<K> external, Set<String> excluded, boolean force,
                                          PlanningBudget budget) {
        // Sparse preprocessing is sized by incidences, independently of the
        // much smaller dense-simplex limits in the integer branch strategy.
        return create(compiler, target, amount, stock, seeds, external, excluded, force, budget, false);
    }

    static <K> RecipeCountModel<K> forBounds(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock,
                                             Map<K, Long> seeds, Set<K> external, Set<String> excluded, PlanningBudget budget) {
        return create(compiler, target, amount, stock, seeds, external, excluded, false, budget);
    }

    static <K> RecipeCountModel<K> forProofs(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock,
                                             Map<K, Long> seeds, Set<K> external, Set<String> excluded, boolean force,
                                             PlanningBudget budget) {
        return create(compiler, target, amount, stock, seeds, external, excluded, force, budget);
    }

    /** Positive-only terminal proposal over the original physical bindings.
     * Supplied inputs terminate discovery but do not replace target production. */
    static <K> RecipeCountModel<K> terminalProposal(GraphCompiler<K> compiler, K target, long amount,
                                                   Map<K, Long> stock, Map<K, Long> seeds, Set<K> supplied,
                                                   Set<String> excluded, boolean force, PlanningBudget budget) {
        return create(compiler, target, amount, stock, seeds, supplied, excluded, force, budget, true);
    }

    private static <K> RecipeCountModel<K> create(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock,
                                                  Map<K, Long> seeds, Set<K> external, Set<String> excluded, boolean force,
                                                  PlanningBudget budget, boolean terminal) {
        try (var work = new CountModelCompilation<>(compiler, target, amount, stock, seeds, external, excluded,
                force, terminal, budget)) {
            while (!work.step()) { /* Synchronous users drain the same builder. */ }
            return work.take();
        }
    }

    static <K> RecipeCountModel<K> admit(GraphCompiler<K> compiler, GraphCompiler.CountClosure<K> closure,
                                         K target, long amount, Map<K, Long> stock, Map<K, Long> seeds,
                                         Set<K> external, Set<String> excluded, boolean force, boolean terminal,
                                         PlanningBudget budget) {
        // Active requests own the same sparse allowance even when immutable
        // rows are borrowed. Eviction cannot change their admission.
        long fixed = BASE_WORKSPACE + 96L * (1L + seeds.size() + closure.recipes().size()) +
                384L * closure.keys().size();
        if (closure.incidences() > (Long.MAX_VALUE - fixed) / 128L) return null;
        long bytes = fixed + 128L * closure.incidences();
        if (force) {
            var goal = PlanningInventory.exactAmount(seeds, target).add(BigInteger.valueOf(amount));
            long extra = productionBytes(closure.recipes().size(), PlanningInventory.exactAmount(stock, target),
                    amount, goal, external.contains(target));
            if (bytes > Long.MAX_VALUE - extra) return null;
            bytes += extra;
        }
        if (!budget.tryReserve(bytes)) {
            budget.note("count_model", "skipped; sparse_bytes=" + bytes + "; insufficient memory");
            return null;
        }
        try {
            var model = new RecipeCountModel<>(closure.recipes(), closure.keys(), stock, external, budget,
                    Map.of(), closure.incidences(), closure.ids());
            model.closure = closure;
            model.attach(compiler, excluded);
            if (!terminal) {
                model.sourceCatalog = compiler.catalog();
                model.sourceScope = compiler.sourceScope;
            }
            model.memory = bytes;
            bytes = 0;
            return model;
        } finally { budget.release(bytes); }
    }

    /** A selected region is a local relaxation. Keep upstream ports and projected
     * co-products in the physical key table. Materialize only constrained rows,
     * in their original order. A declined allocation yields no proof. */
    static final class Region<K> implements AutoCloseable {
        private final List<GraphRecipe<K>> recipes;
        private final Map<K, BigInteger> goals;
        private final Map<K, Long> stock;
        private final Set<K> external;
        private final PlanningBudget budget;
        private final Map<K, Integer> ids = new LinkedHashMap<>();
        private final List<K> keys = new ArrayList<>();
        private final Set<K> supplied = new LinkedHashSet<>();
        private final BitSet produced = new BitSet(), consumed = new BitSet();
        private final List<ExactLinearProgram.RowBuilder> rows = new ArrayList<>();
        // Index ports, open rows, append coefficients, freeze. Each cursor
        // owns its iteration state so migration never restarts a large row.
        private int phase, position;
        private Iterator<K> ports;
        private boolean outputs;
        private long bytes, entries;
        private RecipeCountModel<K> result;
        private boolean finiteInputs;
        private BigInteger residual = BigInteger.ZERO, cost = BigInteger.ZERO;
        private boolean conserved = true;

        // The sum of the active balance rows is itself a valid row.
        // If no nonnegative firing can raise this sum of resources,
        // their total shortfall cannot be repaired within this opening.
        // Accumulate while visiting the original sparse terms. Dropped
        // rows (including external supply) must not enter either sum.
        boolean aggregateConflict() {
            return result != null && finiteInputs && conserved && residual.signum() < 0;
        }

        /** A funded region has an explicit opening box. Raw ports are
         * constrained too, except those explicitly supplied by the host. */
        Region<K> retainInputBounds() {
            if (phase != 0) throw new IllegalStateException("Region already indexed");
            finiteInputs = true;
            return this;
        }

        Region(List<GraphRecipe<K>> recipes, Map<K, BigInteger> goals, Map<K, Long> stock,
               Set<K> external, PlanningBudget budget) {
            this.recipes = recipes;
            this.goals = goals;
            this.stock = stock;
            this.external = external;
            this.budget = budget;
        }

        boolean step() {
            if (phase == 0) {
                if (!allocate(1024L + 96L * (goals.size() + (long) external.size()))) return true;
                supplied.addAll(external);
                phase = 1;
            }
            do {
                if (phase == 1 || phase == 3) {
                    if (position == recipes.size()) {
                        if (phase == 3) result = new RecipeCountModel<>(this);
                        phase++;
                        position = 0;
                        continue;
                    }
                    var recipe = recipes.get(position);
                    if (ports == null) {
                        budget.charge(1);
                        if (phase == 1) entries += recipe.inputs().size() + (long) recipe.outputs().size();
                        ports = recipe.inputs().keySet().iterator();
                    }
                    if (!outputs && !ports.hasNext()) {
                        outputs = true;
                        ports = recipe.outputs().keySet().iterator();
                    }
                    if (ports.hasNext()) {
                        K key = ports.next();
                        if (phase == 1) {
                            if (!index(key, outputs ? produced : consumed)) return true;
                        } else if ((!outputs || !recipe.inputs().containsKey(key)) && !add(recipe, key)) return true;
                        continue;
                    }
                    if (finiteInputs && phase == 3 && conserved) {
                        conserved = cost.signum() >= 0;
                        cost = BigInteger.ZERO;
                    }
                    ports = null;
                    outputs = false;
                } else {
                    if (position == keys.size()) {
                        if (phase == 4) return true;
                        phase++;
                        position = 0;
                        continue;
                    }
                    K key = keys.get(position);
                    budget.charge(1);
                    if (phase == 2) {
                        if (!finiteInputs && !produced.get(position)) supplied.add(key);
                        boolean active = !supplied.contains(key) && (consumed.get(position)
                                || goals.getOrDefault(key, BigInteger.ZERO).signum() > 0);
                        if (active && !allocate(224)) return true;
                        rows.add(active ? new ExactLinearProgram.RowBuilder() : null);
                    } else if (rows.get(position) != null) {
                        var available = PlanningInventory.exactAmount(stock, key).subtract(result.goal(key));
                        result.constraints.add(rows.get(position).build(available));
                        if (finiteInputs && conserved) residual = residual.add(available);
                        result.rowKeys.add(key);
                    }
                }
                position++;
            } while (!budget.yieldRequested());
            return false;
        }

        private boolean allocate(long amount) {
            if (!budget.tryReserve(amount)) return false;
            bytes += amount;
            return true;
        }

        private boolean index(K key, BitSet seen) {
            budget.charge(1);
            Integer index = ids.get(key);
            if (index == null) {
                // Ordered id, physical key, optional boundary set and index bits.
                if (!allocate(160)) return false;
                ids.put(key, index = keys.size());
                keys.add(key);
            }
            seen.set(index);
            return true;
        }

        private boolean add(GraphRecipe<K> recipe, K key) {
            budget.charge(1);
            var row = rows.get(ids.get(key));
            if (row == null) return true;
            BigInteger value = coefficient(recipe, key);
            if (value.signum() != 0) {
                if (!allocate(128)) return false;
                if (finiteInputs && conserved) cost = cost.add(value);
                row.add(position, value);
            }
            return true;
        }

        RecipeCountModel<K> take() {
            if (result == null) return null;
            if (position != keys.size() || phase != 4) throw new IllegalStateException("Unfinished region");
            var model = result;
            result = null;
            model.memory = bytes;
            bytes = 0;
            return model;
        }

        @Override
        public void close() {
            budget.release(bytes);
            bytes = 0;
        }
    }

    private RecipeCountModel(Region<K> region) {
        super(region.recipes, Collections.unmodifiableList(region.keys), region.stock,
                Collections.unmodifiableSet(region.supplied), region.budget, region.goals);
        incidences = region.entries;
        ids = Collections.unmodifiableMap(region.ids);
    }

    /** Optional suffix view; the caller checks restored counts and the original execution. */
    static <K> RecipeCountModel<K> forShell(List<GraphRecipe<K>> recipes, Map<K, BigInteger> goals,
                                            Map<K, Long> stock, Set<K> external, PlanningBudget budget) {
        try (var shell = new Shell<>(recipes, goals, stock, external, budget)) {
            while (!shell.step()) { /* Direct model construction without a planner. */ }
            return shell.take();
        }
    }

    /** Build goal-first material coordinates and their sparse rows in the
     * calling turn. A suspended builder owns the reservation until take(). */
    static final class Shell<K> implements AutoCloseable {
        private final PlanningBudget budget;
        private final Map<K, Long> stock;
        private final Set<K> external;
        private final Map<K, BigInteger> goals;
        private final Iterator<GraphRecipe<K>> input;
        private CountShellCompilation<K> boundary;
        private int column;
        private final List<GraphRecipe<K>> recipes = new ArrayList<>();
        private final List<K> keys = new ArrayList<>();
        private final Map<K, Integer> ids = new LinkedHashMap<>();
        private Iterator<Map.Entry<K, BigInteger>> targets;
        private Iterator<Map.Entry<K, Long>> seeds;
        private K target;
        private long amount;
        private Iterator<K> ports;
        private boolean outputs;
        private long bytes, entries;
        private RecipeCountModel<K> model;
        private CountMaterialRows<K> rows;
        private boolean done;

        Shell(RecipeCountModel<K> original, CountShellCompilation<K> boundary) {
            this(original.recipes, boundary.remainingGoals(), original.stock, original.external, original.budget);
            this.boundary = boundary;
        }

        Shell(Collection<GraphRecipe<K>> recipes, Map<K, BigInteger> goals,
              Map<K, Long> stock, Set<K> external, PlanningBudget budget) {
            this.input = recipes.iterator();
            this.goals = goals;
            this.targets = goals.entrySet().iterator();
            this.stock = stock;
            this.external = external;
            this.budget = budget;
        }

        Shell(Collection<GraphRecipe<K>> recipes, K target, long amount, Map<K, Long> seeds,
              Map<K, Long> stock, Set<K> external, PlanningBudget budget) {
            this(recipes, new LinkedHashMap<>(), stock, external, budget);
            this.target = target;
            this.amount = amount;
            this.seeds = seeds.entrySet().iterator();
        }

        private boolean allocate(long size) {
            if (!budget.tryReserve(size)) return false;
            bytes += size;
            return true;
        }

        private boolean index(K key) {
            if (ids.containsKey(key)) return true;
            if (!allocate(256)) return false;
            ids.put(key, keys.size());
            keys.add(key);
            return true;
        }

        boolean step() {
            if (done) return true;
            if (bytes == 0 && !allocate(BASE_WORKSPACE)) return done = true;
            if (seeds != null) {
                while (seeds.hasNext()) {
                    budget.charge(1);
                    var seed = seeds.next();
                    goals.put(seed.getKey(), BigInteger.valueOf(seed.getValue()));
                    if (budget.yieldRequested()) return false;
                }
                goals.merge(target, BigInteger.valueOf(amount), BigInteger::add);
                targets = goals.entrySet().iterator();
                seeds = null;
            }
            while (targets.hasNext()) {
                var entry = targets.next();
                budget.wordOperations(0, 1);
                if (!index(entry.getKey()) || !allocate(64L + (entry.getValue().bitLength() + 7L) / 8)) return done = true;
                if (budget.yieldRequested()) return false;
            }
            while (ports != null || input.hasNext()) {
                if (ports == null) {
                    var recipe = input.next();
                    budget.charge(1);
                    if (boundary != null && boundary.fixed(column++) != null) {
                        if (budget.yieldRequested()) return false;
                        continue;
                    }
                    long count = recipe.inputs().size() + (long) recipe.outputs().size();
                    if (!allocate(256L * (1 + count))) return done = true;
                    entries += count;
                    recipes.add(recipe);
                    ports = recipe.inputs().keySet().iterator();
                    outputs = false;
                }
                if (!ports.hasNext() && !outputs) {
                    outputs = true;
                    ports = recipes.get(recipes.size() - 1).outputs().keySet().iterator();
                }
                if (ports.hasNext()) {
                    budget.wordOperations(0, 1);
                    if (!index(ports.next())) return done = true;
                } else ports = null;
                if (budget.yieldRequested()) return false;
            }
            if (rows == null) {
                model = new RecipeCountModel<>(Collections.unmodifiableList(recipes), Collections.unmodifiableList(keys),
                        stock, external, budget, goals, entries, Collections.unmodifiableMap(ids));
                rows = new CountMaterialRows<>(model, null, null, Map.of(), Set.of());
            }
            return done = rows.step();
        }

        RecipeCountModel<K> take() {
            if (!done) throw new IllegalStateException("Unfinished count model");
            var result = model;
            if (result != null) {
                result.memory = bytes;
                bytes = 0;
                model = null;
            }
            return result;
        }

        @Override public void close() {
            budget.release(bytes);
            bytes = 0;
            rows = null;
            model = null;
            done = true;
        }
    }

    /**
     * Necessary production bound, not permission to execute a turnover loop.
     * Target stock may fund startup, so retaining all of it in the final goal
     * would incorrectly prove valid recycling orders impossible. Every count
     * witness still passes the independent scheduling and candidate checks.
     */
    void requireProduction(K target, long amount) {
        try (var production = new Production(target, amount)) {
            while (!production.step()) { /* Direct bound check. */ }
        }
    }

    final class Production implements AutoCloseable {
        private final K target;
        private final BigInteger demand;
        private final ExactLinearProgram.RowBuilder terms = new ExactLinearProgram.RowBuilder();
        private ExactLinearProgram.RowBuilder gain;
        private CountUnitFlow<K> flow;
        private int column;
        private boolean requireNet, gainPending, done;

        Production(K target, long amount) {
            this.target = target;
            demand = BigInteger.valueOf(amount);
            // An emitter can fund startup but supplies no manufacturing credit.
            if (external.contains(target) || PlanningInventory.exactAmount(stock, target).compareTo(goal(target)) >= 0)
                gain = new ExactLinearProgram.RowBuilder();
            // Stronger net production follows only from a complete unit-flow
            // certificate. General growth or a second flow goal may need to
            // export existing target stock to start up.
            if (amount > 1 && stock.getOrDefault(target, 0L) > 0)
                flow = new CountUnitFlow<>(RecipeCountModel.this, target);
        }

        boolean step() {
            if (done) return true;
            if (flow != null) {
                if (!flow.step()) return false;
                requireNet = flow.required();
                flow.close();
                flow = null;
                if (requireNet && gain == null) gain = new ExactLinearProgram.RowBuilder();
                if (budget.yieldRequested()) return false;
            }
            while (column < recipes.size()) {
                budget.charge(1);
                var recipe = recipes.get(column);
                if (!gainPending) {
                    long output = recipe.executionOutputs().getOrDefault(target, 0L);
                    if (output != 0) terms.add(column, BigInteger.valueOf(output).negate());
                    gainPending = gain != null;
                } else {
                    // delta() omits per-push configuration charges, so this
                    // remains a necessary bound when pushes combine runs.
                    BigInteger value = delta(recipe, target).negate();
                    if (value.signum() != 0) gain.add(column, value);
                    gainPending = false;
                }
                if (!gainPending) column++;
                if (budget.yieldRequested()) return false;
            }
            productionGoals.put(target, demand);
            constraints.add(terms.build(demand.negate()));
            // When stock falls short, the material row already requires gain.
            if (gain != null) constraints.add(gain.build(requireNet ? demand.negate() : BigInteger.ONE.negate()));
            done = true;
            return true;
        }

        @Override public void close() {
            if (flow != null) flow.close();
            flow = null;
            done = true;
        }
    }

    private static long productionBytes(int recipes, BigInteger stock, long amount, BigInteger goal, boolean emitted) {
        boolean gainRow = emitted || stock.compareTo(goal) >= 0 || amount > 1 && stock.signum() > 0;
        return (128L + 96L * recipes) * (gainRow ? 2 : 1);
    }

    private RecipeCountModel(List<GraphRecipe<K>> recipes, List<K> keys, Map<K, Long> stock,
                             Set<K> external, PlanningBudget budget, Map<K, BigInteger> goals, long incidences,
                             Map<K, Integer> ids) {
        super(recipes, keys, stock, external, budget, goals);
        this.incidences = incidences;
        this.ids = ids;
    }

    private RecipeCountModel(RecipeCountModel<K> source, Set<K> relaxed) {
        super(source.recipes, source.keys, source.stock, relaxed, source.budget, Map.of());
        ids = source.ids;
        closure = source.closure;
        incidences = source.incidences;
        graphMode = source.graphMode;
        verificationRecipes = source.verificationRecipes;
        verificationExcluded = source.verificationExcluded;
        recoveryTemplates = source.recoveryTemplates;
        rowTemplates = source.rowTemplates;
        productionGoals.putAll(source.productionGoals);
    }

    interface Preparation<K> extends AutoCloseable {
        boolean step();
        RecipeCountModel<K> take();
        @Override void close();
    }

    /** A proposal can adjust startup goals and rows. Only its private
     * lists and goal table can change. The originals stay with the owner. */
    final class TerminalView implements Preparation<K> {
        private final Set<K> supply;
        private final java.util.function.LongConsumer await;
        private Iterator<Map.Entry<K, BigInteger>> required;
        private RecipeCountModel<K> result;
        private int row;
        private boolean done;

        TerminalView(Set<K> supply) { this(supply, null); }

        TerminalView(Set<K> supply, java.util.function.LongConsumer await) {
            this.supply = supply;
            this.await = await;
        }

        @Override public boolean step() {
            if (done) return true;
            if (result == null) {
                long bytes = 512L + 32L * constraints.size() + 128L * (goals.size() + productionGoals.size());
                if (!budget.tryReserve(bytes)) {
                    if (await == null) return done = true;
                    await.accept(bytes);
                    return false;
                }
                try {
                    result = new RecipeCountModel<>(RecipeCountModel.this, supply);
                    result.memory = bytes;
                    bytes = 0;
                    required = goals.entrySet().iterator();
                } finally { budget.release(bytes); }
            }
            do {
                if (required.hasNext()) {
                    budget.operation(PlanningBudget.Operation.SCAN, 0);
                    var entry = required.next();
                    result.goals.put(entry.getKey(), entry.getValue());
                } else if (row < constraints.size()) {
                    if (row < rowKeys.size()) {
                        K key = rowKeys.get(row);
                        // The goal transfer above is part of this row's
                        // overlay. A removed row is still inspected once.
                        if (goals.containsKey(key)) budget.wordOperations(1, 1);
                        else budget.charge(1);
                        if (!supply.contains(key)) {
                            result.rowKeys.add(key);
                            result.constraints.add(constraints.get(row));
                        }
                    } else {
                        budget.charge(1);
                        result.constraints.add(constraints.get(row));
                    }
                    row++;
                } else return done = true;
            } while (!budget.yieldRequested());
            return false;
        }

        @Override public RecipeCountModel<K> take() {
            if (!done) throw new IllegalStateException("Incomplete terminal view");
            var model = result;
            result = null;
            return model;
        }

        @Override public void close() {
            if (result != null) result.close();
            result = null;
            required = null;
            done = true;
        }
    }

    RecipeCountModel<K> terminalView(Set<K> supply) {
        try (var work = new TerminalView(supply)) {
            while (!work.step()) { /* Direct callers drain the same private overlay. */ }
            return work.take();
        }
    }

    static <K> BigInteger delta(GraphRecipe<K> recipe, K key) {
        return BigInteger.valueOf(change(recipe, key));
    }

    static <K> BigInteger coefficient(GraphRecipe<K> recipe, K key) {
        return BigInteger.valueOf(-change(recipe, key));
    }

    static <K> long change(GraphRecipe<K> recipe, K key) {
        // Configurations are charged per real push, so omitting their consumption
        // is a safe relaxation for impossibility proofs. Witnesses retain them.
        // GraphRecipe validates 0 <= reusable <= configuration <= input <= MAX.
        // Thus consumed and output are nonnegative longs; their difference and
        // its negation fit a long even when either side equals Long.MAX_VALUE.
        return recipe.outputs().getOrDefault(key, 0L) - consumed(recipe, key, recipe.inputs().getOrDefault(key, 0L));
    }

    static <K> long consumed(GraphRecipe<K> recipe, K key, long input) {
        return input - recipe.configurationInputs().getOrDefault(key, 0L) + recipe.reusableInputs().getOrDefault(key, 0L);
    }

    BigInteger[] objective(boolean minimize) {
        BigInteger[] result = new BigInteger[recipes.size()];
        Arrays.fill(result, minimize ? BigInteger.ONE.negate() : BigInteger.ZERO);
        return result;
    }

    Map<K, BigInteger> certificate(ExactRational[] values) {
        // A physical-production row is not a conserved material and cannot be
        // published as a resource-weight certificate for another request.
        if (values.length != rowKeys.size()) return Map.of();
        BigInteger scale = BigInteger.ONE;
        for (ExactRational value : values) {
            scale = scale.divide(scale.gcd(value.denominator())).multiply(value.denominator());
            if (scale.bitLength() > 2048) return Map.of();
        }
        Map<K, BigInteger> weights = new LinkedHashMap<>();
        BigInteger common = BigInteger.ZERO;
        for (int i = 0; i < values.length; i++) {
            BigInteger value = values[i].numerator().multiply(scale.divide(values[i].denominator()));
            if (value.signum() != 0) weights.put(rowKeys.get(i), value);
            common = common.gcd(value);
        }
        BigInteger divisor = common;
        if (divisor.signum() > 0) weights.replaceAll((key, value) -> value.divide(divisor));
        return weights;
    }
}
