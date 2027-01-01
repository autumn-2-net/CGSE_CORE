// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.cgse.core.CapturedRecipe.*;

/** Dead-end repair must pay every original firing, not just its net balance. */
public final class NextForwardExchangeTest {
    private static Input<String> slot(String... keys) { return amount(1, keys); }

    private static Input<String> amount(long amount, String... keys) {
        return new Input<>(1, Arrays.stream(keys)
                .map(k -> new Candidate<>(new Amount<>(k, amount), null, false)).toList());
    }

    private static Candidate<String> give(String key, String returned) {
        return new Candidate<>(new Amount<>(key, 1), returned, false);
    }

    private static CapturedCatalog.Entry<String> rule(String id, List<Input<String>> inputs, String... outputs) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs,
                Arrays.stream(outputs).map(k -> new Amount<>(k, 1)).toList(), false, false));
    }

    private static PlanningBudget budget(long bytes, AtomicBoolean cancel) {
        return new PlanningBudget(0, 60_000_000, 60_000_000, 8192, bytes, cancel::get, System::nanoTime);
    }

    private static void verify(GraphPlan<String> plan, Map<String, Long> stock) {
        if (!plan.status().executable() || plan.status().conditionalPreview() || !plan.missingExact().isEmpty())
            throw new AssertionError(plan.status() + " " + plan.missingExact());
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
        plan.initialExact().forEach((k, n) -> {
            if (n.compareTo(BigInteger.valueOf(stock.getOrDefault(k, 0L))) > 0) throw new AssertionError(k);
        });
    }

    private static void cycle(boolean split, boolean preview, boolean preserve) {
        // AD, Q, CE, R, BB. BE is locally payable but strands R.
        var rules = new ArrayList<>(List.of(
                rule("P", List.of(slot("A", "B", "C"), slot("D", "E", "B")), "T", "U"),
                rule("Q", List.of(slot("U"), slot("S")), "B", "C", "V", "E")));
        var bill = List.of(slot("U"), slot("V"), slot("B"));
        if (split) {
            rules.add(rule("R", bill, "H"));
            rules.add(rule("W", List.of(slot("H")), "B", "B"));
        } else rules.add(rule("R", bill, "B", "B"));
        var stock = Map.of("A", 1L, "D", 1L, "S", 1L);
        var b = budget(128L << 20, new AtomicBoolean());
        try (var w = new CapturedCatalog<>(rules).begin("T", 3, stock, preserve, true, b)
                .graphMode(GraphMode.FULL).conditionalPreviews(preview)) {
            while (!w.step()) {}
            var plan = w.result().plan();
            verify(plan, stock);
            for (var d : w.result().coverage().domains()) {
                if (d.total().compareTo(BigInteger.ONE) > 0 && d.expanded().signum() != 0)
                    throw new AssertionError("Expanded prefix " + d);
                if (d.id().equals("P") && d.additional().contains(BigInteger.valueOf(4)))
                    throw new AssertionError("Retained discarded BE binding");
            }
            var proof = CapturedProof.verify(w.certificate(60_000_000, 128L << 20), 60_000_000, 128L << 20);
            if (!proof.witnessPresent() || proof.execution() != CountProof.Verdict.VERIFIED ||
                    proof.coverage() != CountProof.Verdict.VERIFIED) throw new AssertionError(proof);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("catalog leak");
    }

    private static CapturedReachableWitness<String> start(List<CapturedCatalog.Entry<String>> rules,
            Map<String, Long> stock, long amount, Map<String, Long> seeds, PlanningBudget b) {
        var producers = new LinkedHashMap<String, List<Integer>>();
        for (int i = 0; i < rules.size(); i++) {
            var r = rules.get(i).recipe();
            for (var o : r.outputs()) producers.computeIfAbsent(o.what(), k -> new ArrayList<>()).add(i);
            for (var s : r.inputs()) for (var c : s.candidates())
                if (c.remaining() != null) producers.computeIfAbsent(c.remaining(), k -> new ArrayList<>()).add(i);
        }
        return new CapturedReachableWitness<>(rules, producers, "T", amount, stock, Set.of(), seeds, false, true, b);
    }

    private static void check(boolean possible, long amount, Map<String, Long> stock, Map<String, Long> seeds,
                              List<CapturedCatalog.Entry<String>> rules) {
        var b = budget(128L << 20, new AtomicBoolean());
        try (var w = start(rules, stock, amount, seeds, b)) {
            while (!w.step()) {}
            if ((w.result() != null) != possible) throw new AssertionError(b.diagnostics());
            if (possible) verify(w.result(), stock);
            if (stock.containsValue(1_000_000_000L) && b.nodes() >= 100_000) throw new AssertionError("Unrolled batch");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("forward leak");
    }

    private static void suffix() {
        var stock = Map.of("A", 1L, "B", 1L, "C", 1L);
        var open = rule("open", List.of(slot("B", "C"), slot("A")), "X");
        var end = rule("end", List.of(slot("Y"), slot("B")), "T");
        check(true, 1, stock, Map.of(), List.of(open, rule("convert", List.of(slot("X")), "Y"), end));
        // C cannot be borrowed from a later output or a tool in simultaneous use.
        check(false, 1, Map.of("A", 1L, "B", 1L), Map.of(),
                List.of(open, rule("credit", List.of(slot("X")), "Y", "C"), end));
        var dip = rule("dip", List.of(slot("X"), new Input<>(1, List.of(give("C", "C")))), "Y");
        check(false, 1, stock, Map.of(), List.of(open, dip, end));
        check(true, 1, Map.of("A", 1L, "B", 1L, "C", 2L), Map.of(), List.of(open, dip, end));
        check(true, 1, stock, Map.of("B", 1L), List.of(rule("keep", List.of(slot("B", "C"), slot("A")), "T")));
        var returns = new Input<>(1, List.of(give("B", "K"), give("C", "M")));
        check(false, 1, stock, Map.of(), List.of(rule("old", List.of(returns, slot("A")), "X"),
                rule("spendK", List.of(slot("X"), slot("K")), "Y"), end));
        check(true, 1, stock, Map.of(), List.of(rule("old", List.of(returns, slot("A")), "X"),
                rule("needM", List.of(slot("X"), slot("M")), "T")));
    }

    private static void batches() {
        var finish = rule("finish", List.of(slot("X"), amount(2, "B")), "T");
        check(true, 6, Map.of("A", 5L, "B", 5L, "C", 2L), Map.of(),
                List.of(rule("batch", List.of(slot("B", "C"), slot("A")), "T", "X"), finish));
        check(true, 4, Map.of("A", 3L, "B", 6L, "C", 2L), Map.of(),
                List.of(rule("batch", List.of(slot("B", "C"), slot("B"), slot("A")), "T", "X"), finish));
        var open = rule("open", List.of(slot("B", "C"), slot("A")), "X");
        long n = 1_000_000_000L;
        check(true, 1, Map.of("A", n, "B", n, "C", n), Map.of(),
                List.of(open, rule("repeat", List.of(amount(n, "X"), amount(n, "B")), "T")));
        check(true, 1, Map.of("A", 1L, "B", 2L, "C", 1L, "D", 1L), Map.of(), List.of(open,
                rule("also", List.of(slot("X"), slot("B", "D")), "Y"),
                rule("finish", List.of(slot("Y"), amount(2, "B")), "T")));
    }

    private static Input<String> options(int mask, int shape) {
        var choices = new ArrayList<Candidate<String>>();
        for (int i = 0; i < 3; i++) if ((mask & (1 << i)) != 0) {
            var key = List.of("A", "B", "C").get(i);
            int price = shape == 2 && i == 0 ? 2 : 1;
            String returned = shape == 1 && i == 1 ? key : shape == 3 && i == 2 ? "K" : null;
            choices.add(new Candidate<>(new Amount<>(key, price), returned, false));
        }
        return new Input<>(shape == 4 ? 2 : 1, choices, InputMode.MIXED);
    }

    // "start" forces exactly one opening firing. Exhaust every physical
    // assignment of this tiny word independently of the flow/LCG backend.
    private static boolean payable(int shape, Map<String, Long> stock, Input<String> a, Input<String> b, Input<String> c) {
        for (var x : a.candidates()) for (var w : a.candidates())
            for (var y : b.candidates()) for (var z : c.candidates()) {
                var left = new HashMap<>(stock);
                if (left.merge(x.stack().what(), -x.stack().amount(), Long::sum) < 0 ||
                        shape == 4 && left.merge(w.stack().what(), -1L, Long::sum) < 0 ||
                        left.merge(y.stack().what(), -1L, Long::sum) < 0) continue;
                if (x.remaining() != null) left.merge(x.remaining(), 1L, Long::sum);
                if (left.get(z.stack().what()) > 0 && (shape != 3 || left.containsKey("K"))) return true;
            }
        return false;
    }

    private static void exhaustive() {
        for (int shape = 0; shape < 5; shape++) {
            var stock = Map.of("start", 1L, "A", shape == 2 ? 2L : 1L, "B", 1L, "C", shape == 4 ? 2L : 1L);
            for (int i = 1; i < 8; i++) for (int j = 1; j < 8; j++) for (int k = 1; k < 8; k++) {
                var a = options(i, shape);
                var b = options(j, 0);
                var c = options(k, 0);
                var p = rule("open", List.of(slot("start"), a, b), "X");
                var q = rule("finish", shape == 3 ? List.of(slot("X"), c, slot("K")) : List.of(slot("X"), c), "T");
                check(payable(shape, stock, a, b, c), 1, stock, Map.of(), List.of(p, q));
            }
        }
    }

    private static void interruptions() {
        var rules = List.of(rule("P", List.of(slot("B", "C"), slot("A")), "X"),
                rule("Q", List.of(slot("X"), slot("A", "B")), "T"));
        var stock = Map.of("A", 1L, "B", 1L, "C", 1L);
        check(true, 1, stock, Map.of(), rules);
        for (long memory : new long[]{4096, 16384, 32768, 65536, 131072}) {
            for (int stop : new int[]{32, 64, 96, 128, 192, Integer.MAX_VALUE}) {
                var cancel = new AtomicBoolean();
                var b = budget(memory, cancel);
                try (var w = start(rules, stock, 1, Map.of(), b)) {
                    int i = 0;
                    while (!w.step()) if (++i == stop) cancel.set(true);
                    if (cancel.get()) throw new AssertionError("Lost cancellation");
                    if (w.result() != null) verify(w.result(), stock);
                } catch (CancellationException expected) {
                    if (!cancel.get()) throw expected;
                }
                if (b.reservedBytes() != 0 || b.peakBytes() > memory) throw new AssertionError("Budget imbalance");
            }
        }
    }

    public static void main(String[] args) {
        for (boolean split : List.of(false, true)) for (boolean preview : List.of(false, true))
            for (boolean preserve : List.of(false, true)) cycle(split, preview, preserve);
        suffix();
        batches();
        exhaustive();
        interruptions();
    }
}
