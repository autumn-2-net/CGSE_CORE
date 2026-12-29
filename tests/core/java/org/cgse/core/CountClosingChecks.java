// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;

/** Revisit the measured closing turn under memory pressure and interrupt a live prefix. */
final class CountClosingChecks {
    private CountClosingChecks() {}

    static int run(IntegerCountBranch<String> branch, PlanningBudget budget, String scope,
                   boolean feasible, boolean conditional, int withholdAt) {
        int visits = 0;
        while (branch.state == IntegerCountBranch.State.OPEN && !branch.compiled) {
            visits++;
            if (withholdAt < 0 && visits == 2) budget.charge(budget.remainingWork());
            long held = visits == withholdAt ? budget.availableBytes() : 0;
            if (held > 0) budget.reserve(held);
            // A fresh owner grants only its first measured visit. No solver sees a local cutoff.
            var queue = new AnytimeQueue(budget);
            queue.add(branch);
            try (var turn = queue.select().begin()) {
                branch.run(List.of(), List.of(), List.of(), null, () -> false);
            } finally {
                if (held != 0) budget.release(held);
            }
        }
        if (withholdAt < 0) {
            if (visits < 2 || branch.limit == null || branch.limit.limit() != PlanningBudget.Limit.SEARCH_LIMIT ||
                    branch.state != IntegerCountBranch.State.UNRESOLVED || branch.proofContradiction || branch.assumptionsClosed)
                throw new AssertionError("Interrupted prefix became a conclusion");
            return visits;
        }
        if (visits < withholdAt || branch.limit != null ||
                branch.proofContradiction != (!feasible && !conditional) || branch.assumptionsClosed == feasible ||
                (feasible ? !branch.compiled : branch.state != IntegerCountBranch.State.DEAD))
            throw new AssertionError("Wrong closure or scope " + scope + " " + branch.state + " " + budget.diagnostics());
        boolean certificate = false;
        var journal = budget.proofJournal();
        for (var proof : journal.entries()) if (proof.scope().equals(scope)) {
            if (CountProof.verify(proof, 2_000_000) != CountProof.Verdict.VERIFIED)
                throw new AssertionError("Invalid cut certificate " + scope);
            certificate = true;
        }
        for (var proof : journal.derivations()) if (proof.scope().equals(scope)) {
            if (CountProof.verify(proof, 2_000_000) != CountProof.Verdict.VERIFIED)
                throw new AssertionError("Invalid derivation " + scope);
            certificate = true;
        }
        if (!feasible && !certificate) throw new AssertionError("Missing independent certificate " + scope);
        System.out.println(scope + " feasible=" + feasible + " conditional=" + conditional +
                " visits=" + visits + " pressure=" + (withholdAt != 0) + " work=" + budget.nodes());
        return visits;
    }
}
