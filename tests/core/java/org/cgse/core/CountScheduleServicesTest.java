// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.valueOf;
import static org.cgse.core.CountPeriodPipelineTest.recipe;
import static org.cgse.core.CountSchedule.Strategy.*;

/** Exercise the actual fixed-multiset owner, including isolated search strategies. */
public final class CountScheduleServicesTest {
    private record Input(List<GraphRecipe<String>> rules, Map<String, Long> stock, BigInteger[] counts) {}

    private static Input cycle() {
        var rules = List.of(recipe("start", Map.of("a", 1L), Map.of("b", 1L)),
                recipe("move", Map.of("b", 1L), Map.of("c", 1L)),
                recipe("end", Map.of("c", 1L), Map.of("a", 1L, "g", 1L)));
        return new Input(rules, Map.of("a", 1L), new BigInteger[]{valueOf(3), valueOf(3), valueOf(3)});
    }

    private static Input layers() {
        var rules = List.of(recipe("ship", Map.of("b", 10L), Map.of("g", 1L)),
                recipe("restore", Map.of("b", 2L), Map.of("c", 7L)),
                recipe("make", Map.of("fuel", 1L, "c", 1L), Map.of("b", 1L)));
        return new Input(rules, Map.of("fuel", 14L, "c", 2L), new BigInteger[]{ONE, valueOf(2), valueOf(14)});
    }

    private static void check(boolean value, String detail) {
        if (!value) throw new AssertionError(detail);
    }

    private static long isolated(CountSchedule.Strategy only, boolean backend, int units) {
        var disabled = new HashSet<String>();
        for (var strategy : CountSchedule.Strategy.values()) if (strategy != only) disabled.add(strategy.id);
        if (!backend) disabled.add(CountAlgorithm.DOMAINS.id);
        var budget = new PlanningBudget(0, 250_000, 8L << 20, () -> false, System::nanoTime)
                .disableAlgorithms(disabled);
        budget.enableAlgorithmMetrics();
        var input = only == RECURRENCE ? layers() : cycle();
        long cost;
        try (var parent = budget.algorithm("test.owner");
             var model = CountScheduleInput.fixed(input.rules, Map.of(), input.stock, Set.of(), budget);
             var schedule = new CountSchedule<>(model, input.counts, budget).retainWitnessForAssembly()) {
            if (units == 0) while (!schedule.step()) {}
            else CountFrontierChecks.finish(budget, units, schedule::step);
            cost = budget.threadTicks();
            if (only == null || !backend) {
                check(schedule.result() == CountSchedule.Result.UNKNOWN && schedule.witness() == null,
                        "Disabled service found a conclusion");
            } else {
                check(schedule.result() == CountSchedule.Result.WITNESS, only + " failed " + budget.diagnostics());
                var expected = new LinkedHashMap<String, BigInteger>();
                for (int i = 0; i < input.rules.size(); i++) expected.put(input.rules.get(i).id(), input.counts[i]);
                CountChainScheduleTest.verify(schedule.witness(), input.rules, input.stock, expected);
                check(only.id.equals(budget.sourceOf(schedule.witness())), "Lost the physical producer for " + only);
                var metrics = budget.algorithmMetrics().algorithms();
                check(metrics.get(only.id).events().getOrDefault(AlgorithmEvent.CANDIDATE, 0L) == 1,
                        "Duplicated schedule candidate");
                if (only == BOUNDED) check(metrics.get(CountAlgorithm.DOMAINS.id).searchTicks() > 0,
                        "Unaccounted PB search");
                if (schedule.retryAfterRejectedWitness()) CountFrontierChecks.finish(budget, 1, schedule::step);
                check(schedule.result() != CountSchedule.Result.DEAD && schedule.publishConflict(new ArrayList<>()) == 0,
                        "An order rejection excluded an executable multiset");
            }
        }
        var metrics = budget.algorithmMetrics();
        check(metrics.unassignedSearchTicks() == 0 && metrics.searchTicks() == budget.threadTicks(),
                "Work ledger diverged from service receipts");
        check(Collections.disjoint(disabled, metrics.algorithms().keySet()), "Disabled service ran on another path");
        check(budget.reservedBytes() == 0, "Retained fixed-count state");
        return cost;
    }

    private static void peers(boolean cancel) {
        // Each split spends the only token on one input of the joint
        // refund. Moving it through the bank preserves that total. Optimistic
        // activation passes in each direction. Ordinary orders must stall.
        var rules = List.of(recipe("left", Map.of("a", 1L), Map.of("z", 1L)),
                recipe("right", Map.of("a", 1L), Map.of("w", 1L)),
                recipe("refund", Map.of("w", 1L, "z", 1L), Map.of("a", 2L)),
                recipe("bank", Map.of("a", 1L), Map.of("b", 1L)),
                recipe("draw", Map.of("b", 1L), Map.of("a", 1L)));
        var counts = new BigInteger[rules.size()];
        Arrays.fill(counts, valueOf(7));
        var budget = new PlanningBudget(0, 250_000, 8L << 20, () -> false, System::nanoTime);
        budget.enableAlgorithmMetrics();
        boolean overlapping = false;
        try (var model = CountScheduleInput.fixed(rules, Map.of(), Map.of("a", 1L), Set.of(), budget);
             var schedule = new CountSchedule<>(model, counts, budget)) {
            long observed = -1;
            while (!CountFrontierChecks.visit(budget, 8, schedule::step)) {
                var usage = budget.algorithmMetrics().algorithms();
                if (!overlapping && usage.containsKey(PERIOD.id) && usage.containsKey(CHAIN.id)
                        && usage.get(PERIOD.id).searchTicks() > 0 && usage.get(CHAIN.id).searchTicks() > 0) {
                    long retries = usage.get(ORDER.id).searchTicks();
                    if (observed < 0) observed = retries;
                    else if (retries > observed && !usage.containsKey(POR.id)) {
                        overlapping = true;
                        if (cancel) budget.cancel();
                    }
                }
            }
            check(!cancel && schedule.result() == CountSchedule.Result.DEAD,
                    "Wrong result at fixed-count proof boundary");
        } catch (CancellationException stop) {
            if (!cancel) throw stop;
            check(!budget.algorithmMetrics().algorithms().containsKey(POR.id), "Cancelled peers started a proof");
        }
        check(overlapping, "A private sequence drained every order before visiting peers");
        check(budget.reservedBytes() == 0, "Peer cancellation leaked state");
    }

    private static void refusedOrder(boolean temporary) {
        var disabled = new HashSet<String>();
        for (var strategy : CountSchedule.Strategy.values())
            if (strategy != ORDER && strategy != PERIOD) disabled.add(strategy.id);
        var budget = new PlanningBudget(0, 16_384, 1L << 20, () -> false, System::nanoTime)
                .disableAlgorithms(disabled);
        budget.enableAlgorithmMetrics();
        var input = cycle();
        try (var model = CountScheduleInput.fixed(input.rules, Map.of(), input.stock, Set.of(), budget);
             var schedule = new CountSchedule<>(model, input.counts, budget)) {
            long pressure = budget.availableBytes();
            budget.reserve(pressure);
            try {
                check(!schedule.step(), "Rejected first order lost an eligible period");
                if (temporary) {
                    budget.release(pressure);
                    pressure = 0;
                }
                CountFrontierChecks.finish(budget, 1, schedule::step);
            } finally { budget.release(pressure); }
            if (temporary) {
                check(schedule.result() == CountSchedule.Result.WITNESS &&
                        PERIOD.id.equals(budget.sourceOf(schedule.witness())), "Lost a funded period after a refused scan");
                CountChainScheduleTest.verify(schedule.witness(), input.rules, input.stock,
                        Map.of("start", valueOf(3), "move", valueOf(3), "end", valueOf(3)));
            } else check(schedule.result() == CountSchedule.Result.UNKNOWN, "Missing workspace became proof");
        }
        check(budget.reservedBytes() == 0, "Pressure handoff leaked");
    }

    public static void main(String[] args) {
        for (var strategy : CountSchedule.Strategy.values()) {
            long direct = isolated(strategy, true, 0);
            long sliced = isolated(strategy, true, 1);
            if (strategy == BOUNDED) check(direct == sliced, "Repeated horizon work across visits");
        }
        isolated(null, true, 1);
        isolated(BOUNDED, false, 1);
        peers(false);
        peers(true);
        refusedOrder(true);
        refusedOrder(false);
        System.out.println("Isolated schedule services, shared work, rejection, proof and cancellation");
    }
}
