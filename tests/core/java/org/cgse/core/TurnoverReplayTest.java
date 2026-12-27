// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CountProof.Verdict.*;

/** Gross forced delivery may need the whole multiset even if only one
 * firing would be more efficient. A second binding may supply startup. */
public final class TurnoverReplayTest {
    private static final long WORK = 1_000_000, MEMORY = 32L << 20;

    private static GraphRecipe<Integer> grow(String id, long amount, long product, boolean use, boolean give) {
        var slots = new ArrayList<>(List.of(new GraphRecipe.Slot<>(0, amount)));
        if (use) slots.add(new GraphRecipe.Slot<>(1, 1));
        return new GraphRecipe<>(id, id, slots, give ? Map.of(0, product, 1, 1L) : Map.of(0, product));
    }

    private static void test(boolean flow, boolean redundant, long copies) throws Exception {
        var a = flow ? grow("make", 1, 1, false, true) : grow("make", 1, 3, false, false);
        var b = flow ? grow("finish", 2, 5, true, true) : grow("finish", 1, redundant ? 1 : 2, false, false);
        var recipes = Map.of(a.id(), a, b.id(), b);
        var compiler = new GraphCompiler<>(List.of(a, b));
        long amount = copies * (flow ? 6 : redundant ? 4 : 5);
        Map<Integer, Long> initial = flow ? redundant ? Map.of(0, 3L, 1, 1L) : Map.of(0, 3L) : Map.of(0, 2 * copies);
        var body = new PlanStep.Sequence(List.of(new PlanStep.Batch(a.id(), 1), new PlanStep.Batch(b.id(), 1)));
        PlanStep step = copies == 1 ? body : new PlanStep.Repeat(body, copies);
        var plan = new GraphPlan<>(0, amount, false, step, recipes, initial, Map.of(), Map.of(),
                GraphPlan.Result.FEASIBLE, 0, 0);
        var budget = new PlanningBudget(0, WORK, WORK, 8192, MEMORY, () -> false, System::nanoTime);
        try (var verify = new PlanVerification<>(plan, budget)) {
            while (!verify.step()) {}
            try (var online = new ForceCraftProof<>(plan, verify, Map.of(), budget)) {
                while (!online.step()) {}
                if (online.proved() == redundant) throw new AssertionError(online.outcome());
            }
        }
        var order = new CapturedBounds.Order<>(0, amount, initial, Set.of(), Map.of(), true);
        var subject = Subject.fixed(compiler, order, false, GraphMode.FULL, true);
        var input = fixedTarget(compiler, 0, amount, initial, Set.of(), Map.of(), false, true, GraphMode.FULL, true, WORK, MEMORY);
        var empty = new CapturedCatalog.Coverage(0, List.of(), false);
        var cert = subject.export(new CapturedCatalog.Result<>(plan, empty), CapturedBounds.Facts.empty(), WORK, MEMORY);
        var path = java.nio.file.Files.createTempFile("forced", ".cgd");
        try {
            write(path, cert);
            cert = read(path);
        } finally {
            java.nio.file.Files.deleteIfExists(path);
        }
        var result = verifyAgainst(cert, input, WORK, MEMORY);
        if (result.coverage() != VERIFIED || !result.anchored() || (result.execution() == VERIFIED) == redundant)
            throw new AssertionError(flow + "/" + redundant + "/" + copies + " " + result);
        if (redundant || copies != 1) return;
        // A cut while folding the word or proving indispensability cannot
        // become an infeasible order, even if all pattern ids are known.
        for (long work = 1; work < 1024; work++) {
            var r = verifyAgainst(cert, input, work, MEMORY);
            if (r.execution() == VERIFIED) return;
            if (r.execution() != INCOMPLETE || !r.checked().isEmpty()) throw new AssertionError(r);
        }
        throw new AssertionError("No bounded replay");
    }

    // Independent subword oracle, including all reorderings. Each generated
    // firing consumes (a,b) and returns (c,d), all in physical units.
    private record Firing(int a, int b, int c, int d) {}

    private static boolean shorter(List<Firing> steps, int mask, int a, int b, int left, int goal) {
        if (left <= 0) return false;
        if (a >= goal) return true;
        for (int i = 0; i < steps.size(); i++) if ((mask & (1 << i)) != 0) {
            var f = steps.get(i);
            if (a >= f.a && b >= f.b &&
                    shorter(steps, mask ^ (1 << i), a - f.a + f.c, b - f.b + f.d, left - f.c, goal))
                return true;
        }
        return false;
    }

    private static void oracle() {
        var rng = new Random(0x42d92c87L);
        int accepted = 0, redundant = 0;
        for (int sample = 0; sample < 800; sample++) {
            var steps = new ArrayList<Firing>();
            int start = 1 + rng.nextInt(6), other = rng.nextInt(3);
            int a = start, b = other, gross = 0;
            var recipes = new LinkedHashMap<String, GraphRecipe<Integer>>();
            var ops = new ArrayList<Instruction>();
            var order = new ArrayList<Integer>();
            int n = 2 + rng.nextInt(5);
            for (int i = 0; i < n; i++) {
                String id = "r" + i;
                var f = new Firing(rng.nextInt(Math.min(a, 4) + 1), rng.nextInt(Math.min(b, 2) + 1),
                        1 + rng.nextInt(4), rng.nextInt(3));
                steps.add(f);
                a += f.c - f.a;
                gross += f.c;
                b += f.d - f.b;
                var slots = new ArrayList<GraphRecipe.Slot<Integer>>();
                if (f.a > 0) slots.add(new GraphRecipe.Slot<>(0, f.a));
                if (f.b > 0) slots.add(new GraphRecipe.Slot<>(1, f.b));
                recipes.put(id, new GraphRecipe<>(id, id, slots,
                        f.d == 0 ? Map.of(0, (long) f.c) : Map.of(0, (long) f.c, 1, (long) f.d)));
                order.add(ops.size());
                ops.add(new Instruction(Kind.BATCH, id, List.of(), 1));
            }
            int net = a - start;
            if (net < 1 || net >= gross) continue;
            int amount = net + 1 + rng.nextInt(Math.min(start, gross - net));
            ops.add(new Instruction(Kind.SEQUENCE, null, order, 1));
            var word = new Witness(recipes, ops, other == 0 ? Map.of(0, bi(start)) : Map.of(0, bi(start), 1, bi(other)), Map.of());
            var req = new Request(0, amount, Map.of(0, (long) start, 1, (long) other), Set.of(), Map.of(), false, true);
            boolean proved = CapturedTurnover.indispensable(word, req, bi(net), bi(amount), new Guard(WORK, MEMORY));
            if (proved) accepted++;
            if (shorter(steps, (1 << n) - 1, start, other, amount, a)) {
                if (proved) throw new AssertionError(sample + ": " + steps);
                redundant++;
            }
        }
        if (accepted == 0 || redundant == 0) throw new AssertionError("Unexercised proof domain");
        System.out.println("indispensable=" + accepted + " shorter_subwords=" + redundant);
    }

    private static java.math.BigInteger bi(int value) { return java.math.BigInteger.valueOf(value); }

    public static void main(String[] args) throws Exception {
        oracle();
        test(false, true, 1);
        test(true, true, 1);
        test(false, false, 1);
        test(true, false, 1);
        test(false, false, 1L << 60);
    }
}
