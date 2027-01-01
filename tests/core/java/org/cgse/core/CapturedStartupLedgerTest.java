// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CountProof.Verdict.VERIFIED;

/** A preview still needs a complete startup check even after an optional
 * source improvement. Its catalog scans and closure checks use distinct
 * accounts, with no second charge against the search grant. */
public final class CapturedStartupLedgerTest {
    private static final long MEMORY = 64L << 20;
    private static final long REPLAY = 2_000_000;

    private static Input<Integer> port(int... costs) {
        var choices = new ArrayList<Candidate<Integer>>();
        for (int i = 0; i < costs.length; i += 2)
            choices.add(new Candidate<>(new Amount<>(costs[i], costs[i+1]), null, false));
        return new Input<>(1, choices, InputMode.INDIVISIBLE);
    }

    private static Input<Integer> tools(int... keys) {
        return new Input<>(1, Arrays.stream(keys).mapToObj(
                k -> new Candidate<>(new Amount<>(k, 1), k, false)).toList(), InputMode.INDIVISIBLE);
    }

    private static CapturedCatalog.Entry<Integer> row(String id, int result, List<Input<Integer>> ports) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(ports,
                List.of(new Amount<>(result, 1)), true, false));
    }

    private static void run(int n, int limit, int tool, List<CapturedCatalog.Entry<Integer>> rows,
                            Map<Integer, Long> inventory) {
        var budget = new PlanningBudget(0, limit, limit, 8192, MEMORY, () -> false, System::nanoTime);
        var work = new CapturedCatalog<>(rows).begin(0, n, inventory, true, true, budget);
        var input = work.proofTarget(REPLAY, MEMORY);
        // Observe the first physical hand-off before optional improvements
        // can hit the next (rejected) budget charge.
        try (work) {
            while (work.updates().latest().plan() == null) if (work.step()) break;
            if (work.updates().latest().plan() == null ||
                    budget.searchWork() > limit || budget.compilationWork() > limit)
                throw new AssertionError("late preview " + budget.metrics());
            PlanRetention.solve(work, budget);
        }
        var event = work.updates().latest();
        if (event.plan() == null || event.plan().status().executable() || !event.status().originalInfeasible() || event.receipt() == null)
            throw new AssertionError("lost startup result " + budget.diagnostics());
        var bill = event.plan().missingExact();
        if (bill.size() > n || !bill.getOrDefault(tool, BigInteger.ZERO)
                .add(bill.getOrDefault(tool+1, BigInteger.ZERO)).equals(BigInteger.ONE))
            throw new AssertionError(bill);
        var funded = event.plan().fundedForVerification();
        PlanVerifier.verify(funded);
        PlanVerifier.verifyRuntimeInventory(funded);
        var proof = event.receipt().certificate(REPLAY, MEMORY);
        var replay = CapturedProof.verifyAgainst(proof, input, REPLAY, MEMORY);
        if (!replay.anchored() || replay.evidence() != VERIFIED || replay.conditional() != VERIFIED ||
                !replay.checked().contains(CapturedProof.Claim.ORIGINAL_INFEASIBLE))
            throw new AssertionError(replay);
        // A refused charge is recorded before throwing SEARCH_LIMIT.
        // It must be the only charge beyond either exact cap.
        var stop = budget.nextMetrics().lastLimit();
        if (budget.reservedBytes() != 0 || budget.peakBytes() > MEMORY ||
                budget.compilationWork() > limit || budget.searchWork() > limit &&
                (budget.searchWork() != limit + 1L || stop == null || stop.limit() != PlanningStatus.Stop.SEARCH_LIMIT))
            throw new AssertionError(budget.metrics());
    }

    public static void main(String[] args) {
        // An upstream lot covers the ordinary input. It cannot cover
        // a returned tool on the same firing, irrespective of slot order.
        for (boolean reverse : List.of(false, true)) {
            var inputs = new ArrayList<>(List.of(port(1, 2), port(1, 2), tools(5, 6)));
            if (reverse) Collections.reverse(inputs);
            run(1, 64_000, 5, List.of(row("feed", 1, List.of(port(4, 2))),
                    row("finish", 0, inputs)), Map.of(1, 3L, 4, 2L));
        }
        // Every terminal requires an unavailable catalyst. Borrow one from
        // supply and pay the remaining ports from actual stock.
        run(1, 2060, 5, List.of(
                row("r0", 1, List.of(port(4,2))),
                row("r1", 1, List.of(port(3,2, 4,1), tools(5,6))),
                row("r2", 0, List.of(port(1,2, 2,2, 3,1), port(4,1, 1,2, 2,2), tools(6,5))),
                row("r3", 0, List.of(port(1,1, 2,1), port(2,2), tools(5,6)))),
                Map.of(1,3L, 3,3L, 4,3L));
        // Two terminal variants share a returned tool. An improved invoice
        // must not disappear behind a second scan of their producer domains.
        run(2, 1600, 6, List.of(
                row("r0", 3, List.of(port(4,2, 5,1), tools(6,7))),
                row("r1", 1, List.of(port(5,1), port(5,1, 4,2), tools(7))),
                row("r2", 1, List.of(port(4,2), port(4,2))),
                row("r3", 0, List.of(port(3,2, 4,2, 5,2), tools(7,6))),
                row("r4", 0, List.of(port(4,1, 5,1, 1,1), port(3,1, 4,1, 5,1, 1,2), tools(7,6)))),
                Map.of(1,1L, 3,1L, 4,2L, 5,3L));
    }
}
