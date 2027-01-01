// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Optional joint funding of outputs from the same selected DAG. It owns its
 * projection, its quote and their comparison. A negative result from this
 * restricted model has no authority over the original inventory problem.
 */
final class GraphCoproducts<K> implements AutoCloseable {
    static final String ID = "graph.coproducts";

    private final GraphCompiler<K> compiler;
    private final GraphCompiler.Compiled<K> graph;
    private final GraphPlan<K> base;
    private final Map<K, Long> stock, requiredSeeds;
    private final Set<K> external;
    private final boolean force;
    private final PlanningBudget budget;

    private final Iterator<GraphRecipe<K>> recipes;
    private Iterator<K> ports, initial;
    private Set<K> outputs = new HashSet<>();
    private Set<K> terminals;
    private boolean shared;
    private long bytes, modelBytes, retained;
    private CountFunding<K> funding;
    private GraphPlan<K> proposal;
    private RefillFrontier.Comparison<K> comparison;

    GraphCoproducts(GraphCompiler<K> compiler, GraphCompiler.Compiled<K> graph, GraphPlan<K> base,
                    Map<K, Long> stock, Map<K, Long> requiredSeeds, Set<K> external, boolean force,
                    PlanningBudget budget) {
        this.compiler = compiler;
        this.graph = graph;
        this.base = base;
        this.stock = stock;
        this.requiredSeeds = requiredSeeds;
        this.external = external;
        this.force = force;
        this.budget = budget;
        recipes = graph.recipes().values().iterator();
        modelBytes = 4096L + 256L * graph.recipes().size();
    }

    GraphPlan<K> base() { return base; }
    GraphPlan<K> candidate() { return proposal; }

    long takeCharge() {
        long moved = retained;
        retained = 0;
        return moved;
    }

    // The display preference is weaker than the componentwise relation.
    // An incomparable paid word may remain useful even if it is not selected.
    boolean preferProposal() {
        return comparison != null && (comparison.leftDominates() || comparison.improvesMissing());
    }

    boolean incomparable() {
        return comparison != null && !comparison.leftDominates() && !comparison.rightDominates();
    }

    TaskState advance() {
        if (comparison != null) return comparison.step() ? TaskState.FINISHED : TaskState.RUNNABLE;
        if (funding != null) {
            if (!funding.step()) return TaskState.RUNNABLE;
            proposal = funding.result();
            if (proposal == null) return TaskState.FINISHED;
            retained = funding.takeCharge();
            funding.close();
            funding = null;
            releaseWorkspace();
            comparison = new RefillFrontier.Comparison<>(proposal, base, budget);
            return TaskState.RUNNABLE;
        }
        // Only selected outputs and terminal inputs. Acyclic compilation
        // cannot import unselected cycles or infer automatic seed guards.
        do {
            budget.charge(1);
            if (initial == null) {
                if (ports != null && ports.hasNext()) {
                    K key = ports.next();
                    modelBytes += 128;
                    if (outputs.contains(key)) shared = true;
                    else {
                        if (!reserve(96)) return TaskState.FINISHED;
                        outputs.add(key);
                    }
                } else if (recipes.hasNext()) ports = recipes.next().executionOutputs().keySet().iterator();
                else {
                    if (!shared) return TaskState.FINISHED;
                    initial = base.initialExact().keySet().iterator();
                    releaseWorkspace();
                    terminals = new LinkedHashSet<>();
                }
            } else if (initial.hasNext()) {
                K key = initial.next();
                if (compiler.producers(key).isEmpty() && !external.contains(key)) {
                    if (!reserve(96)) return TaskState.FINISHED;
                    terminals.add(key);
                }
            } else {
                if (terminals.isEmpty() || !reserve(modelBytes)) return TaskState.FINISHED;
                var selected = new GraphCompiler<>(List.copyOf(graph.recipes().values()),
                        compiler.mode(), compiler.verificationCatalog());
                funding = CountFunding.terminals(selected, base, stock, requiredSeeds, external,
                        Set.copyOf(terminals), Set.of(), force, budget);
                return TaskState.RUNNABLE;
            }
        } while (budget.continueTurn());
        return TaskState.RUNNABLE;
    }

    private boolean reserve(long amount) {
        if (!budget.tryReserve(amount)) return false;
        bytes += amount;
        return true;
    }

    private void releaseWorkspace() {
        outputs = null;
        terminals = null;
        budget.release(bytes);
        bytes = 0;
    }

    @Override
    public void close() {
        if (funding != null) funding.close();
        funding = null;
        releaseWorkspace();
        budget.release(retained);
        retained = 0;
    }
}
