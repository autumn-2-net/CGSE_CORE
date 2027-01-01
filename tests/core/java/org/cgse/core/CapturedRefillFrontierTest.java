// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

import static org.cgse.core.CapturedRecipe.*;

/** Recover the same physical order from a rejected priced balance and a fixed raw invoice. */
public final class CapturedRefillFrontierTest {
    private static Input<String> slot(Random random, String keys) {
        var choices = new ArrayList<Candidate<String>>();
        for (String key : keys.split("")) choices.add(new Candidate<>(new Amount<>(key, 1), null, false));
        if (random != null) Collections.shuffle(choices, random);
        return new Input<>(1, choices, InputMode.INDIVISIBLE);
    }

    private static CapturedCatalog.Entry<String> row(String id, List<Input<String>> slots, String products) {
        var out = new LinkedHashMap<String, Long>();
        for (String key : products.split("")) out.merge(key, 1L, Long::sum);
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(slots,
                out.entrySet().stream().map(e -> new Amount<>(e.getKey(), e.getValue())).toList(), false, false));
    }

    private static final long CAP = 100_000;
    private record Cost(long search, long compilation) {}

    private static void replay(GraphPlan<String> word, Map<String, Long> stock, int amount) {
        AnytimeCaptureChecks.replay(word, stock, "T", amount);
        for (var option : word.alternatives()) AnytimeCaptureChecks.replay(option, stock, "T", amount);
    }

    private static Cost solve(int order, int n, int gaps, int slice) throws Exception {
        // P(A,D), Q, P(C,E), R, [F -> A], P(B,B) restores A and D.
        // Every T consumes one X and Y (directly or through J and K).
        // Replacing one missing unit in either chain is necessary and sufficient.
        var random = order == 2 ? new Random(41) : null;
        var entries = new ArrayList<CapturedCatalog.Entry<String>>();
        entries.add(row("P", List.of(slot(random, "ABC"), slot(random, "DBE"),
                slot(random, order == 0 ? "X" : "J"), slot(random, order == 0 ? "Y" : "K")), "UT"));
        entries.add(row("Q", List.of(slot(random, "U")), "CEBV"));
        entries.add(row("R", List.of(slot(random, "U"), slot(random, "V"), slot(random, "B")),
                order == 2 ? "BBFD" : "BBAD"));
        if (order > 0) {
            entries.add(row("X", List.of(slot(random, "X")), "J"));
            entries.add(row("Y", List.of(slot(random, "Y")), "K"));
        }
        if (order == 2) {
            entries.add(row("H", List.of(slot(random, "F")), "A"));
            Collections.shuffle(entries, random);
        }

        var stock = new LinkedHashMap<String, Long>();
        stock.put("A", 1L);
        stock.put("D", 1L);
        stock.put("X", n - (gaps >= 1 ? 1L : 0L));
        stock.put("Y", n - (gaps >= 2 ? 1L : 0L));
        var budget = new PlanningBudget(0, CAP, CAP, 8192, 64L << 20,
                () -> false, System::nanoTime);
        var work = new CapturedCatalog<>(entries).begin("T", n, stock, false, true, budget)
                .graphMode(GraphMode.FULL).conditionalPreviews(true);
        Map<String, Long> expected = switch (gaps) {
            case 0 -> Map.of();
            case 1 -> Map.of("X", 1L);
            default -> Map.of("X", 1L, "Y", 1L);
        };
        boolean cut = slice < 0;
        PlanningSnapshot<String> paid = null;
        if (slice <= 0) {
            try (work) {
                while (!work.step()) {
                    var prior = work.latest();
                    if (paid != null) {
                        if (prior.plan() == null) throw new AssertionError("withdrew receipt");
                        continue;
                    }
                    if (prior.plan() == null || !prior.plan().missing().equals(expected)) continue;
                    paid = prior;
                    if (cut) {
                        // Interrupt immediately after the first observed full-quality receipt.
                        var stop = AnytimeCaptureChecks.searchCut(budget);
                        var before = new Cost(budget.searchWork(), budget.compilationWork());
                        var retained = work.limited(stop);
                        if (work.limited(stop) != retained ||
                                !before.equals(new Cost(budget.searchWork(), budget.compilationWork())))
                            throw new AssertionError("charged or replaced a completed answer");
                        if (prior.status().originalInfeasible() && !work.latest().status().originalInfeasible())
                            throw new AssertionError("lost published proof");
                        break;
                    }
                }
            }
        } else {
            try (var scheduler = new PlanningScheduler(1, 1, slice, 1_000_000_000L)) {
                scheduler.submit(work, budget).get();
                if (scheduler.slices() < 2) throw new AssertionError("missing continuation");
            }
        }
        if (cut && paid == null) throw new AssertionError("missed early receipt");
        if (paid != null) replay(paid.plan(), stock, n);
        var plan = work.result().plan();
        replay(plan, stock, n);
        if (plan.status().executable() != expected.isEmpty() || !plan.missing().equals(expected))
            throw new AssertionError(order + "/" + gaps + " got " + plan.status() + plan.missing());
        var claims = NextBindingSessionTest.replay(work, GraphMode.FULL).checked();
        if (claims.contains(CapturedProof.Claim.ORIGINAL_INFEASIBLE) != (cut ? work.latest().status().originalInfeasible() : gaps > 0))
            throw new AssertionError("unverified shortage " + claims);
        if (budget.reservedBytes() != 0) throw new AssertionError("workspace leak");
        boolean refused = budget.workRejected();
        if (cut && !refused || refused && (budget.searchWork() <= CAP || budget.remainingWork() != 0) ||
                budget.compilationWork() > CAP)
            throw new AssertionError("incorrect limit accounting " + budget.failureDetail());
        return new Cost(budget.searchWork(), budget.compilationWork());
    }

    public static void main(String[] args) throws Exception {
        for (int order = 0; order < 3; order++) for (int gaps = 0; gaps <= 2; gaps++) {
            int n = order == 1 ? 9 : 24;
            var cost = solve(order, n, gaps, 0);
            var tiny = solve(order, n, gaps, 1);
            if (order < 2 && gaps == 0) {
                if (!cost.equals(tiny)) throw new AssertionError("fixed route charged on resume");
            } else {
                // Competing proposals may reach different physical pairings first.
                // Check deterministic service under an identical preemption policy.
                if (!tiny.equals(solve(order, n, gaps, 1)) || !cost.equals(solve(order, n, gaps, 0)))
                    throw new AssertionError("irreproducible service");
            }
            solve(order, n, gaps, -1);
        }
    }
}
