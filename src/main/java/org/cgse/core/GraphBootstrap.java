// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Try manufacturing missing startup material outside its owning SCC. A
 * failed prefix never establishes an inventory cut. Successful prefixes
 * change the physical stock of the tail, but do not buy extra catalysts.
 */
final class GraphBootstrap<K> implements AutoCloseable {
    static final String ID = "graph.bootstrap";
    private final GraphCompiler<K> compiler;
    private final GraphCompiler.Compiled<K> graph;
    private final CapturedBounds.Order<K> order;
    private final CatalystPolicy policy;
    private final CatalystWaves<K> waves;
    private final boolean allowTargetSeed;
    private final PlanningBudget budget;
    private final long started;
    private final GraphPlan<K> original;
    private final Iterator<Map.Entry<K, BigInteger>> deficits;
    private final List<PlanStep> prefix = new ArrayList<>();
    private final Map<String, GraphRecipe<K>> recipes = new LinkedHashMap<>();
    private final Map<K, BigInteger> changed = new LinkedHashMap<>();
    private Map<K, Long> snapshot;
    private CountFunding<K> seed;
    private SummaryComputation<K> summary;
    private Iterator<K> updating;
    private GraphSolve<K> tail;
    private PlanAssembly<K> assembly;
    private GraphPlan<K> result;
    private long retained, workspace;
    private boolean tooLarge;

    GraphBootstrap(GraphCompiler<K> compiler, GraphCompiler.Compiled<K> graph, CapturedBounds.Order<K> order,
                   GraphPlan<K> original, CatalystPolicy policy, CatalystWaves<K> waves, boolean allowTargetSeed,
                   PlanningBudget budget, long started) {
        this.compiler = compiler;
        this.graph = graph;
        this.order = order;
        this.original = original;
        this.policy = policy;
        this.waves = waves;
        this.allowTargetSeed = allowTargetSeed;
        this.budget = budget;
        this.started = started;
        deficits = original.missingExact().entrySet().iterator();
        snapshot = order.stock();
    }

    GraphPlan<K> result() { return result; }
    boolean outOfRange() { return tooLarge; }

    long takeCharge() {
        if (result == null || result == original) return 0;
        long bytes = retained;
        retained = 0;
        return bytes;
    }

    TaskState advance() {
        if (result != null) return TaskState.FINISHED;
        try (var scope = budget.algorithm(ID)) {
            budget.charge(1);
            if (assembly != null) {
                if (!assembly.step()) return TaskState.RUNNABLE;
                result = assembly.result();
                budget.attribute(result, ID);
                return TaskState.FINISHED;
            }
            if (tail != null) {
                if (!tail.step()) return TaskState.RUNNABLE;
                var plan = tail.result();
                tail.close();
                tail = null;
                return assemble(plan);
            }
            if (summary != null) return applyPrefix();
            if (seed != null) return fundSeed();
            if (deficits.hasNext()) return tryDeficit(deficits.next());
            if (prefix.isEmpty()) return decline();
            // A wave has already committed to its physical period.
            if (waves != null) return assemble(original);
            tail = GraphSolve.selected(compiler, graph, order, available(), original.preserveSeeds(),
                    policy, allowTargetSeed, budget, started);
            return TaskState.RUNNABLE;
        }
    }

    private TaskState assemble(GraphPlan<K> suffix) {
        if (suffix != original) recipes.putAll(suffix.recipes());
        prefix.add(suffix.steps());
        assembly = new PlanAssembly<>(order.target(), order.amount(), original.preserveSeeds(),
                new PlanStep.Sequence(prefix), recipes, suffix.seeds(), order.stock(), order.external(),
                graph, budget, started, policy, compiler.mode()).startupCatalog(compiler.verificationCatalog(), Set.of());
        return TaskState.RUNNABLE;
    }

    // One overlay on the immutable request, regardless of the number of
    // attempts. Never iterate the full AE inventory to try a local top-up.
    private Map<K, Long> available() {
        if (snapshot == null) {
            var overlay = new PlanningInventory.Changes<>(order.stock());
            changed.forEach(overlay::set);
            snapshot = overlay.finish();
        }
        return snapshot;
    }

    private BigInteger amount(K key) {
        var updated = changed.get(key);
        return updated == null ? PlanningInventory.exactAmount(order.stock(), key) : updated;
    }

    private boolean set(K key, BigInteger value) {
        if (!changed.containsKey(key)) {
            // Delta entry, immutable overlay and optional wide value.
            long bytes = 192L + (value.bitLength() > 63 ? 64L : 0L);
            if (!budget.tryReserveSpare(bytes)) return false;
            workspace += bytes;
        }
        changed.put(key, value);
        snapshot = null;
        return true;
    }

    private TaskState applyPrefix() {
        if (updating == null) {
            if (!summary.step()) return TaskState.RUNNABLE;
            updating = summary.result().delta().keySet().iterator();
        }
        if (!updating.hasNext()) {
            summary.close();
            summary = null;
            updating = null;
            return TaskState.RUNNABLE;
        }
        K key = updating.next();
        var next = amount(key).add(summary.result().delta(key));
        if (next.signum() < 0) return outOfRange("prefix_inventory_out_of_range; resource=" + key + "; exact=" + next);
        return set(key, next) ? TaskState.RUNNABLE : decline();
    }

    private TaskState fundSeed() {
        if (!seed.step()) return TaskState.RUNNABLE;
        var plan = seed.result();
        if (plan != null && plan.status().executable()) retained += seed.takeCharge();
        seed.close();
        seed = null;
        if (plan != null && plan.status().executable()) {
            if (prefix.isEmpty()) recipes.putAll(original.recipes());
            prefix.add(plan.steps());
            recipes.putAll(plan.recipes());
            for (var item : plan.initialExact().entrySet()) {
                K key = item.getKey();
                if (order.external().contains(key) && item.getValue().compareTo(amount(key)) > 0 &&
                        !set(key, item.getValue())) return decline();
            }
            summary = SummaryComputation.borrowed(plan.steps(), plan.recipes(), budget);
        }
        return TaskState.RUNNABLE;
    }

    private TaskState tryDeficit(Map.Entry<K, BigInteger> deficit) {
        if (deficit.getValue().compareTo(ExactAmounts.LONG_MAX) > 0) return outOfRange("seed_request_out_of_range");
        K key = deficit.getKey();
        var direct = waves == null ? null : waves.direct(key);
        if (direct != null) {
            var n = CheckedAmounts.ceilDiv(deficit.getValue(), BigInteger.valueOf(direct.outputs().get(key)));
            if (prefix.isEmpty()) recipes.putAll(original.recipes());
            recipes.put(direct.id(), direct);
            var batch = new PlanStep.Batch(direct.id(), n.longValueExact());
            prefix.add(batch);
            summary = SummaryComputation.borrowed(batch, recipes, budget);
            return TaskState.RUNNABLE;
        }

        var owner = graph.regions().stream().filter(region -> region.cyclic() &&
                region.recipes().stream().anyMatch(recipe -> recipe.outputs().containsKey(key))).findFirst().orElse(null);
        if (owner != null) {
            Set<String> banned = new HashSet<>();
            owner.recipes().forEach(recipe -> banned.add(recipe.id()));
            if (compiler.producers(key).stream().anyMatch(recipe -> !banned.contains(recipe.id())))
                seed = new CountFunding<>(compiler, key, deficit.getValue().longValueExact(), available(), Map.of(),
                        order.external(), banned, false, true, Map.of(), budget, started);
        }
        return TaskState.RUNNABLE;
    }

    private TaskState outOfRange(String detail) {
        budget.note("bootstrap", detail + "; continuing_other_strategies");
        tooLarge = true;
        return decline();
    }

    private TaskState decline() {
        result = original;
        return TaskState.FINISHED;
    }

    @Override public void close() {
        if (seed != null) seed.close();
        if (summary != null) summary.close();
        if (tail != null) tail.close();
        if (assembly != null) assembly.close();
        seed = null;
        summary = null;
        tail = null;
        assembly = null;
        budget.release(retained + workspace);
        retained = workspace = 0;
    }
}
