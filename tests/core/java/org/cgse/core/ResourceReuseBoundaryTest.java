// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** A cold budget must still suffice after an unrelated or obsolete proof. */
public final class ResourceReuseBoundaryTest {
    private record Request(String target, long demand, long raw, Set<String> external, boolean blocked) {
        Map<String, Long> stock() { return Map.of("A", raw, "raw", 1L); }
    }

    private static GraphRecipe<String> r(String in, long amount, String out, long produced) {
        return new GraphRecipe<>(in + out, in + out, List.of(new GraphRecipe.Slot<>(in, amount)), Map.of(out, produced));
    }

    private static List<GraphRecipe<String>> network(int shuffle) {
        var rows = new ArrayList<>(List.of(r("A", 1, "B", 2), r("B", 2, "A", 1),
                r("B", 1, "T", 1), r("raw", 1, "other", 1)));
        for (int i = 0; i < 12; i++) rows.add(r("X" + i, 1, "X" + (i + 1), 1));
        Collections.shuffle(rows, new Random(shuffle));
        return rows;
    }

    private static PlanningBudget budget(long search, long writes) {
        return new PlanningBudget(0, search, 1_000_000, writes, 32L << 20, () -> false, System::nanoTime);
    }

    private static void check(boolean value, Object message) {
        if (!value) throw new AssertionError(message);
    }

    private static void query(GraphCompiler<String> c, Request r, PlanningBudget b) {
        var job = new QuantityAnalysis<>(c, r.target, r.demand, r.stock(), r.external, Map.of(), Set.of(), b, true);
        try {
            while (!job.step()) {}
            check(job.blocked() == r.blocked, r);
        } finally {
            job.discard();
            check(b.reservedBytes() == 0, "query leaked");
        }
    }

    private static void allocation(GraphCompiler<String> c, PlanningBudget b) {
        var work = new AllocationSearch<>(c, "other", 3, Map.of("raw", 1L), Set.of(), Map.of(),
                false, true, Set.of(), b, 0);
        try {
            while (!work.step()) {}
            check(work.result() == null, "invented stock");
        } finally {
            work.discard();
            check(b.reservedBytes() == 0, "allocation leaked");
        }
    }

    private static void orders(int seed) {
        var rows = network(seed);
        var c = new GraphCompiler<>(rows);
        var learn = new Request("T", 3, 1, Set.of(), true);
        query(c, learn, budget(1_000_000, 1_000_000));
        check(c.quantityReceipts.present(), "no observed receipt");
        for (var covered : List.of(learn, new Request("T", 5, 0, Set.of(), true))) {
            var b = budget(1, 0);
            b.charge(1);
            query(c, covered, b);
            check(b.searchWork() == 1 && b.compilationWork() == 0 && b.cacheAccessWork() > 0,
                    "direct receipt needed additional search");
        }
        for (var changed : List.of(new Request("other", 1, 1, Set.of(), false),
                new Request("T", 2, 1, Set.of(), false), new Request("T", 3, 2, Set.of(), false),
                new Request("T", 3, 1, Set.of("A"), false), new Request("T", 4, 2, Set.of(), false),
                new Request("T", 5, 2, Set.of(), true))) {
            var cold = budget(1_000_000, 0);
            query(new GraphCompiler<>(rows), changed, cold);
            var warm = budget(cold.searchWork(), 0);
            query(c, changed, warm);
            check(warm.searchWork() > 0 && warm.searchWork() <= cold.searchWork()
                    && warm.compilationWork() <= cold.compilationWork(), changed);
        }
        var cold = budget(1_000_000, 0);
        allocation(new GraphCompiler<>(rows), cold);
        var warm = budget(cold.searchWork(), 0);
        allocation(c, warm);
        check(warm.searchWork() == cold.searchWork() && warm.cacheAccessWork() > 0, "unrelated price repriced");

        var stop = new AtomicBoolean();
        var b = new PlanningBudget(0, 1, 32L << 20, stop::get, System::nanoTime);
        var job = new QuantityAnalysis<>(c, "T", 3, learn.stock(), Set.of(), Map.of(), Set.of(), b);
        try {
            check(!job.step(), "wide binding checks must be interruptible");
            stop.set(true);
            job.step();
            throw new AssertionError("ignored cancellation");
        } catch (CancellationException expected) {
            check(b.searchWork() == 0, "charged a lookup");
        } finally { job.discard(); }
    }

    private static void scope() {
        var crop = List.of(r("A", 1, "B", 2), r("B", 2, "T", 1));
        var catalog = new ArrayList<>(crop);
        catalog.add(r("raw", 1, "T", 1));
        var c = new GraphCompiler<>(catalog);
        var price = Map.of("A", BigInteger.TWO, "B", BigInteger.ONE, "T", BigInteger.TWO);
        for (boolean restricted : List.of(false, true)) {
            var exclude = restricted ? Set.of("rawT") : Set.<String>of();
            var b = budget(1_000_000, 1_000_000);
            var query = new ResourceProof.Query<>(Map.of("raw", 1L), Set.of(),
                    k -> k.equals("T") ? BigInteger.ONE : BigInteger.ZERO, exclude, c.quantityReceipts);
            try (var proof = new ResourceProof<>(query, crop, price, b)) {
                while (!proof.step()) {}
                check(proof.valid() == restricted, "verification ignored the omitted producer");
            }
            check(c.quantityReceipts.present() == restricted && b.reservedBytes() == 0, "proof escaped scope");
        }
        query(c, new Request("T", 1, 0, Set.of(), false), budget(1_000_000, 0));
    }

    private static void snapshot() {
        var domain = List.of(r("A", 1, "T", 1));
        var c = new GraphCompiler<>(domain);
        var reads = new HashSet<String>();
        var stock = new HashMap<String, Long>() {
            @Override public Long getOrDefault(Object key, Long fallback) {
                if (!reads.add((String) key)) throw new AssertionError("re-read inventory for storage");
                return super.getOrDefault(key, fallback);
            }
        };
        var b = budget(1_000_000, 1_000_000);
        var query = new ResourceProof.Query<>(stock, Set.of(),
                k -> k.equals("T") ? BigInteger.ONE : BigInteger.ZERO, Set.of(), c.quantityReceipts);
        try (var proof = new ResourceProof<>(query, domain, Map.of("A", BigInteger.ONE, "T", BigInteger.ONE), b)) {
            while (!proof.step()) {}
            check(proof.valid() && reads.size() == 2, "deficit not independently checked");
        }
        check(c.quantityReceipts.present() && b.reservedBytes() == 0, "receipt transfer failed");
        var reused = budget(1, 0);
        query(c, new Request("T", 1, 0, Set.of(), true), reused);
        check(reused.searchWork() == 0 && reused.compilationWork() == 0 && reused.cacheAccessWork() > 0,
                "answer lookup spent order work");
        query(c, new Request("T", 1, 1, Set.of(), false), budget(1_000_000, 0));
    }

    private static void direct(GraphCompiler<String> c, Request r, PlanningBudget b) {
        // Force the allocation cursor itself to exercise the retained cut.
        // The two cheap prefix strategies often finish before its first visit.
        b.disableAlgorithms(Set.of("graph.allocation.stock", "graph.allocation.demand"));
        var work = new AllocationSearch<>(c, "T", r.demand, r.stock(), Set.of(), Map.of(),
                false, true, Set.of(), b, 0);
        try {
            while (!work.step()) {}
            if (r.blocked) check(work.result() == null, "impossible delivery");
            else {
                var plan = work.result();
                check(plan != null && plan.status().executable(), "lost a stocked order");
                PlanVerifier.verify(plan);
                PlanVerifier.verifyRuntimeInventory(plan);
            }
        } finally {
            work.discard();
            check(b.reservedBytes() == 0, "allocation retained workspace");
        }
    }

    private static void changedStock() {
        var rows = List.of(r("A", 1, "T", 1));
        var before = new Request("T", 2, 1, Set.of(), true);
        var after = new Request("T", 3, 2, Set.of(), true);
        for (int bits : new int[] {3, Long.SIZE, 2 * Long.SIZE, 4096}) {
            var c = new GraphCompiler<>(rows);
            var b = budget(1_000_000, 1_000_000);
            try (var setup = new ConservationAnalysis<>(c, "T", 1, before.stock(), Set.of(),
                    Map.of("seed", 1L), Set.of(), b)) {
                while (!setup.step()) {}
                check(setup.blocked(), "unavailable reserve");
            }

            // Coprime prices, a strict deficit on A=1 and still one on
            // A=2,T=3. The old negative answer alone cannot prove the latter.
            var k = BigInteger.ONE.shiftLeft(bits - 1);
            var prior = new ResourceProof.Query<>(before.stock(), Set.of(),
                    key -> key.equals("T") ? BigInteger.TWO : BigInteger.ZERO, Set.of(), c.quantityReceipts);
            try (var proof = new ResourceProof<>(prior, rows, Map.of("A", k.add(BigInteger.ONE), "T", k), b)) {
                while (!proof.step()) {}
                check(proof.valid(), "bad original dual");
            }
            check(b.reservedBytes() == 0 && c.quantityReceipts.present(), "unfinished receipt");

            var cold = budget(1_000_000, 0);
            query(new GraphCompiler<>(rows), after, cold);
            var first = budget(cold.searchWork(), 1_000_000);
            query(c, after, first);
            check(first.searchTicks() > 0 && first.searchTicks() <= cold.searchTicks(), "repricing cost " + bits);
            if (bits <= Long.SIZE) {
                var repeated = budget(1, 0);
                query(c, after, repeated);
                check(repeated.searchTicks() == 0 && repeated.compilationWork() == 0 &&
                        repeated.cacheAccessWork() > 0, "new deficit was not shared");
            }
            // The price vector cannot block a changed order with sufficient A.
            query(c, new Request("T", 3, 3, Set.of(), false), budget(1_000_000, 0));
        }
    }

    private static void allocationBoundary() {
        for (int i = 0; i < 8; i++) {
            var rows = network(i);
            var prior = new Request("T", 3, 1, Set.of(), true);
            var c = new GraphCompiler<>(rows);
            query(c, prior, budget(1_000_000, 1_000_000));
            check(c.quantityReceipts.present(), "no reusable prices");
            for (var request : List.of(new Request("T", 2, 1, Set.of(), false),
                    new Request("T", 3, 2, Set.of(), false), prior)) {
                var cold = budget(1_000_000, 0);
                direct(new GraphCompiler<>(rows), request, cold);
                var warm = budget(cold.searchWork(), 0);
                direct(c, request, warm);
                check(warm.cacheAccessWork() > 0 && warm.searchTicks() <= cold.searchTicks(),
                        "miss repriced a changed marking or skipped the cache");
                if (request.blocked) check(warm.searchTicks() < cold.searchTicks(), "covered cut unused");
            }
        }
    }

    private static void owners() {
        var rows = network(0);
        var bill = new Request("T", 3, 1, Set.of(), true);
        for (boolean durable : List.of(false, true)) {
            var index = durable ? new CatalogIndex<>(rows) : CatalogIndex.projection(rows);
            var work = budget(1_000_000, 8192);
            while (!index.step(work)) {}
            var compiler = index.result();
            query(compiler, bill, work);
            var metrics = compiler.cacheMetrics().caches().get("conservation_ports");
            check(metrics.entries() == (durable ? 1 : 0), "Wrong structural index owner");
            // Both owners can exchange an actual proof inside the order.
            check(compiler.quantityReceipts.present(), "Dropped the same-order proof");
            var replay = budget(1, 0);
            replay.charge(1);
            query(compiler, bill, replay);
            check(!replay.workRejected() && replay.cacheAccessWork() > 0, "Reproved the deficit");
        }
    }

    public static void main(String[] args) {
        owners();
        allocationBoundary();
        changedStock();
        snapshot();
        scope();
        for (int seed = 0; seed < 16; seed++) orders(seed);
    }
}
