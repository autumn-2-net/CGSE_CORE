// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CountProof.Verdict.VERIFIED;

/** A paid A invoice competes with B already in stock. No proof strategy
 * can legitimately exclude the original inventory. */
public final class CapturedProofServicesTest {
    private static final long WORK = 1_000_000, BYTES = 16L << 20;
    private static final Set<String> SERVICES = Set.of("capture.word_price", "capture.projection",
            "capture.price_lp", "capture.envelope");

    private record Example(Target order, Certificate paid) {}

    private static Example order(int units) {
        var a = new Candidate<>(new Amount<>(1, units), null, false);
        var b = new Candidate<>(new Amount<>(2, 2), null, false);
        var slot = new Input<>(1, List.of(a, b), InputMode.INDIVISIBLE);
        var pattern = new Pattern("p", "p", List.of(slot), List.of(new Amount<>(0, 1)), true, true);
        var target = new Target(new Snapshot(3, List.of(pattern), true),
                new Request(0, 1, Map.of(2, 2L), Set.of(), Map.of(), false, true), GraphMode.FULL);
        var recipe = new GraphRecipe<>("p#0", "p", List.of(new GraphRecipe.Slot<>(1, units, 0)), Map.of(0, 1L));
        var payment = Map.of(1, valueOf(units));
        var word = new Witness(Map.of("p#0", recipe), List.of(new Instruction(Kind.BATCH, "p#0", List.of(), 1)),
                payment, Map.of());
        var domain = new CapturedCatalog.DomainCoverage("p", ONE, TWO, List.of(), true);
        return new Example(target, new Certificate(target.snapshot(), target.request(),
                new CapturedCatalog.Coverage(1, List.of(domain), false), null,
                new Evidence(GraphMode.FULL, word, payment, Set.of(), List.of())));
    }

    private static void check(boolean pass, Object detail) {
        if (!pass) throw new AssertionError(detail);
    }

    private static void retained(Example input, CapturedProofWork work, PlanningBudget b) {
        check(b.reservedBytes() == 0, b.reservedBytes());
        var result = work.latest();
        check(result.evidence().bill().equals(input.paid.evidence().bill()), result);
        var replay = verifyAgainst(result, input.order, WORK, BYTES);
        check(replay.anchored() && replay.conditional() == VERIFIED && replay.evidence() == VERIFIED &&
                replay.checked().isEmpty(), replay);
        var costs = b.algorithmMetrics();
        check(costs.unassignedSearchTicks() == 0 && costs.unassignedCompilationTicks() == 0, costs);
    }

    private record Run(AlgorithmMetrics costs, long overlap) {}

    private static Run run(Example input, Set<String> off, long cap, long bytes) {
        var b = new PlanningBudget(0, cap, cap, 0, bytes, () -> false, () -> 0L).disableAlgorithms(off);
        b.enableAlgorithmMetrics();
        var work = new CapturedProofWork(input.order, input.paid, b, WORK, BYTES);
        long overlap = 0;
        try (work) {
            while (!work.step()) {
                if (!off.isEmpty() || overlap != 0) continue;
                var live = b.algorithmMetrics().algorithms();
                if (live.containsKey("capture.envelope")) continue;
                if (SERVICES.stream().filter(s -> live.containsKey(s) && live.get(s).searchTicks() > 0).count() == 3)
                    overlap = b.searchWork();
            }
        } catch (PlanningBudget.Exhausted stop) {
            check(work.limited(stop) == work.latest(), "changed on limit");
        }
        retained(input, work, b);
        var metrics = b.algorithmMetrics();
        check(Collections.disjoint(metrics.algorithms().keySet(), off), off);
        check(PlanningBudget.units(metrics.admittedSearchTicks()) <= cap &&
                PlanningBudget.units(metrics.admittedCompilationTicks()) <= cap, cap);
        if (cap == WORK && bytes == BYTES) for (String id : SERVICES) {
            if (off.contains(id)) continue;
            check(metrics.instances().stream().anyMatch(i -> i.algorithm().equals(id) && i.id() > 0 &&
                    i.usage().searchTicks() > 0 && i.usage().dispatches() > 0), id);
        }
        return new Run(metrics, overlap);
    }

    private static void stop(Example input, String id, boolean fault) throws Exception {
        var account = new AtomicReference<PlanningBudget>();
        var scans = new AtomicInteger();
        var failure = new IllegalStateException(id);
        var b = new PlanningBudget(0, WORK, WORK, 0, BYTES, () -> {
            if (!id.equals(account.get().currentAlgorithmName()) || scans.incrementAndGet() < 2) return false;
            if (fault) throw failure;
            return true;
        }, () -> 0L);
        account.set(b);
        b.enableAlgorithmMetrics();
        var work = new CapturedProofWork(input.order, input.paid, b, WORK, BYTES);
        try (var scheduler = new PlanningScheduler(1, 2, 1, 100_000)) {
            try {
                scheduler.submit(work, b).get(10, TimeUnit.SECONDS);
                throw new AssertionError("ignored stop in " + id);
            } catch (CancellationException cancelled) {
                check(!fault, cancelled);
            } catch (ExecutionException failed) {
                check(fault && failed.getCause() == failure, failed);
            }
        }
        check(scans.get() >= 2, id);
        retained(input, work, b);
    }

    public static void main(String[] args) throws Exception {
        var unit = order(1);
        var enabled = run(unit, Set.of(), WORK, BYTES);
        check(enabled.overlap > 0, enabled);
        var prefix = run(unit, Set.of(), enabled.overlap, BYTES);
        for (String id : SERVICES) {
            var off = new HashSet<>(SERVICES);
            off.remove(id);
            var solo = run(unit, off, WORK, BYTES);
            var retained = solo.costs.algorithms().get(id).searchTicks();
            if (!id.equals("capture.envelope")) {
                long early = prefix.costs.algorithms().get(id).admittedSearchTicks();
                check(early > 0 && early < retained, "serial proof work " + id);
            }
            run(unit, Set.of(id), WORK, BYTES);
            stop(unit, id, false);
            stop(unit, id, true);
        }
        run(unit, SERVICES, WORK, BYTES);
        for (long bytes : new long[]{1, 4096, 16384, 32768}) run(unit, Set.of(), WORK, bytes);
        var two = run(order(2), Set.of(), WORK, BYTES);
        check(two.costs.algorithms().get("capture.price_lp").searchTicks() >
                enabled.costs.algorithms().get("capture.price_lp").searchTicks(), "repeated the same LP objective");
    }
}
