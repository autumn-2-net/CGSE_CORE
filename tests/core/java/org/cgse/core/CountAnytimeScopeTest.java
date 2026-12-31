// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CountAnytimeTest.*;

/** A valid answer for another inventory cannot settle the destination. */
public final class CountAnytimeScopeTest {
    static void run(String mode) {
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime);
        var compiler = new GraphCompiler<>(List.of(make("press", "blank", "die")));
        boolean negative = mode.equals("proof");
        var empty = Map.<String, Long>of();
        var funded = Map.of("blank", 1L);
        var requested = negative ? funded : empty;
        var available = negative ? empty : funded;
        var original = mode.equals("stock") ? requested : available;
        try (var owner = new IntegerCountSearch<>(compiler, "die", 1, requested, Map.of(), Set.of(), Set.of(), false, true, b, 0);
             var model = RecipeCountModel.create(compiler, "die", 1, original, Map.of(), Set.of(), Set.of(), true, b);
             var proofs = new OrderProofs<>(model, b);
             var execution = CountExecution.deferred(model, b);
             var source = new IntegerCountBranch<>(model, execution, "die", 1, available, Map.of(), Set.of(),
                     false, true, b, 0, List.of())) {
            var channel = new PlanChannel<String>(1);
            owner.forward(channel, PlanChannel.Scope.EXACT);
            if (!negative) source.compiledCandidate(new BigInteger[]{BigInteger.ONE}, new PlanStep.Batch("press", 1));
            BranchTurns.drive(source);
            check(negative ? source.proofContradiction : source.state == IntegerCountBranch.State.FOUND,
                    "foreign source missing");
            if (negative) owner.publishContradiction(source);
            else {
                PlanVerifier.verify(source.plan);
                PlanVerifier.verifyRuntimeInventory(source.plan);
                owner.publishWitness(source);
            }
            owner.collectSettled(List.of(source));
            check(owner.joinFullSearch(compiler, "die", 1, available, Map.of(), Set.of(), Set.of(), false, true, b, 0, proofs)
                    == IntegerCountSearch.Handoff.DECLINED, "foreign handoff");
            check(owner.result() == null && !owner.infeasible() && channel.latest().revision() == 0, "foreign transfer");
            while (!owner.step()) {}
            check(owner.infeasible() != negative && (owner.result() != null) == negative, "wrong destination outcome");
            if (negative) {
                PlanVerifier.verify(owner.result());
                PlanVerifier.verifyRuntimeInventory(owner.result());
            }
        }
        check(b.reservedBytes() == 0, "scope leak " + b.reservedBytes());
    }

    private static void inactiveOffer() {
        var b = new PlanningBudget(0, 1_000_000, 64L << 20, () -> false, System::nanoTime);
        var compiler = new GraphCompiler<>(List.of(make("press", "blank", "die")));
        try (var owner = new IntegerCountSearch<>(compiler, "die", 1, Map.of("blank", 1L),
                Map.of(), Set.of(), Set.of(), false, true, b, 0)) {
            check(owner.prepare() && owner.admitted(), "Missing owner before proposal");
            var counts = new BigInteger[]{BigInteger.ONE};
            var word = new PlanStep.Batch("press", 1);
            long open = b.reservedBytes();
            try {
                owner.proposal(counts, null);
                throw new AssertionError("accepted a missing program");
            } catch (NullPointerException expected) {
                check(b.reservedBytes() == open, "unreturned proposal leaked");
            }
            long spare = b.availableBytes();
            b.reserve(spare);
            try (var denied = owner.proposal(counts, word)) {
                owner.collectSettled(List.of(denied));
                check(owner.result() == null && !owner.infeasible(), "admission failure published");
            } finally { b.release(spare); }
            try (var source = owner.proposal(counts, word)) {
                BranchTurns.drive(source);
                var plan = owner.confirmedPlan();
                check(plan != null, "checked proposal held until merge");
                owner.collectSettled(List.of(source));
                check(owner.result() == plan && !owner.infeasible(), "valid proposal lost");
                PlanVerifier.verify(plan);
                PlanVerifier.verifyRuntimeInventory(plan);
            }
        }
        check(b.reservedBytes() == 0, "offer leak");
    }

    public static void main(String[] args) {
        inactiveOffer();
        for (var mode : args.length == 0 ? new String[]{"proof", "foreign", "stock"} : args) run(mode);
    }
}
