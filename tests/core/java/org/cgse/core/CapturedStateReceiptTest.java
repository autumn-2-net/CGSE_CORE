// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.LongSupplier;

/** End the request at a real post-validation event. Do not inject any search state. */
public final class CapturedStateReceiptTest {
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

    private static PlanningBudget account(Clock clock, boolean next) {
        var b = new PlanningBudget(clock.event == null ? 0 : 1, 4_000_000, 4_000_000, 8192, 64L << 20,
                () -> false, clock, next);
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

    private record Worn() implements StateFamily<String> {
        public String id() { return "finite-tool"; }
        public boolean accepts(String key) { return key.startsWith("tool:"); }
        public long capacity(String key) { return accepts(key) ? Long.parseLong(key.substring(5)) : 0; }
        public String nominalAfterOne(String key) { return capacity(key) <= 1 ? null : "tool:" + (capacity(key) - 1); }
    }

    private static void refill(boolean next, boolean cancel, boolean preserve, boolean cut) {
        var ring = entry("ring", List.of(ordinary("raw", 2), tool("tool:3", new Worn())), "ring");
        var bundle = entry("bundle", List.of(ordinary("ring", 3), ordinary("other", 4)), "book");
        var stock = Map.of("raw", 4L, "other", 3L, "tool:3", 1L);
        var catalog = new CapturedCatalog<>(List.of(ring, bundle));
        var b = account(new Clock(null), next);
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
            var answer = cut ? work.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT)) : work.result();
            if (cancel) throw new AssertionError("request cancellation suppressed");
            var plan = answer.plan();
            System.out.println("next=" + next + " preserve=" + preserve + " cut=" + cut + " result=" + plan.result() +
                    " missing=" + plan.missingExact());
            if (answer.coverage().complete() || plan.feasible()) throw new AssertionError("conditional scope");
            if (preserve && cut) {
                if (!plan.missingExact().isEmpty()) throw new AssertionError("unverified startup bill escaped");
                return;
            }
            // Three independent tool uses come from one three-use tool.
            // The plan needs six raw and four other. Stock owns four and three.
            var expected = Map.of("raw", BigInteger.TWO, "other", BigInteger.ONE);
            if (!plan.conditionalPreview() || !plan.missingExact().equals(expected))
                throw new AssertionError("verified physical refill displaced by the old bill: " + b.diagnostics());
            PlanVerifier.verify(plan.fundedForVerification());
            System.out.println("production=" + plan.netProductionVerified() + " hasCounts=" + (plan.knownPatternTimes()!=null));
            if (!plan.netProductionVerified() || plan.seedOptimality()!=null || !plan.alternatives().isEmpty())
                throw new AssertionError("physical net receipt lost or broader claims retained");
        } catch (CancellationException cancelled) {
            if (!cancel) throw cancelled;
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("residual state memory " + b.reservedBytes());
        }
    }

    private static void counts(boolean warm, boolean wide) {
        var rows = new ArrayList<CapturedCatalog.Entry<String>>();
        rows.add(entry("p", List.of(ordinary("r",1)), "t"));
        if (wide) for (int n=0;n<160;n++) rows.add(entry("unused"+n,List.of(ordinary("r",1)),"unused"+n));
        var batch = new PlanStep.Batch("p",1);
        var pattern = new GraphRecipe<>("p","p",List.of(new GraphRecipe.Slot<>("r",1)), Map.of("t",1L));
        var preview = new GraphPlan<>("t",1,false,batch,Map.of("p",pattern),Map.of("r",1L),Map.of(),
                Map.of("r",1L),GraphPlan.Result.INCOMPLETE_MODEL,0,0);
        PlanVerifier.verify(preview.fundedForVerification());
        if (warm) preview.patternTimesExact();
        var b = account(new Clock(null), true);
        try (var recovery = new CapturedRefillRecovery<>(new CapturedCatalog<>(rows),rows,preview,Map.of(),Set.of(),
                Map.of(),true,CatalystPolicy.MINIMAL,b)) {
            recovery.step();
            System.out.println("warm=" + warm + " wide=" + wide + " bytes=" + b.reservedBytes());
            if (warm ? b.reservedBytes() >= 8192 : b.reservedBytes() < 8192)
                throw new AssertionError("already paid count traversal or skipped cold accounting");
            if (warm && wide && b.reservedBytes() == 0)
                throw new AssertionError("uncounted support workspace");
            while (!recovery.step()) {}
            if (recovery.result()!=null) throw new AssertionError("no state family available");
        } finally {
            if (b.reservedBytes()!=0) throw new AssertionError("leaked workspace");
        }
    }

    public static void main(String[] args) {
        if (args.length == 0) args = new String[]{"bill","billNext","billControl","billNextControl","billGuard",
                "cancel","warm","cold","warmWide","coldWide"};
        for (String test : args) switch (test) {
            case "warm","cold","warmWide","coldWide" -> counts(test.startsWith("warm"),test.endsWith("Wide"));
            case "bill" -> refill(false, false, false, true);
            case "billNext" -> refill(true, false, false, true);
            case "billControl" -> refill(false, false, false, false);
            case "billNextControl" -> refill(true, false, false, false);
            case "billGuard" -> refill(true, false, true, true);
            case "cancel" -> refill(true, true, false, true);
            default -> throw new IllegalArgumentException(test);
        }
    }
}
