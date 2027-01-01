// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Independent physical search over pending jobs, currency and unexchanged returns. */
public final class ReturnedBatchPoolTest {
    private record State(int mask, int stock, int scrap) {}
    private record Job(int pay, int scrap) {}

    private static boolean executable(List<Job> jobs, int cost, int out, int raw, int waste) {
        var pending = new ArrayDeque<State>();
        var states = new HashSet<State>();
        pending.add(new State((1 << jobs.size()) - 1, raw, waste));
        while (!pending.isEmpty()) {
            var s = pending.remove();
            if (!states.add(s)) continue;
            if (s.mask == 0) return true;
            if (s.scrap >= cost) pending.add(new State(s.mask, s.stock + out, s.scrap - cost));
            for (int i = 0; i < jobs.size(); i++) {
                var j = jobs.get(i);
                if ((s.mask & (1 << i)) != 0 && s.stock >= j.pay)
                    pending.add(new State(s.mask ^ (1 << i), s.stock - j.pay, s.scrap + j.scrap));
            }
        }
        return false;
    }

    private static GraphRecipe<String> r(String id, String key, long n, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(key, n)), outputs);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 250000, 250000, 8192, 16L << 20, () -> false, System::nanoTime);
    }

    private static void enumerate() {
        var random = new Random(184323);
        for (int trial = 0; trial < 512; trial++) {
            int n = 1 + random.nextInt(5), price = 1 + random.nextInt(4), out = 1 + random.nextInt(3);
            var rules = new ArrayList<GraphRecipe<String>>();
            var inputs = new ArrayList<GraphRecipe.Slot<String>>();
            rules.add(r("collect", "W", price, Map.of("R", (long) out)));
            var jobs = new ArrayList<Job>();
            var stock = new LinkedHashMap<String, Long>();
            for (int i = 0; i < n; i++) {
                int refunds = 1 + random.nextInt(3), copies = i < 2 ? 1 + random.nextInt(2) : 1;
                int unit = 1 + random.nextInt(3), held = random.nextInt(2);
                String name = "p" + i;
                var job = new Job(refunds * out + random.nextInt(4), refunds * price);
                for (int j = 0; j < copies; j++) jobs.add(job);
                if (held > 0) stock.put(name, (long) held);
                inputs.add(new GraphRecipe.Slot<>(name, held + copies * unit - random.nextInt(unit)));
                rules.add(r(name, "R", job.pay, Map.of(name, (long) unit, "W", (long) job.scrap)));
            }
            rules.add(new GraphRecipe<>("T", "T", inputs, Map.of("T", 1L)));
            Collections.shuffle(rules, random);
            int raw = random.nextInt(12), waste = random.nextInt(price * 3);
            stock.put("R", (long) raw);
            stock.put("W", (long) waste);
            int gap = 0;
            while (!executable(jobs, price, out, raw + gap, waste)) gap++;
            var b = budget();
            try (var search = new SeriesBatchAllocation<>(new GraphCompiler<>(rules), "T", 1, stock,
                    Map.of(), Set.of(), true, false, b, System.nanoTime())) {
                while (!search.step()) {}
                var p = search.result();
                var expected = gap == 0 ? Map.of() : Map.of("R", BigInteger.valueOf(gap));
                if (p == null || !p.missingExact().equals(expected) || p.status().executable() != (gap == 0) ||
                        search.minimumShortfall() != (gap > 0))
                    throw new AssertionError("trial " + trial + ", " + jobs + " expected " + expected +
                            " got " + (p == null ? null : p.missingExact()));
                var actual = PlanVerifier.initialExact(p.steps(), p.recipes(), "T", 1, p.seeds());
                if (!actual.equals(p.initialExact())) throw new AssertionError("wrong initial vector");
                var funded = new GraphPlan<>("T", 1, false, p.steps(), p.recipes(), actual,
                        p.seeds(), Map.of(), PlanningStatus.funded(), 0, 0);
                PlanVerifier.verify(funded);
                PlanVerifier.verifyRuntimeInventory(funded);
            }
            if (b.reservedBytes() != 0) throw new AssertionError("workspace leak");
        }
    }

    private static void invalid() {
        for (String kind : List.of("partial", "gain", "alternative", "external", "extra", "coupled", "shared",
                "reserve", "overflow", "memory", "cancel")) {
            var rules = new ArrayList<GraphRecipe<String>>();
            rules.add(r("return", "W", 2, Map.of("R", kind.equals("overflow") ? Long.MAX_VALUE : 3L)));
            rules.add(r("work", "R", 4, Map.of("X", 1L, "W", switch (kind) {
                case "partial" -> 3L;
                case "gain", "overflow" -> 4L;
                default -> 2L;
            })));
            var slots = new ArrayList<>(List.of(new GraphRecipe.Slot<>("X", 1)));
            if (kind.equals("coupled")) slots.add(new GraphRecipe.Slot<>("W", 1));
            if (kind.equals("shared")) slots.add(new GraphRecipe.Slot<>("R", 1));
            if (kind.equals("extra")) rules.add(r("free", "A", 1, Map.of("W", 2L)));
            if (kind.equals("alternative")) rules.add(r("other", "A", 1, Map.of("R", 1L)));
            rules.add(new GraphRecipe<>("T", "T", slots, Map.of("T", 1L)));
            var b = budget();
            long held = kind.equals("memory") ? b.availableBytes() - 2048 : 0;
            b.reserve(held);
            try (var search = new SeriesBatchAllocation<>(new GraphCompiler<>(rules), "T", 10, Map.of(),
                    kind.equals("reserve") ? Map.of("W", 1L) : Map.of(),
                    kind.equals("external") ? Set.of("W") : Set.of(), true, false, b, System.nanoTime())) {
                if (kind.equals("cancel")) {
                    search.step();
                    b.cancel();
                    try { search.step(); throw new AssertionError("missing cancellation"); }
                    catch (CancellationException expected) {}
                } else {
                    while (!search.step()) {}
                    if (search.result() != null || search.minimumShortfall()) throw new AssertionError(kind);
                }
            }
            b.release(held);
            if (b.reservedBytes() != 0) throw new AssertionError(kind + " leaked");
        }
    }

    public static void main(String[] args) {
        enumerate();
        invalid();
        System.out.println("ReturnedBatchPoolTest passed 512 physical enumerations and 11 invalid/limit controls");
    }
}
