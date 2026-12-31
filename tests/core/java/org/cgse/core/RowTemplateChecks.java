// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Feed the real verifier. Tests cannot label an arbitrary row as paid. */
final class RowTemplateChecks {
    private RowTemplateChecks() {}

    static void offer(CountRowTemplates cache, RecipeCountModel<?> model, List<ExactLinearProgram.Constraint> source,
                      CountLpLearning.Cut cut, PlanningBudget budget) {
        certify(cache, model, source, cut, budget, budget, false);
    }

    /** The optional storage tests observe only the caller's storage account.
     * A separate, explicitly funded account first compiles and proves the cut. */
    static void quotients(CountRowTemplates cache, RecipeCountModel<?> model,
                          List<ExactLinearProgram.Constraint> quotients, CountLpLearning.Cut cut, PlanningBudget storage) {
        var paid = new PlanningBudget(0, 100_000, 8L << 20, () -> false, System::nanoTime);
        try {
            certify(cache, model, quotients, cut, paid, storage, true);
        } finally {
            if (paid.searchWork() == 0 || paid.reservedBytes() != 0) throw new AssertionError("Unpaid or leaked setup");
        }
    }

    private static void certify(CountRowTemplates cache, RecipeCountModel<?> model,
                                List<ExactLinearProgram.Constraint> source, CountLpLearning.Cut cut,
                                PlanningBudget paid, PlanningBudget storage, boolean normalized) {
        int width = model.recipes.size();
        var low = new BigInteger[width];
        var high = new BigInteger[width];
        Arrays.fill(low, BigInteger.ZERO);
        Arrays.fill(high, BigInteger.valueOf(100));
        try (var views = CountModelViews.create(normalized ? model.constraints : source, low, high, paid);
             var pool = CountViewCuts.create(paid, views.original())) {
            views.retainTemplates(model);
            var view = views.original();
            if (normalized) {
                views.compileLight();
                view = views.available().stream().filter(v -> v.name().equals("normalized")).findFirst().orElseThrow();
                Map<Integer, BigInteger> parents = new TreeMap<>();
                for (var term : cut.parents().entrySet()) {
                    int id = view.rows().indexOf(source.get(term.getKey()));
                    if (id < 0) throw new AssertionError("Missing paid quotient");
                    parents.put(id, term.getValue());
                }
                cut = new CountLpLearning.Cut(cut.row(), parents, cut.divisor());
            }
            pool.publish(view, List.of(cut), new CountFactCursor(0), new Object(),
                    verified -> cache.remember(model, views, verified, storage));
            if (normalized && pool.version() != 1) throw new AssertionError("Fixture proof rejected");
        }
    }
}
