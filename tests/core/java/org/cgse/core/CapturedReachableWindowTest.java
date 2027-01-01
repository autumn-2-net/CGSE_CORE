// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.LongSupplier;
import static org.cgse.core.CapturedRecipe.*;

/** A completed forward proof must survive optional coverage enumeration. */
public final class CapturedReachableWindowTest {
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

    // This proposal is exercised independently of which frontier wins the
    // catalog race. It may publish to the caller only without a seed guard.
    private static void forward(Order order, boolean wide, boolean preserve) {
        var producers = new LinkedHashMap<String, List<Integer>>();
        for (int i = 0; i < order.entries().size(); i++)
            for (var output : order.entries().get(i).recipe().outputs())
                producers.computeIfAbsent(output.what(), k -> new ArrayList<>()).add(i);
        var account = budget(wide, false, new Clock());
        var channel = new PlanChannel<String>(order.amount());
        try (var witness = new CapturedReachableWitness<>(order.entries(), producers, "T", order.amount(), order.stock(),
                Set.of(), Map.of(), preserve, false, account)) {
            witness.publishTo(channel);
            while (!witness.step()) {}
            var plan = witness.result();
            if (plan == null || !plan.status().executable()) throw new AssertionError("No funded forward witness");
            PlanVerifier.verify(plan);
            var scope = witness.witnessCoverage(1, index -> BigInteger.ZERO);
            if (scope.complete() || scope.domains().size() != order.entries().size())
                throw new AssertionError("Incorrect forward scope " + scope);
            if (!wide && scope.domains().stream().noneMatch(d -> d.id().equals("P") &&
                    d.additional().contains(BigInteger.valueOf(CapturedRecipe.MAX_VARIANTS))))
                throw new AssertionError("Missing final candidate binding");
            var saved = channel.latest().plan();
            if (preserve ? saved != null : saved == null || !saved.status().executable())
                throw new AssertionError("Incorrect startup publication");
        }
        if (account.reservedBytes() != 0) throw new AssertionError("Forward storage retained");
    }

    private static PlanningBudget budget(boolean wide, boolean cut, Clock clock) {
        return new PlanningBudget(wide && cut ? 1 : 0, wide ? 28_000 : 4_000_000, 4_000_000,
                8192, 64L << 20, () -> false, clock);
    }

    private enum Stop { FINISH, CUT, CANCEL }

    // Interrupt the real request after publication without picking a solver
    // or invoking a private action. Replay the archived binding independently.
    private static void check(Order order, boolean wide, boolean preserve, Stop stop) {
        var clock = new Clock();
        var b = budget(wide, stop != Stop.FINISH, clock);
        var catalog = new CapturedCatalog<>(order.entries());
        try (var work = catalog.begin("T", order.amount(), order.stock(), preserve, false, b).conditionalPreviews(false)) {
            boolean done = false;
            while (!done && work.latest().plan() == null) done = work.step();
            var published = work.latest();
            var paid = published.plan();
            if (paid == null || !paid.status().executable() || published.receipt() == null || published.status().originalInfeasible())
                throw new AssertionError("No verified delivery " + b.diagnostics());
            PlanVerifier.verify(paid);
            CapturedCatalog.Result<String> answer;
            if (stop == Stop.FINISH) {
                while (!done) done = work.step();
                answer = work.result();
            } else {
                if (done) throw new AssertionError("No publication handoff");
                clock.fired = true;
                try {
                    if (wide) b.checkpoint();
                    else b.charge(b.remainingWork() + 1);
                    throw new AssertionError("Missing limit");
                } catch (PlanningBudget.Exhausted limit) {
                    if (limit.limit() != (wide ? PlanningStatus.Stop.TIMEOUT : PlanningStatus.Stop.SEARCH_LIMIT)) throw limit;
                    if (stop == Stop.CANCEL) b.cancel();
                    answer = work.limited(limit);
                }
                if (stop == Stop.CANCEL) throw new AssertionError("Cancellation ignored");
            }
            var plan = answer.plan();
            if (!plan.status().executable() || answer.coverage().complete() || plan.seedOptimality() != null ||
                    !plan.patternTimesExact().equals(paid.patternTimesExact()) || !plan.initialExact().equals(paid.initialExact()))
                throw new AssertionError("Changed a restricted delivery " + b.diagnostics());
            PlanVerifier.verify(plan);
            var replay = CapturedProof.verify(work.certificate(1_000_000, 16L << 20), 1_000_000, 16L << 20);
            if (replay.coverage() != CountProof.Verdict.VERIFIED || replay.execution() != CountProof.Verdict.VERIFIED)
                throw new AssertionError("Missing or wrong ordinal " + replay);
        } catch (CancellationException ex) {
            if (stop != Stop.CANCEL || !clock.fired) throw ex;
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Residual bytes " + b.reservedBytes());
        }
    }

    private static void run(Order order, boolean wide) {
        for (boolean preserve : List.of(false, true)) {
            forward(order, wide, preserve);
            for (var stop : Stop.values()) check(order, wide, preserve, stop);
        }
    }

    public static void main(String[] args) {
        run(outside(false), false);
        run(outside(true), false);
        run(wide(), true);
    }
}
