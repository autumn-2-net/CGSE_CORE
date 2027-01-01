// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.LongSupplier;

/** End the request at a real post-validation event. Do not inject any search state. */
public final class CapturedHintExceptionTest {
    private static String mode;
    private static final class Clock implements LongSupplier {
        PlanningBudget budget;
        PlanningSnapshot.Source<String> owner;
        final String event;
        boolean fired, startup;
        Clock(String event) { this.event = event; }
        @Override public long getAsLong() {
            if (fired) return mode.equals("guard") || mode.equals("deadline") ? 1_000_001L : 1L;
            if (budget == null || event == null || !budget.diagnostics().contains(event)) return 1L;
            var posted = owner == null ? null : owner.latest().plan();
            boolean cache = posted != null && posted.status().executable() && budget.phase() == PlanningBudget.Phase.COMPLETE;
            if (!cache) startup = true;
            if (mode.equals("guard") && startup) {
                fired = true;
                return 1_000_001L;
            }
            if (cache) {
                if (mode.equals("preserve") && !startup || mode.equals("guard") || mode.equals("reject"))
                    throw new AssertionError("cache preceded the original network guard");
                fired=true;
                switch (mode) {
                    case "control" -> { return 1L; }
                    case "memory", "preserve", "wrappedMemory" -> {
                        try {
                            budget.reserve(1 + budget.availableBytes());
                            throw new AssertionError("Expected an actual failed reservation");
                        } catch (PlanningBudget.Exhausted limit) {
                            if (limit.limit() != PlanningStatus.Stop.MEMORY_LIMIT) throw limit;
                            if (mode.equals("wrappedMemory")) throw new java.util.concurrent.CompletionException(limit);
                            throw limit;
                        }
                    }
                    case "search" -> { budget.charge(budget.remainingWork() + 1); throw new AssertionError("Expected a work limit"); }
                    case "deadline" -> { return 1_000_001L; }
                    case "cancel" -> throw new java.util.concurrent.CompletionException(new CancellationException("hint-cancel"));
                    case "fatal" -> throw new java.util.concurrent.CompletionException(new AssertionError("hint-fatal"));
                    case "wrapped" -> throw new java.util.concurrent.CompletionException(new IllegalStateException("hint-wrapped"));
                    default -> throw new IllegalStateException("hint-"+mode);
                }
            }
            return fired && (mode.equals("guard") || mode.equals("deadline")) ? 1_000_001L : 1L;
        }
    }

    private static PlanningBudget account(Clock clock) {
        var b = new PlanningBudget(clock.event == null ? 0 : 1, 4_000_000, 4_000_000, 8192, 64L << 20,
                () -> false, clock);
        clock.budget = b;
        return b;
    }

    private static CapturedRecipe.Input<String> ordinary(String key, long amount) {
        return new CapturedRecipe.Input<>(amount, List.of(new CapturedRecipe.Candidate<>(
                new CapturedRecipe.Amount<>(key, 1), null, false)));
    }

    private static CapturedRecipe.Input<String> tool(String key, StateFamily<String> family) {
        return new CapturedRecipe.Input<>(1, List.of(new CapturedRecipe.Candidate<>(
                new CapturedRecipe.Amount<>(key, 1), family.nominalAfterOne(key), false, false, family)),
                CapturedRecipe.InputMode.INDIVISIBLE);
    }

    private static CapturedCatalog.Entry<String> entry(String id, List<CapturedRecipe.Input<String>> inputs, String output) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs,
                List.of(new CapturedRecipe.Amount<>(output, 1)), false, false));
    }

    private record Parity(boolean even) implements StateFamily<String> {
        public String id() { return even ? "even" : "odd"; }
        public boolean accepts(String key) { return key.startsWith("tool:") && (Integer.parseInt(key.substring(5)) % 2 == 0) == even; }
        public long capacity(String key) { return accepts(key) ? 1 : 0; }
        public String nominalAfterOne(String key) { return "tool:" + ((Integer.parseInt(key.substring(5)) + 1) % 4); }
    }

    private static void retention(boolean preserve) {
        var entries = new ArrayList<>(List.of(
                entry("even", List.of(tool("tool:0", new Parity(true)), ordinary("raw", 1)), "part"),
                entry("odd", List.of(tool("tool:3", new Parity(false)), ordinary("part", 1)), "product")));
        for (int i = 0; i < 128; i++)
            entries.add(entry("noise:" + i, List.of(ordinary("noise-input:" + i, 1)), "noise-output:" + i));
        var catalog = new CapturedCatalog<>(entries);
        // Seven pairs do not return tool:0 and cannot qualify for retention
        // under preservation. Eight return it and must survive a cache failure.
        int amount = mode.equals("preserve") ? 8 : 7;
        var stock = Map.of("tool:0", 1L, "raw", (long) amount);
        var control = catalog.plan("product", amount, stock, false, false, account(new Clock(null)));
        if (!control.plan().status().executable()) throw new AssertionError("positive state control failed");
        PlanVerifier.verify(control.plan());
        PlanVerifier.verifyRuntimeInventory(control.plan());
        // A verified inner proposal is still subject to startup checks.
        // Only a certificate on this owner's public stream authorizes
        // post-publication cache writes, even if a child reached COMPLETE.
        var prior = catalog.stateSourceMetrics();
        var clock = new Clock("verified; states=");
        var b = account(clock);
        var work = catalog.begin("product", amount, stock, preserve, false, b);
        clock.owner = work.updates();
        var answer = PlanRetention.solve(work, b);
        if (mode.equals("reject")) {
            if (!clock.startup || clock.fired || answer.plan().status().executable() || !answer.plan().missingExact().isEmpty() ||
                    b.reservedBytes() != 0 || catalog.stateSourceMetrics().sources() != prior.sources())
                throw new AssertionError("Unverified state was used as cache evidence");
            return;
        }
        if (!clock.fired) throw new AssertionError("no hint callback "+answer.plan().status()+" "+clock.startup+" "+b.diagnostics());
        var plan = answer.plan();
        if (b.reservedBytes() != 0 || answer.coverage().complete()) throw new AssertionError("state workspace or scope");
        if (!b.diagnostics().contains(clock.event)) throw new AssertionError("no verified state candidate: " + b.diagnostics());
        if (mode.equals("guard")) {
            if (plan.status().executable() || !plan.missingExact().isEmpty()) throw new AssertionError("skipped original network startup guard");
        } else {
            if (!plan.status().executable()) throw new AssertionError("lost a verified plan to optional retention: " + b.diagnostics());
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
            if (!plan.target().equals("product") || plan.amount()!=amount ||
                    !plan.initialExact().equals(control.plan().initialExact()))
                throw new AssertionError("Changed paid word during cache stop");
        }
    }

    public static void main(String[] args) {
        if (args.length == 0) args = "control clock wrapped memory search wrappedMemory guard deadline cancel fatal preserve reject".split(" ");
        for (String id : args) {
            mode = id;
            try {
                retention(mode.equals("guard") || mode.equals("preserve") || mode.equals("reject"));
                if (mode.equals("cancel") || mode.equals("fatal")) throw new AssertionError("suppressed "+mode);
            } catch (RuntimeException | AssertionError fault) {
                Throwable cause=fault;
                while (cause instanceof java.util.concurrent.CompletionException && cause.getCause()!=null) cause=cause.getCause();
                if (mode.equals("cancel") && cause instanceof CancellationException && "hint-cancel".equals(cause.getMessage())) continue;
                if (mode.equals("fatal") && cause instanceof AssertionError && "hint-fatal".equals(cause.getMessage())) continue;
                throw fault;
            }
        }
    }
}
