// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.math.BigInteger;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.function.LongSupplier;

public final class CountCacheOwnershipTest {
    private static final GraphRecipe<String> MAKE = new GraphRecipe<>("make", "make",
            List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("part", 1L));
    private static final PlanStep WORD = new PlanStep.Batch("make", 1);
    private static final Map<String, Long> STOCK = Map.of("raw", 1L);
    private static final long HIGH = 1_000_000L;
    private static final class Marker extends RuntimeException {}
    private static final class Fatal extends Error {}
    private static final class Clock implements LongSupplier {
        final String mode;
        boolean fired;
        Clock(String mode) { this.mode = mode; }
        public long getAsLong() {
            if (mode.isEmpty() || fired) return 1L;
            for (var frame : Thread.currentThread().getStackTrace()) {
                if (!frame.getClassName().equals(CountProgramSummaries.class.getName()) ||
                        !frame.getMethodName().equals("put")) continue;
                fired = true;
                switch (mode) {
                    case "fault" -> throw new Marker();
                    case "cancel" -> throw new CompletionException(new CancellationException());
                    case "fatal" -> throw new CompletionException(new Fatal());
                    case "timeout" -> { return 2_000_001L; }
                    default -> throw new AssertionError(mode);
                }
            }
            return 1L;
        }
    }

    private static PlanningBudget budget(long limit, long cache, Clock clock) {
        var b = new PlanningBudget(1, limit, HIGH, cache, 64L << 20, () -> false, clock, true);
        b.start();
        b.threadWork();
        return b;
    }

    private record Meter(long search, long ticks, long worker, long compilation, long left, long cache) {
        static Meter read(PlanningBudget b) {
            return new Meter(b.searchWork(), b.threadSearchTicks(), b.threadWork(),
                    b.compilationWork(), b.remainingWork(), b.cachePreparationWork());
        }
        boolean isolated(Meter end) {
            return search == end.search && ticks == end.ticks && worker == end.worker &&
                    compilation == end.compilation && left == end.left;
        }
    }

    private static RecipeCountModel<String> model(PlanningBudget b, Map<String, Long> stock) {
        return RecipeCountModel.create(new GraphCompiler<>(List.of(MAKE)), "part", 1, stock,
                Map.of(), Set.of(), Set.of(), true, b);
    }

    // No insertion has a right to run a search, even if the search account is already full.
    private static void writes(boolean witness, long quota, boolean full) {
        var b = budget(HIGH, quota, new Clock(""));
        try (var m = model(b, STOCK); var pool = new CountScheduleContinuations<>(m, b)) {
            var plan = new GraphPlan<>("part", 1, false, WORD, Map.of("make", MAKE),
                    STOCK, Map.of(), Map.of(), GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL, 0, 0);
            PlanVerifier.verifyRuntimeInventory(plan);
            if (full) b.charge(b.remainingWork());
            long held = b.reservedBytes();
            var before = Meter.read(b);
            var vector = new BigInteger[]{BigInteger.ONE};
            var summary = SequenceSummary.recipe(MAKE);
            if (witness) pool.remember(vector, WORD);
            else pool.programs.put(WORD, summary);
            var after = Meter.read(b);
            boolean kept = b.reservedBytes() > held;
            System.out.println((witness ? "witness" : "summary") + " quota=" + quota + " full=" + full +
                    " kept=" + kept + " before=" + before + " after=" + after);
            require(before.isolated(after), "retention changed the computation budget");
            require(after.cache <= quota, "cache allowance overdraw");
            if (quota == 0) require(!kept, "disabled cache accepted an entry");
            if (quota == 8192) require(kept && after.cache > before.cache, "missing paid entry");
            if (!full) {
                if (witness) {
                    require((pool.witness(vector) == WORD) == kept, "witness lookup");
                    require(pool.witness(new BigInteger[]{BigInteger.TWO}) == null, "wrong vector");
                } else {
                    require((pool.programs.get(WORD) == summary) == kept, "summary lookup");
                    require(pool.programs.get(new PlanStep.Batch("make", 2)) == null, "wrong program");
                }
            }
        } finally { require(b.reservedBytes() == 0, "entry leak"); }
    }

    private record Result(boolean found, Meter meter, long validationTicks, boolean proof) {}
    private static Result run(String label, long limit, long quota, boolean bypass, boolean warm,
                              boolean funded, String fault) {
        var clock = new Clock(fault);
        var b = budget(limit, quota, clock);
        Map<String, Long> stock = funded ? STOCK : Map.of();
        try (var m = model(b, stock); var execution = CountExecution.deferred(m, b);
             var pool = new CountScheduleContinuations<>(m, b);
             var branch = new IntegerCountBranch<>(m, execution, "part", 1, stock, Map.of(), Set.of(),
                     false, true, b, 1L, List.of()).shareSchedules(pool)) {
            if (warm) {
                pool.programs.put(WORD, SequenceSummary.recipe(MAKE));
                require(pool.programs.get(WORD) != null, "warm-up failed");
            }
            branch.compiledCandidate(new BigInteger[]{BigInteger.ONE}, WORD);
            if (bypass) branch.assembling.sharedSummaries = null;
            var start = b.threadSearchTicks();
            Throwable hard = null;
            try { branch.run(8192, List.of(), List.of(), List.of(), null, () -> false); }
            catch (CompletionException wrapped) { hard = wrapped.getCause(); }
            catch (CancellationException | Fatal failure) { hard = failure; }
            require(clock.fired == !fault.isEmpty(), "wrong fault injection site");
            require((hard instanceof CancellationException) == fault.equals("cancel") &&
                    (hard instanceof Fatal) == fault.equals("fatal"), "hard signal lost");
            boolean found = branch.state == IntegerCountBranch.State.FOUND;
            var r = new Result(found, Meter.read(b), b.threadSearchTicks() - start, branch.proofContradiction);
            System.out.println(label + " limit=" + limit + " quota=" + quota + " " + r + " hard=" + hard);
            require(!r.proof, "a proposal proved the domain impossible");
            if (found) {
                var p = branch.plan;
                require(funded && p.feasible() && p.amount() == 1 && p.target().equals("part") &&
                        p.missingExact().isEmpty() && p.initial().equals(STOCK) &&
                        p.patternTimesExact().equals(Map.of("make", BigInteger.ONE)) && p.recipes().get("make") == MAKE,
                        "wrong physical delivery");
                PlanVerifier.verify(p);
                PlanVerifier.verifyRuntimeInventory(p);
            }
            return r;
        } finally { require(b.reservedBytes() == 0, "branch leak"); }
    }

    private static void cut(long quota) {
        var ref = run("bypass", HIGH, 0, true, false, true, "");
        require(ref.found && ref.meter.search > 1, "missing control");
        var exact = run("exact", ref.meter.search, quota, false, false, true, "");
        var early = run("early", ref.meter.search - 1, quota, false, false, true, "");
        require(exact.found && !early.found && exact.meter.ticks == ref.meter.ticks &&
                exact.meter.compilation == ref.meter.compilation, "cold write moved the acceptance cut");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        var tasks = args.length == 0 ? List.of("witness", "summary", "cut", "warm", "fault", "cancel", "fatal", "timeout")
                : Arrays.asList(args);
        int failed = 0;
        for (var name : tasks) {
            try {
                switch (name) {
                    case "witness", "summary" -> {
                        for (long q : new long[]{0, 1, 8192})
                            for (boolean full : new boolean[]{false, true}) writes(name.equals("witness"), q, full);
                    }
                    case "cut" -> { for (long q : new long[]{0, 1, 8192}) cut(q); }
                    case "warm" -> {
                        for (boolean funded : new boolean[]{false, true}) {
                            var warm = run("warm", HIGH, 8192, false, true, funded, "");
                            require(warm.found == funded && warm.validationTicks > 0, "free or unfunded solve");
                            if (funded) {
                                var early = run("warm-early", warm.meter.search - 1, 8192, false, true, true, "");
                                require(!early.found, "a warm entry bypassed the validation limit");
                            }
                        }
                    }
                    case "fault", "cancel", "fatal", "timeout" -> {
                        var answer = run(name, HIGH, 8192, false, false, true, name);
                        require(answer.found == name.equals("fault"), "pre-verification fault policy");
                    }
                    default -> throw new IllegalArgumentException(name);
                }
                System.out.println("PASS " + name);
            } catch (RuntimeException | AssertionError failure) {
                System.err.println("FAIL " + name);
                failure.printStackTrace();
                failed++;
            }
        }
        require(failed == 0, failed + " failed groups");
    }
}
