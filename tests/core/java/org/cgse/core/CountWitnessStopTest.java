// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Exercise the real assembly and verifier with every integral work cut across a candidate. */
public final class CountWitnessStopTest {
    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"funded", "emitted", "short", "wide", "boundary"} : args)
            check(mode);
    }

    private static void check(String mode) {
        boolean wide = mode.equals("wide"), shortOne = mode.equals("short");
        boolean external = wide || mode.equals("boundary") || mode.equals("emitted");
        long amount = wide ? 2 : 1;
        long raw = wide || mode.equals("boundary") ? Long.MAX_VALUE : 1;
        var make = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("raw", raw),
                new GraphRecipe.Slot<>("fuel", 1)), Map.of("part", 1L));
        Map<String, Long> stock = external || shortOne ? Map.of("fuel", amount) : Map.of("fuel", amount, "raw", raw);
        Set<String> free = external ? Set.of("raw") : Set.of();
        int firstVerified = -1, firstFound = -1, earlierStops = 0;
        for (int grant = 0; grant <= 256; grant++) {
            var compiler = new GraphCompiler<>(List.of(make));
            var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime);
            try (var model = RecipeCountModel.create(compiler, "part", amount, stock, Map.of(), free, Set.of(), true, b);
                 var execution = CountExecution.deferred(model, b);
                 var branch = new IntegerCountBranch<>(model, execution, "part", amount, stock, Map.of(), free,
                         false, true, b, System.nanoTime(), List.of())) {
                // Equivalent to a candidate discovered by the coverability scout.
                // This sequence has NOT been pre-verified by the test.
                branch.compiledCandidate(new BigInteger[]{BigInteger.valueOf(amount)}, new PlanStep.Batch("make", amount));
                b.charge(b.remainingWork() - grant);
                BranchTurns.drive(branch);
                boolean found = branch.state == IntegerCountBranch.State.FOUND;
                boolean verified = false;
                if (branch.replay != null) {
                    try { branch.replay.verifiedSummary(); verified = true; }
                    catch (IllegalStateException unfinished) { /* An unfinished fold is never a witness. */ }
                }
                if (!found && branch.plan != null)
                    throw new AssertionError("An unverified or unrepresentable word escaped replay");
                if (branch.proofContradiction || found && (!verified || wide || shortOne))
                    throw new AssertionError("Improper conclusion " + mode + " grant=" + grant);
                if (verified && firstVerified < 0) firstVerified = grant;
                if (found) {
                    firstFound = grant;
                    PlanVerifier.verify(branch.plan);
                    if (!branch.plan.initialExact().equals(Map.of("raw", BigInteger.valueOf(raw), "fuel", BigInteger.ONE)))
                        throw new AssertionError("Changed exact initial funding");
                } else if (!verified && branch.limit != null) earlierStops++;
            }
            if (b.reservedBytes() != 0) throw new AssertionError("Leaked reservation " + b.reservedBytes());
            if (firstFound >= 0 || (wide && firstVerified >= 0)) break;
        }
        System.out.println(mode + " first_verified=" + firstVerified + " first_found=" + firstFound +
                " stops_before_verification=" + earlierStops);
        if (earlierStops == 0 || shortOne && firstVerified >= 0 || wide && firstVerified < 0)
            throw new AssertionError("Fixture did not exercise the intended boundary");
        if (!wide && !shortOne && (firstVerified < 0 || firstFound != firstVerified))
            throw new AssertionError("Verified dispatchable plan lost after verification");
    }
}
