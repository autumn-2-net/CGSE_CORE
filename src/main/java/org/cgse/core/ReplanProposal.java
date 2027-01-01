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

/** Build a proposal from the saved execution cursor, not the original full
 * order. A DAG save has exact outstanding counts rather than a serial cursor.
 * No proof, acceptance or opening balance crosses this boundary. */
final class ReplanProposal<K> implements AutoCloseable {
    private final GraphJobRuntime.ReplanCheckpoint<K> order;
    private final GraphCompiler<K> compiler;
    private final Map<K, Long> stock;
    private final Set<K> external;
    private final CatalystPolicy policy;
    private final PlanningBudget budget;
    private final long started = System.nanoTime();
    private final Map<String, GraphRecipe<K>> bindings = new LinkedHashMap<>();
    private final Map<String, String> renamed = new LinkedHashMap<>();
    private final ArrayList<PlanStep> dag = new ArrayList<>();
    private final Iterator<Map.Entry<String, BigInteger>> active;
    private WordBindings structure;
    private Set<String> encountered;
    private long traversalBytes;
    private Iterator<K> symbolicInputs, symbolicOutputs;
    private List<GraphRecipe<K>> bucket;
    private Iterator<GraphRecipe<K>> producers;
    private GraphRecipe<K> expected;
    private RecipeContract<K> contract;
    private BigInteger runs;
    private boolean repair;
    private PlanStep word;
    private PlanRewrite.Cursor rewrite;
    private PlanAssembly<K> assembly;
    private GraphPlan<K> result;
    private long memory;
    private boolean bound;

    ReplanProposal(GraphJobRuntime.ReplanCheckpoint<K> order, GraphCompiler<K> compiler, Map<K, Long> stock,
                   Set<K> external, CatalystPolicy policy, PlanningBudget budget) {
        this.order = order;
        this.compiler = compiler;
        this.stock = stock;
        this.external = external;
        this.policy = policy;
        this.budget = budget;
        word = order.previous().steps();
        var counts = order.previous().counts();
        if (word != null && counts.size() < order.previous().source().recipes().size()) {
            // A sparse suffix may still name a zero-run batch or a dormant
            // template. Visit only that suffix, never the entire old catalog.
            structure = new WordBindings(word);
            encountered = new HashSet<>();
            active = null;
        } else active = counts.entrySet().iterator();
    }

    boolean step() {
        try {
            if (!bound) return bind();
            if (assembly == null) {
                if (rewrite != null) {
                    if (!rewrite.step()) return false;
                    word = rewrite.take(bytes -> memory += bytes);
                    rewrite.close();
                    rewrite = null;
                }
                var graph = new GraphCompiler.Compiled<K>(bindings, Map.of(), List.of());
                assembly = new PlanAssembly<>(order.target(), order.remaining(), order.previous().source().preserveSeeds(),
                        word, bindings, order.recoverySeeds(), stock, external, graph, budget, started, policy);
            }
            if (!assembly.step()) return false;
            if (assembly.result().status().executable()) result = assembly.result();
            return true;
        } catch (PlanningBudget.Exhausted limit) {
            if (limit.limit() != PlanningStatus.Stop.MEMORY_LIMIT) throw limit;
            return true;
        } catch (IllegalArgumentException | ArithmeticException stale) {
            PlanRetention.checkStop(stale);
            return true;
        }
    }

    private boolean bind() {
        if (symbolicInputs != null) {
            // A symbolic suffix is priced before its current ordinals are
            // decoded. Its old aggregate keys must still be usable as indices.
            if (symbolicInputs.hasNext() || symbolicOutputs.hasNext()) {
                budget.cacheScan();
                try {
                    RecipeContract.indexKey(symbolicInputs.hasNext() ? symbolicInputs.next() : symbolicOutputs.next());
                } catch (RuntimeException failure) {
                    budget.failedLookup("plan_reuse", failure);
                    return true;
                }
            } else {
                symbolicInputs = symbolicOutputs = null;
                accept(expected);
            }
            return false;
        }
        if (contract != null) {
            var comparison = contract.match(budget);
            if (comparison == RecipeContract.Result.MORE) return false;
            if (comparison == RecipeContract.Result.STALE) return true;
            if (comparison == RecipeContract.Result.MATCH) accept(contract.current());
            contract = null;
            return false;
        }
        if (producers != null) {
            // Consult the ordered bucket for the saved binding first. A
            // different provider needs a real contract check only on repair.
            budget.cacheScan();
            if (!producers.hasNext()) {
                if (repair || bucket.isEmpty()) return true;
                repair = true;
                producers = bucket.iterator();
                return false;
            }
            var current = producers.next();
            boolean original = expected.id().equals(current.id()) && expected.binding().equals(current.binding());
            if (repair ? original : !original) return false;
            if (expected == current) accept(current);
            else contract = new RecipeContract<>(expected, current);
            return false;
        }
        if (structure != null && structure.hasNext()) {
            // The checkpoint owns the word. Charge an identity mark and
            // possible traversal frame per visited node until binding ends.
            long bytes = 192L * structure.pendingNodes();
            if (bytes > traversalBytes) {
                if (!budget.tryReserveSpare(bytes - traversalBytes)) return true;
                traversalBytes = bytes;
            }
            var batch = structure.visit(budget);
            if (batch == null) return false;
            String id = batch.recipe();
            if (batch.runs() > 0 && order.previous().counts().getOrDefault(id, BigInteger.ZERO).signum() <= 0)
                return true;
            if (!encountered.add(id)) return false;
            return lookup(id, null);
        }
        if (active != null && active.hasNext()) {
            budget.cacheScan();
            var entry = active.next();
            if (entry.getValue().signum() <= 0) return false;
            return lookup(entry.getKey(), entry.getValue());
        }
        budget.compilationCharge(1);
        releaseTraversal();
        if (word == null) word = FrozenPlanSteps.owned(dag);
        if (!renamed.isEmpty()) rewrite = rename(word, renamed, budget);
        bound = true;
        return false;
    }

    private boolean lookup(String id, BigInteger runs) {
        budget.cacheScan();
        if (!budget.tryReserveSpare(256)) return true;
        memory += 256;
        expected = order.previous().source().recipes().get(id);
        if (expected == null || !expected.id().equals(id)) return true;
        this.runs = runs;
        // The symbolic front end verifies the captured ordinal later.
        if (compiler == null) {
            symbolicInputs = expected.inputs().keySet().iterator();
            symbolicOutputs = expected.outputs().keySet().iterator();
        } else {
            try {
                // Automatically returned tools have no physical producer bucket.
                var key = expected.executionOutputs().keySet().iterator().next();
                bucket = compiler.producers(key);
                producers = bucket.iterator();
                repair = false;
            } catch (RuntimeException failure) {
                budget.failedLookup("plan_reuse", failure);
                return true;
            }
        }
        return false;
    }

    private void accept(GraphRecipe<K> current) {
        budget.compilationCharge(1);
        if (word == null) dag.add(PlanStep.batch(current.id(), runs));
        else if (!current.id().equals(expected.id())) renamed.put(expected.id(), current.id());
        bindings.put(current.id(), current);
        producers = null;
        bucket = null;
    }

    private void releaseTraversal() {
        structure = null;
        encountered = null;
        budget.release(traversalBytes);
        traversalBytes = 0;
    }

    static PlanRewrite.Cursor rename(PlanStep word, Map<String, String> names, PlanningBudget budget) {
        return new PlanRewrite.Cursor(word, batch -> {
            var id = names.get(batch.recipe());
            return id == null ? batch : new PlanStep.Batch(id, batch.runs());
        }, budget, true);
    }

    GraphPlan<K> result() { return result; }

    /** Only the first trial on this exact compiler and ledger may take the
     * arithmetic from our fresh assembly. A captured trial must decode anew. */
    PlanVerification.Fold<K> takeFold(GraphPlan<K> proposal, GraphCompiler<K> model, PlanningBudget account) {
        if (assembly == null || proposal == null || proposal != result || compiler == null ||
                compiler != model || budget != account) return null;
        var summary = assembly.completedSummary();
        if (summary == null) return null;
        // Exchange temporary binding and assembly storage for the immutable
        // summary. A tight pool can decline the optimization without losing replay.
        close();
        var fold = new PlanVerification.Fold<>(result.steps(), result.recipes(), summary,
                PlanVerification.Fold.bytesOf(summary));
        return budget.tryReserveSpare(fold.bytes()) ? fold : null;
    }

    @Override public void close() {
        releaseTraversal();
        symbolicInputs = symbolicOutputs = null;
        contract = null;
        producers = null;
        bucket = null;
        if (rewrite != null) rewrite.close();
        if (assembly != null) assembly.close();
        rewrite = null;
        assembly = null;
        budget.release(memory);
        memory = 0;
    }
}
