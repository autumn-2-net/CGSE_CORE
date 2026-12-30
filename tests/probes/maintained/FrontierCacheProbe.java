// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from FrontierCacheProbe-c2e793c4f913. The untouched source is in probes/java.
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

public final class FrontierCacheProbe {
    static int checks, models, feasibleAssignments;
    static void check(boolean b, String why) {
        checks++;
        if (!b)
            throw new AssertionError(why);
    }
    static PlanningBudget budget(long memory) {
        return new PlanningBudget(0, 20_000_000, memory, () -> false, System::nanoTime);
    }

    static ExactLinearProgram.Constraint row(long rhs, Map<Integer, BigInteger> terms) {
        return new ExactLinearProgram.Constraint(terms, BigInteger.valueOf(rhs));
    }

    static List<ExactLinearProgram.Constraint> parents(int n) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < n; i++) rows.add(row(1000, Map.of(i, BigInteger.ONE)));
        return rows;
    }

    static void pressure(PlanningBudget b) {
        long need = b.availableBytes() + 1;
        check(!b.tryReserveSpare(need), "optional storage overcommitted or reclaimed a live checkpoint");
        b.reserve(need);
        b.release(need);
    }

    static CountBounds.Seed seed(PlanningBudget b, CountBounds.Checkpoints cache, int n) {
        try (var parent = new CountBounds(n, parents(n), b, n)) {
            while (!parent.step()) {}
            check(!parent.declined() && !parent.blocked(), "parent failed");
            var seed = parent.snapshot(cache);
            if (seed == null) {
                // Let mandatory work displace old checkpoints, then retry the optional copy.
                pressure(b);
                seed = parent.snapshot(cache);
            }
            check(seed != null, "missing checkpoint");
            return seed;
        }
    }

    static int child(PlanningBudget b, CountBounds.Seed seed, int n, int limit) {
        var rows = parents(n);
        rows.add(row(limit, Map.of(0, BigInteger.ONE)));
        try (var child = new CountBounds(n, rows, b, n, seed)) {
            while (!child.step()) {}
            check(!child.declined() && !child.blocked(), "lost a feasible branch");
            check(BigInteger.valueOf(limit).equals(child.upperBounds()[0]), "lost or mixed assumptions");
            if (n > 1) check(BigInteger.valueOf(1000).equals(child.upperBounds()[n-1]), "lost parent bound");
            return child.upperBounds()[0].intValueExact();
        }
    }

    static void bounded(long memory, int variables, int children) {
        var b = budget(memory);
        var cache = new CountBounds.Checkpoints();
        var siblings = new ArrayList<CountBounds.Seed>();
        try (var scope = b.retained(cache)) {
            long one;
            try (var parent = seed(b, cache, variables)) {
                one = b.reservedBytes();
                for (int i = 0; i < children; i++) siblings.add(Objects.requireNonNull(parent.retain()));
            }
            check(one > 0 && b.reservedBytes() == one, "billed aliases as separate images");
            // Exercise each side of the retired 128-entry limit, then resume all
            // remaining siblings after the only shared image has been reclaimed.
            for (int i = 0; i < children; i++) {
                if (i == 129) {
                    check(b.reservedBytes() == one, "released a live sibling too early");
                    pressure(b);
                    check(b.reservedBytes() == 0, "alias prevented reclamation");
                }
                try (var branch = siblings.get(i)) {
                    child(b, branch, variables, 37 + i);
                }
            }
        }
        check(b.reservedBytes() == 0, "bounded leak " + b.reservedBytes());
    }

    static void metadataDeclined() {
        var b = budget(1L << 20);
        try (var parent = new CountBounds(1, parents(1), b, 1)) {
            while (!parent.step()) {}
            long filler = b.availableBytes() - 512;
            b.reserve(filler);
            try {
                check(parent.snapshot() == null, "retained an unaffordable image");
            } finally {
                b.release(filler);
            }
            child(b, null, 1, 37);
        }
        check(b.reservedBytes() == 0, "metadata-decline leak");
    }

    static void cancellation() {
        for (int at = 1; at <= 3; at++) {
            var polls = new AtomicInteger();
            int stop = at;
            boolean[] armed = {false};
            var b = new PlanningBudget(0, 20_000_000, 32L << 20,
                    () -> armed[0] && polls.incrementAndGet() >= stop, System::nanoTime);
            try (var snapshot = seed(b, new CountBounds.Checkpoints(), 128)) {
                long before = b.reservedBytes();
                armed[0] = true;
                try (var selected = snapshot.retain()) {
                    child(b, selected, 128, 37);
                    throw new AssertionError("ignored cancellation " + at);
                } catch (CancellationException expected) {
                    check(b.reservedBytes() == before, "cancelled child leaked");
                } finally {
                    armed[0] = false;
                }
                child(b, snapshot, 128, 47);
            }
            check(b.reservedBytes() == 0, "cancellation leak");
        }
    }

    static void independentSeeds() {
        var b = budget(1L << 20);
        var cache = new CountBounds.Checkpoints();
        var snapshots = new ArrayList<CountBounds.Seed>();
        try (var scope = b.retained(cache)) {
            for (int i = 0; i < 40; i++) {
                try (var parent = seed(b, cache, 128)) {
                    snapshots.add(Objects.requireNonNull(parent.retain()));
                    snapshots.add(Objects.requireNonNull(parent.retain()));
                }
                check(b.reservedBytes() <= 1L << 20, "independent cache overcommitted");
            }
            try (var cold = snapshots.get(0).retain(); var live = snapshots.get(79).retain()) {
                check(cold == null && live != null, "expected both eviction and warm reuse");
            }
            for (int i = 0; i < snapshots.size(); i++) {
                try (var sibling = snapshots.get(i)) {
                    child(b, sibling, 128, 37 + i);
                }
            }
        }
        check(b.reservedBytes() == 0, "independent seed memory leak");
    }

    static void asynchronousClose() throws Exception {
        var b = budget(32L << 20);
        var selected = new ArrayList<CountBounds.Seed>();
        try (var parent = seed(b, new CountBounds.Checkpoints(), 1)) {
            for (int i = 0; i < 16; i++) selected.add(Objects.requireNonNull(parent.retain()));
        }
        long before = b.reservedBytes();
        var work = new PlanningScheduler.Work<Boolean>() {
            CompletableFuture<List<Integer>> wave;
            public boolean advance(PlanningScheduler.Slice slice) {
                wave = slice.forkStealing(PlanningBudget.Phase.SOLVE, List.of(
                        () -> child(b, selected.get(0), 1, 37), () -> child(b, selected.get(1), 1, 38)));
                slice.releaseAfter(wave, () -> selected.subList(0, 2).forEach(CountBounds.Seed::close));
                selected.subList(2, 16).forEach(CountBounds.Seed::close);
                check(!wave.isDone(), "expected pending worker references");
                check(before > 0 && b.reservedBytes() == before, "closed active worker references early");
                return true;
            }
            public Boolean result() {
                check(wave.isDone() && wave.join().equals(List.of(37, 38)), "missing worker completion");
                return b.reservedBytes() == 0;
            }
        };
        try (var pool = new PlanningScheduler(1, 2, 1, 10_000_000L)) {
            check(pool.submit(work, b).get(5, java.util.concurrent.TimeUnit.SECONDS), "delayed close leak");
        }
    }

    static boolean satisfies(List<ExactLinearProgram.Constraint> rows, BigInteger[] x) {
        for (var r : rows) {
            BigInteger v = BigInteger.ZERO;
            for (var t : r.terms().entrySet()) v = v.add(t.getValue().multiply(x[t.getKey()]));
            if (v.compareTo(r.upper()) > 0)
                return false;
        }
        return true;
    }
    static void verifyPropagation(CountBounds c, List<ExactLinearProgram.Constraint> rows, int n) {
        int count = 0;
        for (int code = 0; code < (1 << (2 * n)); code++) {
            int v = code;
            BigInteger[] x = new BigInteger[n];
            for (int i = 0; i < n; i++) {
                x[i] = BigInteger.valueOf(v & 3);
                v >>= 2;
            }
            if (!satisfies(rows, x))
                continue;
            count++;
            feasibleAssignments++;
            check(!c.blocked(), "false conflict");
            for (int i = 0; i < n; i++) {
                check(x[i].compareTo(c.lowerBounds()[i]) >= 0, "lost lower solution");
                check(c.upperBounds()[i] == null || x[i].compareTo(c.upperBounds()[i]) <= 0, "lost upper solution");
            }
        }
        if (c.blocked())
            check(count == 0, "false infeasible");
    }
    static void coldWarm() throws Exception {
        Random random = new Random(3770231);
        for (int sample = 0; sample < 700; sample++) {
            int n = 2 + random.nextInt(3);
            List<ExactLinearProgram.Constraint> rows = new ArrayList<>();
            for (int i = 0; i < n; i++) rows.add(row(3, Map.of(i, BigInteger.ONE)));
            for (int r = 0; r < 2 + random.nextInt(5); r++) {
                Map<Integer, BigInteger> terms = new LinkedHashMap<>();
                for (int i = 0; i < n; i++) {
                    int v = random.nextInt(7) - 3;
                    if (v != 0)
                        terms.put(i, BigInteger.valueOf(v));
                }
                rows.add(row(random.nextInt(15) - 4, terms));
            }
            PlanningBudget b = budget(32L << 20);
            try (var original = new CountBounds(n, rows, b, rows.size())) {
                while (!original.step()) {
                }
                var snapshot = original.snapshot();
                if (snapshot != null)
                    try (snapshot) {
                        int globals = rows.size();
                        var child = new ArrayList<>(rows);
                        int variable = random.nextInt(n), bound = random.nextInt(4);
                        boolean lower = random.nextBoolean();
                        child.add(row(lower ? -bound : bound,
                                Map.of(variable, lower ? BigInteger.ONE.negate() : BigInteger.ONE)));
                        try (var cold = new CountBounds(n, child, b, globals);
                                var warm = new CountBounds(n, child, b, globals, snapshot)) {
                            while (!cold.step()) {
                            }
                            while (!warm.step()) {
                            }
                            verifyPropagation(cold, child, n);
                            verifyPropagation(warm, child, n);
                            models++;
                            check(cold.blocked() == warm.blocked(), "cold/warm conflict mismatch");
                        }
                    }
                else
                    verifyPropagation(original, rows, n);
            }
            check(b.reservedBytes() == 0, "propagation leak");
        }
    }
    public static void main(String[] args) throws Exception {
        bounded(32L << 20, 1, 160);
        for (int mib = 1; mib <= 8; mib++) bounded((long) mib << 20, 128, 160);
        metadataDeclined();
        cancellation();
        independentSeeds();
        asynchronousClose();
        coldWarm();
        System.out.println("PASS checks=" + checks + " cold_warm_models=" + models + " feasible_assignments="
                + feasibleAssignments + " memory_cases=9 cancel_positions=3 no_leaks=true");
    }
}
