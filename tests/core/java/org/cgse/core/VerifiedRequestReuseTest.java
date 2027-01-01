// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicLong;

import static org.cgse.core.CapturedRecipe.*;

/** Only the owning request can attest to this exact order and immutable source. */
public final class VerifiedRequestReuseTest {
    private static final long WORK = 1_000_000, BYTES = 32L << 20;
    private static final Map<String, Long> STOCK = Map.of("ore", 1L, "sand", 1L);

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, WORK, WORK, 0, BYTES, () -> false, System::nanoTime);
    }

    private static PlanningBudget spent() {
        var b = new PlanningBudget(0, 1, 1, 0, 1, () -> false, System::nanoTime);
        b.enableMetrics();
        b.charge(1);
        b.compilationCharge(1);
        return b;
    }

    private static GraphCompiler<String> fixed(String input) {
        return new GraphCompiler<>(List.of(new GraphRecipe<>("make", "bench",
                List.of(new GraphRecipe.Slot<>(input, 1)), Map.of("out", 1L))));
    }

    private static CapturedCatalog.Entry<String> provider(String material) {
        var input = new Input<>(1, List.of(new Candidate<>(new Amount<>(material, 1), null, false),
                new Candidate<>(new Amount<>("other", 1), null, false)));
        return new CapturedCatalog.Entry<>("make", "bench",
                new CapturedRecipe<>(List.of(input), List.of(new Amount<>("out", 1)), false, false));
    }

    private record Source(GraphCompiler<String> fixed, CapturedCatalog<String> captured) {
        RequestPlanningWork<String> order(Map<String, Long> stock, PlanningBudget b) {
            return new RequestPlanningWork<>(fixed, captured, "out", 1, stock, Set.of(), null, false,
                    false, "DEFAULT", CatalystPolicy.MINIMAL, false, false, b, () -> false, ignored -> {});
        }

        CapturedProof.Target target(Map<String, Long> stock) {
            if (fixed != null) return CapturedProof.fixedTarget(fixed, "out", 1, stock, Set.of(), Map.of(),
                    false, true, GraphMode.FULL, true, WORK, BYTES);
            try (var anchor = captured.begin("out", 1, stock, false, true, budget())) {
                return anchor.proofTarget(WORK, BYTES);
            }
        }
    }

    private static void refresh(Source source) {
        var b = budget();
        var first = source.order(STOCK, b);
        var word = PlanRetention.solve(first, b);
        var handle = first.reuseCandidate();
        check(word.status().executable() && handle != null && b.searchWork() > 0, "no original witness");
        try (var scheduler = new PlanningScheduler(2, 16, 1, Long.MAX_VALUE)) {
            var readers = new LinkedHashMap<RequestPlanningWork<String>, PlanningSubmission<String>>();
            for (int i = 0; i < 8; i++) {
                var exhausted = spent();
                var stock = new HashMap<>(STOCK);
                var next = source.order(stock, exhausted).reuseCandidate(handle);
                stock.clear();
                readers.put(next, scheduler.submitProgressive(next, exhausted));
            }
            readers.forEach((next, submission) -> {
                var result = submission.join();
                var receipt = next.latest().receipt();
                check(result != word && result.steps() == word.steps() && result.status().executable() &&
                        result.status().plan() == PlanningStatus.Plan.FUNDED &&
                        result.alternatives().isEmpty() && result.seedOptimality() == null &&
                        result.refillOptimality() == null, "copied old claims");
                check(next.costs().totalSearchWork() == 1 && next.costs().totalCompilationWork() == 1 &&
                        next.cacheCosts().primary().accessWork() > 0 && next.attempts().primary().peakReservedBytes() == 0 &&
                        next.reuseCandidate() != null && !next.latest().status().originalInfeasible(), "recharged handle");
                check(receipt != null && receipt != first.latest().receipt() && receipt.claims().isEmpty(),
                        "missing fresh receipt");
                var replay = CapturedProof.verifyAgainst(receipt.certificate(WORK, BYTES), source.target(STOCK), WORK, BYTES);
                check(replay.anchored() && replay.execution() == CountProof.Verdict.VERIFIED && replay.checked().isEmpty(),
                        "wrong proof scope");
                PlanVerifier.verifyRuntimeInventory(result);
            });
        }

        var raw = budget();
        var proposed = PlanRetention.solve(source.order(STOCK, raw).reuseCandidate(word), raw);
        check(proposed.status().executable() && raw.searchWork() > 0, "public plan bypassed verification");
        var lost = budget();
        var fresh = PlanRetention.solve(source.order(Map.of("stone", 1L, "sand", 1L), lost).reuseCandidate(handle), lost);
        check(!fresh.status().executable() && lost.searchWork() > 0, "accepted stale stock");
        var disabled = budget().disableAlgorithms(Set.of("graph.replay"));
        var cold = PlanRetention.solve(source.order(STOCK, disabled).reuseCandidate(handle), disabled);
        check(cold.status().executable() && disabled.searchWork() > 0, "disabled replay still served");
        var expanded = budget();
        PlanRetention.solve(source.order(STOCK, expanded).reuseCandidate(handle).exploreRefillAllocations(), expanded);
        check(expanded.searchWork() > 0, "changed allocation policy accepted");
    }

    private static void exactStockAndStops() {
        var source = new Source(fixed("ore"), null);
        var large = BigInteger.ONE.shiftLeft(70);
        var captured = PlanningInventory.exactSnapshot(Map.of("ore", BigInteger.ONE, "spare", large));
        var changed = PlanningInventory.exactSnapshot(Map.of("ore", BigInteger.ONE, "spare", large.add(BigInteger.ONE)));
        var b = budget();
        var first = source.order(captured, b);
        PlanRetention.solve(first, b);
        var handle = first.reuseCandidate();
        var next = budget();
        PlanRetention.solve(source.order(changed, next).reuseCandidate(handle), next);
        check(next.searchWork() > 0, "compared saturated stock");
        var extension = new BigInteger(large.toByteArray()) {};
        var custom = PlanningInventory.exactSnapshot(Map.of("ore", BigInteger.ONE, "spare", extension));
        var ordinary = budget();
        PlanRetention.solve(source.order(custom, ordinary).reuseCandidate(handle), ordinary);
        check(ordinary.searchWork() > 0, "accepted custom amount as immutable");
        for (boolean cancel : List.of(true, false)) {
            var clock = new AtomicLong();
            var interrupted = new PlanningBudget(1, 1, 1, 0, 1, () -> false, clock::get);
            var order = source.order(captured, interrupted).reuseCandidate(handle);
            try {
                clock.set(20_000_000);
                check(!order.resume(null).finished(), "no resumable match");
                if (cancel) interrupted.cancel();
                else clock.addAndGet(2_000_000);
                try { order.resume(null); throw new AssertionError("ignored stop"); }
                catch (CancellationException stop) { check(cancel, "wrong cancellation"); }
                catch (PlanningBudget.Exhausted stop) {
                    check(!cancel && stop.limit() == PlanningStatus.Stop.TIMEOUT, "wrong stop");
                }
                check(order.reuseCandidate() == null && order.latest().plan() == null &&
                        interrupted.nodes() == 0 && interrupted.reservedBytes() == 0, "published past stop");
            } finally { order.close(); }
        }
    }

    private static void directEmission() {
        var compiler = new GraphCompiler<String>(List.of());
        var b = budget();
        var first = new RequestPlanningWork<>(compiler, "out", 1, Map.of("out", 3L), Set.of("out"), null,
                false, false, "DEFAULT", CatalystPolicy.MINIMAL, false, false, b, () -> false, ignored -> {});
        check(PlanRetention.solve(first, b).status().executable() && first.reuseCandidate() != null, "direct emission");
        var fresh = budget();
        var next = new RequestPlanningWork<>(compiler, "out", 1, Map.of("out", 4L), Set.of("out"), null,
                false, false, "DEFAULT", CatalystPolicy.MINIMAL, false, false, fresh, () -> false, ignored -> {})
                .reuseCandidate(first.reuseCandidate());
        check(first.availability().isEmpty() && next.availability().isEmpty() &&
                PlanRetention.solve(next, fresh).status().executable() && fresh.searchWork() > 0, "lost captured target stock");
    }

    private static Source capture(String material, boolean reverse) {
        var unrelated = new CapturedCatalog.Entry<>("extra", "lathe",
                new CapturedRecipe<>(List.of(), List.of(new Amount<>("wheel", 1)), false, false));
        var entries = new ArrayList<>(List.of(provider(material), unrelated));
        if (reverse) Collections.reverse(entries);
        return new Source(null, new CapturedCatalog<>(entries));
    }

    private static void changedRecipe(boolean captured, boolean reverse) {
        var old = captured ? capture("ore", false) : new Source(fixed("ore"), null);
        var b = budget();
        var request = old.order(STOCK, b);
        var original = PlanRetention.solve(request, b);
        var handle = request.reuseCandidate();
        var cold = budget();
        var fresh = captured ? capture("sand", reverse) : new Source(fixed("sand"), null);
        var plain = PlanRetention.solve(fresh.order(STOCK, cold), cold);
        var same = new PlanningBudget(0, cold.searchWork(), cold.compilationWork(), 0, BYTES,
                () -> false, System::nanoTime);
        var replaced = captured ? capture("sand", reverse) : new Source(fixed("sand"), null);
        var next = replaced.order(STOCK, same).reuseCandidate(handle);
        try (var scheduler = new PlanningScheduler(1, 2, 32, Long.MAX_VALUE)) {
            var current = scheduler.submitProgressive(next, same).join();
            check(current.status().executable() && current.initialExact().equals(Map.of("sand", BigInteger.ONE)) &&
                    current.status().equals(plain.status()) && !same.workRejected() && same.reservedBytes() == 0 &&
                    same.compilationWork() == cold.compilationWork() && same.searchWork() == cold.searchWork(),
                    "old binding stole the cold allowance");
            PlanVerifier.verifyRuntimeInventory(current);
        }
        if (captured) {
            var clone = capture("ore", reverse);
            var paid = budget();
            var replayed = PlanRetention.solve(clone.order(STOCK, paid).reuseCandidate(handle), paid);
            check(replayed.steps() == original.steps() && paid.compilationWork() > 0 && paid.searchWork() > 0 &&
                    paid.reservedBytes() == 0 && paid.diagnostics().contains("accepted; captured_recipes="),
                    "replacement catalog must decode and verify its own bindings");
            PlanVerifier.verifyRuntimeInventory(replayed);
        }
        java.lang.ref.Reference.reachabilityFence(old);
    }

    private static void distinctSnapshots() {
        var source = new Source(fixed("ore"), null);
        var stock = new LinkedHashMap<String, Long>();
        stock.put("ore", 1L);
        for (int i = 1; i <= 4096; i++) stock.put("unused" + i, 2000L);
        var b = budget();
        var first = source.order(stock, b);
        PlanRetention.solve(first, b);
        var handle = first.reuseCandidate();
        check(List.copyOf(stock.keySet()).equals(List.copyOf(first.availability().keySet())), "key order");
        var keys = first.availability().keySet().iterator();
        keys.next();
        try { keys.remove(); throw new AssertionError("writable snapshot"); }
        catch (UnsupportedOperationException expected) {}
        var offered = spent();
        var next = source.order(stock, offered).reuseCandidate(handle);
        long start = offered.serviceTicks();
        try {
            while (true) {
                long mark = offered.serviceTicks();
                if (next.resume(null).finished()) break;
                check(offered.serviceTicks() - mark <= PlanningBudget.WORK_SCALE, "unbounded stock comparison");
            }
            check(next.result().status().executable() && !offered.workRejected() &&
                    offered.serviceTicks() - start >= (long) stock.size() * PlanningBudget.Operation.SCAN.ticks,
                    "skipped stock keys");
        } finally { next.close(); }
        stock.put("unused4096", 2001L);
        var changed = budget();
        check(PlanRetention.solve(source.order(stock, changed).reuseCandidate(handle), changed).status().executable() &&
                changed.searchWork() > 0, "ignored end of inventory");
    }

    private static void dynamicCapture() {
        StateFamily<String> tool = new StateFamily<>() {
            public String id() { return "tool"; }
            public boolean accepts(String key) { return "tool".equals(key); }
            public long capacity(String key) { return accepts(key) ? 1 : 0; }
            public String nominalAfterOne(String key) { return null; }
        };
        var transientSlot = new Candidate<>(new Amount<>("tool", 1), null, false, false, tool);
        var dynamic = new CapturedCatalog.Entry<>("state", "lathe", new CapturedRecipe<>(
                List.of(new Input<>(1, List.of(transientSlot))), List.of(new Amount<>("wheel", 1)), false, false));
        var source = new Source(null, new CapturedCatalog<>(List.of(provider("ore"), dynamic)));
        var b = budget();
        var first = source.order(STOCK, b);
        check(PlanRetention.solve(first, b).status().executable() && first.reuseCandidate() != null, "missing state fixture");
        var fresh = budget();
        var order = source.order(STOCK, fresh).reuseCandidate(first.reuseCandidate());
        check(PlanRetention.solve(order, fresh).status().executable() && fresh.searchWork() > 0 &&
                order.latest().receipt() == null, "state callbacks accepted as immutable");
    }

    public static void main(String[] args) {
        refresh(new Source(fixed("ore"), null));
        refresh(new Source(null, new CapturedCatalog<>(List.of(provider("ore")))));
        exactStockAndStops();
        directEmission();
        distinctSnapshots();
        dynamicCapture();
        changedRecipe(false, false);
        changedRecipe(true, false);
        changedRecipe(true, true);
    }
}
