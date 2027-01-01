// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedRecipe.*;

/** A delivery can consume the stock that must start a productive loop. */
public final class StockDeliveryTest {
    private static Amount<String> out(String key, long amount) { return new Amount<>(key, amount); }

    private static Input<String> in(long amount, String... keys) {
        return new Input<>(1, Arrays.stream(keys).map(k -> new Candidate<>(out(k, amount), null, false)).toList());
    }

    @SafeVarargs
    private static CapturedCatalog.Entry<String> recipe(String id, List<Input<String>> inputs, Amount<String>... outputs) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs, List.of(outputs), false, false));
    }

    private static void ignition(int seed, int gap) {
        // R -> A. The first firing needs thirteen A before any B, C or F
        // exists. A full turn gains one A. After 61 turns, all 74 A can be
        // delivered with 16 D and 21 E. Only R is short, by exactly gap.
        long unit = (seed & 1) == 1 ? 97L : 1L;
        var choice = (seed & 2) == 0 ? in(1, "D", "E") : in(1, "E", "D");
        var a = in(2 * unit, "A");
        var entries = new ArrayList<>(List.of(
                recipe("finish", (seed & 4) == 0 ? List.of(a, choice) : List.of(choice, a), out("T", 1)),
                recipe("take", List.of(in(13 * unit, "A")), out("B", 13 * unit)),
                recipe("pass", List.of(in(13 * unit, "B")), out("C", 13 * unit)),
                recipe("pass2", List.of(in(13 * unit, "C")), out("F", 13 * unit)),
                recipe("gain", List.of(in(13 * unit, "F")), out("A", 14 * unit)),
                recipe("feed", List.of(in(unit, "R")), out("A", unit)),
                recipe("supply", List.of(in(1, "raw")), out("E", 1))));
        Collections.shuffle(entries, new Random(49397 + seed));
        var stock = Map.of("A", 9 * unit, "R", (4 - gap) * unit, "raw", 21L, "D", 16L);
        var b = new PlanningBudget(0, 8000, 8000, 8192, 32L << 20, () -> false, System::nanoTime);
        try (var work = new CapturedCatalog<>(entries).begin("T", 37, stock, false, true, b)
                .graphMode(GraphMode.FULL).conditionalPreviews(true)) {
            while (!work.step()) {}
            var plan = work.result().plan();
            if (gap == 0 ? !plan.status().executable() : plan.status().plan() != PlanningStatus.Plan.REFILL ||
                    !work.originalProofComplete() ||
                    !plan.missingExact().equals(Map.of("R", BigInteger.valueOf(unit * gap))))
                throw new AssertionError(seed + "/" + gap + " " + plan.missingExact() + " " + b.diagnostics());
            var funded = plan.fundedForVerification();
            PlanVerifier.verify(funded);
            PlanVerifier.verifyRuntimeInventory(funded);
            var remaining = new HashMap<>(stock);
            remaining.merge("R", gap * unit, Long::sum);
            replay(plan.steps(), plan, remaining);
            if (remaining.get("T") != 37L) throw new AssertionError("wrong delivery");
            if (seed == 0) for (var backend : GraphJobRuntime.Backend.values()) run(funded, backend);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("retained stock search");
    }

    private static void replay(PlanStep word, GraphPlan<String> plan, Map<String, Long> stock) {
        if (word instanceof PlanStep.Repeat repeat) {
            for (long i = 0; i < repeat.times(); i++) replay(repeat.body(), plan, stock);
        } else if (word instanceof PlanStep.Sequence seq) {
            for (var child : seq.children()) replay(child, plan, stock);
        } else {
            var batch = (PlanStep.Batch) word;
            var r = plan.recipes().get(batch.recipe());
            for (long i = 0; i < batch.runs(); i++) {
                for (var slot : r.slots()) if (stock.merge(slot.key(), -slot.amount(), Long::sum) < 0)
                    throw new AssertionError("unpaid " + slot);
                r.outputs().forEach((key, n) -> stock.merge(key, n, Long::sum));
            }
        }
    }

    private static void run(GraphPlan<String> plan, GraphJobRuntime.Backend backend) {
        var job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), backend);
        var host = new GraphJobRuntime.Adapter<String>() {
            final Map<String, Long> pending = new TreeMap<>();
            final Map<String, BigInteger> counts = new TreeMap<>();
            long delivered;
            public long capacity(GraphRecipe<String> r, long requested) { return 1; }
            public GraphJobRuntime.Outcome push(GraphRecipe<String> r, long n, Map<String, Long> inputs) {
                if (n != 1 || !inputs.equals(r.inputs())) throw new AssertionError("wrong debit");
                counts.merge(r.id(), BigInteger.ONE, BigInteger::add);
                r.outputs().forEach((k, v) -> pending.merge(k, v, Long::sum));
                return GraphJobRuntime.Outcome.ACCEPTED;
            }
            public long deliver(String key, long n) { delivered += n; return n; }
            public long refund(String key, long n) { return n; }
        };
        for (int i = 0; i < 2000 && !job.finished(); i++) {
            if (i == 27 || i == 110) {
                if (host.pending.isEmpty()) throw new AssertionError("expected in-flight receipts");
                job = new GraphJobRuntime<>(job.snapshot());
            }
            for (var e : host.pending.entrySet()) {
                if (job.accept(e.getKey(), e.getValue(), false) != e.getValue()) throw new AssertionError("return");
            }
            host.pending.clear();
            job.tick(host, i, 12, () -> 0);
        }
        if (!job.finished() || host.delivered != plan.amount() || !host.counts.equals(plan.patternTimesExact()) ||
                job.backend() != backend || !host.pending.isEmpty()) throw new AssertionError(backend + " " + host.counts);
    }

    private static void notSink(List<CapturedCatalog.Entry<String>> rules) {
        var b = new PlanningBudget(0, 8000, 8000, 8192, 8L << 20, () -> false, System::nanoTime);
        try (var walk = CapturedStockFrontier.begin(rules, rules.size(), i -> i,
                Set.of("A", "Q", "T"), Map.of(), "T", 4, Map.of("A", 1L), Set.of(), Map.of(), true, b)) {
            while (!walk.step()) {}
            if (walk.path().isEmpty()) throw new AssertionError("early delivery was essential");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("retained search");
    }

    private static void arithmetic() {
        var b = new PlanningBudget(0, 2_000_000, 32L << 20, () -> false, System::nanoTime);
        var random = new Random(172763);
        for (int test = 0; test < 4096; test++) {
            var lanes = new StockLanes<String>(Map.of(), Set.of(), null, b);
            long stock = 0, gain = 0, demand = 0, covered = 0, scaled = 0;
            long extra = Long.MAX_VALUE;
            long n = test % 9 == 0 ? Long.MAX_VALUE : random.nextInt(10) + 1;
            boolean overflow = false, useful = false;
            for (int offset = 0; offset < 63;) {
                int bits = 1 + random.nextInt(63 - offset);
                long mask = (1L << bits) - 1;
                long x = random.nextLong() & mask;
                long y = test % 3 == 0 ? 1 : random.nextLong() & mask;
                long need = random.nextLong() & mask;
                lanes.high |= 1L << (offset + bits - 1);
                stock |= x << offset;
                gain |= y << offset;
                demand |= need << offset;
                covered += Math.min(x, need);
                if (y > 0) {
                    if (n > mask / y) overflow = true;
                    else scaled |= (n * y) << offset;
                    extra = Math.min(extra, (mask - x) / y);
                    if (x < need) {
                        useful = true;
                        long gap = need - x;
                        extra = Math.min(extra, gap / y + (gap % y == 0 ? 0 : 1));
                    }
                }
                offset += bits;
            }
            if (lanes.covered(stock, demand) != covered || lanes.scale(gain, n) != (overflow ? -1 : scaled) ||
                    lanes.extraCopies(stock, gain, demand) != (useful ? extra : 0))
                throw new AssertionError("packed thresholds " + test);
        }
    }

    public static void main(String[] args) {
        arithmetic();
        for (int i = 0; i < 12; i++) for (int gap = 0; gap <= 2; gap++) ignition(i, gap);
        notSink(List.of(recipe("return", List.of(in(1, "A")), out("T", 1), out("A", 1))));
        notSink(List.of(recipe("finish", List.of(in(1, "A")), out("T", 2)),
                recipe("feedback", List.of(in(1, "Q", "T")), out("A", 2))));
    }
}
