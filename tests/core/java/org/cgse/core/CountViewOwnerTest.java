// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.*;

/** Only service delivered to the packing companion can offset its next turn. */
public final class CountViewOwnerTest {
    public static void main(String[] args) throws Exception {
        handoff(false, 0);
        for (int i = 0; i * PlanningBudget.Operation.SCAN.ticks < PlanningBudget.WORK_SCALE; i++)
            handoff(true, i);
        System.out.println("Packing companion service is exclusive across mode changes");
    }

    private static void handoff(boolean proof, int offset) throws Exception {
        var random = new Random(4917);
        var weights = new long[11][100];
        var stock = new LinkedHashMap<String, Long>();
        for (int r = 0; r < 10; r++) {
            long total = 0;
            for (int i = 0; i < 100; i++) {
                weights[r][i] = 1 + random.nextInt(100);
                weights[10][i] += weights[r][i];
                if (i % 2 == 0) total += weights[r][i];
            }
            stock.put("cap" + r, total);
        }
        long amount = 0;
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 100; i++) {
            var inputs = new LinkedHashMap<String, Long>();
            for (int r = 0; r < 10; r++) inputs.put("cap" + r, weights[r][i]);
            inputs.put("once" + i, 1L);
            stock.put("once" + i, 1L);
            recipes.add(HistoricalFixtures.r("r" + i, inputs, Map.of("goal", weights[10][i])));
            if (i % 2 == 0) amount += weights[10][i];
        }
        // Executing the even recipes funds every primitive input and delivers
        // exactly the target. The scheduling assertions below are not a proof
        // of infeasibility if either restricted search remains undecided.
        var budget = new PlanningBudget(0, 4_000_000, 256L << 20, () -> false, System::nanoTime);
        var worker = Executors.newSingleThreadExecutor();
        try (var search = new IntegerCountSearch<>(new GraphCompiler<>(recipes), "goal", amount, stock,
                Map.of(), Set.of(), Set.of(), false, true, budget, System.nanoTime())) {
            @SuppressWarnings("unchecked")
            var branch = ((Deque<IntegerCountBranch<String>>) get(search, "pending")).getFirst();
            while (branch.viewStage != IntegerCountBranch.AfterView.PACKING) {
                check(branch.state == IntegerCountBranch.State.OPEN, "Fixture closed before complementary service");
                branch.run(1, List.of(), List.of(), List.of(), null, () -> false);
            }
            var packing = branch.packing;
            var views = branch.viewSearch;
            budget.operations(PlanningBudget.Operation.SCAN, 0, offset);
            long before = budget.searchTicks(), unrelated = 0;
            var arms = (List<?>) get(views, "searches");
            CountPackingCore core = null;
            for (Object arm : arms) if (get(arm, "specialist") instanceof CountPackingCore value) core = value;
            check(core != null && core.initialOpportunity(), "Missing owned initial packing frontier");
            long coreWork = core.work();
            var mode = proof ? CountPortfolioPolicy.Mode.PROOF : CountPortfolioPolicy.Mode.FIRST_WITNESS;
            long initial = views.work();
            var meter = new PlanningBudget.Meter();
            int visits = 0;
            while (branch.viewStage == IntegerCountBranch.AfterView.PACKING) {
                final int count = ++visits;
                unrelated += PlanningBudget.Operation.SCAN.ticks * (count % 3 + 1);
                Runnable visit = () -> {
                    budget.operations(PlanningBudget.Operation.SCAN, 0, count % 3 + 1);
                    try (var ignored = meter.enter(budget)) {
                        branch.run(1, List.of(), List.of(), List.of(), null, mode, () -> false);
                    }
                };
                if ((visits & 1) == 0) worker.submit(visit).get(10, TimeUnit.SECONDS);
                else visit.run();
                check(branch.state == IntegerCountBranch.State.OPEN, "Fixture closed during the handoff");
                if (proof && views.work() > initial) break;
            }
            long service = core.work() - coreWork;
            long credit = (long) get(branch, "packingServiceCredit");
            System.out.println("mode=" + mode + " core=" + service + " credit=" + credit + " all=" + (views.work() - initial));
            // A positive visit can fit completely inside the last rounded
            // request unit. Require actual service after subtracting every
            // injected scan, including those on the other worker.
            long elapsed = budget.searchTicks() - before - unrelated;
            check(views.work() > initial && elapsed > 0, "Missing turn");
            check(PlanningBudget.units(elapsed) == meter.search(), "Worker charge changed on handoff");
            check(meter.work() >= views.work() - initial, "Uncharged portfolio service");
            check(proof == (service == 0), "Unexpected companion progress");
            check(credit == service, "Unrelated work consumed the packing companion's next turn");
        } finally { worker.shutdownNow(); }
        check(budget.reservedBytes() == 0, "Ownership leaked");
    }

    private static Object get(Object owner, String name) throws Exception { var field = field(owner, name); return field.get(owner); }
    private static void set(Object owner, String name, Object value) throws Exception { field(owner, name).set(owner, value); }
    private static Field field(Object owner, String name) throws Exception { var field = owner.getClass().getDeclaredField(name); field.setAccessible(true); return field; }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
