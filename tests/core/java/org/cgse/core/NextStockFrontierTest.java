// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.cgse.core.CapturedRecipe.*;

/** Alternative slots, charged before their own receipts, with changing branch scores. */
public final class NextStockFrontierTest {
    private static void check(boolean condition, Object detail) {
        if (!condition) throw new AssertionError(detail);
    }

    // Each word contains one entry per key. Repeated letters give its stack
    // size. The first word is production, each subsequent word is a slot.
    private static Map<String, Long> amounts(String word, long scale) {
        var result = new LinkedHashMap<String, Long>();
        for (String key : word.split("")) result.merge(key, key.equals("T") ? 1L : scale, Math::addExact);
        return result;
    }

    private static List<CapturedCatalog.Entry<String>> rules(long scale, String... descriptions) {
        var rules = new ArrayList<CapturedCatalog.Entry<String>>();
        for (String description : descriptions) {
            var words = description.split(" ");
            var outputs = new ArrayList<Amount<String>>();
            amounts(words[0], scale).forEach((k, n) -> outputs.add(new Amount<>(k, n)));
            var inputs = new ArrayList<Input<String>>();
            for (int index = 1; index < words.length; index++) {
                var choices = new ArrayList<Candidate<String>>();
                amounts(words[index], scale).forEach((k, n) -> choices.add(new Candidate<>(new Amount<>(k, n), null, false)));
                inputs.add(new Input<>(1, choices));
            }
            String id = "recipe" + rules.size();
            rules.add(new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs, outputs, false, false)));
        }
        return rules;
    }

    private static void funded(String held, String... descriptions) {
        for (long scale : new long[]{1, 100_000_000}) {
            var catalog = new CapturedCatalog<>(rules(scale, descriptions));
            var stock = amounts(held, scale);
            for (boolean preview : new boolean[]{true, false}) {
                var budget = new PlanningBudget(0, 300_000, 300_000, 8192, 64L << 20, () -> false, System::nanoTime);
                try (var work = catalog.begin("T", 2, stock, false, true, budget)
                        .graphMode(GraphMode.FULL).conditionalPreviews(preview)) {
                    while (!work.step()) {}
                    var plan = work.result().plan();
                    check(plan.status().executable() && plan.missingExact().isEmpty(), budget.diagnostics());
                    NextBindingSessionTest.evidence(work, GraphMode.FULL, false, false);
                    PlanVerifier.verify(plan);
                    PlanVerifier.verifyRuntimeInventory(plan);
                    plan.initialExact().forEach((k, n) -> check(n.compareTo(BigInteger.valueOf(stock.getOrDefault(k, 0L))) <= 0, k));
                }
                check(budget.reservedBytes() == 0, budget.reservedBytes());
            }
        }
    }

    private static void inventoryFirst() {
        // BD -> CA, CD -> CA, C -> EE, EEA -> T twice.
        funded("EEDDB", "CD CA DB", "D EADD B", "D BA", "D C", "EE CBB", "D A",
                "CA DA CC", "E EC", "D ADD EC", "CA AABC CD", "T E BE A");
        // D -> C twice, CA -> T twice. The B stack is not required.
        funded("DDDBAA", "C AED", "B BA", "CC BB", "A CEE B", "C CCD", "DD C DC",
                "B BAA", "B AAC", "AC E BBA", "D ACB", "T AC A");
        // DD -> CA, AA -> CA twice, C -> E twice, EC -> T twice.
        funded("DDAAC", "A DAB EEDCC", "CA DDAACC", "E CDDB", "D EEA AEE", "B A CC",
                "E BE", "D D", "E DDE", "EE EE", "D D", "T E C");
    }

    private static void boundaries() {
        var rules = rules(1, "T AB AB", "T A A", "A A");
        for (int i = 0; i < 5; i++) {
            var cancel = new AtomicBoolean();
            var budget = new PlanningBudget(0, 300_000, 300_000, 8192, i == 0 ? 512 : 1L << 20,
                    cancel::get, System::nanoTime);
            var stock = i == 1 ? Map.of("A", 1L) : Map.of("A", 3L, "B", 1L, "T", 1L);
            var seeds = i == 3 ? Map.of("B", 1L) : Map.<String, Long>of();
            try (var walk = CapturedStockFrontier.begin(rules, rules.size(), x -> x, Set.of("A", "B", "T"),
                    Map.of(), "T", 2, stock, Set.of(), seeds, true, budget)) {
                if (i == 0) {
                    check(walk == null, "unfunded workspace");
                } else if (i == 2) {
                    check(!walk.step(), "walk did not yield");
                    cancel.set(true);
                    walk.step();
                    throw new AssertionError("cancel ignored");
                } else {
                    while (!walk.step()) {}
                    check(walk.path().size() == (i == 4 ? 2 : 0), walk.path());
                }
            } catch (CancellationException cancelled) {
                check(i == 2, cancelled);
            }
            check(budget.reservedBytes() == 0, budget.reservedBytes());
        }
    }

    // A single lot buys three A. With at most five A the amplifier
    // cannot fire twice to reach the six B needed for feedback. Nor can
    // the direct four-T source run on less than four R. Two lots suffice.
    private static void marginalStock() {
        for (long unit : new long[] { 1, 13, 100_000_000 }) {
            var list = rules(unit, "T A", "AAA RR", "BBBB AAA", "AAAAAAAAAA BBBBBB",
                    "TTTT RRRR", "T AAAAA");
            for (int order = 0; order < 2; order++) {
                if (order != 0) java.util.Collections.reverse(list);
                var catalog = new CapturedCatalog<>(list);
                long paidWork = 0;
                for (long shortage : new long[] { 0, 1, unit }) {
                    var stock = Map.of("R", 4 * unit - shortage, "A", 2 * unit);
                    var b = new PlanningBudget(0, 120_000, 120_000, 8192, 64L << 20,
                            () -> false, System::nanoTime);
                    try (var work = catalog.begin("T", 7, stock, false, true, b)
                            .graphMode(GraphMode.FULL).conditionalPreviews(true)) {
                        boolean closed = false;
                        while (!work.step()) {
                            var live = work.latest();
                            if (closed) check(live.status().originalInfeasible() && live.plan() != null &&
                                    !live.plan().status().conditionalPreview(), "exact stock judgment lost");
                            closed |= live.status().originalInfeasible() && live.plan() != null && !live.plan().status().conditionalPreview();
                        }
                        var plan = work.result().plan();
                        check(plan != null && plan.status().executable() == (shortage == 0), b.diagnostics());
                        check(plan.missingExact().equals(shortage == 0 ? Map.of()
                                : Map.of("R", BigInteger.valueOf(shortage))), b.diagnostics());
                        var funded = plan.status().executable() ? plan : new GraphPlan<>("T", 7, false, plan.steps(),
                                plan.recipes(), plan.initialExact(), plan.seeds(), Map.of(),
                                PlanningStatus.funded(), 0, 0);
                        PlanVerifier.verify(funded);
                        PlanVerifier.verifyRuntimeInventory(funded);
                        plan.initialExact().forEach((k, v) -> check(v.compareTo(BigInteger.valueOf(
                                stock.getOrDefault(k, 0L)).add(plan.missingExact().getOrDefault(k, BigInteger.ZERO))) <= 0, k));
                        // This fully materialized graph also has a solver-side inventory proof.
                        // Independently replay the exact funded or supplied physical word.
                        var replay = NextBindingSessionTest.replay(work, GraphMode.FULL);
                        check(work.coverage().complete() && work.originalProofComplete() == (shortage != 0) &&
                                work.latest().status().originalInfeasible() == (shortage != 0), replay);
                        if (shortage == 0) paidWork = b.searchWork();
                        else check(b.searchWork() < paidWork * 20, "unit=" + unit + " order=" + order +
                                " shortage=" + shortage + " paidWork=" + paidWork + " search=" + b.searchWork() +
                                " " + replay.checked() + " " + b.diagnostics());
                    }
                    check(b.reservedBytes() == 0, b.reservedBytes());
                }
            }
        }
    }

    public static void main(String[] args) {
        marginalStock();
        inventoryFirst();
        boundaries();
    }
}
