// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.List;
import java.util.Map;

/** A failed reservation while indexing one output must never publish an incomplete shared producer index. */
public final class CapturedProducerRetryTest {
    private static final long MEMORY = 32L << 20;
    private static final Map<String, Long> STOCK = Map.of("A", 1L);

    private static PlanningBudget budget(boolean next) {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 8192, MEMORY, () -> false, System::nanoTime, next);
    }

    private static CapturedCatalog.Entry<String> row(String name, String in, String out, String returned) {
        var slot = new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(in, 1), returned, false);
        var recipe = new CapturedRecipe<>(List.of(new CapturedRecipe.Input<>(1, List.of(slot))),
                List.of(new CapturedRecipe.Amount<>(out, 1)), true, false);
        return new CapturedCatalog.Entry<>(name, name, recipe);
    }

    private static void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }

    private static void control(CapturedCatalog<String> catalog, boolean next, String label) {
        var b = budget(next);
        var r = catalog.plan("T", 1L, STOCK, false, true, b);
        System.out.println(label + " result=" + r.plan().result() + " missing=" + r.plan().missingExact()
                + " scope=" + r.coverage() + " cache=" + catalog.producerIndexMetrics());
        require(b.reservedBytes() == 0, label + " leaked memory");
        require(r.plan().feasible(), label + " lost A->T");
        PlanVerifier.verify(r.plan());
    }

    private static void scenario(String mode, boolean next) {
        boolean returned = mode.startsWith("return");
        boolean limited = mode.equals("limited");
        boolean retry = !limited && !mode.equals("close");
        boolean ref = mode.endsWith("Ref");
        String label = mode + " next=" + next;
        var entries = List.of(row("good", "A", returned ? "Y" : "T", returned ? "T" : null),
                row("other", "Q", "Z", null));
        var catalog = new CapturedCatalog<>(entries);
        control(catalog, next, label + " cold");
        require(catalog.producerIndexMetrics().keys() == 0, "expected first request without retained index");
        var b = budget(next);
        try (var w = catalog.begin("T", 1, STOCK, false, true, b)) {
            // On the return path publish Y locally, then test the T return slot's own debit.
            if (returned) require(!w.step(), "unexpected terminal state");
            long held = MEMORY - b.reservedBytes() - (ref ? 144L : 0L);
            b.reserve(held);
            PlanningBudget.Exhausted refusal;
            try {
                w.step();
                throw new AssertionError("memory refusal did not fire");
            } catch (PlanningBudget.Exhausted exhausted) {
                require(exhausted.limit() == PlanningBudget.Limit.MEMORY_LIMIT, "wrong stop " + exhausted.limit());
                refusal = exhausted;
            } finally {
                b.release(held);
            }
            if (limited) {
                require(w.limited(refusal).plan().result() == GraphPlan.Result.MEMORY_LIMIT, "wrong public cut");
            } else if (retry) {
                while (!w.step()) {}
                require(w.result().plan().feasible(), label + " failed to resume");
                PlanVerifier.verify(w.result().plan());
            }
        }
        require(b.reservedBytes() == 0, label + " partial index leaked memory");
        control(new CapturedCatalog<>(entries), next, label + " independent");
        control(catalog, next, label + " later");
    }

    public static void main(String[] args) {
        int bad = 0;
        for (String mode : args.length == 0 ? List.of("close", "limited", "output", "outputRef", "return", "returnRef") : List.of(args))
            for (boolean next : new boolean[]{false, true}) {
                try { scenario(mode, next); }
                catch (AssertionError e) { System.out.println(e); bad++; }
            }
        if (bad != 0) throw new AssertionError("failures=" + bad);
    }
}
