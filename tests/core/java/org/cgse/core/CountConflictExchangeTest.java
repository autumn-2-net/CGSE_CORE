// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

public final class CountConflictExchangeTest {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    // A successful order needs at least one of the two sources. All
    // coefficients are positive, hence every conjunction below is forbidden.
    private static CountConflict clause(int boost) {
        return new CountConflict(List.of(new ExactLinearProgram.Constraint(
                Map.of(0, BigInteger.ONE, 1, BigInteger.valueOf(boost)), BigInteger.ZERO)));
    }

    private static RecipeCountModel<String> model(PlanningBudget b, String goal) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 2; i++) recipes.add(new GraphRecipe<>("p" + i, "p" + i,
                List.of(new GraphRecipe.Slot<>("R", 1)), Map.of(goal, 1L)));
        return Objects.requireNonNull(RecipeCountModel.forProofs(new GraphCompiler<>(recipes), goal, 1,
                Map.of("R",1L), Map.of(), Set.of(), Set.of(), true, b));
    }

    private static void exchange(boolean publishing) {
        var b = new PlanningBudget(0, 4_000_000, 4_000_000, 8192, 64L << 20, () -> false, System::nanoTime, true);
        try (var shared = new OrderProofs<>(model(b, "T"), b);
             var local = model(b, "T"); var pool = new CountConflictPool(b);
             var foreign = model(b, "U")) {
            var exchange = shared.connect(local, pool);
            Runnable within = publishing ? exchange::publish : exchange::receive;
            var a = clause(1);
            if (publishing) pool.add(List.of(a));
            else shared.publish(shared.model, List.of(a));
            var tiny = b.availableBytes();
            b.reserve(tiny);
            try {
                within.run();
                check((publishing ? shared.forModel(local) : pool.snapshot()).isEmpty(), "ignored pressure");
                var work = b.nodes();
                within.run();
                check(work == b.nodes(), "pressure without release repeated translation");
            } finally { b.release(tiny); }
            within.run();
            check((publishing ? shared.forModel(local) : pool.snapshot()).equals(List.of(a)), "missed retry");
            var work = b.nodes();
            for (int i = 0; i < 200; i++) within.run();
            check(work == b.nodes(), "unchanged receiver replayed the stream");
            check(shared.forModel(foreign).isEmpty(), "unrelated catalog");
            local.graphMode = GraphMode.ACYCLIC;
            check(shared.forModel(local).isEmpty(), "reduced graph proof");
            local.graphMode = GraphMode.FULL;

            for (int id = 2; id <= 130; id++) {
                if (publishing) shared.publish(shared.model, List.of(clause(id)));
                else pool.add(List.of(clause(id)));
            }
            check((publishing ? shared.forModel(local) : pool.snapshot()).contains(a), "spurious eviction");
            long request = b.availableBytes() + 1;
            try (var pressure = b.retained(publishing ? shared : pool)) {
                b.reserve(request);
            }
            check(!(publishing ? shared.forModel(local) : pool.snapshot()).contains(a), "fixture did not evict");
            try {
                within.run();
                work = b.nodes();
                within.run();
                check(work == b.nodes(), "eviction retried despite unchanged shortage");
            } finally { b.release(request); }
            within.run();
            check((publishing ? shared.forModel(local) : pool.snapshot()).contains(a), "lost eviction invalidation");
        }
        check(b.reservedBytes() == 0, "leaked handoff memory");
    }

    public static void main(String[] args) {
        exchange(false);
        exchange(true);
    }
}
