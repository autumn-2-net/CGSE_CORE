// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedRecipe.*;

/** Snapshot audit G4. Expected answers come from a closed-form stock bound and startup arithmetic. */
public final class NextFrontendTest {
    private static final long WORK = 5_000_000;
    private final boolean next;
    private long work;
    private int funded, missed, wrong, proof;
    private final Map<GraphPlan.Result, Integer> outcomes = new EnumMap<>(GraphPlan.Result.class);

    NextFrontendTest(boolean next) { this.next = next; }

    public static void main(String[] args) {
        for (boolean next : new boolean[]{false, true}) {
            for (boolean reverse : new boolean[]{false, true}) new NextFrontendTest(next).startup(reverse);
            new NextFrontendTest(next).pooled();
        }
    }

    private PlanningBudget budget() {
        return new PlanningBudget(0, WORK, WORK, WORK, 128L << 20, () -> false, System::nanoTime, next);
    }

    private static Candidate<String> option(String key, long cost) {
        return new Candidate<>(new Amount<>(key, cost), null, false);
    }

    private static Input<String> fixed(String key, long cost) {
        return new Input<>(1, List.of(option(key, cost)));
    }

    private static CapturedCatalog.Entry<String> entry(String id, List<Input<String>> inputs, String out, long amount) {
        return new CapturedCatalog.Entry<>(id, id,
                new CapturedRecipe<>(inputs, List.of(new Amount<>(out, amount)), true, false));
    }

    private GraphPlan<String> checkPlan(List<CapturedCatalog.Entry<String>> entries, Map<String, Long> stock,
                                        int amount, boolean possible, String name) {
        var b = budget();
        var result = new CapturedCatalog<>(entries).plan("P", amount, stock, false, true, b);
        var plan = result.plan();
        outcomes.merge(plan.result(), 1, Integer::sum);
        work += b.nodes();
        if (plan.feasible()) {
            if (!possible || !plan.missingExact().isEmpty()) throw new AssertionError("Unfunded publication " + name);
            PlanVerifier.verify(plan);
            plan.initialExact().forEach((k, v) -> {
                if (v.compareTo(BigInteger.valueOf(stock.getOrDefault(k, 0L))) > 0) throw new AssertionError("Overdraw " + name);
            });
            funded++;
        } else if (!possible) {
            if (plan.missingExact().isEmpty() || !result.coverage().complete() &&
                    !((plan.conditionalPreview() || plan.result() == GraphPlan.Result.MISSING_INPUT) &&
                        result.coverage().domains().stream().allMatch(
                            d -> d.total().equals(BigInteger.ONE) || d.expanded().signum() == 0)))
                throw new AssertionError("Lost covered refill " + name);
            var needed = PlanVerifier.initialExact(plan.steps(), plan.recipes(), plan.target(), plan.amount(), plan.seeds());
            needed.forEach((key, count) -> {
                var available = BigInteger.valueOf(stock.getOrDefault(key, 0L))
                        .add(plan.missingExact().getOrDefault(key, BigInteger.ZERO));
                if (available.compareTo(count) < 0) throw new AssertionError("Underfunded preview " + name + "/" + key);
            });
        } else {
            if (plan.result() == GraphPlan.Result.INFEASIBLE) wrong++;
            if (missed++ < 2) System.out.println("miss " + name + " " + plan.result() + " " + b.diagnostics());
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Reservation leak");
        return plan;
    }

    private void summary(String label, int expected) {
        System.out.println("NEXT=" + next + " " + label + " funded=" + funded + " missed=" + missed +
                " falseNegative=" + wrong + " proofs=" + proof + " nodes=" + work + " outcomes=" + outcomes);
        if (wrong != 0 || funded != expected) throw new AssertionError(label);
    }

    private void startup(boolean reverse) {
        var entries = new ArrayList<>(List.of(
                entry("grow", List.of(fixed("A", 2)), "A", 3),
                entry("fill", List.of(fixed("B", 1)), "A", 1),
                entry("deliver", List.of(fixed("A", 1)), "P", 1)));
        if (reverse) Collections.swap(entries, 0, 1);
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (var e : entries) {
            var value = e.recipe().inputs().get(0).candidates().get(0).stack();
            var out = e.recipe().outputs().get(0);
            recipes.add(new GraphRecipe<>(e.id(), e.binding(), List.of(new GraphRecipe.Slot<>(value.what(), value.amount())),
                    Map.of(out.what(), out.amount())));
        }
        for (long a = 0; a <= 2; a++) for (long b = 0; b <= 3; b++) for (int goal : new int[]{2, 3, 5, 50}) {
            var stock = Map.of("A", a, "B", b);
            boolean possible = a + b >= 2;
            checkPlan(entries, stock, goal, possible, stock + "/" + goal);
            if (!possible) {
                var budget = budget();
                try (var search = new IntegerCountSearch<>(new GraphCompiler<>(recipes), "P", goal, stock, Map.of(),
                        Set.of(), Set.of(), false, true, budget, System.nanoTime())) {
                    while (!search.step()) {}
                    if (search.result() != null || !search.infeasible()) throw new AssertionError("Lost startup proof");
                    proof++;
                }
            }
        }
        summary("startup reverse=" + reverse, 36);
    }

    private void pooled() {
        var rng = new Random(41);
        for (int i = 0; i < 600; i++) {
            int nx = 1 + rng.nextInt(4), ny = 1 + rng.nextInt(4), m = 1 + rng.nextInt(4);
            boolean mixed = rng.nextBoolean();
            long ux = 1 + rng.nextInt(3), uy = 1 + rng.nextInt(3), uz = 1 + rng.nextInt(3);
            long a = rng.nextInt(23), b = rng.nextInt(17), c = rng.nextInt(13);
            var input = new Input<>(m, List.of(option("A", ux), option("B", uy), option("C", uz)),
                    mixed ? InputMode.MIXED : InputMode.INDIVISIBLE);
            var entries = List.of(entry("x", List.of(input, fixed("A", 1)), "X", 1),
                    entry("y", List.of(input), "Y", 1),
                    entry("goal", List.of(fixed("X", nx), fixed("Y", ny)), "P", 1));
            long gran = mixed ? 1 : m;
            boolean possible = a >= nx && (a - nx) / (ux * gran) + b / (uy * gran) + c / (uz * gran)
                    >= (nx + ny) * (mixed ? m : 1);
            var plan = checkPlan(entries, Map.of("A", a, "B", b, "C", c), 1, possible, "pool-" + i);
            if (!plan.feasible()) continue;
            for (var rule : plan.recipes().values()) {
                if (rule.binding().equals("goal")) continue;
                long copies = 0, fragments = 0;
                for (var slot : rule.slots()) if (slot.inputSlot() == 0) {
                    long unit = slot.key().equals("A") ? ux : slot.key().equals("B") ? uy : uz;
                    if (slot.amount() % unit != 0) throw new AssertionError("Wrong unit");
                    copies += slot.amount() / unit;
                    fragments++;
                }
                if (copies != m || !mixed && fragments > 1) throw new AssertionError("Invalid binding");
            }
        }
        summary("pooled", 283);
    }
}
