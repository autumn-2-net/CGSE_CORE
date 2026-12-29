// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/** Price and verify an alternative order of the selected runs. Only
 * explicit reserves carry across orders. The opening is recomputed. */
final class RefillPeriods<K> implements AutoCloseable {
    private final GraphCompiler<K> compiler;
    private final RefillProducerOrder<K> order;
    private final GraphPlan<K> original;
    private final Map<K, Long> stock, mandatory;
    private final Set<K> external;
    private final Set<String> excluded;
    private final boolean force;
    private final PlanningBudget budget;
    private final CountPeriodOrder<K> ordering;
    private AllocationSearch.Candidate<K> assembly;
    private RefillWitnessCheck<K> check;
    private RefillFrontier<K> ranking;
    private GraphPlan<K> result;

    RefillPeriods(GraphCompiler<K> compiler, RefillProducerOrder<K> order, GraphPlan<K> original,
                  Map<K, Long> stock, Map<K, Long> mandatory, Set<K> external, Set<String> excluded,
                  boolean force, PlanningBudget budget) {
        this.compiler = compiler;
        this.order = order;
        result = this.original = original;
        this.stock = stock;
        this.mandatory = mandatory;
        this.external = external;
        this.excluded = excluded;
        this.force = force;
        this.budget = budget;
        ordering = new CountPeriodOrder<>(order, original.steps(), original.recipes(), original.knownPatternTimes(),
                original.target(), stock, original.missingExact().keySet(), budget);
    }

    boolean step() {
        if (assembly == null) {
            if (!ordering.step()) return false;
            if (ordering.result() == null) return true;
            assembly = new AllocationSearch.Candidate<>(ordering.result(), original.recipes(), original.target(),
                    original.amount(), stock, mandatory, external, original.preserveSeeds(), force, true, budget,
                    System.nanoTime()).startupCatalog(compiler.verificationCatalog(), excluded);
            return false;
        }
        if (check == null) {
            if (!assembly.step()) return false;
            if (assembly.plan == null) return true;
            check = new RefillWitnessCheck<>(compiler, stock, external, mandatory, excluded, force, budget);
            check.compareOpening(original);
            check.fromAssembly(assembly);
        }
        var offer = assembly.plan;
        if (!check.step(offer)) return false;
        if (!check.accepted()) return true;
        if (offer.feasible()) { result = offer; return true; }
        if (ranking == null) {
            // The proof status of the original inventory is request-wide.
            // No price or seed optimum follows a change of opening form.
            offer = offer.reportedInDomain(original.result(), budget.nodes(), offer.planningNanos());
            // A checked improvement must survive a yield in the full archive comparison.
            var price = check.relation(original);
            result = price == null ? RefillPublication.interrupted(original, offer, budget)
                    : price.provisional(original, offer, false, budget);
            if (returnedOpening(offer)) {
                // An existing one-unit bill already attains the discrete
                // lower bound on its support. Only a form already stocked
                // breaks this tie; preserve the other witness and its proof.
                var key = offer.missingExact().keySet().iterator().next();
                boolean prefer = !PlanRetention.unitBill(original) || PlanningInventory.exactAmount(stock, key).signum() > 0;
                ranking = RefillFrontier.trade(original, offer, prefer, budget);
            } else ranking = RefillFrontier.trade(original, offer, budget);
            ranking.priced(price);
        }
        if (!ranking.step()) return false;
        result = ranking.result();
        return true;
    }

    // Alternative cuts of a closed loop have incomparable prices. Prefer
    // starting from a returned form over buying an absent input to delivery.
    // Keep both receipts. Never compare raw counts of different materials.
    private boolean returnedOpening(GraphPlan<K> offer) {
        if (original.missingExact().size() != 1 || offer.missingExact().size() != 1) return false;
        K old = original.missingExact().keySet().iterator().next();
        K key = offer.missingExact().keySet().iterator().next();
        var a = order.get(old);
        var b = order.get(key);
        if (key.equals(old) || a == null || b == null || !a.cycle || a.componentId != b.componentId) return false;
        var exit = ordering.exit(a.componentId);
        return exit != null &&
                exit.inputs().containsKey(old) && exit.outputs().containsKey(key) &&
                PlanningInventory.exactAmount(stock, old).signum() == 0 &&
                assembly.summary.delta(key).add(PlanningInventory.exactAmount(stock, key)).signum() >= 0;
    }

    long takeCharge() {
        if (assembly != null && assembly.plan != null) {
            // Assembly may rebuild the root around unchanged period nodes.
            var word = assembly.plan.steps();
            if (result.steps() == word) return ordering.takeCharge();
            for (var option : result.alternatives()) if (option.steps() == word) return ordering.takeCharge();
        }
        return 0;
    }

    GraphPlan<K> result() { return result; }

    @Override public void close() {
        if (check != null) check.reset();
        if (assembly != null) assembly.close();
        ordering.close();
    }
}
