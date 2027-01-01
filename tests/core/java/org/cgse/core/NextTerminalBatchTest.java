// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedRecipe.*;

public final class NextTerminalBatchTest {
    private static Candidate<String> item(String key, long q) {
        return new Candidate<>(new Amount<>(key, q), null, false);
    }

    private static Input<String> slot(long q, String... keys) {
        return new Input<>(1, Arrays.stream(keys).map(k -> item(k, q)).toList());
    }

    private static CapturedCatalog.Entry<String> entry(String output, int count, List<Input<String>> inputs) {
        return new CapturedCatalog.Entry<>(output, output,
                new CapturedRecipe<>(inputs, List.of(new Amount<>(output, count)), false, false));
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 131072, 131072, 8192, 8L << 20, () -> false, System::nanoTime);
    }

    private static GraphPlan<String> run(GraphMode mode, List<Input<String>> inputs, Map<String, Long> stock,
                                         Map<String, Long> seeds, long shortage) {
        var source = entry("T", 1, inputs);
        var catalog = new CapturedCatalog<>(List.of(source));
        var b = budget();
        try (var w = catalog.begin("T", 1, stock, Set.of(), seeds, true, true, b)
                .graphMode(mode).conditionalPreviews(true)) {
            while (!w.step()) {}
            var result = w.result();
            var p = result.plan();
            var scope = result.coverage().domains().get(0);
            var need = PlanVerifier.initialExact(p.steps(), p.recipes(), "T", 1, p.seeds());
            var gap = new LinkedHashMap<String, BigInteger>();
            need.forEach((k, v) -> {
                var delta = v.subtract(BigInteger.valueOf(stock.getOrDefault(k, 0L)));
                if (delta.signum() > 0) gap.put(k, delta);
            });
            boolean proven = shortage > 0 && mode == GraphMode.FULL;
            if (!need.equals(p.initialExact()) || !gap.equals(p.missingExact()) || gap.containsKey("T") ||
                    !gap.values().stream().reduce(BigInteger.ZERO, BigInteger::add).equals(BigInteger.valueOf(shortage)) ||
                    (shortage == 0 ? !p.status().executable() : p.status().conditionalPreview() == proven) ||
                    result.coverage().complete() || scope.expanded().compareTo(BigInteger.ONE) > 0 ||
                    p.patternTimes().size() != 1 || w.originalProofComplete() != proven)
                throw new AssertionError(p.status() + " " + need + " " + gap + " " + b.diagnostics());
            CapturedSupplyOptionsTest.verifyArchive(result, stock, 1);
            NextBindingSessionTest.evidence(w, mode, proven, proven);
            if (p.status().executable()) PlanVerifier.verify(p);
            var id = p.patternTimes().keySet().iterator().next();
            var ordinal = new BigInteger(id.substring(id.lastIndexOf('#') + 1));
            try (var domain = source.recipe().domain(b)) {
                if (!domain.resolve(ordinal).slots().equals(p.recipes().get(id).slots()) ||
                        ordinal.compareTo(scope.expanded()) >= 0 && !scope.additional().contains(ordinal))
                    throw new AssertionError("Lost the captured binding " + id);
            }
            System.out.println(mode + " " + p.status() + " gap=" + gap + " id=" + id + " prefix=" + scope.expanded() +
                    " additional=" + scope.additional() + " peak=" + b.peakBytes() + " build=" + b.compilationWork() +
                    " search=" + b.searchWork() + " " + b.diagnostics());
            return p;
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("terminal workspace leak");
        }
    }

    private static void wide(GraphMode mode, long q, int h, boolean shuffled) {
        var choices = new ArrayList<Candidate<String>>();
        var stock = new LinkedHashMap<String, Long>();
        for (int i = 0; i < 64; i++) {
            choices.add(item("k" + i, q));
            if (i < h || q > 1) stock.put("k" + i, i < h ? q : q - 1);
        }
        if (shuffled) Collections.shuffle(choices, new Random(1317));
        var p = run(mode, Collections.nCopies(9, new Input<>(1, choices)), stock, Map.of(), 9 - h);
        for (var s : p.recipes().values().iterator().next().slots())
            if (s.amount() != q) throw new AssertionError("split a single stack");
    }

    private static void overlap(GraphMode mode) {
        // The second slot displaces the first from a to b. The last slot
        // and the explicit final reserve each need one additional a.
        var inputs = new ArrayList<Input<String>>();
        inputs.add(slot(2, "a", "b"));
        inputs.add(slot(2, "a", "c"));
        for (int i = 0; i < 7; i++) inputs.add(mode == GraphMode.ACYCLIC ?
                slot(2, "T", "d", "e") : slot(2, "d", "e"));
        inputs.add(slot(1, "a"));
        for (int available : new int[] {4, 3}) {
            var p = run(mode, inputs, Map.of("a", (long) available, "b", 2L, "d", 14L), Map.of("a", 1L), 4 - available);
            if (!p.initial().equals(Map.of("a", 4L, "b", 2L, "d", 14L))) throw new AssertionError(p.initial());
        }
    }

    private static void cycle() {
        var catalog = new CapturedCatalog<>(List.of(entry("T", 2, List.of(slot(1, "A"))),
                entry("A", 1, List.of(slot(1, "T")))));
        var b = budget();
        try (var w = catalog.begin("T", 2, Map.of("T", 1L), false, true, b)
                .graphMode(GraphMode.ACYCLIC).conditionalPreviews(true)) {
            while (!w.step()) {}
            var p = w.result().plan();
            if (p.status().executable() || p.patternTimes().size() > 1 || w.originalProofComplete())
                throw new AssertionError("allowed a production cycle");
            NextBindingSessionTest.replay(w, GraphMode.ACYCLIC);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("cycle workspace leak");

        // The first concrete binding hides an upstream that would close
        // a production loop. Scanning the full candidate set must decline.
        var hidden = new CapturedCatalog<>(List.of(
                entry("T", 1, Collections.nCopies(9, slot(2, "raw", "A"))),
                entry("A", 1, List.of(slot(1, "T")))));
        var account = budget();
        try (var w = hidden.begin("T", 1, Map.of("raw", 18L), false, true, account)
                .graphMode(GraphMode.ACYCLIC).conditionalPreviews(true)) {
            while (!w.step()) {}
            var p = w.result().plan();
            NextBindingSessionTest.evidence(w, GraphMode.ACYCLIC, false, false);
            PlanVerifier.verify(p);
            if (!p.initial().equals(Map.of("raw", 18L)))
                throw new AssertionError(account.diagnostics());
        }
        if (account.reservedBytes() != 0) throw new AssertionError("decline workspace leak");
    }

    private static void storage() {
        var inputs = Collections.nCopies(9, slot(2, "a", "b", "c"));
        var b = new PlanningBudget(0, 131072, 131072, 8192, 6400, () -> false, System::nanoTime);
        var recipe = entry("T", 1, inputs).recipe();
        try (var domain = recipe.domain(budget());
             var trial = new CapturedTerminalMatching<>(Map.<String, Long>of(), Map.of(), Map.of("T", List.of(0)),
                     Set.of(), "T", 1, true, GraphMode.FULL, b)) {
            trial.addSource(0, recipe, domain);
            while (!trial.step()) {}
            if (!"storage".equals(trial.declined())) throw new AssertionError("unbudgeted terminal proposal");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("scratch leak");
    }

    public static void main(String[] args) {
        for (var mode : GraphMode.values()) {
            for (int q : new int[] {1, 2}) for (int h : new int[] {8, 9}) {
                wide(mode, q, h, false);
                wide(mode, q, h, true);
            }
            overlap(mode);
            // Two 1-item residues cover only the first two extra 2-item
            // stacks. Each later stack needs two fresh items of one key.
            run(mode, Collections.nCopies(9, slot(2, "a", "b")), Map.of("a", 1L, "b", 1L), Map.of(), 16);
        }
        cycle();
        storage();
        System.out.println("NextTerminalBatchTest passed");
    }
}
