// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

/** Build the same admission used by a count view, with explicit test ownership. */
final class CountPackingChecks {
    private CountPackingChecks() {}

    static CountPackingAdmission prepare(CountModelViews.View view, PlanningBudget budget) {
        return prepare(view, new CountModelViews.Domains(view.lower(), view.upper(), 0), budget);
    }

    static CountPackingAdmission prepare(CountModelViews.View view, CountModelViews.Domains domains,
                                         PlanningBudget budget) {
        var offer = new CountPackingAdmission();
        resolve(offer, view, domains, budget);
        return offer;
    }

    static CountPackingStructure structure(CountModelViews.View view, CountModelViews.Domains domains,
                                            PlanningBudget budget) {
        return resolve(new CountPackingAdmission(), view, domains, budget);
    }

    private static CountPackingStructure resolve(CountPackingAdmission offer, CountModelViews.View view,
                                                  CountModelViews.Domains domains, PlanningBudget budget) {
        try {
            CountPackingStructure result;
            do { result = offer.resolve(view, domains, budget); } while (offer.preparing());
            return result;
        } catch (RuntimeException | Error failure) {
            offer.close();
            throw failure;
        }
    }

    static CountPackingCore start(CountPackingStructure structure, PlanningBudget budget) {
        var offer = new CountPackingAdmission();
        offer.publish(structure);
        return offer.start(budget);
    }

    static boolean atLimit(Throwable error, PlanningBudget budget) {
        Throwable cause = error instanceof java.util.concurrent.ExecutionException ? error.getCause() : error;
        return cause instanceof PlanningBudget.Exhausted exhausted &&
                exhausted.limit() == PlanningBudget.Limit.SEARCH_LIMIT && budget.remainingWork() == 0;
    }

    /** The rejected operation is recorded as attempted work. It must not deliver a proposal. */
    static void exhaust(PlanningBudget budget, Runnable next) {
        budget.charge(budget.remainingWork());
        try {
            next.run();
            throw new AssertionError("Ignored the actual request boundary");
        } catch (PlanningBudget.Exhausted exhausted) {
            if (!atLimit(exhausted, budget)) throw exhausted;
        }
    }
}
