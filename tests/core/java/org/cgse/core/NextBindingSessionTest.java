// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;


import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CapturedRecipeDomainTest.check;

/** Request-level coverage. Never substitute a test allocator for the production session. */
public final class NextBindingSessionTest {
    private static final long WORK = 60_000_000, MEMORY = 128L << 20;
    private static PlanningBudget budget() {
        return new PlanningBudget(0, WORK, WORK, 8192, MEMORY, () -> false, System::nanoTime, true);
    }

    private static Input<String> row(long count, String... keys) {
        return new Input<>(1, Arrays.stream(keys).map(k -> new Candidate<>(new Amount<>(k, count), null, false)).toList());
    }

    private static CapturedCatalog.Entry<String> recipe(String id, List<Input<String>> inputs, String... outputs) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs,
                Arrays.stream(outputs).map(k -> new Amount<>(k, 1)).toList(), false, false));
    }

    private static CapturedCatalog.Result<String> solve(CapturedCatalog<String> catalog, GraphMode mode,
            Map<String, Long> stock, long n, boolean preview) {
        var b = budget();
        var work = catalog.begin("T", n, stock, false, true, b).graphMode(mode).conditionalPreviews(preview);
        try (work) { while (!work.step()) {} }
        var result = work.result();
        var plan = result.plan();
        check(b.reservedBytes() == 0, "session leak");
        var stats = java.util.regex.Pattern.compile("active_bytes=([0-9]+).*?peak_binding_bytes=([0-9]+)")
                .matcher(b.diagnostics());
        check(stats.find() && Long.parseLong(stats.group(1)) <= Long.parseLong(stats.group(2)),
                "invalid trial accounting " + b.diagnostics());
        check(!result.coverage().complete() && plan.result() != GraphPlan.Result.INFEASIBLE, b.diagnostics());
        for (var domain : result.coverage().domains()) {
            if (domain.total().compareTo(BigInteger.ONE) > 0)
                check(domain.expanded().signum() == 0, "enumerated a prefix " + domain);
        }
        if (plan.feasible()) {
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
            var replay = CapturedProof.verify(work.certificate(WORK, MEMORY), WORK, MEMORY);
            check(replay.witnessPresent() && replay.execution() == CountProof.Verdict.VERIFIED &&
                    replay.coverage() == CountProof.Verdict.VERIFIED, "unreplayable ordinal " + replay);
        }
        if (plan.feasible() || plan.conditionalPreview()) {
            var need = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "T", n, plan.seeds());
            check(need.equals(plan.initialExact()), "initial mismatch");
            check(!plan.missingExact().containsKey("T"), "borrowed target");
            need.forEach((key, value) -> check(value.subtract(BigInteger.valueOf(stock.getOrDefault(key, 0L)))
                    .max(BigInteger.ZERO).equals(plan.missingExact().getOrDefault(key, BigInteger.ZERO)), "overdraw " + key));
        }
        return result;
    }

    private static void mixedStacks() {
        String[] keys = new String[64];
        for (int i = 0; i < keys.length; i++) keys[i] = "k" + i;
        var rows = new ArrayList<>(Collections.nCopies(8, row(2, keys)));
        rows.add(row(3, keys));
        var catalog = new CapturedCatalog<>(List.of(recipe("block#nested", rows, "T")));
        var stock = new java.util.LinkedHashMap<String, Long>();
        for (int i = 0; i < keys.length; i++) stock.put(keys[i], i < 2 ? 3L : i < 18 ? 2L : 1L);
        for (var mode : GraphMode.values()) {
            var two = solve(catalog, mode, stock, 2, true);
            check(two.plan().feasible() && two.coverage().domains().get(0).additional().size() == 2,
                    "unexpected 64^9 support " + two.coverage());
            long runs = 1_000_000_000;
            var compressed = Map.of("k62", 16L * runs, "k63", 3L * runs);
            var large = solve(catalog, mode, compressed, runs, true);
            check(large.plan().feasible() && large.plan().initial().equals(compressed) &&
                    large.plan().patternTimesExact().size() == 1 &&
                    large.plan().patternTimesExact().containsValue(BigInteger.valueOf(runs)), "uncompressed production");
        }
        check(catalog.producerIndexMetrics().hits() > 0, "warm route not tested");
    }

    private static void sharedPrices() {
        // Two deliveries use 2 + 3 each. Only y can serve both producers.
        // With 2x, 3y and 2z there are seven units. Adding two x and one
        // z suffices, so a valid three-unit bill meets the lower bound.
        for (int order = 0; order < 8; order++) {
            var light = (order & 1) == 0 ? row(2, "x", "y") : row(2, "y", "x");
            var heavy = (order & 2) == 0 ? row(3, "y", "z") : row(3, "z", "y");
            var up = recipe("up", List.of(heavy), "S");
            var down = recipe("down", List.of(row(1, "S"), light), "T");
            var catalog = new CapturedCatalog<>(order < 4 ? List.of(up, down) : List.of(down, up));
            for (var mode : GraphMode.values()) {
                var paid = solve(catalog, mode, Map.of("x", 2L, "y", 5L, "z", 3L), 2, true).plan();
                check(paid.feasible(), "two producers failed " + order);
                var bill = solve(catalog, mode, Map.of("x", 2L, "y", 3L, "z", 2L), 2, true).plan();
                check(bill.conditionalPreview() && !bill.missingExact().containsKey("S") &&
                        bill.missingExact().values().stream().reduce(BigInteger.ZERO, BigInteger::add)
                                .equals(BigInteger.valueOf(3)), "shared three-unit bill " + bill.missingExact());
            }
        }
    }

    private static void projectedSlots() {
        // Every slot's first alternative consumes a coproduct of this same
        // firing. Exclude all of them before entering the joint count search.
        var source = recipe("co", Collections.nCopies(66, row(1, "U", "raw")), "T", "U");
        var catalog = new CapturedCatalog<>(List.of(source));
        var paid = solve(catalog, GraphMode.ACYCLIC, Map.of("raw", 66L, "U", 66L), 1, false);
        check(paid.plan().feasible() && paid.plan().initial().equals(Map.of("raw", 66L)) &&
                paid.coverage().domains().get(0).additional().equals(List.of(BigInteger.TWO.pow(66).subtract(BigInteger.ONE))),
                "lost physical coproduct exclusion or original ordinal");
    }

    private static void reorder() {
        for (int i = 0; i < 8; i++) {
            var ab = (i & 1) == 0 ? row(1, "A", "B") : row(1, "B", "A");
            var cd = (i & 2) == 0 ? row(1, "C", "D") : row(1, "D", "C");
            var p = recipe("P", List.of(ab, cd), "T", "U");
            var q = recipe("Q", List.of(row(1, "U")), "B", "C");
            var catalog = new CapturedCatalog<>(i < 4 ? List.of(p, q) : List.of(q, p));
            var stock = Map.of("A", 1L, "D", 1L);
            var full = solve(catalog, GraphMode.FULL, stock, 2, true).plan();
            check(full.feasible() && full.initial().equals(stock) && full.patternTimesExact().size() == 3,
                    "missed AD -> Q -> BC " + i);
            var dag = solve(catalog, GraphMode.ACYCLIC, stock, 2, false).plan();
            check(!dag.feasible() && dag.missingExact().isEmpty(), "cyclic production leaked into DAG");
            var acyclic = Map.of("A", 2L, "D", 2L);
            var direct = solve(catalog, GraphMode.ACYCLIC, acyclic, 2, false).plan();
            check(direct.feasible() && direct.initial().equals(acyclic) &&
                    direct.patternTimesExact().size() == 1, "discarded legal acyclic route " + i);
        }
    }

    private static void switchStock() {
        var p = recipe("root", List.of(row(1, "a{0}", "a{1}", "a{2}")), "T");
        var q = recipe("producer", List.of(row(1, "b{0}", "b{1}")), "a{2}");
        var catalog = new CapturedCatalog<>(List.of(q, p));
        for (var mode : GraphMode.values()) {
            for (String key : List.of("a{0}", "b{1}", "a{1}", "b{0}")) {
                var stock = Map.of(key, 1L);
                var plan = solve(catalog, mode, stock, 1, false).plan();
                check(plan.feasible() && plan.initial().equals(stock), "stale binding " + key);
            }
            var unpaid = solve(catalog, mode, Map.of(), 1, false).plan();
            check(!unpaid.feasible() && unpaid.missingExact().isEmpty(), "silent loan");
            var preview = solve(catalog, mode, Map.of(), 1, true).plan();
            check(preview.conditionalPreview() && preview.missingExact().size() == 1 &&
                    !preview.missingExact().containsKey("a{2}"), "borrowed intermediate");
        }
    }

    private static void interrupt() {
        var catalog = new CapturedCatalog<>(List.of(recipe("P", List.of(row(1, "a", "b")), "T")));
        for (int interrupt = 0; interrupt < 3; interrupt++) {
            var b = budget();
            try (var work = catalog.begin("T", 1, Map.of("b", 1L), false, true, b)) {
                String event = interrupt == 0 ? "candidate_terminal@" : "verified; mode=FULL";
                while (!b.diagnostics().contains(event)) check(!work.step(), "no checkpoint " + event);
                if (interrupt == 2) {
                    b.cancel();
                    CapturedRecipeDomainTest.expect(CancellationException.class, work::step);
                } else {
                    var handoff = work.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.MEMORY_LIMIT));
                    if (interrupt == 0) check(handoff.plan().result() == GraphPlan.Result.MEMORY_LIMIT &&
                            handoff.plan().recipes().isEmpty(), "unverified publication");
                    else check(handoff.plan().feasible() &&
                            handoff.coverage().domains().get(0).additional().equals(List.of(BigInteger.ONE)), "lost ordinal");
                }
            }
            check(b.reservedBytes() == 0, "interrupted trial leak");
        }
    }

    public static void main(String[] args) {
        mixedStacks();
        sharedPrices();
        projectedSlots();
        reorder();
        switchStock();
        interrupt();
        System.out.println("NEXT sparse session, independent replay, hot capture, pairing and handoff passed");
    }
}
