// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Real inventory and allocation frontiers at controlled local budget boundaries. */
public final class CountAllocationGrantTest {
    private final Map<String, Long> stock = new LinkedHashMap<>();
    private final List<GraphRecipe<String>> recipes = new ArrayList<>();

    // Two ways to process each ore. Every batch supplies one private part
    // and three co-products for one line. Alternating lines supply a full
    // order. The private parts force every batch, even on the short order.
    private CountAllocationGrantTest(int groups, boolean shortOne) {
        var demand = new LinkedHashMap<String, Long>();
        for (int i = 0; i < groups; i++) {
            long batches = 1 + i % 3, cost = 2 + i % 5;
            stock.put("ore" + i, batches * cost - (shortOne && i == 0 ? 1 : 0));
            demand.put("part" + i, batches);
            for (int line = 0; line < 2; line++) {
                var outputs = new LinkedHashMap<String, Long>();
                outputs.put("part" + i, 1L);
                for (int d = 0; d < 3; d++) {
                    long units = 1 + (i * i * (d + 1) + i * (4 + d) + d * 3) % (7 + 4 * d);
                    String key = "item" + line + "_" + d;
                    outputs.put(key, units);
                    demand.merge(key, line == i % 2 ? batches * units : 0L, Long::sum);
                }
                recipes.add(new GraphRecipe<>("r" + i + "_" + line, "",
                        List.of(new GraphRecipe.Slot<>("ore" + i, cost)), outputs));
            }
        }
        // Keep one prepaid part without changing the required batch counts.
        stock.put("part0", 1L);
        demand.merge("part0", 1L, Long::sum);
        recipes.add(new GraphRecipe<>("assemble", "", demand.entrySet().stream()
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), Map.of("goal", 1L)));
    }

    public static void main(String[] args) throws Exception {
        new CountAllocationGrantTest(12, false).handoff(false);
        new CountAllocationGrantTest(12, true).handoff(true);
        var larger = new CountAllocationGrantTest(29, false);
        larger.completion(false);
        larger.completion(true);
        System.out.println("Allocation handoff, priced bill, bounded completion, resume and cancellation passed");
    }

    private void handoff(boolean priced) throws Exception {
        var budget = budget();
        var task = new GraphPlanner<>(new GraphCompiler<>(recipes)).begin("goal", 1, stock, false, true, budget);
        boolean boundary = false, handedOff = false;
        try {
            while (!task.step()) {
                if (boundary || !(get(task, "balance") instanceof BalanceTrial<?> trial)) continue;
                var flow = get(trial, "flow");
                if (!(get(flow, "tableau") instanceof CountDualTableau table) || table.pivots() == 0 ||
                        table.attained() || table.zeroCreditPrice() == priced) continue;
                // Charge both local meters on one request debit. A real
                // pivot crosses the boundary and updates the observation.
                var service = (PlanningBudget.Meter) get(flow, "service");
                long limit = number(flow, "allowance");
                try (var visit = ((PlanningBudget.Meter) get(trial, "service")).enter(budget);
                     var turn = service.enter(budget)) {
                    budget.charge(limit - turn.search() - 1);
                }
                while (service.search() < limit) check(!task.step(), "Trial ended before handoff");
                boundary = true;
                if (task.step()) break;
                handedOff = get(task, "countSearch") != null;
            }
            verify(task.result(), priced);
            check(boundary, "No live paired inventory boundary");
            check(handedOff != priced, "Lost stock handoff or displaced a priced proposal");
        } finally { task.close(); }
        check(budget.reservedBytes() == 0, "Inventory trial leaked");
    }

    private void completion(boolean cancel) throws Exception {
        var budget = budget();
        try (var search = new IntegerCountSearch<>(new GraphCompiler<>(recipes), "goal", 1, stock,
                Map.of(), Set.of(), Set.of(), false, true, budget, System.nanoTime())) {
            var pending = (Deque<?>) get(search, "pending");
            var root = (IntegerCountBranch<?>) pending.getFirst();
            while (root.viewSearch == null || root.viewSearch.allocationCompletionQuantum() == 0)
                check(!search.step(), "Missing live allocation window");
            var views = root.viewSearch;
            long grant = views.allocationCompletionQuantum();
            boolean found = false;
            for (var arm : (List<?>) get(views, "searches")) {
                if (!(get(arm, "specialist") instanceof CountVectorPartition vector)) continue;
                long ceiling = number(arm, "continuationLimit");
                check(ceiling >= vector.remainingAllowance(), "Truncated live vector window");
                check(grant <= vector.remainingAllowance() && grant <= ceiling - number(arm, "work"),
                        "Advertised more than the remaining service");
                found = true;
            }
            check(found, "Missing vector frontier");

            // Shorten only the outer visit. Its existing owner advertises
            // the grant, which a repeated deadline must not mint twice.
            long spent = number(search, "work");
            set(search, "allowance", spent);
            check(!search.step() && number(search, "work") > spent && number(search, "allowance") == spent + grant,
                    "Outer visit stranded or enlarged the allocation grant");
            check(views == root.viewSearch && views.allocationCompletionQuantum() > 0, "Allocation was discarded");
            set(search, "allowance", number(search, "work"));
            check(search.step() && search.paused(), "Repeated completion in one visit");
            check(search.result() == null && !search.infeasible(), "Pause became a conclusion");

            long before = number(search, "work");
            search.resumeBounded(1);
            while (!search.step()) {}
            check(search.paused() && number(search, "work") > before &&
                    number(search, "allowance") == before + 1 && views == root.viewSearch,
                    "A bounded resume lost its owner or exceeded the grant");
            search.resume();
            if (cancel) {
                budget.cancel();
                try { search.step(); throw new AssertionError("Cancellation ignored"); }
                catch (CancellationException expected) { }
            } else {
                while (!search.step()) {}
                verify(search.result(), false);
            }
        }
        check(budget.reservedBytes() == 0, "Count continuation leaked");
    }

    private void verify(GraphPlan<String> plan, boolean priced) {
        check(plan != null && plan.feasible() != priced, "Unexpected inventory status");
        var paid = plan.missingExact();
        check(!paid.containsKey("goal") && paid.values().stream().reduce(BigInteger.ZERO, BigInteger::add)
                .equals(priced ? BigInteger.ONE : BigInteger.ZERO), "Expected exact original shortfall");
        var byId = new HashMap<String, GraphRecipe<String>>();
        recipes.forEach(r -> byId.put(r.id(), r));
        var summary = GraphFixtureRegression.summary(plan.steps(), byId, new IdentityHashMap<>());
        summary.need().forEach((k, n) -> check(n.compareTo(BigInteger.valueOf(stock.getOrDefault(k, 0L))
                .add(paid.getOrDefault(k, BigInteger.ZERO))) <= 0, "Unfunded prefix"));
        check(summary.delta().getOrDefault("goal", BigInteger.ZERO).signum() > 0, "Missing assembly");
    }

    private static PlanningBudget budget() { return new PlanningBudget(0, 2_000_000, 128L << 20, () -> false, System::nanoTime); }
    private static Field field(Object o, String name) throws Exception { var f = o.getClass().getDeclaredField(name); f.setAccessible(true); return f; }
    private static Object get(Object o, String name) throws Exception { return field(o, name).get(o); }
    private static long number(Object o, String name) throws Exception { return field(o, name).getLong(o); }
    private static void set(Object o, String name, long value) throws Exception { field(o, name).setLong(o, value); }
    private static void check(boolean ok, String detail) { if (!ok) throw new AssertionError(detail); }
}
