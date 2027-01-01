// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.LongSupplier;

/** End the request at a real post-validation event. Do not inject any search state. */
public final class CapturedVerifiedRetentionTest {
    private static final class Clock implements LongSupplier {
        PlanningBudget budget;
        final String event;
        boolean fired;
        Clock(String event) { this.event = event; }
        @Override public long getAsLong() {
            if (!fired && budget != null && event != null && budget.diagnostics().contains(event)) fired = true;
            return fired ? 1_000_001L : 1L;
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
        // The two-state-rule fixture is solved by physical boundary expansion.
        // Its first "candidate_reachable" is a proposal for this parent.
        var clock = new Clock("verified; states=");
        var b = account(clock);
        var answer = catalog.plan("product", 7, stock, preserve, false, b);
        var plan = answer.plan();
        System.out.println("preserve=" + preserve + " fired=" + clock.fired +
                " result=" + plan.status() + " retained=" + catalog.producerIndexMetrics().estimatedBytes());
        if (b.reservedBytes() != 0 || answer.coverage().complete()) throw new AssertionError("state workspace or scope");
        if (!b.diagnostics().contains(clock.event)) throw new AssertionError("no verified state candidate: " + b.diagnostics());
        if (preserve && clock.fired) {
            if (plan.status().executable() || !plan.missingExact().isEmpty()) throw new AssertionError("skipped original network startup guard");
        } else {
            if (!plan.status().executable()) throw new AssertionError("lost a verified plan to optional retention: " + b.diagnostics());
            PlanVerifier.verify(plan);
        }
    }

    private record Worn() implements StateFamily<String> {
        public String id() { return "finite-tool"; }
        public boolean accepts(String key) { return key.startsWith("tool:"); }
        public long capacity(String key) { return accepts(key) ? Long.parseLong(key.substring(5)) : 0; }
        public String nominalAfterOne(String key) { return capacity(key) <= 1 ? null : "tool:" + (capacity(key) - 1); }
    }

    private static void refill(boolean cancel, boolean preserve, boolean cut) {
        var ring = entry("ring", List.of(ordinary("raw", 2), tool("tool:3", new Worn())), "ring");
        var bundle = entry("bundle", List.of(ordinary("ring", 3), ordinary("other", 4)), "book");
        var stock = Map.of("raw", 4L, "other", 3L, "tool:3", 1L);
        var catalog = new CapturedCatalog<>(List.of(ring, bundle));
        var b = account(new Clock(null));
        try (var work = catalog.begin("book", 1, stock, preserve, true, b).conditionalPreviews(true)) {
            boolean reached = false;
            while (!work.step()) {
                if (b.diagnostics().contains("state_refill_verified;")) {
                    reached = true;
                    if (cut) break;
                }
            }
            if (cut && !reached) throw new AssertionError("recovery cut not reached: " + b.diagnostics());
            if (cancel) b.cancel();
            var answer = cut ? work.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT)) : work.result();
            if (cancel) throw new AssertionError("request cancellation suppressed");
            var plan = answer.plan();
            System.out.println("preserve=" + preserve + " cut=" + cut + " result=" + plan.status() +
                    " missing=" + plan.missingExact());
            if (answer.coverage().complete() || plan.status().executable()) throw new AssertionError("conditional scope");
            if (preserve && cut) {
                if (!plan.missingExact().isEmpty()) throw new AssertionError("unverified startup bill escaped");
                return;
            }
            // Three independent tool uses come from one three-use tool.
            // The plan needs six raw and four other. Stock owns four and three.
            var expected = Map.of("raw", BigInteger.TWO, "other", BigInteger.ONE);
            if (!plan.status().conditionalPreview() || !plan.missingExact().equals(expected))
                throw new AssertionError("verified physical refill displaced by the old bill: " + b.diagnostics());
            PlanVerifier.verify(plan.fundedForVerification());
            if (!plan.netProductionVerified() || plan.seedOptimality() != null || plan.refillOptimality() != null)
                throw new AssertionError("Physical net receipt lost or broader claims retained");
            // A cut before comparison can still show the previously checked
            // finite word. Its three distinct tools cost two extra entities.
            if (!plan.alternatives().isEmpty() && (!cut || plan.alternativesCompared() ||
                    plan.alternatives().size() != 1)) throw new AssertionError("Superseded tool bill survived pruning");
            for (var previous : plan.alternatives()) {
                if (!previous.status().conditionalPreview() || previous.seedOptimality() != null ||
                        previous.refillOptimality() != null || !previous.alternatives().isEmpty() ||
                        !previous.missingExact().equals(Map.of("raw", BigInteger.TWO, "other", BigInteger.ONE,
                                "tool:3", BigInteger.TWO))) throw new AssertionError("Invalid predecessor");
                PlanVerifier.verify(previous.fundedForVerification());
                PlanVerifier.verifyRuntimeInventory(previous.fundedForVerification());
            }
        } catch (CancellationException cancelled) {
            if (!cancel) throw cancelled;
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("residual state memory " + b.reservedBytes());
        }
    }

    private static long counts(boolean warm, boolean wide) {
        var rows = new ArrayList<CapturedCatalog.Entry<String>>();
        rows.add(entry("p", List.of(ordinary("r",1)), "t"));
        if (wide) for (int n=0;n<160;n++) rows.add(entry("unused"+n,List.of(ordinary("r",1)),"unused"+n));
        var batch = new PlanStep.Batch("p",1);
        var pattern = new GraphRecipe<>("p","p",List.of(new GraphRecipe.Slot<>("r",1)), Map.of("t",1L));
        var preview = new GraphPlan<>("t",1,false,batch,Map.of("p",pattern),Map.of("r",1L),Map.of(),
                Map.of("r",1L),PlanningStatus.unresolved(PlanningStatus.Model.INCOMPLETE),0,0);
        PlanVerifier.verify(preview.fundedForVerification());
        if (warm) preview.patternTimesExact();
        var b = account(new Clock(null));
        try (var recovery = new CapturedRefillRecovery<>(new CapturedCatalog<>(rows),rows,preview,Map.of(),Set.of(),
                Map.of(),true,CatalystPolicy.MINIMAL,b)) {
            recovery.step();
            long retained = b.reservedBytes();
            if (warm && wide && b.reservedBytes() == 0)
                throw new AssertionError("uncounted support workspace");
            while (!recovery.step()) {}
            if (recovery.result()!=null) throw new AssertionError("no state family available");
            return retained;
        } finally {
            if (b.reservedBytes()!=0) throw new AssertionError("leaked workspace");
        }
    }

    public static void main(String[] args) {
        if (args.length == 0) args = new String[]{"cache", "retentionGuard", "bill", "billControl", "billGuard",
                "cancel", "narrowCounts", "wideCounts"};
        for (String test : args) switch (test) {
            case "cache" -> retention(false);
            case "retentionGuard" -> retention(true);
            case "bill" -> refill(false, false, true);
            case "billControl" -> refill(false, false, false);
            case "billGuard" -> refill(false, true, true);
            case "cancel" -> refill(true, false, true);
            case "narrowCounts", "wideCounts" -> {
                boolean wide = test.equals("wideCounts");
                if (counts(true, wide) >= counts(false, wide))
                    throw new AssertionError("Already-paid counts did not save traversal storage");
            }
            default -> throw new IllegalArgumentException(test);
        }
    }
}
