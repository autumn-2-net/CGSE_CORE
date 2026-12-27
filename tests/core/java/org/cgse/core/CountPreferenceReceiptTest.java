// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

/** A material key injects a one-shot failure inside post-replay pricing.
 * Its equality and hash remain normal at all other sites. */
public final class CountPreferenceReceiptTest {
    private static final class Fault extends RuntimeException {}
    private static final class Fatal extends Error {}
    private static final class Probe {
        final String mode;
        final PlanningBudget account;
        boolean fired;
        Probe(String mode, PlanningBudget budget) { this.mode = mode; this.account = budget; }

        void price() {
            if (fired) return;
            boolean pricing = false, verification = false, insideBranch = false;
            for (var frame : Thread.currentThread().getStackTrace()) {
                String cl = frame.getClassName();
                if (cl.equals(IntegerCountBranch.class.getName())) insideBranch = true;
                if (cl.equals(PlanPreference.class.getName()) && frame.getMethodName().equals("of")) pricing = true;
                if (cl.equals(PlanVerification.class.getName()) && frame.getMethodName().equals("verifyKeys")) verification = true;
            }
            if (!insideBranch || !(mode.startsWith("early") ? verification : pricing)) return;
            fired = true;
            if (mode.startsWith("plain")) return;
            if (mode.startsWith("cancel")) throw new CompletionException(new CancellationException("preference"));
            if (mode.startsWith("fatal")) throw new CompletionException(new Fatal());
            if (mode.startsWith("work")) account.charge(account.remainingWork() + 2);
            if (mode.startsWith("memory")) account.reserve(account.memoryLimitBytes() + 1);
            if (mode.startsWith("wrapped")) throw new CompletionException(new Fault());
            throw new Fault();
        }
    }
    private record Key(String name, Probe probe) {
        @Override public int hashCode() { probe.price(); return name.hashCode(); }
    }
    private static void run(String mode) {
        var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20,
                () -> false, System::nanoTime, !mode.endsWith("old"));
        var probe = new Probe(mode, budget);
        var ore = new Key("ore", probe);
        var target = new Key("T", probe);
        var rule = new GraphRecipe<>("smelt", "smelt", List.of(new GraphRecipe.Slot<>(ore, 1)), Map.of(target, 1L));
        var compiler = new GraphCompiler<>(List.of(rule));
        try (var owner = new IntegerCountSearch<>(compiler, target, 1, Map.of(ore, 1L),
                Map.of(), Set.of(), Set.of(), false, true, budget, System.nanoTime())) {
            Throwable issue = null;
            try { while (!owner.step()) {} }
            catch (RuntimeException | Fatal ex) { issue = PlanRetention.cause(ex); }
            var result = owner.result();
            System.out.println(mode + " entered=" + probe.fired + " result=" +
                    (result == null ? "null" : result.result()) + " stop=" + issue + " work=" + budget.searchWork());
            if (!probe.fired) throw new AssertionError("missing injection site");
            if (mode.startsWith("cancel") || mode.startsWith("fatal") || mode.startsWith("early")) {
                if (mode.startsWith("cancel") && issue instanceof CancellationException ||
                        mode.startsWith("fatal") && issue instanceof Fatal ||
                        mode.startsWith("early") && issue instanceof Fault && result == null) return;
                throw new AssertionError("signal or mandatory error lost", issue);
            }
            if (issue != null || owner.infeasible() || result == null || !result.feasible() ||
                    result.result() != GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL ||
                    !result.patternTimesExact().equals(Map.of("smelt", BigInteger.ONE)) ||
                    !result.initialExact().equals(Map.of(ore, BigInteger.ONE)))
                throw new AssertionError("pricing failure discarded a verified plan", issue);
            PlanVerifier.verify(result);
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("leak " + budget.reservedBytes());
        }
    }
    public static void main(String[] args) {
        if (args.length == 0) args = "plain plainold cancel fatal early work memory fault wrapped workold memoryold faultold".split(" ");
        for (String mode : args) run(mode);
    }
}
