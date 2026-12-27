// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

import static java.math.BigInteger.*;

/** Inspect handoff decisions with reproducible paid service. No optimality oracle is inferred from a timeout. */
public final class CountOuterServiceTest {
    public static void main(String[] args) throws Exception {
        for (int width : new int[]{16, 21}) {
            handoff(width, false);
            handoff(width, true);
        }
        System.out.println("Outer LP/view service, finite debt, interruption and proof boundary passed");
    }

    private static void handoff(int n, boolean cancel) throws Exception {
        // Two shared supplies. Firing every other one-shot recipe is a witness.
        // The target is the sum of the inputs, so both row capacities must be saturated.
        var stock = new LinkedHashMap<String, Long>();
        var recipes = new ArrayList<GraphRecipe<String>>();
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var first = new LinkedHashMap<Integer, BigInteger>();
        var second = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < n; i++) {
            long a = 1 + i, b = 2 + (i * i + i) % n;
            first.put(i, valueOf(a));
            second.put(i, valueOf(b));
            stock.put("p" + i, 1L);
            recipes.add(HistoricalFixtures.r("r" + i, Map.of("a", a, "b", b, "p" + i, 1L), Map.of("goal", a + b)));
            if (i % 2 == 0) {
                stock.merge("a", a, Long::sum);
                stock.merge("b", b, Long::sum);
            }
        }
        rows.add(new ExactLinearProgram.Constraint(first, valueOf(stock.get("a"))));
        rows.add(new ExactLinearProgram.Constraint(second, valueOf(stock.get("b"))));
        long amount = stock.get("a") + stock.get("b");
        first.replaceAll((i, a) -> a.add(second.get(i)).negate());
        rows.add(new ExactLinearProgram.Constraint(first, valueOf(-amount)));
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, ONE);
        var budget = new PlanningBudget(0, 2_000_000, 64L << 20, () -> false, System::nanoTime);
        var worker = Executors.newSingleThreadExecutor();
        try (var search = new IntegerCountSearch<>(new GraphCompiler<>(recipes), "goal", amount, stock,
                Map.of(), Set.of(), Set.of(), false, true, budget, System.nanoTime())) {
            @SuppressWarnings("unchecked")
            var branch = ((Deque<IntegerCountBranch<String>>) get(search, "pending")).getFirst();
            var reduction = branch.reduction = new CountReduction(rows, lo, hi, budget);
            while (!reduction.step()) {}
            var model = branch.modelViews = CountModelViews.create(rows, lo, hi, budget);
            var lp = branch.lpSearch = CountLpSearch.create(reduction, n, budget);
            var views = branch.viewSearch = new CountViewSearch(model, budget);
            check(lp != null && model != null, "Expected intersecting binary frontiers");
            views.resume(1);
            var arms = (List<?>) get(views, "searches");
            var firstArm = arms.get(0);
            var secondArm = arms.get(1);

            // Replay charged history directly at the scheduling boundary. Keep two sampled
            // arms, one pending continuation and an LP with a separately charged scout.
            long perArm = 64;
            budget.charge(2 * perArm);
            set(views, "work", 2 * perArm);
            set(firstArm, "work", perArm);
            set(secondArm, "work", perArm);
            set(firstArm, "continuationLimit", 5 * perArm);
            long paid = cancel ? (long) get(lp, "progressLimit") : perArm;
            budget.charge(paid);
            set(lp, "work", paid);
            set(lp, "proximityWork", 1L);
            check(lp.ordinaryService() == 0, "Initial LP or priced scout lost its protection");
            if (!cancel) set(lp, "progressFinished", true);
            check(!views.owesCompletion(lp.ordinaryService()), "LP lost its turn at the exact tie");
            worker.submit(() -> budget.charge(1)).get();
            set(lp, "work", paid + 1);
            check(!lp.continueOnCuts() && lp.ordinaryService() == paid + 1, "Expired LP cap was still privileged");
            long charged = budget.searchWork();
            check(views.owesCompletion(lp.ordinaryService()), "Whole portfolio treated as a single arm");
            check(charged == budget.searchWork(), "Observation spent search work");
            views.mode(CountPortfolioPolicy.Mode.PROOF);
            check(!views.owesCompletion(Long.MAX_VALUE), "Witness preference leaked into proof");
            views.mode(CountPortfolioPolicy.Mode.IMPROVEMENT);
            check(!views.owesCompletion(Long.MAX_VALUE), "Witness preference leaked into optimization");
            views.mode(CountPortfolioPolicy.Mode.FIRST_WITNESS);
            var owner = (CountPortfolioPolicy.Arm) get(firstArm, "scheduling");
            owner.eligible = false;
            check(!views.owesCompletion(Long.MAX_VALUE), "Ineligible continuation retained priority");
            owner.eligible = true;
            check(branch.resume() && branch.viewStage == IntegerCountBranch.AfterView.YIELD && !branch.lpActive,
                    "Bounded continuation got no service");
            check((long) get(firstArm, "continuationLimit") == 5 * perArm,
                    "Outer scheduling renewed an inner deadline");
            if (cancel) {
                budget.cancel();
                try {
                    worker.submit(views::step).get();
                    throw new AssertionError("Cancellation ignored");
                } catch (ExecutionException expected) {
                    if (!(expected.getCause() instanceof CancellationException)) throw expected;
                }
            } else {
                // Two more paid units restore parity, even though the continuation is unfinished.
                budget.charge(2);
                set(firstArm, "work", perArm + 2);
                set(views, "work", 2 * perArm + 2);
                check(!views.owesCompletion(lp.ordinaryService()), "LP still deferred after comparable service");
                check(branch.resume() && branch.lpActive, "LP starved");
                budget.charge(4 * perArm - 2);
                set(views, "work", 6 * perArm);
                set(firstArm, "work", 5 * perArm);
                check(!views.owesCompletion(Long.MAX_VALUE), "Completed continuation regained preference");
                budget.charge(budget.remainingWork() - 3);
                check(!views.resumable(3), "Zero view grant revived");
                budget.charge(3);
                try {
                    budget.requireSearchRoom();
                    throw new AssertionError("No limit at exhausted budget");
                } catch (PlanningBudget.Exhausted expected) {
                    check(budget.remainingWork() == 0, "Turn created extra budget");
                }
            }
            check(!views.infeasible() && !lp.infeasible() && branch.counts == null && branch.plan == null,
                    "Scheduling or interruption manufactured a result");
        } finally {
            worker.shutdownNow();
        }
        check(budget.reservedBytes() == 0, "Retained frontier leaked memory");
    }

    private static Field field(Object target, String name) throws ReflectiveOperationException {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static Object get(Object target, String name) throws ReflectiveOperationException {
        return field(target, name).get(target);
    }

    private static void set(Object target, String name, Object value) throws ReflectiveOperationException {
        field(target, name).set(target, value);
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
