// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.LongSupplier;
import static org.cgse.core.CapturedRecipe.*;

/** A completed forward proof must survive optional coverage enumeration. */
public final class CapturedReachableWindowTest {
    private static final String VERIFIED = "verified_execution; variants=";
    private static final class Clock implements LongSupplier {
        PlanningBudget budget;
        boolean fired;
        public long getAsLong() {
            if (!fired && budget != null && budget.searchWork() > 0 && budget.diagnostics().contains(VERIFIED)) fired = true;
            return fired ? 1_000_001L : 1L;
        }
    }

    private record Order(List<CapturedCatalog.Entry<String>> entries, Map<String,Long> stock, int amount) {}
    private static Candidate<String> item(String key) { return new Candidate<>(new Amount<>(key, 1), null, false); }
    private static Input<String> slot(String... keys) {
        return new Input<>(1, Arrays.stream(keys).map(CapturedReachableWindowTest::item).toList(), InputMode.INDIVISIBLE);
    }
    private static CapturedCatalog.Entry<String> recipe(String id, List<Input<String>> inputs, String... outputs) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs,
                Arrays.stream(outputs).map(o -> new Amount<>(o, 1)).toList(), false, false));
    }

    private static Order outside(boolean extra) {
        var candidates = new ArrayList<Candidate<String>>();
        for (int i = 0; i < CapturedRecipe.MAX_VARIANTS; i++) candidates.add(item("missing:" + i));
        candidates.add(item("last"));
        var p = recipe("P", List.of(new Input<>(1, candidates, InputMode.INDIVISIBLE)), "T");
        if (!extra) return new Order(List.of(p), Map.of("last", 1L), 1);
        return new Order(List.of(p, recipe("supply", List.of(slot("raw")), "last")), Map.of("raw", 1L), 1);
    }

    private static Order wide() {
        var candidates = new ArrayList<Candidate<String>>();
        var stock = new LinkedHashMap<String,Long>();
        for (int i = 0; i < 1536; i++) {
            String key = "funded:" + i;
            candidates.add(item(key));
            stock.put(key, 1L);
        }
        var p = recipe("P", List.of(new Input<>(1, candidates, InputMode.INDIVISIBLE)), "T", "U");
        return new Order(List.of(p), stock, 1);
    }

    private static void check(String test) {
        boolean next = test.startsWith("next");
        boolean cut = !test.endsWith("Control"), preserve = test.endsWith("Guard"), cancel = test.endsWith("Cancel");
        var order = next ? wide() : outside(test.startsWith("extra"));
        var catalog = new CapturedCatalog<>(order.entries());
        var clock = new Clock();
        var b = new PlanningBudget(next && cut ? 1 : 0, next ? 28_000 : 4_000_000, 4_000_000, 8192, 64L << 20, () -> false, clock, next);
        clock.budget = b;
        try (var work = catalog.begin("T", order.amount(), order.stock(), preserve, false, b).conditionalPreviews(false)) {
            CapturedCatalog.Result<String> answer;
            try {
                boolean done = false;
                while (!(done = work.step())) {
                    if (!next && cut && b.diagnostics().contains(VERIFIED)) {
                        clock.fired = true;
                        if (cancel) b.cancel();
                        break;
                    }
                }
                answer = done ? work.result() : work.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT));
            } catch (PlanningBudget.Exhausted ex) {
                if (!clock.fired || ex.limit() != PlanningBudget.Limit.TIMEOUT) throw ex;
                if (cancel) b.cancel();
                answer = work.limited(ex);
            }
            if (cancel) throw new AssertionError("cancellation lost");
            System.out.println(test + " fired=" + clock.fired + " result=" + answer.plan().result() +
                    " work=" + b.nodes() + " scope=" + answer.coverage());
            if (!b.diagnostics().contains(VERIFIED)) throw new AssertionError("missing checkpoint: " + b.diagnostics());
            if (cut && !clock.fired && !answer.plan().feasible()) throw new AssertionError("did not reach intended limit");
            if (preserve && clock.fired) {
                if (answer.plan().feasible()) throw new AssertionError("startup guard skipped");
                return;
            }
            if (!answer.plan().feasible() || answer.coverage().complete())
                throw new AssertionError("lost verified restricted witness: " + b.diagnostics());
            PlanVerifier.verify(answer.plan());
            var replay = CapturedProof.verify(work.certificate(1_000_000, 16L << 20), 1_000_000, 16L << 20);
            if (replay.coverage() != CountProof.Verdict.VERIFIED || replay.execution() != CountProof.Verdict.VERIFIED)
                throw new AssertionError("missing or wrong ordinal: " + replay);
        } catch (CancellationException ex) {
            if (!cancel || !clock.fired) throw ex;
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("residual bytes: " + b.reservedBytes());
        }
    }
    public static void main(String[] args) {
        if (args.length == 0) args = new String[]{"base", "extra", "next"};
        for (String test : args) check(test);
    }
}
