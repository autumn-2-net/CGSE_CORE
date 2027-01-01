// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Repeated dependencies must not consume the entire fallback on a doomed tree. */
public final class FallbackCompactRefillTest {
    private static int checks;
    private static final BigInteger ZERO = BigInteger.ZERO, ONE = BigInteger.ONE;

    public static void main(String[] args) {
        sharedDependencies(); finishingBound(); forceAndSeeds(); lifecycle();
        System.out.println("FallbackCompactRefillTest: assertions=" + checks);
    }

    // Physical returned tools are excluded from ACYCLIC. Keep their original
    // exact arithmetic and replay oracles against the FULL refill engine.
    private static GraphPlan<String> fullRefill(GraphCompiler<String> compiler, String target, long amount,
            Map<String, Long> stock, Set<String> external, Map<String, Long> seeds, boolean preserve,
            boolean force, PlanningBudget budget) {
        try (var work = CountPayments.fromRequest(compiler, target, amount, stock,
                external, seeds, Set.of(), preserve, force, budget)) {
            while (!work.step()) {}
            return work.result();
        }
    }
    private static GraphRecipe<String> r(String id, Map<String, Long> in, Map<String, Long> out) {
        return MissingMaterialExpansionTest.recipe(id, in, out);
    }
    private static List<GraphRecipe<String>> diamond(int depth, boolean returns, boolean reverse) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < depth; i++) {
            var join = new LinkedHashMap<String, Long>();
            join.put("a" + i, 1L); join.put("b" + i, 1L);
            if (reverse) { join.clear(); join.put("b" + i, 1L); join.put("a" + i, 1L); }
            recipes.add(r("join" + i, join, Map.of("k" + i, 1L)));
            var in = new LinkedHashMap<String, Long>(); in.put("k" + (i + 1), 1L);
            var out = new LinkedHashMap<String, Long>(); out.put("a" + i, 1L);
            if (returns) { in.put("tool", 1L); out.put("tool", 1L); }
            recipes.add(r("a" + i, in, out));
            recipes.add(r("b" + i, Map.of("k" + (i + 1), 1L), Map.of("b" + i, 1L)));
        }
        recipes.add(r("base", Map.of("raw", 1L), Map.of("k" + depth, 1L)));
        if (reverse) Collections.reverse(recipes);
        return recipes;
    }

    private static void sharedDependencies() {
        for (int depth : new int[] {6, 12, 20}) for (boolean returns : List.of(false, true))
        for (boolean reverse : List.of(false, true)) for (long amount : new long[] {1, 7}) {
            var compiler = new GraphCompiler<>(diamond(depth, returns, reverse));
            var stock = Map.of("tool", 1L, "k0", 999L);
            var seeds = returns ? Map.of("tool", 1L) : Map.<String, Long>of();
            var b = budget(131072, 16L << 20);
            GraphPlan<String> p;
            try { p = returns ? fullRefill(compiler, "k0", amount, stock, Set.of(), seeds, true, true, b)
                    : GraphPlanner.plan(GraphMode.ACYCLIC, compiler, "k0", amount, stock, Set.of(), seeds, true, true, b); }
            catch (PlanningBudget.Exhausted e) { throw new AssertionError("depth=" + depth + "; returns=" + returns + "; reverse=" + reverse + "; amount=" + amount + "; " + b.diagnostics(), e); }
            check(p.missingExact().equals(Map.of("raw", BigInteger.valueOf(amount).shiftLeft(depth))), "Shared tree did not reach its raw conservation bound: " + p.missingExact());
            check(p.initialExact().getOrDefault("k0", ZERO).signum() == 0, "Used preexisting forced target stock");
            check(p.patternTimesExact().get("join0").equals(BigInteger.valueOf(amount)), "Wrong target production");
            check(p.seeds().equals(seeds), "Lost restoration goals");
            verify(p, stock, Set.of(), depth <= 12);
            check(b.reservedBytes() == 0 && b.nodes() <= 131072, "Original request quota or memory ownership changed");
        }
        // Exact counts remain compact even when the repeated leaf demand is
        // larger than long; primitive firings above validate the same family.
        var b = budget(131072, 16L << 20);
        var p = fullRefill(new GraphCompiler<>(diamond(12, true, false)), "k0", Long.MAX_VALUE,
                Map.of("tool", 1L), Set.of(), Map.of("tool", 1L), true, true, b);
        check(p.missingExact().get("raw").equals(BigInteger.valueOf(Long.MAX_VALUE).shiftLeft(12)), "Truncated exact goal demand");
        verify(p, Map.of("tool", 1L), Set.of(), false);
        check(b.reservedBytes() == 0, "Large count workspace leaked");
    }

    /** Compare the admission bound with actual folds/count work, including
     * fused ordinary batches and nested counts. No timing estimate is a proof. */
    private static long historicalFinishingWorkLowerBound(GraphRecipe<?> recipe) {
        long ports = (long) recipe.inputs().size() + recipe.outputs().size();
        if (!recipe.hasInputReturns()) return 4 + 2 * ports;
        // A standalone returned-input batch uses the scalar fold. Each port and
        // each scale/merge key takes a separate fold step: Expansion+fold charge
        // twice, and Expansion+verifier+fold three times. max bounds the union.
        // A singleton word now forwards the batch fold directly: its material
        // keys are scaled, but need not be merged into another sequence frame.
        long keys = Math.max(recipe.inputs().size(), recipe.outputs().size());
        return 4 + 5 * (ports + keys);
    }

    private static void checkScalar(GraphRecipe<String> r, BigInteger runs) {
        // Keep the historical admission oracle on the unfused path.
        var word = new PlanStep.Batch(r.id(), runs.min(BigInteger.valueOf(Long.MAX_VALUE)).longValueExact());
        var recipes = Map.of(r.id(), r);
        var b = budget(1_000_000, 32L << 20);
        try (var fold = new SummaryComputation<>(word, recipes, b)) {
            while (true) { b.charge(1); if (fold.step()) break; }
            var initial = new LinkedHashMap<>(fold.result().required()); initial.put("G", ONE);
            var plan = new GraphPlan<>("G", 1, false, word, recipes, initial, Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
            try (var verification = new PlanVerification<>(plan, b)) { while (true) { b.charge(1); if (verification.step()) break; } }
        }
        check(b.nodes() >= historicalFinishingWorkLowerBound(r), "Undercharged scalar word");
        check(b.reservedBytes() == 0, "Scalar workspace leaked");
    }

    private static void finishingBound() {
        int fusedReturns = 0;
        var random = new Random(202610192L);
        for (int trial = 0; trial < 180; trial++) {
            var recipes = new LinkedHashMap<String, GraphRecipe<String>>(); var steps = new ArrayList<PlanStep>(); long lower = 0;
            long scalar = 0;
            var counts = new LinkedHashMap<String, BigInteger>();
            var delta = new HashMap<String, BigInteger>();
            var need = new HashMap<String, BigInteger>();
            var peak = new HashMap<String, BigInteger>();
            for (int i = 0; i < 1 + random.nextInt(12); i++) {
                var in = new LinkedHashMap<String, Long>(); var out = new LinkedHashMap<String, Long>();
                for (int j = 0; j < 1 + random.nextInt(32); j++) {
                    in.put("k" + j, 1L + random.nextInt(4));
                    out.put((trial % 2 == 0 ? "k" : "out") + j, 1L + random.nextInt(4));
                }
                var recipe = r("r" + i, in, out); recipes.put(recipe.id(), recipe);
                var runs = trial % 7 == 0 ? BigInteger.valueOf(Long.MAX_VALUE).pow(2).add(ONE) : BigInteger.valueOf(1 + random.nextInt(10));
                steps.add(PlanStep.batch(recipe.id(), runs)); counts.put(recipe.id(), runs);
                checkScalar(recipe, runs);
                scalar += historicalFinishingWorkLowerBound(recipe);
                // Spans handle both returned and ordinary keys. Each pass visits every
                // physical port. Counting visits each batch and verification enumerates
                // and charges its physical outputs, even for inputs returned unchanged.
                lower += 4 + 2L * (in.size() + out.size() + recipe.executionOutputs().size());
                var keys = new HashSet<>(in.keySet()); keys.addAll(out.keySet());
                for (String k : keys) {
                    var debit = BigInteger.valueOf(in.getOrDefault(k, 0L));
                    var net = BigInteger.valueOf(out.getOrDefault(k, 0L)).subtract(debit);
                    var before = delta.getOrDefault(k, ZERO);
                    var lastStart = before.add(net.multiply(runs.subtract(ONE)));
                    need.merge(k, debit.subtract(before.min(lastStart)).max(ZERO), BigInteger::max);
                    var end = lastStart.add(net);
                    peak.merge(k, end.max(ZERO), BigInteger::max);
                    delta.put(k, end);
                }
            }
            var word = new PlanStep.Sequence(steps); var b = budget(1_000_000, 32L << 20);
            try (var fold = new SummaryComputation<>(word, recipes, b)) {
                // Expansion charges its own step before each child advance.
                while (true) { b.charge(1); if (fold.step()) break; }
                var initial = new LinkedHashMap<>(fold.result().required()); initial.put("G", ONE);
                var plan = new GraphPlan<>("G", 1, false, word, recipes, initial, Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
                try (var verification = new PlanVerification<>(plan, b)) {
                    while (true) { b.charge(1); if (verification.step()) break; }
                    check(counts.equals(verification.patternCounts()), "Wrong exact span counts");
                    for (var summary : List.of(fold.result(), verification.summary())) {
                        for (String k : delta.keySet()) {
                            check(need.get(k).equals(summary.required(k)), "Wrong prefix requirement");
                            check(delta.get(k).equals(summary.delta(k)), "Wrong flow");
                            check(peak.get(k).equals(summary.peak(k)), "Wrong peak inventory");
                        }
                    }
                }
            }
            if (b.nodes() < scalar) fusedReturns++;
            check(b.nodes() >= lower, "Finishing bound overestimated actual mandatory work: " + lower + "/" + b.nodes());
            check(b.reservedBytes() == 0, "Bound oracle workspace leaked");
        }
        check(fusedReturns > 0, "Return spans lost the shared port loop");
    }

    private static void forceAndSeeds() {
        for (boolean force : List.of(false, true)) for (long finalTarget : new long[] {0, 1, 10}) {
            var grow = r("grow", Map.of("A", 1L, "raw", 1L, "tool", 1L), Map.of("A", 2L, "tool", 1L));
            var seeds = new LinkedHashMap<String, Long>(); seeds.put("tool", 1L); if (finalTarget > 0) seeds.put("A", finalTarget);
            var initial = Map.of("A", BigInteger.valueOf(10 + finalTarget), "tool", ONE);
            var base = new GraphPlan<>("A", 10, false, new PlanStep.Sequence(List.of()), Map.of(), initial, seeds, initial, PlanningStatus.refill(false), 0, 0);
            var b = budget(100_000, 8L << 20);
            try (var expansion = CountPrefix.fromGoals(new GraphCompiler<>(List.of(grow)), base, Map.of(), Set.of(), Set.of(), force, b)) {
                while (!expansion.step()) {}
                var p = expansion.result(); verify(p, Map.of(), Set.of(), true);
                if (force) check(p.patternTimesExact().get("grow").compareTo(BigInteger.TEN) >= 0, "Counted the supplied target seed as forced production");
                check(p.seeds().equals(seeds) && !p.preserveSeeds(), "Changed explicit seeds/preserve flag");
            }
            check(b.reservedBytes() == 0, "Goal credit workspace leaked");
        }
        // A recipe may use target stock to supply a seed; it must restore that
        // target use, as well as the new order, before a funded result is valid.
        var recipes = List.of(r("turn", Map.of("G", 1L), Map.of("seed", 1L)), r("make", Map.of("raw", 1L), Map.of("G", 1L)));
        var base = new GraphPlan<>("G", 2, false, new PlanStep.Sequence(List.of()), Map.of(), Map.of("G", BigInteger.TWO, "seed", ONE),
                Map.of("seed", 1L), Map.of("G", BigInteger.TWO, "seed", ONE), PlanningStatus.refill(false), 0, 0);
        var b = budget(100_000, 8L << 20);
        try (var expansion = CountPrefix.fromGoals(new GraphCompiler<>(recipes), base, Map.of("G", 100L, "raw", 3L), Set.of(), Set.of(), true, b)) {
            while (!expansion.step()) {} var p = expansion.result();
            check(p.status().executable() && p.patternTimesExact().get("make").equals(BigInteger.valueOf(3)), "Lost goal credit across seed preparation");
            verify(p, Map.of("raw", 3L), Set.of(), true);
        }
        check(b.reservedBytes() == 0, "Seed preparation leaked");
    }

    private static void lifecycle() {
        var compiler = new GraphCompiler<>(diamond(12, true, false));
        for (long work : new long[] {1, 128, 1024, 8192, 16384, 32768, 65536, 131072, 262144, 524288}) {
            var b = budget(work, 16L << 20);
            try { var p = GraphPlanner.plan(GraphMode.ACYCLIC, compiler, "k0", 1, Map.of("tool", 1L), Set.of(), Map.of(), false, true, b); verifyPublished(p, Map.of("tool", 1L), PlanningStatus.stopped(PlanningStatus.Stop.SEARCH_LIMIT), b); }
            catch (PlanningBudget.Exhausted expected) { check(expected.limit() == PlanningStatus.Stop.SEARCH_LIMIT, "Unexpected quota failure"); }
            check(b.reservedBytes() == 0, "Cutoff workspace leaked");
        }
        for (long memory : new long[] {128, 1024, 8192, 65536, 262144}) {
            var b = budget(131072, memory);
            try { var p = GraphPlanner.plan(GraphMode.ACYCLIC, compiler, "k0", 1, Map.of(), Set.of(), Map.of(), false, true, b); verifyPublished(p, Map.of(), PlanningStatus.stopped(PlanningStatus.Stop.MEMORY_LIMIT), b); }
            catch (PlanningBudget.Exhausted expected) { check(expected.limit() == PlanningStatus.Stop.MEMORY_LIMIT || expected.limit() == PlanningStatus.Stop.SEARCH_LIMIT, "Wrong memory exit"); }
            check(b.reservedBytes() == 0, "Memory cutoff leaked");
        }
        for (long stop : new long[] {0, 5000, 50000, 90000, 110000}) {
            PlanningBudget[] ref = new PlanningBudget[1]; var cancel = new AtomicBoolean();
            var b = new PlanningBudget(0, 131072, 16L << 20, () -> cancel.get() || ref[0].nodes() >= stop, System::nanoTime); ref[0] = b;
            try { GraphPlanner.plan(GraphMode.ACYCLIC, compiler, "k0", 1, Map.of(), Set.of(), Map.of(), false, true, b); }
            catch (CancellationException expected) { checks++; }
            check(b.reservedBytes() == 0, "Cancelled goal refill leaked");
        }
    }

    private static void verifyPublished(GraphPlan<String> p, Map<String, Long> stock, PlanningStatus cutoff, PlanningBudget b) {
        if (p.status().executable() || !p.missingExact().isEmpty()) {
            verify(p, stock, Set.of(), true);
        } else {
            // Resource exhaustion retains its actual cause. Only restricted mathematical
            // conclusions are projected to INCOMPLETE_MODEL by the shared primary.
            check(b.lastObservedLimit() != null && b.lastObservedLimit() == cutoff.stop(),
                    "No matching resource limit on the owner");
            check(p.status().stop() == cutoff.stop() && p.patternTimesExact().isEmpty() && p.initialExact().isEmpty()
                            && p.recipes().isEmpty() && p.alternatives().isEmpty()
                            && !b.failureDetail().startsWith("PROVEN_INFEASIBLE:"),
                    "Restricted interruption lost the limit or published an incomplete word: " + p.status());
        }
    }

    private static void verify(GraphPlan<String> p, Map<String, Long> stock, Set<String> external, boolean literal) {
        var inventory = new HashMap<>(p.initialExact());
        for (var e : inventory.entrySet()) check(external.contains(e.getKey()) || e.getValue().compareTo(BigInteger.valueOf(stock.getOrDefault(e.getKey(), 0L)).add(p.missingExact().getOrDefault(e.getKey(), ZERO))) <= 0, "Unfunded initial supply");
        if (literal) {
            var todo = new ArrayDeque<PlanStep>(); todo.push(p.steps()); int firings = 0;
            while (!todo.isEmpty()) {
                var step = todo.pop();
                if (step instanceof PlanStep.Sequence s) for (int i = s.children().size() - 1; i >= 0; i--) todo.push(s.children().get(i));
                else if (step instanceof PlanStep.Repeat r) { check(r.times() < 100000, "Literal repeat too large"); for (int i = 0; i < r.times(); i++) todo.push(r.body()); }
                else {
                    var batch = (PlanStep.Batch) step; var recipe = p.recipes().get(batch.recipe());
                    for (long i = 0; i < batch.runs(); i++) {
                        check(++firings < 1_000_000, "Literal oracle size");
                        for (var in : recipe.inputs().entrySet()) {
                            var left = inventory.getOrDefault(in.getKey(), ZERO).subtract(BigInteger.valueOf(in.getValue()));
                            check(left.signum() >= 0, "Unfunded primitive firing " + batch.recipe()); inventory.put(in.getKey(), left);
                        }
                        recipe.outputs().forEach((k, n) -> inventory.merge(k, BigInteger.valueOf(n), BigInteger::add));
                    }
                }
            }
            check(inventory.getOrDefault(p.target(), ZERO).compareTo(BigInteger.valueOf(p.amount())) >= 0, "Unfulfilled target");
            inventory.merge(p.target(), BigInteger.valueOf(p.amount()).negate(), BigInteger::add);
            p.seeds().forEach((k, n) -> check(inventory.getOrDefault(k, ZERO).compareTo(BigInteger.valueOf(n)) >= 0, "Unfulfilled seed"));
        } else {
            var required = PlanVerifier.initialExact(p.steps(), p.recipes(), p.target(), p.amount(), p.seeds());
            required.forEach((k, n) -> check(p.initialExact().getOrDefault(k, ZERO).compareTo(n) >= 0, "Invalid compact exact witness"));
        }
    }
    private static PlanningBudget budget(long work, long bytes) { return new PlanningBudget(0, work, bytes, () -> false, System::nanoTime); }
    private static void check(boolean condition, String why) { checks++; if (!condition) throw new AssertionError(why); }
}
