// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** The LP provides prices. Only an exact lifted point may leave the count view. */
public final class CountPackingPopulationTest {
    private static void check(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
    }

    private record Box(BigInteger[] lower, BigInteger[] upper, List<Constraint> rows) {
        CountModelViews open(PlanningBudget budget) {
            return CountModelViews.create(rows, lower, upper, budget);
        }

        boolean valid(BigInteger[] x) {
            for (int i = 0; i < lower.length; i++) {
                if (x[i].compareTo(lower[i]) < 0 || x[i].compareTo(upper[i]) > 0) return false;
            }
            for (var row : rows) {
                var left = ZERO;
                for (var term : row.terms().entrySet()) left = left.add(term.getValue().multiply(x[term.getKey()]));
                if (left.compareTo(row.upper()) > 0) return false;
            }
            return true;
        }
    }

    private static Constraint row(int[] a, BigInteger[] lower, int rhs) {
        var b = valueOf(rhs);
        var terms = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < a.length; i++) {
            terms.put(i, valueOf(a[i]));
            b = b.add(lower[i].multiply(valueOf(a[i])));
        }
        return new Constraint(terms, b);
    }

    /** Construct the optimum independently by a bounded capacity DP. One
     * fixed column and nonzero origins beyond 2^53 stress the lifting. */
    private static Box box(int seed, int extra) {
        var rng = new Random(seed);
        int n = 65, capacity = 114;
        var lo = new BigInteger[n]; var hi = new BigInteger[n];
        int[] cost = new int[n], goal = new int[n], opt = new int[capacity + 1];
        for (int i = 0; i < n; i++) {
            lo[i] = ONE.shiftLeft(70).add(valueOf(i + 1));
            int span = i == 0 ? 0 : 1 + rng.nextInt(4);
            hi[i] = lo[i].add(valueOf(span));
            cost[i] = 1 + rng.nextInt(12);
            goal[i] = -1 - rng.nextInt(22);
            for (int k = 0; k < span; k++)
                for (int z = capacity; z >= cost[i]; z--)
                    opt[z] = Math.max(opt[z], opt[z - cost[i]] - goal[i]);
        }
        return new Box(lo, hi, List.of(row(cost, lo, capacity), row(goal, lo, -opt[capacity] - extra)));
    }

    private static CountPackingPopulation create(CountPackingStructure structure, PlanningBudget budget) {
        try (var core = CountPackingCore.create(structure, budget, Long.MAX_VALUE)) {
            check(core != null, "LP did not fit");
            while (!core.step()) {}
            check(!core.paused() && core.counts() == null && core.sharedRows().isEmpty(),
                    "Shifted columns entered literal enumeration");
            var search = core.continuedPopulation();
            check(search != null && !CountContinuation.WithProof.class.isInstance(search), "Unexpected proof arm");
            return search;
        }
    }

    private record Result(List<BigInteger> counts, long work, long peak) {}

    private static Result solve(Box box, int quantum, ExecutorService other) throws Exception {
        var b = new PlanningBudget(0, 4_000_000, 4L << 20, () -> false, System::nanoTime);
        try (var views = box.open(b)) {
            var view = views.original();
            var structure = views.packingStructure(view);
            check(structure != null && structure.span != null && structure.columns.length == 64, "Bad finite view");
            try (var search = create(structure, b)) {
                check(search.matches(box.rows, box.lower, box.upper), "Scope changed");
                var edited = box.upper.clone();
                edited[1] = edited[1].add(ONE);
                check(!search.matches(box.rows, box.lower, edited), "Foreign bounds matched");
                search.resume(quantum);
                boolean away = false;
                for (int steps = 0; steps < 100_000; steps++) {
                    boolean done = away ? other.submit(search::step).get() : search.step();
                    if (!done) continue;
                    if (search.paused()) {
                        long mark = b.searchWork();
                        check(search.step() && b.searchWork() == mark, "Paused trial advanced");
                        if (other != null) away = !away;
                        search.resume(quantum);
                        continue;
                    }
                    var x = search.counts();
                    check(x != null && box.valid(x), "Candidate failed raw DP model");
                    check(Arrays.equals(views.restoreAndCheck(view, x), x), "Lost original coordinates");
                    x = x.clone();
                    var snapshot = List.of(x.clone());
                    x[0] = x[0].add(ONE);
                    check(!structure.accepts(x), "Fixed coordinate was ignored");
                    check(search.step() && Arrays.asList(search.counts()).equals(snapshot), "Lost verified counts");
                    return new Result(snapshot, b.searchWork(), b.peakBytes());
                }
                throw new AssertionError("No progress across slices");
            }
        } finally {
            check(b.reservedBytes() == 0, "Lifted witness leaked");
        }
    }

    private static void boundaries() {
        var cancelled = new AtomicBoolean();
        var b = new PlanningBudget(0, 2_000_000, 4L << 20, cancelled::get, System::nanoTime);
        try (var views = box(3, 1).open(b)) {
            var descriptor = views.packingStructure(views.original());
            long before = b.reservedBytes();
            try (var core = CountPackingCore.create(descriptor, b, Long.MAX_VALUE)) {
                while (!core.step()) {}
                long held = b.availableBytes() - 1;
                b.reserve(held);
                try {
                    check(core.continuedPopulation() == null, "Memory refusal ignored");
                } finally { b.release(held); }
            }
            check(b.reservedBytes() == before, "Declined handoff leaked");
            try (var search = create(descriptor, b)) {
                search.resume(250_000);
                while (!search.step()) {}
                check(search.paused() && search.counts() == null && search.progress() > 0,
                        "Impossible target returned a solution or a terminal conclusion");
                search.resume(64);
                cancelled.set(true);
                try { search.step(); throw new AssertionError("Ignored cancellation"); }
                catch (CancellationException expected) { cancelled.set(false); }
            }
            check(b.reservedBytes() == before, "Cancelled population leaked");
        }
        check(b.reservedBytes() == 0, "Descriptor leaked");
    }

    /** x_i in [0,2], eight producing columns and one reverse column y.
     * For fixed y, sum(x) <= 14+y and 9*x0+sum(x)-2*y <= 32-y.
     * The net target 32 requires y=0, x0=2, sum(x)=14, so gross 32
     * is implied but gross 33 is not. Keep both original constraints. */
    private static void reversed(boolean grossFirst, int requirement) {
        var lo = new BigInteger[64];
        var hi = new BigInteger[64];
        Arrays.fill(lo, ONE.shiftLeft(96));
        Arrays.fill(hi, lo[0]);
        Arrays.fill(hi, 0, 9, lo[0].add(TWO));
        int[] cap = {1, 1, 1, 1, 1, 1, 1, 1, -1};
        int[] net = {-10, -1, -1, -1, -1, -1, -1, -1, 2};
        var gross = row(Arrays.copyOf(net, 8), lo, -requirement);
        var rows = new ArrayList<>(List.of(row(cap, lo, 14), row(net, lo, -32), row(cap, lo, 14)));
        rows.add(grossFirst ? 0 : rows.size(), gross);
        var box = new Box(lo, hi, rows);
        var b = new PlanningBudget(0, 2_000_000, 4L << 20, () -> false, System::nanoTime);
        try (var views = box.open(b)) {
            var view = views.original();
            var structure = views.packingStructure(view);
            if (requirement == 33) {
                check(structure == null, "Tighter row was treated as redundant");
            } else {
                check(structure != null && structure.reversed[8], "Missing inverse");
                try (var search = create(structure, b)) {
                    search.resume(250000);
                    while (!search.step()) {}
                    var x = search.counts();
                    check(x != null && box.valid(x) && x[8].equals(lo[8]), "Invalid complement lift");
                    check(Arrays.equals(x, views.restoreAndCheck(view, x)), "Original verification failed");
                }
            }
        }
        check(b.reservedBytes() == 0, "Complemented view leaked");
    }

    private static void tail() {
        // The first offspring in this box used to cost more than 10k
        // work after the caller had only one unit left.
        var lower = new BigInteger[512]; var upper = new BigInteger[512];
        Arrays.fill(lower, ONE); Arrays.fill(upper, valueOf(3));
        int[] weights = new int[lower.length];
        Arrays.fill(weights, 1);
        var rows = new ArrayList<Constraint>();
        for (int i = 0; i < 32; i++) rows.add(row(weights, lower, 512));
        Arrays.fill(weights, -1);
        rows.add(row(weights, lower, -513));
        var b = new PlanningBudget(0, 900_000, 8L << 20, () -> false, System::nanoTime);
        try (var views = CountModelViews.create(rows, lower, upper, b);
             var search = create(views.packingStructure(views.original()), b)) {
            search.resume(1);
            while (!search.step()) {}
            check(search.paused() && search.work() < 512, "Oversized mutation slice");
            search.resume(Long.MAX_VALUE);
            b.charge(b.remainingWork() - 1);
            check(search.step() && search.counts() == null && b.searchWork() <= 900_000, "Exceeded request tail");
        }
        check(b.reservedBytes() == 0, "Drained population leaked");
    }

    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (int seed = 1; seed <= 4; seed++) {
                var box = box(seed, 0);
                Result whole = solve(box, Integer.MAX_VALUE, null);
                check(whole.equals(solve(box, 1, worker)), "Worker handoff changed result, work or memory");
                check(whole.equals(solve(box, 97, null)), "Paused search changed result or cost");
            }
        } finally { worker.shutdownNow(); }
        boundaries();
        for (int gross : new int[] {32, 33}) {
            reversed(false, gross);
            reversed(true, gross);
        }
        tail();
        System.out.println("LP population passed DP, lifting, handoff, interruption and accounting checks");
    }
}
