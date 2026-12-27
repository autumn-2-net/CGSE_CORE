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
        boolean fired;
        public long getAsLong() { return fired ? 1_000_001L : 1L; }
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

    // Select the production forward arm before terminal matching can solve
    // this same order. Stop at the verified child, before any parent guard
    // or coverage work. All physical choices and checks remain in the child.
    private static CapturedReachableWitness<?> forward(CapturedCatalog<String>.Work work) throws Exception {
        var symbolic = work.getClass().getDeclaredField("symbolic");
        var reachable = work.getClass().getDeclaredField("reachable");
        symbolic.setAccessible(true); reachable.setAccessible(true);
        for (int i = 0; i < 200_000; i++) {
            var child = (CapturedReachableWitness<?>) reachable.get(work);
            if (child != null) return child;
            var owner = symbolic.get(work);
            if (owner != null) {
                var start = owner.getClass().getDeclaredMethod("startForward");
                start.setAccessible(true); start.invoke(owner);
                continue;
            }
            if (work.step()) throw new AssertionError("completed without a forward trial");
        }
        throw new AssertionError("forward trial unavailable");
    }

    private static void check(String test) throws Exception {
        boolean wideOrder = test.startsWith("next");
        boolean cut = !test.endsWith("Control"), preserve = test.endsWith("Guard"), cancel = test.endsWith("Cancel");
        var order = wideOrder ? wide() : outside(test.startsWith("extra"));
        var catalog = new CapturedCatalog<>(order.entries());
        var clock = new Clock();
        var b = new PlanningBudget(wideOrder && cut ? 1 : 0, wideOrder ? 28_000 : 4_000_000, 4_000_000, 8192, 64L << 20, () -> false, clock);
        b.enableMetrics();
        try (var work = catalog.begin("T", order.amount(), order.stock(), preserve, false, b).conditionalPreviews(false)) {
            var child = forward(work);
            while (!child.step()) {}
            var paid = child.result();
            if (paid == null || !paid.feasible()) throw new AssertionError("no funded forward witness " + b.diagnostics());
            PlanVerifier.verify(paid);
            CapturedCatalog.Result<String> answer;
            if (cut) {
                clock.fired = true;
                try {
                    if (wideOrder) b.checkpoint();
                    else b.charge(b.remainingWork() + 1);
                    throw new AssertionError("missed handoff limit");
                } catch (PlanningBudget.Exhausted ex) {
                    if (ex.limit() != (wideOrder ? PlanningBudget.Limit.TIMEOUT : PlanningBudget.Limit.SEARCH_LIMIT)) throw ex;
                    if (cancel) b.cancel();
                    answer = work.limited(ex);
                }
            } else {
                while (!work.step()) {}
                answer = work.result();
            }
            if (cancel) throw new AssertionError("cancellation lost");
            System.out.println(test + " fired=" + clock.fired + " result=" + answer.plan().result() +
                    " work=" + b.nodes() + " scope=" + answer.coverage());
            if (!b.diagnostics().contains(VERIFIED)) throw new AssertionError("missing checkpoint: " + b.diagnostics());
            if (cut != clock.fired) throw new AssertionError("did not reach intended limit");
            if (preserve && clock.fired) {
                if (answer.plan().feasible()) throw new AssertionError("startup guard skipped");
                return;
            }
            if (!answer.plan().feasible() || answer.coverage().complete())
                throw new AssertionError("lost verified restricted witness: " + b.diagnostics());
            if (!answer.plan().patternTimesExact().equals(paid.patternTimesExact()) ||
                    !answer.plan().initialExact().equals(paid.initialExact()) || answer.plan().seedOptimality() != null)
                throw new AssertionError("restricted witness changed during transfer");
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
    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = new String[]{"base", "extra", "next", "baseControl", "extraControl", "nextControl",
                "baseGuard", "extraGuard", "nextGuard", "baseCancel", "extraCancel", "nextCancel"};
        for (String test : args) check(test);
    }
}
