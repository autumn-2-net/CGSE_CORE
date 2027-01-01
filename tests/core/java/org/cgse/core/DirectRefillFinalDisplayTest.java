// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.math.BigInteger;
import java.util.concurrent.CancellationException;

/** A paid display belongs to the final selected receipt. Frozen input and actual stock
 * are replayed here independently of the planner, including all published alternatives. */
public final class DirectRefillFinalDisplayTest {
    private static final List<GraphRecipe<String>> ROWS = OrderUnionTest.CATALOG;

    private static void run(PlanStep step,GraphPlan<String> plan,Map<String,BigInteger> stock) {
        if (step instanceof PlanStep.Sequence seq) {
            for (var child : seq.children()) run(child,plan,stock);
        } else if (step instanceof PlanStep.Repeat repeat) {
            for (long n=0;n<repeat.times();n++) run(repeat.body(),plan,stock);
        } else if (step instanceof PlanStep.Batch batch) {
            var row=plan.recipes().get(batch.recipe());
            if (row==null || !ROWS.contains(row)) throw new AssertionError("foreign binding "+batch.recipe());
            for (long n=0;n<batch.runs();n++) {
                for (var e : row.inputs().entrySet())
                    if (stock.merge(e.getKey(),BigInteger.valueOf(-e.getValue()),BigInteger::add).signum()<0)
                        throw new AssertionError("unfunded prefix "+batch.recipe());
                row.outputs().forEach((k,v)->stock.merge(k,BigInteger.valueOf(v),BigInteger::add));
            }
        } else throw new AssertionError("unexpected step");
    }

    private static void replay(GraphPlan<String> plan,Map<String,Long> stock,boolean force) {
        if (!plan.target().equals("G") || plan.amount()!=1) throw new AssertionError("foreign request");
        var debt=new HashMap<String,BigInteger>();
        plan.initialExact().forEach((key,n)->{
            var amount=n.subtract(BigInteger.valueOf(stock.getOrDefault(key,0L)));
            if (amount.signum()>0) debt.put(key,amount);
        });
        if (!debt.equals(plan.missingExact()) || debt.containsKey("G") || plan.status().executable()!=debt.isEmpty())
            throw new AssertionError("stock mismatch "+debt+" vs "+plan.missingExact());
        var paid=new HashMap<>(plan.initialExact());
        run(plan.steps(),plan,paid);
        var output=paid.getOrDefault("G",BigInteger.ZERO);
        if (output.signum()<=0 || force && output.compareTo(plan.initialExact().getOrDefault("G",BigInteger.ZERO))<=0)
            throw new AssertionError("no net target");
        for (var path : plan.refillCycles())
            if (path.isEmpty() || !ROWS.containsAll(path)) throw new AssertionError("foreign cycle");
        PlanVerifier.verify(plan.status().executable()?plan:plan.fundedForVerification());
    }

    static void checkDisplay(GraphPlan<String> answer, Map<String, Long> stock, boolean force) {
        replay(answer, stock, force);
        var prices = new HashSet<Map<String, Long>>();
        prices.add(answer.missing());
        for (var q : answer.alternatives()) {
            replay(q, stock, force);
            if (!q.alternatives().isEmpty() || !prices.add(q.missing())) throw new AssertionError("Unmerged receipt");
        }
        if (stock.getOrDefault("B", 0L) >= 5 || !force && stock.containsKey("G")) {
            if (!answer.status().executable() || !answer.refillCycles().isEmpty()) throw new AssertionError("Stock not used");
        } else if (stock.containsKey("B")) {
            if (answer.missingExact().isEmpty() || prices.stream().noneMatch(bill ->
                    bill.size() == 1 && bill.getOrDefault("B", Long.MAX_VALUE) <= 3))
                throw new AssertionError("Missing partial-stock offer " + prices);
        } else if (answer.refillCycles().size() != 1 || !answer.missing().equals(Map.of("B", 5L))
                || answer.missingBoundary("B").source() != GraphPlan.MissingSource.CYCLE_BOUNDARY
                || !prices.containsAll(OrderUnionTest.EXPECTED)) throw new AssertionError("Lost display " + prices);
    }

    private enum Exit { FINISH, LIMIT, REVISION_LIMIT, CANCEL_STEP, CANCEL_LIMIT }

    // Record an uninterrupted run and cut the same deterministic request at
    // the last observable yield. No assumption about the display's internals.
    private static long test(boolean owner, boolean force, Map<String, Long> stock, Exit exit, long cut) {
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
        var compiler = new GraphCompiler<>(ROWS);
        var direct = owner ? null : new GraphPlanningWork<>(compiler,"G",1,stock,false,force,b)
                .catalysts(CatalystPolicy.MINIMAL);
        var parent = !owner ? null : new CatalystPlanningWork<String>(CatalystPolicy.STOCK, b,
                policy -> new GraphPlanningWork<>(compiler,"G",1,stock,false,force,b).catalysts(policy));
        PlanningScheduler.Work<GraphPlan<String>> work = owner ? parent : direct;
        java.util.function.BooleanSupplier step = owner ? parent::step : direct::step;
        long yielded = 0;
        try {
            while (!step.getAsBoolean()) {
                if (++yielded != cut) continue;
                var paid = (owner ? parent.latest() : direct.latest()).plan();
                if (paid == null) throw new AssertionError("No receipt at final yield");
                if (exit == Exit.REVISION_LIMIT) {
                    // A cut during a comparison can expose equal representatives.
                    // It must preserve all the tradeoffs without pricing again.
                    var before = b.nodes();
                    var answer = work.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
                    if (b.nodes() != before || !PlanRetention.sameWitness(answer, paid))
                        throw new AssertionError("Unpaid or displaced revision");
                    replay(answer, stock, force);
                    for (var q : answer.alternatives()) replay(q, stock, force);
                    if (answer.alternativesCompared()) checkDisplay(answer, stock, force);
                    for (var q : paid.alternatives())
                        if (answer.alternatives().stream().noneMatch(other -> PlanRetention.sameWitness(q, other)))
                            throw new AssertionError("Lost a paid option during reconciliation");
                    return yielded;
                }
                if (exit != Exit.LIMIT) b.cancel();
                long before = b.nodes();
                if (exit == Exit.CANCEL_STEP) step.getAsBoolean();
                else {
                    var answer = work.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
                    if (exit == Exit.LIMIT) {
                        checkDisplay(answer, stock, force);
                        if (b.nodes() != before || !PlanRetention.sameWitness(answer, paid))
                            throw new AssertionError("Unpaid or changed primary");
                        for (var choice : paid.alternatives())
                            if (answer.alternatives().stream().noneMatch(q -> PlanRetention.sameWitness(choice, q)))
                                throw new AssertionError("Lost alternative " + choice.missing());
                        return yielded;
                    }
                }
                throw new AssertionError("Cancellation ignored");
            }
            if (exit != Exit.FINISH) throw new AssertionError("Missed interruption");
            checkDisplay(work.result(), stock, force);
            return yielded;
        } catch (CancellationException signal) {
            if (yielded != cut || !b.requestCancelled()) throw signal;
            return yielded;
        } finally {
            work.close();
            if (b.reservedBytes() != 0) throw new AssertionError("Display charge leak");
        }
    }

    public static void main(String[] args) {
        for (var owner : List.of(false, true)) for (var force : List.of(false, true))
            for (var stock : List.of(Map.<String,Long>of(), Map.of("G", 1L), Map.of("B", 2L), Map.of("B", 5L))) {
                long last = test(owner, force, stock, Exit.FINISH, -1);
                if (!owner && stock.getOrDefault("B", 0L) == 2) {
                    test(owner, force, stock, Exit.REVISION_LIMIT, last);
                    test(owner, force, stock, Exit.CANCEL_STEP, last);
                }
                if (stock.isEmpty() || force && stock.containsKey("G")) {
                    test(owner, force, stock, Exit.LIMIT, last);
                    test(owner, force, stock, Exit.CANCEL_STEP, last);
                    test(owner, force, stock, Exit.CANCEL_LIMIT, last);
                }
            }
    }
}
