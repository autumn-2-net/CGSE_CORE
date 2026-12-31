// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

/**
 * Stable service names shared by the branch and reduced subproblem portfolios.
 * Instances on other boxes have separate cursors and tickets even when their
 * algorithm is the same. The quick entry can also be ablated independently.
 */
enum CountAlgorithm {
    FAILURE("failure_repair"), PRIMARY("primary"), CARDINALITY("cardinality"),
    BINS("bin_packing"), COVER_SEARCH("cover_search"), RESIDUAL_FIT("residual_fit"),
    LP("lp"), VIEWS("views"), SCALE("scale"), RECOVERY("recovery"),
    EQUATION("diophantine"), JUMP("jump"), JOIN("mitm"),
    ROUNDING("rounding_repair"), BOOLEAN("boolean"), PARTITION("partition"),
    COMPONENTS("components"), SEPARATOR("separator"), FACES("source_face"),
    PACKING("packing"), CAPACITIES("capacity_congruence"),
    GROUPS("groups"), NETWORK("network"), CONDITIONING("conditioning"),
    DOMAINS("cdcl"), DIAGRAM("diagram"), EXACT("exact_lp"),
    COVER("cover_cuts"), CLIQUES("clique_cuts"), ROUNDING_CUTS("rounding_cuts"), GOMORY("gomory");

    final String id;
    final String quickId;

    CountAlgorithm(String suffix) {
        id = "count_" + suffix;
        quickId = "count_quick_" + suffix;
    }

    boolean enabled(PlanningBudget budget) { return budget.algorithmEnabled(id); }
    boolean quick(PlanningBudget budget) { return enabled(budget) && budget.algorithmEnabled(quickId); }
}
