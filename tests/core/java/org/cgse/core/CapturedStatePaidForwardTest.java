// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.LongSupplier;

/** End the request at a real post-validation event. Do not inject any search state. */
public final class CapturedStatePaidForwardTest {
    private static String mode;
    private static final class Clock implements LongSupplier {
        PlanningBudget budget;
        final String event;
        boolean fired;
        Clock(String event) { this.event = event; }
        @Override public long getAsLong() {
            if (!fired && budget != null && event != null) {
                String text=budget.diagnostics();
                int opened=text.lastIndexOf("expand_boundary;");
                if (opened>=0 && (mode.equals("early") || text.lastIndexOf(event)>opened)) {
                    fired=true;
                    if (mode.equals("cancel")) throw new CancellationException("state-paid-cancel");
                }
            }
            return fired && !mode.equals("whole") && !mode.equals("forceControl") ? 1_000_001L : 1L;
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
        var stock = Map.of("tool:0", 1L, "raw", 7L);
        var control = catalog.plan("product", 7, stock, false, false, account(new Clock(null)));
        if (!control.plan().status().executable()) throw new AssertionError("positive state control failed");
        PlanVerifier.verify(control.plan());
        var clock = new Clock("verified_execution; variants=");
        var b = account(clock);
        var answer = catalog.plan("product", 7, stock, preserve, mode.startsWith("force"), b);
        if (mode.equals("cancel")) throw new AssertionError("lost cancellation");
        System.out.println(mode+" work="+b.nodes()+" observed="+clock.fired+" answer="+answer.plan().status()+" "+b.diagnostics());
        var plan = answer.plan();
        System.out.println("preserve=" + preserve + " fired=" + clock.fired +
                " result=" + plan.status() + " retained=" + catalog.producerIndexMetrics().estimatedBytes());
        if (b.reservedBytes() != 0 || answer.coverage().complete()) throw new AssertionError("state workspace or scope");
        if (!clock.fired || !mode.equals("early") && !b.diagnostics().contains(clock.event)) throw new AssertionError("no verified state candidate: " + b.diagnostics());
        if (preserve || mode.equals("early")) {
            if (plan.status().executable() || !plan.missingExact().isEmpty()) throw new AssertionError("skipped original network startup guard");
        } else {
            if (!plan.status().executable()) throw new AssertionError("lost a verified plan to optional retention: " + b.diagnostics());
            if (plan.amount()!=7 || !plan.target().equals("product")) throw new AssertionError("foreign order");
            for (var e:plan.initialExact().entrySet())
                if (e.getValue().compareTo(BigInteger.valueOf(stock.getOrDefault(e.getKey(),0L)))>0)
                    throw new AssertionError("borrowed stock "+e);
            PlanVerifier.verify(plan);
        }
    }

    public static void main(String[] args) {
        if (args.length == 0) args = ("whole cut force forceControl guard " +
                "early cancel").split(" ");
        for (String id : args) {
            mode = id;
            try { retention(mode.equals("guard")); }
            catch (CancellationException stop) {
                if (!mode.equals("cancel") || !"state-paid-cancel".equals(stop.getMessage())) throw stop;
            }
        }
    }
}
