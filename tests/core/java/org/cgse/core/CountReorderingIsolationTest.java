// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

import static org.cgse.core.MissingMaterialExpansionTest.*;

/** Expensive variable-count expansion cannot close a different opening or a fixed order. */
public final class CountReorderingIsolationTest {
    private static final String FIXED = "count_reorder_fixed", DEMAND = "count_reorder_demand";
    private static final long MEMORY = 2560L << 10;
    private static final Map<String, Long> STOCK = Map.of("L", 1L, "C", 1L);

    private static Map<String, Long> pair(String first, String second) {
        var result = new LinkedHashMap<String, Long>();
        result.put(first, 1L);
        result.put(second, 1L);
        return result;
    }

    // U and V can only be exchanged. A G requires one of them at startup.
    // Moving refund before debit pays for X with the one C already in stock.
    private static GraphPlan<String> fixture(long parts, boolean reverse) {
        var inputs = new LinkedHashMap<String, Long>();
        inputs.put("part", parts);
        inputs.put("U", 1L);
        inputs.put("B", 1L);
        var rows = List.of(
                recipe("left", Map.of("L", 1L), pair("R", "bridge")),
                recipe("right", Map.of("R", 1L), pair("L", "bridge")),
                recipe("bridge", Map.of("bridge", 1L), Map.of("part", 1L)),
                recipe("V", Map.of("V", 1L), Map.of("U", 1L)),
                recipe("U", Map.of("U", 1L), Map.of("V", 1L)),
                recipe("debit", Map.of("X", 1L), Map.of("B", 1L)),
                recipe("refund", Map.of("C", 1L), Map.of("X", 1L)),
                recipe("finish", inputs, pair("G", "V")));
        var period = new PlanStep.Sequence(List.of(new PlanStep.Batch("left", 1),
                new PlanStep.Batch("right", 1), new PlanStep.Batch("bridge", 2)));
        var word = new PlanStep.Sequence(List.of(new PlanStep.Repeat(period, parts / 2),
                new PlanStep.Batch("V", 1), new PlanStep.Batch("debit", 1),
                new PlanStep.Batch("refund", 1), new PlanStep.Batch("finish", 1)));
        var missing = reverse ? pair("X", "V") : pair("V", "X");
        var initial = pair("L", "C");
        initial.putAll(missing);
        return new GraphPlan<>("G", 1, false, word, index(rows), initial, Map.of(), missing,
                GraphPlan.Result.MISSING_INPUT, 0, 0);
    }

    private static Set<String> isolate(String... disabled) {
        var ids = new HashSet<>(List.of(disabled));
        for (String name : List.of("sources", "mix", "loan", "fresh", "transfer", "prune", "period", "openings", "balance"))
            ids.add("count_payment_" + name);
        return ids;
    }

    private static void replay(GraphPlan<String> plan, long parts) {
        check(PlanRetention.preview(plan), "changed stock conclusion");
        PlanVerifier.verify(plan.fundedForVerification());
        if (parts <= 4096) verify(plan, STOCK);
    }

    private static void verifyProducer(String route, GraphPlan<String> answer, PlanningBudget budget) {
        var metrics = budget.algorithmMetrics().algorithms();
        var owner = metrics.get(route);
        check(owner != null && owner.searchTicks() > 0 && owner.serviceTicks() > 0, "inactive route " + route);
        String source = budget.sourceOf(answer);
        // The fixed-count route supplies a vector. The selected ordering
        // service produces the physical word. Handoff must not emit it twice.
        if (route.equals(FIXED)) {
            check(Arrays.stream(CountSchedule.Strategy.values()).anyMatch(strategy -> strategy.id.equals(source)),
                    "lost ordering service " + source);
            check(owner.events().getOrDefault(AlgorithmEvent.CANDIDATE, 0L) == 0, "duplicate fixed-route proposal");
        } else {
            check(route.equals(source), "lost demand producer " + source);
        }
        var producer = metrics.get(source);
        check(producer != null && producer.searchTicks() > 0 && producer.serviceTicks() > 0 &&
                producer.events().getOrDefault(AlgorithmEvent.CANDIDATE, 0L) > 0, "unaccounted producer " + source);
    }

    private static long run(long parts, boolean reverse, Set<String> disabled, boolean trace, String producer,
                            long work, long bytes, String cancel) {
        var input = fixture(parts, reverse);
        replay(input, parts);
        var account = new PlanningBudget[1];
        var b = account[0] = new PlanningBudget(0, work, bytes,
                () -> cancel != null && cancel.equals(account[0].currentAlgorithmName()), System::nanoTime)
                .disableAlgorithms(disabled);
        if (trace) b.enableAlgorithmMetrics();
        var compiler = new GraphCompiler<>(new ArrayList<>(input.recipes().values()));
        try (var payment = new CountPayments<>(compiler, input, STOCK, Set.of(), Set.of(), true, false, b)) {
            payment.retainUnchanged(true);
            payment.originalBlocked();
            try {
                while (!payment.step()) {}
                check(cancel == null, "ignored cancellation");
            } catch (PlanningBudget.Exhausted stop) {
                if (cancel != null || (work == 500_000 && bytes == MEMORY)) throw stop;
                check(stop.limit() == PlanningBudget.Limit.SEARCH_LIMIT ||
                        stop.limit() == PlanningBudget.Limit.MEMORY_LIMIT, stop);
            } catch (CancellationException stopped) {
                if (cancel == null) throw stopped;
                return b.nodes();
            }
            var answer = payment.result();
            replay(answer, parts);
            for (var option : answer.alternatives()) replay(option, parts);
            if (producer != null) {
                check(answer.missing().equals(Map.of("V", 1L)), "lost reorder " + answer.missing());
                if (producer.equals(FIXED))
                    check(answer.patternTimesExact().equals(input.patternTimesExact()), "fixed count vector changed");
            }
            if (trace) {
                var metrics = b.algorithmMetrics().algorithms();
                for (String id : disabled) check(!metrics.containsKey(id), "disabled " + id);
                if (producer != null) {
                    verifyProducer(producer, answer, b);
                    if (!disabled.contains(DEMAND)) check(metrics.get(DEMAND).searchTicks() > 0, "demand starved");
                }
            }
            return b.nodes();
        } finally {
            check(b.reservedBytes() == 0 && b.peakBytes() <= bytes, "workspace " + b.reservedBytes());
            if (trace) {
                var retired = b.algorithmMetrics().instances();
                check(retired.equals(b.algorithmMetrics().instances()), "ticket survived close");
            }
        }
    }

    // Withdraw shared headroom only during a demand visit. A declined
    // optional allocation must not prevent the other route from publishing.
    private static void declineDemand() {
        var input = fixture(128, true);
        replay(input, 128);
        var pool = new PlanningMemory(MEMORY);
        var account = new PlanningBudget[1];
        var b = account[0] = new PlanningBudget(0, 500_000, MEMORY, () -> {
            pool.limit(DEMAND.equals(account[0].currentAlgorithmName()) ? 1 : MEMORY);
            return false;
        }, System::nanoTime).disableAlgorithms(isolate()).memory(pool);
        b.enableAlgorithmMetrics();
        b.failureDetail("retained");
        var compiler = new GraphCompiler<>(new ArrayList<>(input.recipes().values()));
        try (var payment = new CountPayments<>(compiler, input, STOCK, Set.of(), Set.of(), true, false, b)) {
            payment.retainUnchanged(true);
            payment.originalBlocked();
            while (!payment.step()) {}
            var answer = payment.result();
            replay(answer, 128);
            check(b.lastObservedLimit() == PlanningBudget.Limit.MEMORY_LIMIT, "memory refusal missed");
            check("retained".equals(b.failureDetail()), "lost request diagnostic");
            check(answer.missing().equals(Map.of("V", 1L)) &&
                    answer.patternTimesExact().equals(input.patternTimesExact()), "lost sibling");
            verifyProducer(FIXED, answer, b);
        }
        check(pool.used() == 0 && b.reservedBytes() == 0, "unbalanced shared memory");
    }

    public static void main(String[] args) {
        for (boolean reverse : List.of(false, true)) {
            long mixed = run(4096, reverse, isolate(), true, FIXED, 500_000, MEMORY, null);
            check(mixed == run(4096, reverse, isolate(), false, FIXED, 500_000, MEMORY, null),
                    "tracing changed search");
            run(4096, reverse, isolate(DEMAND), true, FIXED, 500_000, MEMORY, null);
            run(2, reverse, isolate(FIXED), true, DEMAND, 500_000, MEMORY, null);
            run(4096, reverse, isolate(FIXED, DEMAND), true, null, 500_000, MEMORY, null);
            long compact = run(4096, reverse, Set.of(), true, null, 500_000, MEMORY, null);
            long large = run(1L << 20, reverse, Set.of(), true, null, 500_000, MEMORY, null);
            check(large < 2 * compact, "expanded compact loop " + compact + " -> " + large);
            System.out.println("reverse=" + reverse + " mixed=" + mixed + " portfolio=" + compact + " large=" + large);
        }
        declineDemand();
        for (String id : List.of(FIXED, DEMAND)) run(128, true, isolate(), true, null, 500_000, MEMORY, id);
        for (long work : new long[]{1, 64, 512, 1024, 1536}) run(128, true, isolate(), true, null, work, MEMORY, null);
        for (long bytes : new long[]{8192, 16384, 32768, 65536})
            run(128, true, isolate(), true, null, 500_000, bytes, null);
    }
}
