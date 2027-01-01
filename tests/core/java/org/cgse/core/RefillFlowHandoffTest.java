// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Probe the projected catalog and the archive separately from the displayed status. */
public final class RefillFlowHandoffTest {
    private static void check(boolean ok, String detail) { if (!ok) throw new AssertionError(detail); }
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 4_000_000, 64L << 20, () -> false, System::nanoTime);
    }
    private static GraphRecipe<String> recipe(String id, String input, long cost, String output, long made) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, cost)), Map.of(output, made));
    }
    private static void replay(GraphPlan<String> p, Map<String, Long> stock) {
        var initial = PlanVerifier.initialExact(p.steps(), p.recipes(), "G", p.amount(), p.seeds());
        check(initial.equals(p.initialExact()), "startup " + p.initialExact());
        var exact = new LinkedHashMap<String, BigInteger>();
        initial.forEach((key, count) -> {
            var gap = count.subtract(BigInteger.valueOf(stock.getOrDefault(key, 0L)));
            if (gap.signum() > 0) exact.put(key, gap);
        });
        check(exact.equals(p.missingExact()), "purchase " + p.missingExact() + " expected " + exact);
        check(SequenceSummary.of(p.steps(), p.recipes()).delta("G").equals(BigInteger.valueOf(p.amount())), "production");
        PlanVerifier.verify(p.fundedForVerification());
    }

    private static void projection() {
        int cuts = 0, mixed = 0, funded = 0;
        for (int size = 2; size <= 7; size++) for (int seed = 0; seed < 6; seed++)
            for (long amount : new long[] {1, Long.MAX_VALUE})
                for (var stock : List.of(Map.<String, Long>of(), Map.of("k0", 1L), Map.of("k1", 1L), Map.of("k1", 2L))) {
                    var rows = new ArrayList<GraphRecipe<String>>();
                    rows.add(recipe("finish", "k0", 2, "G", 1));
                    for (int i = 0; i < size; i++) rows.add(recipe("move" + i, "k" + ((i + 1) % size), 1, "k" + i, 1));
                    Collections.shuffle(rows, new Random(seed));
                    var compiler = new GraphCompiler<>(rows);
                    var b = budget();
                    var work = new GraphPlanningWork<>(compiler, "G", amount, stock, Set.of(), Map.of(), false, true, b, GraphMode.ACYCLIC);
                    try (var domain = compiler.beginDomain("G", amount, stock, Set.of(), Map.of(), true, GraphMode.ACYCLIC, b)) {
                        while (!domain.step()) {}
                        while (!work.step()) {}
                        var plan = work.result();
                        check(plan == work.latest().plan() && !work.latest().status().originalInfeasible(), "restricted statement escaped");
                    var counts = plan.patternTimesExact();
                    check(plan.refillCycles().isEmpty() && counts.get("finish").equals(BigInteger.valueOf(amount)), "flow replay");
                    for (var r : rows) if (counts.containsKey(r.id()))
                        check(domain.result().producers(r.outputs().keySet().iterator().next()).contains(r),
                                "Executed a row outside the projected domain " + r.id());
                        check(plan.seedOptimality() == null && plan.refillOptimality() == null, "restricted bound");
                        replay(plan, stock);
                        var gap = BigInteger.valueOf(amount).shiftLeft(1).subtract(BigInteger.valueOf(stock.values().stream().mapToLong(v -> v).sum()));
                        check(plan.missingExact().values().stream().reduce(BigInteger.ZERO, BigInteger::add).equals(gap), "transfer conservation");
                        if (gap.signum() == 0) { check(plan.status().executable(), "funded transfer lost"); funded++; continue; }
                        check(plan.status().conditionalPreview() && !plan.status().executable(), "unfunded execution");
                        for (String key : plan.missingExact().keySet()) {
                            var allowed = domain.result().producers(key);
                        boolean incoming = allowed.stream().anyMatch(row -> counts.containsKey(row.id()));
                        // A source cut may be partially supplied from stock at the
                        // purchased material itself. Require actual transfer of both.
                        if (plan.initialExact().get(key).compareTo(plan.missingExact().get(key)) > 0 &&
                                counts.size() > 1) mixed++;
                            if (!incoming && plan.missingExact().size() == 1) {
                            check(allowed.isEmpty(), "idle producer at supply cut " + key);
                                cuts++;
                            }
                            var expected = allowed.isEmpty() ? GraphPlan.MissingSource.EXCLUDED_SOURCES : GraphPlan.MissingSource.UNEXPANDED_SOURCE;
                            check(plan.missingBoundary(key).source() == expected, "false source label " + plan.missingBoundary(key));
                        }
                    } finally { work.close(); }
                    check(b.reservedBytes() == 0 && compiler.cacheMetrics().activeSearches() == 0, "flow workspace");
                }
        check(cuts > 0 && mixed > 0 && funded > 0, "coverage " + cuts + "/" + mixed + "/" + funded);
        System.out.println("288 orders, excluded source cuts=" + cuts + " partial transfers=" + mixed + " funded=" + funded);
    }

    private enum Stop { WORK, LIMIT, CANCEL, FINISH }

    private static void firings(PlanStep step, List<String> sequence) {
        if (step instanceof PlanStep.Sequence word) {
            for (var item : word.children()) firings(item, sequence);
        } else if (step instanceof PlanStep.Repeat repeat) {
            for (long i = 0; i < repeat.times(); i++) firings(repeat.body(), sequence);
        } else if (step instanceof PlanStep.Batch batch) {
            for (long i = 0; i < batch.runs(); i++) sequence.add(batch.recipe());
        }
    }

    private static List<String> firings(GraphPlan<String> plan) {
        var sequence = new ArrayList<String>();
        firings(plan.steps(), sequence);
        return sequence;
    }

    private static void handoff(Stop stop) throws Exception {
        var make = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("A", 1), new GraphRecipe.Slot<>("feed", 1)), Map.of("B", 1L));
        var compiler = new GraphCompiler<>(List.of(make, recipe("return", "B", 1, "A", 2), recipe("finish", "A", 20, "G", 1)));
        var stock = Map.of("feed", 10L);
        var b = budget();
        var work = new GraphPlanningWork<>(compiler, "G", 1, stock, false, true, b);
        try {
            GraphPlan<String> paid;
            while (true) {
                check(!work.step(), "No live publication before completion");
                paid = work.latest().plan();
                if (paid == null || !paid.missing().equals(Map.of("B", 5L))) continue;
                var archive = paid.alternatives().stream().map(GraphPlan::missing).toList();
                if (archive.contains(Map.of("B", 4L, "feed", 2L)) &&
                        archive.contains(Map.of("B", 1L, "feed", 8L))) break;
            }
            replay(paid, stock);
            for (var option : paid.alternatives()) replay(option, stock);
            var before = b.refillDiagnosticWork();
            switch (stop) {
                case WORK -> b.charge(b.remainingWork());
                case LIMIT -> work.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
                case CANCEL -> b.cancel();
            }
            try {
                while (!work.step()) {}
                var p = work.result();
                check(stop != Stop.CANCEL && work.latest().plan() == p && work.latest().status().originalInfeasible(), "publication");
                if (stop == Stop.FINISH) check(!p.refillCycles().isEmpty() && b.refillDiagnosticWork() > before, "normal display");
                else check(p.missingExact().equals(paid.missingExact()) && p.initialExact().equals(paid.initialExact())
                                && firings(p).equals(firings(paid)) && p.recipes().equals(paid.recipes()) &&
                                p.seeds().equals(paid.seeds()) && b.refillDiagnosticWork() == before,
                        "Started a new diagnostic or replaced the paid witness after cutoff");
                System.out.println(stop + " primary " + p.missingExact() + " status=" + p.status() + " opts=" + p.alternatives().stream().map(GraphPlan::missingExact).toList());
                var bills = p.alternatives().stream().map(GraphPlan::missing).toList();
                check(bills.contains(Map.of("B", 4L, "feed", 2L)) && bills.contains(Map.of("B", 1L, "feed", 8L)), "archive lost");
                check(p.missing().equals(Map.of("B", 5L)) && !p.status().executable() && !p.status().conditionalPreview(), "primary lost");
                replay(p, stock);
                for (var option : p.alternatives()) replay(option, stock);
            } catch (CancellationException cancelled) { check(stop == Stop.CANCEL, "unexpected cancellation"); }
        } finally { work.close(); }
        check(b.reservedBytes() == 0 && compiler.cacheMetrics().activeSearches() == 0, "handoff workspace");
        System.out.println("handoff " + stop + " OK");
    }
    public static void main(String[] args) throws Exception {
        if (args.length == 0 || args[0].equals("projection")) projection();
        if (args.length == 0 || args[0].equals("handoff")) for (var stop : Stop.values()) handoff(stop);
    }
}
