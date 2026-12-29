// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Independent full-row checks, bounded slices and request-private lifetimes. */
public final class CountMessageSearchTest {
    private record Model(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high) {}
    private static int checks;
    private static void check(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }

    private static void pair(List<ExactLinearProgram.Constraint> rows, Map<Integer, BigInteger> terms, BigInteger rhs) {
        rows.add(new ExactLinearProgram.Constraint(terms, rhs));
        var reverse = new LinkedHashMap<Integer, BigInteger>(); terms.forEach((i, a) -> reverse.put(i, a.negate()));
        rows.add(new ExactLinearProgram.Constraint(reverse, rhs.negate()));
    }

    private static Model model(int seed, boolean translated) {
        int n = 12; var random = new Random(614961L + seed);
        var lo = new BigInteger[n]; var hi = new BigInteger[n]; var witness = new BigInteger[n];
        BigInteger scale = translated ? BigInteger.ONE.shiftLeft(160).add(BigInteger.valueOf(13)) : BigInteger.ONE;
        for (int i = 0; i < n; i++) {
            lo[i] = translated ? BigInteger.ONE.shiftLeft(240).multiply(BigInteger.valueOf(i % 2 == 0 ? -1 : 1)) : BigInteger.valueOf(-2);
            hi[i] = lo[i].add(BigInteger.valueOf(7)); witness[i] = lo[i].add(BigInteger.valueOf(random.nextInt(8)));
        }
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        // Every small block has a unique integer point; its adjacent equation
        // supports interact, including opposite signs and arbitrary offsets.
        for (int i = 0; i < n; i += 2) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            terms.put(i, scale.multiply(BigInteger.valueOf(3))); terms.put(i + 1, scale.multiply(BigInteger.valueOf(-5)));
            pair(rows, terms, terms.get(i).multiply(witness[i]).add(terms.get(i + 1).multiply(witness[i + 1])));
            terms = new LinkedHashMap<>(); terms.put(i, scale.multiply(BigInteger.valueOf(2))); terms.put(i + 1, scale.multiply(BigInteger.valueOf(7)));
            pair(rows, terms, terms.get(i).multiply(witness[i]).add(terms.get(i + 1).multiply(witness[i + 1])));
        }
        if (seed % 2 != 0) Collections.shuffle(rows, random);
        return new Model(rows, lo, hi);
    }

    private static BigInteger[] solve(Model model, long quantum, boolean handoff) throws Exception {
        return solve(model, quantum, handoff, 64L << 20);
    }

    private static BigInteger[] solve(Model model, long quantum, boolean handoff, long memory) throws Exception {
        var budget = new PlanningBudget(0, 60_000_000, 60_000_000, 8192, memory, () -> false, System::nanoTime);
        ExecutorService worker = handoff ? Executors.newSingleThreadExecutor() : null;
        BigInteger[] counts;
        try (var search = CountMessageSearch.create(model.rows, model.low, model.high, budget)) {
            check(search != null, "Missing private candidate");
            check(search.matches(model.rows, model.low, model.high), "Original model did not match");
            var changed = model.low.clone(); changed[0] = changed[0].subtract(BigInteger.ONE);
            check(!search.matches(model.rows, changed, model.high), "Different box reused a frontier");
            long owned = search.work(); budget.charge(1234);
            check(search.work() == owned, "Competing portfolio work advanced private search");
            long previous = search.work(); int turns = 0;
            while (true) {
                boolean done;
                if (handoff && turns++ % 7 == 0)
                    done = worker.submit(() -> CountFrontierChecks.visit(budget, quantum, search::step)).get(30, TimeUnit.SECONDS);
                else done = CountFrontierChecks.visit(budget, quantum, search::step);
                check(search.work() >= previous && search.work() == budget.searchWork() - 1234,
                        "Worker handoff lost work");
                previous = search.work();
                if (done) break;
            }
            counts = search.counts(); check(counts != null, "Small constructive equations were lost"); verify(model, counts);
            BigInteger original = counts[0]; counts[0] = counts[0].subtract(BigInteger.ONE);
            check(search.counts()[0].equals(original), "Witness aliased caller array"); counts = search.counts();
            long paid = budget.nodes(); check(search.step() && budget.nodes() == paid, "Completed search restarted");
        } finally { if (worker != null) worker.shutdownNow(); }
        check(budget.reservedBytes() == 0, "Normal completion leaked memory"); return counts;
    }

    private static void verify(Model m, BigInteger[] values) {
        for (int i = 0; i < values.length; i++) check(values[i].compareTo(m.low[i]) >= 0 && values[i].compareTo(m.high[i]) <= 0, "Original bound");
        for (var row : m.rows) {
            BigInteger sum = BigInteger.ZERO;
            for (var t : row.terms().entrySet()) sum = sum.add(t.getValue().multiply(values[t.getKey()]));
            check(sum.compareTo(row.upper()) <= 0, "Original row");
        }
    }

    private static void refused(Model m) {
        var budget = new PlanningBudget(0, 60_000_000, 64L << 20, () -> false, System::nanoTime);
        try (var result = CountMessageSearch.create(m.rows, m.low, m.high, budget)) { check(result == null, "Unsupported model admitted"); }
        check(budget.reservedBytes() == 0, "Admission refusal leaked");
    }

    private static void fixedFaces() throws Exception {
        for (int sign : new int[]{1, -1}) {
            var fixed = BigInteger.ONE.shiftLeft(170).multiply(BigInteger.valueOf(sign));
            var low = new BigInteger[]{fixed, BigInteger.ZERO, BigInteger.ZERO};
            var high = new BigInteger[]{fixed, BigInteger.valueOf(4), BigInteger.valueOf(3)};
            // Different coefficients on a fixed column. Only after
            // substitution and flooring do these imply 3*x + 5*y = 11.
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            rows.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.TWO, 1, BigInteger.valueOf(6),
                    2, BigInteger.TEN), fixed.shiftLeft(1).add(BigInteger.valueOf(23))));
            rows.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE, 1, BigInteger.valueOf(-9),
                    2, BigInteger.valueOf(-15)), fixed.subtract(BigInteger.valueOf(31))));
            rows.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE), fixed));
            check(Arrays.equals(solve(new Model(rows, low, high), 1, true),
                    new BigInteger[]{fixed, BigInteger.TWO, BigInteger.ONE}), "Fixed offset lost the equality");
            // Remove the pure bound before letting the formerly fixed
            // column vary. These two inequalities are no longer a pair.
            var wider = low.clone();
            wider[0] = fixed.subtract(BigInteger.ONE);
            refused(new Model(rows.subList(0, 2), wider, high));
            rows.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE), fixed.subtract(BigInteger.ONE)));
            refused(new Model(rows, low, high));
        }
    }

    private static void limits() throws Exception {
        Model m = model(0, false);
        var hi = m.high.clone(); hi[0] = m.low[0].add(BigInteger.valueOf(32)); refused(new Model(m.rows, m.low, hi));
        hi[0] = null; refused(new Model(m.rows, m.low, hi));
        // One unpaired face still leaves eleven exact equalities.
        var unpaired = new ArrayList<>(m.rows);
        unpaired.remove(0);
        solve(new Model(unpaired, m.low, m.high), 1, true);
        // Without any paired equality the same weighted rows must decline.
        var inequalities = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < m.rows.size(); i += 2) inequalities.add(m.rows.get(i));
        refused(new Model(inequalities, m.low, m.high));

        // In [-2,5] neither 3*y nor its negative reaches 2^31. Thus
        // -2^31*x + 3*y = 0 splits exactly into x = 0 and y = 0.
        var wide = new ArrayList<ExactLinearProgram.Constraint>();
        pair(wide, Map.of(0, BigInteger.valueOf(Integer.MIN_VALUE), 1, BigInteger.valueOf(3)), BigInteger.ZERO);
        var point = solve(new Model(wide, m.low, m.high), 1, false);
        check(point[0].signum() == 0 && point[1].signum() == 0, "Incorrect wide equality split");
        var oversized = new ArrayList<ExactLinearProgram.Constraint>();
        pair(oversized, Map.of(0, BigInteger.ONE.shiftLeft(1024), 1, BigInteger.valueOf(3)), BigInteger.ZERO);
        var big = solve(new Model(oversized, m.low, m.high), 1, true);
        check(big[0].signum() == 0 && big[1].signum() == 0, "BigInteger normalization lost precision");
        var budget = new PlanningBudget(0, 60_000_000, 1, () -> false, System::nanoTime);
        check(CountMessageSearch.create(m.rows, m.low, m.high, budget) == null && budget.reservedBytes() == 0, "Low-memory admission leaked");
        budget = new PlanningBudget(0, 60_000_000, 64L << 20, () -> false, System::nanoTime);
        budget.proofJournal(new CountProof.Journal(1L << 20));
        check(CountMessageSearch.create(m.rows, m.low, m.high, budget) == null && budget.reservedBytes() == 0, "Private messages entered proof export");
        var cancelled = new AtomicBoolean();
        budget = new PlanningBudget(0, 60_000_000, 64L << 20, cancelled::get, System::nanoTime);
        try (var search = CountMessageSearch.create(m.rows, m.low, m.high, budget)) {
            search.step(); cancelled.set(true);
            try { search.step(); throw new AssertionError("Ignored cancellation"); }
            catch (CancellationException expected) { checks++; }
        }
        check(budget.reservedBytes() == 0, "Cancellation leaked");
        for (long work : new long[]{1, 128, 8192}) {
            budget = new PlanningBudget(0, work, 64L << 20, () -> false, System::nanoTime);
            try (var search = CountMessageSearch.create(m.rows, m.low, m.high, budget)) {
                if (search != null) while (!search.step()) {}
            } catch (PlanningBudget.Exhausted expected) { checks++; }
            check(budget.reservedBytes() == 0, "Work cutoff leaked");
        }
    }

    private static void infeasibleIsOnlyNoWitness() {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        pair(rows, Map.of(0, BigInteger.TWO, 1, BigInteger.valueOf(3)), BigInteger.ONE);
        BigInteger[] lo = {BigInteger.ZERO, BigInteger.ZERO}, hi = {BigInteger.valueOf(3), BigInteger.valueOf(3)};
        var budget = new PlanningBudget(0, 1_000_000, 64L << 20, () -> false, System::nanoTime);
        try (var search = CountMessageSearch.create(rows, lo, hi, budget)) {
            check(search != null, "Unreachable finite sum was not exercised");
            CountFrontierChecks.finish(budget, 1, search::step);
            check(search.counts() == null, "Fabricated solution for impossible finite sum");
        }
        check(budget.reservedBytes() == 0, "Empty finite search leaked");
    }

    private static void inconsistentTriangle(long memory) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        pair(rows, Map.of(0, BigInteger.TWO, 1, BigInteger.TWO), BigInteger.TWO);
        pair(rows, Map.of(1, BigInteger.TWO, 2, BigInteger.TWO), BigInteger.TWO);
        pair(rows, Map.of(0, BigInteger.TWO, 2, BigInteger.TWO), BigInteger.TWO);
        // Independent exhaustive oracle: each pair requires opposite Boolean
        // values, which cannot simultaneously hold around this odd cycle.
        for (int tuple = 0; tuple < 8; tuple++) {
            int x = tuple & 1, y = (tuple >>> 1) & 1, z = (tuple >>> 2) & 1;
            check(x + y != 1 || y + z != 1 || x + z != 1, "Unexpected triangle witness");
        }
        for (long quantum : new long[]{1, 32768}) {
            BigInteger[] lo = {BigInteger.ZERO, BigInteger.ZERO, BigInteger.ZERO};
            BigInteger[] hi = {BigInteger.ONE, BigInteger.ONE, BigInteger.ONE};
            var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, memory, () -> false, System::nanoTime);
            try (var search = CountMessageSearch.create(rows, lo, hi, budget)) {
                check(search != null, "Triangle did not enter private search");
                CountFrontierChecks.finish(budget, quantum, search::step);
                check(search.counts() == null, "Fabricated triangle witness");
                check(budget.remainingWork() > 0, "Triangle did not finish");
                long paid = budget.nodes(); check(search.step() && budget.nodes() == paid, "Exhausted triangle search restarted");
            }
            check(budget.reservedBytes() == 0, "Backtracking to an empty stack leaked");
            // Both assignments must remain contradictory even when their
            // incidental search order changes. Exercise each subdomain directly.
            for (var value : List.of(BigInteger.ZERO, BigInteger.ONE)) {
                hi[0] = lo[0] = value;
                try (var fixed = CountMessageSearch.create(rows, lo, hi, budget)) {
                    check(fixed != null, "Missing fixed triangle");
                    CountFrontierChecks.finish(budget, quantum, fixed::step);
                    check(fixed.counts() == null && budget.remainingWork() > 0, "Wrong child feasibility");
                }
                check(budget.reservedBytes() == 0, "Triangle child leaked");
            }
        }
    }

    private static void mixedIntervals() throws Exception {
        // After integer rounding the first pair gives x+y=1. The next
        // three faces reduce to -8 <= 2x-3y <= 0, and 2x <= -1 forces
        // x <= -1. Exactly (-1,2) survives. Both orientations are tested.
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        int[][] data = {{4, 4, 7}, {-3, -3, -1}, {2, -3, 19}, {4, -6, 1}, {-6, 9, 25}, {2, 0, -1}};
        for (var row : data) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            for (int i = 0; i < 2; i++) if (row[i] != 0) terms.put(i, BigInteger.valueOf(row[i]));
            rows.add(new ExactLinearProgram.Constraint(terms, BigInteger.valueOf(row[2])));
        }
        var low = new BigInteger[]{BigInteger.valueOf(-3), BigInteger.valueOf(-3)};
        var high = new BigInteger[]{BigInteger.valueOf(4), BigInteger.valueOf(4)};
        var m = new Model(rows, low, high);
        var expected = new BigInteger[]{BigInteger.ONE.negate(), BigInteger.TWO};
        check(Arrays.equals(expected, solve(m, 1, true)), "Incorrect signed floor or band");
        Collections.reverse(rows);
        check(Arrays.equals(expected, solve(m, 32768, false)), "Reversed mixed faces");
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE.negate()), BigInteger.ZERO));
        var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
        try (var search = CountMessageSearch.create(rows, low, high, budget)) {
            check(search == null, "Empty intersection admitted");
        }
        check(budget.reservedBytes() == 0, "Empty band leaked");
    }

    static long firstFit(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high) {
        long[] next = {1};
        while (true) {
            long bytes = next[0];
            var budget = new PlanningBudget(0, 60_000_000, bytes, () -> false, System::nanoTime);
            try (var search = CountMessageSearch.create(rows, low, high, budget, amount -> next[0] = amount)) {
                if (search != null) return bytes;
                check(next[0] > bytes && next[0] <= 64L << 20, "Non-progressing workspace receipt");
            } finally {
                check(budget.reservedBytes() == 0, "Failed message table leaked");
            }
        }
    }

    private static void wide() throws Exception {
        var lo = new BigInteger[1025];
        Arrays.fill(lo, BigInteger.ZERO);
        var hi = lo.clone();
        var row = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < 24; i++) {
            hi[i] = BigInteger.ONE;
            row.put(i, BigInteger.valueOf(2));
        }
        // The sign bit is a legal value and a large target still fits
        // the unsigned sparse path representation.
        int last = hi.length - 1;
        hi[last] = BigInteger.valueOf(31);
        row.put(last, BigInteger.valueOf(1801));
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        pair(rows, row, BigInteger.valueOf(31L * 1801 + 48));
        var result = solve(new Model(rows, lo, hi), 128, true, 32L << 20);
        check(Arrays.equals(result, hi), "Packed paths dropped a high value");

        var mixed = new ArrayList<ExactLinearProgram.Constraint>();
        var coefficients = Map.of(0, BigInteger.valueOf(4151), 1, BigInteger.valueOf(4093),
                2, BigInteger.valueOf(2399));
        var target = BigInteger.valueOf(4151L * 12 + 4093L * 13 + 2399L * 17);
        pair(mixed, coefficients, target);
        check(solve(new Model(mixed, new BigInteger[]{BigInteger.ZERO, BigInteger.ZERO, BigInteger.ZERO},
                new BigInteger[]{BigInteger.valueOf(31), BigInteger.valueOf(31), BigInteger.valueOf(31)}),
                128, true, 32L << 20) != null, "Wide signed-sum proposal lost its solution");
    }

    private static void sparseCapacity() throws Exception {
        var low = new BigInteger[]{BigInteger.ZERO, BigInteger.ZERO};
        var high = new BigInteger[]{BigInteger.ONE, BigInteger.ONE};
        long price = 1_000_000;
        for (int sign : new int[]{-1, 1}) {
            for (int first = 0; first < 2; first++) {
                var rows = new ArrayList<ExactLinearProgram.Constraint>();
                pair(rows, Map.of(0, BigInteger.TWO, 1, BigInteger.TWO), BigInteger.TWO);
                // The coarse capacity cannot tell these prices apart. Only one
                // child is valid in the original coordinates.
                rows.add(new ExactLinearProgram.Constraint(Map.of(
                        first, BigInteger.valueOf(price * sign),
                        1 - first, BigInteger.valueOf(price * sign + 1)), BigInteger.valueOf(price * sign)));
                var model = new Model(rows, low, high);
                var point = solve(model, 1, true, 128L << 10);
                check(point[first].equals(BigInteger.ONE), "Returned rounded capacity instead of original");
            }
        }
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        pair(rows, Map.of(0, BigInteger.TWO, 1, BigInteger.TWO), BigInteger.TWO);
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.valueOf(price + 1),
                1, BigInteger.valueOf(price + 3)), BigInteger.valueOf(price)));
        var budget = new PlanningBudget(0, 30_000, 30_000, 0, 128L << 10, () -> false, System::nanoTime);
        try (var search = CountMessageSearch.create(rows, low, high, budget)) {
            check(search != null, "Sparse proposal refused");
            CountFrontierChecks.finish(budget, 1, search::step);
            check(search.counts() == null && budget.remainingWork() > 0, "False sparse candidate");
        }
        check(budget.reservedBytes() == 0, "Negative proposal leaked");
    }

    private static void receipt() {
        var low = new BigInteger[]{BigInteger.ZERO, BigInteger.ZERO, BigInteger.ZERO};
        var high = new BigInteger[]{BigInteger.valueOf(3), BigInteger.ONE, BigInteger.ONE};
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        pair(rows, Map.of(0, BigInteger.ONE, 1, BigInteger.TWO, 2, BigInteger.valueOf(3)), BigInteger.valueOf(3));
        long exact = 1_000_000;
        for (int trial = 0; trial < 3; trial++) {
            var budget = new PlanningBudget(0, trial == 2 ? exact - 1 : exact, 1_000_000, 0,
                    64L << 20, () -> false, System::nanoTime);
            try (var arm = CountMessageSearch.create(rows, low, high, budget)) {
                check(arm != null, "Missing order");
                try {
                    while (!CountFrontierChecks.visit(budget, 1, arm::step))
                        check(arm.counts() == null, "Partial row verification published");
                    if (trial == 0) exact = budget.searchWork();
                    check(trial != 2 && arm.counts() != null && budget.searchWork() == exact,
                            "Final paid row lost");
                    verify(new Model(rows, low, high), arm.counts());
                } catch (PlanningBudget.Exhausted exhausted) {
                    check(trial == 2 && exhausted.limit() == PlanningBudget.Limit.SEARCH_LIMIT &&
                            arm.counts() == null, "Unverified order at the boundary");
                }
            } finally {
                check(budget.reservedBytes() == 0, "Receipt leaked");
            }
        }
    }

    private static void sparseBands() {
        // The unscaled equality has only a handful of inputs but hundreds of
        // thousands of sums. Include reversed intervals, negative offsets and
        // fixed columns. Check each witness in the unscaled model.
        var rng = new Random(173053147);
        for (int sample = 0; sample < 24; sample++) {
            var a = new LinkedHashMap<Integer, BigInteger>();
            var low = new BigInteger[6];
            var high = low.clone();
            BigInteger rhs = BigInteger.ZERO;
            for (int i = 0; i < low.length; i++) {
                int width = i == 0 ? 0 : 1 + rng.nextInt(3);
                low[i] = BigInteger.valueOf(i % 2 == 1 ? -1 : 1).shiftLeft(90);
                high[i] = low[i].add(BigInteger.valueOf(width));
                var price = BigInteger.valueOf(100_001L + rng.nextInt(100_000));
                if (rng.nextBoolean()) price = price.negate();
                a.put(i, price);
                rhs = rhs.add(price.multiply(low[i].add(BigInteger.valueOf(rng.nextInt(width + 1)))));
            }
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            pair(rows, a, rhs);
            if (sample % 2 == 1) Collections.reverse(rows);
            var budget = new PlanningBudget(0, 600_000, 2L << 20, () -> false, System::nanoTime);
            try (var arm = CountMessageSearch.create(rows, low, high, budget)) {
                check(arm != null, "Sparse row required a full target table");
                while (!arm.step()) {}
                check(arm.counts() != null, "Coarse intervals lost a feasible signed row");
                verify(new Model(rows, low, high), arm.counts());
            }
            check(budget.reservedBytes() == 0, "Sparse band leaked");
        }
        // Several integer assignments hit the rounded band, but the only
        // exact sums are 0, a, a+1 and 2a+1. A-1 must be rejected.
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var a = BigInteger.valueOf(100_003);
        pair(rows, Map.of(0, a, 1, a.add(BigInteger.ONE)), a.subtract(BigInteger.ONE));
        var budget = new PlanningBudget(0, 600_000, 2L << 20, () -> false, System::nanoTime);
        try (var arm = CountMessageSearch.create(rows, new BigInteger[]{BigInteger.ZERO, BigInteger.ZERO},
                new BigInteger[]{BigInteger.ONE, BigInteger.ONE}, budget)) {
            check(arm != null, "Rounded band not exercised");
            while (!arm.step()) {}
            check(arm.counts() == null, "Rounded equality accepted without checking the original");
        }
        check(budget.reservedBytes() == 0, "Failed sparse equality leaked");
    }

    public static void main(String[] args) throws Exception {
        sparseBands();
        receipt();
        sparseCapacity();
        wide();
        for (int seed = 0; seed < 4; seed++) {
            Model model = model(seed, seed >= 2);
            BigInteger[] small = solve(model, 1, seed == 0), large = solve(model, 32768, false);
            check(Arrays.equals(small, large), "Slice sizes changed deterministic witness");
        }
        // Both root marginals tie at 1/2. Independently rounding them to zero
        // violates the row; exact private branching must finish the proposal.
        var symmetric = new ArrayList<ExactLinearProgram.Constraint>();
        pair(symmetric, Map.of(0, BigInteger.TWO, 1, BigInteger.TWO), BigInteger.TWO);
        var m = new Model(symmetric, new BigInteger[]{BigInteger.ZERO, BigInteger.ZERO},
                new BigInteger[]{BigInteger.ONE, BigInteger.ONE});
        // Leave space for the DFS stack, but not for optional joint rounding.
        long small = firstFit(m.rows, m.low, m.high) + 256;
        check(Arrays.equals(solve(m, 1, true, small), solve(m, 32768, false, small)), "Decimation changed with handoff/slices");
        check(Arrays.equals(solve(m, 1, true), solve(m, 32768, false)), "Joint rounding changed with handoff/slices");
        fixedFaces();
        limits();
        infeasibleIsOnlyNoWitness();
        inconsistentTriangle((1L << 20) + (28L << 10));
        inconsistentTriangle(64L << 20);
        mixedIntervals();
        System.out.println("Equality messages: " + checks + " checks; original integers, translated/scaled rows, slices, handoff, admission, cancellation and limits passed");
    }
}
