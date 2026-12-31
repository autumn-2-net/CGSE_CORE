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
            return CountPackingChecks.structure(v, new CountModelViews.Domains(lower, upper, 0), b);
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
            var blocked = b.availableBytes();
            b.reserve(blocked);
            var parked = b.parked(bytes -> { throw new AssertionError("sample reclaimed a parked search"); });
            try {
                check(CountPackingVolume.create(s, prior, b, epoch) == null, "overcommitted");
            } finally {
                b.parked(parked);
                b.release(blocked);
            }
            try (var sample = CountPackingVolume.create(s, prior, b, epoch)) {
                check(sample != null, "capacity release did not recover");
                Arrays.fill(lp.point, Double.NaN); Arrays.fill(lp.cost, Double.NaN);
                for (int i = 0; i < 512 + n * n && !sample.advance(); i++) {}
                if (target == 10) check(sample.result() != null && box.valid(sample.result()), "lost lifted witness n=" + n + ", epoch=" + epoch);
                else check(sample.result() == null, "nonintegral LP point accepted");
            }
            check(b.reservedBytes() == retained, "trial leaked");
        }
        check(b.reservedBytes() == 0, "descriptor leaked");
    }

    // Both parents choose the cheap first column and one other item.
    // No single insertion fits. Only a simultaneous replacement reaches 10.
    private static void exchange() {
        int n = 4;
        Box box = fixture(n, 10);
        var goal = box.rows.get(1);
        var weights = new LinkedHashMap<>(goal.terms());
        weights.put(1, ONE.negate());
        box.rows.set(1, new Constraint(weights, goal.upper()));
        var b = new PlanningBudget(0, 500000, 4L << 20, () -> false, System::nanoTime);
        try (var s = box.open(b)) {
            int[] ids = {0, 1, 2, 3};
            var lp = price(s, b);
            var prior = new CountPackingVolume.Prior(lp, ids);
            var load = new long[n][s.rhs.length];
            for (int i = 0; i < n; i++)
                for (int r = 0; r < s.rhs.length; r++) load[i][r] = s.matrix[r][i];
            try (var pool = CountPackingPopulation.create(s, lp, ids, b)) {
                var parents = new CountPackingPopulation.Member[] {pool.new Member(), pool.new Member()};
                for (int i = 0; i < parents.length; i++) {
                    var member = parents[i];
                    int j = 2 * i + 1;
                    member.bits[0] = 1L | (1L << j);
                    member.gain = s.profit[0] + s.profit[j];
                    for (int r = 0; r < s.rhs.length; r++)
                        member.free[r] = s.rhs[r] - load[0][r] - load[j][r];
                    check(member.gain < s.target && member.feasible(), "bad parent");
                }
                var left = pool.new Member();
                long before = b.reservedBytes();
                var held = b.availableBytes();
                b.reserve(held);
                try {
                    check(CountPackingLayout.create(parents, load, s.profit, s.target, ids, ids,
                            prior, b) == null, "layout memory limit");
                } finally { b.release(held); }
                try (var layout = CountPackingLayout.create(parents, load, s.profit, s.target, ids, ids, prior, b)) {
                    while (!layout.advance()) {}
                    held = b.availableBytes();
                    b.reserve(held);
                    try { check(CountPackingWalk.create(layout) == null, "walk memory limit"); }
                    finally { b.release(held); }
                    try (var walk = CountPackingWalk.create(layout)) {
                        check(walk != null && !walk.supply(left), "unverified prefix");
                        while (!walk.advance()) {}
                        check(walk.supply(left), "missed exchange");
                        var x = box.lower.clone();
                        for (int i : ids) if ((left.bits[0] & (1L << i)) != 0) x[s.columns[i]] = ONE;
                        check(box.valid(x), "unaffordable swap");
                        check(parents[0].bits[0] == 3 && parents[1].bits[0] == 9, "corrupted pool");
                    }
                }
                check(before == b.reservedBytes(), "held move state");
            }
        }
        check(b.reservedBytes() == 0, "leaked exchange");
    }

    private record Receipt(long work, long search, long peak) {}

    private static Receipt relay(ExecutorService worker, int cancelState, long prefix) throws Exception {
        int n = 48;
        var box = fixture(n, 11);
        var b = new PlanningBudget(0, 6000000, 16L << 20, () -> false, System::nanoTime);
        Receipt receipt;
        try (var s = box.open(b); var pool = CountPackingPopulation.create(s, price(s, b), order(n), b)) {
            long retained = b.reservedBytes();
            while (b.reservedBytes() == retained) check(!pool.step(), "ended before trial");
            long begin = pool.work();
            for (int turn = 0; turn < 16; turn++) {
                if (worker != null) b.wordOperations(1, 16);
                boolean ended = worker != null && (turn & 1) != 0
                        ? worker.submit(() -> CountFrontierChecks.visit(b, prefix, pool::step)).get()
                        : CountFrontierChecks.visit(b, prefix, pool::step);
                check(!ended && pool.counts() == null, "false integer witness");
                if (turn == cancelState - 1) {
                    b.cancel();
                    try {
                        pool.step();
                        throw new AssertionError("ignored cancellation");
                    } catch (CancellationException expected) {
                        break;
                    }
                }
            }
            check(pool.work() > begin, "no paid service");
            receipt = new Receipt(pool.work(), b.searchWork(), b.peakBytes());
        }
        check(b.reservedBytes() == 0, "retained pool after close");
        return receipt;
    }

    private static Receipt interrupted(ExecutorService worker, boolean cancel) throws Exception {
        int n = 32;
        var box = fixture(n, 11);
        var b = new PlanningBudget(0, 5_000_000, 16L << 20, () -> false, System::nanoTime);
        Receipt receipt;
        try (var s = box.open(b); var pool = CountPackingPopulation.create(s, price(s, b), order(n), b)) {
            long retained = b.reservedBytes();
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

    // A restarted population can rotate its pricing sampler while the
    // other proposal owners are suspended. All live and superseded
    // samples must be discharged on an actual search limit.
    private static void lifetime() {
        int n = 129;
        var b = new PlanningBudget(0, 6_000_000, 16L << 20, () -> false, System::nanoTime);
        try (var s = fixture(n, 11).open(b);
             var pool = CountPackingPopulation.create(s, price(s, b), order(n), b)) {
            long retained = b.reservedBytes();
            boolean admitted = false;
            try {
                while (!pool.step()) admitted |= b.reservedBytes() > retained;
                throw new AssertionError("Infeasible integer target claimed a solution or proof");
            } catch (PlanningBudget.Exhausted expected) {
                check(CountPackingChecks.atLimit(expected, b) && admitted && pool.counts() == null,
                        "Missing suspended owner or incorrect limit result");
            }
        }
        check(b.reservedBytes() == 0, "Sampler leaked across a generation");
    }

    /** A detached price point is enough for either sampler. Lack of a
     * population producer must finish dependent consumers without a proof. */
    private static void ablate() {
        for (String sampler : List.of("ordered", "sample", "neither")) {
            var disabled = new HashSet<>(List.of("count_packing_genetic", "count_packing_ordered", "count_packing_sample"));
            String selected = "count_packing_" + sampler;
            disabled.remove(selected);
            var b = new PlanningBudget(0, 1_000_000, 4L << 20, () -> false, System::nanoTime).disableAlgorithms(disabled);
            b.enableAlgorithmMetrics();
            var box = fixture(32, 10);
            try (var s = box.open(b); var pool = CountPackingPopulation.create(s, price(s, b), order(32), b)) {
                while (!pool.step()) {}
                check(!pool.canOfferParent() && pool.parentCount() == 0, "disabled producer ran");
                if (sampler.equals("neither")) {
                    check(pool.counts() == null && pool.candidateOrigin() == null, "invented proposal");
                } else {
                    check(pool.counts() != null && box.valid(pool.counts()), "missed independent sampler");
                    check(selected.equals(pool.candidateOrigin()), "wrong sampler provenance");
                }
            }
            check(b.reservedBytes() == 0, "disabled service leaked");
        }
    }

    private static long dispatches(PlanningBudget budget, String consumer) {
        var usage = budget.algorithmMetrics().algorithms().get("count_packing_" + consumer);
        return usage == null ? 0 : usage.dispatches();
    }

    // The capacity admits two purchases. Every maximal parent has gain ten,
    // so broader input must reach local search even without a score change.
    private static void publicationPressure(int n, boolean afterFirstConsumer, long spare) {
        var disabled = Set.of("count_packing_ordered", "count_packing_sample", "count_packing_metric",
                "count_packing_walk", "count_packing_ranked", "count_packing_diagram",
                "count_packing_section", "count_packing_consensus");
        var b = new PlanningBudget(0, 1_000_000, 4L << 20, () -> false, System::nanoTime)
                .disableAlgorithms(disabled);
        b.enableAlgorithmMetrics();
        try (var s = fixture(n, 11).open(b); var pool = CountPackingPopulation.create(s, price(s, b), order(n), b)) {
            while (!pool.canOfferParent() || afterFirstConsumer && dispatches(b, "pairs") == 0)
                check(!pool.step(), "no first parent");
            // Either the seed's layout or the next population update has no
            // workspace. Evolution must continue without a private snapshot.
            long other = b.availableBytes() - spare;
            b.reserve(other);
            try {
                while (b.searchWork() < 100_000) check(!pool.step(), "workspace loss ended producer");
                check(pool.parentCount() > 1, "no distinct parents");
            } finally { b.release(other); }
            long initial = dispatches(b, "pairs");
            while (b.searchWork() < 200_000) check(!pool.step(), "unexpected packing completion");
            check(dispatches(b, "pairs") > initial, "equal-profit population lost after pressure");
            long delivered = dispatches(b, "layout");
            while (b.searchWork() < 300_000) check(!pool.step(), "unexpected packing completion");
            check(delivered == dispatches(b, "layout"), "unchanged snapshot sent repeatedly");
        }
        check(b.reservedBytes() == 0, "deferred publication leaked");
    }

    public static void main(String[] args) throws Exception {
        publicationPressure(8, false, 0);
        // A small parent message fits but preparing its layout does not.
        publicationPressure(8, false, 640);
        // Layout fits, but the independent exchange query needs more room.
        publicationPressure(8, false, 2400);
        publicationPressure(16, true, 0);
        ablate();
        lifetime();
        for (int n : new int[]{5, 8, 9, 16, 63, 65, 129})
            for (int epoch = 0; epoch < 2; epoch++)
                for (int target = 10; target <= 11; target++) faces(n, target, epoch);
        var worker = Executors.newSingleThreadExecutor();
        try {
            check(interrupted(null, false).equals(interrupted(worker, false)), "thread migration changed clock/peak");
            interrupted(worker, true);
            exchange();
            for (long prefix : new long[]{12345, 12345 * 2 / 3}) {
                var plain = relay(null, 0, prefix);
                var moved = relay(worker, 0, prefix);
                check(plain.work == moved.work && plain.peak == moved.peak && moved.search > plain.search,
                        "unrelated work charged to an interrupted trial");
                relay(worker, 1, prefix);
                relay(worker, 2, prefix);
            }
        } finally { worker.shutdownNow(); }
        System.out.println("Volume projection passed lifting, cardinality, numeric isolation, memory, migration and cancellation");
    }
}
