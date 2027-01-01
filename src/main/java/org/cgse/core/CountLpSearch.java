// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Boolean LP and optional searches with their own reversible coordinate snapshot. */
final class CountLpSearch implements CountCursor.Proving {
    private static final String LCG = "count_lp_lcg", HINT = "count_lp_repair_hint";
    private static final String NEAR = "count_lp_proximity", CORE = "count_lp_core";
    private final PlanningBudget budget;
    private final CountCanonicalModel canonical;
    private final CountLcg search;
    private CountLpLearning.Session hint;
    private CountLpLearning.Result root;
    private final CountReduction.Coordinates coordinates;
    private final int[] column;
    private final boolean singleWord;
    private BigInteger[] counts;
    private final AnytimeQueue queue;
    private AnytimeQueue.Ticket near, wide;
    private long memory;
    private boolean complete, coreInfeasible;
    private CountModelViews.View sharingView;
    private CountFactCursor publishedCuts = new CountFactCursor();
    private CountLpProximity proximity;
    private boolean priced, offeredRepairs;
    private String producer;

    @Override public String candidateOrigin() { return producer; }
    private CountLpCoreSearch core;

    private CountLpSearch(PlanningBudget budget, CountCanonicalModel canonical, CountLcg search,
                          CountReduction.Coordinates coordinates, int[] representatives, long memory) {
        this.budget = budget;
        this.canonical = canonical;
        this.search = search;
        this.coordinates = coordinates;
        // Compile the two permutations once. The cost of lifting one
        // Boolean point belongs to the scout, not to the result reader.
        int[] order = canonical.order();
        singleWord = order.length <= Long.SIZE;
        int[] inverse = new int[order.length];
        for (int j = 0; j < order.length; j++) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            inverse[order[j]] = j;
        }
        column = new int[coordinates.roots().size()];
        for (int i = 0; i < column.length; i++) {
            budget.charge(1);
            int root = coordinates.roots().get(i);
            column[i] = root < 0 ? -1 : inverse[Arrays.binarySearch(representatives, root)];
        }
        this.memory = memory;
        queue = new AnytimeQueue(budget);
        if (search != null) queue.add(CountLcg.class, LCG);
        else {
            hint = new CountLpLearning.Session(false);
            queue.add(hint, HINT);
        }
    }

    static CountLpSearch create(CountReduction reduction, int originalVariables, PlanningBudget budget) {
        boolean tree = budget.algorithmEnabled(LCG);
        boolean standalone = budget.algorithmEnabled(HINT) &&
                (budget.algorithmEnabled(NEAR) || budget.algorithmEnabled(CORE));
        if (!CountAlgorithm.LP.enabled(budget) || !tree && !standalone) return null;
        int variables = reduction.variables();
        var original = reduction.rows();
        if (variables < 2 || originalVariables < variables) return null;
        long bytes = 4096L + 256L * variables + 128L * original.size() + 96L * originalVariables;
        if (!budget.tryReserveAfterCache(bytes)) return null;
        CountCanonicalModel canonical = null;
        CountLcg search = null;
        try {
            BigInteger[] lower = reduction.lower(), upper = reduction.upper();
            for (int i = 0; i < variables; i++) {
                budget.charge(1);
                if (lower[i].signum() < 0 || upper[i] == null || upper[i].compareTo(BigInteger.ONE) > 0) return null;
            }
            var source = new ArrayList<ExactLinearProgram.Constraint>();
            int[] degrees = new int[variables];
            boolean weighted = false;
            for (var row : original) {
                if (!CountLpProjection.finite(row.upper())) return null;
                BigInteger maximum = BigInteger.ZERO;
                int free = 0;
                boolean rowWeighted = false;
                for (var term : row.terms().entrySet()) {
                    budget.charge(1);
                    int id = term.getKey();
                    if (!CountLpProjection.finite(term.getValue())) return null;
                    BigInteger endpoint = term.getValue().signum() > 0 ? upper[id] : lower[id];
                    if (endpoint.signum() != 0) maximum = maximum.add(term.getValue());
                    if (!lower[id].equals(upper[id])) {
                        free++;
                        rowWeighted |= term.getValue().abs().compareTo(BigInteger.ONE) > 0;
                    }
                }
                // Domain-tautological rows need not be copied into every LP.
                if (maximum.compareTo(row.upper()) <= 0) continue;
                source.add(row);
                if (free > 1) {
                    weighted |= rowWeighted;
                    budget.wordOperations(0, row.terms().size());
                    for (int id : row.terms().keySet()) if (!lower[id].equals(upper[id])) degrees[id]++;
                }
            }
            int overlap = 0;
            for (int degree : degrees) if (degree > 1) overlap++;
            // Prefer this route for intersecting weighted choices. Pure unit
            // structure and isolated rows retain the cheaper existing solvers.
            if (!weighted || overlap < 2) return null;
            canonical = CountCanonicalModel.create(source, lower, upper, budget);
            if (canonical == null) canonical = CountCanonicalModel.unchanged(source, lower, upper, budget);
            if (canonical == null) return null;
            var coordinates = reduction.coordinates();
            if (coordinates.roots().size() != originalVariables) throw new IllegalArgumentException("Coordinate length mismatch");
            if (tree) {
                search = new CountLcg(canonical.rows(), canonical.lower(), canonical.upper(), budget).learnedRelaxation();
                if (!search.learnedRelaxationEnabled()) {
                    search.close();
                    search = null;
                    if (!standalone) return null;
                }
            }
            var result = new CountLpSearch(budget, canonical, search, coordinates, reduction.representatives(), bytes);
            canonical = null;
            search = null;
            bytes = 0;
            budget.note("count_lp_search", "weighted_overlap; variables=" + variables + "; rows=" + source.size());
            return result;
        } finally {
            if (search != null) search.close();
            if (canonical != null) canonical.close();
            budget.release(bytes);
        }
    }

    @Override public boolean step() {
        if (complete) return true;
        budget.checkpoint();
        var choice = queue.select();
        if (choice == null) return complete = true;
        try (var turn = choice.begin()) {
            if (choice == near) return stepProximity();
            if (choice == wide) return stepCore();
            if (hint != null) {
                // A standalone repair needs only the root point and prices.
                // Numerical failure supplies neither a count nor a proof.
                root = hint.pending() ? hint.resume() :
                        hint.solve(canonical.rows(), canonical.lower(), canonical.upper(), budget);
                if (hint.pending()) return false;
                hint.close();
                hint = null;
                choice.finish();
                if (root != null && root.point != null) offerRepairs(turn);
                return complete = near == null && wide == null;
            }
            // A single-word Boolean box can be covered by the exact prefix.
            // On wider boxes keep normal service for the competing repair lanes.
            if (singleWord && !search.exploredBox()) turn.focus();
            if (search.step()) {
                accept(search.counts());
                if (counts != null || search.infeasible()) return complete = true;
                // A local workspace stop cannot retire a live sibling.
                choice.finish();
            }
            if (!offeredRepairs && search.relaxationPoint() != null) offerRepairs(turn);
            return false;
        }
    }

    private void offerRepairs(AnytimeQueue.Turn turn) {
        // Each optional neighborhood pays its own conversion and enumeration.
        offeredRepairs = true;
        near = queue.optional(CountLpProximity.class, NEAR);
        if (search != null || root.cut != null) wide = queue.optional(CountLpCoreSearch.class, CORE);
        if (near != null || wide != null) turn.progress();
    }

    private double[] point() { return search == null ? root.point : search.relaxationPoint(); }

    private ExactLinearProgram.Constraint preference() {
        if (search != null) return search.relaxationPreference();
        return root.cut == null ? null : root.cut.row();
    }

    private boolean stepProximity() {
        if (proximity == null) {
            proximity = priced
                    ? CountLpProximity.createPriced(canonical.rows(), canonical.lower(), canonical.upper(),
                            point(), preference(), budget)
                    : CountLpProximity.create(canonical.rows(), canonical.lower(), canonical.upper(),
                            point(), preference(), budget);
            if (proximity == null) {
                // A price restriction can eliminate enough coordinates for
                // the next index to fit even when the ordinary one could not.
                if (priced || preference() == null) near.finish();
                priced = true;
                return false;
            }
        }
        if (!proximity.step()) return false;
        accept(proximity.counts());
        proximity.close();
        proximity = null;
        if (priced) near.finish();
        priced = true;
        return complete = counts != null;
    }

    private boolean stepCore() {
        if (core == null) {
            core = CountLpCoreSearch.create(canonical.rows(), canonical.lower(), canonical.upper(),
                    point(), preference(), budget);
            if (core == null) { wide.finish(); return false; }
        }
        if (!core.step()) return false;
        accept(core.counts());
        coreInfeasible = core.infeasible();
        core.close();
        core = null;
        wide.finish();
        return complete = coreInfeasible || counts != null;
    }

    boolean retained() { return !complete; }

    void shareRows() {
        if (search != null) search.shareRows();
    }

    // Keep the solver's own inverse. Its writer and any blocked cut
    // belong only to the old view pool, even for equal-looking domains.
    void detachView() {
        sharingView = null;
        publishedCuts = null;
    }

    void publishCuts(CountModelViews models, CountReduction reduction) {
        if (search == null || models == null || publishedCuts == null) return;
        var cuts = search.sharedRows();
        if (!publishedCuts.ready(cuts.size(), budget)) return;
        if (sharingView == null) sharingView = models.registerLp(reduction, canonical);
        models.publishCuts(sharingView, cuts, publishedCuts, this);
    }

    @Override public boolean infeasible() {
        return coreInfeasible || search != null && search.infeasible();
    }

    // All three private searches check this exact canonical domain.
    // The LCG arm exports consequences but imports no restrictions.
    // Its siblings need not pay for a second LCG pass over the rows.
    // A count assignment still requires physical scheduling and replay.
    private void accept(BigInteger[] point) {
        if (point == null) return;
        var result = coordinates.offsets().toArray(BigInteger[]::new);
        for (int i = 0; i < column.length; i++) {
            int j = column[i];
            if (j >= 0 && point[j].signum() != 0) result[i] = result[i].add(coordinates.factors().get(i));
        }
        counts = result;
        budget.inherit(counts, point);
        CountCursor.produced(counts, budget, null);
        producer = budget.sourceOf(counts);
    }

    @Override public BigInteger[] counts() {
        return CountCursor.copy(counts, budget);
    }

    @Override
    public void close() {
        queue.finish();
        if (core != null) core.close();
        core = null;
        if (proximity != null) proximity.close();
        proximity = null;
        if (search != null) search.close();
        if (hint != null) hint.close();
        hint = null;
        if (root != null) root.close();
        root = null;
        canonical.close();
        budget.release(memory);
        memory = 0;
    }
}
