// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

/** A material key may fail before publication, or on the first key access after a paid replay. */
public final class CountPreferenceReceiptTest {
    private static final class Fault extends RuntimeException {}
    private static final class Fatal extends Error {}
    private static final class Probe {
        final String mode;
        final PlanningBudget account;
        boolean fired;
        IntegerCountSearch<Key> owner;
        Probe(String mode, PlanningBudget budget) { this.mode = mode; this.account = budget; }

        void price(String name) {
            if (fired || owner == null) return;
            // The target is first read by the optional catalog lookup. The
            // recipe input must still be indexed during actual compilation.
            if (mode.equals("early") && !name.equals("ore")) return;
            if ((mode.equals("early") || mode.equals("lookup")) != (owner.result() == null)) return;
            fired = true;
            if (mode.equals("plain")) return;
            if (mode.equals("cancel")) throw new CompletionException(new CancellationException("preference"));
            if (mode.equals("fatal")) throw new CompletionException(new Fatal());
            if (mode.equals("work")) account.charge(account.remainingWork() + 2);
            if (mode.equals("memory")) account.reserve(account.memoryLimitBytes() + 1);
            if (mode.equals("wrapped")) throw new CompletionException(new Fault());
            throw new Fault();
        }
    }
    private record Key(String name, Probe probe) {
        @Override public int hashCode() { probe.price(name); return name.hashCode(); }
    }
    private static void run(String mode) {
        var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20,
                () -> false, System::nanoTime);
        var probe = new Probe(mode, budget);
        var ore = new Key("ore", probe);
        var target = new Key("T", probe);
        var rule = new GraphRecipe<>("smelt", "smelt", List.of(new GraphRecipe.Slot<>(ore, 1)), Map.of(target, 1L));
        var compiler = new GraphCompiler<>(List.of(rule));
        try (var owner = new IntegerCountSearch<>(compiler, target, 1, Map.of(ore, 1L),
                Map.of(), Set.of(), Set.of(), false, true, budget, System.nanoTime())) {
            probe.owner = owner;
            Throwable issue = null;
            try { while (!owner.step()) {} }
            catch (RuntimeException | Fatal ex) { issue = PlanRetention.cause(ex); }
            var result = owner.result();

            if (!probe.fired) throw new AssertionError("missing injection site");
            if (mode.equals("lookup") && budget.cacheAccessWork() == 0)
                throw new AssertionError("missed optional catalog read");
            if (mode.equals("cancel") || mode.equals("fatal") || mode.equals("early")) {
                if (mode.equals("cancel") && issue instanceof CancellationException ||
                        mode.equals("fatal") && issue instanceof Fatal ||
                        mode.equals("early") && issue instanceof Fault && result == null) return;
                throw new AssertionError("signal or mandatory error lost", issue);
            }
            if (issue != null || owner.infeasible() || result == null || !result.status().executable() ||
                    result.status().plan() != PlanningStatus.Plan.FUNDED ||
                    !result.patternTimesExact().equals(Map.of("smelt", BigInteger.ONE)) ||
                    !result.initialExact().equals(Map.of(ore, BigInteger.ONE)))
                throw new AssertionError("pricing failure discarded a verified plan", issue);
            PlanVerifier.verify(result);
            PlanVerifier.verifyRuntimeInventory(result);
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("leak " + budget.reservedBytes());
        }
    }
    public static void main(String[] args) {
        if (args.length == 0) args = "plain cancel fatal lookup early work memory fault wrapped".split(" ");
        for (String mode : args) run(mode);
    }
}
