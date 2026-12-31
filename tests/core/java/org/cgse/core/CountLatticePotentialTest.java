// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Independent Gram determinants check insertion choices and retained factor updates. */
public final class CountLatticePotentialTest {
    private record Factors(ExactRational[][] mu, ExactRational[] norms) {}
    private record Reduced(List<BigInteger[]> basis, long work, long progress, int pauses, int deepSwaps) {}

    public static void main(String[] args) throws Exception {
        int choices = 0, swaps = 0, pauses = 0;
        for (int seed = 0; seed < 96; seed++) {
            var basis = basis(3 + seed % 7, seed);
            var factors = factors(basis);
            for (int pivot = 1; pivot < basis.size(); pivot++) {
                int expected = choice(basis, pivot);
                var budget = budget(8_000_000, 1L << 20);
                try (var scan = new CountLatticePotential(factors.mu, factors.norms, pivot, budget)) {
                    while (!scan.step()) {}
                    check(!scan.declined() && scan.insertion() == expected, "Wrong insertion: " + seed + "/" + pivot);
                    long work = budget.nodes();
                    check(scan.step() && budget.nodes() == work, "Completed scan repeated work");
                    if (expected >= 0) choices++;
                }
                check(budget.reservedBytes() == 0, "Scan leaked");
            }
        }
        var executor = Executors.newSingleThreadExecutor();
        try {
            for (int seed = 0; seed < 24; seed++) {
                var input = basis(5 + seed % 5, 1000 + seed);
                var whole = reduce(input, Long.MAX_VALUE, null);
                var sliced = reduce(input, 7, seed % 2 == 0 ? executor : null);
                check(Arrays.deepEquals(whole.basis.toArray(), sliced.basis.toArray()), "Handoff changed basis");
                check(whole.work == sliced.work && whole.progress == sliced.progress, "Handoff changed work/progress");
                checkLattice(input, whole.basis);
                check(choice(whole.basis, whole.basis.size() - 1) < 0, "Reduction left a useful last insertion");
                swaps += sliced.deepSwaps;
                pauses += sliced.pauses;
            }
        } finally { executor.shutdownNow(); }
        check(choices > 80 && swaps > 5 && pauses > 100, "Insufficient insertion/continuation coverage");
        limits();
        ownerLimits();
        reuse();
        rounding();
        System.out.println("Lattice potential: 96 determinant-oracle bases; choices=" + choices +
                "; 24 whole/sliced reductions, deep swaps=" + swaps + "; pauses=" + pauses +
                "; exact factor updates, thread handoff, cancellation, precision and memory limits passed");
    }

    private static int choice(List<BigInteger[]> basis, int pivot) {
        // Rebuild the complete prefix Gram determinants after each proposed
        // permutation. This does not use the production potential recurrence.
        BigInteger original = potential(basis), best = original;
        int target = -1;
        for (int j = pivot - 1; j >= 0; j--) {
            var changed = new ArrayList<>(basis);
            changed.add(j, changed.remove(pivot));
            var value = potential(changed);
            if (value.compareTo(best) < 0) { best = value; target = j; }
        }
        return best.shiftLeft(2).compareTo(original.multiply(BigInteger.valueOf(3))) < 0 ? target : -1;
    }

    private static BigInteger potential(List<BigInteger[]> basis) {
        BigInteger result = BigInteger.ONE;
        for (int n = 1; n <= basis.size(); n++) {
            var gram = new ArrayList<BigInteger[]>();
            for (int i = 0; i < n; i++) {
                var row = new BigInteger[n];
                for (int j = 0; j < n; j++) {
                    row[j] = BigInteger.ZERO;
                    for (int k = 0; k < basis.get(i).length; k++) row[j] = row[j].add(basis.get(i)[k].multiply(basis.get(j)[k]));
                }
                gram.add(row);
            }
            result = result.multiply(determinant(gram));
        }
        return result;
    }

    private static void checkLattice(List<BigInteger[]> input, List<BigInteger[]> reduced) {
        BigInteger volume = determinant(input).abs();
        check(volume.signum() > 0 && determinant(reduced).abs().equals(volume), "Reduction changed lattice determinant");
        // Cramer's rule for a row basis. Each new vector must have integer
        // coordinates in the input basis. Equal volume then gives equality.
        for (var row : reduced) {
            var replaced = new ArrayList<>(input);
            for (int i = 0; i < input.size(); i++) {
                replaced.set(i, row);
                check(determinant(replaced).remainder(volume).signum() == 0, "Vector escaped the input lattice");
                replaced.set(i, input.get(i));
            }
        }
    }

    private static BigInteger determinant(List<BigInteger[]> matrix) {
        var a = matrix.stream().map(BigInteger[]::clone).toArray(BigInteger[][]::new);
        BigInteger divisor = BigInteger.ONE;
        int sign = 1, n = a.length;
        for (int k = 0; k < n - 1; k++) {
            int pivot = k;
            while (pivot < n && a[pivot][k].signum() == 0) pivot++;
            if (pivot == n) return BigInteger.ZERO;
            if (pivot != k) { var old = a[k]; a[k] = a[pivot]; a[pivot] = old; sign = -sign; }
            for (int i = k + 1; i < n; i++) for (int j = k + 1; j < n; j++) {
                var value = a[i][j].multiply(a[k][k]).subtract(a[i][k].multiply(a[k][j])).divideAndRemainder(divisor);
                check(value[1].signum() == 0, "Non-integral Bareiss oracle");
                a[i][j] = value[0];
            }
            divisor = a[k][k];
        }
        return a[n - 1][n - 1].multiply(BigInteger.valueOf(sign));
    }

    private static List<BigInteger[]> basis(int n, int seed) {
        var random = new Random(7101026L + seed);
        var result = new ArrayList<BigInteger[]>();
        for (int i = 0; i < n; i++) {
            var row = new BigInteger[n];
            for (int j = 0; j < n; j++) row[j] = BigInteger.valueOf(j < i ? 0 : j == i ? 1 + random.nextInt(20) : random.nextInt(41) - 20);
            result.add(row);
        }
        Collections.shuffle(result, random);
        return result;
    }

    private static Factors factors(List<BigInteger[]> basis) {
        var gram = new CountGramSchmidt(basis, () -> {});
        while (!gram.step()) {}
        check(!gram.dependent(), "Independent basis declined");
        return new Factors(gram.mu(), gram.norms());
    }

    private static Reduced reduce(List<BigInteger[]> input, long quantum, ExecutorService executor) throws Exception {
        var budget = new PlanningBudget(0, 8_000_000, 8_000_000, 0, 2L << 20, () -> false, System::nanoTime);
        int pauses = 0, swaps = 0;
        long next = quantum;
        Reduced result;
        try (var basis = reduced(input, budget)) {
            basis.strengthen();
            BigInteger pending = null;
            for (;;) {
                var previous = List.copyOf(basis.columns);
                long progress = basis.progress();
                var status = executor == null ? basis.step() : executor.submit(basis::step).get();
                check(status != CountLatticeBasis.Status.DECLINED, "Unexpected reduction refusal");
                if (!previous.equals(basis.columns)) {
                    // After ordinary LLL the first change of order is a
                    // stronger insertion. A partial permutation must neither
                    // earn progress nor leave a stale factorization.
                    boolean inProgress = pending != null;
                    if (inProgress || progress == basis.progress()) swaps++;
                    if (!inProgress) pending = potential(previous);
                    var rebuilt = factors(basis.columns);
                    check(Arrays.deepEquals(rebuilt.mu, basis.mu) && Arrays.equals(rebuilt.norms, basis.norms),
                            "Insertion corrupted Gram factors");
                    if (basis.progress() != progress) {
                        if (inProgress) check(basis.progress() == progress + 1, "Multiple credits for one insertion");
                        check(potential(basis.columns).shiftLeft(2).compareTo(pending.multiply(BigInteger.valueOf(3))) < 0,
                                "Completed insertion did not certify its potential decrease");
                        pending = null;
                    }
                } else check(pending == null, "Yield lost a partial permutation");
                if (status == CountLatticeBasis.Status.READY) break;
                if (budget.nodes() >= next) {
                    next = budget.nodes() + quantum;
                    long work = budget.nodes(), memory = budget.reservedBytes();
                    check(basis.progress() >= progress && work == budget.nodes() && memory == budget.reservedBytes(),
                            "Paused poll changed state");
                    check(++pauses < 50000, "Reduction stalled");
                }
            }
            result = new Reduced(List.copyOf(basis.columns), budget.nodes(), basis.progress(), pauses, swaps);
        }
        check(budget.reservedBytes() == 0, "Retained scan leaked");
        return result;
    }

    private static void limits() throws Exception {
        var factors = factors(basis(9, 811));
        for (long bytes : new long[] {1, 32768}) {
            var budget = budget(100000, bytes);
            try (var scan = new CountLatticePotential(factors.mu, factors.norms, 8, budget)) {
                check(scan.step() && scan.declined() && scan.insertion() < 0, "Optional memory refusal ignored");
            }
            check(budget.reservedBytes() == 0, "Memory refusal leaked");
        }
        var cancelled = new AtomicBoolean();
        var budget = new PlanningBudget(0, 100000, 1L << 20, cancelled::get, System::nanoTime);
        try (var scan = new CountLatticePotential(factors.mu, factors.norms, 8, budget)) {
            check(!scan.step(), "No retained scan to cancel");
            cancelled.set(true);
            boolean rejected = false;
            try { scan.step(); } catch (CancellationException expected) { rejected = true; }
            check(rejected, "Cancelled scan continued");
        }
        check(budget.reservedBytes() == 0, "Cancelled scan leaked");
        budget = budget(1, 1L << 20);
        try (var scan = new CountLatticePotential(factors.mu, factors.norms, 8, budget)) {
            boolean rejected = false;
            try { while (!scan.step()) {} } catch (PlanningBudget.Exhausted expected) { rejected = true; }
            check(rejected, "Scan ignored hard request limit");
        }
        check(budget.reservedBytes() == 0, "Hard cutoff leaked");
        var huge = ExactRational.of(BigInteger.ONE.shiftLeft(1500));
        var mu = new ExactRational[][] {{ExactRational.ZERO, ExactRational.ZERO}, {huge, ExactRational.ZERO}};
        budget = budget(100000, 1L << 20);
        try (var scan = new CountLatticePotential(mu, new ExactRational[] {
                new ExactRational(BigInteger.ONE, BigInteger.ONE.shiftLeft(1500)), ExactRational.ONE}, 1, budget)) {
            while (!scan.step()) {}
            check(scan.declined() && scan.insertion() < 0, "Precision refusal emitted a choice");
            check(mu[1][0] == huge, "Refused scan mutated factors");
        }
        check(budget.reservedBytes() == 0, "Precision refusal leaked");
        for (int offset : new int[] {-1, 0, 1}) for (int denominatorBase : new int[] {1, 3, 11}) {
            // Outward intervals straddle the strict 3/4 boundary. The exact
            // fallback must distinguish both neighbors from equality.
            var denominator = BigInteger.ONE.shiftLeft(400);
            var ratio = new ExactRational(denominator.multiply(BigInteger.valueOf(3)).shiftRight(2).add(BigInteger.valueOf(offset)), denominator);
            var norm = new ExactRational(BigInteger.ONE, BigInteger.valueOf(denominatorBase));
            var coefficient = denominatorBase == 1 ? ExactRational.ZERO : new ExactRational(BigInteger.ONE, BigInteger.valueOf(3));
            budget = budget(100000, 1L << 20);
            try (var scan = new CountLatticePotential(new ExactRational[][] {
                    {ExactRational.ZERO, ExactRational.ZERO}, {coefficient, ExactRational.ZERO}},
                    new ExactRational[] {norm, norm.multiply(ratio.subtract(coefficient.multiply(coefficient)))}, 1, budget)) {
                while (!scan.step()) {}
                check(!scan.declined() && scan.insertion() == (offset < 0 ? 0 : -1), "Strict boundary rounded: " + offset);
            }
            check(budget.reservedBytes() == 0, "Boundary comparison leaked");
        }
        int n = 20;
        var zeroMu = new ExactRational[n][n]; for (var row : zeroMu) Arrays.fill(row, ExactRational.ZERO);
        var norms = new ExactRational[n]; Arrays.fill(norms, ExactRational.ONE); norms[n - 1] = ExactRational.of(BigInteger.ONE.shiftLeft(1024));
        budget = budget(100000, 1L << 20);
        try (var scan = new CountLatticePotential(zeroMu, norms, n - 1, budget)) {
            while (!scan.step()) {}
            check(scan.declined() && scan.insertion() < 0, "Unbounded exact product accepted");
        }
        check(budget.reservedBytes() == 0, "Wide product refusal leaked");
    }

    private static CountLatticeBasis reduced(List<BigInteger[]> input, PlanningBudget budget) {
        var basis = new CountLatticeBasis(budget);
        try {
            for (var row : input) {
                var support = new long[(row.length + 63) / 64];
                for (int i = 0; i < row.length; i++) if (row[i].signum() != 0) support[i >>> 6] |= 1L << (i & 63);
                basis.append(row.clone(), support);
            }
            basis.begin();
            while (basis.step() != CountLatticeBasis.Status.READY) {}
            return basis;
        } catch (RuntimeException | Error e) {
            basis.close();
            throw e;
        }
    }

    private static void ownerLimits() {
        for (boolean duringInsertion : new boolean[] {false, true}) {
            boolean found = false;
            for (int seed = 0; seed < 24 && !found; seed++) {
                var cancelled = new AtomicBoolean();
                var budget = new PlanningBudget(0, 8_000_000, 1L << 20, cancelled::get, System::nanoTime);
                try (var basis = reduced(basis(9, 1000 + seed), budget)) {
                    long retained = budget.reservedBytes();
                    basis.strengthen();
                    for (;;) {
                        var before = List.copyOf(basis.columns);
                        long prior = basis.progress();
                        if (basis.step() != CountLatticeBasis.Status.REDUCING) break;
                        if (duringInsertion ? !before.equals(basis.columns) && prior == basis.progress()
                                : budget.reservedBytes() > retained) {
                            cancelled.set(true);
                            try { basis.step(); throw new AssertionError("Cancelled refinement continued"); }
                            catch (CancellationException expected) { found = true; }
                            break;
                        }
                    }
                }
                check(budget.reservedBytes() == 0, "Cancelled owner leaked a potential scan");
            }
            check(found, "Did not reach cancellation boundary: " + duringInsertion);
        }

        // The corner required by the final inequality lies outside every
        // interior target. Exhaust spare space after the ordinary projection.
        var budget = budget(1_000_000, 1L << 20);
        var low = new BigInteger[5]; Arrays.fill(low, BigInteger.ZERO);
        var high = new BigInteger[5]; Arrays.fill(high, BigInteger.TEN);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i : new int[]{0, 2}) for (int sign : new int[]{-1, 1})
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.valueOf(sign),
                    i + 1, BigInteger.valueOf(2L * sign)), BigInteger.valueOf(6L * sign)));
        rows.add(new ExactLinearProgram.Constraint(Map.of(4, BigInteger.ONE.negate()), BigInteger.TEN.negate()));
        try (var search = new CountAffineLattice(rows, low, high, budget)) {
            while (!search.lattice.projected()) check(!search.step(), "Projection declined");
            long held = budget.availableBytes() - 32768;
            check(budget.tryReserve(held), "Test did not saturate potential workspace");
            try {
                while (!search.recovering()) check(!search.step(), "Optional refusal terminated the owner");
            } finally { budget.release(held); }
            check(!search.step() && search.enumerating(), "Memory refusal lost the ordinary kernel path");
            CountFrontierChecks.finish(budget, 512, search::step);
            check(search.counts() != null && search.counts()[4].equals(BigInteger.TEN), "Kernel lost boundary witness");
        }
        check(budget.reservedBytes() == 0, "Owner limit coverage failed");
    }

    private static void reuse() {
        var factors = factors(basis(9, 1285));
        var freshBudget = budget(8_000_000, 1L << 20);
        var sharedBudget = budget(8_000_000, 1L << 20);
        var noWrite = new PlanningBudget(0, 8_000_000, 8_000_000, 0, 1L << 20, () -> false, System::nanoTime);
        try (var workspace = new CountLatticePotential.Workspace(factors.norms, sharedBudget);
             var scratch = new CountLatticePotential.Workspace(factors.norms, noWrite)) {
            for (int iteration = 0; iteration < 128; iteration++) {
                int pivot = 1 + iteration % 8;
                try (var fresh = new CountLatticePotential(factors.mu, factors.norms, pivot, freshBudget);
                     var reused = new CountLatticePotential(factors.mu, factors.norms, pivot, sharedBudget, workspace);
                     var uncached = new CountLatticePotential(factors.mu, factors.norms, pivot, noWrite, scratch)) {
                    while (!fresh.step()) {}
                    while (!reused.step()) {}
                    while (!uncached.step()) {}
                    check(fresh.declined() == reused.declined() && fresh.insertion() == reused.insertion(), "Stale cached norm after swap");
                    check(uncached.declined() == reused.declined() && uncached.insertion() == reused.insertion(),
                            "Missing retained norm changed insertion");
                }
                check(sharedBudget.reservedBytes() > 0, "Child disposed owner's bounds");
                // Simulate the immutable replacements made by adjacent swaps;
                // half the campaign reuses an entirely unchanged factorization.
                if (iteration >= 64) {
                    int index = iteration % 9;
                    factors.norms[index] = factors.norms[index].multiply(new ExactRational(BigInteger.valueOf(7), BigInteger.valueOf(5)));
                }
            }
            check(sharedBudget.nodes() < freshBudget.nodes(), "Reuse did not avoid paid conversions");
            check(sharedBudget.cacheAccessWork() > 0 && sharedBudget.cachePreparationWork() > 0 &&
                    noWrite.cachePreparationWork() == 0 && noWrite.searchTicks() > sharedBudget.searchTicks(),
                    "Norm cache bypassed admission or hid conversion work");
            for (boolean differentBudget : new boolean[] {false, true}) {
                boolean rejected = false;
                try (var unused = new CountLatticePotential(factors.mu, differentBudget ? factors.norms : factors.norms.clone(),
                        8, differentBudget ? freshBudget : sharedBudget, workspace)) {}
                catch (IllegalArgumentException expected) { rejected = true; }
                check(rejected, "Bounds crossed a factorization/request scope");
            }
        }
        check(freshBudget.reservedBytes() == 0 && sharedBudget.reservedBytes() == 0 && noWrite.reservedBytes() == 0,
                "Reused bounds leaked");
        System.out.println("Potential bound reuse: 128 fresh/cached scans agree through immutable replacements; work=" +
                freshBudget.nodes() + "->" + sharedBudget.nodes());
    }

    private static void rounding() {
        var half = new ExactRational(BigInteger.ONE, BigInteger.TWO);
        for (int d = 1; d <= 32; d++) for (int n = -128; n <= 128; n++) {
            var value = new ExactRational(BigInteger.valueOf(n), BigInteger.valueOf(d));
            check(CountLatticeBasis.nearestInteger(value).equals(value.add(half).floor()), "Rounding differs on " + n + "/" + d);
        }
        var factors = factors(basis(3, 15));
        var budget = budget(100000, 1L << 20);
        BigInteger unit = BigInteger.ONE.shiftLeft(128);
        try (var scan = new CountLatticePotential(factors.mu, factors.norms, 2, budget)) {
            for (int bit : new int[] {0, 63, 127, 128, 129, 2048, 16383}) for (int offset : new int[] {-1, 0, 1}) {
                var input = BigInteger.ONE.shiftLeft(bit).add(BigInteger.valueOf(offset));
                var quotient = input.divideAndRemainder(unit);
                var ceil = quotient[1].signum() == 0 ? quotient[0] : quotient[0].add(BigInteger.ONE);
                check(scan.up(input).equals(ceil) && scan.down(input).equals(quotient[0]),
                        "Outward rounding lost a discarded bit: " + bit + "/" + offset);
            }
        }
        check(budget.reservedBytes() == 0, "Rounding check leaked");
    }

    private static PlanningBudget budget(long work, long memory) { return new PlanningBudget(0, work, memory, () -> false, System::nanoTime); }
    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
