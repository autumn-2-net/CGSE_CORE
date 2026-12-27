// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A legal withdrawal can leave enough for each individual input but too little for a complete restart. */
public final class StartupLotPreservationTest {
    private static PlanningBudget budget(boolean next) {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 32L << 20, () -> false, System::nanoTime, next);
    }

    private static void check(boolean ok, String context) {
        if (!ok) throw new AssertionError(context);
    }

    private static GraphRecipe.Slot<String> take(String key, long n) {
        return new GraphRecipe.Slot<>(key, n);
    }

    private static GraphRecipe.Slot<String> read(String key) {
        return new GraphRecipe.Slot<>(key, 1, 0, true, true);
    }

    private static GraphRecipe<String> row(String id, List<GraphRecipe.Slot<String>> in, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, in, out);
    }

    private static void verify(String label, GraphPlan<String> plan, Map<String, Long> stock) {
        check(plan.feasible() && plan.missingExact().isEmpty(), label + " " + plan.result() + " " + plan.missingExact());
        PlanVerifier.verify(plan);
        plan.initialExact().forEach((k, n) ->
                check(n.compareTo(BigInteger.valueOf(stock.getOrDefault(k, 0L))) <= 0, label + " overdrew " + k));
    }

    // A -> B and all reads preserve A+B. Before the first gain, two B must coexist.
    // Count actual deliveries, including delivery from stock with no recipe at all.
    private static void checkLot(String label, GraphPlan<String> p, Map<String, Long> stock) {
        var summary = SequenceSummary.of(p.steps(), p.recipes());
        var left = BigInteger.valueOf(stock.get("A") - (p.target().equals("A") ? p.amount() : 0))
                .add(BigInteger.valueOf(stock.getOrDefault("B", 0L))).add(summary.delta("A")).add(summary.delta("B"));
        check(left.compareTo(BigInteger.TWO) >= 0, label + " spent last lot " + p.patternTimesExact());
    }

    private static GraphPlan<String> solve(String label, GraphCompiler<String> compiler, String target,
                                          Map<String, Long> stock, boolean next, boolean preserve, GraphPlan<String> prior) {
        var b = budget(next);
        var w = new GraphPlanningWork<>(compiler, target, 1L, stock, preserve, !target.equals("A"), b);
        try {
            if (prior != null) w.reuseCandidate(prior);
            while (!w.step()) {}
            var p = w.result();
            verify(label, p, stock);
            return p;
        } finally {
            w.close();
            check(b.reservedBytes() == 0, label + " planner leak");
        }
    }

    private static void finite(String mode, boolean next, boolean reverse) {
        boolean solo = mode.equals("direct") || mode.equals("single");
        boolean charged = mode.equals("charge"), open = mode.equals("open");
        String target = mode.equals("direct") ? "A" : "T";
        var make = row("make", List.of(take("A", 1)), Map.of("T", 1L));
        var move = mode.equals("moveRead") ? row("move", List.of(read("C"), take("A", 1)), Map.of("B", 1L, "C", 1L))
                : row("move", List.of(take("A", 1)), Map.of("B", 1L));
        var batch = mode.equals("batchRead")
                ? row("batch", List.of(read("C"), take("B", 2), take("R", 1)), Map.of("A", 3L, "C", 1L))
                : row("batch", solo ? List.of(take("B", 2)) : List.of(take("B", 2), take("R", 1)), Map.of("A", 3L));
        var rows = new ArrayList<>(target.equals("A") ? List.of(move, batch) : List.of(make, move, batch));
        if (mode.startsWith("read") || mode.startsWith("return") || charged) {
            String key = mode.endsWith("A") ? "A" : "B";
            var input = mode.startsWith("read") ? read(key) : new GraphRecipe.Slot<>(key, 1, 0, charged, false);
            var other = row("other", List.of(input), Map.of(key, 1L, "Z", 1L));
            // A non-reusable configuration is charged once per push. Two runs can create a spare B.
            long net = other.dispatchOutputs(2).getOrDefault(key, 0L) - other.dispatchInputs(2).getOrDefault(key, 0L);
            check(net == (charged ? 1 : 0), mode + " physical rate");
            rows.add(other);
        } else if (open) rows.add(row("open", List.of(take("X", 1)), Map.of("B", 1L)));
        if (reverse) Collections.reverse(rows);
        var compiler = new GraphCompiler<>(rows);
        var word = target.equals("A") ? SequenceSummary.<String>empty() : SequenceSummary.recipe(make);
        for (long n : new long[]{2, 3}) {
            var stock = solo ? Map.of("A", n) : Map.of("A", n, "R", 1L, "C", 1L, "X", 1L);
            var label = mode + " next=" + next + " reverse=" + reverse + " A=" + n;
            boolean lost = n == 2 && !open && !charged;
            var b = budget(next);
            try (var guard = new SeedStartupGuard<>(compiler.verificationCatalog(), word, stock, Map.of(), Set.of(), target, 1, b)) {
                while (!guard.step()) {}
                check(guard.lost().equals(lost ? Map.of("A", 2L) : Map.of()), label + " reserve=" + guard.lost());
            }
            check(b.reservedBytes() == 0, label + " guard leak");
            var p = solve(label, compiler, target, stock, next, true, null);
            if (!open && !charged) checkLot(label, p, stock);
        }
    }

    private static void wide(boolean next) {
        var old = row("old", List.of(take("A", 1), take("B", 1)), Map.of("T", 1L));
        var alt = row("alt", List.of(take("R", 1)), Map.of("T", 1L));
        var stock = Map.of("A", 2L, "B", 1L, "R", 1L);
        var prior = solve("prior", new GraphCompiler<>(List.of(old)), "T", stock, next, true, null);
        check(prior.patternTimes().equals(Map.of("old", 1L)), "missing prior witness");
        for (long lot : new long[]{5, Long.MAX_VALUE - 2, Long.MAX_VALUE - 1}) {
            // After old only A=1 remains. To pay gain without B requires lot+2 A.
            // This can exceed long even when both recipe quantities fit individually.
            var split = row("split", List.of(take("A", lot)), Map.of("B", 3L));
            var gain = row("gain", List.of(take("A", 2), take("B", 1)), Map.of("A", lot + 1));
            for (boolean reverse : new boolean[]{false, true}) {
                var rows = reverse ? List.of(old, alt, split, gain) : List.of(alt, old, split, gain);
                for (boolean warm : new boolean[]{false, true}) {
                    var label = "lot=" + lot + " next=" + next + " oldFirst=" + reverse + " warm=" + warm;
                    var p = solve(label, new GraphCompiler<>(rows), "T", stock, next, true, warm ? prior : null);
                    check(p.patternTimes().equals(Map.of("alt", 1L)), label + " used=" + p.patternTimesExact());
                }
            }
        }
    }

    private static CapturedRecipe.Input<String> slot(long n, String... keys) {
        return new CapturedRecipe.Input<>(1, Arrays.stream(keys).map(k ->
                new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(k, n), null, false)).toList());
    }

    private static CapturedCatalog.Entry<String> entry(String id, List<CapturedRecipe.Input<String>> inputs, String out, long n) {
        var recipe = new CapturedRecipe<>(inputs, List.of(new CapturedRecipe.Amount<>(out, n)), true, false);
        return new CapturedCatalog.Entry<>(id, id, recipe);
    }

    private static CapturedCatalog.Entry<String> disconnectedTool() {
        var wear = new StateFamily<String>() {
            public String id() { return "wear"; }
            public boolean accepts(String state) { return "tool".equals(state); }
            public long capacity(String state) { return accepts(state) ? 1 : 0; }
            public String nominalAfterOne(String state) { return null; }
            public Set<String> monotoneWearTerminals() { return Set.of(); }
        };
        var tool = new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>("tool", 1), null, false, false, wear);
        return entry("unrelated", List.of(new CapturedRecipe.Input<>(1, List.of(tool))), "Z", 1);
    }

    private static void projected(String mode, boolean next, boolean complete) {
        boolean state = mode.equals("state");
        var raw = mode.equals("alt") ? slot(1, "R", "S") : slot(1, "R");
        var entries = new ArrayList<>(List.of(entry("make", List.of(slot(1, "A")), "T", 1),
                entry("move", List.of(slot(1, "A")), "B", 1), entry("batch", List.of(slot(2, "B"), raw), "A", 3)));
        if (state) entries.add(disconnectedTool());
        if (mode.equals("unused")) entries.add(entry("unused", List.of(slot(2, "A")), "Z", 1));
        var sources = new LinkedHashMap<String, List<Integer>>();
        sources.put("T", List.of(0));
        sources.put("B", List.of(1));
        sources.put("A", List.of(2));
        if (entries.size() > 3) sources.put("Z", List.of(3));
        var make = new GraphRecipe<>("make#0", "make", List.of(new GraphRecipe.Slot<>("A", 1, 0)), Map.of("T", 1L));
        var word = new GraphPlan<>("T", 1, true, new PlanStep.Batch(make.id(), 1), Map.of(make.id(), make),
                Map.of("A", 1L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(word);
        var catalog = new CapturedCatalog<>(entries, complete);
        for (long n : new long[]{2, 3}) {
            var stock = state ? Map.of("A", n, "R", 1L, "tool", 1L) : Map.of("A", n, "R", 1L);
            var label = mode + " next=" + next + " complete=" + complete + " A=" + n;
            var b = budget(next);
            try (var guard = new CapturedStartupVerification<>(entries, sources, word, stock, Set.of(), b, state)) {
                while (!guard.step()) {}
                check(guard.accepted() == (n == 3), label + " " + guard.reason());
            }
            check(b.reservedBytes() == 0, label + " captured guard leak");
            var account = budget(next);
            var p = catalog.plan("T", 1, stock, true, true, account).plan();
            verify(label, p, stock);
            checkLot(label, p, stock);
            check(account.reservedBytes() == 0, label + " catalog leak");
        }
    }

    public static void main(String[] args) {
        var groups = args.length == 0 ? List.of("finite", "read", "wide", "projected", "state") : List.of(args);
        for (String group : groups) for (boolean next : new boolean[]{false, true}) {
            switch (group) {
                case "finite" -> {
                    for (String mode : List.of("base", "single", "direct")) finite(mode, next, false);
                }
                case "read" -> {
                    for (String mode : List.of("readA", "readB", "returnA", "returnB", "moveRead", "batchRead", "charge", "open"))
                        for (boolean reverse : new boolean[]{false, true}) finite(mode, next, reverse);
                }
                case "wide" -> wide(next);
                case "projected" -> {
                    for (String mode : List.of("fixed", "alt", "unused"))
                        for (boolean complete : new boolean[]{false, true}) projected(mode, next, complete);
                }
                case "state" -> {
                    for (boolean complete : new boolean[]{false, true}) projected("state", next, complete);
                }
                default -> throw new IllegalArgumentException(group);
            }
        }
    }
}
