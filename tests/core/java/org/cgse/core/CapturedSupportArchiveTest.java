// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.function.LongSupplier;

import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CountProof.Verdict.VERIFIED;

/** A support and a count proposal can both be paid before the support search finishes. */
public final class CapturedSupportArchiveTest {
    private static final long WORK = 500_000, MEMORY = 64L << 20;
    private static final Map<String, Long> STOCK = Map.of("B", 8L, "C", 3L, "D", 1L, "E", 3L);
    // Nine B-to-A batches plus three D firings, or three C-to-A batches plus three E firings.
    // Buying fewer units of C on the first route costs more B and D.
    private static final Map<String, Long> FIRST = Map.of("B", 25L, "C", 6L, "D", 2L);
    private static final Map<String, Long> SECOND = Map.of("C", 12L);

    private static Input<String> slot(int n, String... keys) {
        return new Input<>(1, Arrays.stream(keys).map(k ->
                new Candidate<>(new Amount<>(k, n), null, false)).toList(), InputMode.INDIVISIBLE);
    }

    @SafeVarargs private static CapturedCatalog.Entry<String> rule(String id, String output, int n, Input<String>... inputs) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(List.of(inputs),
                List.of(new Amount<>(output, n)), false, false));
    }

    private static CapturedCatalog<String> catalog(boolean complete) {
        return new CapturedCatalog<>(List.of(
                rule("g", "P", 1, slot(3, "A"), slot(2, "B"), slot(3, "C"), slot(1, "D", "E")),
                rule("b", "A", 1, slot(3, "B")),
                rule("c", "A", 3, slot(2, "C"))), complete);
    }

    private enum Exit { COMPLETE, HANDOFF, DEADLINE, FAULT, CANCEL, SEARCH, COMPILE }
    private record Cut(long search, long compile) {}

    private static void check(boolean valid, Object reason) {
        if (!valid) throw new AssertionError(reason);
    }

    private static void verify(GraphPlan<String> plan) {
        var options = new ArrayList<>(plan.alternatives());
        options.add(plan);
        var bills = new HashSet<Map<String, Long>>();
        for (var option : options) {
            var priced = new LinkedHashMap<String, BigInteger>();
            option.initialExact().forEach((key, value) -> {
                var gap = value.subtract(BigInteger.valueOf(STOCK.getOrDefault(key, 0L)));
                if (gap.signum() > 0) priced.put(key, gap);
            });
            check(!option.status().executable() && priced.equals(option.missingExact()) && !priced.containsKey("P"), priced);
            PlanVerifier.verifyRuntimeInventory(option.fundedForVerification());
            bills.add(option.missing());
        }
        check(bills.contains(FIRST) && bills.contains(SECOND), "lost a checked alternative " + bills);
    }

    private static Cut run(boolean complete, boolean preserve, Exit exit, Cut cap) {
        class Clock implements LongSupplier {
            boolean armed, fired;
            public long getAsLong() {
                if (armed && !fired) {
                    fired = true;
                    if (exit == Exit.FAULT) throw new CompletionException(new IllegalStateException("after publication"));
                }
                return fired ? 1_000_001 : 1;
            }
        }
        var clock = new Clock();
        var b = new PlanningBudget(1, exit == Exit.SEARCH ? cap.search() : WORK,
                exit == Exit.COMPILE ? cap.compile() : WORK, 0, MEMORY, () -> false, clock);
        Cut second = null;
        boolean first = false;
        try (var work = catalog(complete).begin("P", 3, STOCK, preserve, true, b).conditionalPreviews(true)) {
            var anchor = work.proofTarget(WORK, MEMORY);
            for (;;) {
                boolean done;
                try { done = work.step(); }
                catch (PlanningBudget.Exhausted exhausted) {
                    work.limited(exhausted);
                    done = true;
                }
                var live = work.latest();
                var plan = live.plan();
                if (plan != null && FIRST.equals(plan.missing())) first = true;
                if (second == null && plan != null && SECOND.equals(plan.missing())) {
                    check(first && !done, "missing the two live proposals");
                    second = new Cut(b.searchWork(), b.compilationWork());
                    if (exit == Exit.HANDOFF) {
                        work.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.MEMORY_LIMIT));
                        break;
                    }
                    if (exit == Exit.CANCEL) b.cancel();
                    clock.armed = exit == Exit.DEADLINE || exit == Exit.FAULT;
                }
                if (second != null && exit == Exit.COMPLETE) {
                    verify(plan);
                    if (live.status().originalInfeasible() && live.receipt().claims().contains(CapturedProof.Claim.REFILL_TYPES))
                        check(!plan.status().conditionalPreview(), "a checked bound became conditional");
                }
                if (done) break;
            }
            check(second != null && exit != Exit.CANCEL, exit);
            check(clock.fired == clock.armed, "missed injected exit");
            if (exit == Exit.SEARCH || exit == Exit.COMPILE)
                check(b.lastObservedLimit() == PlanningStatus.Stop.SEARCH_LIMIT, "missed work cutoff");
            if (exit == Exit.HANDOFF || exit == Exit.DEADLINE || exit == Exit.FAULT)
                check(b.searchWork() == second.search() && b.compilationWork() == second.compile(), "post-cut work");
            if (exit == Exit.SEARCH) check(b.remainingWork() == 0, "unused search budget");
            if (exit == Exit.COMPILE) check(b.remainingCompilationWork() == 0, "unused compilation budget");
            var result = work.result();
            check(result.plan() == work.latest().plan(), "terminal publication disagrees with result");
            verify(result.plan());
            CapturedSupplyOptionsTest.verifyArchive(result, STOCK, 2);
            var replay = CapturedProof.verifyAgainst(work.certificate(WORK, MEMORY), anchor, WORK, MEMORY);
            check(replay.anchored() && replay.coverage() == VERIFIED && replay.conditional() == VERIFIED &&
                    replay.evidence() == VERIFIED, replay);
            boolean proved = complete && exit == Exit.COMPLETE;
            check(work.latest().status().originalInfeasible() == proved && work.originalProofComplete() == proved &&
                    replay.checked().contains(CapturedProof.Claim.ORIGINAL_INFEASIBLE) == proved, replay);
            System.out.println(complete + " preserve=" + preserve + " " + exit + " second=" + second +
                    " final=" + b.searchWork() + "/" + b.compilationWork() + " claims=" + replay.checked());
        } catch (CancellationException cancelled) {
            if (exit != Exit.CANCEL || second == null) throw cancelled;
        } finally {
            check(b.reservedBytes() == 0, "unreleased support archive");
        }
        return second;
    }

    public static void main(String[] args) {
        for (boolean complete : List.of(true, false)) for (boolean preserve : List.of(false, true)) {
            var limits = run(complete, preserve, Exit.HANDOFF, null);
            for (var exit : Exit.values()) if (exit != Exit.HANDOFF) run(complete, preserve, exit, limits);
        }
    }
}
