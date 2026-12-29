// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

import org.cgse.core.ExactLinearProgram.Constraint;
import static java.math.BigInteger.*;

/** An owned view may become structurally usable after its first handoff. */
public final class CountScopeEventsTest {
    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = new String[]{"direct", "affine", "stop", "cut", "conflict"};
        for (String mode : args) {
            switch (mode) {
                case "direct" -> admission(false);
                case "affine" -> admission(true);
                case "stop" -> shortTransfer();
                case "cut", "conflict" -> interrupt(mode.equals("cut"));
                default -> throw new IllegalArgumentException(mode);
            }
            System.out.println("CountScopeEventsTest " + mode + " PASS");
        }
    }

    private static void check(boolean ok, Object why) {
        if (!ok) throw new AssertionError(why);
    }

    private static BigInteger[] filled(int size, BigInteger value) {
        var values = new BigInteger[size];
        Arrays.fill(values, value);
        return values;
    }

    // Four unit groups, two destinations, two independent weight vectors.
    // Extra coordinates 8 and 9 are both zero by explicit inequalities.
    // The binary powers force the alternating split, including x1=0.
    private static List<Constraint> model() {
        var rows = new ArrayList<Constraint>();
        for (int i = 0; i < 8; i += 2)
            rows.add(new Constraint(Map.of(i, ONE, i + 1, ONE, 8, ONE.negate(), 9, ONE.negate()), ONE));
        for (int[] weights : new int[][]{{1, 2, 4, 8}, {3, 5, 7, 11}}) {
            for (int bin = 0; bin < 2; bin++) {
                var terms = new TreeMap<Integer, BigInteger>();
                int rhs = 0;
                for (int g = 0; g < 4; g++) {
                    terms.put(2 * g + bin, valueOf(-weights[g]));
                    if (g % 2 == bin) rhs -= weights[g];
                }
                terms.put(8, ONE);
                terms.put(9, ONE);
                rows.add(new Constraint(terms, valueOf(rhs)));
            }
        }
        for (int i : new int[]{8, 9, 1}) rows.add(new Constraint(Map.of(i, ONE), ZERO));
        return rows;
    }

    // Supply an exact second coordinate system without relying on the order
    // in which the production presolver eliminates the two known singletons.
    // x8=2*y8 and x9=2-2*y9. These are bijections on the feasible points.
    @SuppressWarnings("unchecked")
    private static void affineView(CountModelViews models, PlanningBudget budget) throws Exception {
        var expressions = new ArrayList<CountMapping.Expression>();
        for (int i = 0; i < 8; i++) expressions.add(CountMapping.Expression.variable(i));
        expressions.add(new CountMapping.Expression(Map.of(8, TWO), ZERO));
        expressions.add(new CountMapping.Expression(Map.of(9, TWO.negate()), TWO));
        var map = new CountMapping(expressions);
        var rows = model().stream().map(row -> map.row(row, budget)).toList();
        var low = filled(10, ZERO);
        var high = filled(10, ONE);
        high[8] = valueOf(32);
        low[9] = valueOf(-31);
        var views = CountModelViews.class.getDeclaredField("views");
        views.setAccessible(true);
        try (var projected = CountModelViews.create(rows, low, high, budget)) {
            var view = new CountModelViews.View("projected", rows, low, high, projected.original().shape(),
                    point -> map.restore(point, budget), CountModelViews.Semantics.EQUIVALENT, map);
            ((List<CountModelViews.View>) views.get(models)).add(view);
        }
    }

    private static void admission(boolean affine) throws Exception {
        var budget = new PlanningBudget(0, 16_000_000, 64L << 20, () -> false, System::nanoTime);
        var low = filled(10, ZERO);
        var high = filled(10, ONE);
        high[8] = high[9] = valueOf(64);
        var rows = model();
        try (var models = CountModelViews.create(rows, low, high, budget);
             var search = new CountViewSearch(models, budget)) {
            if (affine) affineView(models, budget);
            search.resume(16384);
            check(!search.hasGroupedPartition(), "Mixed-sign view admitted too early");
            for (int h = 32; h >= 2; h--) {
                high[8] = valueOf(h);
                models.publishBounds(models.original(), low, high);
                long before = budget.nodes();
                search.resume(16384);
                check(!search.hasGroupedPartition(), "Ordinary tightening is not a fixing");
                if (!affine) check(budget.nodes() == before, "Unchanged direct support rebuilt");
                long consumed = budget.nodes();
                search.resume(16384);
                check(consumed == budget.nodes(), "Same notification was consumed twice");
            }
            high[8] = affine ? ONE : ZERO;
            models.publishBounds(models.original(), low, high);
            search.resume(16384);
            check(!search.hasGroupedPartition(), "One mixed-sign column is still free");
            high[9] = affine ? ONE : ZERO;
            models.publishBounds(models.original(), low, high);
            search.mode(CountPortfolioPolicy.Mode.PROOF);
            search.resume(16384);
            check(!search.hasGroupedPartition(), "Candidate admitted during a proof turn");
            search.mode(CountPortfolioPolicy.Mode.FIRST_WITNESS);
            budget.proofJournal(new CountProof.Journal(1L << 20));
            search.resume(16384);
            check(!search.hasGroupedPartition(), "Unexplained assumptions used in a proof journal");
            budget.proofJournal(null);
            search.resume(16384);
            check(search.hasGroupedPartition(), "A late singleton did not re-open the partition");
            check(budget.diagnostics().contains("count_vector_partition"), "Expected a vector allocation");
            high[1] = ZERO;
            models.publishBounds(models.original(), low, high);
            // A newly tightened side now pays for its own storage at the
            // publication event. Re-observing it must remain entirely free.
            long bytes = budget.reservedBytes();
            long paid = budget.nodes();
            for (int i = 0; i < 10; i++) search.resume(16384);
            check(search.hasGroupedPartition() && bytes == budget.reservedBytes() && paid == budget.nodes(),
                    "A live allocation was rebuilt or discarded");
            for (int i = 0; i < 100_000 && search.counts() == null; i++) {
                if (!search.step()) continue;
                check(!search.infeasible(), "A missed structural proposal proved an executable input impossible");
                if (search.counts() == null && search.retained()) search.resume(16384);
                else break;
            }
            BigInteger[] point = search.counts();
            check(point != null, budget.diagnostics());
            for (int i = 0; i < point.length; i++)
                check(point[i].signum() >= 0 && point[i].compareTo(high[i]) <= 0, "Invalid original domain");
            for (var row : rows) {
                BigInteger lhs = ZERO;
                for (var term : row.terms().entrySet())
                    lhs = lhs.add(term.getValue().multiply(point[term.getKey()]));
                check(lhs.compareTo(row.upper()) <= 0, "Invalid restored row");
            }
        }
        check(budget.reservedBytes() == 0, "Partition owner retained memory");
    }

    // Large enough to interrupt the lift, with a trivially certifiable source.
    private static CountModelViews.View view() {
        var mapping = new ArrayList<CountMapping.Expression>();
        for (int i = 0; i < 128; i++) mapping.add(CountMapping.Expression.variable(i));
        return new CountModelViews.View("identity", List.of(new Constraint(Map.of(0, ONE), ONE)),
                filled(128, ZERO), filled(128, TWO), new CountModelViews.Shape(128, 1, 1, 128),
                point -> point, CountModelViews.Semantics.EQUIVALENT, new CountMapping(mapping));
    }

    private static CountLpLearning.Cut cut(CountModelViews.View view) {
        return new CountLpLearning.Cut(view.rows().get(0), Map.of(0, ONE), ONE);
    }

    private static void shortTransfer() {
        var view = view();
        // A genuinely interrupted lift cannot publish or retain a half-map.
        // A completed lift at 2048 was previously discarded by a 1/32 grant.
        for (int limit : new int[]{32, 64, 128, 256, 2048}) {
            var budget = new PlanningBudget(0, limit, 64L << 20, () -> false, System::nanoTime);
            try (var pool = CountViewCuts.create(budget, view)) {
                var cursor = new CountFactCursor();
                long before = budget.reservedBytes();
                try {
                    pool.publish(view, List.of(cut(view)), cursor, view);
                    check(limit >= 128 && cursor.next == 1 && pool.version() == 1, "Lost or skipped complete lift");
                    long bytes = budget.reservedBytes(), work = budget.searchWork();
                    for (int i = 0; i < 4; i++) pool.publish(view, List.of(cut(view)), cursor, view);
                    check(pool.version() == 1 && bytes == budget.reservedBytes() && work == budget.searchWork(),
                            "Replayed a completed cut");
                } catch (PlanningBudget.Exhausted stop) {
                    check(stop.limit() == PlanningBudget.Limit.SEARCH_LIMIT && limit < 256, "Unexpected lift cutoff");
                    check(pool.version() == 0 && cursor.next == 0, "Interrupted publication skipped its row");
                    check(budget.peakBytes() > before && budget.reservedBytes() == before, "Partial lift retained workspace");
                }
            }
            check(budget.reservedBytes() == 0, "Cut owner retained memory");
        }
    }

    private static final class Interrupt implements BooleanSupplier {
        PlanningBudget budget;
        long baseline = Long.MAX_VALUE;
        int checks;
        @Override public boolean getAsBoolean() {
            return budget != null && budget.reservedBytes() > baseline && ++checks == 8;
        }
    }

    private static void interrupt(boolean cuts) {
        var view = view();
        var cancellation = new Interrupt();
        var memory = new PlanningMemory(64L << 20);
        var budget = cancellation.budget = new PlanningBudget(0, 2_000_000, 64L << 20, cancellation, System::nanoTime).memory(memory);
        var blocked = new CountConflict(List.of(new Constraint(Map.of(0, ONE.negate()), TWO.negate())));
        try (var rows = CountViewCuts.create(budget, view);
             var clauses = CountViewConflicts.create(budget, view)) {
            Runnable publish = cuts ? () -> rows.publish(view, List.of(cut(view)), 0, view) :
                    () -> clauses.publish(view, view.lower(), view.upper(), List.of(blocked), 0, view);
            long before = cancellation.baseline = budget.reservedBytes();
            long shared = memory.used();
            try {
                publish.run();
                throw new AssertionError("Fixture did not interrupt the coordinate lift");
            } catch (CancellationException expected) {
                check(cancellation.checks == 8, "Unexpected cancellation phase");
                check(rows.version() + clauses.version() == 0, "Cancelled mapping escaped");
                check(budget.reservedBytes() == before && memory.used() == shared, "Cancelled lift retained memory");
            }
            cancellation.baseline = Long.MAX_VALUE;
            publish.run();
            check(rows.version() + clauses.version() == 1, "Retry did not publish the complete fact");
            long charged = budget.reservedBytes();
            publish.run();
            check(rows.version() + clauses.version() == 1 && charged == budget.reservedBytes(), "Duplicate sharing");
            Object other = new Object();
            int own = cuts ? rows.transfer(view, 0, view, value -> true) : clauses.transfer(view, 0, view, value -> true);
            int copied = cuts ? rows.transfer(view, 0, other, view.rows().get(0)::equals) :
                    clauses.transfer(view, 0, other, blocked::equals);
            check(own == 0 && copied == 1, "Origin filtering or exact pullback failed");
        } finally {
            check(budget.reservedBytes() == 0 && memory.used() == 0, "Shared transfer leaked memory");
            budget.closeMemory();
        }
    }
}
