// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static org.cgse.core.CapturedRecipe.*;

/** A fixed binding is immutable. Reachable keys and paid physical
 * verification still belong to the order, even for a public proposal. */
public final class CapturedBindingLookupTest {
    private static final int WIDTH = 4096, WORK = 1_000_000;
    private static final Map<String, Long> STOCK = Map.of("raw", (long) WIDTH, "other", 1L);

    private static PlanningBudget budget(long search, long compilation, long bytes, int write) {
        return new PlanningBudget(0, search, compilation, write, bytes, () -> false, System::nanoTime);
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static CapturedCatalog<String> catalog(boolean distinct) {
        var inputs = new ArrayList<Input<String>>();
        for (int i = 0; i < WIDTH; i++) {
            var key = distinct ? "raw" + i : "raw";
            inputs.add(new Input<>(1, List.of(new Candidate<>(new Amount<>(key, 1), null, false)), InputMode.MIXED));
        }
        var row = new CapturedRecipe<>(inputs, List.of(new Amount<>("out", 1)), false, false);
        return new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("make", "bench", row)));
    }

    private static GraphPlan<String> order(CapturedCatalog<String> c, PlanningBudget b, GraphPlan<String> proposal) {
        try (var work = c.begin("out", 1, STOCK, false, true, b).reuseCandidate(proposal)) {
            while (!work.step()) {}
            var result = work.result();
            var plan = result.plan();
            check(plan.status().executable() && plan.initialExact().equals(Map.of("raw", BigInteger.valueOf(WIDTH))) &&
                    plan.recipes().get("make#0").slots().size() == WIDTH, "wrong physical binding");
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
            return plan;
        } finally { check(b.reservedBytes() == 0, "retained order workspace"); }
    }

    private static void fixed() {
        var c = catalog(false);
        order(c, budget(WORK, WORK, 16L << 20, 4096), null);
        var retained = order(c, budget(WORK, WORK, 16L << 20, 4096), null);
        var binding = retained.recipes().get("make#0");
        long resident = c.retainedCacheBytes();
        check(resident > c.producerIndexMetrics().estimatedBytes(), "missing retained binding");
        var account = budget(WORK, 128, 64L << 10, 0);
        var borrowed = order(c, account, null);
        check(borrowed.recipes().get("make#0") == binding && account.cacheAccessWork() > 0 &&
                account.cachePreparationWork() == 0 && account.searchWork() > 0 && account.compilationWork() > 0,
                "new order lost its own discovery");
        var paid = budget(WORK, 1, 64L << 10, 0);
        var replay = order(c, paid, retained);
        check(replay.steps() == retained.steps() && replay.recipes().get("make#0") == binding &&
                paid.compilationWork() == 1 && paid.searchWork() > 0 && paid.cacheAccessWork() >= WIDTH / 4 &&
                paid.diagnostics().contains("accepted; captured_recipes="), "redecoded a paid singleton");
        var slots = new ArrayList<>(binding.slots());
        slots.set(WIDTH - 1, new GraphRecipe.Slot<>("other", 1, WIDTH - 1));
        var changed = new GraphRecipe<>("make#0", "bench", slots, binding.outputs());
        var stale = new GraphPlan<>("out", 1, false, retained.steps(), Map.of("make#0", changed),
                Map.of("other", 1L, "raw", WIDTH - 1L), Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
        PlanVerifier.verifyRuntimeInventory(stale);
        var matched = budget(account.searchWork(), account.compilationWork(), 64L << 10, 0);
        var fresh = order(c, matched, stale);
        check(fresh.status().equals(borrowed.status()) && !matched.workRejected() &&
                matched.cacheAccessWork() >= WIDTH / 4 && matched.diagnostics().contains("reason=recipe_semantics"),
                "stale final port spent the new solve's work");
        var lost = budget(WORK, WORK, 16L << 20, 0);
        try (var work = c.begin("out", 1, Map.of(), false, true, lost).reuseCandidate(retained)) {
            while (!work.step()) {}
            check(!work.result().plan().status().executable() && lost.searchWork() > 0, "borrowed old funds");
        }
        check(lost.reservedBytes() == 0 && resident == c.retainedCacheBytes(), "changed retained storage");
    }

    private static void distinct() {
        var c = catalog(true);
        for (int run = 0; run < 4; run++) {
            var b = budget(WORK, WORK, 16L << 20, run < 2 ? 4096 : 0);
            try (var work = c.begin("out", 1, Map.of(), false, true, b)) {
                try {
                    while (work.coverage().revision() == 0) {
                        long mark = b.compilationWork();
                        check(!work.resume(null).finished(), "early answer");
                        if (run >= 2) check(b.compilationWork() - mark < 16, "unbounded hot dependency scan");
                        if (run == 2 && b.compilationWork() >= WIDTH / 2) b.cancel();
                    }
                    check(run != 2 && work.coverage().complete() && b.compilationWork() >= WIDTH &&
                            work.coverage().domains().get(0).expanded().equals(BigInteger.ONE), "incomplete discovery");
                } catch (CancellationException cancelled) {
                    check(run == 2 && work.latest().plan() == null && work.coverage().revision() == 0,
                            "published an interrupted discovery");
                }
            }
            check(b.reservedBytes() == 0 && b.searchWork() == 0, "retained discovery");
        }
    }

    public static void main(String[] args) {
        fixed();
        distinct();
    }
}
