// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Sparse state must agree with the dense integer vectors at every observed checkpoint. */
public final class CountSparseAffineTest {
    private record Model(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high) {}
    private record Result(BigInteger[] counts, long work, long progress, int pauses) {}
    private static long audits;
    private static int cancellations, sizeReductions, swaps;

    public static void main(String[] args) throws Exception {
        for (int n : new int[] {8, 31, 63, 64, 65, 96, 127, 128}) for (int seed = 0; seed < 4; seed++) {
            Model model = model(n, seed);
            Result full = solve(model, 131072, 131072, null);
            Result sliced = solve(model, 1024, 17, null);
            same(full, sliced);
            check(full.counts != null, "Planted sparse model declined: " + n + "/" + seed);
            if (n >= 31) check(sliced.pauses > 0, "Continuation not exercised");
        }
        // Dense signed balances exercise supports becoming empty/nonempty
        // during size reduction and prefix/deep swaps, not only unit columns.
        for (int seed = 0; seed < 48; seed++) {
            Model model = dense(seed);
            same(solve(model, 131072, 131072, null), solve(model, 1024, 113, null));
        }
        var pool = Executors.newFixedThreadPool(2);
        try {
            Model model = model(65, 5);
            same(solve(model, 1024, 73, null), solve(model, 1024, 73, pool));
        } finally { pool.shutdownNow(); }
        sparseWork();
        limits();
        check(cancellations > 0 && sizeReductions > 0 && swaps > 0, "Missing basis mutation coverage");
        System.out.println("Sparse affine: 81 paired whole/sliced/handoff models; dense-state audits=" + audits +
                "; cancellations=" + cancellations + "; size reductions=" + sizeReductions + "; swaps=" + swaps);
    }

    private static Model model(int n, int seed) {
        var random = new Random(711001L + seed * 97L + n);
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        var ids = new ArrayList<Integer>();
        for (int i = 0; i < n; i++) {
            low[i] = BigInteger.valueOf(i % 7 - 3);
            if ((seed & 1) != 0) low[i] = low[i].add(BigInteger.ONE.shiftLeft(90).multiply(BigInteger.valueOf(i % 2 == 0 ? 1 : -1)));
            high[i] = low[i].add(BigInteger.valueOf(12));
            ids.add(i);
        }
        Collections.shuffle(ids, random);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int j = 4; j < n; j++) {
            int i = ids.get(j), free = ids.get(j % 4);
            BigInteger a = BigInteger.valueOf(2 + j % 2);
            var terms = new TreeMap<Integer, BigInteger>();
            terms.put(i, BigInteger.ONE);
            terms.put(free, a.negate());
            equation(rows, terms, low[i].subtract(a.multiply(low[free])));
        }
        Collections.shuffle(rows, random);
        return new Model(rows, low, high);
    }

    private static Model dense(int seed) {
        var random = new Random(23777L + seed);
        int n = 6 + seed % 7;
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        var planted = new BigInteger[n];
        for (int i = 0; i < n; i++) {
            low[i] = BigInteger.valueOf(-3);
            high[i] = BigInteger.valueOf(12);
            planted[i] = BigInteger.valueOf(random.nextInt(16) - 3);
        }
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int j = 0; j < n - 3; j++) {
            var terms = new TreeMap<Integer, BigInteger>();
            BigInteger rhs = BigInteger.ZERO;
            for (int i = 0; i < n; i++) {
                var a = BigInteger.valueOf(random.nextInt(9) - 4);
                if (a.signum() != 0) terms.put(i, a);
                rhs = rhs.add(a.multiply(planted[i]));
            }
            equation(rows, terms, rhs);
        }
        Collections.shuffle(rows, random);
        return new Model(rows, low, high);
    }

    private static void equation(List<ExactLinearProgram.Constraint> rows, Map<Integer, BigInteger> terms, BigInteger rhs) {
        rows.add(new ExactLinearProgram.Constraint(terms, rhs));
        var reverse = new TreeMap<Integer, BigInteger>();
        terms.forEach((i, a) -> reverse.put(i, a.negate()));
        rows.add(new ExactLinearProgram.Constraint(reverse, rhs.negate()));
    }

    private static Result solve(Model model, long first, long quantum, ExecutorService pool) throws Exception {
        var budget = new PlanningBudget(0, 20_000_000, 128L << 20, () -> false, System::nanoTime);
        Result result;
        try (var search = new CountAffineLattice(model.rows, model.low, model.high, budget)) {
            var audit = new Observer(model);
            int pauses = 0;
            while (true) {
                long units = pauses == 0 ? first : quantum;
                var turn = (Callable<Boolean>) () -> CountFrontierChecks.visit(budget, units, () -> {
                    boolean done = search.step();
                    audit.observe(search.lattice);
                    return done;
                });
                if (pool == null ? turn.call() : pool.submit(turn).get(30, TimeUnit.SECONDS)) break;
                pauses++;
                long work = budget.searchWork();
                check(search.counts() == null && budget.searchWork() == work, "Paused solver changed state");
            }
            BigInteger[] counts = search.counts();
            if (counts != null) valid(model, counts);
            result = new Result(counts, budget.searchWork(), search.progress(), pauses);
        }
        check(budget.reservedBytes() == 0, "Sparse workspace leaked");
        return result;
    }

    // Do not depend on the elimination order. Discover mathematical
    // equalities from the original paired rows and a particular point + span.
    // Every equality once implied must survive every later basis operation.
    static final class Kernel {
        private final List<ExactLinearProgram.Constraint> rows;
        private final BitSet fixed = new BitSet();
        private int rank = -1;
        long checks;

        Kernel(List<ExactLinearProgram.Constraint> rows) {
            this.rows = rows.stream().filter(row -> !row.terms().isEmpty() &&
                    row.terms().values().iterator().next().signum() > 0).toList();
        }

        void audit(CountLatticeBasis basis) {
            if (basis.point == null) return;
            int next = basis.point.length - basis.columns.size();
            for (int r = 0; r < rows.size(); r++) {
                if (next == rank && !fixed.get(r)) continue;
                var row = rows.get(r);
                checks++;
                boolean implied = value(row, basis.point).equals(row.upper());
                if (implied) for (var direction : basis.columns) {
                    checks++;
                    if (value(row, direction).signum() != 0) { implied = false; break; }
                }
                if (implied) fixed.set(r);
                else check(!fixed.get(r), "Previously exact equality left the integer kernel");
            }
            check(fixed.cardinality() >= next, "A dimension disappeared without an equality");
            rank = next;
        }

        private static BigInteger value(ExactLinearProgram.Constraint row, BigInteger[] vector) {
            BigInteger sum = BigInteger.ZERO;
            for (var term : row.terms().entrySet()) {
                var x = vector[term.getKey()];
                if (x.signum() != 0) sum = sum.add(term.getValue().multiply(x));
            }
            return sum;
        }
    }

    private static final class Observer {
        private final Kernel kernel;
        private final IdentityHashMap<BigInteger[], long[]> previous = new IdentityHashMap<>();
        private final Set<BigInteger[]> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        private List<BigInteger[]> order = List.of();
        private BigInteger[][] projected;
        private long progress;

        Observer(Model model) { kernel = new Kernel(model.rows); }

        void observe(CountLatticeBasis basis) {
            int size = basis.columns.size();
            check(size == basis.supports.size(), "Unaligned support rows");
            boolean reordered = !order.equals(basis.columns);
            if (reordered && size == order.size()) swaps++;
            if (reordered || progress != basis.progress()) kernel.audit(basis);
            if (reordered) order = List.copyOf(basis.columns);
            if (basis.mu != null && progress != basis.progress()) {
                if (!reordered && projected != null && projected.length == size && !Arrays.deepEquals(projected, basis.columns.toArray()))
                    sizeReductions++;
                projected = basis.columns.stream().map(BigInteger[]::clone).toArray(BigInteger[][]::new);
            }
            progress = basis.progress();
            seen.clear();
            for (int j = 0; j < size; j++) {
                var row = basis.columns.get(j);
                var support = basis.supports.get(j);
                check(seen.add(row), "Aliased mutable basis rows");
                check(support.length == (row.length + 63) / 64, "Incomplete support words");
                long[] last = previous.computeIfAbsent(row, key -> new long[support.length]);
                for (int w = 0; w < support.length; w++) {
                    long expected = 0;
                    for (int i = 64 * w; i < Math.min(row.length, 64 * (w + 1)); i++)
                        if (row[i].signum() != 0) expected |= 1L << (i & 63);
                    if (expected != support[w]) throw new AssertionError("Stale support at " + j + ":" + w);
                    cancellations += Long.bitCount(last[w] & ~expected);
                    last[w] = expected;
                }
            }
            audits++;
        }
    }

    private static void limits() {
        Model m = model(65, 1);
        for (long memory : new long[] {1, 4096, 1L << 20}) {
            var budget = new PlanningBudget(0, 4_000_000, memory, () -> false, System::nanoTime);
            try (var search = new CountAffineLattice(m.rows, m.low, m.high, budget)) {
                while (!search.step()) {}
                if (search.counts() != null) valid(m, search.counts());
                check(budget.peakBytes() <= memory, "Low-memory solver crossed its cap");
            }
            check(budget.reservedBytes() == 0, "Memory refusal leaked");
        }
        for (int stop : new int[] {1, 100, 1000, 10000}) {
            var checks = new AtomicInteger();
            var budget = new PlanningBudget(0, 4_000_000, 64L << 20, () -> checks.incrementAndGet() >= stop, System::nanoTime);
            boolean cancelled = false;
            try (var search = new CountAffineLattice(m.rows, m.low, m.high, budget)) {
                CountFrontierChecks.finish(budget, 4096, search::step);
            } catch (CancellationException expected) { cancelled = true; }
            check(cancelled && budget.reservedBytes() == 0, "Cancellation or release failed");
        }
    }

    private static void sparseWork() {
        var low = new BigInteger[128]; Arrays.fill(low, BigInteger.ZERO);
        var high = new BigInteger[128]; Arrays.fill(high, BigInteger.TEN);
        var u = low.clone(); var v = low.clone();
        u[0] = BigInteger.valueOf(14); u[63] = BigInteger.valueOf(-35); u[9] = BigInteger.ONE;
        u[127] = BigInteger.TEN;
        v[0] = BigInteger.TWO; v[63] = BigInteger.valueOf(-5);
        v[64] = BigInteger.valueOf(3); v[127] = BigInteger.valueOf(-7);
        var unchanged = v.clone();
        var budget = new PlanningBudget(0, 4_000_000, 64L << 20, () -> false, System::nanoTime);
        try (var basis = new CountLatticeBasis(budget)) {
            var observer = new Observer(new Model(List.of(), low, high));
            for (var row : List.of(u, v)) {
                var bits = new long[2];
                for (int i = 0; i < row.length; i++) if (row[i].signum() != 0) bits[i >>> 6] |= 1L << (i & 63);
                basis.append(row, bits);
            }
            for (int q : new int[] {7, -3}) {
                var expected = u.clone();
                for (int i = 0; i < expected.length; i++) expected[i] = expected[i].subtract(BigInteger.valueOf(q).multiply(v[i]));
                long before = budget.searchWork();
                basis.subtractBasis(0, 1, BigInteger.valueOf(q));
                check(budget.searchWork() - before == 6, "Expected two support words and four changed coordinates");
                check(Arrays.equals(u, expected) && Arrays.equals(v, unchanged), "Sparse subtraction changed dense arithmetic");
                observer.observe(basis);
            }
        }
        check(budget.reservedBytes() == 0, "Isolated arithmetic retained memory");
    }

    private static void valid(Model model, BigInteger[] values) {
        for (int i = 0; i < values.length; i++)
            check(values[i].compareTo(model.low[i]) >= 0 && values[i].compareTo(model.high[i]) <= 0, "Invalid domain");
        for (var row : model.rows) {
            BigInteger sum = BigInteger.ZERO;
            for (var term : row.terms().entrySet()) sum = sum.add(term.getValue().multiply(values[term.getKey()]));
            check(sum.compareTo(row.upper()) <= 0, "Invalid original equality");
        }
    }

    private static void same(Result a, Result b) {
        check(Arrays.equals(a.counts, b.counts) && a.work == b.work && a.progress == b.progress, "Continuation changed witness/work/progress");
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
