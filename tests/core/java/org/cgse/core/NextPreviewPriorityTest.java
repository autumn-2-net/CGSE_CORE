// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.cgse.core.CapturedRecipe.*;

/** Credit is a last resort. A restricted projection cannot exclude a funded plan. */
public final class NextPreviewPriorityTest {
    private static final long WORK = 60_000_000L, MEMORY = 128L << 20;

    public static void main(String[] args) {
        for (boolean preview : List.of(false, true)) {
            crossed(preview);
            for (var mode : GraphMode.values()) {
                for (long raw = 0; raw <= 2; raw++) cyclicAlternative(mode, preview, raw);
                for (boolean reusable : List.of(false, true)) {
                    paid(configured(reusable), 1, Map.of("A", 1L, "D", 1L), mode, preview, WORK);
                }
                competingStacks(mode, preview);
            }
        }
        configuredPaid();
        for (var limit : List.of(PlanningStatus.Stop.SEARCH_LIMIT, PlanningStatus.Stop.MEMORY_LIMIT,
                PlanningStatus.Stop.TIMEOUT)) handoff(limit, false);
        handoff(PlanningStatus.Stop.SEARCH_LIMIT, true);
        handoff(null, false);
    }

    private static void crossed(boolean preview) {
        var p = recipe("P", List.of(slot("a", "b", "c"), slot("x", "y", "z")), "T", "U");
        var q = recipe("Q", List.of(slot("U"), slot("S")), "c", "y", "V");
        var r = recipe("R", List.of(slot("U"), slot("V")), "b", "z");
        var stock = Map.of("a", 1L, "x", 1L, "S", 1L);
        paid(List.of(p, q, r), 3, stock, GraphMode.FULL, preview, WORK);
        // A second producer disables the unique-source pairing heuristic.
        // The physical sequence P(a,x), Q, P(c,y), R, P(b,z) is still payable.
        var other = recipe("X", List.of(slot("unavailable")), "y");
        paid(List.of(p, q, r, other), 3, stock, GraphMode.FULL, preview, WORK);
    }

    private static List<CapturedCatalog.Entry<String>> configured(boolean reusable) {
        var d = new Input<>(1, List.of(new Candidate<>(new Amount<>("D", 1), null, true, reusable)));
        return List.of(recipe("P", List.of(slot("A", "B"), d), "T"),
                recipe("Q", List.of(slot("Z", "Y")), "T"));
    }

    private static void competingStacks(GraphMode mode, boolean preview) {
        // Only the first slot can use B. Spending 4 A there strands the two mandatory slots.
        var rows = List.of(new Input<>(1, List.of(item("A", 4), item("B", 1))),
                new Input<>(1, List.of(item("A", 3), item("C", 5))),
                new Input<>(1, List.of(item("A", 2), item("C", 6))));
        paid(List.of(recipe("small", rows, "T")), 1, Map.of("A", 5L, "B", 2L), mode, preview, 8000);
        // Every edge is individually payable. The expensive first A would
        // strand the last row even though B1 + A3 + A2 fits without credit.
        var competing = List.of(rows.get(0), new Input<>(1, List.of(item("A", 3), item("B", 4))),
                new Input<>(1, List.of(item("A", 2), item("B", 3))));
        paid(List.of(recipe("relative", competing, "T")), 1, Map.of("A", 5L, "B", 4L), mode, preview, 4000);
        int n = 91;
        var wide = new ArrayList<Input<String>>();
        for (int units = n; units > 0; units--) {
            var choices = new ArrayList<Candidate<String>>();
            choices.add(item("A", units));
            if (units == n) choices.add(item("B", 1));
            while (choices.size() < n) choices.add(item("absent" + choices.size(), n + 1));
            wide.add(new Input<>(1, choices));
        }
        paid(List.of(recipe("wide", wide, "T")), 1, Map.of("A", (long) n * (n - 1) / 2, "B", 2L),
                mode, preview, WORK);
    }

    private static void paid(List<CapturedCatalog.Entry<String>> entries, int amount, Map<String, Long> stock,
                             GraphMode mode, boolean preview, long work) {
        var b = new PlanningBudget(0, work, work, 8192, MEMORY, () -> false, System::nanoTime);
        try (var w = new CapturedCatalog<>(entries).begin("T", amount, stock, false, true, b)
                .graphMode(mode).conditionalPreviews(preview)) {
            while (!w.step()) {}
            var plan = w.result().plan();
            if (!plan.status().executable() || !plan.missingExact().isEmpty()) throw new AssertionError(b.diagnostics());
            PlanVerifier.verifyRuntimeInventory(plan);
            PlanVerifier.verify(plan);
            PlanVerifier.initialExact(plan.steps(), plan.recipes(), "T", amount, plan.seeds()).forEach((key, value) -> {
                if (value.compareTo(BigInteger.valueOf(stock.getOrDefault(key, 0L))) > 0)
                    throw new AssertionError("unfunded " + key);
            });
            NextBindingSessionTest.evidence(w, mode, false, false);
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("reservation leak");
        }
    }

    // The first binding can pay for both runs by circulating A. Only the
    // second belongs to the acyclic domain, where each run spends one raw.
    private static void cyclicAlternative(GraphMode mode, boolean preview, long raw) {
        var entries = List.of(recipe("P", List.of(slot("A", "raw")), "T", "A"));
        var stock = Map.of("A", 1L, "raw", raw);
        var b = new PlanningBudget(0, WORK, WORK, 8192, MEMORY, () -> false, System::nanoTime);
        try (var work = new CapturedCatalog<>(entries).begin("T", 2, stock, false, true, b)
                .graphMode(mode).conditionalPreviews(preview)) {
            boolean done;
            do {
                done = work.step();
                var update = work.latest();
                if (update.status().originalInfeasible() || mode == GraphMode.ACYCLIC && update.plan() != null &&
                        update.plan().patternTimesExact().containsKey("P#0"))
                    throw new AssertionError("Cycle or negative claim escaped into a restricted order");
            } while (!done);
            var plan = work.result().plan();
            boolean funded = mode == GraphMode.FULL || raw == 2;
            if (plan.status().executable() != funded || plan.status().conditionalPreview() != (preview && !funded))
                throw new AssertionError(mode + " " + raw + " " + plan.status());
            if (funded || preview) {
                AnytimeCaptureChecks.replay(plan, stock, "T", 2);
                if (mode == GraphMode.ACYCLIC && (!plan.initialExact().equals(Map.of("raw", BigInteger.TWO)) ||
                        !plan.patternTimesExact().equals(Map.of("P#1", BigInteger.TWO))))
                    throw new AssertionError("Cyclic binding funded a restricted word");
            } else if (!plan.missingExact().isEmpty()) throw new AssertionError("Unexpected bill");
            NextBindingSessionTest.evidence(work, mode, false, false);
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Restricted witness leak");
        }
    }

    // This exact order used to pause with a Q bill. Its first checked
    // execution now pays for P directly, including the configured D.
    private static void configuredPaid() {
        var stock = Map.of("A", 1L, "D", 1L);
        var b = new PlanningBudget(0, WORK, WORK, 8192, MEMORY, () -> false, System::nanoTime);
        try (var w = new CapturedCatalog<>(configured(false)).begin("T", 1, stock, false, true, b)
                .graphMode(GraphMode.FULL).conditionalPreviews(true)) {
            boolean finished;
            do {
                finished = w.step();
                var observed = w.latest();
                if (observed.status().originalInfeasible() || observed.plan() != null && !observed.plan().status().executable())
                    throw new AssertionError("offered credit despite available D " + b.diagnostics());
            } while (!finished);
            var p = w.result().plan();
            if (p.status().plan() != PlanningStatus.Plan.FUNDED || !p.status().executable() ||
                    !p.missingExact().isEmpty() || !p.initial().equals(stock) ||
                    !p.patternTimesExact().equals(Map.of("P#0", BigInteger.ONE)) ||
                    w.latest().plan() == null || !w.latest().plan().status().executable())
                throw new AssertionError(p.status() + " " + p.patternTimesExact() + " " + p.initial());
            PlanVerifier.verify(p);
            PlanVerifier.verifyRuntimeInventory(p);
            NextBindingSessionTest.evidence(w, GraphMode.FULL, false, false);
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("direct reservation leak");
        }
    }

    private static void handoff(PlanningStatus.Stop limit, boolean cancel) {
        var cancelled = new AtomicBoolean();
        var b = new PlanningBudget(0, WORK, WORK, 8192, MEMORY, cancelled::get, System::nanoTime);
        var stock = limit == null ? Map.of("A", 1L) : AnytimeCaptureChecks.linkedStock();
        var entries = limit == null ? configured(false) : AnytimeCaptureChecks.linkedTurnover();
        try (var w = new CapturedCatalog<>(entries).begin("T", limit == null ? 1 : 2, stock, false, true, b)
                .graphMode(GraphMode.FULL).conditionalPreviews(true)) {
            while (w.latest().plan() == null) {
                if (w.step() && w.latest().plan() == null) throw new AssertionError(b.diagnostics());
            }
            var first = w.latest().plan();
            if (first.status().executable() || first.missingExact().isEmpty())
                throw new AssertionError("missing paid handoff");
            AnytimeCaptureChecks.replay(first, stock, "T", limit == null ? 1 : 2);
            if (limit == null) {
                while (!w.step()) {}
            } else {
                cancelled.set(cancel);
                try {
                    w.limited(new PlanningBudget.Exhausted(limit));
                    if (cancel) throw new AssertionError("ignored cancellation");
                } catch (CancellationException e) {
                    if (!cancel) throw e;
                    return;
                }
            }
            var p = w.result().plan();
            // A cut exports only the conditional receipt. Completing the
            // original shortage proves the stock obstruction independently.
            boolean complete = limit == null;
            if (p.status().conditionalPreview() == complete || p.status().originalInfeasible() != (complete) ||
                    p.missingExact().size() != 1 || !Set.of("Z", "Y").containsAll(p.missingExact().keySet()) ||
                    !p.missingExact().equals(p.initialExact()) || !p.missingExact().containsValue(BigInteger.ONE))
                throw new AssertionError(p.status() + " " + p.missingExact());
            AnytimeCaptureChecks.replay(p, stock, "T", limit == null ? 1 : 2);
            NextBindingSessionTest.evidence(w, GraphMode.FULL, complete, complete);
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("handoff reservation leak");
        }
    }

    private static Candidate<String> item(String key, long amount) {
        return new Candidate<>(new Amount<>(key, amount), null, false);
    }

    private static Input<String> slot(String... keys) {
        return new Input<>(1, Arrays.stream(keys).map(k -> item(k, 1)).toList());
    }

    private static CapturedCatalog.Entry<String> recipe(String name, List<Input<String>> inputs, String... outputs) {
        var recipe = new CapturedRecipe<>(inputs, Arrays.stream(outputs).map(k -> new Amount<>(k, 1)).toList(),
                false, false);
        return new CapturedCatalog.Entry<>(name, name, recipe);
    }
}
