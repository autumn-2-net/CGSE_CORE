// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CapturedProof.Claim.*;
import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CountProof.Verdict.*;

/** Up-front funding may exceed the startup loan, and free stock must
 * not be counted as physical production when the order forces crafting. */
public final class StartupPrefixProofTest {
    static final long WORK = 2_000_000, MEMORY = 16L << 20;
    static final int T = 0, A = 1;
    static final Set<Claim> SEEDS = Set.of(SEED_TYPES, SEED_PARETO);
    static final Set<Claim> REFILL = Set.of(ORIGINAL_INFEASIBLE, REFILL_TYPES, REFILL_PARETO);

    private static void check(boolean ok, Object scope) {
        if (!ok) throw new AssertionError(scope);
    }

    private static Certificate order(boolean catalyst, boolean force, boolean required, boolean report) {
        var c = new Candidate<>(new Amount<>(A, 1), catalyst ? A : null, false);
        var pattern = new Pattern("r", "r", List.of(new Input<>(1, List.of(c))),
                List.of(new Amount<>(T, 1)), true, true);
        var domain = new CapturedCatalog.DomainCoverage("r", ONE, ONE, List.of(), true);
        Map<Integer, Long> tool = Map.of(A, 1L);
        var request = new Request(T, 2, catalyst ? Map.of(A, 2L) : Map.of(), catalyst ? Set.of() : Set.of(T),
                required ? tool : Map.of(), catalyst, force);
        var recipe = new GraphRecipe<>("r#0", "r", List.of(new GraphRecipe.Slot<>(A, 1L, 0)),
                catalyst ? Map.of(A, 1L, T, 1L) : Map.of(T, 1L));
        var load = Map.of(A, TWO);
        var paid = new Witness(Map.of("r#0", recipe), List.of(new Instruction(Kind.BATCH, "r#0", List.of(), 2)),
                load, report ? tool : Map.of());
        return new Certificate(new Snapshot(2, List.of(pattern), true), request,
                new CapturedCatalog.Coverage(1, List.of(domain), true), catalyst ? paid : null,
                new Evidence(GraphMode.FULL, catalyst ? null : paid, catalyst ? Map.of() : load, Set.of(), List.of()));
    }

    private static void exercise(Certificate input, Set<Claim> expected, boolean continuation) {
        var target = new Target(input.snapshot(), input.request(), GraphMode.FULL);
        var original = input.evidence();
        var claim = new Certificate(input.snapshot(), input.request(), input.coverage(), input.witness(),
                new Evidence(GraphMode.FULL, original.conditional(), original.bill(), expected, List.of()));
        var before = verifyAgainst(claim, target, WORK, MEMORY);
        check(before.anchored() && (original.conditional() == null ?
                before.execution() == VERIFIED : before.conditional() == VERIFIED), before);
        if (continuation) check(before.evidence() == VERIFIED && before.checked().equals(expected), before);
        else check(before.evidence() == INVALID && before.checked().isEmpty(), before);

        var account = new PlanningBudget(0, WORK, WORK, 8192, MEMORY, () -> false, System::nanoTime);
        try (var work = new CapturedProofWork(target, input, account, WORK, MEMORY)) {
            while (!work.step()) {}
            var end = verifyAgainst(work.latest(), target, WORK, MEMORY);
            check(end.evidence() == VERIFIED && end.checked().equals(continuation ? expected : Set.of()), end);
        }
        check(account.reservedBytes() == 0, "leak");
    }
    public static void main(String[] args) {
        if (args.length == 0 || args[0].equals("external")) {
            exercise(order(false, true, false, false), REFILL, true);
            exercise(order(false, false, false, false), REFILL, false);
        }
        if (args.length == 0 || args[0].equals("startup")) {
            for (boolean explicit : List.of(true, false)) {
                exercise(order(true, true, explicit, true), SEEDS, true);
                exercise(order(true, true, explicit, false), SEEDS, false);
            }
        }
    }
}
