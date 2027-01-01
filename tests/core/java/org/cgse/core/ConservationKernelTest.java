// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Current-stock oracles, complete-basis ownership, scope changes and concurrent reuse. */
public final class ConservationKernelTest {
    private record Result(boolean blocked, long work, long peak) {}

    public static void main(String[] args) throws Exception {
        reuse();
        dimensionsAndReturns();
        reorderedBases();
        speculativeCopy();
        ownershipAndCaps();
        yieldPreparation();
        limits();
        randomAndConcurrent();
        System.out.println("Conservation kernels: exact warm basis, cross-target probes/fallback, stock/seeds/external/producer scope, ownership, caps, interruptions and 512 oracle requests passed");
    }

    private static List<GraphRecipe<String>> recipes(int n) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < n; i++) recipes.add(new GraphRecipe<>("ring" + i, "ring" + i,
                List.of(new GraphRecipe.Slot<>("K" + i, 1)), Map.of("K" + ((i + 1) % n), 1L)));
        var random = new Random(2026101410L + n);
        for (int i = 0; i < n; i++) {
            var inputs = new ArrayList<GraphRecipe.Slot<String>>();
            var outputs = new LinkedHashMap<String, Long>();
            for (int j = 0; j < 4; j++) {
                inputs.add(new GraphRecipe.Slot<>("K" + random.nextInt(n), 1));
                outputs.merge("K" + random.nextInt(n), 1L, Long::sum);
            }
            recipes.add(new GraphRecipe<>("mix" + i, "mix" + i, inputs, outputs));
        }
        return recipes;
    }

    private static void reuse() throws Exception {
        var recipes = recipes(32);
        var compiler = new GraphCompiler<>(recipes);
        var stock = Map.of("K0", 5L);
        var first = run(compiler, "K0", 1, stock, Set.of(), Map.of(), Set.of(), budget());
        check(!first.blocked, "Missing feasible cold basis");
        var capture = run(compiler, "K0", 1, stock, Set.of(), Map.of(), Set.of(), budget());
        check(!capture.blocked && capture.work > 0 && capture.work < first.work,
                "Reusing the ordered ports must save the scan while still checking the current inventory");
        check(compiler.cacheMetrics().caches().get("conservation_ports").hits() > 0,
                "Conservation control did not actually reuse the structure");
        check(compiler.cacheMetrics().caches().get("quantity_certificate").entries() == 0, "Feasible warmup unexpectedly published a deficit");
        var hot = run(compiler, "K0", 1, stock, Set.of(), Map.of(), Set.of(), budget());
        check(!hot.blocked && hot.work < first.work / 2 && hot.peak < first.peak / 2,
                "Complete basis did not reduce work/workspace: " + first.work + " -> " + hot.work);
        check(compiler.cacheMetrics().caches().get("conservation_basis").hits() > 0, "Missing basis reuse");
        var other = run(compiler, "K1", 6, stock, Set.of(), Map.of(), Set.of(), budget());
        var coldOther = run(new GraphCompiler<>(recipes), "K1", 6, stock, Set.of(), Map.of(), Set.of(), budget());
        check(other.blocked && coldOther.blocked && other.work < coldOther.work / 2,
                "Different target failed to use current-stock ray");
        check(compiler.cacheMetrics().caches().get("conservation_overlap").hits() > 0, "No donor hit");
        var feasibleOther = run(compiler, "K2", 4, stock, Set.of(), Map.of(), Set.of(), budget());
        var coldFeasible = run(new GraphCompiler<>(recipes), "K2", 4, stock, Set.of(), Map.of(), Set.of(), budget());
        check(!feasibleOther.blocked && !coldFeasible.blocked && feasibleOther.work <= coldFeasible.work,
                "Feasible donor caused a second elimination");
        for (int variant = 0; variant < 5; variant++) {
            var currentStock = variant == 0 ? Map.of("K0", 8L) : stock;
            var external = variant == 1 ? Set.of("K3") : Set.<String>of();
            var seeds = variant == 2 ? Map.of("K0", 2L) : Map.<String, Long>of();
            var excluded = variant == 3 ? Set.of("mix0") : Set.<String>of();
            long amount = variant == 4 ? 0 : 4;
            var a = run(compiler, "K0", amount, currentStock, external, seeds, excluded, budget());
            var b = run(new GraphCompiler<>(recipes), "K0", amount, currentStock, external, seeds, excluded, budget());
            check(a.blocked == b.blocked && a.blocked == (variant == 2), "Stale stock/seed/external/exclusion conclusion");
        }
        var wide = run(compiler, "K0", Long.MAX_VALUE, Map.of("K0", Long.MAX_VALUE), Set.of(),
                Map.of("K0", Long.MAX_VALUE), Set.of(), budget());
        check(wide.blocked, "Wide target plus seed lost its deficit");
        for (int variant = 0; variant < 3; variant++) {
            var changed = new ArrayList<>(recipes);
            if (variant == 0) changed.add(new GraphRecipe<>("supply", "supply", List.of(), Map.of("K1", 1L)));
            else changed.set(0, new GraphRecipe<>("ring0", "ring0",
                    List.of(new GraphRecipe.Slot<>("K0", 1, 0, variant == 2, false)), Map.of("K1", 2L)));
            var replacement = new GraphCompiler<>(changed);
            check(replacement.cacheMetrics().caches().get("conservation_basis").entries() == 0, "New catalog inherited structure");
            for (int repeat = 0; repeat < 3; repeat++)
                check(!run(replacement, "K0", 20, stock, Set.of(), Map.of(), Set.of(), budget()).blocked,
                        "New producer or updated semantics inherited old conservation proof");
        }
        // A mixed-sign nullspace has no globally nonnegative donor ray. It is
        // still reusable for the exact target, including an empty deficit search.
        var growth = new GraphCompiler<>(List.of(new GraphRecipe<>("pair", "pair", List.of(), Map.of("A", 1L, "B", 1L))));
        for (int i = 0; i < 3; i++) check(!run(growth, "A", 7, Map.of(), Set.of(), Map.of(), Set.of(), budget()).blocked, "Growth blocked");
        check(!run(growth, "B", 7, Map.of(), Set.of(), Map.of(), Set.of(), budget()).blocked, "Mixed ray escaped as a positive proof");
    }

    private static GraphRecipe<String> move(String from, String to) {
        return new GraphRecipe<>(from, from, List.of(new GraphRecipe.Slot<>(from, 1)), Map.of(to, 1L));
    }

    private static void dimensionsAndReturns() throws Exception {
        // Each connected ring has exactly one independent nonnegative invariant.
        for (int rings : new int[]{1, 20}) {
            var rows = new ArrayList<GraphRecipe<String>>();
            int n = rings == 1 ? 211 : 2;
            for (int i = 0; i < rings * n; i++)
                rows.add(move("K" + i, "K" + (i - i % n + (i + 1) % n)));
            var stock = Map.of("K" + (rows.size() - 1), 5L);
            String target = "K" + (rows.size() - n);
            for (int reverse = 0; reverse < 2; reverse++) {
                Collections.reverse(rows);
                var compiler = new GraphCompiler<>(rows);
                for (int repeat = 0; repeat < 3; repeat++) {
                    check(run(compiler, target, 6, stock, Set.of(), Map.of(), Set.of(), budget()).blocked,
                            "Missing deficit for " + rings + " rings of length " + n);
                    check(!run(compiler, target, 5, stock, Set.of(), Map.of(), Set.of(), budget()).blocked,
                            "Exact supply was rejected");
                    check(!run(compiler, target, 6, stock, stock.keySet(), Map.of(), Set.of(), budget()).blocked,
                            "Internal deficit escaped to external supply");
                }
                check(compiler.cacheMetrics().caches().get("conservation_basis").hits() > 0, "No complete basis reused");
            }
        }
        for (long amount = 1; amount <= 2; amount++) {
            var recipe = new GraphRecipe<>("tool", "tool", List.of(new GraphRecipe.Slot<>("X", 1, 0, true, true)),
                    Map.of("X", amount, "T", 1L));
            var compiler = new GraphCompiler<>(List.of(recipe));
            // A virtual return does not enter the machine output. A physical
            // surplus on that same key does cover the one-unit deficit.
            boolean deficit = recipe.dispatchOutputs(1).getOrDefault("X", 0L) == 0;
            check(run(compiler, "X", 2, Map.of("X", 1L), Set.of(), Map.of(), Set.of(), budget()).blocked == deficit,
                    "Configuration return disagrees with physical output");
        }
    }

    private static void reorderedBases() throws Exception {
        // A -> B + C conserves A+B and A+C. With A first, both rows
        // are nonnegative but overlap at A. Swapping the target changes
        // the free columns and the independent donor must remain complete.
        var pair = new LinkedHashMap<String, Long>();
        pair.put("B", 1L);
        pair.put("C", 1L);
        var rows = List.of(
                new GraphRecipe<>("split", "split", List.of(new GraphRecipe.Slot<>("A", 1)), pair),
                new GraphRecipe<>("join", "join", List.of(new GraphRecipe.Slot<>("B", 1),
                        new GraphRecipe.Slot<>("C", 1)), Map.of("A", 1L)));
        for (String warm : List.of("A", "B")) for (int have = 0; have <= 3; ++have)
            for (String target : List.of("B", "C")) for (int demand = 1; demand <= 4; ++demand) {
                var compiler = new GraphCompiler<>(rows);
                for (int i = 0; i < 2; i++)
                    run(compiler, warm, 1, Map.of("A", 2L), Set.of(), Map.of(), Set.of(), budget());
                var stock = Map.of("A", (long) have);
                var cold = run(new GraphCompiler<>(rows), target, demand, stock, Set.of(), Map.of(), Set.of(), budget());
                var limit = new PlanningBudget(0, cold.work, 4_000_000, 0, 64L << 20, () -> false, System::nanoTime);
                var hot = run(compiler, target, demand, stock, Set.of(), Map.of(), Set.of(), limit);
                check(cold.blocked == (demand > have) && hot.blocked == cold.blocked, "Reordered columns changed a proof");
                check(limit.cacheAccessWork() > 0 && limit.cachePreparationWork() == 0 &&
                        hot.work > 0 && hot.work <= cold.work, "The donor consumed the cold budget");
            }
    }

    private static <K> ConservationKernel<K> freeze(List<K> keys, List<BigInteger[]> source, PlanningBudget budget) {
        var result = new java.util.concurrent.atomic.AtomicReference<ConservationKernel<K>>();
        try (var capture = new ConservationKernel.Capture<>(keys, ConservationCacheChecks.sparse(source), result::set)) {
            while (!capture.step(budget)) {}
        }
        return result.get();
    }

    private static void yieldPreparation() {
        var keys = new ArrayList<String>();
        for (int i = 0; i < 128; i++) keys.add("K" + i);
        var rows = new ArrayList<BigInteger[]>();
        for (int i = 0; i < keys.size(); i += 2) {
            var v = new BigInteger[keys.size()];
            Arrays.fill(v, BigInteger.ZERO);
            v[i] = v[i + 1] = BigInteger.ONE;
            rows.add(v);
        }
        var compiler = new GraphCompiler<String>(List.of());
        ConservationCacheChecks.read(compiler, "K0");
        for (boolean abort : List.of(true, false)) {
            var b = new PlanningBudget(0, 1, 1, 8192, 1, () -> false, System::nanoTime);
            b.charge(1);
            b.compilationCharge(1);
            try (var copy = ConservationCacheChecks.copy(compiler, "K0", keys, rows, b)) {
                check(copy != null, "Leaked an interrupted lease");
                while (true) {
                    long before = b.serviceTicks();
                    boolean done = CountFrontierChecks.visit(b, 1, () -> copy.step(b));
                    check(b.serviceTicks() - before <= PlanningBudget.WORK_SCALE +
                            PlanningBudget.Operation.SCAN.ticks, "Wide copy monopolized a turn");
                    if (done || abort) break;
                }
            }
            check(compiler.cacheMetrics().caches().get("conservation_preparation").entries() == 0,
                    "Compiler retained a private writer");
            check((ConservationCacheChecks.read(compiler, "K0") != null) != abort, "Partial or missing sparse kernel");
            check(b.searchWork() == 1 && b.compilationWork() == 1 && b.cachePreparationWork() > 0,
                    "Copy used a solver account");
        }
    }

    private static void speculativeCopy() {
        var keys = new ArrayList<String>();
        for (int i = 0; i < 192; i++) keys.add("K" + i);
        var rows = new ArrayList<BigInteger[]>();
        for (int i = 0; i < 12; i++) {
            var row = new BigInteger[keys.size()];
            for (int j = 0; j < keys.size(); j++)
                row[j] = BigInteger.ONE.shiftLeft(200 + i).add(BigInteger.valueOf(i + j));
            rows.add(row);
        }
        var compiler = new GraphCompiler<String>(List.of());
        for (int i = 0; i < 4; i++) {
            ConservationCacheChecks.read(compiler, keys.get(i));
            var b = budget();
            try (var copy = ConservationCacheChecks.copy(compiler, keys.get(i), keys, rows, b)) {
                while (!copy.step(b)) {}
            }
        }
        var first = ConservationCacheChecks.read(compiler, "K0");
        check(first != null, "No retained kernel");
        var before = compiler.cacheMetrics().caches().get("conservation_basis");
        var small = Collections.singletonList(new BigInteger[]{BigInteger.ONE, BigInteger.ONE});
        ConservationCacheChecks.read(compiler, "K4");
        for (long prep : new long[]{0, 1, 1000}) {
            var b = new PlanningBudget(0, 1, 1, prep, 1, () -> false, System::nanoTime);
            try (var copy = ConservationCacheChecks.copy(compiler, "K4", List.of("K4", "K5"), small, b)) {
                while (copy != null && !copy.step(b)) {}
            }
            var active = compiler.cacheMetrics().caches().get("conservation_basis");
            check(active.evictions() == before.evictions() && active.estimatedBytes() >= before.estimatedBytes(),
                    "Speculative copy evicted a resident " + active);
            check(b.nodes() == 0 && b.reservedBytes() == 0, "Charged retention to search");
        }
        check(ConservationCacheChecks.read(compiler, "K4") != null &&
                ConservationCacheChecks.read(compiler, "K0") == first, "Tiny kernel or original was lost");
    }

    private static void ownershipAndCaps() {
        var keys = new ArrayList<>(List.of("A", "B"));
        var vector = new BigInteger[]{BigInteger.ONE, BigInteger.TWO};
        var source = new ArrayList<BigInteger[]>(); source.add(vector);
        var b = budget(); var kernel = freeze(keys, source, b);
        check(kernel != null && b.reservedBytes() == 0, "Kernel preparation leaked");
        vector[0] = BigInteger.TEN; keys.clear(); source.clear();
        check(kernel.rows() == 1 && kernel.columns() == 2 && kernel.key(0).equals("A") &&
                kernel.row(0).get(0).equals(BigInteger.ONE) && kernel.row(0).get(1).equals(BigInteger.TWO),
                "Capture borrowed a mutable vector or key list");
        // A caller can borrow scalar values but can no longer modify a shared row.
        check(kernel.row(0).get(0).add(BigInteger.ONE).equals(kernel.row(0).get(1)), "Lost column coordinates");
        var manyKeys = new ArrayList<String>(); for (int i = 0; i < 192; i++) manyKeys.add("K" + i);
        var vectors = new ArrayList<BigInteger[]>();
        for (int i = 0; i < 12; i++) {
            var row = new BigInteger[192]; Arrays.fill(row, BigInteger.ONE.shiftLeft(200 + i)); vectors.add(row);
        }
        var compiler = new GraphCompiler<String>(List.of());
        for (int i = 0; i < 32; i++) {
            ConservationCacheChecks.read(compiler, "K" + i);
            var writer = budget();
            try (var copy = ConservationCacheChecks.copy(compiler, "K" + i, manyKeys, vectors, writer)) {
                check(copy != null, "Unexpected admission refusal");
                while (!copy.step(writer)) {}
            }
            check(ConservationCacheChecks.read(compiler, "K" + i) != null && writer.reservedBytes() == 0,
                    "No complete kernel or leaked writer");
            var stats = compiler.cacheMetrics().caches().get("conservation_basis");
            check(stats.entries() <= 8 && stats.estimatedBytes() <= (1L << 20), "Unbounded structural residency");
        }
        var stats = compiler.cacheMetrics();
        check(stats.caches().get("conservation_basis").evictions() > 0, "No weight eviction exercised");
        check(stats.equals(compiler.cacheMetrics()), "Metrics mutated retention");
        for (var row : vectors) Arrays.fill(row, BigInteger.ONE.shiftLeft(4095));
        check(freeze(manyKeys, vectors, b) == null, "Oversized basis admitted");
        check(b.reservedBytes() == 0, "Admission cap leaked request memory");
    }

    private static void limits() throws Exception {
        var compiler = new GraphCompiler<>(recipes(32));
        for (int i = 0; i < 2; i++) {
            var b = budget();
            try (var pass = new ConservationAnalysis<>(compiler, "K0", 1, Map.of(), Set.of(), Map.of(), Set.of(), b)) {
                // Consume the remaining account during the matrix build. A
                // fixed work cap can outlive a faster, complete elimination.
                while (!pass.eliminating()) check(!pass.step(), "Expected an active elimination");
                b.charge(b.remainingWork());
                while (!pass.step()) {}
                throw new AssertionError("Unfunded elimination completed");
            } catch (PlanningBudget.Exhausted expected) {
                check(b.reservedBytes() == 0, "Exhausted request leaked");
            }
        }
        check(ConservationCacheChecks.read(compiler, "K0") == null, "Partial elimination was retained as complete");
        check(run(compiler, "K0", 1, Map.of(), Set.of(), Map.of(), Set.of(), budget()).blocked, "Fresh complete analysis lost proof");
        check(ConservationCacheChecks.read(compiler, "K0") != null, "Complete retry did not replace missing cache");
        var lowMemory = new PlanningBudget(0, 4_000_000, 128L << 10, () -> false, System::nanoTime);
        var result = run(compiler, "K0", 1, Map.of(), Set.of(), Map.of(), Set.of(), lowMemory);
        check(result.blocked && result.peak <= (128L << 10), "Warm basis needed the old dense workspace");
        var cancelled = new AtomicBoolean();
        var b = new PlanningBudget(0, 4_000_000, 64L << 20, cancelled::get, System::nanoTime);
        boolean caught = false;
        try (var analysis = new ConservationAnalysis<>(compiler, "K0", 1, Map.of(), Set.of(), Map.of(), Set.of(), b)) {
            while (b.nodes() < result.work / 2) check(!analysis.step(), "Finished before cancellation");
            cancelled.set(true);
            try { analysis.step(); } catch (CancellationException expected) { caught = true; }
        }
        check(caught && b.reservedBytes() == 0, "Cached analysis cancellation leaked");
        check(run(compiler, "K0", 1, Map.of(), Set.of(), Map.of(), Set.of(), budget()).blocked, "Cancelled borrower corrupted cache");
    }

    private static void randomAndConcurrent() throws Exception {
        var recipes = recipes(24); var compiler = new GraphCompiler<>(recipes);
        for (int i = 0; i < 256; i++) oracle(compiler, recipes, i, true);
        var pool = Executors.newFixedThreadPool(4); var start = new CountDownLatch(1);
        var jobs = new ArrayList<Future<?>>();
        try {
            for (int t = 0; t < 4; t++) {
                final int thread = t;
                jobs.add(pool.submit(() -> { start.await(); for (int i = 0; i < 64; i++) oracle(compiler, recipes, 256 + thread * 64 + i, false); return null; }));
            }
            start.countDown();
            for (var job : jobs) job.get(60, TimeUnit.SECONDS);
        } finally { pool.shutdownNow(); }
    }

    private static void oracle(GraphCompiler<String> compiler, List<GraphRecipe<String>> recipes, int sample, boolean compareCold) throws Exception {
        String target = "K" + (sample % 24);
        long amount = 1 + sample % 11, stored = sample % 7;
        var stock = Map.of("K0", stored, "K1", 2L);
        var seeds = sample % 3 == 0 ? Map.of("K2", 2L) : Map.<String, Long>of();
        var external = sample % 11 == 0 ? Set.of("K3") : Set.<String>of();
        var excluded = sample % 5 == 0 ? Set.of("mix0") : Set.<String>of();
        // Ring edges can move every token anywhere. Every extra recipe preserves
        // the same total, so this is a complete feasibility oracle for these nets.
        boolean deficit = external.isEmpty() && stored + 2 < amount + (seeds.isEmpty() ? 0 : 2);
        var a = run(compiler, target, amount, stock, external, seeds, excluded, budget());
        check(a.blocked == deficit, "Current-stock token oracle failed at " + sample);
        if (compareCold) check(a.blocked == run(new GraphCompiler<>(recipes), target, amount, stock, external, seeds, excluded, budget()).blocked,
                "Warm/cold conclusions differ");
    }

    private static Result run(GraphCompiler<String> compiler, String target, long amount, Map<String, Long> stock, Set<String> external,
                              Map<String, Long> seeds, Set<String> excluded, PlanningBudget budget) throws Exception {
        try (var analysis = new ConservationAnalysis<>(compiler, target, amount, stock, external, seeds, excluded, budget)) {
            while (!analysis.step()) {}
            return new Result(analysis.blocked(), budget.nodes(), budget.peakBytes());
        } finally { check(budget.reservedBytes() == 0, "Analysis retained request memory"); }
    }

    private static PlanningBudget budget() { return new PlanningBudget(0, 4_000_000, 64L << 20, () -> false, System::nanoTime); }
    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
