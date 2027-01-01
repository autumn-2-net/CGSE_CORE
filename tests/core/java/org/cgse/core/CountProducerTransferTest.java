// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.function.Function;

import static java.math.BigInteger.*;

/** Equal vectors from two tickets must remain distinguishable after their turns close. */
public final class CountProducerTransferTest {
    private static final List<ExactLinearProgram.Constraint> REQUIRED = List.of(
            new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 1, ONE.negate()), TWO.negate()));
    private static final List<GraphRecipe<String>> CYCLE = List.of(
            new GraphRecipe<>("a", "a", List.of(new GraphRecipe.Slot<>("x", 1)), Map.of("y", 1L)),
            new GraphRecipe<>("z", "z", List.of(new GraphRecipe.Slot<>("y", 1)), Map.of("x", 1L, "p", 1L)));
    private static final Map<String, Long> STOCK = Map.of("x", 1L);

    public static void main(String[] args) throws Exception {
        check(CountViewCursor.Engine.PB.id, CountProducerTransferTest::view);
        check("count_diving", CountProducerTransferTest::repair);
        check("equivalent", CountProducerTransferTest::lift);
        check(CountAlgorithm.DOMAINS.id, CountProducerTransferTest::compact);
    }

    private static BigInteger[] view(PlanningBudget budget) {
        try (var models = CountModelViews.create(REQUIRED, new BigInteger[]{ZERO, ZERO},
                new BigInteger[]{ONE, ONE}, budget); var search = new CountViewSearch(models, budget)) {
            CountFrontierChecks.finish(search, budget, 1);
            return search.counts();
        }
    }

    private static BigInteger[] repair(PlanningBudget budget) {
        var half = new ExactRational(ONE, TWO);
        try (var repair = new CountRepairPortfolio(REQUIRED, new BigInteger[]{ZERO, ZERO},
                new BigInteger[]{ONE, ONE}, new ExactRational[]{half, half}, null, budget)) {
            CountFrontierChecks.finish(budget, 1, repair::step);
            return repair.counts();
        }
    }

    // The lazy representation has a synchronous cost bucket. A returned
    // vector still belongs to its domain ticket, including on a later turn.
    private static BigInteger[] compact(PlanningBudget budget) {
        var queue = new AnytimeQueue(budget);
        queue.add(REQUIRED, CountAlgorithm.DOMAINS.id);
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, ONE), TWO));
        try (var binding = CountCursor.Binding.original(new CountDomainSearch(rows,
                new BigInteger[]{ONE, ONE}, new BigInteger[]{null, null}, budget))) {
            for (;;) {
                try (var turn = queue.select().begin()) {
                    if (binding.advance(budget) == TaskState.FINISHED) return binding.counts();
                }
            }
        } finally {
            queue.finish();
        }
    }

    private static BigInteger[] lift(PlanningBudget budget) {
        var queue = new AnytimeQueue(budget);
        queue.add(REQUIRED, "equivalent");
        try (var model = new CountReduction(REQUIRED, new BigInteger[]{ONE, ONE},
                new BigInteger[]{ONE, ONE}, budget)) {
            CountFrontierChecks.finish(budget, 1, model::step);
            var vector = model.lower();
            try (var turn = queue.select().begin()) {
                budget.attribute(vector);
            }
            // This handoff sees a synchronous scope with the same name.
            try (var scope = budget.algorithm("equivalent");
                 var binding = CountCursor.Binding.reduced(new CountCursor() {
                     @Override public boolean step() { return true; }
                     @Override public BigInteger[] counts() { return vector; }
                     @Override public void close() {}
                 }, model)) {
                if (binding.advance(budget) != TaskState.FINISHED) throw new AssertionError();
                return binding.counts();
            }
        }
    }

    private static void check(String id, Function<PlanningBudget, BigInteger[]> make) throws Exception {
        var off = new HashSet<>(Set.of("count_lattice_repair"));
        for (var engine : CountViewCursor.Engine.values()) if (engine != CountViewCursor.Engine.PB) off.add(engine.id);
        var budget = new PlanningBudget(0, 100_000, 16L << 20, () -> false, System::nanoTime).disableAlgorithms(off);
        budget.enableAlgorithmMetrics();
        var first = make.apply(budget);
        var second = make.apply(budget);
        if (first == second || !Arrays.equals(second, new BigInteger[]{ONE, ONE}) || !Arrays.equals(first, second))
            throw new AssertionError("Expected equal, distinct points for " + id);
        var tickets = budget.algorithmMetrics().instances().stream()
                .filter(r -> id.equals(r.algorithm()) && r.id() != 0).mapToLong(AlgorithmMetrics.Instance::id).sorted().toArray();
        if (tickets.length != 2) throw new AssertionError(id + " tickets " + Arrays.toString(tickets));
        var worker = Executors.newSingleThreadExecutor();
        try {
            worker.submit(() -> publish(second, budget)).get();
        } finally {
            worker.shutdownNow();
        }
        var changes = budget.algorithmMetrics().changes();
        if (changes.size() != 1 || !changes.get(0).status().executable() || changes.get(0).instance() != tickets[1] ||
                !changes.get(0).algorithm().equals(id)) throw new AssertionError(id + " " + changes);
        if (budget.reservedBytes() != 0) throw new AssertionError("Retained a count workspace");
    }

    private static void publish(BigInteger[] counts, PlanningBudget budget) {
        try (var scope = budget.algorithm("other");
             var input = CountScheduleInput.fixed(CYCLE, Map.of("p", ONE), STOCK, Set.of(), budget);
             var schedule = new CountSchedule<>(input, counts, budget);
             var solver = new IntegerCountSearch<>(new GraphCompiler<>(CYCLE), "p", 1, STOCK,
                     Map.of(), Set.of(), Set.of(), false, true, budget, 0)) {
            CountFrontierChecks.finish(budget, 1, schedule::step);
            if (schedule.result() != CountSchedule.Result.WITNESS) throw new AssertionError("No physical word");
            try (var branch = solver.proposal(schedule.counts(), schedule.witness())) {
                BranchTurns.drive(branch);
                if (solver.confirmedPlan() == null) throw new AssertionError("No verified plan");
                PlanVerifier.verify(solver.confirmedPlan());
                solver.collectSettled(List.of(branch));
            }
        }
    }
}
