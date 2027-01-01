// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.valueOf;
import static org.cgse.core.CapturedRecipe.*;

/** Exact raw bills with shuffled slots, directed exchanges and shared imports. */
public final class CapturedBatchRoutesTest {
    private static Candidate<String> material(String key, long n) {
        return new Candidate<>(new Amount<>(key, n), null, false);
    }

    @SafeVarargs
    private static Input<String> slot(Candidate<String>... choices) {
        return new Input<>(1, List.of(choices));
    }

    private static Input<String> take(String key, long quantity) {
        return slot(material(key, quantity));
    }

    private static CapturedCatalog.Entry<String> rule(String id, List<Input<String>> inputs, String key, long n) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs, List.of(new Amount<>(key, n)), false, false));
    }

    private static PlanningBudget budget(long bytes, AtomicBoolean stop) {
        return new PlanningBudget(0, 60_000, 60_000, 8192, bytes, stop::get, System::nanoTime);
    }

    private static GraphPlan<String> check(List<CapturedCatalog.Entry<String>> entries, Map<String, Long> stock, long amount,
                              Map<String, BigInteger> expected) {
        return check(entries, stock, amount, expected, budget(16L << 20, new AtomicBoolean()));
    }

    private static GraphPlan<String> check(List<CapturedCatalog.Entry<String>> entries, Map<String, Long> stock, long amount,
                              Map<String, BigInteger> expected, PlanningBudget budget) {
        return check(entries, stock, Set.of(), amount, expected, budget);
    }

    private static GraphPlan<String> check(List<CapturedCatalog.Entry<String>> entries, Map<String, Long> stock,
                                          Set<String> external, long amount, Map<String, BigInteger> expected,
                                          PlanningBudget budget) {
        try (var work = new CapturedCatalog<>(entries).begin("T", amount, stock, external, Map.of(), false, true, budget)
                .conditionalPreviews(true)) {
            while (!work.step()) {}
            var plan = work.result().plan();
            if (budget.diagnostics().contains("failure=java.lang.") || plan.steps() == null ||
                    plan.status().executable() != plan.missingExact().isEmpty() ||
                    (expected == null ? plan.status().executable() : !expected.equals(plan.missingExact())))
                throw new AssertionError(expected + " vs " + plan.missingExact() + " " + budget.diagnostics());
            var initial = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "T", amount, plan.seeds());
            var bill = new LinkedHashMap<String, BigInteger>();
            if (!initial.keySet().containsAll(external)) throw new AssertionError("Lost supplied input");
            initial.forEach((k, v) -> {
                if (external.contains(k)) return;
                var gap = v.subtract(valueOf(stock.getOrDefault(k, 0L)));
                if (gap.signum() > 0) bill.put(k, gap);
            });
            if (!bill.equals(plan.missingExact())) throw new AssertionError("physical gap " + bill);
            var paid = new GraphPlan<>("T", amount, plan.preserveSeeds(), plan.steps(), plan.recipes(),
                    plan.initialExact(), plan.seeds(), Map.of(), PlanningStatus.funded(), 0, 0);
            PlanVerifier.verify(paid);
            PlanVerifier.verifyRuntimeInventory(paid);
            return plan;
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("live reservation");
        }
    }

    // Exhaustive min-cost cover of an independent group. Every import can
    // reach every other material in the group by unit moves. Nothing else
    // increases the group's total. Both groups must pay before T can fire.
    private static long group(List<CapturedCatalog.Entry<String>> entries, List<Input<String>> sink,
                              Map<String, Long> stock, String raw, String[] keys, int n, Random rng) {
        int debit = 1 + rng.nextInt(3);
        int opening = rng.nextInt(4);
        if (opening != 0) stock.put(keys[rng.nextInt(keys.length)], (long) opening);
        int[] lots = new int[keys.length], prices = new int[keys.length];
        var options = new ArrayList<Candidate<String>>();
        for (int i = 0; i < keys.length; i++) {
            String k = keys[i], next = keys[(i + 1) % keys.length];
            prices[i] = (1 + rng.nextInt(11)) * 4;
            lots[i] = 1 + rng.nextInt(6);
            entries.add(rule("buy" + k, List.of(take(raw, prices[i])), k, lots[i]));
            entries.add(rule("move" + k, List.of(slot(material(next, 2), material(k, 1))), next, 1));
            options.add(material(k, debit));
        }
        Collections.shuffle(options, rng);
        sink.add(new Input<>(1, options));
        long[] costs = new long[debit * n - opening + 1];
        for (int j = 1; j < costs.length; j++) {
            costs[j] = Long.MAX_VALUE;
            for (int i = 0; i < lots.length; i++)
                costs[j] = Math.min(costs[j], prices[i] + costs[Math.max(0, j - lots[i])]);
        }
        return costs[costs.length - 1];
    }

    private static void shuffledMarkets() {
        var rng = new Random(3971276);
        for (int k = 0; k < 144; k++) {
            var entries = new ArrayList<CapturedCatalog.Entry<String>>();
            var sink = new ArrayList<Input<String>>();
            var stock = new LinkedHashMap<String, Long>();
            int n = 6 + rng.nextInt(31);
            var spend = new LinkedHashMap<String, Long>();
            spend.put("r", group(entries, sink, stock, "r", new String[]{"A", "B", "C"}, n, rng));
            String second = k % 5 == 0 ? "r" : "s";
            spend.merge(second, group(entries, sink, stock, second, new String[]{"D", "E", "F"}, n, rng), Long::sum);
            entries.add(rule("goal", sink, "T", 1));
            entries.add(rule("costlier", List.of(take("A", 4), take("F", 5)), "T", 1));
            Collections.shuffle(entries, rng);
            var gaps = new LinkedHashMap<String, BigInteger>();
            for (var e : spend.entrySet()) {
                long missing = k % 3 == 2 || k % 3 == 1 && e.getKey().equals("r") ? 1 + rng.nextInt(3) : 0;
                if (missing != 0) gaps.put(e.getKey(), valueOf(missing));
                stock.put(e.getKey(), e.getValue() - missing);
            }
            check(entries, stock, n, gaps);
            // Every acquisition now also consumes the same collection
            // of externally supplied inputs. The two price DPs above
            // still give the exact minimum spending on local material.
            if (k < 12) {
                var emitters = new LinkedHashSet<String>();
                for (int i = 0; i < 24 + k; i++) emitters.add("external" + i);
                entries.replaceAll(e -> {
                    if (!e.id().startsWith("buy")) return e;
                    var inputs = new ArrayList<>(e.recipe().inputs());
                    for (var key : emitters) inputs.add(take(key, 1));
                    var out = e.recipe().outputs().get(0);
                    return rule(e.id(), inputs, out.what(), out.amount());
                });
                check(entries, stock, emitters, n, gaps, budget(16L << 20, new AtomicBoolean()));
            }
        }
    }

    private static void coldInputs() {
        var entries = List.of(
                rule("T1", List.of(slot(material("B", 1), material("A", 1)), take("D", 1)), "T", 1),
                rule("T2", List.of(take("B", 1), take("D", 2)), "T", 1),
                rule("coldB", List.of(take("C", 1)), "B", 1),
                rule("coldC", List.of(take("B", 1)), "C", 1),
                rule("into", List.of(take("D", 1), take("C", 1)), "B", 1),
                rule("first", List.of(take("r", 1000)), "A", 1),
                rule("second", List.of(take("s", 1)), "D", 1));
        long n = 1_000_000_013L;
        var cold = check(entries, Map.of("r", n * 1000 - 1, "s", n), n, Map.of("r", BigInteger.ONE));
        var certificate = cold.refillOptimality();
        if (certificate == null || !certificate.cardinalityProven() || !certificate.quantitiesParetoProven())
            throw new AssertionError("Missing one-unit refill proof");
    }

    private static CapturedDemandClosure<String> projection(List<CapturedCatalog.Entry<String>> entries,
                                                             PlanningBudget budget) {
        return projection(entries, budget, Map.of(), 50_003);
    }

    private static CapturedDemandClosure<String> projection(List<CapturedCatalog.Entry<String>> entries,
            PlanningBudget budget, Map<String, Long> stock, long amount) {
        var indices = new LinkedHashSet<Integer>();
        var producers = new HashMap<String, List<Integer>>();
        for (int i = 0; i < entries.size(); i++) {
            indices.add(i);
            for (var o : entries.get(i).recipe().outputs())
                producers.computeIfAbsent(o.what(), ignored -> new ArrayList<>()).add(i);
        }
        return new CapturedDemandClosure<>(entries, indices, producers, stock, Set.of(), "T", amount, budget);
    }

    // Drive the same queue and retained cursor as the owner. A work cut
    // grants no extra search and can occur inside an antichain scan.
    private static boolean pause(CapturedDemandClosure<String> p, PlanningBudget b, long at) {
        var queue = new AnytimeQueue(b);
        queue.add(p);
        do {
            try (var turn = queue.select().begin()) {
                if (p.step(turn)) return false;
            }
        } while (b.searchWork() < at);
        return p.parkable();
    }

    // A physical word exists. Convert two C to a D, then use D+B
    // and 2A+B for two T. Check every cut through the packed suffix
    // search, including a cut within a threshold scan.
    private static void pausedStock() {
        var stock = Map.of("A", 2L, "B", 3L, "C", 2L);
        var c = material("C", 2);
        var d = material("D", 1);
        var aa = material("A", 2);
        var dd = material("D", 2);
        var b = material("B", 1);
        var entries = List.of(
                rule("toD", List.of(slot(c, dd)), "D", 1),
                rule("loop", List.of(slot(b, c, d), slot(dd)), "D", 1),
                rule("toC", List.of(slot(dd, aa)), "C", 1),
                rule("first", List.of(take("A", 1), slot(d, aa)), "T", 1),
                rule("second", List.of(slot(d, aa), slot(material("A", 1), b, material("C", 1))), "T", 1));
        var ample = budget(16L << 20, new AtomicBoolean());
        List<CapturedFlowAllocation.Variant> expected;
        try (var p = projection(entries, ample, stock, 2)) {
            while (!p.step()) {}
            expected = List.copyOf(p.path());
            if (expected.isEmpty() || !p.loans().isEmpty()) throw new AssertionError(ample.diagnostics());
        }
        long spent = ample.searchWork();
        int resumes = 0;
        for (long split = (spent + 1) / 2; split <= spent; split++) {
            var bgt = new PlanningBudget(0, split * 8, 60_000, 8192, 16L << 20, () -> false, System::nanoTime);
            try (var p = projection(entries, bgt, stock, 2)) {
                if (pause(p, bgt, split)) {
                    resumes++;
                    while (!p.step()) {}
                }
                if (!p.loans().isEmpty() || !expected.equals(p.path()))
                    throw new AssertionError("lost suffix at " + split + " " + bgt.diagnostics());
            }
            if (bgt.reservedBytes() != 0) throw new AssertionError("suspended storage");
        }
        if (resumes == 0) throw new AssertionError("no retained antichain");
        var stop = new AtomicBoolean();
        var cut = new PlanningBudget(0, 4 * spent, 60_000, 8192, 16L << 20, stop::get, System::nanoTime);
        try (var p = projection(entries, cut, stock, 2)) {
            if (!pause(p, cut, spent / 2)) throw new AssertionError("expected suspended search");
            stop.set(true);
            try {
                while (!p.step()) {}
                throw new AssertionError("continued after cancellation");
            } catch (CancellationException expectedStop) {}
        }
        if (cut.reservedBytes() != 0) throw new AssertionError("suspended cancellation leak");
        var request = new PlanningBudget(0, 1050, 1050, 8192, 64L << 20, () -> false, System::nanoTime);
        try (var work = new CapturedCatalog<>(entries).begin("T", 2, stock, false, true, request)
                .conditionalPreviews(true)) {
            while (!work.step()) {}
            var plan = work.result().plan();
            if (!plan.status().executable() || !plan.missingExact().isEmpty()) throw new AssertionError(request.diagnostics());
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
        }
        if (request.reservedBytes() != 0) throw new AssertionError("handoff leak");
        System.out.println("Checked " + resumes + " search cuts");
        coldPressure(entries, stock, spent);
    }

    private static void coldPressure(List<CapturedCatalog.Entry<String>> entries, Map<String, Long> stock, long spent) {
        // Only real reservations can displace a suspended search. The
        // number of work units does not predict a model's column count.
        for (int[] limit : new int[][]{{1050, 40}, {1050, 56}, {60_000_000, 24}}) {
            var memory = new PlanningMemory(limit[1] * 1024L);
            var b = new PlanningBudget(0, limit[0], limit[0], 8192, 16L << 20, () -> false, System::nanoTime)
                    .memory(memory);
            check(entries, stock, 2, Map.of(), b);
            if (memory.used() != 0) throw new AssertionError("account leak");
            b.closeMemory();
        }
        var b = new PlanningBudget(0, 4 * spent, 60_000, 8192, 16L << 20, () -> false, System::nanoTime);
        try (var p = projection(entries, b, stock, 2)) {
            if (!pause(p, b, spent / 2)) throw new AssertionError("no active search");
            long held = b.reservedBytes();
            if (!p.parkable() || p.releaseFor(held + 1) || !p.releaseFor(1) || !p.parkable() || b.reservedBytes() >= held)
                throw new AssertionError("an optional cache can cover the shortfall");
            if (!p.releaseFor(b.reservedBytes()) || p.parkable() || !p.step() || !p.path().isEmpty())
                throw new AssertionError("resumed a retired antichain");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("retired storage");
        // A refusal before the first model row cannot expose uninitialized stock.
        var small = budget(1023, new AtomicBoolean());
        try (var cold = new CapturedFlowAllocation<>(GraphMode.FULL, entries, Map.of(), "T", 2, stock, Set.of(), Map.of(), true, small)) {
            if (!cold.step() || cold.tryDirectStock())
                throw new AssertionError("started stock from an incomplete index");
        }
        // Cancel inside the first reservation under a parked demand frontier.
        PlanningBudget.Parked marker = bytes -> false;
        var active = new PlanningBudget[1];
        active[0] = new PlanningBudget(0, 1050, 1050, 8192, 16L << 20, () -> {
            var previous = active[0].parked(marker);
            active[0].parked(previous);
            return previous instanceof CapturedDemandClosure<?>;
        }, System::nanoTime);
        var request = active[0];
        request.parked(marker);
        try (var work = new CapturedCatalog<>(entries).begin("T", 2, stock, false, true, request)
                .conditionalPreviews(true)) {
            while (!work.step()) {
                if (request.parked(marker) != marker) throw new AssertionError("leaked worker hook across yield");
            }
            throw new AssertionError("did not cancel inside the count turn");
        } catch (CancellationException expected) {
            if (request.parked(null) != marker || request.reservedBytes() != 0)
                throw new AssertionError("cancelled count turn leaked a hook or reservation");
        }
    }

    private static void resumedPreview() {
        // The demand frontier resumes after its count owner closed. A
        // verified bill still needs the original-stock check to run.
        var ab = slot(material("A", 1), material("B", 1));
        var entries = List.of(
                rule("X", List.of(ab), "X", 1),
                rule("T2", List.of(take("Y", 2)), "T", 1),
                rule("Y", List.of(ab), "Y", 1),
                rule("T1", List.of(take("X", 1), take("Y", 1)), "T", 1),
                rule("wild", List.of(take("P", 1)), "Y", 2));
        var b = new PlanningBudget(0, 245, 8192, 8192, 512L << 10, () -> false, System::nanoTime);
        // Both finishers need two units. A single A supplies one unit.
        // A second raw input, one intermediate, or one double lot from P suffices.
        var shortfall = check(entries, Map.of("A", 1L, "B", 0L, "D", 4L), 1, null, b);
        var bill = shortfall.missingExact();
        if (bill.size() != 1 || !bill.containsValue(BigInteger.ONE) ||
                !Set.of("A", "B", "P", "X", "Y").containsAll(bill.keySet()))
            throw new AssertionError("Lost the one-unit physical repair: " + bill);
        if (shortfall.status().model() == PlanningStatus.Model.INCOMPLETE && shortfall.refillOptimality() != null)
            throw new AssertionError("Incomplete candidate inherited a refill proof");
    }

    private static void tightBinding() {
        // The material exchange produces X and Y from A and C. Each
        // delivery needs one fuel, which has no producer in this catalog.
        var entries = List.of(
                rule("deliver", List.of(take("X", 1), take("Y", 1), take("fuel", 1)), "T", 1),
                rule("XA", List.of(slot(material("B", 1), material("A", 1))), "X", 1),
                rule("YC", List.of(slot(material("D", 1), material("C", 1))), "Y", 1),
                rule("YX", List.of(take("X", 1)), "Y", 1),
                rule("return", List.of(take("D", 1)), "C", 1),
                rule("direct", List.of(take("B", 1), take("D", 1), take("fuel", 1)), "T", 1),
                rule("XY", List.of(take("Y", 1)), "X", 1));
        for (long fuel : new long[]{2, 3}) {
            var stock = Map.of("A", 3L, "B", 1L, "C", 3L, "D", 1L, "fuel", fuel);
            // Either cap may be the limiting resource while the optional
            // closure is live. Both must preserve the same verified bill.
            for (boolean shared : new boolean[]{true, false}) {
                var memory = new PlanningMemory(shared ? 40L << 10 : 1L << 20);
                var b = new PlanningBudget(0, 48_000, 48_000, 8192, shared ? 1L << 20 : 40L << 10,
                        () -> false, System::nanoTime).memory(memory);
                check(entries, stock, 3, fuel < 3 ? Map.of("fuel", BigInteger.ONE) : Map.of(), b);
                if (memory.used() != 0 || b.reservedBytes() != 0) throw new AssertionError("binding owner leak");
                b.closeMemory();
            }
        }
    }

    private static void guards() {
        var a = rule("a", List.of(take("r", 1)), "A", 1);
        var b = rule("b", List.of(take("r", 1)), "B", 1);
        var f = rule("f", List.of(take("A", 1)), "B", 1);
        var g = rule("g", List.of(take("B", 1)), "A", 1);
        var goal = rule("goal", List.of(slot(material("A", 1), material("B", 1))), "T", 1);
        var second = rule("pair", List.of(take("r", 1)), "B", 2);
        var joint = new CapturedCatalog.Entry<>("both", "both", new CapturedRecipe<>(
                List.of(take("r", 1)), List.of(new Amount<>("A", 1), new Amount<>("B", 1)), false, false));
        for (var entries : List.of(
                // The second producer is twice as cheap. A one-way exchange
                // cannot be treated as a reversible pool.
                List.of(goal, a, f, second),
                // A positive coproduct can invalidate both prices at once.
                List.of(goal, a, b, joint),
                // An unseen cheaper source invalidates a putative raw bound.
                List.of(goal, a, b, f, g, rule("extra", List.of(take("z", 1)), "B", 1)),
                // Negative net payment if a circulating commodity grows.
                List.of(goal, a, b, f, g, rule("grow", List.of(take("A", 1)), "B", 2)))) {
            var budget = budget(16L << 20, new AtomicBoolean());
            try (var probe = projection(entries, budget)) {
                while (!probe.step()) {}
                if (!probe.path().isEmpty()) throw new AssertionError("uncertified batch " + budget.diagnostics());
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("decline leak");
        }
        var large = new ArrayList<>(List.of(a, b, f, g, goal));
        for (int i = 0; i < 90; i++) large.add(rule("extra" + i, List.of(take("r", i + 2)), "A", 1));
        for (int ticks : new int[]{0, 3, 9, 13, 16}) {
            var stop = new AtomicBoolean();
            var budget = budget(16L << 20, stop);
            try (var probe = projection(large, budget)) {
                for (int i = 0; i < ticks; i++) if (probe.step()) throw new AssertionError("short test");
                stop.set(true);
                while (!probe.step()) {}
                throw new AssertionError("ignored cancellation");
            } catch (CancellationException expected) {
                if (budget.reservedBytes() != 0) throw new AssertionError("cancel leak");
            }
        }
        var small = budget(4096, new AtomicBoolean());
        try (var probe = projection(large, small)) {
            while (!probe.step()) {}
            if (!probe.path().isEmpty()) throw new AssertionError("partial word");
        }
        if (small.reservedBytes() != 0) throw new AssertionError("storage leak");
    }

    public static void main(String[] args) {
        pausedStock();
        resumedPreview();
        tightBinding();
        shuffledMarkets();
        coldInputs();
        guards();
        System.out.println("144 shuffled markets, 12 with emitter variants, cold sources, unsafe contractions, cancellation and storage passed");
    }
}
