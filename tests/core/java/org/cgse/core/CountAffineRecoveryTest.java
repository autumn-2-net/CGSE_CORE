// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static java.math.BigInteger.*;

/** Initial bounds may outlive their admission turn. The source view stays request-owned. */
public final class CountAffineRecoveryTest {
    private static void check(boolean value, String problem) {
        if (!value) throw new AssertionError(problem);
    }

    private static void checkRecovery(int n, boolean metadata, boolean journal) {
        var budget = new PlanningBudget(0, 2_000_000, 2_000_000, 0, 64L << 20, () -> false, System::nanoTime);
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        Arrays.fill(low, ZERO);
        Arrays.fill(high, ONE);
        high[0] = TEN;
        // x + 2y = 3 has exactly two projected solutions (1,1), (3,0).
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, TWO), valueOf(3)),
                new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 1, TWO.negate()), valueOf(-3)));
        try (var reduction = new CountReduction(rows, low, high, budget);
             var views = CountModelViews.create(rows, low, high, budget);
             var search = new CountViewSearch(views, budget)) {
            reduction.retainStrideView();
            while (!reduction.step()) {}
            check(!reduction.infeasible(), "Lost a known witness");
            var v = views.original();
            var old = views.domains(v);
            long room = 0;
            if (metadata) {
                // Room for both registrations, with nothing left for an optional side.
                room = 256L + 32L * reduction.variables() + 384L * n;
                if (reduction.stride() != null) room += 256L + 32L * reduction.stride().lower().length + 384L * n;
            }
            if (journal) budget.proofJournal(new CountProof.Journal(1L << 20));
            long hold = budget.availableBytes() - room;
            budget.reserve(hold);
            try {
                views.addReduced(reduction);
                search.resume(16384);
                long before = budget.searchTicks();
                search.resume(16384);
                check(before == budget.searchTicks(), "Repeated a blocked transfer");
                check((views.reduced() != null) == metadata, "Unexpected registration at the memory boundary");
            } finally {
                budget.release(hold);
            }
            search.resume(16384);
            if (journal) {
                var proof = views.domains(v);
                check(proof.version() == 0 && proof.lower()[0].equals(ZERO) && proof.upper()[0].equals(TEN),
                        "A transferred fact became a proof axiom");
                budget.proofJournal(null);
                search.resume(16384);
            }
            check(views.reduced() != null, "Missing reduced view after release");
            var now = views.domains(v);
            check(old.lower()[0].equals(ZERO) && old.upper()[0].equals(TEN), "The old root box changed");
            check(now.lower()[0].equals(ONE) && now.upper()[0].equals(valueOf(3)), "Lost a deferred affine endpoint");
            long before = budget.searchTicks();
            search.resume(16384);
            check(before == budget.searchTicks() && now.version() == views.boundVersion(), "Repeated a finished transfer");
        }
        check(budget.reservedBytes() == 0, "Leaked a deferred view");
    }

    public static void main(String[] args) {
        for (int n : new int[]{2, 1025})
            for (boolean metadata : new boolean[]{false, true})
                for (boolean journal : new boolean[]{false, true}) checkRecovery(n, metadata, journal);
    }
}
