// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Independent integer checks for LP-ranked conditional proposals and restart ownership. */
public final class CountPackingVolumeTest {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private record Box(BigInteger[] lower, BigInteger[] upper, List<Constraint> rows) {
        CountPackingStructure open(PlanningBudget b) {
            int free = (int) Arrays.stream(upper).filter(ONE::equals).count();
            var shape = new CountModelViews.Shape(lower.length, (long) rows.size() * (free + 1), 3, free, false);
            var v = new CountModelViews.View("volume", rows, lower, upper, shape, null,
                    CountModelViews.Semantics.EQUIVALENT, null);
            return CountPackingStructure.create(v, new CountModelViews.Domains(lower, upper, 0), b);
        }

        boolean valid(BigInteger[] x) {
            for (int j = 0; j < lower.length; j++)
                if (x[j].compareTo(lower[j]) < 0 || x[j].compareTo(upper[j]) > 0) return false;
            for (var row : rows) {
                var lhs = ZERO;
                for (var term : row.terms().entrySet()) lhs = lhs.add(x[term.getKey()].multiply(term.getValue()));
                if (lhs.compareTo(row.upper()) > 0) return false;
            }
            return true;
        }
    }

    // All choices consume three units and produce five. Capacity seven allows
    // exactly two purchases but the LP can buy 7/3. A large fixed coordinate
    // forces the candidate to be checked after lifting back to the original rows.
    private static Box fixture(int n, int target) {
        // Descriptor selection uses declared width before substituting fixed coordinates.
        var lower = new BigInteger[Math.max(64, n + 1)]; var upper = new BigInteger[lower.length];
        Arrays.fill(lower, ZERO); Arrays.fill(upper, ZERO); Arrays.fill(upper, 1, n + 1, ONE);
        upper[0] = lower[0] = ONE.shiftLeft(70).add(valueOf(11));
        var rows = new ArrayList<Constraint>();
        for (int r = 0; r < 3; r++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            terms.put(0, valueOf(2));
            for (int j = n; j >= 1; j--) terms.put(j, valueOf(r == 0 ? 3 : r == 1 ? -5 : j % 2));
            rows.add(new Constraint(terms, lower[0].shiftLeft(1).add(valueOf(r == 0 ? 7 : r == 1 ? -target : 1))));
        }
        return new Box(lower, upper, rows);
    }

    private static CountPackingCore.Relaxation price(CountPackingStructure s, PlanningBudget b) {
        var lp = new CountPackingCore.Relaxation(s.matrix, s.rhs, s.profit, b);
        while (!lp.done) check(lp.step(), "bounded LP declined");
        return lp;
    }

    private static int[] order(int n) {
        int[] v = new int[n];
        for (int i = 0; i < n; i++) v[i] = (i + n / 2) % n;
        return v;
    }

    private static void faces(int n, int target, int epoch) {
        var box = fixture(n, target);
        var b = new PlanningBudget(0, 8_000_000, 8L << 20, () -> false, System::nanoTime);
        try (var s = box.open(b)) {
            check(s != null, "descriptor");
            var lp = price(s, b);
            var prior = new CountPackingVolume.Prior(lp, order(n));
            long retained = b.reservedBytes();
            check(CountPackingVolume.create(s, prior, b, 1, epoch) == null, "tiny lease");
            check(b.reservedBytes() == retained, "refused lease leaked");
            var blocked = b.availableBytes();
            b.reserve(blocked);
            var parked = b.parked(bytes -> { throw new AssertionError("sample reclaimed a parked search"); });
            try {
                check(CountPackingVolume.create(s, prior, b, b.remainingWork(), epoch) == null, "overcommitted");
            } finally {
                b.parked(parked);
                b.release(blocked);
            }
            try (var sample = CountPackingVolume.create(s, prior, b, b.remainingWork(), epoch)) {
                check(sample != null, "capacity release did not recover");
                Arrays.fill(lp.point, Double.NaN); Arrays.fill(lp.cost, Double.NaN);
                for (int i = 0; i < 512 + n * n && !sample.advance(b.remainingWork()); i++) {}
                if (target == 10) check(sample.result() != null && box.valid(sample.result()), "lost lifted witness n=" + n + ", epoch=" + epoch);
                else check(sample.result() == null, "nonintegral LP point accepted");
            }
            check(b.reservedBytes() == retained, "trial leaked");
        }
        check(b.reservedBytes() == 0, "descriptor leaked");
    }

    private record Receipt(long work, long search, long peak) {}
    private static Receipt interrupted(ExecutorService worker, boolean cancel) throws Exception {
        int n = 32;
        var box = fixture(n, 11);
        var b = new PlanningBudget(0, 5_000_000, 16L << 20, () -> false, System::nanoTime);
        Receipt receipt;
        try (var s = box.open(b); var pool = CountPackingPopulation.create(s, price(s, b), order(n), b)) {
            long retained = b.reservedBytes();
            pool.resume(Long.MAX_VALUE);
            while (b.reservedBytes() == retained) check(!pool.step(), "premature finish");
            if (cancel) {
                b.cancel();
                try { pool.step(); throw new AssertionError("cancel ignored"); }
                catch (CancellationException expected) {}
            } else {
                for (int i = 0; i < 128; i++) {
                    boolean done = worker != null && (i & 1) != 0 ? worker.submit(pool::step).get() : pool.step();
                    check(!done && pool.counts() == null, "false result");
                }
            }
            receipt = new Receipt(pool.work(), b.searchWork(), b.peakBytes());
        }
        check(b.reservedBytes() == 0, "halt leaked");
        return receipt;
    }

    public static void main(String[] args) throws Exception {
        for (int n : new int[]{5, 8, 9, 16, 63, 65, 129})
            for (int epoch = 0; epoch < 2; epoch++)
                for (int target = 10; target <= 11; target++) faces(n, target, epoch);
        var worker = Executors.newSingleThreadExecutor();
        try {
            check(interrupted(null, false).equals(interrupted(worker, false)), "thread migration changed clock/peak");
            interrupted(worker, true);
        } finally { worker.shutdownNow(); }
        System.out.println("Volume projection passed lifting, cardinality, numeric isolation, memory, migration and cancellation");
    }
}
