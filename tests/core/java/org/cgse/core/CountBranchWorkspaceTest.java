// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

/** Real assembly, replay and incumbent transfer. Only the proposal and scheduling are controlled. */
public final class CountBranchWorkspaceTest {
    private static final List<GraphRecipe<String>> CYCLE = List.of(
            new GraphRecipe<>("a", "a", List.of(new GraphRecipe.Slot<>("x", 1)), Map.of("y", 1L)),
            new GraphRecipe<>("z", "z", List.of(new GraphRecipe.Slot<>("y", 1)), Map.of("x", 1L, "p", 1L)));

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static PlanningBudget budget(long bytes) {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 0, bytes, () -> false, System::nanoTime);
    }

    private static void small(boolean funded) {
        var b = budget(1L << 20);
        var recipe = new GraphRecipe<>("a", "a", List.of(new GraphRecipe.Slot<>("x", 1)), Map.of("p", 1L));
        try (var s = new IntegerCountSearch<>(new GraphCompiler<>(List.of(recipe)), "p", 1,
                funded ? Map.of("x", 1L) : Map.of(), Map.of(), Set.of(), Set.of(), false, true, b, 0)) {
            while (!s.step()) b.charge(1);
            check(s.infeasible() != funded && (s.result() != null) == funded, "small original order");
            if (funded) PlanVerifier.verify(s.result());
        }
        check(b.reservedBytes() == 0, "small order retained memory");
    }

    private static PlanStep word(String shape, int pairs) {
        PlanStep a = new PlanStep.Batch("a", 1), z = new PlanStep.Batch("z", 1);
        var pair = new PlanStep.Sequence(List.of(a, z));
        if (shape.equals("repeat")) return new PlanStep.Repeat(pair, pairs);
        if (shape.equals("deep")) {
            PlanStep body = pair;
            for (int i = 1; i < pairs; i++) body = new PlanStep.Sequence(List.of(a, z, body));
            return body;
        }
        var children = new ArrayList<PlanStep>();
        for (int i = 0; i < pairs; i++) {
            children.add(shape.equals("shared") ? a : new PlanStep.Batch("a", 1));
            children.add(shape.equals("shared") ? z : new PlanStep.Batch("z", 1));
        }
        return new PlanStep.Sequence(children);
    }

    private static void handoff(String shape, int pairs, boolean refuse) throws Exception {
        var pool = new PlanningMemory(16L << 20);
        var b = budget(16L << 20).memory(pool);
        var worker = Executors.newSingleThreadExecutor();
        try (var s = new IntegerCountSearch<>(new GraphCompiler<>(CYCLE), "p", pairs, Map.of("x", 1L),
                Map.of(), Set.of(), Set.of(), false, true, b, 0)) {
            check(s.prepare() && s.admitted(), "missing owner before handoff");
            long initial = b.reservedBytes();
            long active;
            var n = BigInteger.valueOf(pairs);
            try (var branch = s.proposal(new BigInteger[]{n, n}, word(shape, pairs))) {
                worker.submit(() -> {
                    try (var paid = b.work(PlanningBudget.Phase.SOLVE)) {
                        long opening = branch.workspace();
                        check(opening > 0, "unowned lifted word before first turn");
                        long held = refuse ? b.availableBytes() : 0;
                        b.reserve(held);
                        try {
                            while (branch.state == IntegerCountBranch.State.OPEN)
                                BranchTurns.drive(branch);
                        } finally {
                            b.release(held);
                        }
                        if (!refuse && shape.equals("deep"))
                            check(branch.workspace() > opening, "suspended folds were not accounted");
                    }
                }).get(30, TimeUnit.SECONDS);
                check(!s.confirmedInfeasible() && !branch.proofContradiction, "proposal closed a model");
                if (refuse) {
                    check(branch.state == IntegerCountBranch.State.UNRESOLVED && s.confirmedPlan() == null,
                            "a refused top-up published a result");
                    return;
                }
                // Publishing stamps a running status. Both shells must share
                // the exact paid execution, bindings and physical inventory.
                var published = s.confirmedPlan();
                check(branch.state == IntegerCountBranch.State.FOUND &&
                                PlanRetention.sameWitness(published, branch.plan) && published.status().executable(),
                        "missing physically checked result before handoff");
                active = branch.workspace();
                if (shape.equals("repeat")) check(branch.workspace() < (256L << 10), "charged per repeated firing");
                // Worker has stopped. The coordinator can transfer even when no further debit is possible.
                b.charge(b.remainingWork());
                long held = b.availableBytes();
                b.reserve(held);
                try {
                    s.collectSettled(List.of(branch));
                    s.collectSettled(List.of(branch));
                    check(branch.workspace() == 0 && b.availableBytes() == 0, "unpaid or duplicate transfer");
                    check(s.confirmedPlan() == published && PlanRetention.sameWitness(published, branch.plan),
                            "lost a published plan");
                } finally {
                    b.release(held);
                }
            }
            long retained = b.reservedBytes() - initial;
            check(retained > 0 && retained < active, "transferred scratch with the plan");
            if (shape.equals("shared")) check(retained >= 2L * pairs * 8, "shared sequence slots omitted");
            if (shape.equals("flat")) check(retained > (2L << 20), "long plan clipped by old ceiling");
            check(pool.used() == b.reservedBytes(), "branch and incumbent disagreed with shared memory");
            PlanVerifier.verify(s.confirmedPlan());
        } finally {
            worker.shutdownNow();
            check(b.reservedBytes() == 0 && pool.used() == 0, "cross-thread workspace leak");
            b.closeMemory();
        }
    }

    // The same encoded cycle fits in a small workspace regardless of how
    // many times it will execute. Handoff still has to visit every opcode.
    private static void compressed(int pairs, long repetitions) {
        var b = budget(512L << 10);
        var amount = Math.multiplyExact((long) pairs, repetitions);
        var count = BigInteger.valueOf(amount);
        var word = new PlanStep.Repeat(word("flat", pairs), repetitions);
        try (var s = new IntegerCountSearch<>(new GraphCompiler<>(CYCLE), "p", amount, Map.of("x", 1L),
                Map.of(), Set.of(), Set.of(), false, true, b, 0);
             var branch = s.proposal(new BigInteger[]{count, count}, word)) {
            while (branch.state == IntegerCountBranch.State.OPEN) BranchTurns.drive(branch);
            var plan = s.confirmedPlan();
            check(plan != null && plan.status().executable() && plan.missingExact().isEmpty(), "compressed word lost");
            PlanVerifier.verify(plan);
        }
        check(b.reservedBytes() == 0, "compressed word retained memory");
    }

    public static void main(String[] args) throws Exception {
        for (int pairs : new int[]{30, 32, 128, 512}) {
            compressed(pairs, 1);
            compressed(pairs, 10_000_000);
        }
        small(true);
        small(false);
        handoff("repeat", 100_000_000, false);
        handoff("shared", 8192, false);
        handoff("flat", 8192, false);
        handoff("deep", 512, false);
        handoff("flat", 2048, true);
    }
}
