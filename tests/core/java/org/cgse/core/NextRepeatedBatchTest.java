// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedRecipe.*;

public final class NextRepeatedBatchTest {
    private static Input<String> slot(long q, String... keys) {
        return new Input<>(1, Arrays.stream(keys)
                .map(k -> new Candidate<>(new Amount<>(k, q), null, false)).toList());
    }

    private static CapturedCatalog.Entry<String> entry(String key, long count, List<Input<String>> inputs) {
        return new CapturedCatalog.Entry<>(key, key,
                new CapturedRecipe<>(inputs, List.of(new Amount<>(key, count)), false, false));
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 67_108_864, 67_108_864, 8192, 128L << 20, () -> false, System::nanoTime, true);
    }

    // Rebuild the bill from the original ordinals, independent of the planner's inventory and deficit maps.
    private static void check(GraphPlan<String> p, CapturedCatalog.Entry<String> source, long amount, long runs,
                              Map<String, Long> stock, Map<String, Long> reserve, long shortage,
                              CapturedCatalog.DomainCoverage scope, GraphMode mode) {
        var bill = new LinkedHashMap<String, BigInteger>();
        reserve.forEach((k, n) -> bill.put(k, BigInteger.valueOf(n)));
        var count = BigInteger.ZERO;
        var delivered = BigInteger.ZERO;
        try (var domain = source.recipe().domain(budget())) {
            for (var e : p.patternTimesExact().entrySet()) {
                var id = e.getKey();
                var ordinal = new BigInteger(id.substring(id.lastIndexOf('#') + 1));
                var original = domain.resolve(ordinal);
                var bound = p.recipes().get(id);
                if (!id.equals(source.id() + "#" + ordinal) || !source.binding().equals(bound.binding()) ||
                        !original.slots().equals(bound.slots()) || !original.outputs().equals(bound.outputs()) ||
                        scope != null && ordinal.compareTo(scope.expanded()) >= 0 && !scope.additional().contains(ordinal))
                    throw new AssertionError("Lost original binding " + id);
                count = count.add(e.getValue());
                delivered = delivered.add(e.getValue().multiply(BigInteger.valueOf(original.outputs().get("T"))));
                for (var s : original.slots())
                    bill.merge(s.key(), e.getValue().multiply(BigInteger.valueOf(s.amount())), BigInteger::add);
            }
        }
        var gap = new LinkedHashMap<String, BigInteger>();
        bill.forEach((k, n) -> {
            var delta = n.subtract(BigInteger.valueOf(stock.getOrDefault(k, 0L)));
            if (delta.signum() > 0) gap.put(k, delta);
        });
        if (!"T".equals(p.target()) || p.amount() != amount || !delivered.equals(BigInteger.valueOf(amount)) ||
                !count.equals(BigInteger.valueOf(runs)) || bill.containsKey("T") || !reserve.equals(p.seeds()) ||
                !bill.equals(p.initialExact()) || !gap.equals(p.missingExact()) ||
                !gap.values().stream().reduce(BigInteger.ZERO, BigInteger::add).equals(BigInteger.valueOf(shortage)) ||
                (shortage == 0 ? !p.feasible() : p.feasible() || p.result() !=
                        (mode == GraphMode.FULL ? GraphPlan.Result.MISSING_INPUT : GraphPlan.Result.INCOMPLETE_MODEL)))
            throw new AssertionError(p.result() + " runs=" + count + " delivered=" + delivered + " bill=" + bill +
                    " gap=" + gap + " reported=" + p.missingExact());
        // Supply only the independently calculated deficits before verifying a preview.
        PlanVerifier.verifyRuntimeInventory(p.feasible() ? p : new GraphPlan<>("T", amount, true, p.steps(),
                p.recipes(), bill, reserve, Map.of(), GraphPlan.Result.FEASIBLE, 0, 0));
    }

    // Distribute whole stacks evenly. A partial stack is available on each unused key.
    private static CapturedCatalog.Entry<String> wide(int perRun, int q, long amount, boolean shortOne,
                                                       boolean reverse, Map<String, Long> stock) {
        var keys = new String[64];
        long stacks = 9 * amount;
        for (int i = 0; i < keys.length; i++) {
            String key = "k" + i;
            keys[reverse ? 63 - i : i] = key;
            long full = stacks / 64 + (i < stacks % 64 ? 1 : 0);
            long n = full == 0 ? q - 1 : full * q;
            if (shortOne && i == Math.min(stacks, 64) - 1) n--;
            if (n > 0) stock.put(key, n);
        }
        return entry("T", perRun, Collections.nCopies(9 * perRun, slot(q, keys)));
    }

    private static void request(int workers, GraphMode mode, int q, int funded, int perRun) throws Exception {
        var stock = new LinkedHashMap<String, Long>();
        var source = wide(perRun, q, 2, funded == 17, false, stock);
        var b = budget().memory(new PlanningMemory(512L << 20));
        var w = new RequestPlanningWork<String>(null, new CapturedCatalog<>(List.of(source)), "T", 2, stock,
                Set.of(), null, true, false, "REPORT_MISSING_ITEMS", CatalystPolicy.MINIMAL, true, false,
                b, () -> false, ignored -> {}).graphMode(mode);
        String label = workers + " " + mode + " q=" + q + " funded=" + funded + " runs=" + 2 / perRun;
        try (var scheduler = new PlanningScheduler(workers, 96, 4096, 2_000_000)) {
            var p = scheduler.submit(w, b).get();
            var a = w.attempts();
            boolean proven = mode == GraphMode.FULL && funded < 18;
            if (a.primary() == null || a.primary().mode() != mode || a.primary().fullInfeasibilityProven() != proven ||
                    w.latest().originalInfeasible() != proven || a.primary().refill() != (funded < 18 ? p.result() : null) ||
                    a.fallback() != null) throw new AssertionError(label + " " + a);
            check(p, source, 2, 2 / perRun, stock, Map.of(), 18 - funded, null, mode);
            System.out.println(label + " " + p.result() + " gap=" + p.missingExact() + " peak=" + b.peakBytes());
        } finally {
            w.close();
            b.closeMemory();
        }
    }

    private static GraphPlan<String> repeated(GraphMode mode, CapturedCatalog.Entry<String> source, long runs,
                                              Map<String, Long> stock, Map<String, Long> reserve, long shortage) {
        var b = budget();
        var catalog = new CapturedCatalog<>(List.of(source));
        try (var w = catalog.begin("T", runs, stock, Set.of(), reserve, true, true, b)
                .graphMode(mode).conditionalPreviews(true)) {
            while (!w.step()) {}
            var result = w.result();
            var d = result.coverage().domains().get(0);
            // At most one binding per slot/candidate pair, independent of the run count.
            int limit = (int) Math.min(runs, source.recipe().inputs().stream().mapToInt(s -> s.candidates().size()).sum());
            boolean proven = shortage > 0 && mode == GraphMode.FULL;
            if (w.originalProofComplete() != proven || result.coverage().complete() || d.expanded().compareTo(BigInteger.ONE) > 0 ||
                    d.additional().size() > limit || result.plan().patternTimesExact().size() > limit)
                throw new AssertionError(mode + " runs=" + runs + " " + d);
            check(result.plan(), source, runs, runs, stock, reserve, shortage, d, mode);
            NextBindingSessionTest.evidence(w, mode, proven, proven);
            return result.plan();
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("repeated batch workspace leak");
        }
    }

    private static void overlap(GraphMode mode) {
        // Only b can fund the first slot while leaving a for the second, fixed consumption and final reserve.
        var inputs = new ArrayList<>(List.of(slot(2, "a", "b"), slot(2, "a", "c"), slot(1, "a")));
        inputs.addAll(Collections.nCopies(7, mode == GraphMode.ACYCLIC ? slot(2, "T", "d", "e") : slot(2, "d", "e")));
        for (long a : new long[] {7, 6}) {
            var p = repeated(mode, entry("T", 1, inputs), 2, Map.of("a", a, "b", 4L, "d", 28L), Map.of("a", 1L), 7 - a);
            if (!p.initial().equals(Map.of("a", 7L, "b", 4L, "d", 28L))) throw new AssertionError(p.initial());
        }
    }

    private static void cycle() {
        // One T could start T -> A -> 3 T twice. Neither registration order may execute that loop.
        var t = entry("T", 3, List.of(slot(1, "A")));
        var a = entry("A", 1, List.of(slot(1, "T")));
        for (var order : List.of(List.of(t, a), List.of(a, t))) {
            var b = budget();
            try (var w = new CapturedCatalog<>(order).begin("T", 4, Map.of("T", 1L), false, true, b)
                    .graphMode(GraphMode.ACYCLIC).conditionalPreviews(true)) {
                while (!w.step()) {}
                var p = w.result().plan();
                if (p.feasible() || p.patternTimesExact().size() > 1 || w.originalProofComplete())
                    throw new AssertionError("ACYCLIC used a production cycle " + p.patternTimesExact());
                NextBindingSessionTest.replay(w, GraphMode.ACYCLIC);
            }
            if (b.reservedBytes() != 0) throw new AssertionError("cycle workspace leak");
        }
    }

    private static void wideCycle() {
        // 512 original bindings, two after self-edge removal. Both still require A.
        // With enough filler and one initial T the two-source production loop is executable in FULL.
        var inputs = new ArrayList<>(List.of(slot(1, "A"), slot(1, "x", "y")));
        inputs.addAll(Collections.nCopies(8, slot(1, "T", "x")));
        var t = entry("T", 3, inputs);
        var a = entry("A", 1, List.of(slot(1, "T")));
        for (var order : List.of(List.of(t, a), List.of(a, t))) {
            var b = budget();
            try (var w = new CapturedCatalog<>(order).begin("T", 4, Map.of("T", 1L, "x", 18L), false, true, b)
                    .graphMode(GraphMode.ACYCLIC).conditionalPreviews(true)) {
                boolean declined = false;
                while (!w.step()) {
                    // Observe the rejection before later expansion evicts it from the diagnostic ring.
                    if (!declined && b.diagnostics().contains("declined=non_terminal")) declined = true;
                }
                var p = w.result().plan();
                var used = new HashSet<String>();
                for (var id : p.patternTimesExact().keySet()) {
                    var recipe = p.recipes().get(id);
                    used.add(recipe.binding());
                    if (recipe.inputs().containsKey(recipe.binding()))
                        throw new AssertionError("ACYCLIC used self-edge " + id);
                }
                if (!declined || p.feasible() || used.size() > 1 || w.originalProofComplete())
                    throw new AssertionError("Wide production cycle " + p.patternTimesExact() + " " + b.diagnostics());
                NextBindingSessionTest.replay(w, GraphMode.ACYCLIC);
            }
            if (b.reservedBytes() != 0) throw new AssertionError("wide cycle workspace leak");
        }
    }

    private static void unrelatedInventory(GraphMode mode) {
        var stock = new LinkedHashMap<String, Long>();
        var source = wide(1, 2, 2, true, false, stock);
        for (int i = 0; i < 10_000; i++) stock.put("unused" + i, 1L);
        // Freeze the caller's input before planning. A second funded snapshot of the whole
        // network would require over 3 MiB at 320 bytes per key. The witness uses only 18 stacks.
        var snapshot = PlanningInventory.exactSnapshot(stock);
        var b = new PlanningBudget(0, 67_108_864, 67_108_864, 8192, 2L << 20, () -> false, System::nanoTime, true);
        try (var w = new CapturedCatalog<>(List.of(source)).begin("T", 2, snapshot, true, true, b)
                .graphMode(mode).conditionalPreviews(true)) {
            while (!w.step()) {}
            var result = w.result();
            var scope = result.coverage().domains().get(0);
            boolean proven = mode == GraphMode.FULL;
            if (scope.expanded().compareTo(BigInteger.ONE) > 0 || w.originalProofComplete() != proven)
                throw new AssertionError("Unexpected expansion with unrelated inventory " + scope);
            check(result.plan(), source, 2, 2, stock, Map.of(), 1, scope, mode);
            NextBindingSessionTest.evidence(w, mode, proven, proven);
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("unrelated inventory workspace leak");
        }
    }

    public static void main(String[] args) throws Exception {
        for (int workers : new int[] {1, 4}) for (int perRun : new int[] {2, 1}) {
            request(workers, GraphMode.FULL, 2, 17, perRun);
            request(workers, GraphMode.ACYCLIC, 1, 18, perRun);
            request(workers, GraphMode.FULL, 2, 18, perRun);
        }
        for (var mode : GraphMode.values()) {
            for (long runs : new long[] {2, 1_000_000_000L}) for (boolean missing : List.of(false, true)) {
                var stock = new LinkedHashMap<String, Long>();
                var source = wide(1, 2, runs, missing, true, stock);
                repeated(mode, source, runs, stock, Map.of(), missing ? 1 : 0);
            }
            overlap(mode);
            // With 17 whole stacks, two residues of two still cannot supply the last stack of three.
            var stacks = entry("T", 1, Collections.nCopies(9, slot(3, "a", "b")));
            repeated(mode, stacks, 2, Map.of("a", 29L, "b", 26L), Map.of(), 1);
            repeated(mode, stacks, 2, Map.of("a", 2L, "b", 2L), Map.of(), 2 + 16 * 3);
        }
        cycle();
        wideCycle();
        for (var mode : GraphMode.values()) unrelatedInventory(mode);
        System.out.println("NextRepeatedBatchTest passed");
    }
}
