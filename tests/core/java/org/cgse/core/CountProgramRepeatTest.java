// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Keep the dispatch word and stock of old count programs, even after a partial save. */
public final class CountProgramRepeatTest {
    private static final GraphRecipe<String> R = new GraphRecipe<>("R", "R",
            List.of(new GraphRecipe.Slot<>("a", 1)), Map.of("b", 1L));
    private static final GraphRecipe<String> S = new GraphRecipe<>("S", "S",
            List.of(new GraphRecipe.Slot<>("b", 1)), Map.of("a", 1L, "out", 1L));
    private static final Map<String, GraphRecipe<String>> RULES = Map.of("R", R, "S", S);

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static PlanStep reference(BigInteger n, BigInteger m) {
        PlanStep word = null;
        for (int bit = Math.max(n.bitLength(), m.bitLength()) - 1; bit >= 0; bit--) {
            var part = new ArrayList<PlanStep>();
            if (word != null) part.add(new PlanStep.Repeat(word, 2));
            if (n.testBit(bit)) part.add(new PlanStep.Batch("R", 1));
            if (m.testBit(bit)) part.add(new PlanStep.Batch("S", 1));
            word = part.size() == 1 ? part.get(0) : new PlanStep.Sequence(part);
        }
        return word;
    }

    private static PlanStep verify(BigInteger n, BigInteger m) {
        var budget = new PlanningBudget(0, 2_000_000, 64L << 20, () -> false, System::nanoTime);
        try (var build = new CountProgram<>(List.of(R, S), new BigInteger[]{n, m}, budget)) {
            while (!build.step()) {}
            var word = build.program();
            var previous = reference(n, m);
            check(PlanCountComputation.of(word).equals(Map.of("R", n, "S", m)), "exact runs");
            var summary = SequenceSummary.of(previous, RULES);
            var actual = SequenceSummary.of(word, RULES);
            for (String key : List.of("a", "b", "out")) {
                check(actual.required(key).equals(summary.required(key)), "opening " + key);
                check(actual.delta(key).equals(summary.delta(key)), "delta " + key);
                check(actual.peak(key).equals(summary.peak(key)), "peak " + key);
            }
            var a = new PlanCursor(previous);
            var b = new PlanCursor(word);
            for (int i = 0; i < 80 && a.current() != null; i++) {
                check(a.current().equals(b.current()), "dispatch order");
                a.dispatched(1);
                b.dispatched(1);
                if ((i & 15) == 0) {
                    a = new PlanCursor(previous, a.snapshot());
                    b = new PlanCursor(word, b.snapshot());
                    check(a.remainingCountsExact().equals(b.remainingCountsExact()), "saved suffix");
                }
            }
            return word;
        } finally { check(budget.reservedBytes() == 0, "program reservation"); }
    }

    private static final class Host implements GraphJobRuntime.Adapter<String> {
        final Map<String, Long> receipts = new HashMap<>();
        long delivered, refunded, forward, reverse;
        @Override public long capacity(GraphRecipe<String> r, long requested) { return Math.min(requested, 3); }
        @Override public GraphJobRuntime.Outcome push(GraphRecipe<String> r, long runs, Map<String, Long> inputs) {
            check(r.dispatchInputs(runs).equals(inputs) && runs <= 3, "grant");
            if (r == R) forward += runs;
            else if (r == S) reverse += runs;
            else throw new AssertionError("binding");
            r.executionOutputs().forEach((k, n) -> receipts.merge(k, n * runs, Long::sum));
            return GraphJobRuntime.Outcome.ACCEPTED;
        }
        @Override public long deliver(String key, long count) {
            check(key.equals("out"), "wrong target");
            delivered += count;
            return count;
        }
        @Override public long refund(String key, long count) {
            check(key.equals("a"), "unexpected surplus " + key);
            refunded += count;
            return count;
        }
    }

    private static void restore(PlanStep root, GraphJobRuntime.Backend backend) {
        var plan = new GraphPlan<>("out", 256, true, root, RULES, Map.of("a", 8L), Map.of("a", 8L),
                Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var host = new Host();
        var job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), backend);
        int reloads = 0;
        for (int tick = 0; tick < 2000 && !job.finished(); tick++) {
            job.tick(host, tick, 8, () -> 0L);
            if (!host.receipts.isEmpty() && (tick == 0 || tick % 13 == 0)) {
                job = new GraphJobRuntime<>(job.snapshot());
                check(job.backend() == backend, "backend");
                reloads++;
            }
            for (var e : host.receipts.entrySet())
                check(job.accept(e.getKey(), e.getValue(), false) == e.getValue(), "receipt");
            host.receipts.clear();
        }
        check(job.finished() && host.forward == 256 && host.reverse == 256 && host.delivered == 256
                && host.refunded == 8 && reloads > 0, "accounting " + backend);
    }

    public static void main(String[] args) {
        for (int bits : new int[]{1, 2, 5, 61, 62, 63, 64, 124, 125, 130, 257}) {
            BigInteger n = BigInteger.ONE.shiftLeft(bits);
            verify(n, n);
            verify(n.add(BigInteger.ONE), n.add(BigInteger.TWO));
        }
        BigInteger amount = BigInteger.valueOf(256);
        var compact = verify(amount, amount);
        check(compact instanceof PlanStep.Repeat r && r.times() == 256, "empty bit planes");
        for (var backend : GraphJobRuntime.Backend.values()) {
            restore(reference(amount, amount), backend);
            restore(compact, backend);
        }
        System.out.println("CountProgramRepeatTest passed");
    }
}
