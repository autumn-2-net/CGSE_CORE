// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/** Bounded structural count proposal with only true terminal purchases. The
 * existing bill remains live until the original physical word is verified. */
final class RefillTerminalSearch<K> implements AutoCloseable {
    private final PlanningBudget.Meter service = new PlanningBudget.Meter();
    private final GraphCompiler<K> compiler;
    private final GraphPlan<K> original;
    private final Map<K, Long> stock;
    private final Set<K> external, terminal;
    private final Set<String> excluded;
    private final boolean force;
    private final PlanningBudget budget;
    private final long allowance;
    private CountDemandSearch<K> search;
    private GraphPlan<K> proposal, result;
    private long memory, resultBytes;
    private RefillWitnessCheck<K> replay;
    private boolean done;
    private Map<K, Long> requestedSeeds;

    RefillTerminalSearch(GraphCompiler<K> compiler, GraphPlan<K> original, Map<K, Long> stock,
                         Set<K> external, Set<K> terminal, Set<String> excluded, boolean force,
                         PlanningBudget budget) {
        this(compiler, original, stock, external, terminal, excluded, force, budget,
                Math.min(4_194_304, budget.remainingWork() / 4));
    }

    RefillTerminalSearch(GraphCompiler<K> compiler, GraphPlan<K> original, Map<K, Long> stock,
                         Set<K> external, Set<K> terminal, Set<String> excluded, boolean force,
                         PlanningBudget budget, long maximumWork) {
        this.compiler = compiler; this.original = original; this.stock = stock;
        this.external = external; this.terminal = terminal; this.excluded = excluded;
        this.force = force; this.budget = budget;
        requestedSeeds = original.seeds();
        // This positive-only tail does not borrow the established quality
        // pass's share. Every stage still consumes the request's hard cap.
        allowance = Math.min(Math.max(0, maximumWork), budget.remainingWork());
    }

    RefillTerminalSearch<K> requestedSeeds(Map<K, Long> seeds) { requestedSeeds = seeds; return this; }

    boolean step() {
        if (done) return true;
        String failure = budget.failureDetail();
        try (var visit = service.enter(budget); var projection = budget.projection()) {
            budget.checkpoint();
            if (service.work() >= allowance || allowance < 32768) return finish();
            if (replay == null && search == null) {
                // Only a physical emitter can exempt the target from payment.
                // Even then the target's manufacturing rows are retained.
                Set<K> supplied = external;
                if (external.isEmpty() && !terminal.contains(original.target())) supplied = terminal;
                else if (!terminal.isEmpty()) {
                    long bytes = 256L + 96L * ((long) external.size() + terminal.size());
                    if (!budget.tryReserve(bytes)) return finish();
                    memory += bytes;
                    supplied = new LinkedHashSet<>();
                    for (K key : external) {
                        if (service.work() >= allowance) return finish();
                        budget.check();
                        supplied.add(key);
                    }
                    for (K key : terminal) {
                        if (service.work() >= allowance) return finish();
                        budget.check();
                        if (!key.equals(original.target())) supplied.add(key);
                    }
                }
                search = new CountDemandSearch<>(compiler, original.target(), original.amount(), stock,
                        supplied, requestedSeeds, excluded, original.preserveSeeds(), force, budget, System.nanoTime())
                        .terminalBoundary(external, allowance - service.work());
                return false;
            }
            if (search != null) {
                if (!search.step()) return false;
                proposal = search.result();
                if (proposal == null) return finish();
                // Keep the concrete word and its existing fold through validation.
                // The proposal paid finite inputs against the original opening.
                long bytes = search.assembly().witnessBytes();
                if (!budget.tryReserve(bytes)) return finish();
                memory += resultBytes = bytes;
                replay = new RefillWitnessCheck<>(compiler, stock, external, requestedSeeds, excluded, force, budget);
                replay.fromAssembly(search.assembly());
                search.close(); search = null;
            }
            if (!replay.reprice(proposal)) return false;
            if (replay.accepted()) result = proposal.feasible() ? proposal : GraphPlan.ownedRefill(proposal,
                    proposal.steps(), proposal.recipes(), proposal.initialExact(), proposal.missingExact(),
                    original.result(), budget.nodes());
            return finish();
        } catch (PlanningBudget.Exhausted limit) {
            if (limit.limit() != PlanningBudget.Limit.MEMORY_LIMIT) throw limit;
            budget.failureDetail(failure);
            return finish();
        }
    }

    private boolean finish() {
        done = true;
        budget.note("refill_terminal", "structural_witness=" + (result != null) + "; work=" + service.work());
        return true;
    }

    GraphPlan<K> result() { return result; }

    long takeResultCharge() {
        if (result == null) return 0;
        long bytes = resultBytes;
        memory -= bytes;
        resultBytes = 0;
        return bytes;
    }

    @Override public void close() {
        if (search != null) { search.close(); search = null; }
        if (replay != null) { replay.reset(); replay = null; }
        budget.release(memory); memory = resultBytes = 0;
    }
}
