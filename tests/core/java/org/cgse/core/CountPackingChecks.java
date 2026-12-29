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
}
