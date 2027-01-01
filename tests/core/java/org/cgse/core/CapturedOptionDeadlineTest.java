// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.LongSupplier;
import java.util.concurrent.*;
import static org.cgse.core.CapturedRecipe.*;

/** Source classification is optional. A support bill is usable only after its debt has been checked. */
public final class CapturedOptionDeadlineTest {
    private static final class Probe extends IllegalStateException {}
    private static final class Fatal extends Error {}

    private record Debit(long search, long compilation, long memory) {}

    // Measure a real receipt boundary on an independent cold request.
    // The prior child can release workspaces before the next option is
    // funded. Sample the low-water mark of the relevant compilation turn.
    private static final class Calibration implements LongSupplier {
        PlanningBudget budget;
        Debit turn;
        public long getAsLong() {
            if (budget != null && (turn == null || budget.reservedBytes() < turn.memory() ||
                    budget.reservedBytes() == turn.memory() && budget.compilationWork() > turn.compilation()))
                turn = new Debit(budget.searchWork(), budget.compilationWork(), budget.reservedBytes());
            return 1;
        }
    }

    private static Debit calibrate(List<CapturedCatalog.Entry<String>> rows, Map<String, Long> stock,
                                    long search, boolean guard, boolean primary, boolean beforeOptions) {
        var measure = new Calibration();
        var b = new PlanningBudget(1, search, 4_000_000, 8192, 64L << 20, () -> false, measure);
        measure.budget = b;
        Debit last = null, prior = null;
        try (var work = new CapturedCatalog<>(rows).begin("P", 1, stock, guard, true, b)
                .conditionalPreviews(true)) {
            for (;;) {
                long before = b.compilationWork();
                measure.turn = null;
                boolean done = work.step();
                if (b.compilationWork() > before && measure.turn != null) {
                    prior = last;
                    last = measure.turn;
                }
                var seen = work.latest().plan();
                if (seen != null && (guard || primary || !seen.alternatives().isEmpty()))
                    return Objects.requireNonNull(beforeOptions ? prior : last);
                if (done) throw new AssertionError("No verified reference option");
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Reference workspace leaked");
        }
    }

    private static final class Clock implements LongSupplier {
        Debit cut;
        PlanningBudget budget;
        boolean fired;
        final PlanningMemory pool = new PlanningMemory(64L << 20);
        boolean pressure;
        final String mode;
        Clock(String mode) {
            this.mode = mode;
        }
        public long getAsLong() {
            if (!fired && cut != null && budget != null) {
                fired = budget.searchWork() == cut.search() && budget.compilationWork() == cut.compilation() &&
                        budget.reservedBytes() <= cut.memory();
                if (fired) switch (mode) {
                    case "memoryPrimary", "memoryOption", "guardMemory" -> {
                        pool.limit(1);
                        pressure = true;
                    }
                    case "cut", "guard", "unpaid" -> { return 1_000_001L; }
                    case "wrapped" -> throw new CompletionException(new Probe());
                    case "wrappedLimit" -> throw new CompletionException(new PlanningBudget.Exhausted());
                    case "cancel" -> throw new CompletionException(new CancellationException("option"));
                    case "fatal" -> throw new CompletionException(new Fatal());
                    default -> throw new Probe();
                }
            }
            return fired && !pressure ? 1_000_001L : 1L;
        }
    }

    private static Candidate<String> item(String key, long count) {
        return new Candidate<>(new Amount<>(key, count), null, false);
    }
    private static Input<String> fixed(String key, long count) {
        return new Input<>(1, List.of(item(key, count)), InputMode.INDIVISIBLE);
    }
    @SafeVarargs
    private static CapturedCatalog.Entry<String> recipe(String id, String output, Input<String>... inputs) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(List.of(inputs),
                List.of(new Amount<>(output, 1)), false, false));
    }

    private static void verifyBill(GraphPlan<String> word, Map<String, Long> stock, boolean unassessed) {
        var debt = new LinkedHashMap<String, BigInteger>();
        word.initialExact().forEach((key, need) -> {
            var gap = need.subtract(BigInteger.valueOf(stock.getOrDefault(key, 0L)));
            if (gap.signum() > 0) debt.put(key, gap);
        });
        if (word.status().executable() || debt.isEmpty() || debt.containsKey("P") || !debt.equals(word.missingExact()))
            throw new AssertionError("wrong original-stock debt " + debt + " != " + word.missingExact());
        if (unassessed) for (var key : debt.keySet())
            if (word.missingBoundary(key).source() != GraphPlan.MissingSource.UNASSESSED)
                throw new AssertionError("transferred unchecked source classification for " + key);
        // P consumes nine B+C in total, with eight in stock. B3/C1 or B2/C2
        // converted to A each need one purchase. In particular B2 is not Pareto optimal.
        var proof = word.refillOptimality();
        if (proof != null && proof.quantitiesParetoProven() && (debt.containsKey("B") || debt.containsKey("C"))
                && !debt.values().stream().reduce(BigInteger.ZERO, BigInteger::add).equals(BigInteger.ONE))
            throw new AssertionError("proof escaped to a dominated bill " + debt);
        var funded = word.fundedForVerification();
        PlanVerifier.verify(funded);
        PlanVerifier.verifyRuntimeInventory(funded);
    }

    private static void run(String id, int tokens, long search) {
        boolean preserve = id.startsWith("guard");
        var clock = new Clock(id);
        var b = new PlanningBudget(1, search, 4_000_000, 8192, 64L << 20, () -> false, clock).memory(clock.pool);
        clock.budget = b;
        var candidates = new ArrayList<Candidate<String>>();
        var stock = new LinkedHashMap<String,Long>();
        stock.put("B", 5L); stock.put("C", 3L);
        for (int i = 0; i < tokens; i++) {
            String key = "token:" + i;
            candidates.add(item(key,1)); stock.put(key,1L);
        }
        var goal = recipe("goal", "P", fixed("A", 4), fixed("B", 3), fixed("C", 2),
                new Input<>(1, candidates, InputMode.INDIVISIBLE));
        var rows = List.of(goal, recipe("b2a", "A", fixed("B",1)), recipe("c2a", "A", fixed("C",1)));
        var catalog = new CapturedCatalog<>(rows);
        if (!id.equals("control")) clock.cut = calibrate(rows, stock, search, preserve,
                id.startsWith("unpaid"), id.equals("memoryPrimary"));

        try (var work = catalog.begin("P", 1, stock, preserve, true, b).conditionalPreviews(true)) {
            GraphPlan<String> plan;
            try {
                while (!work.step()) {}
                plan = work.result().plan();
            } catch (PlanningBudget.Exhausted stop) {
                if (!clock.fired || stop.limit() != (!clock.pressure ? PlanningStatus.Stop.TIMEOUT :
                        PlanningStatus.Stop.MEMORY_LIMIT)) throw stop;
                plan = work.limited(stop).plan();
            } catch (RuntimeException | Fatal error) {
                Throwable cause = error;
                while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
                if (clock.fired && (preserve || id.startsWith("unpaid")) && cause instanceof Probe) return;
                if (clock.fired && id.equals("cancel") && cause instanceof CancellationException) return;
                if (clock.fired && id.equals("fatal") && cause instanceof Fatal) return;
                throw error;
            }
            if (!id.equals("control") && !clock.fired) throw new AssertionError("fault not delivered: " + id);
            if (id.equals("cancel") || id.equals("fatal")) throw new AssertionError("Hard signal suppressed");
            if (plan.status().executable()) throw new AssertionError("insufficient B+C");
            if (preserve || id.startsWith("unpaid")) {
                if (!plan.missingExact().isEmpty()) throw new AssertionError("escaped before validation");
                return;
            }
            boolean pressure = clock.pressure;
            boolean primary = id.equals("memoryPrimary");
            verifyBill(plan, stock, primary);
            if (!plan.missingExact().values().stream().reduce(BigInteger.ZERO, BigInteger::add).equals(BigInteger.ONE))
                throw new AssertionError("lost one-unit supplied witness");
            if (id.equals("control") || pressure) {
                var bills = new HashSet<Map<String, BigInteger>>();
                bills.add(plan.missingExact());
                for (var option : plan.alternatives()) {
                    verifyBill(option, stock, pressure);
                    if (!work.originalProofComplete() && (!option.status().conditionalPreview() || option.refillOptimality() != null))
                        throw new AssertionError("support option acquired global authority");
                    if (!bills.add(option.missingExact())) throw new AssertionError("duplicate bill");
                }
                if (!bills.contains(Map.of("B", BigInteger.ONE)) || !bills.contains(Map.of("C", BigInteger.ONE)))
                    throw new AssertionError("missing an optimal supply choice: " + bills);
            } else if (!plan.alternatives().isEmpty()) throw new AssertionError("unverified alternative escaped");
            if (work.originalProofComplete()) {
                if (!id.equals("control")) throw new AssertionError("support proof escaped");
                var replay = CapturedProof.verify(work.certificate(4_000_000, 64L << 20), 4_000_000, 64L << 20);
                if (replay.conditional() != CountProof.Verdict.VERIFIED ||
                        replay.coverage() != CountProof.Verdict.VERIFIED ||
                        !replay.checked().contains(CapturedProof.Claim.ORIGINAL_INFEASIBLE))
                    throw new AssertionError("unverified original-stock claim " + replay);
                var optimum = plan.refillOptimality();
                if (optimum != null && (optimum.cardinalityProven() &&
                        !replay.checked().contains(CapturedProof.Claim.REFILL_TYPES) ||
                        optimum.quantitiesParetoProven() && !replay.checked().contains(CapturedProof.Claim.REFILL_PARETO)))
                    throw new AssertionError("unverified refill objective " + replay);
            } else if (!plan.status().conditionalPreview() || plan.refillOptimality() != null)
                throw new AssertionError("unchecked support acquired global authority");
            if (work.limited(new PlanningBudget.Exhausted()).plan() != plan || !work.step() || work.result().plan() != plan)
                throw new AssertionError("Changed receipt after result");
        } finally {
            if (clock.pool.used() != 0) throw new AssertionError("unreleased global memory");
            b.closeMemory();
            if (b.reservedBytes() != 0) throw new AssertionError("unreleased support bytes");
        }
    }
    public static void main(String[] args) {
        if (args.length == 0) args = new String[]{"control", "fault", "wrapped", "wrappedLimit", "guard",
                "unpaid", "cancel", "fatal", "cut", "guardFault", "unpaidFault", "memoryPrimary",
                "memoryOption", "guardMemory"};
        for (String id : args) run(id, 2048, 24_000);
        // Allow the symbolic proof to complete, then replay every reported global claim.
        run("control", 257, 100_000);
        run("control", 2048, 500_000);
    }
}
