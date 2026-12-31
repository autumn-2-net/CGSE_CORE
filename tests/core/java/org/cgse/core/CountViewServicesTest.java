// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import org.cgse.core.CountViewCursor.Engine;
import org.cgse.core.ExactLinearProgram.Constraint;

import static java.math.BigInteger.*;

/** Leaf ablation keeps the service family shared and the mathematical scope local. */
public final class CountViewServicesTest {
    private static final String BASIS = "count_view_tight_basis", ROUTES = "count_view_tight_routes",
            BOX = "count_view_tight_box", SCALAR = "count_view_grouped_scalar", VECTOR = "count_view_grouped_vector";
    private static final Set<String> LEAVES = Set.of(BASIS, ROUTES, BOX, SCALAR, VECTOR);

    public static void main(String[] args) {
        var two = List.of(row(0, -1, 1, -1, -2), row(0, 1, 1, -1, 0));
        run(two, 2, Set.of(), BASIS, ROUTES, BOX);
        for (var id : List.of(ROUTES, BASIS, BOX)) {
            var disabled = new HashSet<>(LEAVES);
            disabled.remove(id);
            run(two, 2, disabled, id);
        }
        run(two, 2, LEAVES);
        run(two, 2, Set.of(Engine.TIGHT_FACE.id));
        // The model x+y <= 1, x+y <= 2 is feasible but the simultaneous
        // tight face is empty. No candidate generator owns a global proof.
        run(List.of(row(0, 1, 1, 1, 1), row(0, 1, 1, 1, 2)), 2, Set.of());
        allocation(false);
        allocation(true);
        equivalentJoin();
    }

    private static Constraint row(int i, int a, int j, int b, int upper) {
        return new Constraint(Map.of(i, valueOf(a), j, valueOf(b)), valueOf(upper));
    }

    private static void allocation(boolean vector) {
        // Each group can feed only one bin. All demands must be met together.
        var rows = new ArrayList<>(List.of(row(0, 1, 1, 1, 1), row(2, 1, 3, 1, 1),
                row(0, -2, 2, -3, -2), row(1, -2, 3, -3, -3)));
        if (vector) {
            rows.add(row(0, -3, 2, -4, -3));
            rows.add(row(1, -3, 3, -4, -4));
        }
        String id = vector ? VECTOR : SCALAR;
        run(rows, 4, Set.of(), id);
        run(rows, 4, Set.of(vector ? SCALAR : VECTOR), id);
        run(rows, 4, Set.of(id));
        run(rows, 4, Set.of(Engine.GROUPED_PARTITION.id));
    }

    private static PlanningBudget isolate(Engine family, Set<String> disabled) {
        var off = new HashSet<>(disabled);
        for (var engine : Engine.values()) if (engine != family) off.add(engine.id);
        off.add("count_view_discovery");
        var budget = new PlanningBudget(0, 100_000, 16L << 20, () -> false, System::nanoTime).disableAlgorithms(off);
        budget.enableAlgorithmMetrics();
        return budget;
    }

    private static void run(List<Constraint> rows, int n, Set<String> disabled, String... allowed) {
        var expected = Set.of(allowed);
        var family = n == 2 ? Engine.TIGHT_FACE : Engine.GROUPED_PARTITION;
        var budget = isolate(family, disabled);
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, ONE);
        try (var models = CountModelViews.create(rows, lo, hi, budget);
             var search = new CountViewSearch(models, budget)) {
            if (family == Engine.TIGHT_FACE) search.startPricedSearch(BitSet.valueOf(new long[]{3}), null);
            else search.startAllocation();
            CountFrontierChecks.finish(search, budget, 1);
            var point = search.counts();
            if (search.infeasible() || (point == null) != expected.isEmpty())
                throw new AssertionError("Unexpected conclusion " + expected + " " + budget.diagnostics());
            var instances = budget.algorithmMetrics().instances();
            if (instances.stream().anyMatch(x -> disabled.contains(x.algorithm()) || family.id.equals(x.algorithm())))
                throw new AssertionError("Disabled or indistinguishable service " + instances);
            if (point != null) {
                String actual = search.candidateOrigin().algorithm();
                if (!expected.contains(actual) ||
                        instances.stream().noneMatch(x -> x.id() > 0 && actual.equals(x.algorithm())))
                    throw new AssertionError("Producer lost " + expected + " " + instances);
                for (var value : point) if (!ZERO.equals(value) && !ONE.equals(value))
                    throw new AssertionError("Outside Boolean box");
                for (var row : rows) {
                    var sum = ZERO;
                    for (var term : row.terms().entrySet()) sum = sum.add(term.getValue().multiply(point[term.getKey()]));
                    if (sum.compareTo(row.upper()) > 0) throw new AssertionError("Invalid allocation");
                }
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked view");
    }

    private static void equivalentJoin() {
        // A disabled finite solver and disabled reduced join must not mask
        // the enabled join on x = 12u, u+y+2z = 5.
        var rows = List.of(new Constraint(Map.of(0, ONE, 1, valueOf(12), 2, valueOf(24)), valueOf(60)),
                new Constraint(Map.of(0, ONE.negate(), 1, valueOf(-12), 2, valueOf(-24)), valueOf(-60)));
        var lo = new BigInteger[]{ZERO, ZERO, ZERO};
        var hi = new BigInteger[]{valueOf(60), valueOf(5), TWO};
        var budget = isolate(Engine.MITM, Set.of(CountAlgorithm.JOIN.id));
        try (var reduction = new CountReduction(rows, lo, hi, budget);
             var models = CountModelViews.create(rows, lo, hi, budget);
             var search = new CountViewSearch(models, budget)) {
            reduction.retainStrideView();
            CountFrontierChecks.finish(budget, 1, reduction::step);
            models.addReduced(reduction);
            CountFrontierChecks.finish(search, budget, 1);
            var point = search.counts();
            if (point == null || search.infeasible() || !Engine.MITM.id.equals(search.candidateOrigin().algorithm()) ||
                    !point[0].add(point[1].multiply(valueOf(12))).add(point[2].multiply(valueOf(24))).equals(valueOf(60)))
                throw new AssertionError("Lost enabled join " + budget.diagnostics());
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked reduced join");
    }
}
